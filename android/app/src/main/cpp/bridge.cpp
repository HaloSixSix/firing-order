// Firing Order on Android: the simulation plays through AAudio, and Java feeds it the
// real car's speed and pedal (read from an OBD adapter) or a test throttle.
// SPDX-License-Identifier: MIT

#define FIRING_ORDER_LIBRARY
#include "../../../../../firing-order.cpp"

#include <aaudio/AAudio.h>
#include <android/log.h>
#include <jni.h>
#include <sched.h>
#include <time.h>
#include <fstream>

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "FiringOrder", __VA_ARGS__)

namespace {

double nowSec() {
    timespec ts; clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<double>(ts.tv_sec) + ts.tv_nsec * 1e-9;
}

// Keep the audio thread off the small cores: the simulation needs a fast one.
void preferBigCores() {
    long best = 0; std::vector<long> freq;
    for (int c = 0; c < 32; ++c) {
        std::ifstream f("/sys/devices/system/cpu/cpu" + std::to_string(c) + "/cpufreq/cpuinfo_max_freq");
        long v = 0; if (!(f >> v)) break;
        freq.push_back(v); best = std::max(best, v);
    }
    if (freq.empty() || best <= 0) return;
    cpu_set_t set; CPU_ZERO(&set); int n = 0;
    for (size_t c = 0; c < freq.size(); ++c) if (freq[c] * 10 >= best * 7) { CPU_SET(static_cast<int>(c), &set); ++n; }
    if (n > 0 && n < static_cast<int>(freq.size())) sched_setaffinity(0, sizeof set, &set);
}

enum Mode { ModeCar = 0, ModeManual = 1, ModeDemo = 2 };

struct Player {
    std::vector<EngineSpec> specs = makeEngines();
    std::mutex mtx;                              // guards engine, studio state and follower
    std::unique_ptr<Engine> engine;
    std::unique_ptr<Studio> studio{new Studio()};
    CarFollower follower;
    AutoDriver demo;
    int mode = ModeManual;
    double manualThrottle = 0;
    int gears = 0; double vmax = 265;            // gears 0 = the engine's own count
    int selected = -1;

    AAudioStream* stream = nullptr;
    std::mutex streamMtx;                        // opening and closing the stream, never taken by the audio thread
    std::atomic<bool> needRestart{false};
    std::atomic<bool> pinned{false};
    std::atomic<float> load{0};                  // share of real time the simulation takes
    std::atomic<int> rate{RATE};

    void applyDrivetrain() {
        if (!engine || engine->spec.propeller) return;
        engine->setDrivetrain(gears > 0 ? gears : specs[selected].gears, vmax);
    }
};
Player* g = nullptr;
Player& P() { if (!g) g = new Player(); return *g; }

aaudio_data_callback_result_t onAudio(AAudioStream*, void* user, void* data, int32_t frames) {
    Player& p = *static_cast<Player*>(user);
    float* out = static_cast<float*>(data);
    if (!p.pinned.exchange(true)) { preferBigCores(); flushDenormals(); }
    // Never wait on the lock for long here: the other threads only hold it for a moment.
    std::unique_lock<std::mutex> lk(p.mtx, std::try_to_lock);
    for (int spin = 0; !lk && spin < 4000; ++spin) { if (lk.try_lock()) break; }
    if (!lk || !p.engine) { std::memset(out, 0, sizeof(float) * 2 * frames); return AAUDIO_CALLBACK_RESULT_CONTINUE; }
    const double t0 = nowSec();
    Engine& e = *p.engine;
    for (int done = 0; done < frames;) {
        const int n = std::min(128, frames - done);
        const double t = t0 + static_cast<double>(done) / RATE;
        if (p.mode == ModeCar)       p.follower.apply(e, t);
        else if (p.mode == ModeDemo) { e.setFollow(false); p.demo.drive(e, static_cast<double>(n) / RATE); }
        else                         { e.setFollow(true); e.followSpeed(0); e.setAutomatic(false); e.followGear(0);
                                       e.setThrottle(p.manualThrottle); e.setBrake(0); }
        p.studio->render(e, out + 2 * done, n);
        done += n;
    }
    const double used = (nowSec() - t0) / (static_cast<double>(frames) / RATE);
    p.load.store(static_cast<float>(p.load.load() + 0.05 * (used - p.load.load())));
    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

void onError(AAudioStream*, void* user, aaudio_result_t err) {
    LOGI("audio stream error %d, will reopen", err);
    static_cast<Player*>(user)->needRestart = true;            // Java reopens it (output device changed)
}

void closeStream(Player& p) {
    if (!p.stream) return;
    AAudioStream_requestStop(p.stream);
    AAudioStream_close(p.stream);
    p.stream = nullptr;
}

bool openStream(Player& p) {
    closeStream(p);
    AAudioStreamBuilder* b = nullptr;
    if (AAudio_createStreamBuilder(&b) != AAUDIO_OK) return false;
    AAudioStreamBuilder_setDirection(b, AAUDIO_DIRECTION_OUTPUT);
    AAudioStreamBuilder_setSharingMode(b, AAUDIO_SHARING_MODE_SHARED);
    AAudioStreamBuilder_setPerformanceMode(b, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    AAudioStreamBuilder_setSampleRate(b, RATE);
    AAudioStreamBuilder_setChannelCount(b, 2);
    AAudioStreamBuilder_setFormat(b, AAUDIO_FORMAT_PCM_FLOAT);
    AAudioStreamBuilder_setUsage(b, AAUDIO_USAGE_MEDIA);
    AAudioStreamBuilder_setContentType(b, AAUDIO_CONTENT_TYPE_MUSIC);
    AAudioStreamBuilder_setDataCallback(b, onAudio, &p);
    AAudioStreamBuilder_setErrorCallback(b, onError, &p);
    const aaudio_result_t r = AAudioStreamBuilder_openStream(b, &p.stream);
    AAudioStreamBuilder_delete(b);
    if (r != AAUDIO_OK || !p.stream) { p.stream = nullptr; LOGI("openStream failed %d", r); return false; }
    // A little slack in the buffer costs a few milliseconds and avoids crackles.
    const int32_t burst = AAudioStream_getFramesPerBurst(p.stream);
    AAudioStream_setBufferSizeInFrames(p.stream, std::max(burst * 3, 768));
    p.rate = AAudioStream_getSampleRate(p.stream);
    p.pinned = false; p.needRestart = false;
    if (AAudioStream_requestStart(p.stream) != AAUDIO_OK) { closeStream(p); return false; }
    LOGI("audio started: rate %d burst %d buffer %d", p.rate.load(), burst, AAudioStream_getBufferSizeInFrames(p.stream));
    return true;
}

jobjectArray strings(JNIEnv* env, bool blurbs) {
    Player& p = P();
    jobjectArray a = env->NewObjectArray(static_cast<jsize>(p.specs.size()), env->FindClass("java/lang/String"), nullptr);
    for (size_t i = 0; i < p.specs.size(); ++i) {
        jstring s = env->NewStringUTF((blurbs ? p.specs[i].blurb : p.specs[i].name).c_str());
        env->SetObjectArrayElement(a, static_cast<jsize>(i), s);
        env->DeleteLocalRef(s);
    }
    return a;
}

}  // namespace

#define JNI(ret, name) extern "C" JNIEXPORT ret JNICALL Java_org_firingorder_drive_Native_##name

JNI(jobjectArray, engineNames)(JNIEnv* env, jclass)  { return strings(env, false); }
JNI(jobjectArray, engineBlurbs)(JNIEnv* env, jclass) { return strings(env, true); }

// Builds the engine (about a second of work), then swaps it in. Call from a worker thread.
JNI(void, selectEngine)(JNIEnv*, jclass, jint index) {
    Player& p = P();
    if (index < 0 || index >= static_cast<jint>(p.specs.size())) return;
    flushDenormals();
    std::unique_ptr<Engine> e(new Engine(p.specs[index]));
    std::unique_ptr<Studio> s(new Studio());
    e->setFollow(true); e->setAutomatic(true); e->start();
    std::lock_guard<std::mutex> lk(p.mtx);
    s->mic = p.studio->mic.load(); s->volume = p.studio->volume.load();
    p.engine.swap(e); p.studio.swap(s);
    p.selected = index; p.demo.reset();
    p.applyDrivetrain();
}

JNI(jboolean, startAudio)(JNIEnv*, jclass) {
    Player& p = P(); std::lock_guard<std::mutex> lk(p.streamMtx);
    return openStream(p) ? JNI_TRUE : JNI_FALSE;
}
JNI(void, stopAudio)(JNIEnv*, jclass) { Player& p = P(); std::lock_guard<std::mutex> lk(p.streamMtx); closeStream(p); }
JNI(jboolean, audioNeedsRestart)(JNIEnv*, jclass) { return P().needRestart.load() ? JNI_TRUE : JNI_FALSE; }

JNI(void, setMode)(JNIEnv*, jclass, jint mode) {
    Player& p = P(); std::lock_guard<std::mutex> lk(p.mtx);
    if (mode != p.mode) { p.follower.reset(); p.demo.reset(); }
    p.mode = mode;
}
JNI(void, setManualThrottle)(JNIEnv*, jclass, jfloat t) {
    Player& p = P(); std::lock_guard<std::mutex> lk(p.mtx); p.manualThrottle = clampd(t, 0, 1);
}
// tSec is System.nanoTime() / 1e9 at the moment the reading arrived. gear: -1 unknown, 0 park/neutral, 1.. gear.
JNI(void, carUpdate)(JNIEnv*, jclass, jdouble tSec, jfloat kmh, jfloat pedal01, jboolean brake, jint gear) {
    Player& p = P(); std::lock_guard<std::mutex> lk(p.mtx);
    p.follower.update(tSec, kmh, pedal01, brake == JNI_TRUE, gear);
}
JNI(void, setOptions)(JNIEnv*, jclass, jint mic, jfloat volume, jint gears, jfloat vmaxKmh, jfloat leadSec) {
    Player& p = P(); std::lock_guard<std::mutex> lk(p.mtx);
    p.studio->mic = static_cast<int>(clampd(mic, 0, 2)); p.studio->volume = clampd(volume, 0, 1.5);
    p.gears = gears; p.vmax = vmaxKmh; p.follower.lead = clampd(leadSec, 0, 0.5);
    p.applyDrivetrain();
}
JNI(void, setIgnition)(JNIEnv*, jclass, jboolean on) {
    Player& p = P(); std::lock_guard<std::mutex> lk(p.mtx);
    if (!p.engine) return;
    const bool running = p.engine->telemetry().running;
    if ((on == JNI_TRUE) != running) p.engine->toggleIgnition();
}
// out: rpm, gear, km/h, throttle, redline, cpu load 0..1, underruns, running, shifting, limiter
JNI(void, telemetry)(JNIEnv* env, jclass, jfloatArray out) {
    Player& p = P();
    jfloat v[10] = {0};
    {
        std::lock_guard<std::mutex> lk(p.mtx);
        if (p.engine) {
            const Telemetry t = p.engine->telemetry();
            v[0] = static_cast<jfloat>(t.rpm); v[1] = static_cast<jfloat>(t.gear); v[2] = static_cast<jfloat>(t.kmh);
            v[3] = static_cast<jfloat>(t.throttle); v[4] = static_cast<jfloat>(p.engine->spec.redline);
            v[7] = t.running; v[8] = t.shifting; v[9] = t.limiter;
        }
    }
    v[5] = p.load.load();
    {
        std::lock_guard<std::mutex> lk(p.streamMtx);
        v[6] = p.stream ? static_cast<jfloat>(AAudioStream_getXRunCount(p.stream)) : 0;
    }
    env->SetFloatArrayRegion(out, 0, std::min<jsize>(10, env->GetArrayLength(out)), v);
}

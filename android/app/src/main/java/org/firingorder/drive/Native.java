package org.firingorder.drive;

/** The engine simulation (firing-order.cpp) and its sound output, see cpp/bridge.cpp. */
final class Native {
    static { System.loadLibrary("firingorder"); }
    private Native() {}

    static final int MODE_CAR = 0, MODE_MANUAL = 1, MODE_DEMO = 2;

    static native String[] engineNames();
    static native String[] engineBlurbs();
    /** Slow (about a second): call from a worker thread. */
    static native void selectEngine(int index);
    static native boolean startAudio();
    static native void stopAudio();
    static native boolean audioNeedsRestart();
    static native void setMode(int mode);
    static native void setManualThrottle(float throttle01);
    /** tSec: System.nanoTime() / 1e9 when the reading arrived. gear: -1 unknown, 0 park or neutral, 1.. gear. */
    static native void carUpdate(double tSec, float kmh, float pedal01, boolean brake, int gear);
    static native void setOptions(int mic, float volume, int gears, float vmaxKmh, float leadSec);
    static native void setIgnition(boolean on);
    /** rpm, gear, km/h, throttle, redline, cpu load 0..1, underruns, running, shifting, limiter */
    static native void telemetry(float[] out10);
}

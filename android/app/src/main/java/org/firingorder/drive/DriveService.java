package org.firingorder.drive;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Environment;
import android.os.IBinder;
import android.os.PowerManager;
import android.provider.MediaStore;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Keeps the engine sounding and the car connected while the screen is off or another app is in front. */
public final class DriveService extends Service {
    static final String ACTION_START = "start", ACTION_STOP = "stop", ACTION_CONNECT = "connect", ACTION_DISCONNECT = "disconnect";
    static final String EXTRA_ENGINE = "engine", EXTRA_ADDRESS = "address";

    static volatile DriveService instance;

    // What the screen shows.
    volatile String status = "Engine off";
    volatile String carStatus = "Car not connected";
    volatile boolean engineReady, carLive;
    volatile double carKmh, carPedal, carHz;
    volatile boolean logging;
    volatile String logName = "";

    private volatile boolean alive;
    private volatile String wantAddress;            // adapter to stay connected to, or null
    private volatile int generation;                // goes up with every connect or disconnect
    private Thread obdThread, watchThread, engineThread;
    private PowerManager.WakeLock wakeLock;
    private OutputStream logOut;
    private int engineIndex = -1;

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        instance = this; alive = true;
        final NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("drive", "Engine running", NotificationManager.IMPORTANCE_LOW));
        wakeLock = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "firingorder:drive");
        wakeLock.acquire();
        watchThread = new Thread(this::watch, "fo-watch");
        watchThread.start();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        final String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) { stopSelf(); return START_NOT_STICKY; }
        if (ACTION_START.equals(action)) selectEngine(intent.getIntExtra(EXTRA_ENGINE, 0));
        if (ACTION_CONNECT.equals(action)) connect(intent.getStringExtra(EXTRA_ADDRESS));
        if (ACTION_DISCONNECT.equals(action)) disconnect();
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        alive = false; wantAddress = null;
        if (obdThread != null) obdThread.interrupt();
        if (watchThread != null) watchThread.interrupt();
        Native.stopAudio();
        closeLog();
        if (wakeLock.isHeld()) wakeLock.release();
        engineReady = false; carLive = false;
        instance = null;
        super.onDestroy();
    }

    private Notification notification() {
        final PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        final PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, DriveService.class).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, "drive")
                .setSmallIcon(R.drawable.ic_engine)
                .setContentTitle("Firing Order is running")
                .setContentText("Tap to open. The engine keeps playing with the screen off.")
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Stop engine", stop).build())
                .build();
    }

    // ---- engine and sound ---------------------------------------------------------------

    void selectEngine(final int index) {
        if (index == engineIndex && engineReady) return;
        engineIndex = index;
        status = "Building the engine...";
        final Thread before = engineThread;
        engineThread = new Thread(() -> {
            try { if (before != null) before.join(); } catch (InterruptedException e) { return; }
            if (!alive || index != engineIndex) return;
            Native.selectEngine(index);
            if (!engineReady) {
                Native.setMode(carLive ? Native.MODE_CAR : Native.MODE_MANUAL);
                if (!Native.startAudio()) { status = "Could not open the sound output"; return; }
            }
            engineReady = true;
            status = "Engine running";
        }, "fo-engine");
        engineThread.start();
    }

    /** Reopens the sound output when Android moves it, for example when the car's Bluetooth connects. */
    private void watch() {
        while (alive) {
            try { Thread.sleep(500); } catch (InterruptedException e) { return; }
            if (engineReady && Native.audioNeedsRestart()) Native.startAudio();
        }
    }

    // ---- the car ------------------------------------------------------------------------

    void connect(String address) {
        if (address == null) return;
        disconnect();
        wantAddress = address;
        final int gen = ++generation;
        obdThread = new Thread(() -> obdLoop(address, gen), "fo-obd");
        obdThread.start();
    }

    void disconnect() {
        wantAddress = null; ++generation;
        final Thread t = obdThread; obdThread = null;
        if (t != null) t.interrupt();
        carLive = false; carStatus = "Car not connected";
        Native.setMode(Native.MODE_MANUAL);
    }

    private boolean wanted(int gen) { return alive && gen == generation && !Thread.currentThread().isInterrupted(); }

    @SuppressLint("MissingPermission")
    private void obdLoop(String address, int gen) {
        while (wanted(gen)) {
            final Elm327 elm = new Elm327();
            try {
                final BluetoothAdapter adapter = getSystemService(BluetoothManager.class).getAdapter();
                if (adapter == null || !adapter.isEnabled()) throw new IOException("Bluetooth is off");
                final BluetoothDevice device = adapter.getRemoteDevice(address);
                carStatus = "Connecting to the adapter...";
                adapter.cancelDiscovery();
                elm.connect(device);
                carStatus = "Adapter found, asking the car...";
                elm.init();
                log("# adapter " + elm.version);
                if (wanted(gen)) poll(elm, gen);
            } catch (IOException | SecurityException | IllegalArgumentException e) {
                if (wanted(gen)) carStatus = "Car not connected: " + e.getMessage() + " (retrying)";
                log("# error " + e);
            } finally {
                elm.close();
                if (gen == generation) { carLive = false; Native.setMode(Native.MODE_MANUAL); }
            }
            try { Thread.sleep(2500); } catch (InterruptedException e) { break; }
        }
    }

    // Other data the car may hold, read only while logging, to look for the N e-Shift gear.
    private static final String[][] SCAN = {
            {"7E2", "7EA", "2101"}, {"7E2", "7EA", "2102"}, {"7E2", "7EA", "2103"},
            {"7E2", "7EA", "22E001"}, {"7E2", "7EA", "22E002"}, {"7E2", "7EA", "22E003"}, {"7E2", "7EA", "22E005"},
            {"7E2", "7EA", "22E006"}, {"7E2", "7EA", "22E007"}, {"7E2", "7EA", "22E008"},
            {"7E3", "7EB", "22E001"}, {"7E3", "7EB", "22E002"}, {"7E3", "7EB", "22E003"}, {"7E3", "7EB", "22E004"},
            {"7E5", "7ED", "22E001"}, {"7E5", "7ED", "22E002"}, {"7E5", "7ED", "22E003"}, {"7E5", "7ED", "22E004"},
            {"7E4", "7EC", "220101"},
    };

    private void poll(Elm327 elm, int gen) throws IOException {
        // First choice: Hyundai's own pedal-and-speed reading from the drive controller.
        elm.address("7E2", "7EA");
        String raw = elm.cmd("22E004", 2500);
        log("22E004 " + raw);
        boolean hyundai = Obd.parseE004(Obd.reply(raw, "7EA")) != null;
        String ask = "22E004";
        if (hyundai) {
            // Telling the adapter how many frames to expect saves it waiting for more.
            final int n = Obd.frameCount(raw, "7EA");
            if (n >= 1 && n <= 15) {
                final String quick = "22E004" + Integer.toHexString(n).toUpperCase(Locale.ROOT);
                try { if (Obd.parseE004(Obd.reply(elm.cmd(quick, 1500), "7EA")) != null) ask = quick; } catch (IOException ignored) { }
            }
        } else {
            // Otherwise the standard speed reading; the pedal is then guessed from how the speed changes.
            elm.cmd("ATAR", 1500); elm.cmd("ATSH7DF", 1500);
            raw = elm.cmd("010D", 6000);
            log("010D " + raw);
            if (Obd.parseSpeed010D(raw) < 0) throw new IOException("the car did not answer (is it switched on?)");
            ask = "010D1";
            try { if (Obd.parseSpeed010D(elm.cmd(ask, 1500)) < 0) ask = "010D"; } catch (IOException e) { ask = "010D"; }
        }
        final String source = hyundai ? "pedal and speed" : "speed only";
        Native.setMode(Native.MODE_CAR);
        carLive = true;

        int fails = 0, scanAt = 0; long cycle = 0;
        double lastT = 0, lastKmh = 0, guess = 0, hz = 0;
        while (wanted(gen)) {
            try { raw = elm.cmd(ask, 900); } catch (IOException e) { if (++fails > 6) throw e; continue; }
            final double t = System.nanoTime() / 1e9;
            double kmh, pedal;
            if (hyundai) {
                final Obd.Reading r = Obd.parseE004(Obd.reply(raw, "7EA"));
                if (r == null) { if (++fails > 25) throw new IOException("the car stopped answering"); continue; }
                kmh = r.kmh; pedal = r.pedal01;
            } else {
                kmh = Obd.parseSpeed010D(raw);
                if (kmh < 0) { if (++fails > 25) throw new IOException("the car stopped answering"); continue; }
                final double dt = Math.max(0.02, t - lastT), a = (kmh - lastKmh) / 3.6 / dt;
                guess += 0.3 * (Math.max(0, Math.min(1, kmh < 1 ? 0 : 0.14 + a / 5.0)) - guess);
                pedal = guess;
            }
            fails = 0;
            Native.carUpdate(t, (float) kmh, (float) pedal, false, -1);
            if (lastT > 0) hz += 0.1 * (1.0 / Math.max(0.001, t - lastT) - hz);
            lastT = t; lastKmh = kmh;
            carKmh = kmh; carPedal = pedal; carHz = hz;
            carStatus = String.format(Locale.ROOT, "Car connected (%s, %.0f readings a second)", source, hz);

            if (logging) {
                log(String.format(Locale.ROOT, "%.3f %s kmh=%.2f pedal=%.3f | %s", t, ask, kmh, pedal, raw.replace('\r', ' ')));
                if (hyundai && ++cycle % 6 == 0) {                                  // one extra question now and then
                    final String[] s = SCAN[scanAt++ % SCAN.length];
                    try {
                        elm.address(s[0], s[1]);
                        log(String.format(Locale.ROOT, "%.3f %s.%s | %s", System.nanoTime() / 1e9, s[0], s[2], elm.cmd(s[2], 700).replace('\r', ' ')));
                    } catch (IOException e) {
                        log("# no answer to " + s[0] + "." + s[2]);
                    }
                    elm.address("7E2", "7EA");
                }
            }
        }
    }

    // ---- log file in Downloads ----------------------------------------------------------

    synchronized void setLogging(boolean on) {
        if (on == logging) return;
        if (on) {
            try {
                logName = "firing-order-log-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date()) + ".txt";
                final ContentValues v = new ContentValues();
                v.put(MediaStore.Downloads.DISPLAY_NAME, logName);
                v.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
                v.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                final Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (uri == null) throw new IOException("no place to write");
                logOut = getContentResolver().openOutputStream(uri);
                logging = true;
                log("# Firing Order car log. Lines: time, question, decoded values | raw answer");
            } catch (IOException | RuntimeException e) {
                logName = "could not start the log: " + e.getMessage();
                logOut = null; logging = false;
            }
        } else {
            logging = false;
            closeLog();
        }
    }

    private synchronized void log(String line) {
        if (logOut == null) return;
        try { logOut.write((line + "\n").getBytes(StandardCharsets.UTF_8)); } catch (IOException e) { closeLog(); }
    }

    private synchronized void closeLog() {
        if (logOut != null) { try { logOut.close(); } catch (IOException ignored) { } }
        logOut = null; logging = false;
    }

    static void send(Context c, Intent i) { c.startForegroundService(i.setClass(c, DriveService.class)); }
}

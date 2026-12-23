package org.firingorder.drive;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** One screen: pick an engine, start it, connect the car. */
public final class MainActivity extends Activity {
    private static final String[] MICS = {"Outside the car", "Engine bay", "Cabin"};
    private static final String[] GEARS = {"Engine's own gearbox", "5 gears", "6 gears", "7 gears", "8 gears"};
    private static final int[] GEAR_COUNT = {0, 5, 6, 7, 8};

    private SharedPreferences prefs;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final float[] tel = new float[10];
    private String[] names, blurbs;

    private TextView status, carStatus, rpmText, detail, blurb, logText, leadLabel;
    private ProgressBar rpmBar;
    private Spinner engineSpin, micSpin, gearSpin;
    private SeekBar volume, lead, throttle;
    private Button startBtn, carBtn;
    private CheckBox logBox;
    private boolean ready;                          // false while the screen is being built

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        prefs = getSharedPreferences("settings", MODE_PRIVATE);
        names = Native.engineNames();
        blurbs = Native.engineBlurbs();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        build();
        ready = true;
        askPermissions();
    }

    // ---- the screen ---------------------------------------------------------------------

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private TextView text(LinearLayout into, String s, float sp, boolean bold) {
        final TextView t = new TextView(this);
        t.setText(s); t.setTextSize(sp);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(6), 0, dp(2));
        into.addView(t, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return t;
    }

    private Spinner spinner(LinearLayout into, String[] items, int selected) {
        final Spinner s = new Spinner(this);
        final ArrayAdapter<String> a = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, items);
        a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        s.setAdapter(a);
        s.setSelection(Math.max(0, Math.min(items.length - 1, selected)));
        into.addView(s, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));
        return s;
    }

    private SeekBar seek(LinearLayout into, int max, int value) {
        final SeekBar s = new SeekBar(this);
        s.setMax(max); s.setProgress(value);
        into.addView(s, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)));
        return s;
    }

    private Button button(LinearLayout into, String label) {
        final Button b = new Button(this);
        b.setText(label); b.setAllCaps(false);
        into.addView(b, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));
        return b;
    }

    private interface Changed { void now(); }

    private void onPick(Spinner s, final Changed c) {
        s.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) { if (ready) c.now(); }
            @Override public void onNothingSelected(AdapterView<?> p) { }
        });
    }

    private void onSlide(SeekBar s, final Changed c) {
        s.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar b, int progress, boolean user) { if (ready) c.now(); }
            @Override public void onStartTrackingTouch(SeekBar b) { }
            @Override public void onStopTrackingTouch(SeekBar b) { if (b == throttle) { b.setProgress(0); } }
        });
    }

    private void build() {
        final LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(18), dp(12), dp(18), dp(24));

        rpmText = text(col, "0 rpm", 40, true);
        rpmBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        rpmBar.setMax(1000);
        col.addView(rpmBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(14)));
        detail = text(col, "", 16, false);
        status = text(col, "Engine off", 15, false);
        carStatus = text(col, "Car not connected", 15, false);

        text(col, "Engine", 13, true);
        engineSpin = spinner(col, names, prefs.getInt("engine", 3));
        blurb = text(col, "", 13, false);
        startBtn = button(col, "Start engine");
        carBtn = button(col, "Connect to car");

        text(col, "Test throttle (hold and slide; works when the car is not connected)", 13, true);
        throttle = seek(col, 100, 0);

        text(col, "Volume", 13, true);
        volume = seek(col, 100, prefs.getInt("volume", 80));
        text(col, "Where you listen from", 13, true);
        micSpin = spinner(col, MICS, prefs.getInt("mic", 0));
        text(col, "Gearbox (top gear reaches the redline at 265 km/h)", 13, true);
        gearSpin = spinner(col, GEARS, prefs.getInt("gears", 0));
        leadLabel = text(col, "", 13, true);
        lead = seek(col, 400, prefs.getInt("lead", 120));

        logBox = new CheckBox(this);
        logBox.setText("Record what the car says to a file in Downloads");
        col.addView(logBox);
        logText = text(col, "", 12, false);

        final ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.addView(col);
        setContentView(scroll);

        onPick(engineSpin, () -> { prefs.edit().putInt("engine", engineSpin.getSelectedItemPosition()).apply(); showBlurb();
                                   if (DriveService.instance != null) startEngine(); });
        onPick(micSpin, this::options);
        onPick(gearSpin, this::options);
        onSlide(volume, this::options);
        onSlide(lead, this::options);
        onSlide(throttle, () -> Native.setManualThrottle(throttle.getProgress() / 100f));
        startBtn.setOnClickListener(v -> { if (DriveService.instance == null) startEngine(); else DriveService.send(this, new Intent().setAction(DriveService.ACTION_STOP)); });
        carBtn.setOnClickListener(v -> { final DriveService s = DriveService.instance;
                                         if (s != null && (s.carLive || !s.carStatus.equals("Car not connected"))) s.disconnect(); else chooseAdapter(); });
        logBox.setOnCheckedChangeListener((b, on) -> { final DriveService s = DriveService.instance;
                                                       if (s != null) s.setLogging(on); else if (on) b.setChecked(false); });
        showBlurb();
        options();
    }

    private void showBlurb() {
        final int i = engineSpin.getSelectedItemPosition();
        blurb.setText(i >= 0 && i < blurbs.length ? blurbs[i] : "");
    }

    private void options() {
        final int ms = lead.getProgress();
        leadLabel.setText("React ahead by " + ms + " ms (raise it if the sound lags behind your foot)");
        prefs.edit().putInt("volume", volume.getProgress()).putInt("mic", micSpin.getSelectedItemPosition())
             .putInt("gears", gearSpin.getSelectedItemPosition()).putInt("lead", ms).apply();
        Native.setOptions(micSpin.getSelectedItemPosition(), volume.getProgress() / 100f,
                          GEAR_COUNT[gearSpin.getSelectedItemPosition()], 265f, ms / 1000f);
    }

    private void startEngine() {
        options();
        DriveService.send(this, new Intent().setAction(DriveService.ACTION_START).putExtra(DriveService.EXTRA_ENGINE, engineSpin.getSelectedItemPosition()));
    }

    // ---- Bluetooth adapter --------------------------------------------------------------

    private boolean has(String permission) { return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED; }

    private void askPermissions() {
        final List<String> ask = new ArrayList<>();
        if (!has(Manifest.permission.BLUETOOTH_CONNECT)) ask.add(Manifest.permission.BLUETOOTH_CONNECT);
        if (Build.VERSION.SDK_INT >= 33 && !has(Manifest.permission.POST_NOTIFICATIONS)) ask.add(Manifest.permission.POST_NOTIFICATIONS);
        if (!ask.isEmpty()) requestPermissions(ask.toArray(new String[0]), 1);
    }

    @SuppressLint("MissingPermission")
    private void chooseAdapter() {
        if (!has(Manifest.permission.BLUETOOTH_CONNECT)) { askPermissions(); return; }
        final BluetoothAdapter adapter = getSystemService(BluetoothManager.class).getAdapter();
        if (adapter == null || !adapter.isEnabled()) { message("Bluetooth is off", "Turn Bluetooth on, then try again."); return; }
        final List<BluetoothDevice> devices = new ArrayList<>(adapter.getBondedDevices());
        if (devices.isEmpty()) {
            message("No paired devices", "Pair the OBD adapter first: Android Settings, Connected devices, Pair new device. "
                    + "The adapter is usually called OBDII, and its code is usually 1234 or 0000.");
            return;
        }
        final String lastUsed = prefs.getString("adapter", "");
        final String[] labels = new String[devices.size()];
        int checked = -1;
        for (int i = 0; i < labels.length; ++i) {
            final String name = devices.get(i).getName();
            labels[i] = (name == null ? "(no name)" : name) + "\n" + devices.get(i).getAddress();
            if (devices.get(i).getAddress().equals(lastUsed)) checked = i;
        }
        new AlertDialog.Builder(this).setTitle("Which one is the OBD adapter?")
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    d.dismiss();
                    final String address = devices.get(which).getAddress();
                    prefs.edit().putString("adapter", address).apply();
                    if (DriveService.instance == null) startEngine();
                    DriveService.send(this, new Intent().setAction(DriveService.ACTION_CONNECT).putExtra(DriveService.EXTRA_ADDRESS, address));
                })
                .setNegativeButton("Cancel", null).show();
    }

    private void message(String title, String body) {
        new AlertDialog.Builder(this).setTitle(title).setMessage(body).setPositiveButton("OK", null).show();
    }

    // ---- live readout -------------------------------------------------------------------

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            refresh();
            handler.postDelayed(this, 100);
        }
    };

    @Override protected void onResume() { super.onResume(); handler.post(tick); }
    @Override protected void onPause() { handler.removeCallbacks(tick); super.onPause(); }

    private void refresh() {
        final DriveService s = DriveService.instance;
        final boolean on = s != null;
        startBtn.setText(on ? "Stop engine" : "Start engine");
        status.setText(on ? s.status : "Engine off");
        carStatus.setText(on ? s.carStatus : "Car not connected");
        carBtn.setText(on && !s.carStatus.equals("Car not connected") ? "Disconnect from car" : "Connect to car");
        throttle.setEnabled(on && !s.carLive);
        if (!on && logBox.isChecked()) logBox.setChecked(false);
        logText.setText(on && !s.logName.isEmpty() ? (s.logging ? "Recording to Downloads/" : "Last file: Downloads/") + s.logName : "");
        if (!on || !s.engineReady) { rpmText.setText("0 rpm"); rpmBar.setProgress(0); detail.setText(""); return; }
        Native.telemetry(tel);
        rpmText.setText(String.format(Locale.ROOT, "%.0f rpm", tel[0]));
        rpmBar.setProgress(tel[4] > 0 ? Math.round(1000 * Math.min(1f, tel[0] / tel[4])) : 0);
        final String gear = tel[1] < 0.5f ? "N" : String.valueOf(Math.round(tel[1]));
        String line = String.format(Locale.ROOT, "Gear %s   throttle %.0f%%   processor %.0f%%", gear, tel[3] * 100, tel[5] * 100);
        if (s.carLive) line = String.format(Locale.ROOT, "%.0f km/h   pedal %.0f%%   ", s.carKmh, s.carPedal * 100) + line;
        if (tel[6] > 0) line += String.format(Locale.ROOT, "   sound gaps %.0f", tel[6]);
        detail.setText(line);
    }
}

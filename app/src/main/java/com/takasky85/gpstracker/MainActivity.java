package com.takasky85.gpstracker;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.location.GnssStatus;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.text.InputType;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.takasky85.gpstracker.core.LogRecord;
import com.takasky85.gpstracker.core.Summary;
import com.takasky85.gpstracker.core.SyncClient;
import com.takasky85.gpstracker.core.TrackEngine;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** The status screen. No map on purpose. */
public class MainActivity extends Activity {
    private static final int PICK_FOLDER = 1, ASK_PERMISSIONS = 2;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private Store store;
    private SharedPreferences prefs;
    private TextView health, details;
    private Button startStop, mark, interval, pause, battery, syncButton, unpair;
    private TextView syncText;
    private int satellites = -1;
    private int intervalSeconds = 5, pauseMinutes = 3;
    private String folderText = "";
    private boolean gnssRegistered;

    private final GnssStatus.Callback gnss = new GnssStatus.Callback() {
        @Override
        public void onSatelliteStatusChanged(GnssStatus s) {
            int used = 0;
            for (int i = 0; i < s.getSatelliteCount(); i++) {
                if (s.usedInFix(i)) used++;
            }
            satellites = used;
        }

        @Override
        public void onStopped() {
            satellites = -1;
        }
    };

    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            show();
            ui.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        store = Store.get(this);
        prefs = getSharedPreferences("app", MODE_PRIVATE);

        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        column.setPadding(pad, pad, pad, pad);

        health = new TextView(this);
        health.setTextSize(26);
        column.addView(health);
        details = new TextView(this);
        details.setTextSize(16);
        details.setLineSpacing(0, 1.2f);
        details.setPadding(0, dp(12), 0, dp(12));

        startStop = button(column, "Start", v -> startOrStop());
        mark = button(column, "Something's wrong", v -> {
            TrackerService s = TrackerService.running();
            if (s != null) {
                s.mark();
                toast("Marked");
            }
        });
        column.addView(details);
        button(column, "Share today's KML", v -> share());
        syncButton = button(column, "", v -> syncClicked());
        syncText = new TextView(this);
        syncText.setTextSize(14);
        syncText.setPadding(0, 0, 0, dp(8));
        column.addView(syncText);
        unpair = button(column, "Forget the paired computer", v -> {
            SyncManager.get(this).forget();
            toast("Sync turned off");
        });
        button(column, "Choose data folder", v -> pickFolder());
        interval = button(column, "", v -> cycle("intervalSeconds", intervalSeconds, 1, 5, 15));
        pause = button(column, "", v -> cycle("pauseMinutes", pauseMinutes, 2, 3, 5, 10));
        battery = button(column, "Allow unrestricted battery", v -> askBattery());

        ScrollView scroll = new ScrollView(this);
        scroll.addView(column);
        // Keep clear of the status and navigation bars on new Android versions.
        scroll.setOnApplyWindowInsetsListener((v, in) -> {
            v.setPadding(in.getSystemWindowInsetLeft(), in.getSystemWindowInsetTop(),
                    in.getSystemWindowInsetRight(), in.getSystemWindowInsetBottom());
            return in;
        });
        setContentView(scroll);
    }

    @Override
    protected void onResume() {
        super.onResume();
        TrackerService.screenVisible = true;
        store.copyCrashLog();
        loadSettings();
        TrackerService s = TrackerService.running();
        if (s != null) {
            s.screenChanged();
        } else if (prefs.getBoolean(TrackerService.PREF_TRACKING, false)
                && hasLocation() && store.ready()) {
            // Tracking was on but Android stopped the app. Carry on and note the gap.
            toast("Tracking had been stopped. Resuming.");
            startForegroundService(TrackerService.startIntent(this));
        }
        watchSatellites();
        ui.post(refresh);
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(refresh);
        TrackerService.screenVisible = false;
        TrackerService s = TrackerService.running();
        if (s != null) s.screenChanged();
        if (gnssRegistered) {
            getSystemService(LocationManager.class).unregisterGnssStatusCallback(gnss);
            gnssRegistered = false;
            satellites = -1;
        }
        super.onPause();
    }

    private void watchSatellites() {
        if (gnssRegistered || !hasLocation()) return;
        gnssRegistered = getSystemService(LocationManager.class).registerGnssStatusCallback(gnss, ui);
    }

    private boolean hasLocation() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void startOrStop() {
        TrackerService s = TrackerService.running();
        if (s != null) {
            s.requestStop();
            return;
        }
        List<String> need = new ArrayList<>();
        if (!hasLocation()) {
            need.add(Manifest.permission.ACCESS_FINE_LOCATION);
            need.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        }
        if (Build.VERSION.SDK_INT >= 33 && !prefs.getBoolean("askedNotify", false)
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.POST_NOTIFICATIONS);
            prefs.edit().putBoolean("askedNotify", true).apply();
        }
        if (!need.isEmpty()) {
            requestPermissions(need.toArray(new String[0]), ASK_PERMISSIONS);
            return;
        }
        if (!store.ready()) {
            new AlertDialog.Builder(this)
                    .setTitle("Choose a data folder")
                    .setMessage("Pick or create a folder such as Documents/GPSTracker. "
                            + "Your tracks stay there even if you uninstall the app. "
                            + "After reinstalling, pick the same folder again.")
                    .setPositiveButton("Choose", (d, w) -> pickFolder())
                    .setNegativeButton("Cancel", null)
                    .show();
            return;
        }
        if (!getSystemService(LocationManager.class).isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            toast("Turn on location first");
            startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS));
            return;
        }
        // A fresh start by hand, not a recovery.
        prefs.edit().putBoolean(TrackerService.PREF_TRACKING, false).apply();
        startForegroundService(TrackerService.startIntent(this));
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        if (code != ASK_PERMISSIONS) return;
        if (hasLocation()) {
            watchSatellites();
            startOrStop();
        } else {
            new AlertDialog.Builder(this)
                    .setMessage("Precise location is needed. Allow it in the app's settings.")
                    .setPositiveButton("Open settings", (d, w) -> startActivity(new Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + getPackageName()))))
                    .setNegativeButton("Cancel", null)
                    .show();
        }
    }

    private void pickFolder() {
        if (TrackerService.running() != null) {
            toast("Stop tracking before changing the folder");
            return;
        }
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(i, PICK_FOLDER);
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        if (code != PICK_FOLDER || result != RESULT_OK || data == null || data.getData() == null) return;
        Uri tree = data.getData();
        getContentResolver().takePersistableUriPermission(tree,
                Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        store.setFolder(tree);
        loadSettings();
    }

    private void loadSettings() {
        boolean ready = store.ready();
        folderText = store.folderName();
        intervalSeconds = ready ? store.setting("intervalSeconds", 5, 1, 60) : 5;
        pauseMinutes = ready ? store.setting("pauseMinutes", 3, 1, 60) : 3;
        interval.setText(String.format(Locale.US, "Record every %d s", intervalSeconds));
        pause.setText(String.format(Locale.US, "Pause after %d min still", pauseMinutes));
    }

    private void cycle(String key, int current, int... choices) {
        if (TrackerService.running() != null) {
            toast("Stop tracking before changing settings");
            return;
        }
        if (!store.ready()) {
            toast("Choose a data folder first");
            return;
        }
        int next = choices[0];
        for (int c : choices) {
            if (c > current) {
                next = c;
                break;
            }
        }
        try {
            store.saveSetting(key, next);
        } catch (IOException e) {
            toast("Could not save the setting");
        }
        loadSettings();
    }

    private void askBattery() {
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())));
        } catch (RuntimeException e) {
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        }
    }

    private void share() {
        if (!store.ready()) {
            toast("Choose a data folder first");
            return;
        }
        TrackerService s = TrackerService.running();
        if (s != null) {
            s.export(uri -> ui.post(() -> send(uri)));
            return;
        }
        new Thread(() -> {
            Uri uri = null;
            try {
                uri = store.rebuildKml(Store.dayOf(System.currentTimeMillis()));
            } catch (IOException e) {
                store.logError("Share failed", e);
            }
            Uri result = uri;
            ui.post(() -> send(result));
        }).start();
    }

    // ---- WiFi sync with the RustyMaps desktop app ----

    private void syncClicked() {
        SyncManager sync = SyncManager.get(this);
        if (!store.ready()) {
            toast("Choose a data folder first");
            return;
        }
        if (!sync.paired()) {
            findComputer();
            return;
        }
        TrackerService s = TrackerService.running();
        if (s != null) {
            // bring today's KML up to date first
            s.export(uri -> sync.syncNow(msg -> ui.post(() -> toast(msg))));
        } else {
            sync.syncNow(msg -> ui.post(() -> toast(msg)));
        }
        toast("Syncing…");
    }

    private void findComputer() {
        AlertDialog wait = new AlertDialog.Builder(this)
                .setMessage("Looking for RustyMaps on your WiFi…")
                .setNegativeButton("Cancel", null)
                .show();
        new Thread(() -> {
            List<SyncClient.Desktop> found = SyncClient.discover(3000);
            // The broadcast may be blocked: ask the addresses on this network one by one.
            if (found.isEmpty()) found = SyncClient.scan(5000);
            List<SyncClient.Desktop> result = found;
            ui.post(() -> {
                if (!wait.isShowing()) return; // cancelled
                wait.dismiss();
                if (result.isEmpty()) {
                    askAddress();
                } else if (result.size() == 1) {
                    askCode(result.get(0));
                } else {
                    String[] names = new String[result.size()];
                    for (int i = 0; i < names.length; i++) names[i] = result.get(i).name;
                    new AlertDialog.Builder(this)
                            .setTitle("Which computer?")
                            .setItems(names, (d, which) -> askCode(result.get(which)))
                            .setNegativeButton("Cancel", null)
                            .show();
                }
            });
        }, "sync-find").start();
    }

    private void askAddress() {
        EditText box = new EditText(this);
        box.setHint("For example 192.168.1.20");
        box.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        new AlertDialog.Builder(this)
                .setTitle("Computer not found")
                .setMessage("On the computer, open RustyMaps, press the Layers button and tick Phone sync. "
                        + "Both must be on the same WiFi, and Windows must allow RustyMaps on private networks. "
                        + "You can also type the computer's address, which RustyMaps shows there.")
                .setView(box)
                .setPositiveButton("Try this address", (d, w) -> new Thread(() -> {
                    SyncClient.Desktop found = SyncClient.probe(box.getText().toString(), 2500);
                    ui.post(() -> {
                        if (found == null) toast("Nothing answered at that address");
                        else askCode(found);
                    });
                }, "sync-probe").start())
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void askCode(SyncClient.Desktop d) {
        EditText box = new EditText(this);
        box.setHint("ABCD-EFGH");
        box.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        new AlertDialog.Builder(this)
                .setTitle("Pair with " + d.name)
                .setMessage("On the computer press \"Pair a phone\" in the Layers panel. "
                        + "Then type the code it shows.")
                .setView(box)
                .setPositiveButton("Pair", (dlg, w) -> {
                    toast("Pairing…");
                    SyncManager.get(this).pair(d, box.getText().toString(), msg -> ui.post(() -> {
                        toast(msg);
                        if (SyncManager.get(this).paired()) SyncManager.get(this).syncNow(null);
                    }));
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void send(Uri uri) {
        if (uri == null) {
            toast("No KML for today yet");
            return;
        }
        Intent i = new Intent(Intent.ACTION_SEND);
        i.setType("application/vnd.google-earth.kml+xml");
        i.putExtra(Intent.EXTRA_STREAM, uri);
        i.setClipData(ClipData.newRawUri("KML", uri));
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(i, "Share KML"));
    }

    private void show() {
        TrackerService.Status s = TrackerService.status;
        boolean running = TrackerService.running() != null;
        startStop.setText(running ? "Stop" : "Start");
        mark.setEnabled(running);
        boolean unrestricted = getSystemService(PowerManager.class)
                .isIgnoringBatteryOptimizations(getPackageName());
        battery.setVisibility(unrestricted ? View.GONE : View.VISIBLE);
        SyncManager sync = SyncManager.get(this);
        boolean paired = sync.paired();
        syncButton.setText(paired ? "Sync now" : "Set up sync with computer");
        unpair.setVisibility(paired ? View.VISIBLE : View.GONE);
        syncText.setText(!paired ? "Sends your tracks to RustyMaps on your computer over WiFi."
                : "Paired with " + sync.desktopName() + (sync.status().isEmpty() ? "" : "\n" + sync.status()));

        StringBuilder t = new StringBuilder();
        if (!running) setHealth("Not tracking", Color.LTGRAY);
        if (s != null) {
            long age = s.lastFixElapsed == 0 ? -1
                    : Math.max(0, (SystemClock.elapsedRealtime() - s.lastFixElapsed) / 1000);
            if (!running) {
                // Keep showing the totals from the session that just ended.
                age = -1;
            } else if (s.problem != null) {
                setHealth("● Problem: " + s.problem, 0xFFFF5252);
            } else if (s.state == TrackEngine.State.PAUSED) {
                setHealth(LogRecord.NO_SIGNAL.equals(s.pauseReason)
                        ? "○ Paused (no signal)" : "○ Paused (still)", Color.WHITE);
            } else if (s.state == TrackEngine.State.PROBING) {
                setHealth("● Checking for movement", 0xFFFFD54F);
            } else if (age < 0 || age > s.intervalSeconds * 3 + 10
                    || s.lastAccuracy > TrackEngine.KEEP_ACCURACY_M) {
                setHealth("● Weak signal", 0xFFFFD54F);
            } else {
                setHealth("● Good", 0xFF69F0AE);
            }
            if (running && age < 0) {
                t.append("Last fix: none yet\n");
            } else if (running) {
                t.append(String.format(Locale.US, "Last fix: %s ago, ±%.0f m", span(age * 1000), s.lastAccuracy));
                if (satellites >= 0) t.append(", ").append(satellites).append(" satellites");
                t.append('\n');
            }
            int total = s.kept + s.rejected;
            t.append(String.format(Locale.US, "Today: %,d points, %.2f mi (%.2f km)\n",
                    s.kept, s.metres / 1609.344, s.metres / 1000));
            t.append("Tracking time: ").append(span(s.trackingMs)).append('\n');
            if (total > 0) {
                t.append(String.format(Locale.US, "Quality: %d%% accurate, %,d rejected\n",
                        Math.round(100.0 * s.kept / total), s.rejected));
            }
            t.append("Phone battery used while tracking: ").append(s.batteryUsed).append("%\n");
            if (s.marks > 0) t.append("Problem marks: ").append(s.marks).append('\n');
            if (s.unsaved > 0) t.append("Waiting to be saved: ").append(s.unsaved).append('\n');
            t.append("\nGaps today: ").append(s.gaps.isEmpty() ? "none" : "").append('\n');
            for (int i = s.gaps.size() - 1; i >= Math.max(0, s.gaps.size() - 8); i--) {
                Summary.Gap g = s.gaps.get(i);
                t.append(time(g.fromMs)).append(" to ").append(g.toMs == 0 ? "now" : time(g.toMs))
                        .append(", ").append(g.reason).append('\n');
            }
            t.append('\n');
        }
        t.append("Data folder: ").append(folderText);
        if (!unrestricted) t.append("\nBattery use is restricted, so Android may stop tracking.");
        details.setText(t);
    }

    private void setHealth(String text, int colour) {
        health.setText(text);
        health.setTextColor(colour);
    }

    private String time(long ms) {
        return android.text.format.DateFormat.getTimeFormat(this).format(new Date(ms));
    }

    private static String span(long ms) {
        long s = ms / 1000;
        if (s < 60) return s + " s";
        if (s < 3600) return (s / 60) + " min";
        return (s / 3600) + " h " + (s % 3600 / 60) + " min";
    }

    private Button button(LinearLayout into, String text, View.OnClickListener click) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setOnClickListener(click);
        into.addView(b, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return b;
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}

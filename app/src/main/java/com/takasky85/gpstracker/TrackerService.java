package com.takasky85.gpstracker;

import android.Manifest;
import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.hardware.TriggerEvent;
import android.hardware.TriggerEventListener;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.location.LocationRequest;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;

import com.takasky85.gpstracker.core.Fix;
import com.takasky85.gpstracker.core.LogRecord;
import com.takasky85.gpstracker.core.Summary;
import com.takasky85.gpstracker.core.TrackEngine;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.TimeZone;

/** Records in the background. All tracking state is touched only on the worker thread. */
public class TrackerService extends Service {
    static final String ACTION_START = "start";
    static final String PREF_TRACKING = "tracking";
    private static final String PREF_ALIVE = "lastAlive";
    private static final String CHANNEL = "tracking";
    private static final String ALERTS = "alerts";
    private static final int ID_TRACKING = 1, ID_ALERT = 2;
    private static final long BATCH_MS = 60_000;
    private static final long WATCH_MS = 2 * 60_000;
    private static final long CHECK_MS = 5 * 60_000;
    private static final long MOTION_PROBE_MS = 60_000, CHECK_PROBE_MS = 45_000;
    private static final long HOUSEKEEPING_MS = 10 * 60_000;

    /** What the screen shows. Replaced as a whole, never edited after publishing. */
    static final class Status {
        TrackEngine.State state;
        String pauseReason = "";
        String problem;          // null when all is well
        long lastFixElapsed;     // 0 = none yet
        double lastAccuracy;
        int intervalSeconds, kept, rejected, marks, batteryUsed, unsaved;
        double metres;
        long trackingMs;
        List<Summary.Gap> gaps = new ArrayList<>();
    }

    private static volatile TrackerService instance;
    static volatile Status status;
    static volatile boolean screenVisible;

    static TrackerService running() { return instance; }

    private HandlerThread thread;
    private Handler worker;
    private LocationManager locations;
    private SensorManager sensors;
    private Sensor motionSensor;
    private PowerManager.WakeLock wakeLock;
    private Store store;
    private SharedPreferences prefs;

    private TrackEngine engine;
    private Summary summary = new Summary();
    private String day;
    private final List<LogRecord> unsaved = new ArrayList<>();
    private String storageProblem, locationProblem;
    private int intervalSeconds = 5;
    private String gpsConfig = "off";
    private boolean batched, motionArmed, stopping, motionProbe, lostSignalAlerted;
    private Fix lastFix;
    private long lastHousekeeping, lastNotification, lastCheck, awakeUntil;
    private boolean alarmSet;
    private TrackEngine.State alarmState;
    private String notificationText = "";
    private Runnable afterFlush;

    private final Runnable flushTimeout = this::flushDone;
    private final Runnable probeTimeout = this::finishProbe;

    private final LocationListener listener = new LocationListener() {
        @Override
        public void onLocationChanged(Location l) {
            if (engine == null) return;
            accept(l);
            update();
        }

        // Android 12+ hands over a whole batch at once, so save it in one go.
        public void onLocationChanged(List<Location> batch) {
            if (engine == null) return;
            for (Location l : batch) accept(l);
            update();
        }

        private void accept(Location l) {
            Fix f = new Fix(l.getElapsedRealtimeNanos() / 1_000_000, l.getTime(),
                    l.getLatitude(), l.getLongitude(),
                    l.hasAltitude() ? l.getAltitude() : Double.NaN,
                    l.hasAccuracy() ? l.getAccuracy() : 999,
                    l.hasSpeed() ? l.getSpeed() : Double.NaN);
            lastFix = f;
            locationProblem = null;
            if (f.accuracy <= TrackEngine.USABLE_ACCURACY_M && lostSignalAlerted) {
                lostSignalAlerted = false;
                getSystemService(NotificationManager.class).cancel(ID_ALERT);
            }
            engine.onFix(f);
            if (engine.clearlyInPlace() && !motionProbe) {
                engine.endProbe(now());
                releaseSoon();
            }
        }

        // Called by Android 12+ once batched fixes have all been delivered.
        public void onFlushComplete(int requestCode) {
            flushDone();
        }

        // The three below must exist on Android 8-10.
        @Override
        public void onStatusChanged(String provider, int s, Bundle extras) {}

        @Override
        public void onProviderEnabled(String provider) {
            if (engine == null) return;
            locationProblem = null;
            update();
        }

        @Override
        public void onProviderDisabled(String provider) {
            if (engine == null) return;
            locationProblem = "Location is turned off";
            LogRecord r = new LogRecord(LogRecord.Type.GAP, System.currentTimeMillis());
            r.note = "location off";
            add(r);
            update();
        }
    };

    private final TriggerEventListener motionListener = new TriggerEventListener() {
        @Override
        public void onTrigger(TriggerEvent event) {
            keepAwake(10_000);
            worker.post(() -> {
                motionArmed = false;
                if (engine != null && !stopping) probe(true);
            });
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        thread = new HandlerThread("tracker");
        thread.start();
        worker = new Handler(thread.getLooper());
        locations = getSystemService(LocationManager.class);
        sensors = getSystemService(SensorManager.class);
        motionSensor = sensors.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION);
        wakeLock = getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GpsTracker:work");
        wakeLock.setReferenceCounted(false);
        store = Store.get(this);
        prefs = getSharedPreferences("app", MODE_PRIVATE);

        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Tracking",
                NotificationManager.IMPORTANCE_LOW));
        nm.createNotificationChannel(new NotificationChannel(ALERTS, "Problems",
                NotificationManager.IMPORTANCE_DEFAULT));
        instance = this;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            Notification n = notification("Starting");
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(ID_TRACKING, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
            } else {
                startForeground(ID_TRACKING, n);
            }
        } catch (RuntimeException e) {
            // Newer Android may refuse to restart location tracking from the background.
            store.logError("Could not run in the background", e);
            alert("Tracking stopped. Open the app to resume.");
            stopSelf();
            return START_NOT_STICKY;
        }
        worker.post(this::begin);
        return START_STICKY;
    }

    private void begin() {
        if (engine != null || stopping) return;
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED || !store.ready()) {
            alert("Tracking could not start. Open the app.");
            prefs.edit().putBoolean(PREF_TRACKING, false).apply();
            stopSelf();
            return;
        }
        store.copyCrashLog();
        intervalSeconds = store.setting("intervalSeconds", 5, 1, 60);
        engine = new TrackEngine(store.setting("pauseMinutes", 3, 1, 60) * 60_000L, now());

        boolean wasTracking = prefs.getBoolean(PREF_TRACKING, false);
        long lastAlive = prefs.getLong(PREF_ALIVE, 0);
        openDay(Store.dayOf(System.currentTimeMillis()));
        if (wasTracking && lastAlive > 0) {
            // We never saw a Stop, so the app was killed or the phone restarted.
            LogRecord gap = new LogRecord(LogRecord.Type.GAP, lastAlive);
            gap.note = "app stopped";
            add(gap);
        }
        add(new LogRecord(LogRecord.Type.START, System.currentTimeMillis()));
        prefs.edit().putBoolean(PREF_TRACKING, true).apply();
        locationProblem = locations.isProviderEnabled(LocationManager.GPS_PROVIDER)
                ? null : "Location is turned off";
        lastHousekeeping = lastCheck = now();
        update();
    }

    private synchronized void keepAwake(long ms) {
        if (wakeLock.isHeld() && now() + ms <= awakeUntil) return;
        awakeUntil = now() + ms;
        wakeLock.acquire(ms);
    }

    private synchronized void releaseSoon() {
        awakeUntil = now() + 3_000;
        wakeLock.acquire(3_000);
    }

    /** Called by the receiver, which keeps the phone awake only until it returns. */
    void onAlarm() {
        keepAwake(10_000);
        worker.post(() -> {
            if (engine == null || stopping) return;
            engine.onTick(now(), System.currentTimeMillis());
            if (engine.state() == TrackEngine.State.PAUSED && now() - lastCheck >= CHECK_MS - 5_000) {
                probe(false);
            } else {
                update();
            }
            if (now() - lastHousekeeping >= HOUSEKEEPING_MS) {
                lastHousekeeping = now();
                add(new LogRecord(LogRecord.Type.BATTERY, System.currentTimeMillis()));
                rebuild(day);
            }
            scheduleAlarm();
        });
    }

    private void probe(boolean fromMotion) {
        if (engine.state() != TrackEngine.State.PAUSED) return;
        motionProbe = fromMotion;
        lastCheck = now();
        long length = fromMotion ? MOTION_PROBE_MS : CHECK_PROBE_MS;
        keepAwake(length + 5_000);
        engine.startProbe(now());
        worker.removeCallbacks(probeTimeout);
        worker.postDelayed(probeTimeout, length);
        update();
    }

    private void finishProbe() {
        if (engine == null || engine.state() != TrackEngine.State.PROBING) return;
        // The phone is moving but there has been no usable fix for a long time.
        if (motionProbe && !engine.probeSawFix() && now() - engine.lastUsableMs() > 10 * 60_000
                && !lostSignalAlerted) {
            lostSignalAlerted = true;
            alert("Moving, but no usable GPS fix for over 10 minutes");
        }
        engine.endProbe(now());
        update();
    }

    /** Saves new records, then brings the GPS, sensor, alarm and notification up to date. */
    private void update() {
        for (LogRecord r : engine.drain()) {
            boolean paused = r.type == LogRecord.Type.PAUSE;
            add(r);
            if (paused) rebuild(day);
        }
        saveUnsaved();
        prefs.edit().putLong(PREF_ALIVE, System.currentTimeMillis()).apply();
        applyGps();

        boolean paused = engine.state() == TrackEngine.State.PAUSED;
        if (paused && motionSensor != null && !motionArmed) {
            motionArmed = sensors.requestTriggerSensor(motionListener, motionSensor);
        }
        publish();
    }

    private void applyGps() {
        TrackEngine.State s = engine.state();
        long interval, batch = 0;
        if (s == TrackEngine.State.PROBING) {
            interval = 1000;
        } else if (s == TrackEngine.State.MOVING) {
            interval = intervalSeconds * 1000L;
            // Batching lets the processor sleep. Not while someone is watching the screen.
            if (Build.VERSION.SDK_INT >= 31 && !screenVisible) batch = BATCH_MS;
        } else {
            // Without a motion sensor, keep looking once a minute.
            interval = motionSensor == null ? 60_000 : 0;
        }
        String wanted = interval == 0 ? "off" : interval + "/" + batch;
        if (wanted.equals(gpsConfig) || afterFlush != null) return;
        final long i = interval, b = batch;
        flushThen(() -> {
            gpsConfig = wanted;
            requestGps(i, b);
        });
    }

    @SuppressWarnings("MissingPermission")
    private void requestGps(long interval, long batch) {
        try {
            locations.removeUpdates(listener);
            batched = false;
            if (interval == 0) return;
            if (Build.VERSION.SDK_INT >= 31) {
                LocationRequest request = new LocationRequest.Builder(interval)
                        .setQuality(LocationRequest.QUALITY_HIGH_ACCURACY)
                        .setMinUpdateIntervalMillis(interval)
                        .setMaxUpdateDelayMillis(batch)
                        .build();
                locations.requestLocationUpdates(LocationManager.GPS_PROVIDER, request,
                        worker::post, listener);
                batched = batch > 0;
            } else {
                locations.requestLocationUpdates(LocationManager.GPS_PROVIDER, interval, 0f,
                        listener, thread.getLooper());
            }
        } catch (RuntimeException e) {
            gpsConfig = "failed";
            locationProblem = "GPS could not be started";
            store.logError("GPS request failed", e);
        }
    }

    /** Collects any fixes still waiting in the GPS chip before changing or stopping it. */
    private void flushThen(Runnable action) {
        if (Build.VERSION.SDK_INT >= 31 && batched) {
            if (afterFlush != null) {
                Runnable first = afterFlush;
                afterFlush = () -> { first.run(); action.run(); };
                return;
            }
            afterFlush = action;
            keepAwake(10_000);
            try {
                locations.requestFlush(LocationManager.GPS_PROVIDER, listener, 1);
                worker.postDelayed(flushTimeout, 2000);
                return;
            } catch (RuntimeException e) {
                afterFlush = null;
            }
        }
        action.run();
    }

    private void flushDone() {
        worker.removeCallbacks(flushTimeout);
        Runnable r = afterFlush;
        if (r == null) return;
        batched = false;
        afterFlush = null;
        r.run();
        if (engine != null && !stopping) applyGps();
    }

    private void openDay(String newDay) {
        day = newDay;
        try {
            summary = Summary.of(store.prepareRaw(day));
            storageProblem = null;
        } catch (IOException e) {
            summary = new Summary();
            storageProblem = "Cannot use the data folder";
            store.logError("Could not open the day's log", e);
        }
    }

    private void add(LogRecord r) {
        String d = Store.dayOf(r.timeMs);
        // Only move forward: a late record for yesterday stays in today's file.
        if (d.compareTo(day) > 0) {
            saveUnsaved();
            rebuild(day);
            boolean carryOn = unsaved.isEmpty();
            openDay(d);
            if (carryOn && r.type != LogRecord.Type.START) {
                LogRecord start = new LogRecord(LogRecord.Type.START, r.timeMs);
                complete(start);
                unsaved.add(start);
                summary.add(start);
            }
        }
        complete(r);
        unsaved.add(r);
        summary.add(r);
        if (r.type != LogRecord.Type.POINT && r.type != LogRecord.Type.REJECT) saveUnsaved();
    }

    private void complete(LogRecord r) {
        r.offsetMin = TimeZone.getDefault().getOffset(r.timeMs) / 60_000;
        // Battery is only noted on events happening now, not on ones dated in the past.
        if (r.type == LogRecord.Type.START || r.type == LogRecord.Type.STOP
                || r.type == LogRecord.Type.BATTERY) {
            int level = getSystemService(BatteryManager.class)
                    .getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
            if (level >= 0 && level <= 100) r.battery = level;
        }
    }

    private void saveUnsaved() {
        if (unsaved.isEmpty()) return;
        StringBuilder b = new StringBuilder();
        for (LogRecord r : unsaved) b.append(r.toCsv()).append('\n');
        try {
            if (storageProblem != null) store.prepareRaw(day);
            store.append(Store.rawName(day), b.toString());
            unsaved.clear();
            storageProblem = null;
        } catch (IOException e) {
            // Keep the records in memory and try again with the next fix.
            if (storageProblem == null) store.logError("Saving failed", e);
            storageProblem = "Cannot save to the data folder";
            while (unsaved.size() > 50_000) unsaved.remove(0);
        }
    }

    private Uri rebuild(String which) {
        saveUnsaved();
        try {
            Uri uri = store.rebuildKml(which);
            // Keeps the paired computer's copy fresh (does nothing unless paired and on WiFi).
            SyncManager.get(this).autoSoon();
            return uri;
        } catch (IOException e) {
            store.logError("KML rebuild failed", e);
            return null;
        }
    }

    private void publish() {
        Status s = new Status();
        s.state = engine.state();
        s.pauseReason = engine.pauseReason();
        s.problem = locationProblem != null ? locationProblem : storageProblem;
        if (lastFix != null) {
            s.lastFixElapsed = lastFix.elapsedMs;
            s.lastAccuracy = lastFix.accuracy;
        }
        s.intervalSeconds = intervalSeconds;
        s.kept = summary.kept;
        s.rejected = summary.rejected;
        s.marks = summary.marks;
        s.batteryUsed = summary.batteryUsed;
        s.unsaved = storageProblem != null ? unsaved.size() : 0;
        s.metres = summary.metres;
        s.trackingMs = summary.trackingMs(System.currentTimeMillis(), true);
        s.gaps = new ArrayList<>(summary.gaps);
        if (summary.openGapNow() != null) s.gaps.add(summary.openGapNow());
        status = s;

        String text;
        if (s.problem != null) {
            text = "Problem: " + s.problem;
        } else if (s.state == TrackEngine.State.PAUSED) {
            text = LogRecord.NO_SIGNAL.equals(s.pauseReason) ? "Paused (no signal)" : "Paused (still)";
        } else if (s.state == TrackEngine.State.PROBING) {
            text = "Checking for movement";
        } else if (lastFix == null || lastFix.accuracy > TrackEngine.KEEP_ACCURACY_M) {
            text = "Weak signal";
        } else {
            text = "Tracking";
        }
        // Update on a change of state, otherwise at most once a minute.
        if (!text.equals(notificationText) || now() - lastNotification >= 60_000) {
            notificationText = text;
            lastNotification = now();
            String full = text;
            if (lastFix != null) {
                full += " · last fix " + android.text.format.DateFormat.getTimeFormat(this)
                        .format(new java.util.Date(lastFix.timeMs));
            }
            getSystemService(NotificationManager.class).notify(ID_TRACKING, notification(full));
        }
        if (!alarmSet || (s.state != TrackEngine.State.PROBING && s.state != alarmState)) {
            // Just paused: the first routine check is a full interval from now.
            if (s.state == TrackEngine.State.PAUSED && alarmState == TrackEngine.State.MOVING) {
                lastCheck = now();
            }
            scheduleAlarm();
        }
    }

    private PendingIntent alarmIntent() {
        return PendingIntent.getBroadcast(this, 0, new Intent(this, AlarmReceiver.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private void scheduleAlarm() {
        alarmSet = true;
        alarmState = engine.state();
        long delay = alarmState == TrackEngine.State.PAUSED ? CHECK_MS : WATCH_MS;
        // Android may stretch this while the phone is in deep sleep.
        getSystemService(AlarmManager.class).setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP, now() + delay, alarmIntent());
    }

    private Notification notification(String text) {
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("GPS Tracker")
                .setContentText(text)
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build();
    }

    private void alert(String text) {
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        getSystemService(NotificationManager.class).notify(ID_ALERT,
                new Notification.Builder(this, ALERTS)
                        .setSmallIcon(R.drawable.ic_stat)
                        .setContentTitle("GPS Tracker")
                        .setContentText(text)
                        .setContentIntent(open)
                        .setAutoCancel(true)
                        .build());
    }

    // ---- Requests from the screen ----

    void screenChanged() {
        worker.post(() -> {
            if (engine != null && !stopping) update();
        });
    }

    void mark() {
        worker.post(() -> {
            if (engine == null || stopping) return;
            add(LogRecord.at(LogRecord.Type.MARK, System.currentTimeMillis(), lastFix));
            update();
        });
    }

    /** Brings today's KML up to date and hands its address back (null if that failed). */
    void export(java.util.function.Consumer<Uri> done) {
        worker.post(() -> {
            if (engine == null || stopping) {
                done.accept(null);
                return;
            }
            flushThen(() -> done.accept(rebuild(day)));
        });
    }

    void requestStop() {
        worker.post(() -> {
            if (stopping) return;
            stopping = true;
            prefs.edit().putBoolean(PREF_TRACKING, false).apply();
            if (engine == null) {
                stopSelf();
                return;
            }
            flushThen(() -> {
                for (LogRecord r : engine.drain()) add(r);
                add(new LogRecord(LogRecord.Type.STOP, System.currentTimeMillis()));
                rebuild(day);
                publish();
                requestGps(0, 0);
                stopForeground(true);
                stopSelf();
            });
        });
    }

    @Override
    public void onDestroy() {
        instance = null;
        worker.post(() -> {
            locations.removeUpdates(listener);
            if (motionSensor != null) sensors.cancelTriggerSensor(motionListener, motionSensor);
            getSystemService(AlarmManager.class).cancel(alarmIntent());
            engine = null;
            if (wakeLock.isHeld()) wakeLock.release();
        });
        thread.quitSafely();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private static long now() {
        return SystemClock.elapsedRealtime();
    }

    static Intent startIntent(Context c) {
        return new Intent(c, TrackerService.class).setAction(ACTION_START);
    }
}

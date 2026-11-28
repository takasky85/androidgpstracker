package com.takasky85.gpstracker;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;

import com.takasky85.gpstracker.core.SyncClient;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Keeps the day's KML files on the paired computer up to date over the home WiFi. Everything runs
 * on a short-lived worker thread; the screen reads {@link #status()}.
 */
final class SyncManager {
    interface Done {
        void done(String message);
    }

    private static final long AUTO_EVERY_MS = 3 * 60_000;

    private static SyncManager instance;

    static synchronized SyncManager get(Context c) {
        if (instance == null) instance = new SyncManager(c.getApplicationContext());
        return instance;
    }

    private final Context context;
    private final Store store;
    private final SharedPreferences prefs;
    private boolean busy;
    private long lastAuto;
    private volatile String status = "";

    private SyncManager(Context c) {
        context = c;
        store = Store.get(c);
        prefs = c.getSharedPreferences("sync", Context.MODE_PRIVATE);
    }

    boolean paired() {
        return prefs.getString("key", null) != null;
    }

    String desktopName() {
        return prefs.getString("desk_name", "the computer");
    }

    /** The result of the last attempt, for the screen. */
    String status() {
        return status;
    }

    private String phoneId() {
        String id = prefs.getString("phone_id", null);
        if (id == null) {
            id = SyncClient.randomHex(8);
            prefs.edit().putString("phone_id", id).apply();
        }
        return id;
    }

    private static String phoneName() {
        String m = Build.MODEL == null ? "Phone" : Build.MODEL;
        String maker = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER;
        return (m.toLowerCase().startsWith(maker.toLowerCase()) ? m : maker + " " + m).trim();
    }

    void forget() {
        SharedPreferences.Editor e = prefs.edit();
        for (String k : new ArrayList<>(prefs.getAll().keySet())) {
            if (!k.equals("phone_id")) e.remove(k);
        }
        e.apply();
        status = "";
    }

    /** Pairs with `d` using the code shown on the computer (call from a worker thread). */
    void pair(SyncClient.Desktop d, String code, Done done) {
        new Thread(() -> {
            String result;
            try {
                SyncClient.Pairing p = SyncClient.pair(d, phoneId(), phoneName(), code);
                prefs.edit().putString("key", p.keyHex).putString("host", d.host).putInt("port", d.port)
                        .putString("desk_id", p.desktopId).putString("desk_name", p.desktopName).apply();
                result = "Paired with " + p.desktopName;
                status = result;
            } catch (SyncClient.Refused r) {
                result = r.status == 403 ? "Wrong code, or pairing is not open on the computer" : "The computer said: " + r.getMessage();
            } catch (IOException e) {
                result = "Could not reach the computer: " + e.getMessage();
            }
            done.done(result);
        }, "sync-pair").start();
    }

    private boolean onWifi() {
        ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
        Network n = cm == null ? null : cm.getActiveNetwork();
        NetworkCapabilities caps = n == null ? null : cm.getNetworkCapabilities(n);
        return caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
    }

    /** Called after a day's KML has been rebuilt: syncs if paired, on WiFi, and not too often. */
    void autoSoon() {
        if (!paired()) return;
        synchronized (this) {
            if (busy || System.currentTimeMillis() - lastAuto < AUTO_EVERY_MS) return;
            lastAuto = System.currentTimeMillis();
        }
        if (!onWifi()) return;
        syncNow(null);
    }

    /** Sends every day file that changed since it was last sent. */
    void syncNow(Done done) {
        synchronized (this) {
            if (busy) {
                if (done != null) done.done("Already syncing");
                return;
            }
            busy = true;
        }
        new Thread(() -> {
            String result;
            try {
                result = run();
            } catch (RuntimeException e) {
                store.logError("Sync failed", e);
                result = "Sync failed: " + e.getMessage();
            }
            status = result + " (" + android.text.format.DateFormat.getTimeFormat(context).format(new java.util.Date()) + ")";
            synchronized (this) {
                busy = false;
            }
            if (done != null) done.done(status);
        }, "sync").start();
    }

    private static String stamp(Store.KmlFile f) {
        return f.size + ":" + f.modified;
    }

    private String run() {
        if (!paired()) return "Not paired with a computer";
        List<Store.KmlFile> files;
        try {
            files = store.listKml();
        } catch (IOException e) {
            return "Cannot read the data folder";
        }
        List<Store.KmlFile> todo = new ArrayList<>();
        for (Store.KmlFile f : files) {
            if (!stamp(f).equals(prefs.getString("sent." + f.name, ""))) todo.add(f);
        }
        if (todo.isEmpty()) return "Everything is already on " + desktopName();
        String key = prefs.getString("key", "");
        String id = phoneId();
        int sent = 0;
        boolean searched = false;
        for (Store.KmlFile f : todo) {
            byte[] data;
            try {
                String text = store.read(f.name);
                if (text == null) continue;
                data = text.getBytes(StandardCharsets.UTF_8);
            } catch (IOException e) {
                continue;
            }
            long version = f.modified > 0 ? f.modified / 1000 : System.currentTimeMillis() / 1000;
            while (true) {
                try {
                    SyncClient.put(prefs.getString("host", ""), prefs.getInt("port", SyncClient.PORT), id, key, f.name, version, data);
                    prefs.edit().putString("sent." + f.name, stamp(f)).apply();
                    sent++;
                    break;
                } catch (SyncClient.Refused r) {
                    if (r.status == 401) return desktopName() + " no longer knows this phone. Pair again.";
                    return "The computer said: " + r.getMessage();
                } catch (IOException e) {
                    // The computer may have a new address on the network: look for it once.
                    if (searched || !relocate()) return "Could not reach " + desktopName() + " (is it on the same WiFi, with phone sync on?)";
                    searched = true;
                }
            }
        }
        return sent == 0 ? "Nothing to send" : "Sent " + sent + (sent == 1 ? " file" : " files") + " to " + desktopName();
    }

    /** Finds the paired computer again by its id and remembers where it is now. */
    private boolean relocate() {
        String want = prefs.getString("desk_id", "");
        List<SyncClient.Desktop> all = SyncClient.discover(2500);
        if (all.isEmpty()) all = SyncClient.scan(4000);
        for (SyncClient.Desktop d : all) {
            if (d.id.equals(want)) {
                prefs.edit().putString("host", d.host).putInt("port", d.port).apply();
                return true;
            }
        }
        return false;
    }
}

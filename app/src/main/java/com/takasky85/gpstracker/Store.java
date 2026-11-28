package com.takasky85.gpstracker;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.util.Log;

import com.takasky85.gpstracker.core.KmlBuilder;
import com.takasky85.gpstracker.core.LogRecord;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

/** All files live in a folder the user picks, so they survive an uninstall. */
final class Store {
    private static final String PREF_TREE = "tree";
    private static final String SETTINGS = "settings.properties";
    private static final String ERRORS = "app-log.txt";

    private static Store instance;

    static synchronized Store get(Context c) {
        if (instance == null) instance = new Store(c.getApplicationContext());
        return instance;
    }

    private final Context context;
    private final ContentResolver resolver;
    private final SharedPreferences prefs;
    private final Map<String, Uri> cache = new HashMap<>();

    private Store(Context c) {
        context = c;
        resolver = c.getContentResolver();
        prefs = c.getSharedPreferences("app", Context.MODE_PRIVATE);
    }

    synchronized void setFolder(Uri tree) {
        prefs.edit().putString(PREF_TREE, tree.toString()).apply();
        cache.clear();
    }

    private Uri tree() {
        String s = prefs.getString(PREF_TREE, null);
        return s == null ? null : Uri.parse(s);
    }

    synchronized boolean ready() {
        Uri t = tree();
        if (t == null) return false;
        for (UriPermission p : resolver.getPersistedUriPermissions()) {
            if (p.getUri().equals(t) && p.isWritePermission()) return true;
        }
        return false;
    }

    synchronized String folderName() {
        Uri t = tree();
        if (t == null || !ready()) return "not chosen";
        return DocumentsContract.getTreeDocumentId(t).replace("primary:", "Phone storage/");
    }

    static String dayOf(long timeMs) {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date(timeMs));
    }

    static String rawName(String day) { return "raw-" + day + ".csv"; }
    static String kmlName(String day) { return day + ".kml"; }

    /** Finds a file in the folder. Throws if the folder itself cannot be read. */
    synchronized Uri find(String name) throws IOException {
        Uri t = tree();
        if (t == null) throw new IOException("No data folder chosen");
        Uri cached = cache.get(name);
        if (cached != null) return cached;
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(
                t, DocumentsContract.getTreeDocumentId(t));
        String[] columns = {DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME};
        try (Cursor c = resolver.query(children, columns, null, null, null)) {
            if (c == null) throw new IOException("Cannot read the data folder");
            while (c.moveToNext()) {
                if (name.equals(c.getString(1))) {
                    Uri u = DocumentsContract.buildDocumentUriUsingTree(t, c.getString(0));
                    cache.put(name, u);
                    return u;
                }
            }
        } catch (RuntimeException e) {
            throw new IOException("Cannot read the data folder", e);
        }
        return null;
    }

    private Uri create(String name) throws IOException {
        Uri t = tree();
        Uri parent = DocumentsContract.buildDocumentUriUsingTree(t, DocumentsContract.getTreeDocumentId(t));
        try {
            Uri u = DocumentsContract.createDocument(resolver, parent, "application/octet-stream", name);
            if (u == null) throw new IOException("Cannot create " + name);
            cache.put(name, u);
            return u;
        } catch (RuntimeException e) {
            throw new IOException("Cannot create " + name, e);
        }
    }

    /** Returns null if the file does not exist yet. */
    synchronized String read(String name) throws IOException {
        Uri u = find(name);
        if (u == null) return null;
        try (InputStream in = resolver.openInputStream(u)) {
            if (in == null) throw new IOException("Cannot open " + name);
            return text(in);
        } catch (IOException | RuntimeException e) {
            cache.remove(name); // it may have been moved or deleted
            throw new IOException("Cannot read " + name, e);
        }
    }

    private void put(String name, String data, boolean append) throws IOException {
        Uri u = find(name);
        if (u == null) u = create(name);
        try (OutputStream o = resolver.openOutputStream(u, append ? "wa" : "wt")) {
            if (o == null) throw new IOException("Cannot open " + name);
            o.write(data.getBytes(StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            cache.remove(name);
            throw new IOException("Cannot write " + name, e);
        }
    }

    synchronized void append(String name, String data) throws IOException { put(name, data, true); }
    synchronized void write(String name, String data) throws IOException { put(name, data, false); }

    /** Opens a day's raw log: adds the header, and closes off a half-written last line. */
    synchronized String prepareRaw(String day) throws IOException {
        String name = rawName(day);
        String existing = read(name);
        if (existing == null || existing.isEmpty()) {
            append(name, LogRecord.HEADER + "\n");
            return "";
        }
        if (!existing.endsWith("\n")) append(name, "\n");
        return existing;
    }

    /** A day's KML file as it is in the folder. */
    static final class KmlFile {
        final String name;
        final long size, modified;

        KmlFile(String name, long size, long modified) {
            this.name = name;
            this.size = size;
            this.modified = modified;
        }
    }

    /** The daily track files (YYYY-MM-DD.kml) in the data folder. */
    synchronized List<KmlFile> listKml() throws IOException {
        Uri t = tree();
        if (t == null) throw new IOException("No data folder chosen");
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(
                t, DocumentsContract.getTreeDocumentId(t));
        String[] columns = {DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED};
        List<KmlFile> out = new ArrayList<>();
        try (Cursor c = resolver.query(children, columns, null, null, null)) {
            if (c == null) throw new IOException("Cannot read the data folder");
            while (c.moveToNext()) {
                String name = c.getString(0);
                if (name != null && name.matches("\\d{4}-\\d{2}-\\d{2}\\.kml")) {
                    out.add(new KmlFile(name, c.getLong(1), c.getLong(2)));
                }
            }
        } catch (RuntimeException e) {
            throw new IOException("Cannot read the data folder", e);
        }
        return out;
    }

    synchronized Uri rebuildKml(String day) throws IOException {
        String raw = read(rawName(day));
        if (raw == null) return null;
        write(kmlName(day), KmlBuilder.build("GPS track " + day, raw));
        return find(kmlName(day));
    }

    synchronized Properties settings() {
        Properties p = new Properties();
        try {
            String s = read(SETTINGS);
            if (s != null) p.load(new StringReader(s));
        } catch (IOException | IllegalArgumentException e) {
            Log.w("Store", "Settings unreadable, using defaults", e);
        }
        return p;
    }

    synchronized int setting(String key, int fallback, int min, int max) {
        try {
            int v = Integer.parseInt(settings().getProperty(key, "").trim());
            return Math.max(min, Math.min(max, v));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    synchronized void saveSetting(String key, int value) throws IOException {
        Properties p = settings();
        p.setProperty("version", "1");
        p.setProperty(key, Integer.toString(value));
        StringBuilder s = new StringBuilder();
        for (String k : p.stringPropertyNames()) s.append(k).append('=').append(p.getProperty(k)).append('\n');
        write(SETTINGS, s.toString());
    }

    synchronized void logError(String message, Throwable error) {
        Log.e("GpsTracker", message, error);
        try {
            append(ERRORS, new Date() + " " + message
                    + (error == null ? "" : "\n" + Log.getStackTraceString(error)) + "\n");
        } catch (IOException ignored) {
            // The folder itself is the problem; the status screen shows that.
        }
    }

    synchronized void copyCrashLog() {
        File f = new File(context.getFilesDir(), App.CRASH_FILE);
        if (!f.exists() || !ready()) return;
        try (InputStream in = new FileInputStream(f)) {
            append(ERRORS, text(in));
            if (!f.delete()) Log.w("Store", "Could not delete crash file");
        } catch (IOException e) {
            Log.w("Store", "Could not copy crash log", e);
        }
    }

    private static String text(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        return b.toString("UTF-8");
    }
}

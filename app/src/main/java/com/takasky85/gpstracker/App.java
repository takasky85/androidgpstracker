package com.takasky85.gpstracker;

import android.app.Application;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Date;

public class App extends Application {
    static final String CRASH_FILE = "crash.txt";

    @Override
    public void onCreate() {
        super.onCreate();
        // Keep crash details privately; they are copied to the data folder on the next start.
        final Thread.UncaughtExceptionHandler old = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try (FileOutputStream o = new FileOutputStream(new File(getFilesDir(), CRASH_FILE), true)) {
                String text = new Date() + " crash\n" + Log.getStackTraceString(error) + "\n";
                o.write(text.getBytes(StandardCharsets.UTF_8));
            } catch (Exception ignored) {
                // Nothing more can be done while crashing.
            }
            if (old != null) old.uncaughtException(thread, error);
        });
    }
}

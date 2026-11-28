package com.takasky85.gpstracker.core;

/** One position from the GPS. */
public final class Fix {
    public final long elapsedMs; // monotonic clock, used for timing decisions
    public final long timeMs;    // wall clock (UTC), written to the log
    public final double lat, lon, alt, accuracy, speed; // alt and speed may be NaN

    public Fix(long elapsedMs, long timeMs, double lat, double lon, double alt, double accuracy, double speed) {
        this.elapsedMs = elapsedMs;
        this.timeMs = timeMs;
        this.lat = lat;
        this.lon = lon;
        this.alt = alt;
        this.accuracy = accuracy;
        this.speed = speed;
    }
}

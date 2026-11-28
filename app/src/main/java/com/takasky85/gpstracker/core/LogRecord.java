package com.takasky85.gpstracker.core;

import java.util.Locale;

/** One line of the raw log: type,time,utcOffsetMin,lat,lon,alt,accuracy,speed,battery,note */
public final class LogRecord {
    public static final String HEADER =
            "type,timeMs,utcOffsetMin,lat,lon,altM,accuracyM,speedMps,battery,note";

    public enum Type { POINT, REJECT, START, STOP, PAUSE, RESUME, MARK, GAP, BATTERY }

    public static final String STILL = "still";
    public static final String NO_SIGNAL = "no signal";

    public final Type type;
    public final long timeMs;
    public int offsetMin;
    public double lat = Double.NaN, lon = Double.NaN, alt = Double.NaN;
    public double accuracy = Double.NaN, speed = Double.NaN;
    public int battery = -1;
    public String note = "";

    public LogRecord(Type type, long timeMs) {
        this.type = type;
        this.timeMs = timeMs;
    }

    public static LogRecord at(Type type, long timeMs, Fix f) {
        LogRecord r = new LogRecord(type, timeMs);
        if (f != null) {
            r.lat = f.lat;
            r.lon = f.lon;
            r.alt = f.alt;
            r.accuracy = f.accuracy;
            r.speed = f.speed;
        }
        return r;
    }

    public boolean hasPosition() {
        return !Double.isNaN(lat) && !Double.isNaN(lon);
    }

    public String toCsv() {
        return type.name() + ',' + timeMs + ',' + offsetMin + ',' + num(lat, 7) + ',' + num(lon, 7) + ','
                + num(alt, 1) + ',' + num(accuracy, 1) + ',' + num(speed, 2) + ','
                + (battery < 0 ? "" : battery) + ',' + note.replaceAll("[,\\r\\n]", " ");
    }

    private static String num(double v, int digits) {
        return Double.isNaN(v) || Double.isInfinite(v) ? "" : String.format(Locale.US, "%." + digits + "f", v);
    }

    /** Returns null for the header and for damaged lines (for example after a crash). */
    public static LogRecord parse(String line) {
        String[] p = line.split(",", -1);
        if (p.length != 10) return null;
        try {
            LogRecord r = new LogRecord(Type.valueOf(p[0]), Long.parseLong(p[1]));
            r.offsetMin = Integer.parseInt(p[2]);
            r.lat = d(p[3]);
            r.lon = d(p[4]);
            r.alt = d(p[5]);
            r.accuracy = d(p[6]);
            r.speed = d(p[7]);
            r.battery = p[8].isEmpty() ? -1 : Integer.parseInt(p[8]);
            r.note = p[9];
            return r;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static double d(String s) {
        return s.isEmpty() ? Double.NaN : Double.parseDouble(s);
    }
}

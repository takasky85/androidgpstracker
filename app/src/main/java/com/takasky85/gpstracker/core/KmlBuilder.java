package com.takasky85.gpstracker.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Turns one day's raw log into a KML file. The raw log is never changed. */
public final class KmlBuilder {
    private KmlBuilder() {}

    private static final class Stop {
        LogRecord from;
        long toMs;
    }

    public static String build(String title, String log) {
        List<List<LogRecord>> segments = new ArrayList<>();
        List<Stop> stops = new ArrayList<>();
        List<LogRecord> marks = new ArrayList<>();
        List<LogRecord> seg = new ArrayList<>();
        Stop open = null;

        for (String line : log.split("\n")) {
            LogRecord r = LogRecord.parse(line.trim());
            if (r == null) continue;
            switch (r.type) {
                case POINT:
                    if (!seg.isEmpty() && r.timeMs - seg.get(seg.size() - 1).timeMs > Summary.GAP_MS) {
                        seg = close(segments, seg);
                    }
                    seg.add(r);
                    break;
                case PAUSE:
                    if (LogRecord.STILL.equals(r.note) && r.hasPosition()) {
                        // Drop the GPS drift recorded while we were already sitting still.
                        while (!seg.isEmpty() && seg.get(seg.size() - 1).timeMs > r.timeMs) {
                            seg.remove(seg.size() - 1);
                        }
                        seg.add(r);
                        open = new Stop();
                        open.from = r;
                        stops.add(open);
                    }
                    seg = close(segments, seg);
                    break;
                case RESUME:
                    if (open != null) open.toMs = r.timeMs;
                    open = null;
                    seg = close(segments, seg);
                    if (r.hasPosition()) seg.add(r);
                    break;
                case START:
                case STOP:
                case GAP:
                    if (open != null) open.toMs = r.timeMs;
                    open = null;
                    seg = close(segments, seg);
                    break;
                case MARK:
                    if (r.hasPosition()) marks.add(r);
                    break;
                default:
                    break;
            }
        }
        close(segments, seg);

        StringBuilder k = new StringBuilder();
        k.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
         .append("<kml xmlns=\"http://www.opengis.net/kml/2.2\" xmlns:gx=\"http://www.google.com/kml/ext/2.2\">\n<Document>\n<name>")
         .append(escape(title)).append("</name>\n")
         .append("<Style id=\"track\"><LineStyle><color>ffff6600</color><width>4</width></LineStyle></Style>\n");
        int n = 0;
        for (List<LogRecord> s : segments) {
            LogRecord a = s.get(0), b = s.get(s.size() - 1);
            k.append("<Placemark><name>Track ").append(++n).append(' ').append(clock(a, a.timeMs))
             .append('-').append(clock(b, b.timeMs)).append("</name><styleUrl>#track</styleUrl>")
             .append("<gx:Track>\n");
            // one time (UTC) for every point, so a viewer can replay the walk and work out speeds
            for (LogRecord r : s) k.append("<when>").append(utc(r.timeMs)).append("</when>\n");
            for (LogRecord r : s) k.append("<gx:coord>").append(coordSpaced(r)).append("</gx:coord>\n");
            k.append("</gx:Track></Placemark>\n");
        }
        for (Stop s : stops) {
            String name = "Stop " + clock(s.from, s.from.timeMs)
                    + (s.toMs > 0 ? "-" + clock(s.from, s.toMs) : "");
            point(k, name, s.from);
        }
        for (LogRecord m : marks) {
            point(k, "Something's wrong " + clock(m, m.timeMs), m);
        }
        return k.append("</Document>\n</kml>\n").toString();
    }

    /** A line needs at least two points. */
    private static List<LogRecord> close(List<List<LogRecord>> all, List<LogRecord> seg) {
        if (seg.size() >= 2) all.add(seg);
        return new ArrayList<>();
    }

    private static void point(StringBuilder k, String name, LogRecord r) {
        k.append("<Placemark><name>").append(escape(name)).append("</name><Point><coordinates>")
         .append(coord(r)).append("</coordinates></Point></Placemark>\n");
    }

    /** "2026-11-28T16:12:03Z": the moment in UTC, to the second. */
    static String utc(long timeMs) {
        return java.time.Instant.ofEpochSecond(Math.floorDiv(timeMs, 1000L)).toString();
    }

    /** The point as `gx:coord` wants it: longitude latitude [altitude], separated by spaces. */
    private static String coordSpaced(LogRecord r) {
        return coord(r).replace(',', ' ');
    }

    private static String coord(LogRecord r) {
        String c = String.format(Locale.US, "%.7f,%.7f", r.lon, r.lat);
        return Double.isNaN(r.alt) ? c : c + String.format(Locale.US, ",%.1f", r.alt);
    }

    /** Local time of day, using the offset the phone had when the record was made. */
    public static String clock(LogRecord r, long timeMs) {
        long minutes = Math.floorMod((timeMs / 60000) + r.offsetMin, 24 * 60);
        return String.format(Locale.US, "%02d:%02d", minutes / 60, minutes % 60);
    }

    private static String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}

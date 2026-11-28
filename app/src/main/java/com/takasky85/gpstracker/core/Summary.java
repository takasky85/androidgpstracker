package com.takasky85.gpstracker.core;

import java.util.ArrayList;
import java.util.List;

/** Running totals for one day, built from the raw log. */
public final class Summary {
    public static final long GAP_MS = 120_000;

    public static final class Gap {
        public final long fromMs, toMs; // toMs 0 = not over yet
        public final String reason;
        Gap(long fromMs, long toMs, String reason) {
            this.fromMs = fromMs;
            this.toMs = toMs;
            this.reason = reason;
        }
    }

    public int kept, rejected, marks, batteryUsed;
    public double metres;
    public final List<Gap> gaps = new ArrayList<>();

    private LogRecord last;           // previous kept point in the current segment
    private final List<double[]> trail = new ArrayList<>(); // time, distance so far
    private long openGapFrom;
    private String openGapReason;
    private long sessionFrom, lastSeen, closedMs;
    private int lastBattery = -1;
    private boolean inSession;

    public static Summary of(String log) {
        Summary s = new Summary();
        for (String line : log.split("\n")) {
            LogRecord r = LogRecord.parse(line.trim());
            if (r != null) s.add(r);
        }
        return s;
    }

    public void add(LogRecord r) {
        if (r.battery >= 0 && inSession && r.type != LogRecord.Type.START) {
            if (lastBattery > r.battery) batteryUsed += lastBattery - r.battery;
            lastBattery = r.battery;
        }
        switch (r.type) {
            case START:
                // A session with no Stop (app killed) ends at the last thing it logged.
                if (inSession) closedMs += Math.max(0, lastSeen - sessionFrom);
                inSession = true;
                sessionFrom = r.timeMs;
                lastBattery = r.battery;
                last = null;
                break;
            case STOP:
                if (inSession) closedMs += Math.max(0, r.timeMs - sessionFrom);
                inSession = false;
                last = null;
                closeGap(r.timeMs);
                break;
            case POINT:
                kept++;
                closeGap(r.timeMs);
                if (last != null) {
                    if (r.timeMs - last.timeMs > GAP_MS) {
                        gaps.add(new Gap(last.timeMs, r.timeMs, "poor signal"));
                    } else {
                        metres += Geo.metres(last.lat, last.lon, r.lat, r.lon);
                    }
                }
                last = r;
                trail.add(new double[] {r.timeMs, metres});
                break;
            case REJECT:
                rejected++;
                break;
            case PAUSE:
                if (LogRecord.NO_SIGNAL.equals(r.note)) openGap(r.timeMs, LogRecord.NO_SIGNAL);
                if (LogRecord.STILL.equals(r.note)) {
                    // GPS drift while sitting does not count as distance travelled.
                    for (int i = trail.size() - 1; i >= 0; i--) {
                        if (trail.get(i)[0] <= r.timeMs) {
                            metres = trail.get(i)[1];
                            break;
                        }
                    }
                }
                trail.clear();
                last = null;
                break;
            case RESUME:
                closeGap(r.timeMs);
                last = r.hasPosition() ? r : null;
                break;
            case GAP:
                openGap(r.timeMs, r.note);
                last = null;
                break;
            case MARK:
                marks++;
                break;
            default:
                break;
        }
        lastSeen = Math.max(lastSeen, r.timeMs);
    }

    /** Time spent tracking, including pauses. */
    public long trackingMs(long nowMs, boolean running) {
        if (!inSession) return closedMs;
        return closedMs + Math.max(0, (running ? nowMs : lastSeen) - sessionFrom);
    }

    public Gap openGapNow() {
        return openGapReason == null ? null : new Gap(openGapFrom, 0, openGapReason);
    }

    private void openGap(long from, String reason) {
        if (openGapReason != null) return;
        openGapFrom = from;
        openGapReason = reason;
    }

    private void closeGap(long to) {
        if (openGapReason == null) return;
        gaps.add(new Gap(openGapFrom, to, openGapReason));
        openGapReason = null;
    }
}

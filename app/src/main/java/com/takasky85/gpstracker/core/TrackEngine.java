package com.takasky85.gpstracker.core;

import java.util.ArrayList;
import java.util.List;

/**
 * Decides which fixes to keep and when the GPS can be switched off.
 * No Android code in here, so it can be tested on any computer.
 */
public final class TrackEngine {
    public enum State { MOVING, PAUSED, PROBING }

    public static final double KEEP_ACCURACY_M = 60;     // drawn on the track (between tall buildings most fixes are 30-60 m)
    public static final double WEAK_SIGNAL_M = 30;       // worse than this is shown as a weak signal
    public static final double USABLE_ACCURACY_M = 60;   // good enough to judge movement
    public static final double MOVE_RADIUS_M = 25;
    public static final double MAX_SPEED_MPS = 340;      // faster than an airliner = bad fix
    public static final long NO_SIGNAL_MS = 5 * 60_000L;

    private long pauseDelayMs;
    private State state = State.MOVING;
    private String pauseReason = "";
    private Fix anchor;            // last place real movement was seen
    private Fix lastKept;
    private long lastUsableMs;
    private long stateSinceMs;
    private int movedHits;
    private int inPlaceHits;
    private boolean probeSawFix;
    private List<LogRecord> out = new ArrayList<>();

    public TrackEngine(long pauseDelayMs, long nowElapsedMs) {
        this.pauseDelayMs = pauseDelayMs;
        lastUsableMs = nowElapsedMs;
        stateSinceMs = nowElapsedMs;
    }

    public State state() { return state; }
    public String pauseReason() { return pauseReason; }
    public long stateSinceMs() { return stateSinceMs; }
    public long lastUsableMs() { return lastUsableMs; }
    public boolean probeSawFix() { return probeSawFix; }
    public void setPauseDelayMs(long ms) { pauseDelayMs = ms; }

    /** New log records since the last call. */
    public List<LogRecord> drain() {
        List<LogRecord> r = out;
        out = new ArrayList<>();
        return r;
    }

    public void onFix(Fix f) {
        boolean usable = f.accuracy <= USABLE_ACCURACY_M;
        if (state == State.MOVING) {
            record(f);
            if (usable) {
                lastUsableMs = f.elapsedMs;
                if (anchor == null || movedFrom(anchor, f)) anchor = f;
            }
            if (anchor != null && usable && f.elapsedMs - anchor.elapsedMs >= pauseDelayMs) {
                pause(LogRecord.STILL, anchor.timeMs, f.elapsedMs);
            }
            return;
        }
        if (!usable) return;
        lastUsableMs = f.elapsedMs;
        probeSawFix = true;
        boolean moved = anchor == null || LogRecord.NO_SIGNAL.equals(pauseReason) || movedFrom(anchor, f);
        if (moved) {
            inPlaceHits = 0;
            // Two in a row, so a single jumpy fix does not wake the tracker.
            if (++movedHits >= 2) resume(f);
        } else {
            movedHits = 0;
            inPlaceHits++;
        }
    }

    /** Called now and then, even when no fixes arrive. */
    public void onTick(long nowElapsedMs, long nowTimeMs) {
        if (state == State.MOVING && nowElapsedMs - lastUsableMs >= NO_SIGNAL_MS) {
            long lostAt = nowTimeMs - (nowElapsedMs - lastUsableMs);
            pause(LogRecord.NO_SIGNAL, lostAt, nowElapsedMs);
        }
    }

    /** Turn the GPS on briefly to see whether we have moved. */
    public void startProbe(long nowElapsedMs) {
        if (state != State.PAUSED) return;
        state = State.PROBING;
        stateSinceMs = nowElapsedMs;
        movedHits = 0;
        inPlaceHits = 0;
        probeSawFix = false;
    }

    /** True when a routine check has clearly found us in the same place. */
    public boolean clearlyInPlace() {
        return state == State.PROBING && inPlaceHits >= 3;
    }

    public void endProbe(long nowElapsedMs) {
        if (state != State.PROBING) return;
        state = State.PAUSED;
        stateSinceMs = nowElapsedMs;
    }

    private static boolean movedFrom(Fix from, Fix to) {
        return Geo.metres(from.lat, from.lon, to.lat, to.lon) > Math.max(MOVE_RADIUS_M, to.accuracy);
    }

    private void record(Fix f) {
        boolean good = f.accuracy <= KEEP_ACCURACY_M;
        String why = good ? "" : "inaccurate";
        if (good && lastKept != null) {
            double seconds = Math.max(1, f.elapsedMs - lastKept.elapsedMs) / 1000.0;
            if (seconds < 600
                    && Geo.metres(lastKept.lat, lastKept.lon, f.lat, f.lon) / seconds > MAX_SPEED_MPS) {
                good = false;
                why = "jump";
            }
        }
        LogRecord r = LogRecord.at(good ? LogRecord.Type.POINT : LogRecord.Type.REJECT, f.timeMs, f);
        r.note = why;
        out.add(r);
        if (good) lastKept = f;
    }

    private void pause(String reason, long sinceTimeMs, long nowElapsedMs) {
        state = State.PAUSED;
        pauseReason = reason;
        stateSinceMs = nowElapsedMs;
        movedHits = 0;
        LogRecord r = LogRecord.at(LogRecord.Type.PAUSE, sinceTimeMs, anchor);
        r.note = reason;
        out.add(r);
    }

    private void resume(Fix f) {
        // After a "still" stop the new track starts at the stop. After lost signal it does not.
        LogRecord r = LogRecord.at(LogRecord.Type.RESUME, f.timeMs,
                LogRecord.STILL.equals(pauseReason) ? anchor : null);
        r.note = pauseReason;
        out.add(r);
        state = State.MOVING;
        stateSinceMs = f.elapsedMs;
        pauseReason = "";
        anchor = f;
        record(f);
    }
}

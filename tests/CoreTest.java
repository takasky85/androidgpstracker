import com.takasky85.gpstracker.core.*;
import java.util.List;

/** Plain-Java tests for the tracking logic. Run: sh tests/run.sh */
public class CoreTest {
    static int checks;
    static final StringBuilder log = new StringBuilder(LogRecord.HEADER + "\n");
    static final long T0 = 1_795_000_000_000L;

    static void check(boolean ok, String what) {
        checks++;
        if (!ok) throw new AssertionError(what);
    }

    static Fix fix(long sec, double northM, double acc) {
        return new Fix(sec * 1000, T0 + sec * 1000, 37.77 + northM / 111_195.0, -122.42, 10, acc, 1.4);
    }

    static void save(TrackEngine e) {
        for (LogRecord r : e.drain()) log.append(r.toCsv()).append('\n');
    }

    static int count(List<LogRecord> l, LogRecord.Type t) {
        int n = 0;
        for (LogRecord r : l) if (r.type == t) n++;
        return n;
    }

    public static void main(String[] args) throws Exception {
        TrackEngine e = new TrackEngine(180_000, 0);
        LogRecord start = new LogRecord(LogRecord.Type.START, T0);
        start.battery = 80;
        log.append(start.toCsv()).append('\n');

        // Walk 100 s north, never pausing.
        for (int s = 0; s <= 100; s += 5) e.onFix(fix(s, s * 1.4, 5));
        check(e.state() == TrackEngine.State.MOVING, "walking stays on");
        save(e);

        // Bad accuracy and an impossible jump are logged but rejected.
        e.onFix(fix(105, 147, 75));
        e.onFix(fix(110, 9000, 5));
        List<LogRecord> r = e.drain();
        check(count(r, LogRecord.Type.REJECT) == 2, "two rejects");
        // A fix 45 m out (typical between tall buildings) is kept now (a separate engine, so the walk below is as before).
        TrackEngine wide = new TrackEngine(180_000, 0);
        wide.onFix(fix(0, 0, 45));
        check(count(wide.drain(), LogRecord.Type.POINT) == 1, "a 45 m fix is kept");
        for (LogRecord x : r) log.append(x.toCsv()).append('\n');

        // Sit at 140 m with a few metres of drift: pauses after 3 minutes.
        int s = 115;
        while (e.state() == TrackEngine.State.MOVING && s < 600) {
            e.onFix(fix(s, 140 + (s % 3) * 3, 8));
            s += 5;
        }
        check(e.state() == TrackEngine.State.PAUSED, "pauses when still");
        check(e.pauseReason().equals(LogRecord.STILL), "reason still");
        check(s > 270 && s < 320, "pause timing " + s);
        save(e);

        // A check in the same place stays paused.
        e.startProbe(600_000);
        for (int i = 0; i < 3; i++) e.onFix(fix(601 + i, 141, 6));
        check(e.clearlyInPlace(), "in place");
        e.endProbe(604_000);
        check(e.state() == TrackEngine.State.PAUSED, "paused again");

        // One jumpy fix does not wake it; two do.
        e.startProbe(700_000);
        e.onFix(fix(701, 220, 10));
        e.onFix(fix(702, 141, 6));
        e.onFix(fix(703, 200, 10));
        check(e.state() == TrackEngine.State.PROBING, "single jumps ignored");
        e.onFix(fix(704, 202, 10));
        check(e.state() == TrackEngine.State.MOVING, "resumes on movement");
        for (s = 710; s <= 800; s += 5) e.onFix(fix(s, 200 + (s - 704) * 1.4, 5));
        save(e);

        // Signal disappears.
        e.onTick(1_000_000, T0 + 1_000_000);
        check(e.state() == TrackEngine.State.MOVING, "short loss tolerated");
        e.onTick(1_200_000, T0 + 1_200_000);
        check(e.pauseReason().equals(LogRecord.NO_SIGNAL), "no signal pause");
        e.startProbe(1_300_000);
        e.onFix(fix(1301, 600, 8));
        e.onFix(fix(1302, 601, 8));
        e.onFix(fix(1310, 612, 8));
        check(e.state() == TrackEngine.State.MOVING, "signal back");
        save(e);

        LogRecord mark = LogRecord.at(LogRecord.Type.MARK, T0 + 1_311_000, fix(1311, 613, 8));
        log.append(mark.toCsv()).append('\n');
        LogRecord stop = new LogRecord(LogRecord.Type.STOP, T0 + 1_320_000);
        stop.battery = 77;
        log.append(stop.toCsv()).append('\n');
        log.append("POINT,123,damaged");

        Summary sum = Summary.of(log.toString());
        check(sum.batteryUsed == 3, "battery " + sum.batteryUsed);
        check(sum.rejected == 2, "rejected count");
        check(sum.marks == 1, "marks");
        check(sum.gaps.size() == 1 && sum.gaps.get(0).reason.equals(LogRecord.NO_SIGNAL), "one gap");
        check(sum.metres > 250 && sum.metres < 400, "distance " + sum.metres);
        check(sum.trackingMs(0, false) == 1_320_000, "duration");

        String csv = mark.toCsv();
        check(LogRecord.parse(csv).toCsv().equals(csv), "csv round trip");
        check(LogRecord.parse(LogRecord.HEADER) == null, "header skipped");

        // The app is killed at 60 s and restarted at 600 s.
        String killed = "START," + T0 + ",0,,,,,,90,\n"
                + "GAP," + (T0 + 60_000) + ",0,,,,,,,app stopped\n"
                + "START," + (T0 + 600_000) + ",0,,,,,,85,\n"
                + "POINT," + (T0 + 610_000) + ",0,37.7700000,-122.4200000,,5.0,,,\n"
                + "STOP," + (T0 + 660_000) + ",0,,,,,,84,\n";
        Summary k = Summary.of(killed);
        check(k.gaps.size() == 1 && k.gaps.get(0).reason.equals("app stopped"), "kill gap");
        check(k.trackingMs(0, false) == 120_000, "kill duration");
        check(k.batteryUsed == 1, "only counts while tracking");

        String kml = KmlBuilder.build("A & <B>", log.toString());
        javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(new java.io.ByteArrayInputStream(kml.getBytes("UTF-8")));
        check(kml.contains("A &amp; &lt;B&gt;"), "escaped");
        check(kml.split("<gx:Track>", -1).length - 1 == 3, "three segments");
        check(kml.contains("<when>20") && kml.contains("<gx:coord>-122"), "every point carries its time");
        check(kml.contains("<name>Stop "), "stop marker");
        check(kml.contains("Something's wrong"), "mark");
        check(!kml.contains("NaN"), "no NaN");
        if (args.length > 0) {
            java.nio.file.Files.write(java.nio.file.Paths.get(args[0]), kml.getBytes("UTF-8"));
        }
        // Phone sync: the same numbers as the desktop app's own tests, so the two stay compatible.
        check(SyncClient.hex(SyncClient.hmac("key".getBytes("UTF-8"), "The quick brown fox jumps over the lazy dog".getBytes("UTF-8")))
                .equals("f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8"), "hmac vector");
        check(SyncClient.hex(SyncClient.stretch("ABCDEFGH"))
                .equals("1ffa4f650030e42437bf4788115135ed14e6bcf58499d2713c333205777fdd0f"), "stretch vector");
        check(SyncClient.normalizeCode("abcd-ef gh").equals("ABCDEFGH"), "code typed loosely");
        SyncClient.Desktop d = SyncClient.parseHere("192.168.1.5", "RMAPS1 HERE 47680 0011223344556677 JOHN PC");
        check(d != null && d.port == 47680 && d.name.equals("JOHN PC") && d.id.equals("0011223344556677"), "answer parsed");
        check(SyncClient.parseHere("x", "hello") == null && SyncClient.parseHere("x", "RMAPS1 HERE nope id") == null, "junk ignored");
        System.out.println("All " + checks + " checks passed");
    }
}

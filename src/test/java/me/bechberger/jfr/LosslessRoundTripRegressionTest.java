package me.bechberger.jfr;

import static org.junit.jupiter.api.Assertions.*;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.locks.LockSupport;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;
import me.bechberger.JFRReader;
import me.bechberger.condensed.CondensedInputStream;
import me.bechberger.condensed.CondensedOutputStream;
import me.bechberger.condensed.Message.StartMessage;
import me.bechberger.condensed.ReadStruct;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regressions found while using lossless .cjfr as a rolling store (segments cut from JMX snapshots,
 * merged and inflated again for exact time slices).
 */
public class LosslessRoundTripRegressionTest {

    @Name("test.Tick")
    static class Tick extends Event {
        int n;
    }

    @TempDir Path dir;

    /** Ticks and parks without a blocker (parkedClass == null), about 1.5 s. */
    private Path record() throws Exception {
        return record(true);
    }

    private Path record(boolean parks) throws Exception {
        Path jfr = dir.resolve("rec.jfr");
        try (var r = new Recording()) {
            r.enable("test.Tick");
            if (parks) {
                r.enable("jdk.ThreadPark").withThreshold(Duration.ZERO).withStackTrace();
            }
            r.start();
            for (int i = 0; i < 150; i++) {
                var t = new Tick();
                t.n = i;
                t.commit();
                LockSupport.parkNanos(10_000_000); // no blocker: parkedClass is null
            }
            r.stop();
            r.dump(jfr);
        }
        return jfr;
    }

    private static Path condense(Path jfr, Path cjfr) throws Exception {
        try (OutputStream os = Files.newOutputStream(cjfr);
                var out =
                        new CondensedOutputStream(
                                os,
                                new StartMessage(
                                        me.bechberger.jfr.cli.Constants.FORMAT_VERSION,
                                        "test",
                                        "0",
                                        Configuration.LOSSLESS.name(),
                                        me.bechberger.condensed.Compression.DEFAULT))) {
            var w = new BasicJFRWriter(out, Configuration.LOSSLESS);
            w.processJFRFile(jfr);
            w.close();
        }
        return cjfr;
    }

    private static long count(Path jfr, String type) throws Exception {
        long n = 0;
        try (var rf = new RecordingFile(jfr)) {
            while (rf.hasMoreEvents()) {
                if (rf.readEvent().getEventType().getName().equals(type)) {
                    n++;
                }
            }
        }
        return n;
    }

    private static long nullBlockerParks(Path jfr) throws Exception {
        long n = 0;
        try (var rf = new RecordingFile(jfr)) {
            while (rf.hasMoreEvents()) {
                var e = rf.readEvent();
                if (e.getEventType().getName().equals("jdk.ThreadPark")
                        && e.getValue("parkedClass") == null) {
                    n++;
                }
            }
        }
        return n;
    }

    /** RecordingFile.write (JDK 19+), called reflectively: the library targets Java 17. */
    private static void write(
            Path from, Path to, java.util.function.Predicate<jdk.jfr.consumer.RecordedEvent> filter)
            throws Exception {
        java.lang.reflect.Method m;
        try {
            m =
                    RecordingFile.class.getMethod(
                            "write", Path.class, java.util.function.Predicate.class);
        } catch (NoSuchMethodException e) {
            org.junit.jupiter.api.Assumptions.abort("needs JDK 19+ (RecordingFile.write)");
            return;
        }
        try (var rf = new RecordingFile(from)) {
            m.invoke(rf, to, filter);
        }
    }

    private Path inflate(Path cjfr, String name) throws Exception {
        Path out = dir.resolve(name);
        try (var in = new CondensedInputStream(Files.newInputStream(cjfr))) {
            WritingJFRReader.toJFRFile(new BasicJFRReader(in), out);
        }
        return out;
    }

    /**
     * Lossless mode combines jdk.ThreadPark keyed by parkedClass, which is null for a park without
     * a blocker. Rebuilding the key/value entries used Map.entry, which rejects null:
     * NullPointerException in ReadList.asMapEntryList while inflating.
     */
    @Test
    public void threadParkWithoutBlockerSurvivesALosslessRoundTrip() throws Exception {
        Path jfr = record();
        long parks = nullBlockerParks(jfr);
        assertTrue(parks > 0, "the recording must contain parks without a blocker");
        Path back = inflate(condense(jfr, dir.resolve("rec.cjfr")), "back.jfr");
        assertEquals(parks, nullBlockerParks(back));
        assertEquals(count(jfr, "test.Tick"), count(back, "test.Tick"));
    }

    /**
     * Files condensed from consecutive time ranges of one JFR chunk share the chunk's start time
     * and the configuration. CombiningJFRReader treated them as duplicates and silently kept only
     * the first one.
     */
    @Test
    public void combiningKeepsFilesCutFromTheSameChunk() throws Exception {
        Path jfr = record(false);
        Instant mid;
        try (var rf = new RecordingFile(jfr)) {
            Instant first = null;
            Instant last = null;
            while (rf.hasMoreEvents()) {
                var e = rf.readEvent();
                if (e.getEventType().getName().equals("test.Tick")) {
                    first = first == null ? e.getEndTime() : first;
                    last = e.getEndTime();
                }
            }
            mid = first.plus(Duration.between(first, last).dividedBy(2));
        }
        Path a = dir.resolve("a.jfr");
        Path b = dir.resolve("b.jfr");
        write(jfr, a, e -> e.getEndTime().isBefore(mid));
        write(jfr, b, e -> !e.getEndTime().isBefore(mid));
        Path ca = condense(a, dir.resolve("a.cjfr"));
        Path cb = condense(b, dir.resolve("b.cjfr"));
        assertTrue(count(a, "test.Tick") > 0 && count(b, "test.Tick") > 0);

        Path both = dir.resolve("both.jfr");
        WritingJFRReader.toJFRFile(CombiningJFRReader.fromPaths(List.of(ca, cb)), both);
        assertEquals(count(jfr, "test.Tick"), count(both, "test.Tick"));

        // the same file twice is still a duplicate
        Path copy = Files.copy(ca, dir.resolve("a-copy.cjfr"));
        Path twice = dir.resolve("twice.jfr");
        WritingJFRReader.toJFRFile(CombiningJFRReader.fromPaths(List.of(ca, copy)), twice);
        assertEquals(count(a, "test.Tick"), count(twice, "test.Tick"));
    }

    /**
     * The JMC writer's chunk merging thread was not a daemon and is only stopped by close(): a
     * failure while inflating left it running and the JVM never exited. A failed inflate must also
     * not leave its temporary file behind.
     */
    @Test
    public void aFailedInflateLeavesNoThreadAndNoTempFile() throws Exception {
        Path cjfr = condense(record(), dir.resolve("rec.cjfr"));
        var nonDaemonBefore = nonDaemonThreads();
        Path tmpDir = Path.of(System.getProperty("java.io.tmpdir"));
        long before;
        try (var s = Files.list(tmpDir)) {
            before = s.filter(p -> p.getFileName().toString().startsWith("recording")).count();
        }
        try (var in = new CondensedInputStream(Files.newInputStream(cjfr))) {
            var real = new BasicJFRReader(in);
            JFRReader failing =
                    new JFRReader() {
                        int n;

                        @Override
                        public ReadStruct readNextEvent() {
                            if (++n > 5) {
                                throw new IllegalStateException("boom");
                            }
                            return real.readNextEvent();
                        }

                        @Override
                        public me.bechberger.condensed.Message.StartMessage getStartMessage() {
                            return real.getStartMessage();
                        }

                        @Override
                        public Instant getStartTime() {
                            return real.getStartTime();
                        }

                        @Override
                        public Instant getEndTime() {
                            return real.getEndTime();
                        }

                        @Override
                        public CondensedInputStream getInputStream() {
                            return real.getInputStream();
                        }
                    };
            var e =
                    assertThrows(
                            IllegalStateException.class,
                            () -> WritingJFRReader.toJFRFile(failing, dir.resolve("x.jfr")));
            assertEquals("boom", e.getMessage());
        }
        var leftOver = nonDaemonThreads();
        leftOver.removeAll(nonDaemonBefore);
        assertEquals(
                java.util.Set.of(),
                leftOver.stream().map(Thread::getName).collect(java.util.stream.Collectors.toSet()),
                "threads that would keep the JVM alive");
        try (var s = Files.list(tmpDir)) {
            assertEquals(
                    before,
                    s.filter(p -> p.getFileName().toString().startsWith("recording")).count());
        }
    }

    private static java.util.Set<Thread> nonDaemonThreads() {
        var out = new java.util.HashSet<Thread>();
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (t.isAlive() && !t.isDaemon()) {
                out.add(t);
            }
        }
        return out;
    }

    /**
     * condensed-data's patched JMC writer classes are shadowed when the stock flightrecorder.writer
     * jar comes first on the class path; that used to fail midway with NoSuchMethodError.
     */
    @Test
    public void aShadowedJmcWriterIsReportedUpFront() {
        WritingJFRReader.requirePatchedJmcWriter(
                org.openjdk.jmc.flightrecorder.writer.RecordingImpl.class);
        var e =
                assertThrows(
                        IllegalStateException.class,
                        () -> WritingJFRReader.requirePatchedJmcWriter(Object.class));
        assertTrue(e.getMessage().contains("put condensed-data before"), e.getMessage());
    }
}

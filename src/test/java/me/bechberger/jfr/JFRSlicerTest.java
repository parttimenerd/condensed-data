package me.bechberger.jfr;

import static org.junit.jupiter.api.Assertions.*;

import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Predicate;
import jdk.jfr.AnnotationElement;
import jdk.jfr.Event;
import jdk.jfr.EventFactory;
import jdk.jfr.Name;
import jdk.jfr.Recording;
import jdk.jfr.ValueDescriptor;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import me.bechberger.condensed.CondensedOutputStream;
import me.bechberger.condensed.Message.StartMessage;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class JFRSlicerTest {

    @Name("test.SliceTick")
    static class Tick extends Event {
        int n;
    }

    /** beginChunk events, in the fallback list */
    private static final Set<String> CONTEXT =
            Set.of("jdk.JVMInformation", "jdk.OSInformation", "jdk.InitialSystemProperty");

    /** everyChunk event that is not in the fallback list: found via its period setting */
    private static final String EVERY_CHUNK = "jdk.ThreadAllocationStatistics";

    @TempDir Path dir;

    private Path jfr;

    /** start times of the ticks, by n */
    private List<Instant> ticks;

    @BeforeEach
    void record() throws Exception {
        jfr = dir.resolve("rec.jfr");
        try (var r = new Recording()) {
            r.enable("test.SliceTick");
            for (String type : CONTEXT) {
                r.enable(type).with("period", "beginChunk");
            }
            r.enable(EVERY_CHUNK).with("period", "everyChunk");
            r.enable("jdk.ActiveSetting");
            r.start();
            for (int i = 0; i < 100; i++) {
                var t = new Tick();
                t.n = i;
                t.commit();
                LockSupport.parkNanos(5_000_000);
            }
            r.stop();
            r.dump(jfr);
        }
        ticks = startTimes(jfr);
        assertEquals(100, ticks.size());
    }

    private static List<RecordedEvent> events(Path file, String type) throws Exception {
        var result = new ArrayList<RecordedEvent>();
        try (var rf = new RecordingFile(file)) {
            while (rf.hasMoreEvents()) {
                var e = rf.readEvent();
                if (e.getEventType().getName().equals(type)) {
                    result.add(e);
                }
            }
        }
        return result;
    }

    /** numbers of the ticks in file order */
    private static List<Integer> tickNumbers(Path file) throws Exception {
        return events(file, "test.SliceTick").stream().map(e -> e.getInt("n")).toList();
    }

    /** start times of the ticks, by number */
    private static List<Instant> startTimes(Path file) throws Exception {
        return events(file, "test.SliceTick").stream()
                .sorted(java.util.Comparator.comparingInt(e -> e.getInt("n")))
                .map(RecordedEvent::getStartTime)
                .toList();
    }

    private static List<Integer> range(int fromInclusive, int toExclusive) {
        var result = new ArrayList<Integer>();
        for (int i = fromInclusive; i < toExclusive; i++) {
            result.add(i);
        }
        return result;
    }

    /** RecordingFile.write (JDK 19+), called reflectively: the library targets Java 17. */
    private static void write(Path from, Path to, Predicate<RecordedEvent> filter)
            throws Exception {
        java.lang.reflect.Method m;
        try {
            m = RecordingFile.class.getMethod("write", Path.class, Predicate.class);
        } catch (NoSuchMethodException e) {
            Assumptions.abort("needs JDK 19+ (RecordingFile.write)");
            return;
        }
        try (var rf = new RecordingFile(from)) {
            m.invoke(rf, to, filter);
        }
    }

    private Path condense(Path jfr) throws Exception {
        Path cjfr = dir.resolve(jfr.getFileName().toString().replace(".jfr", ".cjfr"));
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

    private static boolean isContext(RecordedEvent e) {
        String name = e.getEventType().getName();
        return CONTEXT.contains(name) || name.equals(EVERY_CHUNK) || name.contains("Setting");
    }

    /** Two files cut from one chunk at tick 50, the chunk's context events are in the first */
    private List<Path> split() throws Exception {
        return split(false);
    }

    /**
     * Two files cut from one chunk at tick 50, the second one also holds the context events if
     * {@code contextInBoth}
     */
    private List<Path> split(boolean contextInBoth) throws Exception {
        Path a = dir.resolve("a.jfr");
        Path b = dir.resolve("b.jfr");
        Instant mid = ticks.get(50);
        write(jfr, a, e -> e.getStartTime().isBefore(mid));
        write(jfr, b, e -> !e.getStartTime().isBefore(mid) || (contextInBoth && isContext(e)));
        return List.of(a, b);
    }

    private int slices = 0;

    private Path slice(List<Path> inputs, Instant from, Instant to) {
        Path out = dir.resolve("slice" + slices++ + ".jfr");
        JFRSlicer.slice(inputs, from, to, out);
        return out;
    }

    @Test
    void sliceOfTwoConsecutiveCondensedFilesCutFromOneChunk() throws Exception {
        var parts = split();
        Path out =
                slice(
                        List.of(condense(parts.get(0)), condense(parts.get(1))),
                        ticks.get(30),
                        ticks.get(70));
        assertEquals(range(30, 70), tickNumbers(out));
    }

    @Test
    void sliceOfAJfrAndACjfrFile() throws Exception {
        var parts = split();
        Path out =
                slice(List.of(parts.get(0), condense(parts.get(1))), ticks.get(45), ticks.get(55));
        assertEquals(range(45, 55), tickNumbers(out));
    }

    @Test
    void requestFarBeyondTheDataIsClampedToTheDataSpan() throws Exception {
        Path wide = slice(List.of(jfr), Instant.EPOCH, Instant.now().plus(Duration.ofDays(1)));
        Path tight = slice(List.of(jfr), ticks.get(0), ticks.get(99).plusNanos(1));
        assertEquals(range(0, 100), tickNumbers(wide));
        assertEquals(tickNumbers(tight), tickNumbers(wide));
        var wideEvents = events(wide, "test.SliceTick");
        var first = wideEvents.get(0).getStartTime();
        var last = wideEvents.get(wideEvents.size() - 1).getStartTime();
        Instant chunkStart;
        Duration chunkDuration;
        try (var raf = new RandomAccessFile(wide.toFile(), "r")) {
            raf.seek(32);
            chunkStart = Instant.ofEpochSecond(0, raf.readLong());
            chunkDuration = Duration.ofNanos(raf.readLong());
        }
        var chunkEnd = chunkStart.plus(chunkDuration);
        assertFalse(chunkStart.isAfter(first));
        assertFalse(chunkEnd.isBefore(last));
        assertTrue(chunkDuration.compareTo(Duration.ofMinutes(5)) < 0);
        assertTrue(chunkStart.isAfter(Instant.now().minus(Duration.ofDays(1))));
    }

    @Test
    void emptyIntersectionIsAValidFile() throws Exception {
        Path out =
                slice(
                        List.of(jfr),
                        Instant.now().plus(Duration.ofDays(1)),
                        Instant.now().plus(Duration.ofDays(2)));
        assertEquals(List.of(), tickNumbers(out));
        Path before = slice(List.of(jfr), Instant.EPOCH, Instant.EPOCH.plusSeconds(10));
        assertEquals(List.of(), tickNumbers(before));
    }

    @Test
    void boundariesAreExactAndTheChunkIsTheSlice() throws Exception {
        Instant from = ticks.get(10);
        Instant to = ticks.get(20);
        Path out = slice(List.of(jfr), from, to);
        // the event at from is in, the event at to is out
        assertEquals(range(10, 20), tickNumbers(out));
        // one nanosecond later on both ends shifts the slice by one event
        Path shifted = slice(List.of(jfr), from.plusNanos(1), to.plusNanos(1));
        assertEquals(range(11, 21), tickNumbers(shifted));

        try (var raf = new RandomAccessFile(out.toFile(), "r")) {
            raf.seek(8);
            assertEquals(raf.length(), raf.readLong(), "a single chunk");
            raf.seek(32);
            long startNanos = raf.readLong();
            long durationNanos = raf.readLong();
            assertEquals(from.getEpochSecond() * 1_000_000_000L + from.getNano(), startNanos);
            assertEquals(Duration.between(from, to).toNanos(), durationNanos);
        }
    }

    @Test
    void eventsAreOrderedByTime() throws Exception {
        var parts = split();
        // reversed input order
        Path out =
                slice(List.of(condense(parts.get(1)), parts.get(0)), ticks.get(0), ticks.get(99));
        Instant last = Instant.MIN;
        try (var rf = new RecordingFile(out)) {
            while (rf.hasMoreEvents()) {
                var e = rf.readEvent();
                String name = e.getEventType().getName();
                if (name.equals("jdk.ActiveSetting")) {
                    continue; // written last, see JFRSlicer
                }
                assertFalse(e.getStartTime().isBefore(last), name + " out of order");
                last = e.getStartTime();
            }
        }
    }

    @Test
    void contextEventsBeforeTheRangeArePresentOnce() throws Exception {
        long properties = events(jfr, "jdk.InitialSystemProperty").size();
        long allocationStatistics =
                events(jfr, EVERY_CHUNK).stream()
                        .filter(e -> e.getStartTime().isBefore(ticks.get(0)))
                        .count();
        assertTrue(properties > 0 && allocationStatistics > 0);
        var parts = split(true);
        // both inputs contain the context events, the range lies after them (a .cjfr and a .jfr
        // file: CombiningJFRReader would drop the second of two .cjfr files with the same first
        // event and configuration)
        Path out =
                slice(List.of(condense(parts.get(0)), parts.get(1)), ticks.get(60), ticks.get(80));
        assertEquals(range(60, 80), tickNumbers(out));
        assertEquals(1, events(out, "jdk.JVMInformation").size());
        assertEquals(1, events(out, "jdk.OSInformation").size());
        assertEquals(properties, events(out, "jdk.InitialSystemProperty").size());
        // found as a context event type via its period setting (jdk.ActiveSetting)
        assertEquals(allocationStatistics, events(out, EVERY_CHUNK).size());
        var settings = events(out, "jdk.ActiveSetting");
        assertFalse(settings.isEmpty());
        assertEquals(
                settings.size(),
                settings.stream()
                        .map(e -> e.getLong("id") + e.getString("name") + e.getString("value"))
                        .distinct()
                        .count(),
                "settings are deduplicated");
    }

    @Test
    void emptyRangeGivesAValidFileWithOnlyContextEvents() throws Exception {
        // between two ticks
        Path out = slice(List.of(jfr), ticks.get(40).plusNanos(1), ticks.get(41));
        assertEquals(List.of(), tickNumbers(out));
        assertEquals(1, events(out, "jdk.JVMInformation").size());

        // after the recording
        Instant later = ticks.get(99).plusSeconds(3600);
        Path after = slice(List.of(jfr), later, later.plusSeconds(1));
        assertEquals(List.of(), tickNumbers(after));
        assertEquals(1, events(after, "jdk.JVMInformation").size());

        // before the recording: not even context events
        Instant earlier = ticks.get(0).minusSeconds(3600);
        Path before = slice(List.of(jfr), earlier, earlier.plusSeconds(1));
        try (var rf = new RecordingFile(before)) {
            assertFalse(rf.hasMoreEvents());
        }
    }

    @Test
    void invalidArguments() throws Exception {
        Instant t = ticks.get(10);
        Path out = dir.resolve("x.jfr");
        assertThrows(
                IllegalArgumentException.class, () -> JFRSlicer.slice(List.of(jfr), t, t, out));
        assertThrows(
                IllegalArgumentException.class,
                () -> JFRSlicer.slice(List.of(jfr), t, t.minusNanos(1), out));
        assertThrows(
                IllegalArgumentException.class,
                () -> JFRSlicer.slice(List.of(), t, t.plusSeconds(1), out));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        JFRSlicer.slice(
                                List.of(dir.resolve("missing.jfr")), t, t.plusSeconds(1), out));
        assertThrows(NullPointerException.class, () -> JFRSlicer.slice(List.of(jfr), null, t, out));
        assertThrows(
                NullPointerException.class,
                () -> JFRSlicer.slice(List.of(jfr), t, t.plusSeconds(1), null));
        assertFalse(Files.exists(out));
    }

    /**
     * A span with a {@code @Contextual} field (JDK 25) that starts before the slice and ends in it
     * overlaps the slice: it is kept, with its annotation, so that tools show it as the context of
     * the events in the slice. A span that ends before the slice is dropped.
     */
    @Test
    void contextualSpansOverlappingTheStartAreKept() throws Exception {
        Class<? extends java.lang.annotation.Annotation> contextual;
        try {
            contextual =
                    Class.forName("jdk.jfr.Contextual")
                            .asSubclass(java.lang.annotation.Annotation.class);
        } catch (ClassNotFoundException e) {
            Assumptions.abort("needs JDK 25+ (jdk.jfr.Contextual)");
            return;
        }
        var factory =
                EventFactory.create(
                        List.of(new AnnotationElement(Name.class, "test.SliceSpan")),
                        List.of(
                                new ValueDescriptor(
                                        String.class,
                                        "traceId",
                                        List.of(new AnnotationElement(contextual)))));
        factory.register();
        Path rec = dir.resolve("spans.jfr");
        List<Instant> tickTimes = new ArrayList<>();
        try (var r = new Recording()) {
            r.enable("test.SliceSpan");
            r.enable("test.SliceTick");
            r.start();
            Event early = factory.newEvent();
            early.set(0, "early");
            early.begin();
            LockSupport.parkNanos(2_000_000);
            early.end();
            early.commit();
            LockSupport.parkNanos(2_000_000);
            Event outer = factory.newEvent();
            outer.set(0, "outer");
            outer.begin();
            for (int i = 0; i < 10; i++) {
                var t = new Tick();
                t.n = i;
                t.commit();
                LockSupport.parkNanos(2_000_000);
            }
            outer.end();
            outer.commit();
            r.stop();
            r.dump(rec);
        }
        tickTimes.addAll(startTimes(rec));
        Path out = dir.resolve("spans-slice.jfr");
        JFRSlicer.slice(List.of(condense(rec)), tickTimes.get(5), tickTimes.get(8), out);
        assertEquals(range(5, 8), tickNumbers(out));
        var spans = events(out, "test.SliceSpan");
        assertEquals(List.of("outer"), spans.stream().map(e -> e.getString("traceId")).toList());
        var field = spans.get(0).getEventType().getField("traceId");
        assertTrue(
                field.getAnnotationElements().stream()
                        .anyMatch(a -> a.getTypeName().equals("jdk.jfr.Contextual")),
                "@Contextual is kept");
        // jfr print shows the span as the context of every tick in the slice
        Path jfrTool = Path.of(System.getProperty("java.home"), "bin", "jfr");
        if (Files.isExecutable(jfrTool)) {
            var process =
                    new ProcessBuilder(
                                    jfrTool.toString(),
                                    "print",
                                    "--events",
                                    "test.SliceTick",
                                    out.toString())
                            .redirectErrorStream(true)
                            .start();
            String printed = new String(process.getInputStream().readAllBytes());
            assertEquals(0, process.waitFor(), printed);
            assertEquals(
                    3,
                    printed.lines()
                            .filter(l -> l.contains("Context: SliceSpan.traceId = \"outer\""))
                            .count(),
                    printed);
            assertFalse(printed.contains("early"), printed);
        }
        factory.unregister();
    }
}

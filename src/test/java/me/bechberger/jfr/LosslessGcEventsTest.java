package me.bechberger.jfr;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** GC events must survive a LOSSLESS round trip exactly, and files of format v2 stay readable. */
public class LosslessGcEventsTest {

    @TempDir static Path dir;
    static Path jfr;

    /** Event types that LOSSLESS must restore field for field, startTime included. */
    static final List<String> EXACT =
            List.of(
                    "jdk.TenuringDistribution",
                    "jdk.PromoteObjectInNewPLAB",
                    "jdk.PromoteObjectOutsidePLAB",
                    "jdk.GarbageCollection",
                    "jdk.GCPhasePause",
                    "jdk.GCPhasePauseLevel1",
                    "jdk.GCHeapSummary",
                    "jdk.G1HeapRegionTypeChange");

    static final List<String> OLD_FORMAT_TYPES =
            List.of(
                    "jdk.TenuringDistribution",
                    "jdk.PromoteObjectInNewPLAB",
                    "jdk.PromoteObjectOutsidePLAB",
                    "jdk.GCHeapSummary");

    @BeforeAll
    static void record() throws Exception {
        jfr = GcRecordingSupport.record(dir.resolve("gc.jfr"));
    }

    private static List<String> dumps(Path file, List<String> types) throws Exception {
        List<String> lines = new ArrayList<>();
        for (var e : GcRecordingSupport.events(file, types)) {
            if (e.getEventType().getName().equals("jdk.G1HeapRegionTypeChange")
                    && sameFromTo(e)) {
                continue; // from == to: dropped by design in every preset
            }
            lines.add(GcRecordingSupport.dumpFull(e));
        }
        Collections.sort(lines);
        return lines;
    }

    /**
     * from/to are a nested object on newer JDKs and a plain string on older ones (JDK 21), so
     * compare their rendered values instead of parsing the dump.
     */
    private static boolean sameFromTo(jdk.jfr.consumer.RecordedEvent e) {
        Object from = e.getValue("from");
        Object to = e.getValue("to");
        return String.valueOf(from).equals(String.valueOf(to));
    }

    @Test
    public void losslessRoundTripKeepsExactTimesAndFields() throws Exception {
        List<String> expected = dumps(jfr, EXACT);
        assertTrue(
                GcRecordingSupport.events(jfr, List.of("jdk.TenuringDistribution")).size() > 0,
                "recording has no tenuring events");
        Path cjfr = GcRecordingSupport.condense(jfr, dir.resolve("l.cjfr"), Configuration.LOSSLESS);
        Path inflated = GcRecordingSupport.inflate(cjfr, dir.resolve("l.jfr"));
        assertSameLines(expected, dumps(inflated, EXACT));
    }

    /** Like assertEquals on lists, but reports only the differing lines (capped) with counts. */
    private static void assertSameLines(List<String> expected, List<String> actual) {
        if (expected.equals(actual)) {
            return;
        }
        var missing = new ArrayList<>(expected);
        actual.forEach(missing::remove);
        var extra = new ArrayList<>(actual);
        expected.forEach(extra::remove);
        fail(
                "expected %d lines, got %d; %d missing (first: %s); %d unexpected (first: %s)"
                        .formatted(
                                expected.size(),
                                actual.size(),
                                missing.size(),
                                missing.subList(0, Math.min(5, missing.size())),
                                extra.size(),
                                extra.subList(0, Math.min(5, extra.size()))));
    }

    @Test
    public void losslessKeepsPlabPromotionEventsUncombined() {
        assertFalse(Configuration.LOSSLESS.combinePLABPromotionEvents());
        assertTrue(Configuration.DEFAULT.combinePLABPromotionEvents());
        assertFalse(Configuration.LOSSLESS.combineG1HeapRegionTypeChangeEvents());
        assertTrue(Configuration.DEFAULT.combineG1HeapRegionTypeChangeEvents());
        assertTrue(Configuration.REDUCED.combineG1HeapRegionTypeChangeEvents());
        assertTrue(Configuration.REDUCED.combinePLABPromotionEvents());
    }

    @Test
    public void tenuringStartTimesDifferWithinAGc() throws Exception {
        // sanity: the recording really has distinct per-age times (else the test proves nothing)
        var times = new java.util.HashMap<Long, java.util.Set<Instant>>();
        for (var e : GcRecordingSupport.events(jfr, List.of("jdk.TenuringDistribution"))) {
            times.computeIfAbsent(e.getLong("gcId"), k -> new java.util.HashSet<>())
                    .add(e.getStartTime());
        }
        assertTrue(times.values().stream().anyMatch(s -> s.size() > 1));
    }

    @Test
    public void formatVersionIsBumped() {
        assertEquals(3, me.bechberger.condensed.Constants.VERSION);
    }

    /** Files written by format v2 (generated from the code before the change) read as before. */
    @Test
    public void oldFormatFilesStillInflateAsBefore() throws Exception {
        for (String name : List.of("lossless", "default")) {
            Path cjfr = resource("old-" + name + ".cjfr", dir.resolve("old-" + name + ".cjfr"));
            List<String> expected =
                    Files.readAllLines(
                            resource(
                                    "old-" + name + ".expected.txt",
                                    dir.resolve("old-" + name + ".txt")));
            Path inflated = GcRecordingSupport.inflate(cjfr, dir.resolve("old-" + name + ".jfr"));
            List<String> actual = new ArrayList<>();
            for (var e : GcRecordingSupport.events(inflated, OLD_FORMAT_TYPES)) {
                actual.add(GcRecordingSupport.dump(e));
            }
            assertEquals(expected, actual, name);
        }
    }

    /** CombiningJFRReader and JFRSlicer with a v2 and a v3 input */
    @Test
    public void oldAndNewFilesCanBeCombinedAndSliced() throws Exception {
        Path old = resource("old-lossless.cjfr", dir.resolve("mix-old.cjfr"));
        Path neu =
                GcRecordingSupport.condense(
                        jfr, dir.resolve("mix-new.cjfr"), Configuration.LOSSLESS);
        long oldTen =
                GcRecordingSupport.events(
                                GcRecordingSupport.inflate(old, dir.resolve("mix-old.jfr")),
                                List.of("jdk.TenuringDistribution"))
                        .size();
        long newTen = GcRecordingSupport.events(jfr, List.of("jdk.TenuringDistribution")).size();

        var reader = CombiningJFRReader.fromPaths(List.of(old, neu));
        assertEquals(3, reader.getStartMessage().version());
        long seen = 0;
        for (var e = reader.readNextEvent(); e != null; e = reader.readNextEvent()) {
            if (e.getType().getName().equals("jdk.TenuringDistribution")) {
                seen++;
            }
        }
        assertEquals(oldTen + newTen, seen);

        Path out = dir.resolve("mix-slice.jfr");
        JFRSlicer.slice(List.of(old, neu), Instant.EPOCH, Instant.now().plusSeconds(60), out);
        assertEquals(
                oldTen + newTen,
                GcRecordingSupport.events(out, List.of("jdk.TenuringDistribution")).size());
    }

    private static Path resource(String name, Path target) throws Exception {
        try (var in = LosslessGcEventsTest.class.getResourceAsStream("/old-format-v2/" + name)) {
            assertNotNull(in, name);
            Files.copy(in, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        return target;
    }
}

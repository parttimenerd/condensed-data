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
            if (e.getEventType().getName().equals("jdk.G1HeapRegionTypeChange") && sameFromTo(e)) {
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
        assertEquals(4, me.bechberger.condensed.Constants.VERSION);
        assertEquals(4, me.bechberger.condensed.Constants.MIN_VERSION);
    }

    /**
     * Files of the old format (v2, written before format v4) are rejected with a clear error that
     * tells to re-condense, not read as garbage or reported as damaged data.
     */
    @Test
    public void oldFormatFilesAreRejectedWithAClearError() throws Exception {
        Path old = resource("old-lossless.cjfr", dir.resolve("old-lossless.cjfr"));
        var error =
                org.junit.jupiter.api.Assertions.assertThrows(
                        me.bechberger.condensed.RIOException.class,
                        () -> {
                            try (var in =
                                    new me.bechberger.condensed.CondensedInputStream(
                                            Files.newInputStream(old))) {
                                new BasicJFRReader(
                                                in,
                                                BasicJFRReader.Options.DEFAULT
                                                        .withIgnoreCloseErrors(false))
                                        .readNextEvent();
                            }
                        });
        assertTrue(
                error.getMessage().contains("old condensed-data format version 2"),
                error.getMessage());
        assertTrue(error.getMessage().contains("re-condense"), error.getMessage());
        // the same through the combining reader (what every CLI command uses)
        var combined =
                org.junit.jupiter.api.Assertions.assertThrows(
                        me.bechberger.condensed.RIOException.class,
                        () -> CombiningJFRReader.fromPaths(List.of(old)));
        assertTrue(combined.getMessage().contains("re-condense"), combined.getMessage());
    }

    private static Path resource(String name, Path target) throws Exception {
        try (var in = LosslessGcEventsTest.class.getResourceAsStream("/old-format-v2/" + name)) {
            assertNotNull(in, name);
            Files.copy(in, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        return target;
    }
}

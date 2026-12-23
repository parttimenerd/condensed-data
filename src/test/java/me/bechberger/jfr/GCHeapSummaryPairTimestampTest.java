package me.bechberger.jfr;

import static org.junit.jupiter.api.Assertions.*;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.TreeMap;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;
import me.bechberger.condensed.CondensedInputStream;
import me.bechberger.condensed.CondensedOutputStream;
import me.bechberger.condensed.Message.StartMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The lossless configuration combines the Before GC and After GC events of the heap summary types
 * per GC id; the After GC event must keep its own start time instead of getting the Before GC one
 * (they differ by the GC pause).
 */
public class GCHeapSummaryPairTimestampTest {

    private static final String[] TYPES = {"jdk.GCHeapSummary", "jdk.MetaspaceSummary"};

    @TempDir Path dir;

    /** "type gcId when" to start time */
    private static Map<String, Instant> startTimes(Path jfr) throws Exception {
        Map<String, Instant> result = new TreeMap<>();
        try (var rf = new RecordingFile(jfr)) {
            while (rf.hasMoreEvents()) {
                var e = rf.readEvent();
                String type = e.getEventType().getName();
                if (type.equals(TYPES[0]) || type.equals(TYPES[1])) {
                    result.put(
                            type + " " + e.getLong("gcId") + " " + e.getString("when"),
                            e.getStartTime());
                }
            }
        }
        return result;
    }

    @Test
    public void afterGCEventsKeepTheirStartTime() throws Exception {
        Path jfr = dir.resolve("gc.jfr");
        try (var r = new Recording()) {
            for (String type : TYPES) {
                r.enable(type);
            }
            r.start();
            for (int i = 0; i < 5; i++) {
                System.gc();
            }
            r.stop();
            r.dump(jfr);
        }
        Path cjfr = dir.resolve("gc.cjfr");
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
        Path inflated = dir.resolve("inflated.jfr");
        try (var in = new CondensedInputStream(Files.newInputStream(cjfr))) {
            WritingJFRReader.toJFRFile(new BasicJFRReader(in), inflated);
        }
        var expected = startTimes(jfr);
        assertTrue(
                expected.keySet().stream().anyMatch(k -> k.endsWith("After GC")),
                "no After GC events recorded: " + expected);
        assertEquals(expected, startTimes(inflated));
    }
}

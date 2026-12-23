package me.bechberger.jfr;

import static org.junit.jupiter.api.Assertions.*;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import me.bechberger.condensed.CondensedInputStream;
import me.bechberger.condensed.CondensedOutputStream;
import me.bechberger.condensed.Message.StartMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Two event types with the same name but different fields: two class loaders (or two versions of an
 * application, recorded into separate files that are combined or sliced) define the same event. The
 * inflated JFR file has one type per name, so the fields of the later type that do not fit the
 * first one cannot be written; inflating must not fail with a ClassCastException.
 */
public class SameNameEventTypesTest {

    @Name("test.SameName")
    static class First extends Event {
        int a;
        String s;
    }

    @Name("test.SameName")
    static class Second extends Event {
        String a;
        long extra;
        String s;
    }

    @TempDir Path dir;

    private Path record(String name, boolean first, boolean second) throws Exception {
        Path jfr = dir.resolve(name + ".jfr");
        try (var r = new Recording()) {
            r.enable("test.SameName");
            r.start();
            if (first) {
                var e = new First();
                e.a = 1;
                e.s = "first";
                e.commit();
            }
            if (second) {
                var e = new Second();
                e.a = "two";
                e.extra = 2;
                e.s = "second";
                e.commit();
            }
            r.stop();
            r.dump(jfr);
        }
        return jfr;
    }

    private Path condense(Path jfr) throws Exception {
        Path cjfr = dir.resolve(jfr.getFileName() + ".cjfr");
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

    private static List<RecordedEvent> events(Path jfr) throws Exception {
        List<RecordedEvent> result = new ArrayList<>();
        try (var rf = new RecordingFile(jfr)) {
            while (rf.hasMoreEvents()) {
                var e = rf.readEvent();
                if (e.getEventType().getName().equals("test.SameName")) {
                    result.add(e);
                }
            }
        }
        return result;
    }

    private static void assertKeepsCompatibleFields(List<RecordedEvent> events) {
        assertEquals(2, events.size());
        var first = events.stream().filter(e -> "first".equals(e.getString("s"))).findFirst();
        var second = events.stream().filter(e -> "second".equals(e.getString("s"))).findFirst();
        assertTrue(first.isPresent() && second.isPresent(), events.toString());
        assertEquals(1, first.get().getInt("a"));
        // the field with the conflicting type is left empty instead of failing
        assertEquals(0, second.get().getInt("a"));
    }

    @Test
    public void oneFileWithTwoTypesOfTheSameNameInflates() throws Exception {
        Path cjfr = condense(record("both", true, true));
        Path out = dir.resolve("both-inflated.jfr");
        try (var in = new CondensedInputStream(Files.newInputStream(cjfr))) {
            WritingJFRReader.toJFRFile(new BasicJFRReader(in), out);
        }
        assertKeepsCompatibleFields(events(out));
    }

    @Test
    public void slicingFilesWithDifferentTypesOfTheSameNameWorks() throws Exception {
        Path a = condense(record("a", true, false));
        Path b = condense(record("b", false, true));
        Path out = dir.resolve("slice.jfr");
        JFRSlicer.slice(List.of(b, a), Instant.EPOCH, Instant.now().plusSeconds(3600), out);
        assertKeepsCompatibleFields(events(out));
    }
}

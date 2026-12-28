package me.bechberger.jfr;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedInputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import jdk.jfr.DataAmount;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.Percentage;
import jdk.jfr.Recording;
import jdk.jfr.Timespan;
import jdk.jfr.Timestamp;
import jdk.jfr.Unsigned;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import me.bechberger.condensed.Compression;
import me.bechberger.condensed.CondensedInputStream;
import me.bechberger.condensed.CondensedOutputStream;
import me.bechberger.condensed.Message.StartMessage;
import me.bechberger.condensed.ReadList;
import me.bechberger.condensed.ReadStruct;
import me.bechberger.jfr.cli.Constants;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openjdk.jmc.flightrecorder.writer.api.Types.Builtin;

/**
 * The format guard: format version 4 is the baseline every future version reads. The corpus in
 * {@code src/test/resources/format-compat/v4} was written by the writer of version 4 (lossless,
 * default and reduced condensing of a real recording with custom and GC events, GC combiners, a
 * union-schema pair of segments); each file is read and compared to its stored content. A change
 * that breaks reading it fails the build: see {@code docs/format-changes.md}.
 */
class FormatCompatibilityTest {

    static final Path CORPUS = Path.of("src/test/resources/format-compat/v4");

    @Name("cd.Golden")
    static class GoldenEvent extends Event {
        String text;
        long number;
        int small;
        double ratio;
        boolean flag;

        @Timespan(Timespan.MILLISECONDS)
        long elapsed;

        @Timestamp(Timestamp.MILLISECONDS_SINCE_EPOCH)
        long when;

        @DataAmount long bytes;
        @Percentage float percent;
        @Unsigned byte unsigned;
    }

    @Name("cd.GoldenPlain")
    static class PlainEvent extends Event {
        String label;
        int counter;
    }

    // ------------------------------------------------------------ canonical dumps

    /** Structs deeper than this are only named, so the dumps stay small */
    private static final int DEPTH = 3;

    static String dump(Object value) {
        return dump(value, 0);
    }

    private static String dump(Object value, int depth) {
        if (value instanceof ReadStruct struct) {
            if (depth >= DEPTH) {
                return "<" + struct.getType().getName() + ">";
            }
            var fields = new TreeMap<String, String>();
            for (String name : struct.getType().getFieldNames()) {
                fields.put(name, dump(struct.get(name), depth + 1));
            }
            return "{"
                    + fields.entrySet().stream()
                            .map(e -> e.getKey() + "=" + e.getValue())
                            .reduce((a, b) -> a + ", " + b)
                            .orElse("")
                    + "}";
        }
        if (value instanceof ReadList<?> list) {
            var items = new ArrayList<String>();
            int shown = 0;
            for (Object o : list) {
                if (shown++ < 6) {
                    items.add(dump(o, depth + 1));
                }
            }
            return "["
                    + String.join(", ", items)
                    + (list.size() > 6 ? ", ... " + list.size() + " in all" : "")
                    + "]";
        }
        if (value instanceof Map.Entry<?, ?> entry) {
            return dump(entry.getKey(), depth + 1) + "=>" + dump(entry.getValue(), depth + 1);
        }
        return String.valueOf(value);
    }

    static String dumpEvents(java.util.function.Supplier<ReadStruct> next) {
        var sb = new StringBuilder();
        ReadStruct event;
        while ((event = next.get()) != null) {
            String name = event.getType().getName();
            if (!(name.startsWith("cd.")
                    || name.startsWith("jdk.GC")
                    || name.startsWith("jdk.Garbage")
                    || name.startsWith("jdk.Tenuring")
                    || name.startsWith("jdk.combined"))) {
                continue; // system events of the JVM that recorded it are not part of the guard
            }
            sb.append(event.getType().getName()).append(' ').append(dump(event)).append('\n');
        }
        return sb.toString();
    }

    static String dumpJfr(Path jfr) throws Exception {
        var sb = new StringBuilder();
        try (var file = new RecordingFile(jfr)) {
            while (file.hasMoreEvents()) {
                RecordedEvent e = file.readEvent();
                if (e.getEventType().getName().startsWith("cd.")) {
                    var fields = new TreeMap<String, String>();
                    for (var f : e.getFields()) {
                        if (!List.of("stackTrace", "eventThread").contains(f.getName())) {
                            fields.put(
                                    f.getName(), String.valueOf((Object) e.getValue(f.getName())));
                        }
                    }
                    sb.append(e.getEventType().getName()).append(' ').append(fields).append('\n');
                }
            }
        }
        return sb.toString();
    }

    static String dumpFile(Path cjfr) throws Exception {
        try (var in =
                new CondensedInputStream(new BufferedInputStream(Files.newInputStream(cjfr)))) {
            var reader =
                    new BasicJFRReader(
                            in, BasicJFRReader.Options.DEFAULT.withIgnoreCloseErrors(false));
            return dumpEvents(reader::readNextEvent);
        }
    }

    static void condense(Path jfr, Path target, Configuration configuration) throws Exception {
        try (OutputStream file = Files.newOutputStream(target);
                var out =
                        new CondensedOutputStream(
                                file,
                                new StartMessage(
                                        Constants.FORMAT_VERSION,
                                        "corpus",
                                        "0",
                                        configuration.name(),
                                        Compression.DEFAULT))) {
            var writer = new BasicJFRWriter(out, configuration);
            writer.processJFRFile(jfr);
            writer.close();
        }
    }

    // ------------------------------------------------------------ the guard

    private static final List<String> SINGLE_FILES =
            List.of("golden-lossless", "golden-default", "golden-reduced");

    @Test
    void everySingleFileOfTheCorpusReadsAsStored() throws Exception {
        for (String name : SINGLE_FILES) {
            assertThat(dumpFile(CORPUS.resolve(name + ".cjfr")))
                    .as(name + ": the events of the version 4 file")
                    .isEqualTo(Files.readString(CORPUS.resolve(name + ".expected.txt")));
        }
    }

    @Test
    void theCorpusHasEventsOfEveryKind() throws Exception {
        String lossless = Files.readString(CORPUS.resolve("golden-lossless.expected.txt"));
        assertThat(lossless)
                .contains(
                        "cd.Golden ",
                        "cd.GoldenPlain ",
                        "jdk.GarbageCollection",
                        "jdk.GCHeapSummary",
                        "jdk.TenuringDistribution",
                        "stackTrace");
    }

    @Test
    void theUnionPairOfSegmentsCombinesAsStored(@TempDir Path dir) throws Exception {
        List<Path> pair = List.of(CORPUS.resolve("union-a.cjfr"), CORPUS.resolve("union-b.cjfr"));
        try (var reader = CombiningJFRReader.fromPaths(pair)) {
            assertThat(dumpEvents(reader::readNextEvent))
                    .isEqualTo(Files.readString(CORPUS.resolve("union.expected.txt")));
        }
        Path jfr = dir.resolve("union.jfr");
        try (var reader = CombiningJFRReader.fromPaths(pair)) {
            WritingJFRReader.toJFRFile(reader, jfr);
        }
        assertThat(dumpJfr(jfr))
                .isEqualTo(Files.readString(CORPUS.resolve("union-jfr.expected.txt")));
    }

    // ------------------------------------------------------------ the generator (once, for a new
    // version)

    @Test
    void generateTheCorpus(@TempDir Path dir) throws Exception {
        Assumptions.assumeTrue(
                Boolean.getBoolean("format.corpus.generate"),
                "run with -Dformat.corpus.generate=true to write a new corpus version");
        Files.createDirectories(CORPUS);
        Path jfr = dir.resolve("golden.jfr");
        try (Recording recording = new Recording()) {
            recording.enable("cd.Golden").withStackTrace();
            recording.enable("cd.GoldenPlain");
            for (String type :
                    List.of(
                            "jdk.GarbageCollection",
                            "jdk.GCHeapSummary",
                            "jdk.TenuringDistribution",
                            "jdk.GCPhasePause",
                            "jdk.GCPhasePauseLevel1",
                            "jdk.JVMInformation",
                            "jdk.OSInformation")) {
                recording.enable(type);
            }
            recording.start();
            for (int i = 0; i < 6; i++) {
                var e = new GoldenEvent();
                e.begin();
                e.text = "golden " + i + " é世";
                e.number = Long.MAX_VALUE - i;
                e.small = -i;
                e.ratio = i / 3.0;
                e.flag = i % 2 == 0;
                e.elapsed = 1500L * i;
                e.when = 1_767_225_600_000L + i * 1000L;
                e.bytes = 1L << (10 + i);
                e.percent = i / 10f;
                e.unsigned = (byte) (250 + i);
                e.commit();
                var p = new PlainEvent();
                p.label = i % 2 == 0 ? null : "plain";
                p.counter = i * i;
                p.commit();
            }
            System.gc();
            System.gc();
            recording.stop();
            recording.dump(jfr);
        }
        for (var entry :
                Map.of(
                                "golden-lossless",
                                Configuration.LOSSLESS,
                                "golden-default",
                                Configuration.DEFAULT,
                                "golden-reduced",
                                Configuration.REDUCED)
                        .entrySet()) {
            Path target = CORPUS.resolve(entry.getKey() + ".cjfr");
            condense(jfr, target, entry.getValue());
            Files.writeString(CORPUS.resolve(entry.getKey() + ".expected.txt"), dumpFile(target));
        }
        Path a =
                SchemaTestSegments.segment(
                        dir,
                        "union-a",
                        0,
                        "cd.Union",
                        SchemaTestSegments.fields("id", Builtin.INT, "msg", Builtin.STRING),
                        SchemaTestSegments.values("id", 7, "msg", "one"));
        Path b =
                SchemaTestSegments.segment(
                        dir,
                        "union-b",
                        1,
                        "cd.Union",
                        SchemaTestSegments.fields(
                                "id", Builtin.LONG, "msg", Builtin.STRING, "extra", Builtin.STRING),
                        SchemaTestSegments.values(
                                "id", 8_000_000_000L, "msg", "two", "extra", "x"));
        Files.copy(
                a,
                CORPUS.resolve("union-a.cjfr"),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Files.copy(
                b,
                CORPUS.resolve("union-b.cjfr"),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        List<Path> pair = List.of(CORPUS.resolve("union-a.cjfr"), CORPUS.resolve("union-b.cjfr"));
        try (var reader = CombiningJFRReader.fromPaths(pair)) {
            Files.writeString(
                    CORPUS.resolve("union.expected.txt"), dumpEvents(reader::readNextEvent));
        }
        Path union = dir.resolve("union.jfr");
        try (var reader = CombiningJFRReader.fromPaths(pair)) {
            WritingJFRReader.toJFRFile(reader, union);
        }
        Files.writeString(CORPUS.resolve("union-jfr.expected.txt"), dumpJfr(union));
    }
}

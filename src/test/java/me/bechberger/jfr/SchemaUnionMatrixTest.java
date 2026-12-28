package me.bechberger.jfr;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedInputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedObject;
import jdk.jfr.consumer.RecordingFile;
import me.bechberger.condensed.Compression;
import me.bechberger.condensed.CondensedInputStream;
import me.bechberger.condensed.CondensedOutputStream;
import me.bechberger.condensed.Message.StartMessage;
import me.bechberger.jfr.cli.Constants;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openjdk.jmc.flightrecorder.writer.RecordingImpl;
import org.openjdk.jmc.flightrecorder.writer.api.Recordings;
import org.openjdk.jmc.flightrecorder.writer.api.Type;
import org.openjdk.jmc.flightrecorder.writer.api.Types;

/**
 * The upgrade matrix of schema evolution (see docs/schema-evolution.md): three layouts v1, v2, v3
 * of one event type with a nested struct, in every order, 2 to 5 segments, through {@link
 * CombiningJFRReader} + {@link WritingJFRReader}, and through a reader that chains the segments
 * itself and gives the writer the schema ({@link SchemaRegistry#scanFiles}), as the companion's
 * slicer does.
 *
 * <pre>
 *   v1: Evo {id:int,  msg,        payload:{a:int,  b}}            Only1 {x}
 *   v2: Evo {id:long, msg, extra, payload:{a:long, b, c:int}}
 *   v3: Evo {         msg,        payload:{      b, c:double}}    Only3 {y}
 * </pre>
 *
 * Union: Evo {id:long, msg, extra, payload:{a:long, b, c:double}}.
 */
class SchemaUnionMatrixTest {

    private static final long BASE_NANOS = 1_767_225_600_000_000_000L; // 2026-01-01
    private static final int EVENTS = 3;
    private static final String EVO = "cd.Evo";

    @TempDir Path dir;

    /** A segment of the layout `version`, the `position`-th of the combination */
    private Path jfr(int position, int version) throws Exception {
        Path source = dir.resolve("seg-" + position + "-v" + version + ".jfr");
        if (Files.exists(source)) {
            return source;
        }
        try (OutputStream output = Files.newOutputStream(source)) {
            var recording =
                    (RecordingImpl)
                            Recordings.newRecording(
                                    output,
                                    options -> {
                                        options.withStartTicks(0);
                                        options.withTimestamp(
                                                BASE_NANOS + position * 10_000_000_000L);
                                    });
            Type payload =
                    recording
                            .getTypes()
                            .getOrAdd(
                                    "cd.Payload",
                                    false,
                                    fields -> {
                                        switch (version) {
                                            case 1 -> {
                                                fields.addField("a", Types.Builtin.INT);
                                                fields.addField("b", Types.Builtin.STRING);
                                            }
                                            case 2 -> {
                                                fields.addField("a", Types.Builtin.LONG);
                                                fields.addField("b", Types.Builtin.STRING);
                                                fields.addField("c", Types.Builtin.INT);
                                            }
                                            default -> {
                                                fields.addField("b", Types.Builtin.STRING);
                                                fields.addField("c", Types.Builtin.DOUBLE);
                                            }
                                        }
                                    });
            Type evo =
                    recording.registerType(
                            EVO,
                            "jdk.jfr.Event",
                            fields -> {
                                fields.addField("startTime", Types.Builtin.LONG);
                                fields.addField("duration", Types.Builtin.LONG);
                                switch (version) {
                                    case 1 -> fields.addField("id", Types.Builtin.INT);
                                    case 2 -> fields.addField("id", Types.Builtin.LONG);
                                    default -> {}
                                }
                                fields.addField("msg", Types.Builtin.STRING);
                                if (version == 2) {
                                    fields.addField("extra", Types.Builtin.STRING);
                                }
                                fields.addField("payload", payload);
                            });
            Type only =
                    recording.registerType(
                            version == 1 ? "cd.Only1" : "cd.Only3",
                            "jdk.jfr.Event",
                            fields -> {
                                fields.addField("startTime", Types.Builtin.LONG);
                                fields.addField("duration", Types.Builtin.LONG);
                                fields.addField("x", Types.Builtin.STRING);
                            });
            for (int j = 0; j < EVENTS; j++) {
                int index = j;
                long at = (j + 1) * 1_000_000L;
                recording.writeEvent(
                        evo.asValue(
                                value -> {
                                    value.putField("startTime", at);
                                    value.putField("duration", 5L);
                                    switch (version) {
                                        case 1 -> value.putField("id", position * 100 + index);
                                        case 2 ->
                                                value.putField(
                                                        "id",
                                                        7_000_000_000L + position * 100 + index);
                                        default -> {}
                                    }
                                    value.putField("msg", "p" + position + "e" + index);
                                    if (version == 2) {
                                        value.putField("extra", "x" + position + index);
                                    }
                                    value.putField(
                                            "payload",
                                            payload.asValue(
                                                    p -> {
                                                        switch (version) {
                                                            case 1 -> {
                                                                p.putField("a", 10 + index);
                                                                p.putField("b", "b" + index);
                                                            }
                                                            case 2 -> {
                                                                p.putField(
                                                                        "a",
                                                                        6_000_000_000L + index);
                                                                p.putField("b", "b" + index);
                                                                p.putField("c", 20 + index);
                                                            }
                                                            default -> {
                                                                p.putField("b", "b" + index);
                                                                p.putField("c", 0.5 + index);
                                                            }
                                                        }
                                                    }));
                                }));
            }
            if (version != 2) {
                recording.writeEvent(
                        only.asValue(
                                value -> {
                                    value.putField("startTime", 500_000L);
                                    value.putField("duration", 0L);
                                    value.putField("x", "only" + position);
                                }));
            }
            recording.close();
        }
        return source;
    }

    private Path cjfr(int position, int version) throws Exception {
        Path target = dir.resolve("seg-" + position + "-v" + version + ".cjfr");
        if (Files.exists(target)) {
            return target;
        }
        try (OutputStream file = Files.newOutputStream(target);
                var out =
                        new CondensedOutputStream(
                                file,
                                new StartMessage(
                                        Constants.FORMAT_VERSION,
                                        "test",
                                        "0",
                                        Configuration.LOSSLESS.name(),
                                        Compression.DEFAULT))) {
            var writer = new BasicJFRWriter(out, Configuration.LOSSLESS);
            writer.processJFRFile(jfr(position, version));
            writer.close();
        }
        return target;
    }

    /** The expected values of an event of `version` at `position`, on the union layout */
    private static Map<String, String> expected(int[] sequence, int position, int version, int j) {
        boolean hasId = has(sequence, 1) || has(sequence, 2);
        boolean hasExtra = has(sequence, 2);
        boolean hasA = has(sequence, 1) || has(sequence, 2);
        boolean hasC = has(sequence, 2) || has(sequence, 3);
        Map<String, String> m = new LinkedHashMap<>();
        if (hasId) {
            m.put(
                    "id",
                    switch (version) {
                        case 1 -> String.valueOf(position * 100 + j);
                        case 2 -> String.valueOf(7_000_000_000L + position * 100 + j);
                        default -> "0";
                    });
        }
        m.put("msg", "p" + position + "e" + j);
        if (hasExtra) {
            m.put("extra", version == 2 ? "x" + position + j : "null");
        }
        if (hasA) {
            m.put(
                    "payload.a",
                    switch (version) {
                        case 1 -> String.valueOf(10 + j);
                        case 2 -> String.valueOf(6_000_000_000L + j);
                        default -> "0";
                    });
        }
        m.put("payload.b", "b" + j);
        if (hasC) {
            m.put(
                    "payload.c",
                    switch (version) {
                        case 1 -> "0.0";
                        case 2 -> String.valueOf((double) (20 + j));
                        default -> String.valueOf(0.5 + j);
                    });
        }
        return m;
    }

    private static boolean has(int[] sequence, int version) {
        return java.util.Arrays.stream(sequence).anyMatch(v -> v == version);
    }

    /** The fields of the event: exactly the union of the layouts of the segments */
    private static Map<String, String> actual(RecordedEvent e) {
        Map<String, String> m = new LinkedHashMap<>();
        for (var name : List.of("id", "msg", "extra")) {
            if (e.hasField(name)) {
                m.put(name, String.valueOf((Object) e.getValue(name)));
            }
        }
        RecordedObject payload = e.getValue("payload");
        for (var name : List.of("a", "b", "c")) {
            if (payload.hasField(name)) {
                Object value = payload.getValue(name);
                m.put(
                        "payload." + name,
                        name.equals("c")
                                ? String.valueOf(((Number) value).doubleValue())
                                : String.valueOf(value));
            }
        }
        return m;
    }

    /** Every sequence of 2 to 5 layouts, each used as the n-th segment */
    private static List<int[]> sequences() {
        List<int[]> result = new ArrayList<>();
        for (int length = 2; length <= 5; length++) {
            int total = (int) Math.pow(3, length);
            for (int code = 0; code < total; code++) {
                int[] sequence = new int[length];
                int rest = code;
                for (int i = 0; i < length; i++) {
                    sequence[i] = 1 + rest % 3;
                    rest /= 3;
                }
                result.add(sequence);
            }
        }
        return result;
    }

    private void check(int[] sequence, Path jfr, SchemaRegistry registry) throws Exception {
        String label = java.util.Arrays.toString(sequence);
        List<RecordedEvent> events = new ArrayList<>();
        Set<String> types = new HashSet<>();
        try (var file = new RecordingFile(jfr)) {
            while (file.hasMoreEvents()) {
                var event = file.readEvent();
                types.add(event.getEventType().getName());
                if (event.getEventType().getName().equals(EVO)) {
                    events.add(event);
                }
            }
        }
        assertThat(events).as(label + " event count").hasSize(sequence.length * EVENTS);
        // every segment's events keep their values, in segment order
        for (int position = 0; position < sequence.length; position++) {
            for (int j = 0; j < EVENTS; j++) {
                assertThat(actual(events.get(position * EVENTS + j)))
                        .as(label + " segment " + position + " event " + j)
                        .isEqualTo(expected(sequence, position, sequence[position], j));
            }
        }
        // a type that appears in only some segments is complete
        boolean has1 = java.util.Arrays.stream(sequence).anyMatch(v -> v == 1);
        boolean has3 = java.util.Arrays.stream(sequence).anyMatch(v -> v == 3);
        assertThat(types.contains("cd.Only1")).as(label + " Only1").isEqualTo(has1);
        assertThat(types.contains("cd.Only3")).as(label + " Only3").isEqualTo(has3);
        assertThat(registry == null ? 0 : registry.getConflictCount())
                .as(label + " conflicts")
                .isZero();
    }

    @Test
    void everyOrderThroughCombiningReaderAndWritingReader() throws Exception {
        int run = 0;
        for (int[] sequence : sequences()) {
            List<Path> segments = new ArrayList<>();
            for (int position = 0; position < sequence.length; position++) {
                segments.add(cjfr(position, sequence[position]));
            }
            Path out = dir.resolve("combined-" + run++ + ".jfr");
            try (var reader = CombiningJFRReader.fromPaths(segments)) {
                var writer = new WritingJFRReader(reader, Files.newOutputStream(out));
                while (writer.readNextJFREvent() != null) {}
                writer.close();
                check(sequence, out, writer.getSchemaRegistry());
            }
            Files.delete(out);
        }
    }

    /**
     * A reader that chains the segments itself (the companion slicer reads sequential {@link
     * BasicJFRReader}s) gives the writer the schema of all of them
     */
    @Test
    void everyOrderThroughAReaderThatChainsTheSegmentsItself() throws Exception {
        int run = 0;
        for (int[] sequence : sequences()) {
            if (sequence.length > 3) {
                continue; // the companion slices are short: 2 and 3 segments are enough here
            }
            List<Path> segments = new ArrayList<>();
            for (int position = 0; position < sequence.length; position++) {
                segments.add(cjfr(position, sequence[position]));
            }
            Path out = dir.resolve("chained-" + run++ + ".jfr");
            try (var chained = new ChainedReader(segments)) {
                var writer = new WritingJFRReader(chained, Files.newOutputStream(out));
                writer.setSchemaRegistry(SchemaRegistry.scanFiles(segments));
                while (writer.readNextJFREvent() != null) {}
                writer.close();
                check(sequence, out, writer.getSchemaRegistry());
            }
            Files.delete(out);
        }
    }

    /** What a slicer does: one {@link BasicJFRReader} after the other, no schema of its own */
    static final class ChainedReader implements me.bechberger.JFRReader, AutoCloseable {
        private final List<Path> segments;
        private int index = 0;
        private BasicJFRReader current;
        private final BasicJFRReader first;

        ChainedReader(List<Path> segments) throws java.io.IOException {
            this.segments = segments;
            this.first = open(0);
            this.current = first;
        }

        private BasicJFRReader open(int i) throws java.io.IOException {
            return new BasicJFRReader(
                    new CondensedInputStream(
                            new BufferedInputStream(Files.newInputStream(segments.get(i)))));
        }

        @Override
        public me.bechberger.condensed.ReadStruct readNextEvent() {
            try {
                while (true) {
                    var event = current.readNextEvent();
                    if (event != null) {
                        return event;
                    }
                    current.getInputStream().close();
                    if (++index >= segments.size()) {
                        return null;
                    }
                    current = open(index);
                }
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }

        @Override
        public StartMessage getStartMessage() {
            return first.getStartMessage();
        }

        @Override
        public java.time.Instant getStartTime() {
            return first.getStartTime();
        }

        @Override
        public java.time.Instant getEndTime() {
            return current.getEndTime();
        }

        @Override
        public java.time.Instant getSegmentStartTime() {
            return current.getStartTime();
        }

        @Override
        public CondensedInputStream getInputStream() {
            return current.getInputStream();
        }

        @Override
        public void close() {
            current.getInputStream().close();
        }
    }
}

package me.bechberger.jfr.regression;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedInputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import me.bechberger.condensed.Compression;
import me.bechberger.condensed.CondensedInputStream;
import me.bechberger.condensed.CondensedOutputStream;
import me.bechberger.condensed.Message.StartMessage;
import me.bechberger.jfr.BasicJFRReader;
import me.bechberger.jfr.BasicJFRWriter;
import me.bechberger.jfr.Configuration;
import me.bechberger.jfr.WritingJFRReader;
import me.bechberger.jfr.cli.Constants;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openjdk.jmc.flightrecorder.writer.RecordingImpl;
import org.openjdk.jmc.flightrecorder.writer.api.Recordings;
import org.openjdk.jmc.flightrecorder.writer.api.Type;
import org.openjdk.jmc.flightrecorder.writer.api.TypedValue;
import org.openjdk.jmc.flightrecorder.writer.api.Types;

/** Untested event types sharing the LOSSLESS combiners and reusable event builders. */
class LosslessCombinerObservationsTest {
    private static final Instant BASE = Instant.parse("2026-01-01T00:00:00Z");
    private static final long BASE_NANOS = BASE.getEpochSecond() * 1_000_000_000L;
    private static final List<String> SUMMARY_TYPES =
            List.of("jdk.G1HeapSummary", "jdk.MetaspaceSummary", "jdk.PSHeapSummary");

    @TempDir Path dir;

    private Path source(String name, Consumer<RecordingImpl> body) throws Exception {
        Path file = dir.resolve(name + ".jfr");
        try (OutputStream output = Files.newOutputStream(file)) {
            var recording =
                    (RecordingImpl)
                            Recordings.newRecording(
                                    output,
                                    options -> {
                                        options.withStartTicks(1);
                                        options.withTimestamp(BASE_NANOS + 1);
                                        options.withJdkTypeInitialization();
                                    });
            body.accept(recording);
            recording.close();
        }
        return file;
    }

    private static Path condense(Path source, Path target) throws Exception {
        try (OutputStream stream = Files.newOutputStream(target);
                var out =
                        new CondensedOutputStream(
                                stream,
                                new StartMessage(
                                        Constants.FORMAT_VERSION,
                                        "jfr-companion",
                                        "0.1",
                                        Configuration.LOSSLESS.name(),
                                        Compression.DEFAULT))) {
            var writer = new BasicJFRWriter(out, Configuration.LOSSLESS);
            writer.processJFRFile(source);
            writer.close();
        }
        return target;
    }

    private static Path inflate(Path source, Path output) throws Exception {
        try (var in =
                new CondensedInputStream(new BufferedInputStream(Files.newInputStream(source)))) {
            WritingJFRReader.toJFRFile(new BasicJFRReader(in), output);
        }
        return output;
    }

    private Path roundTrip(Path source) throws Exception {
        return inflate(
                condense(source, dir.resolve(source.getFileName() + ".cjfr")),
                dir.resolve(source.getFileName() + ".out.jfr"));
    }

    private static List<RecordedEvent> events(Path source, String type) throws Exception {
        return RecordingFile.readAllEvents(source).stream()
                .filter(e -> e.getEventType().getName().equals(type))
                .toList();
    }

    private static Type threadType(RecordingImpl recording) {
        return recording
                .getTypes()
                .getOrAdd(
                        "java.lang.Thread",
                        true,
                        fields -> {
                            fields.addField("javaName", Types.Builtin.STRING);
                            fields.addField("javaThreadId", Types.Builtin.LONG);
                        });
    }

    private static TypedValue thread(Type type, String name, long id) {
        return type.asValue(
                value -> {
                    value.putField("javaName", name);
                    value.putField("javaThreadId", id);
                });
    }

    private static Type summaryType(RecordingImpl recording, String name, boolean withThread) {
        Type thread = threadType(recording);
        return recording.registerType(
                name,
                "jdk.jfr.Event",
                fields -> {
                    fields.addField("startTime", Types.Builtin.LONG);
                    fields.addField("duration", Types.Builtin.LONG);
                    fields.addField("gcId", Types.Builtin.LONG);
                    fields.addField("when", Types.Builtin.STRING);
                    fields.addField("heapUsed", Types.Builtin.LONG);
                    fields.addField("heapCommitted", Types.Builtin.LONG);
                    if (withThread) {
                        fields.addField("eventThread", thread);
                    }
                });
    }

    private static void summary(
            RecordingImpl recording, Type type, int index, TypedValue eventThread) {
        recording.writeEvent(
                type.asValue(
                        value -> {
                            value.putField("startTime", (index + 1L) * 1_000_000L);
                            value.putField("duration", 0L);
                            value.putField("gcId", 7L);
                            value.putField("when", "After GC");
                            value.putField("heapUsed", 100L + index);
                            value.putField("heapCommitted", 1_000L + index);
                            if (eventThread != null) {
                                value.putField("eventThread", eventThread);
                            }
                        }));
    }

    @Test
    void losslessKeepsRepeatedObservationsForEverySummarySiblingType() throws Exception {
        Path source =
                source(
                        "summary-repeats",
                        recording -> {
                            for (String name : SUMMARY_TYPES) {
                                Type type = summaryType(recording, name, false);
                                summary(recording, type, 0, null);
                                summary(recording, type, 1, null);
                            }
                        });
        for (String name : SUMMARY_TYPES) {
            assertThat(events(source, name)).hasSize(2);
        }
        Path output = roundTrip(source);
        var counts = new java.util.TreeMap<String, Integer>();
        for (String name : SUMMARY_TYPES) {
            counts.put(name, events(output, name).size());
        }
        assertThat(counts)
                .isEqualTo(
                        Map.of(
                                "jdk.G1HeapSummary",
                                2,
                                "jdk.MetaspaceSummary",
                                2,
                                "jdk.PSHeapSummary",
                                2));
    }

    @Test
    void losslessSummarySiblingTypesKeepTheirEventThreads() throws Exception {
        Path source =
                source(
                        "summary-threads",
                        recording -> {
                            Type thread = threadType(recording);
                            for (String name : SUMMARY_TYPES) {
                                summary(
                                        recording,
                                        summaryType(recording, name, true),
                                        0,
                                        thread(thread, name + "-worker", name.hashCode()));
                            }
                        });
        for (String name : SUMMARY_TYPES) {
            assertThat(events(source, name).get(0).getThread()).isNotNull();
        }
        Path output = roundTrip(source);
        var threadsPresent = new java.util.TreeMap<String, Boolean>();
        for (String name : SUMMARY_TYPES) {
            threadsPresent.put(name, events(output, name).get(0).getThread() != null);
        }
        assertThat(threadsPresent)
                .isEqualTo(
                        Map.of(
                                "jdk.G1HeapSummary",
                                true,
                                "jdk.MetaspaceSummary",
                                true,
                                "jdk.PSHeapSummary",
                                true));
    }

    private static Type objectClass(RecordingImpl recording) {
        Type symbol =
                recording
                        .getTypes()
                        .getOrAdd(
                                "jdk.types.Symbol",
                                true,
                                fields -> fields.addField("string", Types.Builtin.STRING));
        return recording
                .getTypes()
                .getOrAdd("java.lang.Class", true, fields -> fields.addField("name", symbol));
    }

    private static TypedValue objectClassValue(RecordingImpl recording, Type objectClass) {
        Type symbol = recording.getTypes().getOrAdd("jdk.types.Symbol", true, fields -> {});
        return objectClass.asValue(
                value ->
                        value.putField(
                                "name",
                                symbol.asValue(s -> s.putField("string", "java.lang.String"))));
    }

    @Test
    void losslessKeepsRepeatedObjectCountAfterGcObservations() throws Exception {
        String name = "jdk.ObjectCountAfterGC";
        Path source =
                source(
                        "object-count-after-gc",
                        recording -> {
                            Type objectClass = objectClass(recording);
                            TypedValue stringClass = objectClassValue(recording, objectClass);
                            Type count =
                                    recording.registerType(
                                            name,
                                            "jdk.jfr.Event",
                                            fields -> {
                                                fields.addField("startTime", Types.Builtin.LONG);
                                                fields.addField("duration", Types.Builtin.LONG);
                                                fields.addField("gcId", Types.Builtin.LONG);
                                                fields.addField("objectClass", objectClass);
                                                fields.addField("count", Types.Builtin.LONG);
                                                fields.addField("totalSize", Types.Builtin.LONG);
                                            });
                            for (int i = 0; i < 2; i++) {
                                int index = i;
                                recording.writeEvent(
                                        count.asValue(
                                                value -> {
                                                    value.putField(
                                                            "startTime", (index + 1L) * 1_000_000L);
                                                    value.putField("duration", 0L);
                                                    value.putField("gcId", 9L);
                                                    value.putField("objectClass", stringClass);
                                                    value.putField("count", 10L + index);
                                                    value.putField("totalSize", 1_000L + index);
                                                }));
                            }
                        });
        assertThat(events(source, name)).hasSize(2);
        Path output = roundTrip(source);
        assertThat(events(output, name)).hasSize(2);
        assertThat(events(output, name))
                .extracting(e -> e.getLong("count"))
                .containsExactly(10L, 11L);
    }

    private static final List<String> METASPACE_LONG_FIELDS =
            List.of(
                    "specializedChunks",
                    "specializedChunksTotalSize",
                    "smallChunks",
                    "smallChunksTotalSize",
                    "mediumChunks",
                    "mediumChunksTotalSize",
                    "humongousChunks",
                    "humongousChunksTotalSize");

    @Test
    void losslessKeepsRepeatedMetaspaceRowsEvenWithoutAHashCollision() throws Exception {
        String name = "jdk.MetaspaceChunkFreeListSummary";
        Path source =
                source(
                        "metaspace-identical-key",
                        recording -> {
                            Type summary =
                                    recording.registerType(
                                            name,
                                            "jdk.jfr.Event",
                                            fields -> {
                                                fields.addField("startTime", Types.Builtin.LONG);
                                                fields.addField("duration", Types.Builtin.LONG);
                                                fields.addField("gcId", Types.Builtin.LONG);
                                                fields.addField("when", Types.Builtin.STRING);
                                                fields.addField(
                                                        "metadataType", Types.Builtin.STRING);
                                                METASPACE_LONG_FIELDS.forEach(
                                                        field ->
                                                                fields.addField(
                                                                        field, Types.Builtin.LONG));
                                            });
                            for (int i = 0; i < 2; i++) {
                                int index = i;
                                recording.writeEvent(
                                        summary.asValue(
                                                value -> {
                                                    value.putField(
                                                            "startTime", (index + 1L) * 1_000_000L);
                                                    value.putField("duration", 0L);
                                                    value.putField("gcId", 3L);
                                                    value.putField("when", "Before GC");
                                                    value.putField("metadataType", "Metadata");
                                                    METASPACE_LONG_FIELDS.forEach(
                                                            field ->
                                                                    value.putField(
                                                                            field, 100L + index));
                                                }));
                            }
                        });
        assertThat(events(source, name)).hasSize(2);
        assertThat(events(roundTrip(source), name)).hasSize(2);
    }

    @Test
    void losslessObjectCountAfterGcKeepsItsEventThread() throws Exception {
        String name = "jdk.ObjectCountAfterGC";
        Path source =
                source(
                        "object-count-after-gc-thread",
                        recording -> {
                            Type objectClass = objectClass(recording);
                            TypedValue stringClass = objectClassValue(recording, objectClass);
                            Type thread = threadType(recording);
                            Type count =
                                    recording.registerType(
                                            name,
                                            "jdk.jfr.Event",
                                            fields -> {
                                                fields.addField("startTime", Types.Builtin.LONG);
                                                fields.addField("duration", Types.Builtin.LONG);
                                                fields.addField("gcId", Types.Builtin.LONG);
                                                fields.addField("objectClass", objectClass);
                                                fields.addField("count", Types.Builtin.LONG);
                                                fields.addField("totalSize", Types.Builtin.LONG);
                                                fields.addField("eventThread", thread);
                                            });
                            recording.writeEvent(
                                    count.asValue(
                                            value -> {
                                                value.putField("startTime", 1_000_000L);
                                                value.putField("duration", 0L);
                                                value.putField("gcId", 9L);
                                                value.putField("objectClass", stringClass);
                                                value.putField("count", 10L);
                                                value.putField("totalSize", 1_000L);
                                                value.putField(
                                                        "eventThread",
                                                        thread(thread, "histogram-worker", 43));
                                            }));
                        });
        assertThat(events(source, name).get(0).getThread()).isNotNull();
        assertThat(events(roundTrip(source), name).get(0).getThread()).isNotNull();
    }

    @Test
    void losslessGcPhaseParallelDoesNotInheritAPreviousWorkersThread() throws Exception {
        String name = "jdk.GCPhaseParallel";
        Path source =
                source(
                        "gc-phase-parallel-thread",
                        recording -> {
                            Type thread = threadType(recording);
                            TypedValue worker = thread(thread, "parallel-worker", 41);
                            Type phase =
                                    recording.registerType(
                                            name,
                                            "jdk.jfr.Event",
                                            fields -> {
                                                fields.addField("startTime", Types.Builtin.LONG);
                                                fields.addField("duration", Types.Builtin.LONG);
                                                fields.addField("gcId", Types.Builtin.LONG);
                                                fields.addField("name", Types.Builtin.STRING);
                                                fields.addField("gcWorkerId", Types.Builtin.INT);
                                                fields.addField("eventThread", thread);
                                            });
                            for (int i = 0; i < 2; i++) {
                                int index = i;
                                recording.writeEvent(
                                        phase.asValue(
                                                value -> {
                                                    value.putField(
                                                            "startTime", (index + 1L) * 1_000_000L);
                                                    value.putField("duration", 10L + index);
                                                    value.putField("gcId", 4L);
                                                    value.putField("name", "Parallel Phase");
                                                    value.putField("gcWorkerId", index + 1);
                                                    if (index == 0) {
                                                        value.putField("eventThread", worker);
                                                    }
                                                }));
                            }
                        });
        List<RecordedEvent> before = events(source, name);
        assertThat(before).hasSize(2);
        assertThat(before.get(0).getThread()).isNotNull();
        assertThat(before.get(1).getThread()).isNull();

        List<RecordedEvent> after = events(roundTrip(source), name);
        assertThat(after).hasSize(2);
        assertThat(after.get(1).getThread()).as("the source-null second worker").isNull();
    }
}

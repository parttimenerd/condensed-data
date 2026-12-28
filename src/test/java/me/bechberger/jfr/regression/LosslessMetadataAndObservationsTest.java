package me.bechberger.jfr.regression;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedInputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import jdk.jfr.AnnotationElement;
import jdk.jfr.Category;
import jdk.jfr.Description;
import jdk.jfr.Enabled;
import jdk.jfr.Event;
import jdk.jfr.EventType;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.Period;
import jdk.jfr.Recording;
import jdk.jfr.StackTrace;
import jdk.jfr.Threshold;
import jdk.jfr.ValueDescriptor;
import jdk.jfr.consumer.EventStream;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import me.bechberger.condensed.Compression;
import me.bechberger.condensed.CondensedInputStream;
import me.bechberger.condensed.CondensedOutputStream;
import me.bechberger.condensed.Message.StartMessage;
import me.bechberger.jfr.BasicJFRReader;
import me.bechberger.jfr.BasicJFRWriter;
import me.bechberger.jfr.CombiningJFRReader;
import me.bechberger.jfr.Configuration;
import me.bechberger.jfr.WritingJFRReader;
import me.bechberger.jfr.cli.Constants;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openjdk.jmc.flightrecorder.JfrLoaderToolkit;
import org.openjdk.jmc.flightrecorder.writer.RecordingImpl;
import org.openjdk.jmc.flightrecorder.writer.api.Recordings;
import org.openjdk.jmc.flightrecorder.writer.api.Type;
import org.openjdk.jmc.flightrecorder.writer.api.Types;

/** Mixed tiers, periodic events, metadata, chunk validity and high-cardinality threads. */
class LosslessMetadataAndObservationsTest {
    private static final Instant BASE = Instant.parse("2024-01-01T00:00:00Z");
    private static final long BASE_NANOS = BASE.getEpochSecond() * 1_000_000_000L;
    private static final String APP = "cd.Round17";

    @TempDir Path dir;

    @Name("cd.Marker")
    public static class MarkerEvent extends Event {}

    @Name("cd.Metadata")
    @Label("Metadata Ω 😀")
    @Description("Type description with \"quotes\", \\slash and\nnewline")
    @Category({"Application", "Round Seventeen"})
    @Period("17 ms")
    @Threshold("3 ms")
    @StackTrace(true)
    @Enabled(false)
    public static class MetadataEvent extends Event {
        @Label("Count Ω")
        @Description("Field description with \"quotes\" and\nnewline")
        int count;
    }

    private static Path condense(Path source, Path target, Configuration configuration)
            throws Exception {
        return condense(source, target, configuration, event -> true);
    }

    /** Copy of SegmentStore.condense, including its one-pass register-then-filter setup. */
    private static Path condense(
            Path source, Path target, Configuration configuration, Predicate<RecordedEvent> keep)
            throws Exception {
        try (OutputStream stream = Files.newOutputStream(target);
                var out =
                        new CondensedOutputStream(
                                stream,
                                new StartMessage(
                                        Constants.FORMAT_VERSION,
                                        "jfr-companion",
                                        "0.1",
                                        configuration.name(),
                                        Compression.DEFAULT));
                var events = new RecordingFile(source)) {
            var writer = new BasicJFRWriter(out, configuration);
            writer.setInlineStructTypes(BasicJFRWriter.readChunkInlineStructTypes(source));
            writer.setGmtOffsetMillis(BasicJFRWriter.readChunkGmtOffsetMillis(source));
            writer.writeConfigurationAndUniverseIfNeeded(
                    BasicJFRWriter.readChunkStartTimeNanos(source));
            writer.registerEventTypes(events.readEventTypes());
            while (events.hasMoreEvents()) {
                RecordedEvent event = events.readEvent();
                if (keep.test(event)) {
                    writer.processEvent(event);
                }
            }
            writer.close();
        }
        return target;
    }

    private static Path inflate(Path condensed, Path output) throws Exception {
        try (var in =
                new CondensedInputStream(
                        new BufferedInputStream(Files.newInputStream(condensed)))) {
            WritingJFRReader.toJFRFile(new BasicJFRReader(in), output);
        }
        return output;
    }

    private static Path combine(List<Path> condensed, Path output) throws Exception {
        try (var reader = CombiningJFRReader.fromPaths(condensed)) {
            WritingJFRReader.toJFRFile(reader, output);
        }
        return output;
    }

    private static List<RecordedEvent> events(Path file, String type) throws Exception {
        return RecordingFile.readAllEvents(file).stream()
                .filter(e -> e.getEventType().getName().equals(type))
                .toList();
    }

    private static Map<String, Object> annotations(Iterable<AnnotationElement> annotations) {
        var result = new TreeMap<String, Object>();
        for (AnnotationElement annotation : annotations) {
            result.put(annotation.getTypeName(), canonical(annotation.getValues()));
        }
        return result;
    }

    private static Object canonical(Object value) {
        if (value instanceof Object[] array) {
            return Arrays.stream(array)
                    .map(LosslessMetadataAndObservationsTest::canonical)
                    .toList();
        }
        if (value instanceof Iterable<?> iterable) {
            List<Object> result = new ArrayList<>();
            iterable.forEach(item -> result.add(canonical(item)));
            return result;
        }
        return value;
    }

    private static Map<String, String> settings(EventType type) {
        return type.getSettingDescriptors().stream()
                .collect(
                        Collectors.toMap(
                                s -> s.getName(),
                                s ->
                                        s.getTypeName()
                                                + "|"
                                                + s.getContentType()
                                                + "|"
                                                + s.getLabel()
                                                + "|"
                                                + s.getDescription()
                                                + "|"
                                                + s.getDefaultValue()
                                                + "|"
                                                + annotations(s.getAnnotationElements()),
                                (a, b) -> a + ";" + b,
                                TreeMap::new));
    }

    private Path metadataRoundTrip() throws Exception {
        Path source = dir.resolve("metadata-source.jfr");
        try (Recording recording = new Recording()) {
            recording.enable("cd.Metadata").withThreshold(Duration.ZERO).withoutStackTrace();
            recording.start();
            MetadataEvent event = new MetadataEvent();
            event.count = 42;
            event.commit();
            recording.stop();
            recording.dump(source);
        }
        assertThat(events(source, "cd.Metadata"))
                .singleElement()
                .satisfies(e -> assertThat(e.getInt("count")).isEqualTo(42));
        return inflate(
                condense(source, dir.resolve("metadata.cjfr"), Configuration.LOSSLESS),
                dir.resolve("metadata-out.jfr"));
    }

    @Test
    void losslessPreservesEventTypePresentationMetadata() throws Exception {
        Path output = metadataRoundTrip();
        EventType before =
                events(dir.resolve("metadata-source.jfr"), "cd.Metadata").get(0).getEventType();
        EventType after = events(output, "cd.Metadata").get(0).getEventType();
        assertThat(after.getLabel()).isEqualTo(before.getLabel());
        assertThat(after.getDescription()).isEqualTo(before.getDescription());
        assertThat(after.getCategoryNames()).isEqualTo(before.getCategoryNames());
        assertThat(annotations(after.getAnnotationElements()))
                .isEqualTo(annotations(before.getAnnotationElements()));
    }

    @Test
    void losslessPreservesFieldLabelsDescriptionsAndAnnotations() throws Exception {
        Path output = metadataRoundTrip();
        ValueDescriptor before =
                events(dir.resolve("metadata-source.jfr"), "cd.Metadata")
                        .get(0)
                        .getEventType()
                        .getField("count");
        ValueDescriptor after =
                events(output, "cd.Metadata").get(0).getEventType().getField("count");
        assertThat(after.getLabel()).isEqualTo(before.getLabel());
        assertThat(after.getDescription()).isEqualTo(before.getDescription());
        assertThat(annotations(after.getAnnotationElements()))
                .isEqualTo(annotations(before.getAnnotationElements()));
    }

    @Test
    @Disabled(
            "Known limitation: the setting descriptors of an event type (enabled, threshold,"
                + " stackTrace, custom ones) are not stored in the condensed file and the patched"
                + " JMC metadata writer cannot write them")
    void losslessPreservesEveryEventSettingDescriptor() throws Exception {
        Path output = metadataRoundTrip();
        EventType before =
                events(dir.resolve("metadata-source.jfr"), "cd.Metadata").get(0).getEventType();
        EventType after = events(output, "cd.Metadata").get(0).getEventType();
        assertThat(settings(after)).isEqualTo(settings(before));
        assertThat(after.isEnabled()).isEqualTo(before.isEnabled());
    }

    @Test
    @Disabled(
            "Known limitation: the event type without events is kept with its fields, label and"
                + " categories, but not with its setting descriptors (see the other disabled test)")
    void losslessKeepsMetadataForAnEnabledTypeWithNoEvents() throws Exception {
        Path source = dir.resolve("zero-source.jfr");
        try (Recording recording = new Recording()) {
            recording.enable("cd.Metadata").withThreshold(Duration.ZERO);
            recording.enable("cd.Marker");
            recording.start();
            new MarkerEvent().commit();
            recording.stop();
            recording.dump(source);
        }
        EventType before;
        try (var file = new RecordingFile(source)) {
            before =
                    file.readEventTypes().stream()
                            .filter(t -> t.getName().equals("cd.Metadata"))
                            .findFirst()
                            .orElseThrow();
        }
        Path output =
                inflate(
                        condense(source, dir.resolve("zero.cjfr"), Configuration.LOSSLESS),
                        dir.resolve("zero-out.jfr"));
        assertThat(events(output, "cd.Marker")).hasSize(1);
        try (var file = new RecordingFile(output)) {
            EventType after =
                    file.readEventTypes().stream()
                            .filter(t -> t.getName().equals("cd.Metadata"))
                            .findFirst()
                            .orElse(null);
            assertThat(after).as("zero-occurrence event type metadata").isNotNull();
            assertThat(after.getLabel()).isEqualTo(before.getLabel());
            assertThat(after.getCategoryNames()).isEqualTo(before.getCategoryNames());
            assertThat(settings(after)).isEqualTo(settings(before));
        }
    }

    private Path syntheticSource(String name, Consumer<RecordingImpl> body) throws Exception {
        return syntheticSource(name, false, body);
    }

    private Path syntheticSource(
            String name, boolean initializeJdkTypes, Consumer<RecordingImpl> body)
            throws Exception {
        Path source = dir.resolve(name + ".jfr");
        try (OutputStream output = Files.newOutputStream(source)) {
            var recording =
                    (RecordingImpl)
                            Recordings.newRecording(
                                    output,
                                    options -> {
                                        options.withStartTicks(1);
                                        options.withTimestamp(BASE_NANOS + 1);
                                        if (initializeJdkTypes) {
                                            options.withJdkTypeInitialization();
                                        }
                                    });
            body.accept(recording);
            recording.close();
        }
        return source;
    }

    private static Type appType(RecordingImpl recording) {
        return recording.registerType(
                APP,
                "jdk.jfr.Event",
                fields -> {
                    fields.addField("startTime", Types.Builtin.LONG);
                    fields.addField("duration", Types.Builtin.LONG);
                    fields.addField("id", Types.Builtin.INT);
                    fields.addField("payload", Types.Builtin.STRING);
                });
    }

    private static void app(RecordingImpl recording, Type type, int id, long atNanos) {
        recording.writeEvent(
                type.asValue(
                        value -> {
                            value.putField("startTime", atNanos);
                            value.putField("duration", 0L);
                            value.putField("id", id);
                            value.putField("payload", "event-" + id);
                        }));
    }

    private Path appSource(int count) throws Exception {
        Path source =
                syntheticSource(
                        "app-" + count,
                        recording -> {
                            Type type = appType(recording);
                            for (int i = 0; i < count; i++) {
                                app(recording, type, i, (i + 1L) * 1_000_000L);
                            }
                        });
        assertThat(events(source, APP).get(0).getStartTime()).isEqualTo(BASE.plusMillis(1));
        return source;
    }

    private static Map<Integer, RecordedEvent> appById(Path file) throws Exception {
        var result = new HashMap<Integer, RecordedEvent>();
        for (RecordedEvent event : events(file, APP)) {
            int id = event.getInt("id");
            assertThat(result.put(id, event)).as("duplicate application id %s", id).isNull();
        }
        return result;
    }

    @Test
    void inflatedFilePassesJdkSummaryAndMetadataTools() throws Exception {
        Path output =
                inflate(
                        condense(appSource(3), dir.resolve("tools.cjfr"), Configuration.LOSSLESS),
                        dir.resolve("tools-out.jfr"));
        String jfr = Path.of(System.getProperty("java.home"), "bin", "jfr").toString();
        for (List<String> arguments :
                List.of(List.of("summary"), List.of("metadata", "--events", APP))) {
            Path log = dir.resolve("jfr-tool-" + arguments.get(0) + ".log");
            List<String> command = new ArrayList<>();
            command.add(jfr);
            command.addAll(arguments);
            command.add(output.toString());
            Process process =
                    new ProcessBuilder(command)
                            .redirectErrorStream(true)
                            .redirectOutput(log.toFile())
                            .start();
            assertThat(process.waitFor(20, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue())
                    .as(Files.readString(log).substring(0, Math.min(2_000, (int) Files.size(log))))
                    .isZero();
            assertThat(Files.size(log)).isLessThan(1_000_000);
        }
    }

    @Test
    void inflatedFilePassesEventStreamAndRecordingFile() throws Exception {
        Path output =
                inflate(
                        condense(appSource(3), dir.resolve("stream.cjfr"), Configuration.LOSSLESS),
                        dir.resolve("stream-out.jfr"));
        assertThat(appById(output)).containsOnlyKeys(0, 1, 2);
        List<Integer> streamed = new ArrayList<>();
        try (EventStream stream = EventStream.openFile(output)) {
            stream.onEvent(APP, event -> streamed.add(event.getInt("id")));
            stream.start();
        }
        assertThat(streamed).containsExactlyInAnyOrder(0, 1, 2);
    }

    @Test
    void inflatedFilePassesJmcParser() throws Exception {
        Path output =
                inflate(
                        condense(appSource(3), dir.resolve("jmc.cjfr"), Configuration.LOSSLESS),
                        dir.resolve("jmc-out.jfr"));
        var loaded = JfrLoaderToolkit.loadEvents(output.toFile());
        assertThat(loaded.hasItems()).isTrue();
        assertThat(loaded.stream().mapToLong(iterable -> iterable.getItemCount()).sum())
                .isEqualTo(3);
    }

    @Test
    void inflatedSingleChunkHeaderIsInternallyValid() throws Exception {
        Path source =
                syntheticSource(
                        "header",
                        recording -> {
                            Type type = appType(recording);
                            app(recording, type, 1, 1_000_000L);
                            recording.writeEvent(
                                    type.asValue(
                                            value -> {
                                                value.putField("startTime", 2_000_000L);
                                                value.putField("duration", 3_000_000L);
                                                value.putField("id", 2);
                                                value.putField("payload", "event-2");
                                            }));
                        });
        Path output =
                inflate(
                        condense(source, dir.resolve("header.cjfr"), Configuration.LOSSLESS),
                        dir.resolve("header-out.jfr"));
        byte[] bytes = Files.readAllBytes(output);
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        assertThat(buffer.getInt(0)).isEqualTo(0x464c5200);
        assertThat(buffer.getShort(4)).isEqualTo((short) 2);
        long size = buffer.getLong(8);
        long constantPoolOffset = buffer.getLong(16);
        long metadataOffset = buffer.getLong(24);
        long startNanos = buffer.getLong(32);
        long durationNanos = buffer.getLong(40);
        assertThat(size).isEqualTo(bytes.length);
        assertThat(constantPoolOffset).isBetween(68L, size);
        assertThat(metadataOffset).isBetween(68L, size);
        assertThat(startNanos).isEqualTo(BASE_NANOS + 1);
        assertThat(durationNanos).isPositive();
        assertThat(startNanos + durationNanos).isGreaterThanOrEqualTo(BASE_NANOS + 5_000_000L);
    }

    @Test
    void mixedLosslessDefaultAndReducedSegmentsKeepEveryApplicationEventExactlyOnce()
            throws Exception {
        Path source = appSource(60);
        Path lossless =
                condense(
                        source,
                        dir.resolve("mixed-lossless.cjfr"),
                        Configuration.LOSSLESS,
                        e -> e.getEndTime().isBefore(BASE.plusMillis(20)));
        Path normal =
                condense(
                        source,
                        dir.resolve("mixed-default.cjfr"),
                        Configuration.DEFAULT,
                        e ->
                                !e.getEndTime().isBefore(BASE.plusMillis(20))
                                        && e.getEndTime().isBefore(BASE.plusMillis(40)));
        Path reduced =
                condense(
                        source,
                        dir.resolve("mixed-reduced.cjfr"),
                        Configuration.REDUCED,
                        e -> !e.getEndTime().isBefore(BASE.plusMillis(40)));
        Path output = combine(List.of(lossless, normal, reduced), dir.resolve("mixed-out.jfr"));
        var actual = appById(output);
        assertThat(actual.keySet()).isEqualTo(appById(source).keySet());
        actual.values()
                .forEach(
                        e ->
                                assertThat(e.getString("payload"))
                                        .isEqualTo("event-" + e.getInt("id")));
    }

    private Path changingPeriodicSource() throws Exception {
        return syntheticSource(
                "periodic-changing",
                recording -> {
                    Type cpu =
                            recording.registerType(
                                    "jdk.CPULoad",
                                    "jdk.jfr.Event",
                                    fields -> {
                                        fields.addField("startTime", Types.Builtin.LONG);
                                        fields.addField("duration", Types.Builtin.LONG);
                                        fields.addField("jvmUser", Types.Builtin.FLOAT);
                                        fields.addField("jvmSystem", Types.Builtin.FLOAT);
                                        fields.addField("machineTotal", Types.Builtin.FLOAT);
                                    });
                    for (int i = 0; i < 4; i++) {
                        int index = i;
                        recording.writeEvent(
                                cpu.asValue(
                                        value -> {
                                            value.putField("startTime", (index + 1L) * 1_000_000L);
                                            value.putField("duration", 0L);
                                            value.putField("jvmUser", 0.1f + index * 0.1f);
                                            value.putField("jvmSystem", 0.05f + index * 0.05f);
                                            value.putField("machineTotal", 0.2f + index * 0.1f);
                                        }));
                    }
                    Type app = appType(recording);
                    for (int i = 0; i < 4; i++) {
                        app(recording, app, i, (i + 1L) * 1_000_000L);
                    }
                });
    }

    @Test
    void changingCpuLoadSamplesSurviveDefaultAndReducedRoundTrips() throws Exception {
        Path source = changingPeriodicSource();
        for (Configuration configuration : List.of(Configuration.DEFAULT, Configuration.REDUCED)) {
            Path output =
                    inflate(
                            condense(
                                    source,
                                    dir.resolve("cpu-" + configuration.name() + ".cjfr"),
                                    configuration),
                            dir.resolve("cpu-" + configuration.name() + "-out.jfr"));
            assertThat(events(output, "jdk.CPULoad")).hasSize(4);
            assertThat(appById(output)).hasSize(4);
        }
    }

    @Test
    void changingCpuLoadSamplesSurviveMixedTierSegments() throws Exception {
        Path source = changingPeriodicSource();
        Path first =
                condense(
                        source,
                        dir.resolve("cpu-segment-a.cjfr"),
                        Configuration.DEFAULT,
                        e -> e.getEndTime().isBefore(BASE.plusMillis(2)));
        Path second =
                condense(
                        source,
                        dir.resolve("cpu-segment-b.cjfr"),
                        Configuration.REDUCED,
                        e -> !e.getEndTime().isBefore(BASE.plusMillis(2)));
        Path output = combine(List.of(first, second), dir.resolve("cpu-mixed-out.jfr"));
        List<RecordedEvent> before = events(source, "jdk.CPULoad");
        List<RecordedEvent> after = events(output, "jdk.CPULoad");
        assertThat(after).hasSameSizeAs(before);
        for (int i = 0; i < before.size(); i++) {
            assertThat(after.get(i).getFloat("jvmUser"))
                    .isEqualTo(before.get(i).getFloat("jvmUser"));
            assertThat(after.get(i).getFloat("jvmSystem"))
                    .isEqualTo(before.get(i).getFloat("jvmSystem"));
            assertThat(after.get(i).getFloat("machineTotal"))
                    .isEqualTo(before.get(i).getFloat("machineTotal"));
        }
    }

    private Path repeatedSummarySource() throws Exception {
        return syntheticSource(
                "repeated-summary",
                recording -> {
                    Type summary =
                            recording.registerType(
                                    "jdk.GCHeapSummary",
                                    "jdk.jfr.Event",
                                    fields -> {
                                        fields.addField("startTime", Types.Builtin.LONG);
                                        fields.addField("duration", Types.Builtin.LONG);
                                        fields.addField("gcId", Types.Builtin.LONG);
                                        fields.addField("when", Types.Builtin.STRING);
                                        fields.addField("heapUsed", Types.Builtin.LONG);
                                        fields.addField("heapCommitted", Types.Builtin.LONG);
                                    });
                    for (int i = 0; i < 2; i++) {
                        int index = i;
                        recording.writeEvent(
                                summary.asValue(
                                        value -> {
                                            value.putField("startTime", (index + 1L) * 1_000_000L);
                                            value.putField("duration", 0L);
                                            value.putField("gcId", 7L);
                                            value.putField("when", "After GC");
                                            value.putField("heapUsed", 100L + index);
                                            value.putField("heapCommitted", 1_000L + index);
                                        }));
                    }
                });
    }

    @Test
    void losslessKeepsRepeatedGcHeapSummaryObservations() throws Exception {
        Path source = repeatedSummarySource();
        assertThat(events(source, "jdk.GCHeapSummary")).hasSize(2);
        Path output =
                inflate(
                        condense(
                                source,
                                dir.resolve("repeated-summary.cjfr"),
                                Configuration.LOSSLESS),
                        dir.resolve("repeated-summary-out.jfr"));
        assertThat(events(output, "jdk.GCHeapSummary")).hasSize(2);
    }

    private Path repeatedObjectCountSource() throws Exception {
        return syntheticSource(
                "repeated-object-count",
                true,
                recording -> {
                    Type symbol =
                            recording
                                    .getTypes()
                                    .getOrAdd(
                                            "jdk.types.Symbol",
                                            true,
                                            fields ->
                                                    fields.addField(
                                                            "string", Types.Builtin.STRING));
                    Type objectClass =
                            recording
                                    .getTypes()
                                    .getOrAdd(
                                            "java.lang.Class",
                                            true,
                                            fields -> fields.addField("name", symbol));
                    var stringClass =
                            objectClass.asValue(
                                    value ->
                                            value.putField(
                                                    "name",
                                                    symbol.asValue(
                                                            name ->
                                                                    name.putField(
                                                                            "string",
                                                                            "java.lang.String"))));
                    Type count =
                            recording.registerType(
                                    "jdk.ObjectCount",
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
                                            value.putField("startTime", (index + 1L) * 1_000_000L);
                                            value.putField("duration", 0L);
                                            value.putField("gcId", 9L);
                                            value.putField("objectClass", stringClass);
                                            value.putField("count", 10L + index);
                                            value.putField("totalSize", 1_000L + index);
                                        }));
                    }
                });
    }

    @Test
    void losslessKeepsRepeatedObjectCountObservations() throws Exception {
        Path source = repeatedObjectCountSource();
        assertThat(events(source, "jdk.ObjectCount")).hasSize(2);
        Path output =
                inflate(
                        condense(
                                source,
                                dir.resolve("repeated-object-count.cjfr"),
                                Configuration.LOSSLESS),
                        dir.resolve("repeated-object-count-out.jfr"));
        assertThat(events(output, "jdk.ObjectCount")).hasSize(2);
    }

    @Test
    void objectCountRowsFromDifferentGcsSurviveAllTiers() throws Exception {
        Path source =
                syntheticSource(
                        "object-count-different-gcs",
                        true,
                        recording -> {
                            Type symbol =
                                    recording
                                            .getTypes()
                                            .getOrAdd(
                                                    "jdk.types.Symbol",
                                                    true,
                                                    fields ->
                                                            fields.addField(
                                                                    "string",
                                                                    Types.Builtin.STRING));
                            Type objectClass =
                                    recording
                                            .getTypes()
                                            .getOrAdd(
                                                    "java.lang.Class",
                                                    true,
                                                    fields -> fields.addField("name", symbol));
                            var stringClass =
                                    objectClass.asValue(
                                            value ->
                                                    value.putField(
                                                            "name",
                                                            symbol.asValue(
                                                                    name ->
                                                                            name.putField(
                                                                                    "string",
                                                                                    "java.lang.String"))));
                            Type count =
                                    recording.registerType(
                                            "jdk.ObjectCount",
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
                                                    value.putField("gcId", 20L + index);
                                                    value.putField("objectClass", stringClass);
                                                    value.putField("count", 10L + index);
                                                    value.putField("totalSize", 1_000L + index);
                                                }));
                            }
                        });
        for (Configuration configuration :
                List.of(Configuration.LOSSLESS, Configuration.DEFAULT, Configuration.REDUCED)) {
            Path output =
                    inflate(
                            condense(
                                    source,
                                    dir.resolve("object-gcs-" + configuration.name() + ".cjfr"),
                                    configuration),
                            dir.resolve("object-gcs-" + configuration.name() + "-out.jfr"));
            assertThat(events(output, "jdk.ObjectCount"))
                    .extracting(e -> e.getLong("gcId"))
                    .containsExactlyInAnyOrder(20L, 21L);
        }
    }

    @Test
    void distinctThreadAllocationSamplesSurviveLossyRoundTrips() throws Exception {
        Path source =
                syntheticSource(
                        "thread-allocation",
                        recording -> {
                            Type thread =
                                    recording
                                            .getTypes()
                                            .getOrAdd(
                                                    "java.lang.Thread",
                                                    true,
                                                    fields -> {
                                                        fields.addField(
                                                                "javaName", Types.Builtin.STRING);
                                                        fields.addField(
                                                                "javaThreadId", Types.Builtin.LONG);
                                                    });
                            var worker =
                                    thread.asValue(
                                            value -> {
                                                value.putField("javaName", "worker");
                                                value.putField("javaThreadId", 123L);
                                            });
                            Type allocation =
                                    recording.registerType(
                                            "jdk.ThreadAllocationStatistics",
                                            "jdk.jfr.Event",
                                            fields -> {
                                                fields.addField("startTime", Types.Builtin.LONG);
                                                fields.addField("duration", Types.Builtin.LONG);
                                                fields.addField("allocated", Types.Builtin.LONG);
                                                fields.addField("thread", thread);
                                            });
                            for (int i = 0; i < 3; i++) {
                                int index = i;
                                recording.writeEvent(
                                        allocation.asValue(
                                                value -> {
                                                    value.putField(
                                                            "startTime", (index + 1L) * 1_000_000L);
                                                    value.putField("duration", 0L);
                                                    value.putField("allocated", 100L + index);
                                                    value.putField("thread", worker);
                                                }));
                            }
                        });
        for (Configuration configuration : List.of(Configuration.DEFAULT, Configuration.REDUCED)) {
            Path output =
                    inflate(
                            condense(
                                    source,
                                    dir.resolve("allocation-" + configuration.name() + ".cjfr"),
                                    configuration),
                            dir.resolve("allocation-" + configuration.name() + "-out.jfr"));
            assertThat(events(output, "jdk.ThreadAllocationStatistics"))
                    .extracting(e -> e.getLong("allocated"))
                    .containsExactlyInAnyOrder(100L, 101L, 102L);
        }
    }

    @Test
    void losslessGcHeapSummaryKeepsItsEventThread() throws Exception {
        Path source =
                syntheticSource(
                        "summary-thread",
                        recording -> {
                            Type thread =
                                    recording
                                            .getTypes()
                                            .getOrAdd(
                                                    "java.lang.Thread",
                                                    true,
                                                    fields -> {
                                                        fields.addField(
                                                                "javaName", Types.Builtin.STRING);
                                                        fields.addField(
                                                                "javaThreadId", Types.Builtin.LONG);
                                                    });
                            var worker =
                                    thread.asValue(
                                            value -> {
                                                value.putField("javaName", "summary-worker");
                                                value.putField("javaThreadId", 456L);
                                            });
                            Type summary =
                                    recording.registerType(
                                            "jdk.GCHeapSummary",
                                            "jdk.jfr.Event",
                                            fields -> {
                                                fields.addField("startTime", Types.Builtin.LONG);
                                                fields.addField("duration", Types.Builtin.LONG);
                                                fields.addField("gcId", Types.Builtin.LONG);
                                                fields.addField("when", Types.Builtin.STRING);
                                                fields.addField("heapUsed", Types.Builtin.LONG);
                                                fields.addField("eventThread", thread);
                                            });
                            recording.writeEvent(
                                    summary.asValue(
                                            value -> {
                                                value.putField("startTime", 1_000_000L);
                                                value.putField("duration", 0L);
                                                value.putField("gcId", 8L);
                                                value.putField("when", "After GC");
                                                value.putField("heapUsed", 123L);
                                                value.putField("eventThread", worker);
                                            }));
                        });
        RecordedEvent original = events(source, "jdk.GCHeapSummary").get(0);
        assertThat(original.getThread().getJavaName()).isEqualTo("summary-worker");
        Path output =
                inflate(
                        condense(
                                source, dir.resolve("summary-thread.cjfr"), Configuration.LOSSLESS),
                        dir.resolve("summary-thread-out.jfr"));
        RecordedEvent actual = events(output, "jdk.GCHeapSummary").get(0);
        assertThat(actual.getThread()).isNotNull();
        assertThat(actual.getThread().getJavaName()).isEqualTo("summary-worker");
        assertThat(actual.getThread().getJavaThreadId()).isEqualTo(456L);
    }

    @Test
    void largeInflatedChunkHasValidBoundsAndAllEventsRemainReadable() throws Exception {
        int count = 20_001;
        Path source = appSource(count);
        assertThat(Files.size(source)).isLessThan(4_000_000);
        Path output =
                inflate(
                        condense(source, dir.resolve("rotated.cjfr"), Configuration.LOSSLESS),
                        dir.resolve("rotated-out.jfr"));
        assertThat(appById(output)).hasSize(count);
        byte[] bytes = Files.readAllBytes(output);
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        int chunks = 0;
        for (long position = 0; position < bytes.length; chunks++) {
            assertThat(position + 68).isLessThanOrEqualTo((long) bytes.length);
            int offset = Math.toIntExact(position);
            assertThat(buffer.getInt(offset)).isEqualTo(0x464c5200);
            long size = buffer.getLong(offset + 8);
            assertThat(size).isBetween(68L, bytes.length - position);
            assertThat(buffer.getLong(offset + 32)).isPositive();
            assertThat(buffer.getLong(offset + 40)).isPositive();
            position += size;
            assertThat(position).isLessThanOrEqualTo((long) bytes.length);
            if (position == bytes.length) {
                chunks++;
                break;
            }
        }
        assertThat(chunks).isEqualTo(1);
    }

    @Test
    void fiveThousandDistinctThreadsSurviveLossless() throws Exception {
        int count = 5_000;
        Path source =
                syntheticSource(
                        "many-threads",
                        recording -> {
                            Type thread =
                                    recording
                                            .getTypes()
                                            .getOrAdd(
                                                    "java.lang.Thread",
                                                    true,
                                                    fields -> {
                                                        fields.addField(
                                                                "javaName", Types.Builtin.STRING);
                                                        fields.addField(
                                                                "javaThreadId", Types.Builtin.LONG);
                                                    });
                            Type app =
                                    recording.registerType(
                                            APP,
                                            "jdk.jfr.Event",
                                            fields -> {
                                                fields.addField("startTime", Types.Builtin.LONG);
                                                fields.addField("duration", Types.Builtin.LONG);
                                                fields.addField("id", Types.Builtin.INT);
                                                fields.addField("eventThread", thread);
                                            });
                            for (int i = 0; i < count; i++) {
                                int id = i;
                                var worker =
                                        thread.asValue(
                                                value -> {
                                                    value.putField("javaName", "worker-" + id);
                                                    value.putField("javaThreadId", 10_000L + id);
                                                });
                                recording.writeEvent(
                                        app.asValue(
                                                value -> {
                                                    value.putField("startTime", id + 1L);
                                                    value.putField("duration", 0L);
                                                    value.putField("id", id);
                                                    value.putField("eventThread", worker);
                                                }));
                            }
                        });
        assertThat(Files.size(source)).isLessThan(4_000_000);
        assertThat(events(source, APP)).hasSize(count);
        assertThat(events(source, APP).get(0).getThread().getJavaThreadId()).isEqualTo(10_000L);
        Path output =
                inflate(
                        condense(source, dir.resolve("many-threads.cjfr"), Configuration.LOSSLESS),
                        dir.resolve("many-threads-out.jfr"));
        assertThat(Files.size(output)).isLessThan(4_000_000);
        List<RecordedEvent> actual = events(output, APP);
        assertThat(actual).hasSize(count);
        for (RecordedEvent event : actual) {
            int id = event.getInt("id");
            assertThat(event.getThread().getJavaName()).isEqualTo("worker-" + id);
            assertThat(event.getThread().getJavaThreadId()).isEqualTo(10_000L + id);
        }
    }
}

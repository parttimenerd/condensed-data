package me.bechberger.jfr.regression;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedInputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import jdk.jfr.AnnotationElement;
import jdk.jfr.Description;
import jdk.jfr.Event;
import jdk.jfr.EventFactory;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.Recording;
import jdk.jfr.Timespan;
import jdk.jfr.ValueDescriptor;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedObject;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openjdk.jmc.flightrecorder.writer.RecordingImpl;
import org.openjdk.jmc.flightrecorder.writer.api.Recordings;
import org.openjdk.jmc.flightrecorder.writer.api.Type;
import org.openjdk.jmc.flightrecorder.writer.api.Types;

/** Schema evolution below the event's top-level fields (nested structs) and in its metadata. */
class NestedSchemaEvolutionTest {
    private static final Instant BASE = Instant.parse("2026-01-01T00:00:00Z");
    private static final long BASE_NANOS = BASE.getEpochSecond() * 1_000_000_000L;
    private static final String NESTED = "cd.Nested";
    private static final String DYNAMIC = "cd.Metadata";

    @TempDir Path dir;

    private Path nestedSource(int version) throws Exception {
        Path source = dir.resolve("nested-v" + version + ".jfr");
        try (OutputStream output = Files.newOutputStream(source)) {
            var recording =
                    (RecordingImpl)
                            Recordings.newRecording(
                                    output,
                                    options -> {
                                        options.withStartTicks(1 + version);
                                        options.withTimestamp(BASE_NANOS + version);
                                    });
            Type payload =
                    recording
                            .getTypes()
                            .getOrAdd(
                                    "cd.Payload",
                                    false,
                                    fields -> {
                                        if (version == 1) {
                                            fields.addField("id", Types.Builtin.INT);
                                        } else {
                                            fields.addField("id", Types.Builtin.LONG);
                                            fields.addField("extra", Types.Builtin.STRING);
                                        }
                                    });
            Type event =
                    recording.registerType(
                            NESTED,
                            "jdk.jfr.Event",
                            fields -> {
                                fields.addField("startTime", Types.Builtin.LONG);
                                fields.addField("duration", Types.Builtin.LONG);
                                fields.addField("payload", payload);
                            });
            var payloadValue =
                    payload.asValue(
                            value -> {
                                if (version == 1) {
                                    value.putField("id", 7);
                                } else {
                                    value.putField("id", 7_000_000_000L);
                                }
                                if (version == 2) {
                                    value.putField("extra", "second-layout");
                                }
                            });
            recording.writeEvent(
                    event.asValue(
                            value -> {
                                value.putField("startTime", 1_000_000L);
                                value.putField("duration", 0L);
                                value.putField("payload", payloadValue);
                            }));
            recording.close();
        }
        return source;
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

    private static Path combine(Path a, Path b, Path output) throws Exception {
        try (var reader = CombiningJFRReader.fromPaths(List.of(a, b))) {
            WritingJFRReader.toJFRFile(reader, output);
        }
        return output;
    }

    private static Path inflate(Path source, Path output) throws Exception {
        try (var in =
                new CondensedInputStream(new BufferedInputStream(Files.newInputStream(source)))) {
            WritingJFRReader.toJFRFile(new BasicJFRReader(in), output);
        }
        return output;
    }

    private static List<RecordedEvent> events(Path source, String type) throws Exception {
        return RecordingFile.readAllEvents(source).stream()
                .filter(e -> e.getEventType().getName().equals(type))
                .toList();
    }

    @Test
    void combinedEventsKeepTheirOwnNestedStructLayout() throws Exception {
        Path first = nestedSource(1);
        Path second = nestedSource(2);
        Path secondAlone =
                inflate(
                        condense(second, dir.resolve("nested-v2-alone.cjfr")),
                        dir.resolve("nested-v2-alone.jfr"));
        RecordedObject control = events(secondAlone, NESTED).get(0).getValue("payload");
        assertThat(control.getLong("id")).isEqualTo(7_000_000_000L);
        assertThat(control.getString("extra")).isEqualTo("second-layout");

        Path output =
                combine(
                        condense(first, dir.resolve("nested-v1.cjfr")),
                        condense(second, dir.resolve("nested-v2.cjfr")),
                        dir.resolve("nested-combined.jfr"));
        List<RecordedEvent> actual = events(output, NESTED);
        assertThat(actual).hasSize(2);
        Object laterValue = actual.get(1).getValue("payload");
        assertThat(laterValue)
                .as("the second event's nested payload")
                .isInstanceOf(RecordedObject.class);
        RecordedObject later = (RecordedObject) laterValue;
        assertThat(later.getLong("id")).isEqualTo(7_000_000_000L);
        assertThat(later.getString("extra")).isEqualTo("second-layout");
    }

    /** Separate app-version JVMs, so their same-named event types have independent metadata ids. */
    public static final class MetadataChild {
        public static void main(String[] args) throws Exception {
            int version = Integer.parseInt(args[0]);
            Path output = Path.of(args[1]);
            String timespanUnit = version == 1 ? Timespan.MILLISECONDS : Timespan.NANOSECONDS;
            var factory =
                    EventFactory.create(
                            List.of(
                                    new AnnotationElement(Name.class, DYNAMIC),
                                    new AnnotationElement(Label.class, "type-v" + version),
                                    new AnnotationElement(
                                            Description.class, "description-v" + version)),
                            List.of(
                                    new ValueDescriptor(
                                            String.class,
                                            "msg",
                                            List.of(
                                                    new AnnotationElement(
                                                            Label.class, "message-v" + version))),
                                    new ValueDescriptor(
                                            long.class,
                                            "elapsed",
                                            List.of(
                                                    new AnnotationElement(
                                                            Timespan.class, timespanUnit)))));
            factory.register();
            try (Recording recording = new Recording()) {
                recording.enable(DYNAMIC);
                recording.start();
                Event event = factory.newEvent();
                event.begin();
                event.set(0, "v" + version);
                event.set(1, 1_000L);
                event.commit();
                recording.stop();
                recording.dump(output);
            }
        }
    }

    private Path dynamicSource(int version) throws Exception {
        Path source = dir.resolve("metadata-v" + version + ".jfr");
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Process process =
                new ProcessBuilder(
                                java,
                                "-cp",
                                System.getProperty("java.class.path"),
                                MetadataChild.class.getName(),
                                Integer.toString(version),
                                source.toString())
                        .redirectErrorStream(true)
                        .start();
        String log = new String(process.getInputStream().readNBytes(4096));
        assertThat(process.waitFor(20, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).as(log).isZero();
        return source;
    }

    @Test
    void combinedSameShapeEventsKeepTheirOwnTypeAndFieldAnnotations() throws Exception {
        Path first = dynamicSource(1);
        Path second = dynamicSource(2);
        Path secondAlone =
                inflate(
                        condense(second, dir.resolve("metadata-v2-alone.cjfr")),
                        dir.resolve("metadata-v2-alone.jfr"));
        RecordedEvent control = events(secondAlone, DYNAMIC).get(0);
        assertThat(control.getEventType().getLabel()).isEqualTo("type-v2");
        assertThat(control.getEventType().getField("msg").getLabel()).isEqualTo("message-v2");

        Path output =
                combine(
                        condense(first, dir.resolve("metadata-v1.cjfr")),
                        condense(second, dir.resolve("metadata-v2.cjfr")),
                        dir.resolve("metadata-combined.jfr"));
        RecordedEvent later =
                events(output, DYNAMIC).stream()
                        .filter(e -> e.getString("msg").equals("v2"))
                        .findFirst()
                        .orElseThrow();
        assertThat(later.getEventType().getLabel()).isEqualTo("type-v2");
        assertThat(later.getEventType().getDescription()).isEqualTo("description-v2");
        assertThat(later.getEventType().getField("msg").getLabel()).isEqualTo("message-v2");
    }

    @Test
    void combinedSameShapeEventsKeepTheirOwnTimespanUnits() throws Exception {
        Path first = dynamicSource(1);
        Path second = dynamicSource(2);
        List<RecordedEvent> expected = new ArrayList<>();
        for (Path source : List.of(first, second)) {
            Path alone =
                    inflate(
                            condense(source, dir.resolve(source.getFileName() + ".alone.cjfr")),
                            dir.resolve(source.getFileName() + ".alone.jfr"));
            expected.addAll(events(alone, DYNAMIC));
        }
        assertThat(expected)
                .extracting(e -> e.getDuration("elapsed"))
                .containsExactly(Duration.ofMillis(1_000), Duration.ofNanos(1_000));

        Path output =
                combine(
                        condense(first, dir.resolve("units-v1.cjfr")),
                        condense(second, dir.resolve("units-v2.cjfr")),
                        dir.resolve("units-combined.jfr"));
        assertThat(events(output, DYNAMIC))
                .extracting(e -> e.getDuration("elapsed"))
                .containsExactlyInAnyOrder(Duration.ofMillis(1_000), Duration.ofNanos(1_000));
    }
}

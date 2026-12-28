package me.bechberger.jfr.regression;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedInputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import jdk.jfr.consumer.RecordedObject;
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
import org.openjdk.jmc.flightrecorder.writer.api.TypedFieldBuilder;
import org.openjdk.jmc.flightrecorder.writer.api.TypedValue;
import org.openjdk.jmc.flightrecorder.writer.api.Types;

/**
 * Unsigned maxima in a JDK-named event and below a nested struct, not only in flat custom events.
 */
class UnsignedContainerTest {
    private static final Instant BASE = Instant.parse("2026-01-01T00:00:00Z");

    @TempDir Path dir;

    private static void unsigned(TypedFieldBuilder field) {
        field.addAnnotation(Types.JDK.ANNOTATION_UNSIGNED, "true");
    }

    private static void standardFields(
            org.openjdk.jmc.flightrecorder.writer.api.TypeStructureBuilder fields) {
        fields.addField("startTime", Types.Builtin.LONG);
        fields.addField("duration", Types.Builtin.LONG);
    }

    private RecordingImpl recording(OutputStream output) {
        return (RecordingImpl)
                Recordings.newRecording(
                        output,
                        options -> {
                            options.withStartTicks(1);
                            options.withTimestamp(BASE.getEpochSecond() * 1_000_000_000L + 1);
                            options.withJdkTypeInitialization();
                        });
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

    @Test
    void jdkEventUnsignedByteMaximumCondensesAndRoundTrips() throws Exception {
        String typeName = "jdk.UnsignedByte";
        Path source = dir.resolve("jdk-unsigned.jfr");
        try (OutputStream output = Files.newOutputStream(source)) {
            var recording = recording(output);
            Type event =
                    recording.registerType(
                            typeName,
                            "jdk.jfr.Event",
                            fields -> {
                                standardFields(fields);
                                fields.addField(
                                        "value",
                                        Types.Builtin.BYTE,
                                        UnsignedContainerTest::unsigned);
                            });
            recording.writeEvent(
                    event.asValue(
                            value -> {
                                value.putField("startTime", 1_000_000L);
                                value.putField("duration", 0L);
                                value.putField("value", (byte) 0xff);
                            }));
            recording.close();
        }
        assertThat(RecordingFile.readAllEvents(source))
                .filteredOn(e -> e.getEventType().getName().equals(typeName))
                .singleElement()
                .satisfies(e -> assertThat(Byte.toUnsignedInt(e.getByte("value"))).isEqualTo(255));
        Path back =
                inflate(
                        condense(source, dir.resolve("jdk-unsigned.cjfr")),
                        dir.resolve("jdk-unsigned-out.jfr"));
        assertThat(RecordingFile.readAllEvents(back))
                .filteredOn(e -> e.getEventType().getName().equals(typeName))
                .singleElement()
                .satisfies(e -> assertThat(Byte.toUnsignedInt(e.getByte("value"))).isEqualTo(255));
    }

    private Path nestedSource() throws Exception {
        Path source = dir.resolve("unsigned-nested.jfr");
        try (OutputStream output = Files.newOutputStream(source)) {
            var recording = recording(output);
            Type payload =
                    recording
                            .getTypes()
                            .getOrAdd(
                                    "cd.UnsignedPayload",
                                    false,
                                    fields -> {
                                        fields.addField(
                                                "value",
                                                Types.Builtin.SHORT,
                                                UnsignedContainerTest::unsigned);
                                        fields.addField("marker", Types.Builtin.BOOLEAN);
                                    });
            TypedValue payloadValue =
                    payload.asValue(
                            value -> {
                                value.putField("value", (short) 0xffff);
                                value.putField("marker", true);
                            });
            Type event =
                    recording.registerType(
                            "cd.UnsignedEnvelope",
                            "jdk.jfr.Event",
                            fields -> {
                                standardFields(fields);
                                fields.addField("payload", payload);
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

    private static void assertUnsignedNestedValue(Path file) throws Exception {
        var event =
                RecordingFile.readAllEvents(file).stream()
                        .filter(e -> e.getEventType().getName().equals("cd.UnsignedEnvelope"))
                        .findFirst()
                        .orElseThrow();
        RecordedObject payload = (RecordedObject) event.getValue("payload");
        assertThat(Short.toUnsignedInt(payload.getShort("value"))).isEqualTo(65_535);
    }

    @Test
    void nestedUnsignedShortMaximumCondensesAndRoundTrips() throws Exception {
        Path source = nestedSource();
        assertUnsignedNestedValue(source);
        Path back =
                inflate(
                        condense(source, dir.resolve("unsigned-nested.cjfr")),
                        dir.resolve("unsigned-nested-out.jfr"));
        assertUnsignedNestedValue(back);
    }
}

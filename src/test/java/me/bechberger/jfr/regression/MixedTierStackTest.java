package me.bechberger.jfr.regression;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedInputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openjdk.jmc.flightrecorder.writer.RecordingImpl;
import org.openjdk.jmc.flightrecorder.writer.api.Recordings;
import org.openjdk.jmc.flightrecorder.writer.api.Type;
import org.openjdk.jmc.flightrecorder.writer.api.TypedFieldBuilder;
import org.openjdk.jmc.flightrecorder.writer.api.TypedValue;
import org.openjdk.jmc.flightrecorder.writer.api.Types;

/** An older REDUCED segment followed by a newer LOSSLESS segment with stack traces. */
class MixedTierStackTest {
    private static final Instant BASE = Instant.parse("2026-01-01T00:00:00Z");
    private static final String EVENT = "cd.StackCarrier";

    @TempDir Path dir;

    private Path source(String name, int id, String methodName) throws Exception {
        Path source = dir.resolve(name + ".jfr");
        try (OutputStream output = Files.newOutputStream(source)) {
            var recording =
                    (RecordingImpl)
                            Recordings.newRecording(
                                    output,
                                    options -> {
                                        options.withStartTicks(id);
                                        options.withTimestamp(
                                                BASE.getEpochSecond() * 1_000_000_000L + id);
                                    });
            Type frameType =
                    recording
                            .getTypes()
                            .getOrAdd(
                                    "jdk.types.FrameType",
                                    true,
                                    fields -> fields.addField("description", Types.Builtin.STRING));
            var jit = frameType.asValue(value -> value.putField("description", "JIT compiled"));
            Type symbol =
                    recording
                            .getTypes()
                            .getOrAdd(
                                    "jdk.types.Symbol",
                                    true,
                                    fields -> fields.addField("string", Types.Builtin.STRING));
            Type classType =
                    recording
                            .getTypes()
                            .getOrAdd(
                                    "java.lang.Class",
                                    true,
                                    fields -> fields.addField("name", symbol));
            var classValue =
                    classType.asValue(
                            value ->
                                    value.putField(
                                            "name",
                                            symbol.asValue(
                                                    s ->
                                                            s.putField(
                                                                    "string",
                                                                    "java.lang.Object"))));
            Type method =
                    recording
                            .getTypes()
                            .getOrAdd(
                                    "jdk.types.Method",
                                    true,
                                    fields -> {
                                        fields.addField("type", classType);
                                        fields.addField("name", Types.Builtin.STRING);
                                        fields.addField("descriptor", Types.Builtin.STRING);
                                    });
            var methodValue =
                    method.asValue(
                            value -> {
                                value.putField("type", classValue);
                                value.putField("name", methodName);
                                value.putField("descriptor", "()V");
                            });
            Type stackFrame =
                    recording
                            .getTypes()
                            .getOrAdd(
                                    "jdk.types.StackFrame",
                                    false,
                                    fields -> {
                                        fields.addField("method", method);
                                        fields.addField("lineNumber", Types.Builtin.INT);
                                        fields.addField("bytecodeIndex", Types.Builtin.INT);
                                        fields.addField("type", frameType);
                                    });
            TypedValue frame =
                    stackFrame.asValue(
                            value -> {
                                value.putField("method", methodValue);
                                value.putField("lineNumber", 100 + id);
                                value.putField("bytecodeIndex", 3 + id);
                                value.putField("type", jit);
                            });
            Type stackTrace =
                    recording
                            .getTypes()
                            .getOrAdd(
                                    "jdk.types.StackTrace",
                                    true,
                                    fields -> {
                                        fields.addField("truncated", Types.Builtin.BOOLEAN);
                                        fields.addField(
                                                "frames", stackFrame, TypedFieldBuilder::asArray);
                                    });
            TypedValue trace =
                    stackTrace.asValue(
                            value -> {
                                value.putField("truncated", false);
                                value.putField("frames", new TypedValue[] {frame});
                            });
            Type event =
                    recording.registerType(
                            EVENT,
                            "jdk.jfr.Event",
                            fields -> {
                                fields.addField("startTime", Types.Builtin.LONG);
                                fields.addField("duration", Types.Builtin.LONG);
                                fields.addField("id", Types.Builtin.INT);
                                fields.addField("stackTrace", stackTrace);
                            });
            recording.writeEvent(
                    event.asValue(
                            value -> {
                                value.putField("startTime", id * 1_000_000L);
                                value.putField("duration", 0L);
                                value.putField("id", id);
                                value.putField("stackTrace", trace);
                            }));
            recording.close();
        }
        return source;
    }

    private static Path condense(Path source, Path target, Configuration configuration)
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
                                        Compression.DEFAULT))) {
            var writer = new BasicJFRWriter(out, configuration);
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

    private static List<RecordedEvent> events(Path source) throws Exception {
        return RecordingFile.readAllEvents(source).stream()
                .filter(e -> e.getEventType().getName().equals(EVENT))
                .toList();
    }

    @Test
    void reducedThenLosslessCombinesWithoutStackFrameTypeConfusion() throws Exception {
        Path reducedSource = source("reduced-source", 1, "reducedSite");
        Path losslessSource = source("lossless-source", 2, "losslessSite");
        Path reduced = condense(reducedSource, dir.resolve("reduced.cjfr"), Configuration.REDUCED);
        Path lossless =
                condense(losslessSource, dir.resolve("lossless.cjfr"), Configuration.LOSSLESS);
        Path losslessControl = inflate(lossless, dir.resolve("lossless-control.jfr"));
        assertThat(events(losslessControl))
                .singleElement()
                .satisfies(
                        e -> {
                            assertThat(e.getInt("id")).isEqualTo(2);
                            assertThat(e.getStackTrace().getFrames().get(0).getMethod().getName())
                                    .isEqualTo("losslessSite");
                        });

        Path output = dir.resolve("reduced-then-lossless.jfr");
        try (var reader = CombiningJFRReader.fromPaths(List.of(reduced, lossless))) {
            WritingJFRReader.toJFRFile(reader, output);
        }
        assertThat(events(output)).extracting(e -> e.getInt("id")).containsExactlyInAnyOrder(1, 2);
        RecordedEvent newer =
                events(output).stream().filter(e -> e.getInt("id") == 2).findFirst().orElseThrow();
        assertThat(newer.getStackTrace().getFrames().get(0).getMethod().getName())
                .isEqualTo("losslessSite");
        assertThat(newer.getStackTrace().getFrames().get(0).getLineNumber()).isEqualTo(102);
        assertThat(newer.getStackTrace().getFrames().get(0).getBytecodeIndex()).isEqualTo(5);
        assertThat(newer.getStackTrace().getFrames().get(0).getType()).isNotBlank();
    }
}

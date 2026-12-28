package me.bechberger.jfr.regression;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedInputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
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

/** Equal first observations do not make two distinct segments identical. */
class DistinctSegmentCombiningTest {
    private static final Instant BASE = Instant.parse("2024-01-01T00:00:00Z");
    @TempDir Path dir;

    private static void event(RecordingImpl recording, Type type, long start, String route) {
        recording.writeEvent(
                type.asValue(
                        value -> {
                            value.putField("startTime", start);
                            value.putField("duration", 0L);
                            value.putField("route", route);
                            value.putField("spanId", route);
                        }));
    }

    private static void setting(RecordingImpl recording, Type type) {
        recording.writeEvent(
                type.asValue(
                        value -> {
                            value.putField("startTime", 0L);
                            value.putField("duration", 0L);
                            value.putField("payload", "same-context");
                        }));
    }

    private Path source(String name) throws Exception {
        Path file = dir.resolve(name + ".jfr");
        try (OutputStream output = Files.newOutputStream(file)) {
            var recording =
                    (RecordingImpl)
                            Recordings.newRecording(
                                    output,
                                    settings -> {
                                        settings.withStartTicks(0);
                                        settings.withTimestamp(
                                                BASE.getEpochSecond() * 1_000_000_000L);
                                    });
            Type setting =
                    recording.registerType(
                            "jdk.JVMInformation",
                            "jdk.jfr.Event",
                            fields -> {
                                fields.addField("startTime", Types.Builtin.LONG);
                                fields.addField("duration", Types.Builtin.LONG);
                                fields.addField("payload", Types.Builtin.STRING);
                            });
            Type request =
                    recording.registerType(
                            "jfrctx.RequestContext",
                            "jdk.jfr.Event",
                            fields -> {
                                fields.addField("startTime", Types.Builtin.LONG);
                                fields.addField("duration", Types.Builtin.LONG);
                                fields.addField("route", Types.Builtin.STRING);
                                fields.addField("spanId", Types.Builtin.STRING);
                            });
            setting(recording, setting);
            event(recording, request, Duration.ofMillis(1).toNanos(), "route-A");
            event(recording, request, Duration.ofMillis(2).toNanos(), "route-B");
            recording.close();
        }
        return file;
    }

    private Path condensed(Path source, String outputName, String excludedRoute) throws Exception {
        Path file = source.resolveSibling(outputName + ".cjfr");
        try (OutputStream os = Files.newOutputStream(file);
                var out =
                        new CondensedOutputStream(
                                os,
                                new StartMessage(
                                        Constants.FORMAT_VERSION,
                                        "jfr-companion",
                                        "0.1",
                                        Configuration.LOSSLESS.name(),
                                        Compression.DEFAULT));
                var events = new RecordingFile(source)) {
            var writer = new BasicJFRWriter(out, Configuration.LOSSLESS);
            writer.writeConfigurationAndUniverseIfNeeded(
                    BasicJFRWriter.readChunkStartTimeNanos(source));
            writer.registerEventTypes(events.readEventTypes());
            while (events.hasMoreEvents()) {
                var event = events.readEvent();
                if (!event.hasField("route") || !excludedRoute.equals(event.getString("route"))) {
                    writer.processEvent(event);
                }
            }
            writer.close();
        }
        return file;
    }

    private static List<String> routes(Path jfr) throws Exception {
        return RecordingFile.readAllEvents(jfr).stream()
                .filter(e -> e.getEventType().getName().equals("jfrctx.RequestContext"))
                .map(e -> e.getString("route"))
                .toList();
    }

    @Test
    void differentLaterEventsAreNotDiscardedAsDuplicateSegments() throws Exception {
        Path source = source("all");
        Path a = condensed(source, "a", "route-B");
        Path b = condensed(source, "b", "route-A");
        Path control = dir.resolve("b-only.jfr");
        try (var in = new CondensedInputStream(new BufferedInputStream(Files.newInputStream(b)))) {
            WritingJFRReader.toJFRFile(new BasicJFRReader(in), control);
        }
        assertThat(routes(control)).contains("route-B");
        Path output = dir.resolve("combined.jfr");
        WritingJFRReader.toJFRFile(CombiningJFRReader.fromPaths(List.of(a, b)), output);
        assertThat(routes(output)).contains("route-B");
    }
}

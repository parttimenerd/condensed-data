package me.bechberger.jfr.regression;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedInputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import me.bechberger.condensed.Compression;
import me.bechberger.condensed.CondensedInputStream;
import me.bechberger.condensed.CondensedOutputStream;
import me.bechberger.condensed.Message.StartMessage;
import me.bechberger.condensed.ReadStruct;
import me.bechberger.jfr.BasicJFRReader;
import me.bechberger.jfr.BasicJFRWriter;
import me.bechberger.jfr.Configuration;
import me.bechberger.jfr.cli.Constants;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openjdk.jmc.flightrecorder.writer.RecordingImpl;
import org.openjdk.jmc.flightrecorder.writer.api.Recordings;
import org.openjdk.jmc.flightrecorder.writer.api.Type;
import org.openjdk.jmc.flightrecorder.writer.api.Types;

/** Reading does not recurse when a wanted combined type expands to zero events. */
class EmptyExpansionRecursionTest {
    private static final int GROUPS = 2_000;

    @TempDir Path dir;

    private Path source() throws Exception {
        Path source = dir.resolve("empty-expansions.jfr");
        try (OutputStream output = Files.newOutputStream(source)) {
            var recording =
                    (RecordingImpl)
                            Recordings.newRecording(
                                    output,
                                    options -> {
                                        options.withStartTicks(1);
                                        options.withTimestamp(
                                                Instant.parse("2026-01-01T00:00:00Z")
                                                                        .getEpochSecond()
                                                                * 1_000_000_000L
                                                        + 1);
                                    });
            Type tenuring =
                    recording.registerType(
                            "jdk.TenuringDistribution",
                            "jdk.jfr.Event",
                            fields -> {
                                fields.addField("startTime", Types.Builtin.LONG);
                                fields.addField("duration", Types.Builtin.LONG);
                                fields.addField("gcId", Types.Builtin.LONG);
                                fields.addField("age", Types.Builtin.LONG);
                                fields.addField("size", Types.Builtin.LONG);
                            });
            for (int i = 1; i <= GROUPS; i++) {
                int gc = i;
                recording.writeEvent(
                        tenuring.asValue(
                                value -> {
                                    value.putField("startTime", gc * 1_000L);
                                    value.putField("duration", 0L);
                                    value.putField("gcId", (long) gc);
                                    value.putField("age", 1L);
                                    value.putField("size", 0L);
                                }));
            }
            Type marker =
                    recording.registerType(
                            "cd.Marker",
                            "jdk.jfr.Event",
                            fields -> {
                                fields.addField("startTime", Types.Builtin.LONG);
                                fields.addField("duration", Types.Builtin.LONG);
                                fields.addField("id", Types.Builtin.INT);
                            });
            recording.writeEvent(
                    marker.asValue(
                            value -> {
                                value.putField("startTime", (GROUPS + 1L) * 1_000L);
                                value.putField("duration", 0L);
                                value.putField("id", 42);
                            }));
            recording.close();
        }
        return source;
    }

    private Path condense(Path source) throws Exception {
        Path target = dir.resolve("empty-expansions.cjfr");
        try (OutputStream stream = Files.newOutputStream(target);
                var out =
                        new CondensedOutputStream(
                                stream,
                                new StartMessage(
                                        Constants.FORMAT_VERSION,
                                        "jfr-companion",
                                        "0.1",
                                        Configuration.DEFAULT.name(),
                                        Compression.DEFAULT))) {
            var writer = new BasicJFRWriter(out, Configuration.DEFAULT);
            writer.processJFRFile(source);
            writer.close();
        }
        assertThat(Files.size(target)).isLessThan(2_000_000);
        return target;
    }

    @Test
    void manyEmptyCombinedExpansionsDoNotExhaustTheReaderStack() throws Exception {
        Path condensed = condense(source());
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Process process =
                new ProcessBuilder(
                                java,
                                "-Xss512k",
                                "-Xmx128m",
                                "-cp",
                                System.getProperty("java.class.path"),
                                Child.class.getName(),
                                condensed.toString())
                        .redirectErrorStream(true)
                        .start();
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            process.waitFor();
        }
        String output = new String(process.getInputStream().readNBytes(2_000));
        assertThat(process.exitValue()).as(output).isZero();
        assertThat(output).contains("MARKER 42").doesNotContain("TRUNCATED");
    }

    public static final class Child {
        public static void main(String[] args) {
            try (var in =
                    new CondensedInputStream(
                            new BufferedInputStream(Files.newInputStream(Path.of(args[0]))))) {
                var reader = new BasicJFRReader(in);
                ReadStruct event;
                while ((event = reader.readNextEvent()) != null) {
                    if (event.getType().getName().equals("cd.Marker")) {
                        System.out.println("MARKER " + event.get("id"));
                    }
                }
                System.out.println(reader.isTruncated() ? "TRUNCATED" : "CLEAN_END");
            } catch (StackOverflowError error) {
                System.out.println("STACK_OVERFLOW");
                System.exit(73);
            } catch (Throwable error) {
                System.out.println("FAILED " + error.getClass().getSimpleName());
                System.exit(75);
            }
        }
    }
}

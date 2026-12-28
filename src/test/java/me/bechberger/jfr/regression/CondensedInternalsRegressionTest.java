package me.bechberger.jfr.regression;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import jdk.jfr.Name;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import me.bechberger.JFRReader;
import me.bechberger.condensed.Compression;
import me.bechberger.condensed.CondensedInputStream;
import me.bechberger.condensed.CondensedOutputStream;
import me.bechberger.condensed.Message.StartMessage;
import me.bechberger.condensed.ReadStruct;
import me.bechberger.condensed.Universe.EmbeddingType;
import me.bechberger.condensed.types.VarIntType;
import me.bechberger.jfr.BasicJFRReader;
import me.bechberger.jfr.BasicJFRWriter;
import me.bechberger.jfr.CombiningJFRReader;
import me.bechberger.jfr.Configuration;
import me.bechberger.jfr.GCIdPerTimestamp;
import me.bechberger.jfr.WritingJFRReader;
import me.bechberger.jfr.cli.Constants;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openjdk.jmc.flightrecorder.writer.RecordingImpl;
import org.openjdk.jmc.flightrecorder.writer.api.Recordings;
import org.openjdk.jmc.flightrecorder.writer.api.Type;
import org.openjdk.jmc.flightrecorder.writer.api.Types;

/** Deterministic checks of suspicious condensed-data reader/writer internals. */
class CondensedInternalsRegressionTest {
    private static final Instant BASE = Instant.parse("2024-01-01T00:00:00Z");
    private static final int SETTINGS = 12_000;

    @TempDir Path dir;

    private Path settingSource(int settings) throws Exception {
        Path source = dir.resolve("settings-" + settings + ".jfr");
        try (OutputStream output = Files.newOutputStream(source)) {
            var recording =
                    (RecordingImpl)
                            Recordings.newRecording(
                                    output,
                                    options -> {
                                        options.withStartTicks(0);
                                        options.withTimestamp(
                                                BASE.getEpochSecond() * 1_000_000_000L);
                                    });
            Type marker =
                    recording.registerType(
                            "cd.Marker",
                            "jdk.jfr.Event",
                            fields -> {
                                fields.addField("startTime", Types.Builtin.LONG);
                                fields.addField("duration", Types.Builtin.LONG);
                                fields.addField("id", Types.Builtin.INT);
                            });
            Type setting =
                    recording.registerType(
                            "jdk.ActiveSetting",
                            "jdk.jfr.Event",
                            fields -> {
                                fields.addField("startTime", Types.Builtin.LONG);
                                fields.addField("duration", Types.Builtin.LONG);
                                fields.addField("id", Types.Builtin.LONG);
                                fields.addField("name", Types.Builtin.STRING);
                                fields.addField("value", Types.Builtin.STRING);
                            });
            for (int i = 0; i < settings; i++) {
                int index = i;
                long at = (i + 1) * 1_000_000L;
                recording.writeEvent(
                        setting.asValue(
                                value -> {
                                    value.putField("startTime", at);
                                    value.putField("duration", 0L);
                                    value.putField("id", marker.getId());
                                    value.putField("name", "setting-" + index);
                                    value.putField("value", "on");
                                }));
            }
            recording.writeEvent(
                    marker.asValue(
                            value -> {
                                value.putField("startTime", (settings + 1) * 1_000_000L);
                                value.putField("duration", 0L);
                                value.putField("id", 42);
                            }));
            recording.close();
        }
        assertThat(Files.size(source)).isLessThan(4_000_000);
        return source;
    }

    private Path tenuringSource() throws Exception {
        Path source = dir.resolve("tenuring.jfr");
        try (OutputStream output = Files.newOutputStream(source)) {
            var recording =
                    (RecordingImpl)
                            Recordings.newRecording(
                                    output,
                                    options -> {
                                        options.withStartTicks(0);
                                        options.withTimestamp(
                                                BASE.getEpochSecond() * 1_000_000_000L);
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
            for (int i = 0; i < 2; i++) {
                long at = (i + 1) * 1_000_000L;
                long size = 10L + i * 10L;
                recording.writeEvent(
                        tenuring.asValue(
                                value -> {
                                    value.putField("startTime", at);
                                    value.putField("duration", 0L);
                                    value.putField("gcId", 7L);
                                    value.putField("age", 1L);
                                    value.putField("size", size);
                                }));
            }
            recording.close();
        }
        return source;
    }

    private static Path condense(Path source, Path target) throws Exception {
        return condense(source, target, Configuration.LOSSLESS);
    }

    private static Path condense(Path source, Path target, Configuration configuration)
            throws Exception {
        try (OutputStream file = Files.newOutputStream(target);
                var out =
                        new CondensedOutputStream(
                                file,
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

    private static void inflate(Path condensed, Path output) {
        try (var in =
                new CondensedInputStream(
                        new BufferedInputStream(Files.newInputStream(condensed)))) {
            WritingJFRReader.toJFRFile(new BasicJFRReader(in), output);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static List<RecordedEvent> events(Path jfr, String type) throws Exception {
        return RecordingFile.readAllEvents(jfr).stream()
                .filter(e -> e.getEventType().getName().equals(type))
                .toList();
    }

    /** Runs inflation at a fixed small stack so unbounded recursion is deterministic and quiet. */
    private static String runSmallStackInflater(Path condensed, Path output, int settings)
            throws Exception {
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Process process =
                new ProcessBuilder(
                                javaBin,
                                "-Xss512k",
                                "-cp",
                                System.getProperty("java.class.path"),
                                CondensedInternalsRegressionTest.class.getName() + "$InflaterChild",
                                condensed.toString(),
                                output.toString(),
                                Integer.toString(settings))
                        .redirectErrorStream(true)
                        .start();
        String log =
                new String(
                        process.getInputStream().readNBytes(4096),
                        java.nio.charset.StandardCharsets.UTF_8);
        assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).as(log).isZero();
        return log;
    }

    @Test
    void deferredSettingsDoNotOverflowInflaterStack() throws Exception {
        Path source = settingSource(SETTINGS);
        assertThat(events(source, "jdk.ActiveSetting")).hasSize(SETTINGS);
        Path condensed = condense(source, dir.resolve("settings.cjfr"));
        runSmallStackInflater(condensed, dir.resolve("inflated.jfr"), SETTINGS);
        assertThat(events(dir.resolve("inflated.jfr"), "cd.Marker"))
                .singleElement()
                .satisfies(e -> assertThat(e.getInt("id")).isEqualTo(42));
    }

    /** Child entry point: catches the suspected Error and emits one bounded diagnostic line. */
    public static final class InflaterChild {
        public static void main(String[] args) {
            Path condensed = Path.of(args[0]);
            Path output = Path.of(args[1]);
            int expected = Integer.parseInt(args[2]);
            try {
                inflate(condensed, output);
                List<RecordedEvent> settings = events(output, "jdk.ActiveSetting");
                List<RecordedEvent> markers = events(output, "cd.Marker");
                if (settings.size() != expected
                        || markers.size() != 1
                        || markers.get(0).getInt("id") != 42) {
                    System.out.println(
                            "BAD_COUNTS settings="
                                    + settings.size()
                                    + " markers="
                                    + markers.size());
                    System.exit(74);
                }
            } catch (StackOverflowError e) {
                System.out.println("STACK_OVERFLOW");
                System.exit(73);
            } catch (Throwable e) {
                System.out.println(
                        "FAILED "
                                + e.getClass().getSimpleName()
                                + ": "
                                + String.valueOf(e.getMessage())
                                        .substring(
                                                0,
                                                Math.min(
                                                        160,
                                                        String.valueOf(e.getMessage()).length())));
                System.exit(75);
            }
        }
    }

    @Test
    void losslessKeepsRepeatedTenuringRowsForTheSameGcAndAge() throws Exception {
        Path source = tenuringSource();
        assertThat(events(source, "jdk.TenuringDistribution")).hasSize(2);
        Path condensed = condense(source, dir.resolve("tenuring.cjfr"));
        Path output = dir.resolve("tenuring-out.jfr");
        inflate(condensed, output);
        assertThat(events(output, "jdk.TenuringDistribution")).hasSize(2);
    }

    private Path referenceStatisticsSource() throws Exception {
        Path source = dir.resolve("reference-statistics.jfr");
        try (OutputStream output = Files.newOutputStream(source)) {
            var recording =
                    (RecordingImpl)
                            Recordings.newRecording(
                                    output,
                                    options -> {
                                        options.withStartTicks(0);
                                        options.withTimestamp(
                                                BASE.getEpochSecond() * 1_000_000_000L);
                                    });
            Type statistics =
                    recording.registerType(
                            "jdk.GCReferenceStatistics",
                            "jdk.jfr.Event",
                            fields -> {
                                fields.addField("startTime", Types.Builtin.LONG);
                                fields.addField("duration", Types.Builtin.LONG);
                                fields.addField("gcId", Types.Builtin.LONG);
                                fields.addField("type", Types.Builtin.STRING);
                                fields.addField("count", Types.Builtin.LONG);
                            });
            for (int i = 0; i < 2; i++) {
                long at = (i + 1) * 1_000_000L;
                long count = 100L + i;
                recording.writeEvent(
                        statistics.asValue(
                                value -> {
                                    value.putField("startTime", at);
                                    value.putField("duration", 0L);
                                    value.putField("gcId", 9L);
                                    value.putField("type", "SoftReference");
                                    value.putField("count", count);
                                }));
            }
            recording.close();
        }
        return source;
    }

    @Test
    void losslessKeepsRepeatedReferenceStatisticsForTheSameGcAndType() throws Exception {
        Path source = referenceStatisticsSource();
        assertThat(events(source, "jdk.GCReferenceStatistics")).hasSize(2);
        Path condensed = condense(source, dir.resolve("reference-statistics.cjfr"));
        Path output = dir.resolve("reference-statistics-out.jfr");
        inflate(condensed, output);
        assertThat(events(output, "jdk.GCReferenceStatistics")).hasSize(2);
    }

    private Path zStatisticsSource() throws Exception {
        Path source = dir.resolve("z-statistics.jfr");
        try (OutputStream output = Files.newOutputStream(source)) {
            var recording =
                    (RecordingImpl)
                            Recordings.newRecording(
                                    output,
                                    options -> {
                                        options.withStartTicks(0);
                                        options.withTimestamp(
                                                BASE.getEpochSecond() * 1_000_000_000L);
                                    });
            Type statistics =
                    recording.registerType(
                            "jdk.ZStatisticsCounter",
                            "jdk.jfr.Event",
                            fields -> {
                                fields.addField("startTime", Types.Builtin.LONG);
                                fields.addField("duration", Types.Builtin.LONG);
                                fields.addField("id", Types.Builtin.STRING);
                                fields.addField("value", Types.Builtin.LONG);
                                fields.addField("increment", Types.Builtin.LONG);
                            });
            recording.writeEvent(
                    statistics.asValue(
                            value -> {
                                value.putField("startTime", 1_000_000L);
                                value.putField("duration", 0L);
                                value.putField("id", "counter");
                                value.putField("value", 17L);
                                value.putField("increment", 5L);
                            }));
            recording.close();
        }
        return source;
    }

    @Test
    void typedInflaterReconstitutesZStatisticsWhenBasicReaderDoesNot() throws Exception {
        Path source = zStatisticsSource();
        Path condensed = condense(source, dir.resolve("z-statistics.cjfr"));
        Path control = dir.resolve("z-statistics-control.jfr");
        inflate(condensed, control);
        assertThat(events(control, "jdk.ZStatisticsCounter"))
                .singleElement()
                .satisfies(e -> assertThat(e.getLong("value")).isEqualTo(17L));

        Path output = dir.resolve("z-statistics-typed.jfr");
        try (var in =
                new CondensedInputStream(
                        new BufferedInputStream(Files.newInputStream(condensed)))) {
            var reader =
                    new BasicJFRReader(in, BasicJFRReader.Options.DEFAULT.withReconstitute(false));
            WritingJFRReader.toJFRFile(reader, output);
        }
        assertThat(events(output, "jdk.ZStatisticsCounter"))
                .singleElement()
                .satisfies(e -> assertThat(e.getLong("value")).isEqualTo(17L));
    }

    @Test
    void failedFinalMoveDeletesTemporaryInflatedJfr() throws Exception {
        Path condensed = condense(settingSource(1), dir.resolve("move-failure.cjfr"));
        Path javaTemp = Files.createDirectory(dir.resolve("java-temp"));
        Path occupiedDirectory = Files.createDirectory(dir.resolve("occupied-output"));
        Files.writeString(occupiedDirectory.resolve("keep"), "not replaceable");
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Process process =
                new ProcessBuilder(
                                javaBin,
                                "-Djava.io.tmpdir=" + javaTemp,
                                "-cp",
                                System.getProperty("java.class.path"),
                                CondensedInternalsRegressionTest.class.getName()
                                        + "$MoveFailureChild",
                                condensed.toString(),
                                occupiedDirectory.toString())
                        .redirectErrorStream(true)
                        .start();
        String log =
                new String(
                        process.getInputStream().readNBytes(4096),
                        java.nio.charset.StandardCharsets.UTF_8);
        assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).as(log).isZero();
        try (var files = Files.list(javaTemp)) {
            assertThat(files.filter(f -> f.getFileName().toString().matches("recording.*\\.jfr")))
                    .isEmpty();
        }
    }

    @Name("cd.StackLimit")
    public static class StackLimitEvent extends jdk.jfr.Event {}

    private static void emitStackEvent() {
        emitStackEventNested();
    }

    private static void emitStackEventNested() {
        new StackLimitEvent().commit();
    }

    @Test
    void hugePositiveStackLimitDoesNotNarrowToZero() throws Exception {
        Path source = dir.resolve("stack-limit.jfr");
        try (Recording recording = new Recording()) {
            recording.enable("cd.StackLimit").withStackTrace();
            recording.start();
            emitStackEvent();
            recording.stop();
            recording.dump(source);
        }
        int originalFrames =
                events(source, "cd.StackLimit").get(0).getStackTrace().getFrames().size();
        assertThat(originalFrames).isGreaterThan(1);
        Path condensed =
                condense(
                        source,
                        dir.resolve("stack-limit.cjfr"),
                        Configuration.LOSSLESS.withMaxStackTraceDepth(4_294_967_296L));
        Path output = dir.resolve("stack-limit-out.jfr");
        inflate(condensed, output);
        assertThat(events(output, "cd.StackLimit").get(0).getStackTrace().getFrames())
                .hasSize(originalFrames);
    }

    private Path cpuLoadSource() throws Exception {
        Path source = dir.resolve("cpu-load.jfr");
        try (OutputStream output = Files.newOutputStream(source)) {
            var recording =
                    (RecordingImpl)
                            Recordings.newRecording(
                                    output,
                                    options -> {
                                        options.withStartTicks(0);
                                        options.withTimestamp(
                                                BASE.getEpochSecond() * 1_000_000_000L);
                                    });
            Type load =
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
            for (int i = 0; i < 2; i++) {
                int index = i;
                recording.writeEvent(
                        load.asValue(
                                value -> {
                                    value.putField("startTime", (index + 1) * 1_000_000L);
                                    value.putField("duration", 0L);
                                    value.putField("jvmUser", 0.25f);
                                    value.putField("jvmSystem", 0.125f);
                                    value.putField("machineTotal", 0.5f);
                                }));
            }
            recording.close();
        }
        return source;
    }

    @Test
    void renamingLosslessDoesNotEnablePeriodicDeduplication() throws Exception {
        Path source = cpuLoadSource();
        assertThat(events(source, "jdk.CPULoad")).hasSize(2);
        Path control = dir.resolve("cpu-load-control.jfr");
        inflate(condense(source, dir.resolve("cpu-load-control.cjfr")), control);
        assertThat(events(control, "jdk.CPULoad")).hasSize(2);

        Path renamed = dir.resolve("cpu-load-renamed.jfr");
        inflate(
                condense(
                        source,
                        dir.resolve("cpu-load-renamed.cjfr"),
                        Configuration.LOSSLESS.withName("custom-lossless")),
                renamed);
        assertThat(events(renamed, "jdk.CPULoad")).hasSize(2);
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

    private Path collidingMetaspaceSource() throws Exception {
        Path source = dir.resolve("metaspace-collision.jfr");
        try (OutputStream output = Files.newOutputStream(source)) {
            var recording =
                    (RecordingImpl)
                            Recordings.newRecording(
                                    output,
                                    options -> {
                                        options.withStartTicks(0);
                                        options.withTimestamp(
                                                BASE.getEpochSecond() * 1_000_000_000L);
                                    });
            Type summary =
                    recording.registerType(
                            "jdk.MetaspaceChunkFreeListSummary",
                            "jdk.jfr.Event",
                            fields -> {
                                fields.addField("startTime", Types.Builtin.LONG);
                                fields.addField("duration", Types.Builtin.LONG);
                                fields.addField("gcId", Types.Builtin.LONG);
                                fields.addField("when", Types.Builtin.STRING);
                                fields.addField("metadataType", Types.Builtin.STRING);
                                METASPACE_LONG_FIELDS.forEach(
                                        name -> fields.addField(name, Types.Builtin.LONG));
                            });
            List.of("Aa", "BB")
                    .forEach(when -> assertThat(when.hashCode()).isEqualTo("Aa".hashCode()));
            for (int i = 0; i < 2; i++) {
                int index = i;
                String when = i == 0 ? "Aa" : "BB";
                recording.writeEvent(
                        summary.asValue(
                                value -> {
                                    value.putField("startTime", (index + 1) * 1_000_000L);
                                    value.putField("duration", 0L);
                                    value.putField("gcId", 3L);
                                    value.putField("when", when);
                                    value.putField("metadataType", "Metadata");
                                    METASPACE_LONG_FIELDS.forEach(
                                            name -> value.putField(name, 100L + index));
                                }));
            }
            recording.close();
        }
        return source;
    }

    @Test
    void losslessMetaspaceKeysCannotCollideByHashCode() throws Exception {
        Path source = collidingMetaspaceSource();
        assertThat(events(source, "jdk.MetaspaceChunkFreeListSummary")).hasSize(2);
        Path condensed = condense(source, dir.resolve("metaspace-collision.cjfr"));
        Path output = dir.resolve("metaspace-collision-out.jfr");
        inflate(condensed, output);
        assertThat(events(output, "jdk.MetaspaceChunkFreeListSummary")).hasSize(2);
    }

    private Path nullPhaseThreadSource() throws Exception {
        Path source = dir.resolve("null-phase-thread.jfr");
        try (OutputStream output = Files.newOutputStream(source)) {
            var recording =
                    (RecordingImpl)
                            Recordings.newRecording(
                                    output,
                                    options -> {
                                        options.withStartTicks(0);
                                        options.withTimestamp(
                                                BASE.getEpochSecond() * 1_000_000_000L);
                                    });
            Type thread =
                    recording
                            .getTypes()
                            .getOrAdd(
                                    "java.lang.Thread",
                                    true,
                                    fields -> {
                                        fields.addField("javaName", Types.Builtin.STRING);
                                        fields.addField("javaThreadId", Types.Builtin.LONG);
                                    });
            var worker =
                    thread.asValue(
                            value -> {
                                value.putField("javaName", "worker-A");
                                value.putField("javaThreadId", 1L);
                            });
            Type phase =
                    recording.registerType(
                            "jdk.GCPhasePauseLevel1",
                            "jdk.jfr.Event",
                            fields -> {
                                fields.addField("startTime", Types.Builtin.LONG);
                                fields.addField("duration", Types.Builtin.LONG);
                                fields.addField("gcId", Types.Builtin.LONG);
                                fields.addField("name", Types.Builtin.STRING);
                                fields.addField("eventThread", thread);
                            });
            for (int i = 0; i < 2; i++) {
                int index = i;
                recording.writeEvent(
                        phase.asValue(
                                value -> {
                                    value.putField("startTime", (index + 1) * 1_000_000L);
                                    value.putField("duration", 10L);
                                    value.putField("gcId", 4L);
                                    value.putField("name", "Worker Phase");
                                    if (index == 0) {
                                        value.putField("eventThread", worker);
                                    }
                                }));
            }
            recording.close();
        }
        return source;
    }

    @Test
    void nullThreadDoesNotInheritPreviousReconstitutedPhaseThread() throws Exception {
        Path source = nullPhaseThreadSource();
        List<RecordedEvent> original = events(source, "jdk.GCPhasePauseLevel1");
        assertThat(original).hasSize(2);
        assertThat(original.get(0).getThread().getJavaName()).isEqualTo("worker-A");
        assertThat(original.get(1).getThread()).isNull();

        Path output = dir.resolve("null-phase-thread-out.jfr");
        inflate(condense(source, dir.resolve("null-phase-thread.cjfr")), output);
        List<RecordedEvent> actual = events(output, "jdk.GCPhasePauseLevel1");
        assertThat(actual).hasSize(2);
        assertThat(actual.get(1).getThread()).isNull();
    }

    private Path combinedSequenceSource(int groups) throws Exception {
        Path source = dir.resolve("combined-sequence-" + groups + ".jfr");
        try (OutputStream output = Files.newOutputStream(source)) {
            var recording =
                    (RecordingImpl)
                            Recordings.newRecording(
                                    output,
                                    options -> {
                                        options.withStartTicks(0);
                                        options.withTimestamp(
                                                BASE.getEpochSecond() * 1_000_000_000L);
                                    });
            Type statistics =
                    recording.registerType(
                            "jdk.ZStatisticsCounter",
                            "jdk.jfr.Event",
                            fields -> {
                                fields.addField("startTime", Types.Builtin.LONG);
                                fields.addField("duration", Types.Builtin.LONG);
                                fields.addField("id", Types.Builtin.STRING);
                                fields.addField("value", Types.Builtin.LONG);
                                fields.addField("increment", Types.Builtin.LONG);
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
            Type marker =
                    recording.registerType(
                            "cd.Marker",
                            "jdk.jfr.Event",
                            fields -> {
                                fields.addField("startTime", Types.Builtin.LONG);
                                fields.addField("duration", Types.Builtin.LONG);
                                fields.addField("id", Types.Builtin.INT);
                            });
            long at = 1_000_000L;
            long sequence = 1;
            for (int gc = 1; gc <= groups; gc++) {
                for (int twice = 0; twice < 2; twice++) {
                    long start = at++;
                    long valueSequence = sequence++;
                    recording.writeEvent(
                            statistics.asValue(
                                    value -> {
                                        value.putField("startTime", start);
                                        value.putField("duration", 0L);
                                        value.putField("id", "counter");
                                        value.putField("value", valueSequence);
                                        value.putField("increment", 1L);
                                    }));
                }
                long start = at++;
                long gcId = gc;
                recording.writeEvent(
                        tenuring.asValue(
                                value -> {
                                    value.putField("startTime", start);
                                    value.putField("duration", 0L);
                                    value.putField("gcId", gcId);
                                    value.putField("age", 1L);
                                    value.putField("size", gcId);
                                }));
            }
            long start = at;
            recording.writeEvent(
                    marker.asValue(
                            value -> {
                                value.putField("startTime", start);
                                value.putField("duration", 0L);
                                value.putField("id", 42);
                            }));
            recording.close();
        }
        return source;
    }

    private static List<String> readMarkers(JFRReader reader) {
        List<String> result = new ArrayList<>();
        ReadStruct event;
        while ((event = reader.readNextEvent()) != null) {
            String type = event.getType().getName();
            switch (type) {
                case "jdk.ZStatisticsCounter" -> result.add("Z" + event.get("value"));
                case "jdk.TenuringDistribution" -> result.add("T" + event.get("gcId"));
                case "cd.Marker" -> result.add("M" + event.get("id"));
                default -> result.add(type);
            }
        }
        return result;
    }

    @Test
    void combiningOneReaderDoesNotOvertakeQueuedReconstitutedEvents() throws Exception {
        Path condensed =
                condense(combinedSequenceSource(12), dir.resolve("combined-sequence.cjfr"));
        List<String> expected;
        try (var in =
                new CondensedInputStream(
                        new BufferedInputStream(Files.newInputStream(condensed)))) {
            expected = readMarkers(new BasicJFRReader(in));
        }
        List<String> actual;
        try (var reader = CombiningJFRReader.fromPaths(List.of(condensed))) {
            actual = readMarkers(reader);
        }
        assertThat(actual).isEqualTo(expected);
    }

    @Test
    void selectiveReaderDoesNotRecurseOverThousandsOfExcludedCombinedEvents() throws Exception {
        Path condensed =
                condense(combinedSequenceSource(500), dir.resolve("selective-recursion.cjfr"));
        assertThat(Files.size(condensed)).isLessThan(4_000_000);
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Process process =
                new ProcessBuilder(
                                javaBin,
                                "-Xss256k",
                                "-cp",
                                System.getProperty("java.class.path"),
                                CondensedInternalsRegressionTest.class.getName()
                                        + "$SelectiveChild",
                                condensed.toString())
                        .redirectErrorStream(true)
                        .start();
        boolean finished = process.waitFor(30, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
        }
        String log;
        try {
            log =
                    new String(
                            process.getInputStream().readNBytes(4096),
                            java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException e) {
            log = "child output unavailable after timeout";
        }
        assertThat(finished).as(log).isTrue();
        assertThat(process.exitValue()).as(log).isZero();
    }

    public static final class SelectiveChild {
        public static void main(String[] args) throws Exception {
            int markers = 0;
            try (var in =
                    new CondensedInputStream(
                            new BufferedInputStream(Files.newInputStream(Path.of(args[0]))))) {
                var reader =
                        new BasicJFRReader(
                                in,
                                BasicJFRReader.Options.DEFAULT
                                        .withReconstituteOnlyEventTypes(Set.of("cd.Marker"))
                                        .withSkipRecursiveCompletion(true));
                ReadStruct event;
                while ((event = reader.readNextEvent()) != null) {
                    if (event.getType().getName().equals("cd.Marker")
                            && event.get("id") instanceof Number id
                            && id.intValue() == 42) {
                        markers++;
                    }
                }
                boolean truncated = reader.isTruncated();
                String cause =
                        reader.getTruncationCause() == null
                                ? "none"
                                : reader.getTruncationCause().getCause() == null
                                        ? reader.getTruncationCause().getClass().getSimpleName()
                                        : reader.getTruncationCause()
                                                .getCause()
                                                .getClass()
                                                .getSimpleName();
                System.out.println(
                        "SELECTIVE markers="
                                + markers
                                + " truncated="
                                + truncated
                                + " cause="
                                + cause);
                if (markers != 1 || truncated) {
                    System.exit(73);
                }
            }
        }
    }

    @Test
    void outOfRangeReferenceTokenDoesNotBecomeNull() {
        var type = new VarIntType(42);
        byte[] token = {(byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, 0x10}; // 2^32
        var in = new CondensedInputStream(new ByteArrayInputStream(token));
        assertThatThrownBy(() -> type.readReference(in, type, EmbeddingType.REFERENCE))
                .isInstanceOf(me.bechberger.condensed.RIOException.class);
    }

    @Test
    void gcIdMapHandlesSameTimestampReplacementAndBoundedEviction() {
        var ids = new GCIdPerTimestamp();
        Instant first = BASE;
        ids.put(first, 7);
        ids.put(first, 8); // replace the same timestamp: no stale reverse-cache assertion below
        assertThat(ids.getClosestGCId(first)).isEqualTo(8);
        assertThat(ids.size()).isEqualTo(1);
        for (int i = 0; i < 150; i++) {
            ids.put(first.plusNanos(i + 1L), i);
        }
        assertThat(ids.size()).isEqualTo(GCIdPerTimestamp.MAX_SIZE);
        assertThat(ids.getClosestGCId(first.plusNanos(150))).isEqualTo(149);
        assertThat(ids.getClosestGCId(first))
                .isEqualTo(50); // first 50 timestamp/id pairs were evicted together
    }

    private static byte[] startHeader() {
        var bytes = new ByteArrayOutputStream();
        new CondensedOutputStream(
                bytes,
                new StartMessage(
                        Constants.FORMAT_VERSION,
                        "round15",
                        "1",
                        Configuration.LOSSLESS.name(),
                        Compression.NONE));
        return bytes.toByteArray();
    }

    @Test
    void unsignedMessageTypeThatNarrowsToMinusOneIsNotCleanEof() {
        byte[] header = startHeader();
        byte[] input = java.util.Arrays.copyOf(header, header.length + 5);
        input[input.length - 5] = (byte) 0xff;
        input[input.length - 4] = (byte) 0xff;
        input[input.length - 3] = (byte) 0xff;
        input[input.length - 2] = (byte) 0xff;
        input[input.length - 1] = 0x0f; // unsigned 0xffffffff, narrowed to -1
        var in = new CondensedInputStream(new ByteArrayInputStream(input));
        assertThatThrownBy(in::readNextInstance)
                .isInstanceOf(me.bechberger.condensed.RIOException.class);
    }

    @Test
    void ioFailureAtMessageBoundaryIsNotCleanEof() {
        byte[] header = startHeader();
        var failing =
                new InputStream() {
                    int position;

                    @Override
                    public int read() throws IOException {
                        if (position == header.length) {
                            throw new IOException("simulated storage failure");
                        }
                        return header[position++] & 0xff;
                    }
                };
        var in = new CondensedInputStream(failing);
        assertThatThrownBy(in::readNextInstance)
                .isInstanceOf(me.bechberger.condensed.RIOException.class);
    }

    public static final class MoveFailureChild {
        public static void main(String[] args) throws Exception {
            Path temporaryDirectory = Path.of(System.getProperty("java.io.tmpdir"));
            try (var in =
                    new CondensedInputStream(
                            new BufferedInputStream(Files.newInputStream(Path.of(args[0]))))) {
                try {
                    WritingJFRReader.toJFRFile(new BasicJFRReader(in), Path.of(args[1]));
                    System.out.println("EXPECTED_MOVE_FAILURE_MISSING");
                    System.exit(74);
                } catch (RuntimeException expected) {
                    long leaked;
                    try (var files = Files.list(temporaryDirectory)) {
                        leaked =
                                files.filter(
                                                f ->
                                                        f.getFileName()
                                                                .toString()
                                                                .matches("recording.*\\.jfr"))
                                        .count();
                    }
                    if (leaked != 0) {
                        System.out.println("LEAKED_TEMP_FILES " + leaked);
                        System.exit(73);
                    }
                }
            }
        }
    }
}

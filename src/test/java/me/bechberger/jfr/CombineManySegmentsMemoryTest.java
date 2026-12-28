package me.bechberger.jfr;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.management.UnixOperatingSystemMXBean;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import me.bechberger.condensed.Compression;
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
 * Combining, inflating and condensing hold one segment at a time: 200 small segments are combined
 * in a JVM with 128 MB heap, only one input file is open at any time, and the heap after a garbage
 * collection does not grow with the number of segments read.
 */
class CombineManySegmentsMemoryTest {

    static final int SEGMENTS = 200;
    static final int EVENTS = 100;

    @TempDir Path dir;

    private List<Path> segments() throws Exception {
        List<Path> result = new ArrayList<>();
        for (int s = 0; s < SEGMENTS; s++) {
            Path jfr = dir.resolve("s" + s + ".jfr");
            long base = 1_767_225_600_000_000_000L + s * 2_000_000_000L;
            try (OutputStream out = Files.newOutputStream(jfr)) {
                var recording =
                        (RecordingImpl)
                                Recordings.newRecording(
                                        out,
                                        o -> {
                                            o.withStartTicks(0);
                                            o.withTimestamp(base);
                                        });
                Type type =
                        recording.registerType(
                                "cd.Many",
                                "jdk.jfr.Event",
                                fields -> {
                                    fields.addField("startTime", Types.Builtin.LONG);
                                    fields.addField("duration", Types.Builtin.LONG);
                                    fields.addField("n", Types.Builtin.LONG);
                                    fields.addField("text", Types.Builtin.STRING);
                                });
                for (int i = 0; i < EVENTS; i++) {
                    long n = (long) s * EVENTS + i;
                    recording.writeEvent(
                            type.asValue(
                                    v -> {
                                        v.putField("startTime", (n % EVENTS + 1) * 1_000_000L);
                                        v.putField("duration", 1L);
                                        v.putField("n", n);
                                        v.putField("text", "segment " + n / EVENTS);
                                    }));
                }
                recording.close();
            }
            Path cjfr = dir.resolve("s" + s + ".cjfr");
            try (OutputStream file = Files.newOutputStream(cjfr);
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
                writer.processJFRFile(jfr);
                writer.close();
            }
            Files.delete(jfr);
            result.add(cjfr);
        }
        return result;
    }

    /** Child: combines the segments and prints "events maxOpenFiles heapAfterHalf heapAtEnd" */
    public static final class Child {
        public static void main(String[] args) throws Exception {
            List<Path> paths = new ArrayList<>();
            try (var stream = Files.list(Path.of(args[0]))) {
                stream.filter(p -> p.toString().endsWith(".cjfr")).forEach(paths::add);
            }
            // warm up: loads the classes (opening jar files) and the native libraries
            try (var warmUp = CombiningJFRReader.fromPaths(paths.subList(0, 3))) {
                var writer = new WritingJFRReader(warmUp, OutputStream.nullOutputStream(), false);
                while (writer.readNextJFREvent() != null) {}
                writer.close();
            }
            var os = (UnixOperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
            long baselineFiles = os.getOpenFileDescriptorCount();
            long maxFiles = 0;
            long heapHalf = 0;
            long events = 0;
            try (var reader = CombiningJFRReader.fromPaths(paths)) {
                maxFiles = os.getOpenFileDescriptorCount() - baselineFiles;
                var writer = new WritingJFRReader(reader, OutputStream.nullOutputStream(), false);
                while (writer.readNextJFREvent() != null) {
                    events++;
                    if (events % 1000 == 0) {
                        maxFiles =
                                Math.max(maxFiles, os.getOpenFileDescriptorCount() - baselineFiles);
                    }
                    if (events == (long) SEGMENTS * EVENTS / 2) {
                        System.gc();
                        heapHalf = used();
                    }
                }
                writer.close();
            }
            System.gc();
            System.out.println(
                    "RESULT "
                            + events
                            + " "
                            + maxFiles
                            + " "
                            + heapHalf / 1_000_000
                            + " "
                            + used() / 1_000_000);
        }

        private static long used() {
            var rt = Runtime.getRuntime();
            return rt.totalMemory() - rt.freeMemory();
        }
    }

    @Test
    void twoHundredSegmentsAreCombinedInSmallHeapHoldingOneSegmentAtATime() throws Exception {
        segments();
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Process process =
                new ProcessBuilder(
                                javaBin,
                                "-Xmx128m",
                                "-cp",
                                System.getProperty("java.class.path"),
                                Child.class.getName(),
                                dir.toString())
                        .redirectErrorStream(true)
                        .start();
        String log = new String(process.getInputStream().readAllBytes());
        assertThat(process.waitFor(300, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).as(log).isZero();
        String line = log.lines().filter(l -> l.startsWith("RESULT ")).findFirst().orElseThrow();
        String[] parts = line.split(" ");
        assertThat(Long.parseLong(parts[1])).as("events").isEqualTo((long) SEGMENTS * EVENTS);
        assertThat(Long.parseLong(parts[2]))
                .as("input files open at the same time: " + line)
                .isLessThan(6);
        long half = Long.parseLong(parts[3]);
        long end = Long.parseLong(parts[4]);
        assertThat(end - half)
                .as("heap growth (MB) over the second half of the segments")
                .isLessThan(40);
    }
}

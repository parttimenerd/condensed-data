package me.bechberger.jfr;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.Recording;
import me.bechberger.condensed.CondensedOutputStream;
import me.bechberger.condensed.Message.StartMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Inflating a realistic recording (100k events, a few MB) needs a small heap and allocates little
 * per event: the JMC writer used to allocate a 32 KB buffer for every event it wrote, which made
 * inflating a 2.6 MB file use 1 GB RSS with the default heap. Runs in a child JVM with a small heap
 * and {@code -XX:+ExitOnOutOfMemoryError}.
 */
public class InflateMemoryTest {

    @Name("test.MemLoad")
    static class Load extends Event {
        int n;
        String text;
        long[] values;
    }

    /** The child JVM: inflates args[0] to args[1] and prints the allocated bytes per event */
    public static class Child {
        public static void main(String[] args) throws Exception {
            var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
            long before = threads.getCurrentThreadAllocatedBytes();
            long events = 0;
            try (var reader = CombiningJFRReader.fromPaths(List.of(Path.of(args[0])))) {
                var jfr = WritingJFRReader.toJFRFile(reader);
                Files.move(
                        jfr, Path.of(args[1]), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            try (var rf = new jdk.jfr.consumer.RecordingFile(Path.of(args[1]))) {
                while (rf.hasMoreEvents()) {
                    rf.readEvent();
                    events++;
                }
            }
            long allocated = threads.getCurrentThreadAllocatedBytes() - before;
            System.out.println("events=" + events + " allocated=" + allocated);
        }
    }

    @TempDir Path dir;

    private Path condensedRealisticRecording() throws Exception {
        Path jfr = dir.resolve("rec.jfr");
        var random = new Random(3);
        try (var r = new Recording(jdk.jfr.Configuration.getConfiguration("default"))) {
            r.start();
            for (int i = 0; i < 100_000; i++) {
                var e = new Load();
                e.n = i;
                e.text = "text-" + random.nextInt(1000);
                e.values = new long[] {i, random.nextLong()};
                e.commit();
            }
            r.stop();
            r.dump(jfr);
        }
        Path cjfr = dir.resolve("rec.cjfr");
        try (var out =
                new CondensedOutputStream(Files.newOutputStream(cjfr), StartMessage.DEFAULT)) {
            var w = new BasicJFRWriter(out, Configuration.LOSSLESS);
            w.processJFRFile(jfr);
            w.close();
        }
        return cjfr;
    }

    @Test
    @Timeout(180)
    void inflatesInASmallHeapWithLittleAllocationPerEvent() throws Exception {
        Path cjfr = condensedRealisticRecording();
        Path out = dir.resolve("out.jfr");
        var pb =
                new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-Xmx64m",
                        "-XX:+ExitOnOutOfMemoryError",
                        "-cp",
                        System.getProperty("java.class.path"),
                        Child.class.getName(),
                        cjfr.toString(),
                        out.toString());
        pb.redirectErrorStream(true);
        pb.redirectOutput(dir.resolve("child.log").toFile());
        var process = pb.start();
        assertThat(process.waitFor(150, TimeUnit.SECONDS)).as("child JVM finished").isTrue();
        String log = Files.readString(dir.resolve("child.log"));
        assertThat(process.exitValue()).as("child JVM exit code, log: " + log).isZero();
        String line = log.lines().filter(l -> l.startsWith("events=")).findFirst().orElseThrow();
        long events = Long.parseLong(line.split(" ")[0].substring("events=".length()));
        long allocated = Long.parseLong(line.split("allocated=")[1]);
        System.out.println("inflate in a 64m child JVM: " + line);
        assertThat(events).isGreaterThan(100_000);
        // about 1.6 KB per event; was more than 32 KB per event
        assertThat(allocated / events)
                .as("allocated bytes per event, " + line)
                .isLessThan(8 * 1024);
        assertThat(new File(out.toString())).exists();
    }
}

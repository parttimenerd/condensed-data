package me.bechberger.jfr;

import static org.junit.jupiter.api.Assertions.*;

import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.Recording;
import me.bechberger.condensed.Compression;
import me.bechberger.condensed.CondensedOutputStream;
import me.bechberger.condensed.Message.StartMessage;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Combining .cjfr files that were written differently, and the resources it holds. */
public class CombiningMixedInputsTest {

    @Name("test.Mixed")
    static class Mixed extends Event {
        int n;
    }

    @TempDir Path dir;

    private Path record(String name, int n) throws Exception {
        Path jfr = dir.resolve(name + ".jfr");
        try (var r = new Recording()) {
            r.enable("test.Mixed");
            r.start();
            var e = new Mixed();
            e.n = n;
            e.commit();
            r.stop();
            r.dump(jfr);
        }
        return jfr;
    }

    private Path condense(Path jfr, Configuration configuration, Compression compression)
            throws Exception {
        Path cjfr = dir.resolve(jfr.getFileName() + "." + compression + ".cjfr");
        try (OutputStream os = Files.newOutputStream(cjfr);
                var out =
                        new CondensedOutputStream(
                                os,
                                new StartMessage(
                                        me.bechberger.jfr.cli.Constants.FORMAT_VERSION,
                                        "test",
                                        "0",
                                        configuration.name(),
                                        compression))) {
            var w = new BasicJFRWriter(out, configuration);
            w.processJFRFile(jfr);
            w.close();
        }
        return cjfr;
    }

    private static List<Integer> values(CombiningJFRReader reader) {
        List<Integer> result = new ArrayList<>();
        var event = reader.readNextEvent();
        for (; event != null; event = reader.readNextEvent()) {
            if (event.getType().getName().equals("test.Mixed")) {
                result.add(((Number) event.get("n")).intValue());
            }
        }
        return result;
    }

    /** e.g. a store whose older segments were re-condensed with another compression */
    @Test
    public void filesWithDifferentCompressionsCanBeCombined() throws Exception {
        Path a = condense(record("a", 1), Configuration.LOSSLESS, Compression.LZ4FRAMED);
        Path b = condense(record("b", 2), Configuration.REDUCED, Compression.GZIP);
        Path c = condense(record("c", 3), Configuration.DEFAULT, Compression.NONE);
        var reader = CombiningJFRReader.fromPaths(List.of(c, a, b));
        assertEquals(List.of(1, 2, 3), values(reader));
        Path out = dir.resolve("slice.jfr");
        JFRSlicer.slice(
                List.of(a, b, c),
                java.time.Instant.EPOCH,
                java.time.Instant.now().plusSeconds(60),
                out);
        assertTrue(Files.size(out) > 0);
    }

    private static long openFileDescriptors() {
        if (ManagementFactory.getOperatingSystemMXBean()
                instanceof com.sun.management.UnixOperatingSystemMXBean unix) {
            return unix.getOpenFileDescriptorCount();
        }
        Assumptions.abort("needs a Unix JVM to count file descriptors");
        return 0;
    }

    /** A long-running process (a store slicing segments on request) must not leak a file each */
    @Test
    public void readingAllEventsClosesTheFiles() throws Exception {
        Path cjfr = condense(record("leak", 1), Configuration.LOSSLESS, Compression.LZ4FRAMED);
        List<Path> files = new ArrayList<>();
        for (int i = 0; i < 64; i++) {
            Path copy = dir.resolve("copy" + i + ".cjfr");
            Files.copy(cjfr, copy);
            files.add(copy);
        }
        long before = openFileDescriptors();
        List<CombiningJFRReader> readers = new ArrayList<>(); // reachable: no cleaner closes
        for (Path file : files) {
            var reader = CombiningJFRReader.fromPaths(List.of(file));
            assertEquals(List.of(1), values(reader));
            readers.add(reader);
        }
        long leaked = openFileDescriptors() - before;
        assertTrue(leaked < 16, "file descriptors still open after reading: " + leaked);
        assertEquals(files.size(), readers.size());
    }
}

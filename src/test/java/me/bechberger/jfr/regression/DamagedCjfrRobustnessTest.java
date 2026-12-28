package me.bechberger.jfr.regression;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.Recording;
import me.bechberger.condensed.Compression;
import me.bechberger.condensed.CondensedInputStream;
import me.bechberger.condensed.CondensedOutputStream;
import me.bechberger.condensed.Message.StartMessage;
import me.bechberger.condensed.ReadStruct;
import me.bechberger.condensed.types.ArrayType;
import me.bechberger.condensed.types.StructType;
import me.bechberger.jfr.BasicJFRReader;
import me.bechberger.jfr.BasicJFRWriter;
import me.bechberger.jfr.CombiningJFRReader;
import me.bechberger.jfr.Configuration;
import me.bechberger.jfr.cli.Constants;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Damaged .cjfr inputs must fail safely, without hangs, memory bombs or leaked descriptors. */
class DamagedCjfrRobustnessTest {
    @Name("cd.Robust")
    static class RobustEvent extends Event {
        int sequence;
        String payload;
    }

    @TempDir static Path dir;
    private static Path valid;
    private static Path uncompressed;
    private static Path reducedUncompressed;

    @BeforeAll
    static void createRecording() throws Exception {
        Path source = dir.resolve("source.jfr");
        try (Recording recording = new Recording()) {
            recording.enable("cd.Robust").withoutStackTrace();
            recording.enable("jdk.ThreadSleep").withThreshold(Duration.ZERO).withoutStackTrace();
            recording.start();
            for (int i = 0; i < 8; i++) {
                RobustEvent event = new RobustEvent();
                event.sequence = i;
                event.payload = "payload-" + i;
                event.commit();
            }
            for (int i = 0; i < 12; i++) {
                Thread.sleep(2);
            }
            recording.stop();
            recording.dump(source);
        }
        valid = dir.resolve("valid.cjfr");
        uncompressed = dir.resolve("uncompressed.cjfr");
        reducedUncompressed = dir.resolve("reduced-uncompressed.cjfr");
        condense(source, valid, Configuration.LOSSLESS, Compression.DEFAULT);
        condense(source, uncompressed, Configuration.LOSSLESS, Compression.NONE);
        condense(source, reducedUncompressed, Configuration.REDUCED, Compression.NONE);
        assertThat(Files.size(valid)).isLessThan(2_000_000);
    }

    private static void condense(
            Path source, Path target, Configuration configuration, Compression compression)
            throws IOException {
        try (OutputStream file = Files.newOutputStream(target);
                var out =
                        new CondensedOutputStream(
                                file,
                                new StartMessage(
                                        Constants.FORMAT_VERSION,
                                        "jfr-companion",
                                        "0.1",
                                        configuration.name(),
                                        compression))) {
            var writer = new BasicJFRWriter(out, configuration);
            writer.processJFRFile(source);
            writer.close();
        }
    }

    private static long readStrict(Path file) {
        long count = 0;
        try (var in = new CondensedInputStream(Files.newInputStream(file))) {
            var reader =
                    new BasicJFRReader(
                            in, BasicJFRReader.Options.DEFAULT.withIgnoreCloseErrors(false));
            while (reader.readNextEvent() != null) {
                count++;
            }
            return count;
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /**
     * A runtime exception or a clean end is fine; an Error, a hang, or an unbounded read is not.
     */
    private static void assertBoundedRead(Path file) throws Exception {
        FutureTask<Long> task = new FutureTask<>(() -> readStrict(file));
        Thread thread = new Thread(task, "damaged-cjfr-reader");
        thread.setDaemon(true);
        thread.start();
        try {
            task.get(20, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (!(cause instanceof RuntimeException)) {
                throw new AssertionError("Non-runtime failure for " + file.getFileName(), cause);
            }
        } catch (TimeoutException e) {
            task.cancel(true);
            throw new AssertionError("Reader exceeded 20 s for " + file.getFileName(), e);
        }
    }

    @Test
    void damageSweepTerminatesWithoutErrors() throws Exception {
        byte[] original = Files.readAllBytes(valid);
        List<Path> cases = new ArrayList<>();
        for (int i = 0; i <= 50; i++) {
            Path file = dir.resolve("truncate-" + i + ".cjfr");
            Files.write(file, Arrays.copyOf(original, original.length * i / 50));
            cases.add(file);
        }
        Random random = new Random(0x5eed);
        for (int i = 0; i < 50; i++) {
            byte[] damaged = original.clone();
            damaged[random.nextInt(damaged.length)] ^= (byte) (1 << random.nextInt(8));
            Path file = dir.resolve("flip-" + i + ".cjfr");
            Files.write(file, damaged);
            cases.add(file);
        }
        for (int i = 0; i < 20; i++) {
            byte[] damaged = original.clone();
            int length = Math.min(64, damaged.length);
            int start = random.nextInt(damaged.length - length + 1);
            Arrays.fill(damaged, start, start + length, (byte) 0);
            Path file = dir.resolve("zero-" + i + ".cjfr");
            Files.write(file, damaged);
            cases.add(file);
        }
        Path randomBytes = dir.resolve("random.cjfr");
        byte[] randomData = new byte[4096];
        random.nextBytes(randomData);
        Files.write(randomBytes, randomData);
        cases.add(randomBytes);
        byte[] startOnly = Arrays.copyOf(Files.readAllBytes(uncompressed), startMessageLength());
        Path start = dir.resolve("start-only.cjfr");
        Files.write(start, startOnly);
        cases.add(start);
        Path empty = dir.resolve("empty-fuzz.cjfr");
        Files.write(empty, new byte[0]);
        cases.add(empty);
        Path concatenated = dir.resolve("concatenated.cjfr");
        byte[] plain = Files.readAllBytes(uncompressed);
        Files.write(concatenated, concat(plain, plain));
        cases.add(concatenated);
        Path future = dir.resolve("future-version.cjfr");
        try (OutputStream output = Files.newOutputStream(future)) {
            new CondensedOutputStream(
                    output,
                    new StartMessage(
                            Constants.FORMAT_VERSION + 1,
                            "future",
                            "0",
                            Configuration.LOSSLESS.name(),
                            Compression.NONE));
        }
        cases.add(future);
        for (Path file : cases) {
            assertBoundedRead(file);
            Files.deleteIfExists(file);
        }
    }

    @Test
    void reducedDamageSweepInSmallHeap() throws Exception {
        byte[] original = Files.readAllBytes(reducedUncompressed);
        assertThat(new String(original, java.nio.charset.StandardCharsets.ISO_8859_1))
                .contains("jdk.combined.ThreadSleep");
        Random random = new Random(0x5eed5);
        for (int i = 0; i < 80; i++) {
            int offset = random.nextInt(original.length);
            byte[] damaged = original.clone();
            damaged[offset] ^= (byte) (1 << random.nextInt(8));
            Path file = dir.resolve("reduced-flip-" + i + ".cjfr");
            Files.write(file, damaged);
            ChildResult result = runChild(file);
            assertThat(result.exitCode())
                    .as("mutation %d, byte %d, child output: %s", i, offset, result.output())
                    .isZero();
            Files.deleteIfExists(file);
        }
    }

    private static int startMessageLength() throws IOException {
        var bytes = new ByteArrayOutputStream();
        new CondensedOutputStream(
                bytes,
                new StartMessage(
                        Constants.FORMAT_VERSION,
                        "jfr-companion",
                        "0.1",
                        Configuration.LOSSLESS.name(),
                        Compression.NONE));
        return bytes.size();
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] result = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, result, a.length, b.length);
        return result;
    }

    private static long openDescriptors() throws IOException {
        try (var descriptors = Files.list(Path.of("/dev/fd"))) {
            return descriptors.count();
        }
    }

    @Test
    void failedCombiningReaderConstructionClosesInputs() throws Exception {
        Path empty = dir.resolve("empty.cjfr");
        Files.write(empty, new byte[0]);
        long before = openDescriptors();
        for (int i = 0; i < 24; i++) {
            assertThatThrownBy(() -> CombiningJFRReader.fromPaths(List.of(valid, empty)))
                    .isInstanceOf(RuntimeException.class);
        }
        assertThat(openDescriptors() - before)
                .as("descriptors leaked by failed construction")
                .isLessThanOrEqualTo(2);
    }

    @Test
    void duplicateCombiningInputsAreClosed() throws Exception {
        long before = openDescriptors();
        for (int i = 0; i < 24; i++) {
            try (var reader = CombiningJFRReader.fromPaths(List.of(valid, valid))) {
                while (reader.readNextEvent() != null) {
                    // drain
                }
            }
        }
        assertThat(openDescriptors() - before)
                .as("descriptors leaked by discarded duplicate readers")
                .isLessThanOrEqualTo(2);
    }

    /**
     * A tiny valid type graph whose damaged array count expands without consuming another input
     * byte.
     */
    private static Path arrayCountBomb() throws IOException {
        var bytes = new ByteArrayOutputStream();
        var out =
                new CondensedOutputStream(
                        bytes,
                        new StartMessage(
                                Constants.FORMAT_VERSION,
                                "test",
                                "0",
                                Configuration.LOSSLESS.name(),
                                Compression.NONE));
        StructType<Map<String, Object>, ReadStruct> empty =
                out.writeAndStoreType(
                        id -> new StructType<>(id, "Empty", "", List.of(), value -> value));
        ArrayType<Map<String, Object>, ReadStruct> array =
                out.writeAndStoreType(id -> new ArrayType<>(id, empty));
        int messageStart = bytes.size();
        out.writeMessage(array, List.of(Map.of()));
        byte[] prefix = bytes.toByteArray();
        int countOffset = messageStart + 1; // both custom type ids fit in one-byte varints
        assertThat(prefix[countOffset]).isEqualTo((byte) 1);
        var damaged = new ByteArrayOutputStream();
        damaged.write(prefix, 0, countOffset);
        writeVarint(damaged, 20_000_000);
        damaged.write(prefix, countOffset + 1, prefix.length - countOffset - 1);
        Path file = dir.resolve("array-count-bomb.cjfr");
        Files.write(file, damaged.toByteArray());
        assertThat(Files.size(file)).isLessThan(256);
        return file;
    }

    private static void writeVarint(ByteArrayOutputStream out, long value) {
        while ((value & ~0x7fL) != 0) {
            out.write((int) ((value & 0x7f) | 0x80));
            value >>>= 7;
        }
        out.write((int) value);
    }

    @Test
    void corruptArrayCountCannotCauseOutOfMemory() throws Exception {
        Path file = arrayCountBomb();
        ChildResult result = runChild(file);
        assertThat(result.exitCode()).as("child output: " + result.output()).isZero();
        assertThat(result.output()).doesNotContain("OutOfMemoryError", "StackOverflowError");
    }

    private static ChildResult runChild(Path file) throws Exception {
        Path log = dir.resolve("child.log");
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Process process =
                new ProcessBuilder(
                                java,
                                "-Xmx128m",
                                "-cp",
                                System.getProperty("java.class.path"),
                                ReadChild.class.getName(),
                                file.toString())
                        .redirectErrorStream(true)
                        .redirectOutput(log.toFile())
                        .start();
        if (!process.waitFor(20, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            process.waitFor();
            return new ChildResult(-1, "TIMEOUT");
        }
        String output = Files.readString(log);
        return new ChildResult(
                process.exitValue(), output.length() > 2000 ? output.substring(0, 2000) : output);
    }

    record ChildResult(int exitCode, String output) {}

    public static class ReadChild {
        public static void main(String[] args) {
            try {
                readStrict(Path.of(args[0]));
                System.out.println("CLEAN_END");
            } catch (RuntimeException e) {
                System.out.println("RUNTIME " + e.getClass().getName());
            } catch (OutOfMemoryError e) {
                System.out.println("OutOfMemoryError");
                System.exit(73);
            } catch (StackOverflowError e) {
                System.out.println("StackOverflowError");
                System.exit(74);
            } catch (Throwable e) {
                System.out.println("ERROR " + e.getClass().getName());
                System.exit(75);
            }
        }
    }
}

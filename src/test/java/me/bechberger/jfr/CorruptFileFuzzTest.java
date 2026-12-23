package me.bechberger.jfr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.Recording;
import me.bechberger.condensed.Compression;
import me.bechberger.condensed.CondensedInputStream;
import me.bechberger.condensed.CondensedOutputStream;
import me.bechberger.condensed.CorruptFileException;
import me.bechberger.condensed.Message.StartMessage;
import me.bechberger.condensed.RIOException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Random corruptions of a small .cjfr, for every compression: reading must end with the events
 * before the damage or with a {@link RIOException} (the documented failure type), never with
 * another exception, an out-of-memory error or a hang. User code in a callback is not masked.
 */
public class CorruptFileFuzzTest {

    @Name("test.Fuzz")
    static class Payload extends Event {
        int n;
        String text;
        long[] values;
    }

    private static final int CASES = 400;

    @TempDir static Path dir;
    static Path jfr;

    @BeforeAll
    static void record() throws Exception {
        jfr = dir.resolve("rec.jfr");
        try (var r = new Recording()) {
            r.enable("jdk.JVMInformation").with("period", "beginChunk");
            r.enable("jdk.InitialSystemProperty");
            r.start();
            for (int i = 0; i < 150; i++) {
                var e = new Payload();
                e.n = i;
                e.text = "text-" + (i % 7);
                e.values = new long[] {i, i * 31L, -i};
                e.commit();
            }
            r.stop();
            r.dump(jfr);
        }
    }

    static byte[] condense(Compression compression) throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var out =
                new CondensedOutputStream(
                        bytes,
                        new StartMessage(
                                me.bechberger.jfr.cli.Constants.FORMAT_VERSION,
                                "test",
                                "0",
                                Configuration.LOSSLESS.name(),
                                compression))) {
            var w = new BasicJFRWriter(out, Configuration.LOSSLESS);
            w.processJFRFile(jfr);
            w.close();
        }
        return bytes.toByteArray();
    }

    /** A random damage: flipped, zeroed, 0xFF-ed, random, inserted, deleted or cut-off bytes */
    static byte[] corrupt(byte[] data, Random random) {
        byte[] d = data.clone();
        // damage the start (header, first types) more often than a uniform choice would
        int pos =
                random.nextBoolean()
                        ? random.nextInt(d.length)
                        : random.nextInt(Math.min(d.length, 200));
        int len = 1 + random.nextInt(random.nextBoolean() ? 4 : 64);
        len = Math.min(len, d.length - pos);
        switch (random.nextInt(7)) {
            case 0 -> {
                for (int i = 0; i < 1 + random.nextInt(8); i++) {
                    d[random.nextInt(d.length)] ^= (byte) (1 << random.nextInt(8));
                }
            }
            case 1 -> Arrays.fill(d, pos, pos + len, (byte) 0);
            case 2 -> Arrays.fill(d, pos, pos + len, (byte) 0xFF);
            case 3 -> {
                byte[] noise = new byte[len];
                random.nextBytes(noise);
                System.arraycopy(noise, 0, d, pos, len);
            }
            case 4 -> {
                byte[] noise = new byte[len];
                random.nextBytes(noise);
                byte[] r = new byte[d.length + len];
                System.arraycopy(d, 0, r, 0, pos);
                System.arraycopy(noise, 0, r, pos, len);
                System.arraycopy(d, pos, r, pos + len, d.length - pos);
                return r;
            }
            case 5 -> {
                byte[] r = new byte[d.length - len];
                System.arraycopy(d, 0, r, 0, pos);
                System.arraycopy(d, pos + len, r, pos, d.length - pos - len);
                return r;
            }
            default -> {
                return Arrays.copyOf(d, pos);
            }
        }
        return d;
    }

    private static long readAll(byte[] data, boolean ignoreCloseErrors) {
        var reader =
                new BasicJFRReader(
                        new CondensedInputStream(new ByteArrayInputStream(data)).setSource("fuzz"),
                        BasicJFRReader.Options.DEFAULT.withIgnoreCloseErrors(ignoreCloseErrors));
        long count = 0;
        while (reader.readNextEvent() != null) {
            count++;
        }
        return count;
    }

    @ParameterizedTest
    @EnumSource(Compression.class)
    void onlyDocumentedExceptionEscapes(Compression compression) throws Exception {
        byte[] data = condense(compression);
        assertThat(readAll(data, false)).isGreaterThan(100);
        long seed = 20261223L + compression.ordinal();
        var random = new Random(seed);
        for (int i = 0; i < CASES; i++) {
            byte[] damaged = corrupt(data, random);
            String what = compression + " case " + i + " (seed " + seed + ")";
            for (boolean ignore : new boolean[] {true, false}) {
                try {
                    assertTimeoutPreemptively(
                            Duration.ofSeconds(20), () -> readAll(damaged, ignore), what);
                } catch (RIOException expected) {
                    assertThat(ignore).as(what + ": the lenient mode returns the events").isFalse();
                } catch (AssertionError | Exception | OutOfMemoryError e) {
                    throw new AssertionError(what + " ignoreCloseErrors=" + ignore + ": " + e, e);
                }
            }
        }
    }

    @Test
    void undecodableDataIsACorruptFileExceptionWithFileOffsetAndCause() throws Exception {
        byte[] data = condense(Compression.NONE);
        var random = new Random(7);
        CorruptFileException found = null;
        for (int i = 0; i < 2000 && found == null; i++) {
            try {
                readAll(corrupt(data, random), false);
            } catch (CorruptFileException e) {
                found = e;
            } catch (RIOException e) {
                // a more specific documented failure
            }
        }
        assertThat(found).as("some corruption is undecodable").isNotNull();
        assertThat(found.getFile()).isEqualTo("fuzz");
        assertThat(found.getOffset()).isPositive();
        assertThat(found.getCause()).isNotNull();
        assertThat(found.getMessage()).contains("fuzz", "byte " + found.getOffset());
    }

    @Test
    void exceptionsOfCallerCodeAreNotMasked() throws Exception {
        Path file = dir.resolve("ok.cjfr");
        Files.write(file, condense(Compression.NONE));
        var boom = new IllegalStateException("bug in the caller's filter");
        try (var reader =
                CombiningJFRReader.fromPaths(
                        List.of(file),
                        (me.bechberger.jfr.cli.EventFilter.EventFilterInstance)
                                s -> {
                                    throw boom;
                                },
                        true,
                        new me.bechberger.condensed.stats.NoopStatistic())) {
            org.junit.jupiter.api.Assertions.assertSame(
                    boom,
                    org.junit.jupiter.api.Assertions.assertThrows(
                            IllegalStateException.class, reader::readAll));
        }
    }
}

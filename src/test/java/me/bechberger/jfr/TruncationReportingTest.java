package me.bechberger.jfr;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.Recording;
import me.bechberger.condensed.Compression;
import me.bechberger.condensed.CondensedInputStream;
import me.bechberger.condensed.CondensedOutputStream;
import me.bechberger.condensed.Message.StartMessage;
import me.bechberger.jfr.cli.JFRCLI;
import me.bechberger.jfr.cli.StrictMixin;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A truncated or corrupt .cjfr is reported by the combining reader, the slicer and every CLI
 * command that reads it (a warning on stderr, exit status 3 with --strict).
 */
public class TruncationReportingTest {

    @Name("test.Report")
    static class Payload extends Event {
        int n;
        String text;
    }

    @TempDir static Path dir;
    static Path jfr;
    static byte[] lz4;

    @BeforeAll
    static void record() throws Exception {
        jfr = dir.resolve("rec.jfr");
        var random = new Random(1);
        try (var r = new Recording()) {
            r.start();
            for (int i = 0; i < 100_000; i++) {
                var e = new Payload();
                e.n = i;
                e.text =
                        Long.toHexString(random.nextLong())
                                + Long.toHexString(random.nextLong())
                                + Long.toHexString(random.nextLong())
                                + Long.toHexString(random.nextLong());
                e.commit();
            }
            r.stop();
            r.dump(jfr);
        }
        lz4 = condense(Compression.LZ4FRAMED);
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

    private Path truncatedFile(String name) throws Exception {
        Path p = dir.resolve(name);
        Files.write(p, java.util.Arrays.copyOf(lz4, lz4.length * 3 / 4));
        return p;
    }

    @Test
    void combiningReaderListsTruncatedInputs() throws Exception {
        Path file = truncatedFile("cut.cjfr");
        var seen = new ArrayList<CombiningJFRReader.TruncatedInput>();
        long count = 0;
        try (var reader = CombiningJFRReader.fromPaths(List.of(file))) {
            reader.setTruncationListener(seen::add);
            while (reader.readNextEvent() != null) {
                count++;
            }
            assertThat(reader.getTruncatedInputs()).isEqualTo(seen).hasSize(1);
        }
        var t = seen.get(0);
        assertThat(t.file()).isEqualTo(file.toString());
        assertThat(t.eventsRead()).isEqualTo(count).isPositive();
        assertThat(t.describe()).contains(file.toString(), "truncated", String.valueOf(count));
    }

    @Test
    void intactFileIsNotReported() throws Exception {
        Path file = dir.resolve("whole.cjfr");
        Files.write(file, lz4);
        try (var reader = CombiningJFRReader.fromPaths(List.of(file))) {
            reader.readAll();
            assertThat(reader.getTruncatedInputs()).isEmpty();
        }
    }

    @Test
    void checksumFailureIsReportedAsCorrupt() {
        byte[] data = lz4.clone();
        int magic = 0;
        while (!(data[magic] == 0x04
                && data[magic + 1] == 0x22
                && data[magic + 2] == 0x4D
                && data[magic + 3] == 0x18)) {
            magic++;
        }
        data[magic + 6] ^= 0x55; // the LZ4 frame header checksum
        var reader =
                new BasicJFRReader(
                        new CondensedInputStream(new java.io.ByteArrayInputStream(data))
                                .setSource("flipped.cjfr"));
        assertThat(reader.readNextEvent()).isNull();
        assertThat(reader.isTruncated()).isTrue();
        assertThat(reader.isCorrupt()).isTrue();
        assertThat(reader.getTruncationCause().getMessage()).contains("Corrupt");
    }

    @Test
    void slicerReportsTruncatedInputs() throws Exception {
        Path file = truncatedFile("slice.cjfr");
        var seen = new ArrayList<CombiningJFRReader.TruncatedInput>();
        JFRSlicer.slice(
                List.of(file),
                Instant.EPOCH,
                Instant.now().plusSeconds(3600),
                dir.resolve("slice.jfr"),
                true,
                seen::add);
        assertThat(seen).hasSize(1);
        assertThat(seen.get(0).file()).isEqualTo(file.toString());
    }

    @Test
    void everyCommandWarnsAndStrictFails() throws Exception {
        Path file = truncatedFile("cli.cjfr");
        String out = dir.resolve("cli-out.jfr").toString();
        List<String[]> commands =
                List.of(
                        new String[] {"inflate", "--force", file.toString(), out},
                        new String[] {"summary", "--full", file.toString()},
                        new String[] {"view", "test.Report", file.toString()},
                        new String[] {
                            "inflate",
                            "--force",
                            "--slice",
                            "--start",
                            "1970-01-01T00:00:00Z",
                            "--end",
                            "2100-01-01T00:00:00Z",
                            file.toString(),
                            out
                        });
        for (String[] command : commands) {
            var plain = JFRCLI.runCapturedWithDispatch(command);
            assertThat(plain.exitCode()).as(String.join(" ", command)).isZero();
            assertThat(plain.err())
                    .as(String.join(" ", command))
                    .contains("Warning:", file.toString(), "truncated", "events could be read");

            var withStrict = new ArrayList<>(List.of(command));
            withStrict.add(1, "--strict");
            var strict = JFRCLI.runCapturedWithDispatch(withStrict.toArray(String[]::new));
            assertThat(strict.exitCode())
                    .as(String.join(" ", withStrict))
                    .isEqualTo(StrictMixin.EXIT_CODE);
        }
    }

    @Test
    void intactFileGivesNoWarning() throws Exception {
        Path file = dir.resolve("ok.cjfr");
        Files.write(file, lz4);
        var result =
                JFRCLI.runCapturedWithDispatch(
                        new String[] {"view", "test.Report", "--strict", file.toString()});
        assertThat(result.exitCode()).isZero();
        assertThat(result.err()).doesNotContain("Warning:");
    }
}

package me.bechberger.jfr.regression;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import me.bechberger.jfr.BasicJFRWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Hostile lengths in the raw JFR metadata pre-pass must not allocate gigabytes. */
class RawMetadataAllocationTest {
    @TempDir Path dir;

    private Path metadataBomb() throws Exception {
        ByteBuffer bytes = ByteBuffer.allocate(44);
        bytes.put(0, (byte) 'F').put(1, (byte) 'L').put(2, (byte) 'R').put(3, (byte) 0);
        bytes.putLong(24, 32); // metadata event starts directly after this partial chunk header
        bytes.put(32, (byte) 12); // event size: exactly the 12 remaining bytes
        // type id, startTime, duration, metadataId are all one-byte zero LEB128 values
        bytes.put(37, (byte) 1); // one constant-pool string
        bytes.put(38, (byte) 4); // char-array string
        bytes.put(39, (byte) 0xff).put(40, (byte) 0xff).put(41, (byte) 0xff).put(42, (byte) 0xff);
        bytes.put(43, (byte) 0x07); // 2^31-1 characters, but no character payload
        Path file = dir.resolve("metadata-char-count.jfr");
        Files.write(file, bytes.array());
        assertThat(Files.size(file)).isEqualTo(44);
        return file;
    }

    private String runChild(Path file, String mode) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Process process =
                new ProcessBuilder(
                                java,
                                "-Xmx128m",
                                "-cp",
                                System.getProperty("java.class.path"),
                                Child.class.getName(),
                                file.toString(),
                                mode)
                        .redirectErrorStream(true)
                        .start();
        String output = new String(process.getInputStream().readNBytes(2_000));
        assertThat(process.waitFor(10, TimeUnit.SECONDS)).as(output).isTrue();
        return process.exitValue() + ":" + output;
    }

    @Test
    void tinyRawJfrMetadataCannotForceHugeStringBuilderAllocations() throws Exception {
        Path file = metadataBomb();
        List<String> results = new ArrayList<>();
        for (String mode : List.of("inline", "gmt")) {
            results.add(runChild(file, mode));
        }
        assertThat(results)
                .as(
                        "both public metadata readers return their documented fallback or a normal"
                                + " exception")
                .allSatisfy(
                        result ->
                                assertThat(result)
                                        .startsWith("0:")
                                        .doesNotContain("OutOfMemoryError"));
    }

    public static final class Child {
        public static void main(String[] args) {
            try {
                if (args[1].equals("inline")) {
                    BasicJFRWriter.readChunkInlineStructTypes(Path.of(args[0]));
                } else {
                    BasicJFRWriter.readChunkGmtOffsetMillis(Path.of(args[0]));
                }
                System.out.println("OK");
            } catch (OutOfMemoryError error) {
                System.out.println("OutOfMemoryError");
                System.exit(73);
            } catch (Throwable normalFailure) {
                System.out.println("NORMAL " + normalFailure.getClass().getSimpleName());
            }
        }
    }
}

package me.bechberger.jfr;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.Recording;
import me.bechberger.condensed.Compression;
import me.bechberger.condensed.CondensedInputStream;
import me.bechberger.condensed.CondensedOutputStream;
import me.bechberger.condensed.Message.StartMessage;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * A compressed .cjfr file cut short (the writing process died) still yields the events before the
 * cut, as an uncompressed one does, instead of failing with the decompressor's exception.
 */
public class CompressedTruncationTest {

    @Name("test.Payload")
    static class Payload extends Event {
        int n;
        String text;
    }

    private static final int EVENTS = 30_000;

    @TempDir Path dir;

    private byte[] condensed(Compression compression) throws Exception {
        Path jfr = dir.resolve("rec.jfr");
        var random = new Random(42);
        try (var r = new Recording()) {
            r.enable("test.Payload").withoutStackTrace();
            r.start();
            for (int i = 0; i < EVENTS; i++) {
                var e = new Payload();
                e.n = i;
                byte[] bytes = new byte[100];
                random.nextBytes(bytes);
                e.text = Arrays.toString(bytes); // barely compressible: several 4 MB LZ4 blocks
                e.commit();
            }
            r.stop();
            r.dump(jfr);
        }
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

    private static int countEvents(byte[] data, int length) {
        var reader =
                new BasicJFRReader(
                        new CondensedInputStream(new ByteArrayInputStream(data, 0, length)));
        int count = 0;
        while (reader.readNextEvent() != null) {
            count++;
        }
        return count;
    }

    @ParameterizedTest
    @EnumSource(Compression.class)
    public void truncatedFileYieldsTheEventsBeforeTheCut(Compression compression) throws Exception {
        byte[] data = condensed(compression);
        int all = countEvents(data, data.length);
        assertTrue(all >= EVENTS, "events: " + all);
        int partial = countEvents(data, data.length * 3 / 4);
        assertTrue(partial > 0 && partial < all, "events of the truncated file: " + partial);
    }
}

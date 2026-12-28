package me.bechberger.jfr;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import me.bechberger.condensed.Compression;
import me.bechberger.condensed.CondensedOutputStream;
import me.bechberger.condensed.Message.StartMessage;
import me.bechberger.jfr.cli.Constants;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Stack trace and thread types change layout between the tiers (LOSSLESS keeps line numbers,
 * bytecode indexes and frame types, REDUCED drops them): segments of every mix of tiers are
 * combined into one readable JFR with the union layout, and every event keeps its stack frames.
 */
class TierMixCombineTest {

    @Name("cd.TierMix")
    static class MixEvent extends Event {
        int id;
    }

    static void siteOne(int id) {
        siteInner(id);
    }

    static void siteInner(int id) {
        var event = new MixEvent();
        event.id = id;
        event.commit();
    }

    @TempDir Path dir;

    private Path record(int id) throws Exception {
        Path jfr = dir.resolve("rec" + id + ".jfr");
        try (Recording recording = new Recording()) {
            recording.enable("cd.TierMix").withStackTrace();
            recording.start();
            siteOne(id);
            recording.stop();
            recording.dump(jfr);
        }
        return jfr;
    }

    private Path condense(Path jfr, Configuration configuration) throws Exception {
        Path target = dir.resolve(jfr.getFileName() + "." + configuration.name() + ".cjfr");
        try (OutputStream file = Files.newOutputStream(target);
                var out =
                        new CondensedOutputStream(
                                file,
                                new StartMessage(
                                        Constants.FORMAT_VERSION,
                                        "test",
                                        "0",
                                        configuration.name(),
                                        Compression.DEFAULT))) {
            var writer = new BasicJFRWriter(out, configuration);
            writer.processJFRFile(jfr);
            writer.close();
        }
        return target;
    }

    @Test
    void everyMixOfTiersCombinesToOneReadableJfr() throws Exception {
        List<Path> recordings = new ArrayList<>();
        for (int id = 1; id <= 3; id++) {
            recordings.add(record(id));
            Thread.sleep(20); // distinct start times: the combine order is the recording order
        }
        var tiers = List.of(Configuration.LOSSLESS, Configuration.DEFAULT, Configuration.REDUCED);
        int[][] permutations = {
            {0, 1, 2}, {0, 2, 1}, {1, 0, 2}, {1, 2, 0}, {2, 0, 1}, {2, 1, 0}, {0, 0, 2}, {2, 2, 0}
        };
        int run = 0;
        for (int[] permutation : permutations) {
            List<Path> segments = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                segments.add(condense(recordings.get(i), tiers.get(permutation[i])));
            }
            Path out = dir.resolve("mix-" + run++ + ".jfr");
            try (var reader = CombiningJFRReader.fromPaths(segments)) {
                WritingJFRReader.toJFRFile(reader, out);
            }
            List<RecordedEvent> events = new ArrayList<>();
            try (var file = new RecordingFile(out)) {
                while (file.hasMoreEvents()) {
                    var event = file.readEvent();
                    if (event.getEventType().getName().equals("cd.TierMix")) {
                        events.add(event);
                    }
                }
            }
            String label = java.util.Arrays.toString(permutation);
            assertThat(events).as(label).hasSize(3);
            for (int i = 0; i < 3; i++) {
                var event = events.get(i);
                assertThat(event.getInt("id")).as(label + " id").isEqualTo(i + 1);
                var frames = event.getStackTrace().getFrames();
                assertThat(frames.get(0).getMethod().getName())
                        .as(label + " top frame")
                        .isEqualTo("siteInner");
                assertThat(frames.get(1).getMethod().getName())
                        .as(label + " second frame")
                        .isEqualTo("siteOne");
                assertThat(event.getThread()).as(label + " thread").isNotNull();
            }
        }
    }
}

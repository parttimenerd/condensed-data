package me.bechberger.jfr;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedInputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import jdk.jfr.AnnotationElement;
import jdk.jfr.DataAmount;
import jdk.jfr.Event;
import jdk.jfr.EventFactory;
import jdk.jfr.Name;
import jdk.jfr.Recording;
import jdk.jfr.Timestamp;
import jdk.jfr.ValueDescriptor;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import me.bechberger.condensed.Compression;
import me.bechberger.condensed.CondensedInputStream;
import me.bechberger.condensed.CondensedOutputStream;
import me.bechberger.condensed.Message.StartMessage;
import me.bechberger.jfr.cli.Constants;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Narrow DataAmount(BITS) fields, application timestamps are not recording time, and the metadata
 * of an event type without events
 */
class ValueEdgeCasesTest {

    @TempDir Path dir;

    private static Path condense(Path source, Path target, Configuration configuration)
            throws Exception {
        try (OutputStream stream = Files.newOutputStream(target);
                var out =
                        new CondensedOutputStream(
                                stream,
                                new StartMessage(
                                        Constants.FORMAT_VERSION,
                                        "test",
                                        "0",
                                        configuration.name(),
                                        Compression.DEFAULT))) {
            var writer = new BasicJFRWriter(out, configuration);
            writer.processJFRFile(source);
            writer.close();
        }
        return target;
    }

    private static Path inflate(Path cjfr, Path output) throws Exception {
        try (var in =
                new CondensedInputStream(new BufferedInputStream(Files.newInputStream(cjfr)))) {
            WritingJFRReader.toJFRFile(new BasicJFRReader(in), output);
        }
        return output;
    }

    private static List<RecordedEvent> events(Path jfr, String type) throws Exception {
        return RecordingFile.readAllEvents(jfr).stream()
                .filter(e -> e.getEventType().getName().equals(type))
                .toList();
    }

    @Name("cd.ZeroOccurrences")
    @jdk.jfr.Label("Zero occurrences")
    @jdk.jfr.Category({"Test", "Zero"})
    static class ZeroEvent extends Event {
        long value;
    }

    @Name("cd.Occurs")
    static class OccursEvent extends Event {
        long value;
    }

    @Test
    void anEventTypeWithoutEventsKeepsItsMetadata() throws Exception {
        Path source = dir.resolve("zero.jfr");
        jdk.jfr.FlightRecorder.register(ZeroEvent.class); // known to JFR, never commits
        try (Recording recording = new Recording()) {
            recording.enable("cd.ZeroOccurrences");
            recording.enable("cd.Occurs");
            recording.start();
            var event = new OccursEvent();
            event.value = 1;
            event.commit();
            recording.stop();
            recording.dump(source);
        }
        Path back =
                inflate(
                        condense(source, dir.resolve("zero.cjfr"), Configuration.LOSSLESS),
                        dir.resolve("zero-back.jfr"));
        try (var file = new RecordingFile(back)) {
            var type =
                    file.readEventTypes().stream()
                            .filter(t -> t.getName().equals("cd.ZeroOccurrences"))
                            .findFirst()
                            .orElse(null);
            assertThat(type).as("metadata of the event type without events").isNotNull();
            assertThat(type.getLabel()).isEqualTo("Zero occurrences");
            assertThat(type.getCategoryNames()).containsExactly("Test", "Zero");
            assertThat(type.getField("value")).isNotNull();
        }
    }

    @Test
    void narrowDataAmountBitsFieldsCondenseInEveryTier() throws Exception {
        Path source = dir.resolve("bits.jfr");
        var factory =
                EventFactory.create(
                        List.of(new AnnotationElement(Name.class, "cd.Bits")),
                        List.of(
                                new ValueDescriptor(
                                        byte.class,
                                        "b",
                                        List.of(
                                                new AnnotationElement(
                                                        DataAmount.class, DataAmount.BITS))),
                                new ValueDescriptor(
                                        short.class,
                                        "s",
                                        List.of(
                                                new AnnotationElement(
                                                        DataAmount.class, DataAmount.BITS)))));
        factory.register();
        try (Recording recording = new Recording()) {
            recording.enable("cd.Bits");
            recording.start();
            Event event = factory.newEvent();
            event.begin();
            event.set(0, (byte) 100);
            event.set(1, (short) 3000);
            event.commit();
            recording.stop();
            recording.dump(source);
        }
        for (var configuration :
                List.of(Configuration.LOSSLESS, Configuration.DEFAULT, Configuration.REDUCED)) {
            Path cjfr =
                    condense(source, dir.resolve(configuration.name() + ".cjfr"), configuration);
            Path back = inflate(cjfr, dir.resolve(configuration.name() + ".jfr"));
            var event = events(back, "cd.Bits").get(0);
            assertThat(event.getByte("b")).as(configuration.name()).isEqualTo((byte) 100);
            assertThat(event.getShort("s")).as(configuration.name()).isEqualTo((short) 3000);
        }
    }

    @Test
    void anApplicationTimestampInTheFutureIsNotTheRecordingDuration() throws Exception {
        Path source = dir.resolve("future.jfr");
        long future = Instant.parse("2200-01-01T00:00:00Z").toEpochMilli();
        var factory =
                EventFactory.create(
                        List.of(new AnnotationElement(Name.class, "cd.Future")),
                        List.of(
                                new ValueDescriptor(
                                        long.class,
                                        "deadline",
                                        List.of(
                                                new AnnotationElement(
                                                        Timestamp.class,
                                                        Timestamp.MILLISECONDS_SINCE_EPOCH)))));
        factory.register();
        try (Recording recording = new Recording()) {
            recording.enable("cd.Future");
            recording.start();
            Event event = factory.newEvent();
            event.begin();
            event.set(0, future);
            event.commit();
            recording.stop();
            recording.dump(source);
        }
        Path cjfr = condense(source, dir.resolve("future.cjfr"), Configuration.LOSSLESS);
        Path back = inflate(cjfr, dir.resolve("future-back.jfr"));
        var event = events(back, "cd.Future").get(0);
        assertThat(event.getInstant("deadline")).isEqualTo(Instant.ofEpochMilli(future));
        assertThat(event.getStartTime())
                .isEqualTo(events(source, "cd.Future").get(0).getStartTime());
        // the chunk covers the events, not the year 2200
        try (var in = new RecordingFile(back)) {
            assertThat(in.hasMoreEvents()).isTrue();
        }
    }
}

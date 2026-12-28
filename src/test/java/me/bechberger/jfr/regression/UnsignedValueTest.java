package me.bechberger.jfr.regression;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedInputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import jdk.jfr.AnnotationElement;
import jdk.jfr.Event;
import jdk.jfr.EventFactory;
import jdk.jfr.Name;
import jdk.jfr.Recording;
import jdk.jfr.Unsigned;
import jdk.jfr.ValueDescriptor;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import me.bechberger.condensed.Compression;
import me.bechberger.condensed.CondensedInputStream;
import me.bechberger.condensed.CondensedOutputStream;
import me.bechberger.condensed.Message.StartMessage;
import me.bechberger.jfr.BasicJFRReader;
import me.bechberger.jfr.BasicJFRWriter;
import me.bechberger.jfr.Configuration;
import me.bechberger.jfr.WritingJFRReader;
import me.bechberger.jfr.cli.Constants;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Minimal one-field reproducers for the extreme values of each JFR {@link Unsigned} primitive. */
class UnsignedValueTest {

    @TempDir Path dir;

    @Test
    void unsignedByte255SurvivesEveryTier() throws Exception {
        assertRoundTrip("Byte", byte.class, (byte) 0xff);
    }

    @Test
    void unsignedShort65535SurvivesEveryTier() throws Exception {
        assertRoundTrip("Short", short.class, (short) 0xffff);
    }

    @Test
    void unsignedInt4294967295SurvivesEveryTier() throws Exception {
        assertRoundTrip("Int", int.class, 0xffff_ffff);
    }

    @Test
    void unsignedLongMaxSurvivesEveryTier() throws Exception {
        assertRoundTrip("Long", long.class, -1L);
    }

    private void assertRoundTrip(String suffix, Class<?> primitive, Object value) throws Exception {
        String type = "cd.Unsigned" + suffix;
        Path source = dir.resolve(type + ".jfr");
        var factory =
                EventFactory.create(
                        List.of(new AnnotationElement(Name.class, type)),
                        List.of(
                                new ValueDescriptor(
                                        primitive,
                                        "value",
                                        List.of(new AnnotationElement(Unsigned.class)))));
        factory.register();
        try (Recording recording = new Recording()) {
            recording.enable(type);
            recording.start();
            Event event = factory.newEvent();
            event.begin();
            event.set(0, value);
            event.commit();
            recording.stop();
            recording.dump(source);
        }
        String expected = value(source);
        for (Tier tier : Tier.values()) {
            Path cjfr = dir.resolve(type + "-" + tier + ".cjfr");
            condense(source, cjfr, tier.configuration());
            Path inflated = dir.resolve(type + "-" + tier + "-back.jfr");
            WritingJFRReader.toJFRFile(
                    new BasicJFRReader(
                            new CondensedInputStream(
                                    new BufferedInputStream(Files.newInputStream(cjfr)))),
                    inflated);
            assertThat(value(inflated)).as("%s in %s", type, tier).isEqualTo(expected);
        }
    }

    private static String value(Path jfr) throws Exception {
        try (var events = new RecordingFile(jfr)) {
            while (events.hasMoreEvents()) {
                RecordedEvent event = events.readEvent();
                if (event.getEventType().getName().startsWith("cd.Unsigned")) {
                    Object value = event.getValue("value");
                    return value.getClass().getName() + ":" + value;
                }
            }
        }
        throw new AssertionError("custom event missing from " + jfr);
    }

    private static void condense(Path source, Path target, Configuration configuration)
            throws Exception {
        try (OutputStream stream = Files.newOutputStream(target);
                var out =
                        new CondensedOutputStream(
                                stream,
                                new StartMessage(
                                        Constants.FORMAT_VERSION,
                                        "jfr-companion",
                                        "0.1",
                                        configuration.name(),
                                        Compression.DEFAULT))) {
            var writer = new BasicJFRWriter(out, configuration);
            writer.processJFRFile(source);
            writer.close();
        }
    }
}

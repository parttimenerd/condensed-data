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

/** Minimal custom-double reproducer: DEFAULT/REDUCED narrow unrelated application payloads. */
class LossyFloatingPointTest {

    @TempDir Path dir;

    private static final double[] VALUES = {
        0.1d,
        1e10,
        -1e300,
        1e-300,
        70_000.5d,
        65_504d,
        3.4e38d,
        3.5e38d,
        0d,
        -0d,
        Double.MAX_VALUE,
        Double.MIN_VALUE,
        Double.NaN,
        Double.POSITIVE_INFINITY,
        Double.NEGATIVE_INFINITY
    };

    /**
     * The lossy tiers may lose precision of an application's plain double (accepted), but must not
     * turn a finite value into Infinity or zero: it keeps a wider type when it does not fit.
     */
    @Test
    void plainDoublePayloadKeepsAnApproximationInLossyTiersAndNeverOverflows() throws Exception {
        String type = "cd.PlainDouble";
        Path source = dir.resolve("plain-double.jfr");
        var factory =
                EventFactory.create(
                        List.of(new AnnotationElement(Name.class, type)),
                        List.of(new ValueDescriptor(double.class, "value")));
        factory.register();
        try (Recording recording = new Recording()) {
            recording.enable(type);
            recording.start();
            for (double value : VALUES) {
                Event event = factory.newEvent();
                event.begin();
                event.set(0, value);
                event.commit();
            }
            recording.stop();
            recording.dump(source);
        }
        for (Tier tier : List.of(Tier.LOSSLESS, Tier.DEFAULT, Tier.REDUCED)) {
            Path cjfr = dir.resolve("plain-double-" + tier + ".cjfr");
            condense(source, cjfr, tier.configuration());
            Path back = dir.resolve("plain-double-" + tier + "-back.jfr");
            WritingJFRReader.toJFRFile(
                    new BasicJFRReader(
                            new CondensedInputStream(
                                    new BufferedInputStream(Files.newInputStream(cjfr)))),
                    back);
            List<Double> expected = values(source, type);
            List<Double> actual = values(back, type);
            assertThat(actual).as(tier + " values").hasSameSizeAs(expected);
            double relative = tier == Tier.LOSSLESS ? 0 : tier == Tier.DEFAULT ? 1e-6 : 1e-3;
            for (int i = 0; i < expected.size(); i++) {
                double e = expected.get(i);
                double a = actual.get(i);
                String label = tier + " " + e + " -> " + a;
                if (Double.isNaN(e)) {
                    assertThat(a).as(label).isNaN();
                } else if (Double.isInfinite(e)) {
                    assertThat(a).as(label).isEqualTo(e);
                } else {
                    assertThat(Double.isFinite(a)).as(label).isTrue();
                    assertThat(Math.abs(a - e))
                            .as(label)
                            .isLessThanOrEqualTo(Math.abs(e) * relative);
                }
            }
        }
    }

    private static List<Double> values(Path source, String type) throws Exception {
        List<Double> result = new java.util.ArrayList<>();
        try (var events = new RecordingFile(source)) {
            while (events.hasMoreEvents()) {
                RecordedEvent event = events.readEvent();
                if (event.getEventType().getName().equals(type)) {
                    result.add(event.getDouble("value"));
                }
            }
        }
        return result;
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

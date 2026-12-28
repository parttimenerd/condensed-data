package me.bechberger.jfr;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import me.bechberger.condensed.Compression;
import me.bechberger.condensed.CondensedOutputStream;
import me.bechberger.condensed.Message.StartMessage;
import me.bechberger.jfr.cli.Constants;
import org.openjdk.jmc.flightrecorder.writer.RecordingImpl;
import org.openjdk.jmc.flightrecorder.writer.api.Recordings;
import org.openjdk.jmc.flightrecorder.writer.api.Types;

/** Segments of one event with builtin fields, written with the JMC writer and condensed */
final class SchemaTestSegments {

    static final long BASE = 1_767_225_600_000_000_000L;

    private SchemaTestSegments() {}

    /** The fields of a segment, in order: name to builtin type */
    static Map<String, Types.Builtin> fields(Object... namesAndTypes) {
        Map<String, Types.Builtin> map = new LinkedHashMap<>();
        for (int i = 0; i < namesAndTypes.length; i += 2) {
            map.put((String) namesAndTypes[i], (Types.Builtin) namesAndTypes[i + 1]);
        }
        return map;
    }

    /** The values of the one event of a segment: name to value */
    static Map<String, Object> values(Object... namesAndValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < namesAndValues.length; i += 2) {
            map.put((String) namesAndValues[i], namesAndValues[i + 1]);
        }
        return map;
    }

    /** A condensed segment (LOSSLESS) with one event of the type at its position in time */
    static Path segment(
            Path dir,
            String name,
            int position,
            String type,
            Map<String, Types.Builtin> fields,
            Map<String, Object> values)
            throws Exception {
        Path jfr = dir.resolve(name + ".jfr");
        try (OutputStream out = Files.newOutputStream(jfr)) {
            var recording =
                    (RecordingImpl)
                            Recordings.newRecording(
                                    out,
                                    o -> {
                                        o.withStartTicks(0);
                                        o.withTimestamp(BASE + position * 10_000_000_000L);
                                    });
            var event =
                    recording.registerType(
                            type,
                            "jdk.jfr.Event",
                            b -> {
                                b.addField("startTime", Types.Builtin.LONG);
                                b.addField("duration", Types.Builtin.LONG);
                                fields.forEach((n, t) -> b.addField(n, t));
                            });
            recording.writeEvent(
                    event.asValue(
                            v -> {
                                v.putField("startTime", 1_000_000L);
                                v.putField("duration", 0L);
                                values.forEach(
                                        (n, x) -> {
                                            if (x instanceof Long l) {
                                                v.putField(n, l.longValue());
                                            } else if (x instanceof Integer i) {
                                                v.putField(n, i.intValue());
                                            } else if (x instanceof Boolean b) {
                                                v.putField(n, b.booleanValue());
                                            } else if (x instanceof Double d) {
                                                v.putField(n, d.doubleValue());
                                            } else {
                                                v.putField(n, (String) x);
                                            }
                                        });
                            }));
            recording.close();
        }
        Path cjfr = dir.resolve(name + ".cjfr");
        try (OutputStream file = Files.newOutputStream(cjfr);
                var out =
                        new CondensedOutputStream(
                                file,
                                new StartMessage(
                                        Constants.FORMAT_VERSION,
                                        "test",
                                        "0",
                                        "lossless",
                                        Compression.DEFAULT))) {
            var writer = new BasicJFRWriter(out, Configuration.LOSSLESS);
            writer.processJFRFile(jfr);
            writer.close();
        }
        return cjfr;
    }

    /** Combines the segments with the migrations and reads the events of the type */
    static List<RecordedEvent> combine(
            Path dir, String type, SchemaMigrations migrations, Path... segments) throws Exception {
        Path out = dir.resolve("combined-" + System.nanoTime() + ".jfr");
        try (var reader =
                CombiningJFRReader.fromPaths(List.of(segments)).setMigrations(migrations)) {
            WritingJFRReader.toJFRFile(reader, out);
        }
        List<RecordedEvent> events = new java.util.ArrayList<>();
        try (var file = new RecordingFile(out)) {
            while (file.hasMoreEvents()) {
                var e = file.readEvent();
                if (e.getEventType().getName().equals(type)) {
                    events.add(e);
                }
            }
        }
        return events;
    }
}

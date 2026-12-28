package me.bechberger.jfr;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import me.bechberger.condensed.Compression;
import me.bechberger.condensed.CondensedOutputStream;
import me.bechberger.condensed.Message.StartMessage;
import me.bechberger.jfr.cli.Constants;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openjdk.jmc.flightrecorder.writer.RecordingImpl;
import org.openjdk.jmc.flightrecorder.writer.api.Recordings;
import org.openjdk.jmc.flightrecorder.writer.api.Type;
import org.openjdk.jmc.flightrecorder.writer.api.TypedFieldBuilder;
import org.openjdk.jmc.flightrecorder.writer.api.TypedValueBuilder;
import org.openjdk.jmc.flightrecorder.writer.api.Types;

/**
 * The rules of schema evolution that are not a change of a field's kind (see {@link
 * SchemaTransitions} for those): units of {@code @Timespan}, fields added, removed and reordered,
 * names that differ in case, constant pool or inline structs, {@code @Unsigned} on and off, a field
 * that becomes an array and goes back. Each combines two or three segments written with the JMC
 * writer (one metadata each) and reads the inflated file.
 */
class SchemaRulesTest {

    private static final long BASE = 1_767_225_600_000_000_000L;
    private static final String EVENT = "cd.Rules";

    @TempDir Path dir;

    /** One segment: the fields of cd.Rules and one event with the values */
    private record Segment(
            Consumer<FieldsContext> fields, BiConsumer<TypedValueBuilder, Recording> values) {}

    private interface FieldsContext {
        void add(String name, Types.Predefined type);

        void add(String name, Type type);

        void add(
                String name,
                Types.Predefined type,
                java.util.function.Consumer<TypedFieldBuilder> field);

        Type annotation(String name, boolean hasValue);
    }

    /** What a segment writes: given to the value callback */
    private record Recording(RecordingImpl recording) {}

    private int counter;
    private boolean pooledStruct;

    private Path segment(
            int position,
            Consumer<FieldsContext> fields,
            BiConsumer<TypedValueBuilder, Recording> values)
            throws Exception {
        Path jfr = dir.resolve("seg" + counter++ + ".jfr");
        try (OutputStream out = Files.newOutputStream(jfr)) {
            var recording =
                    (RecordingImpl)
                            Recordings.newRecording(
                                    out,
                                    o -> {
                                        o.withStartTicks(0);
                                        o.withTimestamp(BASE + position * 10_000_000_000L);
                                    });
            var annotations = new java.util.HashMap<String, Type>();
            Type event =
                    recording.registerType(
                            EVENT,
                            "jdk.jfr.Event",
                            b -> {
                                b.addField("startTime", Types.Builtin.LONG);
                                b.addField("duration", Types.Builtin.LONG);
                                fields.accept(
                                        new FieldsContext() {
                                            @Override
                                            public void add(String name, Types.Predefined type) {
                                                b.addField(name, type);
                                            }

                                            @Override
                                            public void add(String name, Type type) {
                                                b.addField(name, type);
                                            }

                                            @Override
                                            public void add(
                                                    String name,
                                                    Types.Predefined type,
                                                    Consumer<TypedFieldBuilder> field) {
                                                b.addField(name, type, field);
                                            }

                                            @Override
                                            public Type annotation(String name, boolean hasValue) {
                                                // resolved before the map is changed
                                                Type content =
                                                        name.equals("jdk.jfr.ContentType")
                                                                ? null
                                                                : annotation(
                                                                        "jdk.jfr.ContentType",
                                                                        false);
                                                var existing = annotations.get(name);
                                                if (existing != null) {
                                                    return existing;
                                                }
                                                Type created =
                                                        recording.registerAnnotationType(
                                                                name,
                                                                a -> {
                                                                    if (content != null) {
                                                                        a.addAnnotation(content);
                                                                    }
                                                                    if (hasValue) {
                                                                        a.addField(
                                                                                "value",
                                                                                Types.Builtin
                                                                                        .STRING);
                                                                    }
                                                                });
                                                annotations.put(name, created);
                                                return created;
                                            }
                                        });
                            });
            recording.writeEvent(
                    event.asValue(
                            v -> {
                                v.putField("startTime", 1_000_000L);
                                v.putField("duration", 0L);
                                values.accept(v, new Recording(recording));
                            }));
            recording.close();
        }
        Path cjfr = dir.resolve(jfr.getFileName() + ".cjfr");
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

    private List<RecordedEvent> combine(Path... segments) throws Exception {
        Path out = dir.resolve("combined" + counter++ + ".jfr");
        try (var reader = CombiningJFRReader.fromPaths(List.of(segments))) {
            WritingJFRReader.toJFRFile(reader, out);
        }
        List<RecordedEvent> events = new ArrayList<>();
        try (var file = new RecordingFile(out)) {
            while (file.hasMoreEvents()) {
                var e = file.readEvent();
                if (e.getEventType().getName().equals(EVENT)) {
                    events.add(e);
                }
            }
        }
        return events;
    }

    // ------------------------------------------------------------ @Timespan units, every direction

    private static final String[] UNITS = {
        "NANOSECONDS", "MICROSECONDS", "MILLISECONDS", "SECONDS"
    };
    private static final long[] UNIT_NANOS = {1L, 1_000L, 1_000_000L, 1_000_000_000L};

    @Test
    void timespanUnitChangesConvertInEveryDirection() throws Exception {
        for (int a = 0; a < UNITS.length; a++) {
            for (int b = 0; b < UNITS.length; b++) {
                long valueInA = 7_000L; // 7000 units of the older segment
                int fa = a, fb = b;
                Path older =
                        segment(
                                0,
                                f ->
                                        f.add(
                                                "elapsed",
                                                Types.Builtin.LONG,
                                                x ->
                                                        x.addAnnotation(
                                                                f.annotation(
                                                                        "jdk.jfr.Timespan", true),
                                                                UNITS[fa])),
                                (v, r) -> v.putField("elapsed", valueInA));
                Path newer =
                        segment(
                                1,
                                f ->
                                        f.add(
                                                "elapsed",
                                                Types.Builtin.LONG,
                                                x ->
                                                        x.addAnnotation(
                                                                f.annotation(
                                                                        "jdk.jfr.Timespan", true),
                                                                UNITS[fb])),
                                (v, r) -> v.putField("elapsed", 1L));
                var events = combine(older, newer);
                assertThat(events).hasSize(2);
                // the newest unit, the older value converted from its own unit (rounded down)
                long expected = valueInA * UNIT_NANOS[a] / UNIT_NANOS[b];
                var elapsed = events.get(0).getDuration("elapsed");
                assertThat(elapsed.toNanos() / UNIT_NANOS[b] * 1)
                        .as(UNITS[a] + " then " + UNITS[b])
                        .isEqualTo(expected);
                assertThat(events.get(1).getDuration("elapsed").toNanos())
                        .as("the newer value in its own unit")
                        .isEqualTo(UNIT_NANOS[b]);
            }
        }
    }

    // ------------------------------------------------------------ fields added, removed, reordered

    @Test
    void fieldsAddedRemovedAndReorderedAreTheUnionInOrderOfFirstAppearance() throws Exception {
        Path v1 =
                segment(
                        0,
                        f -> {
                            f.add("a", Types.Builtin.LONG);
                            f.add("b", Types.Builtin.STRING);
                        },
                        (v, r) -> {
                            v.putField("a", 1L);
                            v.putField("b", "one");
                        });
        // b removed, c added, a moved behind c
        Path v2 =
                segment(
                        1,
                        f -> {
                            f.add("c", Types.Builtin.LONG);
                            f.add("a", Types.Builtin.LONG);
                        },
                        (v, r) -> {
                            v.putField("c", 30L);
                            v.putField("a", 2L);
                        });
        var events = combine(v1, v2);
        assertThat(
                        events.get(0).getEventType().getFields().stream()
                                .map(x -> x.getName())
                                .filter(
                                        n ->
                                                !List.of(
                                                                "startTime",
                                                                "duration",
                                                                "eventThread",
                                                                "stackTrace")
                                                        .contains(n))
                                .toList())
                .containsExactly("a", "b", "c");
        assertThat(events.get(0).getLong("a")).isEqualTo(1);
        assertThat(events.get(0).getString("b")).isEqualTo("one");
        assertThat(events.get(0).getLong("c")).isZero();
        assertThat(events.get(1).getLong("a")).isEqualTo(2);
        assertThat(events.get(1).getString("b")).isNull();
        assertThat(events.get(1).getLong("c")).isEqualTo(30);
    }

    @Test
    void namesThatDifferOnlyInCaseAreTwoFields() throws Exception {
        Path v1 =
                segment(
                        0,
                        f -> f.add("Value", Types.Builtin.LONG),
                        (v, r) -> v.putField("Value", 1L));
        Path v2 =
                segment(
                        1,
                        f -> f.add("value", Types.Builtin.LONG),
                        (v, r) -> v.putField("value", 2L));
        var events = combine(v1, v2);
        assertThat(events.get(0).getLong("Value")).isEqualTo(1);
        assertThat(events.get(0).getLong("value")).isZero();
        assertThat(events.get(1).getLong("Value")).isZero();
        assertThat(events.get(1).getLong("value")).isEqualTo(2);
    }

    // ------------------------------------------------------------ @Unsigned on and off

    @Test
    void unsignedOnAndOffKeepsTheBitsAndTakesTheInterpretationOfTheNewest() throws Exception {
        Path unsigned =
                segment(
                        0,
                        f ->
                                f.add(
                                        "small",
                                        Types.Builtin.BYTE,
                                        x ->
                                                x.addAnnotation(
                                                        f.annotation("jdk.jfr.Unsigned", false))),
                        (v, r) -> v.putField("small", (byte) 200));
        Path signed =
                segment(
                        1,
                        f -> f.add("small", Types.Builtin.BYTE),
                        (v, r) -> v.putField("small", (byte) 5));
        var events = combine(unsigned, signed);
        assertThat(events.get(0).getByte("small")).isEqualTo((byte) 200);
        assertThat(events.get(1).getByte("small")).isEqualTo((byte) 5);
        // the other way round: first signed, then unsigned
        Path signedFirst =
                segment(
                        2,
                        f -> f.add("small", Types.Builtin.BYTE),
                        (v, r) -> v.putField("small", (byte) 5));
        Path unsignedLast =
                segment(
                        3,
                        f ->
                                f.add(
                                        "small",
                                        Types.Builtin.BYTE,
                                        x ->
                                                x.addAnnotation(
                                                        f.annotation("jdk.jfr.Unsigned", false))),
                        (v, r) -> v.putField("small", (byte) 200));
        var backToUnsigned = combine(signedFirst, unsignedLast);
        assertThat(backToUnsigned.get(0).getByte("small")).isEqualTo((byte) 5);
        assertThat(backToUnsigned.get(1).getByte("small")).isEqualTo((byte) 200);
    }

    // ------------------------------------------------------------ a scalar that becomes an array
    // and back

    /** A segment whose payload struct has the field n as a scalar or as an array of the values */
    private Path payloadSegment(int position, boolean array, long... values) throws Exception {
        Path jfr = dir.resolve("payload" + counter++ + ".jfr");
        try (OutputStream out = Files.newOutputStream(jfr)) {
            var recording =
                    (RecordingImpl)
                            Recordings.newRecording(
                                    out,
                                    o -> {
                                        o.withStartTicks(0);
                                        o.withTimestamp(BASE + position * 10_000_000_000L);
                                    });
            Type payload =
                    recording
                            .getTypes()
                            .getOrAdd(
                                    "cd.P",
                                    pooledStruct,
                                    f -> {
                                        f.addField("pad", Types.Builtin.STRING);
                                        if (array) {
                                            f.addField(
                                                    "n",
                                                    Types.Builtin.LONG,
                                                    TypedFieldBuilder::asArray);
                                        } else {
                                            f.addField("n", Types.Builtin.LONG);
                                        }
                                    });
            Type event =
                    recording.registerType(
                            EVENT,
                            "jdk.jfr.Event",
                            f -> {
                                f.addField("startTime", Types.Builtin.LONG);
                                f.addField("duration", Types.Builtin.LONG);
                                f.addField("payload", payload);
                            });
            var longType = recording.getTypes().getType(Types.Builtin.LONG);
            recording.writeEvent(
                    event.asValue(
                            v -> {
                                v.putField("startTime", 1_000_000L);
                                v.putField("duration", 0L);
                                v.putField(
                                        "payload",
                                        payload.asValue(
                                                p -> {
                                                    p.putField("pad", "p");
                                                    if (array) {
                                                        var elements =
                                                                new org.openjdk.jmc.flightrecorder
                                                                                .writer.api
                                                                                .TypedValue
                                                                        [values.length];
                                                        for (int i = 0; i < values.length; i++) {
                                                            elements[i] =
                                                                    longType.asValue(values[i]);
                                                        }
                                                        p.putField("n", elements);
                                                    } else {
                                                        p.putField("n", values[0]);
                                                    }
                                                }));
                            }));
            recording.close();
        }
        Path cjfr = dir.resolve(jfr.getFileName() + ".cjfr");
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

    @Test
    void aStructThatMovesBetweenTheConstantPoolAndInlineKeepsItsValues() throws Exception {
        pooledStruct = false;
        Path inline = payloadSegment(0, false, 1L);
        pooledStruct = true;
        Path pooled = payloadSegment(1, false, 2L);
        pooledStruct = false;
        Path inlineAgain = payloadSegment(2, false, 3L);
        var events = combine(inline, pooled, inlineAgain);
        for (int i = 0; i < 3; i++) {
            assertThat(
                            ((jdk.jfr.consumer.RecordedObject) events.get(i).getValue("payload"))
                                    .getLong("n"))
                    .isEqualTo(i + 1);
        }
    }

    @Test
    void aFieldThatBecomesAnArrayAndBackWrapsAndUnwraps() throws Exception {
        Path scalar = payloadSegment(0, false, 7L);
        Path one = payloadSegment(1, true, 8L);
        Path two = payloadSegment(2, true, 8L, 9L);
        Path scalarAgain = payloadSegment(3, false, 10L);
        // scalar then array: the field is an array, the scalar is an array of one element
        var up = combine(scalar, one);
        assertThat(
                        toLongs(
                                ((jdk.jfr.consumer.RecordedObject) up.get(0).getValue("payload"))
                                        .getValue("n")))
                .containsExactly(7L);
        assertThat(
                        toLongs(
                                ((jdk.jfr.consumer.RecordedObject) up.get(1).getValue("payload"))
                                        .getValue("n")))
                .containsExactly(8L);
        // array then scalar: the field is a scalar, an array of one element is its element, two are
        // a conflict (zero)
        var down = combine(one, two, scalarAgain);
        assertThat(((jdk.jfr.consumer.RecordedObject) down.get(0).getValue("payload")).getLong("n"))
                .isEqualTo(8);
        assertThat(((jdk.jfr.consumer.RecordedObject) down.get(1).getValue("payload")).getLong("n"))
                .isZero();
        assertThat(((jdk.jfr.consumer.RecordedObject) down.get(2).getValue("payload")).getLong("n"))
                .isEqualTo(10);
    }

    private static long[] toLongs(Object array) {
        return array instanceof long[] l
                ? l
                : java.util.Arrays.stream((Object[]) array)
                        .mapToLong(o -> ((Number) o).longValue())
                        .toArray();
    }
}

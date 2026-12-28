package me.bechberger.jfr.regression;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedInputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import jdk.jfr.AnnotationElement;
import jdk.jfr.Event;
import jdk.jfr.EventFactory;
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
import me.bechberger.jfr.CombiningJFRReader;
import me.bechberger.jfr.Configuration;
import me.bechberger.jfr.WritingJFRReader;
import me.bechberger.jfr.cli.Constants;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Schema evolution: segments written by different "app versions" contain the same event name with
 * different field sets. Each segment is one recording written by a child JVM (see {@link #main}) so
 * each segment carries its own metadata.
 */
class SegmentSchemaEvolutionTest {

    static final String EVO = "cd.Evo";

    /**
     * Field shapes for {@value #EVO}: v1 {id:int, msg:String}, v2 {id:long, msg:String,
     * extra:String null-able}, v3 {msg:String} plus new type.
     */
    static List<ValueDescriptor> shape(int version) {
        List<ValueDescriptor> l = new ArrayList<>();
        switch (version) {
            case 1 -> {
                l.add(new ValueDescriptor(int.class, "id"));
                l.add(new ValueDescriptor(String.class, "msg"));
            }
            case 2 -> {
                l.add(new ValueDescriptor(long.class, "id"));
                l.add(new ValueDescriptor(String.class, "msg"));
                l.add(new ValueDescriptor(String.class, "extra"));
            }
            default -> l.add(new ValueDescriptor(String.class, "msg"));
        }
        return l;
    }

    /**
     * Child JVM: records {@value #EVO} of the given shape plus, when asked, a type that only exists
     * in that segment.
     */
    public static class Child {
        public static void main(String[] a) throws Exception {
            int version = Integer.parseInt(a[0]);
            Path out = Path.of(a[1]);
            var factory =
                    EventFactory.create(
                            List.<AnnotationElement>of(
                                    new AnnotationElement(jdk.jfr.Name.class, EVO)),
                            shape(version));
            factory.register();
            try (Recording r = new Recording(jdk.jfr.Configuration.getConfiguration("profile"))) {
                r.enable(EVO);
                if (version == 3) r.enable("cd.Only3");
                r.start();
                for (int i = 0; i < 300; i++) {
                    Event e = factory.newEvent();
                    e.begin();
                    switch (version) {
                        case 1 -> {
                            e.set(0, i);
                            e.set(1, "v1-" + i);
                        }
                        case 2 -> {
                            e.set(0, (long) i * 10_000_000_000L);
                            e.set(1, "v2-" + i);
                            e.set(2, i % 2 == 0 ? null : "x" + i);
                        }
                        default -> e.set(0, "v3-" + i);
                    }
                    e.commit();
                    if (version == 3 && i % 10 == 0) {
                        var only =
                                EventFactory.create(
                                                List.<AnnotationElement>of(
                                                        new AnnotationElement(
                                                                jdk.jfr.Name.class, "cd.Only3")),
                                                List.of(new ValueDescriptor(String.class, "what")))
                                        .newEvent();
                        only.begin();
                        only.set(0, "only-" + i);
                        only.commit();
                    }
                }
                r.stop();
                r.dump(out);
            }
        }
    }

    static Path record(Path dir, int version) throws Exception {
        Path out = dir.resolve("v" + version + ".jfr");
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var pb =
                new ProcessBuilder(
                        javaBin,
                        "-cp",
                        System.getProperty("java.class.path"),
                        "me.bechberger.jfr.regression.SegmentSchemaEvolutionTest$Child",
                        String.valueOf(version),
                        out.toString());
        pb.redirectErrorStream(true);
        var p = pb.start();
        String log = new String(p.getInputStream().readAllBytes());
        assertThat(p.waitFor()).as(log).isZero();
        return out;
    }

    static Map<String, String> flat(RecordedEvent e) {
        Map<String, String> m = new TreeMap<>();
        for (var f : e.getFields()) {
            if (f.getName().equals("startTime")
                    || f.getName().equals("duration")
                    || f.getName().equals("eventThread")
                    || f.getName().equals("stackTrace")) continue;
            Object v = e.getValue(f.getName());
            m.put(f.getName(), String.valueOf(v));
        }
        return m;
    }

    /** Events of each type: list of "start|fields" strings, in file order. */
    static Map<String, List<String>> read(Path f) throws Exception {
        Map<String, List<String>> m = new TreeMap<>();
        try (var rf = new RecordingFile(f)) {
            while (rf.hasMoreEvents()) {
                RecordedEvent e = rf.readEvent();
                String name = e.getEventType().getName();
                if (!name.startsWith("cd.")) continue;
                m.computeIfAbsent(name, k -> new ArrayList<>())
                        .add(e.getStartTime() + " " + flat(e));
            }
        }
        return m;
    }

    static void condense(Path jfr, Path cjfr) throws Exception {
        try (OutputStream os = Files.newOutputStream(cjfr);
                var out =
                        new CondensedOutputStream(
                                os,
                                new StartMessage(
                                        Constants.FORMAT_VERSION,
                                        "jfr-companion",
                                        "0.1",
                                        Configuration.LOSSLESS.name(),
                                        Compression.DEFAULT))) {
            var w = new BasicJFRWriter(out, Configuration.LOSSLESS);
            w.processJFRFile(jfr);
            w.close();
        }
    }

    static Path inflate(Path cjfr, Path out) throws Exception {
        WritingJFRReader.toJFRFile(
                new BasicJFRReader(
                        new CondensedInputStream(
                                new BufferedInputStream(Files.newInputStream(cjfr)))),
                out);
        return out;
    }

    @Test
    void combinedSegmentsWithDifferentShapesKeepEveryEvent(@TempDir Path dir) throws Exception {
        Path[] jfrs = {record(dir, 1), record(dir, 2), record(dir, 3)};
        Path[] cjfrs = new Path[3];
        for (int i = 0; i < 3; i++) {
            cjfrs[i] = dir.resolve("s" + (i + 1) + ".cjfr");
            condense(jfrs[i], cjfrs[i]);
        }
        Path combined = dir.resolve("combined.jfr");
        WritingJFRReader.toJFRFile(CombiningJFRReader.fromPaths(List.of(cjfrs)), combined);

        var expected = new TreeMap<String, Integer>();
        for (Path j : jfrs) read(j).forEach((k, v) -> expected.merge(k, v.size(), Integer::sum));
        var got = read(combined);
        var gotCounts = new TreeMap<String, Integer>();
        got.forEach((k, v) -> gotCounts.put(k, v.size()));
        assertThat(gotCounts)
                .as("event counts per type, combined vs sum of the sources")
                .isEqualTo(expected);
    }

    /**
     * The union schema of cd.Evo: {id: long, msg: String, extra: String}. A segment's events keep
     * their own values; the fields their segment lacks are null (zero for the number).
     */
    static Map<String, String> flatOnUnion(RecordedEvent e) {
        Map<String, String> m = new TreeMap<>();
        m.put("id", "0");
        m.put("msg", "null");
        m.put("extra", "null");
        m.putAll(flat(e));
        return m;
    }

    @Test
    void combinedSegmentValuesAreTheirOwnValuesOnTheUnionLayout(@TempDir Path dir)
            throws Exception {
        Path[] jfrs = {record(dir, 1), record(dir, 2), record(dir, 3)};
        Path[] cjfrs = new Path[3];
        for (int i = 0; i < 3; i++) {
            cjfrs[i] = dir.resolve("s" + (i + 1) + ".cjfr");
            condense(jfrs[i], cjfrs[i]);
        }
        Path combined = dir.resolve("combined.jfr");
        WritingJFRReader.toJFRFile(CombiningJFRReader.fromPaths(List.of(cjfrs)), combined);
        var expected = new ArrayList<String>();
        for (Path j : jfrs) expected.addAll(readUnion(j));
        var got = readUnion(combined);
        assertThat(got).as("cd.Evo events of the combined file").hasSize(expected.size());
        var missing = new ArrayList<>(expected);
        for (String g : got) missing.remove(g);
        assertThat(missing)
                .as(
                        "cd.Evo events not in combined file; first missing: %s",
                        missing.stream().limit(3).toList())
                .isEmpty();
    }

    static List<String> readUnion(Path f) throws Exception {
        List<String> result = new ArrayList<>();
        try (var rf = new RecordingFile(f)) {
            while (rf.hasMoreEvents()) {
                RecordedEvent e = rf.readEvent();
                if (e.getEventType().getName().equals(EVO)) {
                    result.add(e.getStartTime() + " " + flatOnUnion(e));
                }
            }
        }
        return result;
    }

    @Test
    void eachSegmentAloneInflatesToItsOwnShape(@TempDir Path dir) throws Exception {
        for (int v = 1; v <= 3; v++) {
            Path jfr = record(dir, v);
            Path cjfr = dir.resolve("alone" + v + ".cjfr");
            condense(jfr, cjfr);
            Path back = inflate(cjfr, dir.resolve("alone" + v + "-back.jfr"));
            assertThat(read(back)).as("segment v" + v + " alone").isEqualTo(read(jfr));
        }
    }

    /**
     * Minimal: segment v1 ({id:int}) and then segment v2 ({id:long, extra}) of the same event name.
     */
    static List<String> combineTwo(Path dir, int first, int second) throws Exception {
        Path a = record(dir, first), b = record(dir, second);
        Path ca = dir.resolve("c" + first + ".cjfr"), cb = dir.resolve("c" + second + ".cjfr");
        condense(a, ca);
        condense(b, cb);
        Path combined = dir.resolve("two-" + first + second + ".jfr");
        WritingJFRReader.toJFRFile(CombiningJFRReader.fromPaths(List.of(ca, cb)), combined);
        return read(combined).getOrDefault(EVO, List.of());
    }

    @Test
    void v1ThenV2KeepsV2Fields(@TempDir Path dir) throws Exception {
        var got = combineTwo(dir, 1, 2);
        var v2 = got.stream().filter(s -> s.contains("msg=v2-")).toList();
        assertThat(v2).as("v2 events in combined file").hasSize(300);
        assertThat(v2.stream().filter(s -> !s.contains("extra=")).count())
                .as("v2 events whose added field disappeared")
                .isZero();
        var sample = v2.stream().filter(s -> s.contains("msg=v2-174")).findFirst().orElseThrow();
        assertThat(sample).contains("id=1740000000000");
    }

    @Test
    void v2ThenV1KeepsV1Values(@TempDir Path dir) throws Exception {
        var got = combineTwo(dir, 2, 1);
        var v1 = got.stream().filter(s -> s.contains("msg=v1-")).toList();
        assertThat(v1).as("v1 events in combined file").hasSize(300);
        // the union layout has the field of v2; v1 events have no value for it
        assertThat(v1.stream().filter(s -> !s.contains("extra=null")).count())
                .as("v1 events given a value for a field from v2")
                .isZero();
        var sample = v1.stream().filter(s -> s.contains("msg=v1-7")).findFirst().orElseThrow();
        assertThat(sample).contains("id=7");
    }

    static Instant[] span(Path f) throws Exception {
        Instant lo = null, hi = null;
        try (var rf = new RecordingFile(f)) {
            while (rf.hasMoreEvents()) {
                var t = rf.readEvent().getEndTime();
                if (lo == null || t.isBefore(lo)) lo = t;
                if (hi == null || t.isAfter(hi)) hi = t;
            }
        }
        return new Instant[] {lo, hi};
    }

    @Test
    void eventTypeCanDisappearInALaterSegment(@TempDir Path dir) throws Exception {
        Path[] jfrs = {record(dir, 3), record(dir, 1)};
        Path[] cjfrs = new Path[2];
        for (int i = 0; i < 2; i++) {
            cjfrs[i] = dir.resolve("disappearing" + i + ".cjfr");
            condense(jfrs[i], cjfrs[i]);
        }
        Path combined = dir.resolve("disappearing.jfr");
        WritingJFRReader.toJFRFile(CombiningJFRReader.fromPaths(List.of(cjfrs)), combined);

        var expected = new TreeMap<String, Integer>();
        for (Path j : jfrs) read(j).forEach((k, v) -> expected.merge(k, v.size(), Integer::sum));
        var gotCounts = new TreeMap<String, Integer>();
        read(combined).forEach((k, v) -> gotCounts.put(k, v.size()));
        assertThat(gotCounts).isEqualTo(expected);
        assertThat(gotCounts).containsEntry("cd.Only3", 30).containsEntry(EVO, 600);
    }
}

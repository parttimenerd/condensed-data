package me.bechberger.jfr;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import me.bechberger.condensed.CondensedInputStream;
import me.bechberger.condensed.CondensedOutputStream;
import me.bechberger.condensed.Message.StartMessage;

/** Records a short JFR file with GC events (including tenuring distribution and PLAB events). */
final class GcRecordingSupport {

    private GcRecordingSupport() {}

    static final List<String> GC_EVENTS =
            List.of(
                    "jdk.TenuringDistribution",
                    "jdk.PromoteObjectInNewPLAB",
                    "jdk.PromoteObjectOutsidePLAB",
                    "jdk.GarbageCollection",
                    "jdk.GCPhasePause",
                    "jdk.GCPhasePauseLevel1",
                    "jdk.GCHeapSummary",
                    "jdk.YoungGarbageCollection",
                    "jdk.G1GarbageCollection",
                    "jdk.G1HeapRegionTypeChange");

    static volatile Object sink;

    static Path record(Path jfr) throws Exception {
        try (var r = new Recording()) {
            for (String e : GC_EVENTS) {
                r.enable(e).withThreshold(Duration.ZERO);
            }
            r.start();
            List<Object> survivors = new ArrayList<>();
            for (int round = 0; round < 12; round++) {
                for (int i = 0; i < 20_000; i++) {
                    var a = new long[16];
                    if (i % 10 == 0) {
                        survivors.add(a);
                    }
                    sink = a;
                }
                // big object, promoted outside of PLABs
                survivors.add(new byte[2 * 1024 * 1024]);
                if (survivors.size() > 6000) {
                    survivors.subList(0, 3000).clear();
                }
                System.gc();
            }
            r.stop();
            r.dump(jfr);
        }
        return jfr;
    }

    static Path condense(Path jfr, Path cjfr, Configuration configuration) throws Exception {
        try (OutputStream os = Files.newOutputStream(cjfr);
                var out =
                        new CondensedOutputStream(
                                os,
                                new StartMessage(
                                        me.bechberger.jfr.cli.Constants.FORMAT_VERSION,
                                        "test",
                                        "0",
                                        configuration.name(),
                                        me.bechberger.condensed.Compression.DEFAULT))) {
            var w = new BasicJFRWriter(out, configuration);
            w.processJFRFile(jfr);
            w.close();
        }
        return cjfr;
    }

    static Path inflate(Path cjfr, Path jfr) throws Exception {
        try (var in = new CondensedInputStream(Files.newInputStream(cjfr))) {
            WritingJFRReader.toJFRFile(new BasicJFRReader(in), jfr);
        }
        return jfr;
    }

    static List<RecordedEvent> events(Path jfr, java.util.Collection<String> types)
            throws Exception {
        List<RecordedEvent> result = new ArrayList<>();
        try (var rf = new RecordingFile(jfr)) {
            while (rf.hasMoreEvents()) {
                var e = rf.readEvent();
                if (types.contains(e.getEventType().getName())) {
                    result.add(e);
                }
            }
        }
        return result;
    }

    /** One line per event: type, start time in ns, all other fields (except stack traces). */
    static String dump(RecordedEvent e) {
        var sb = new StringBuilder(e.getEventType().getName());
        sb.append(" start=").append(e.getStartTime().getEpochSecond()).append('.');
        sb.append(String.format("%09d", e.getStartTime().getNano()));
        for (var f : e.getFields()) {
            String n = f.getName();
            if (n.equals("startTime") || n.equals("stackTrace")) {
                continue;
            }
            sb.append(' ').append(n).append('=');
            Object v = e.getValue(n);
            sb.append(v instanceof jdk.jfr.consumer.RecordedObject ? "<obj>" : String.valueOf(v));
        }
        return sb.toString();
    }

    /** Like {@link #dump} but with nested objects (threads, classes, ...), without stack traces. */
    static String dumpFull(RecordedEvent e) {
        var sb = new StringBuilder(e.getEventType().getName());
        sb.append(" start=").append(e.getStartTime().getEpochSecond()).append('.');
        sb.append(String.format("%09d", e.getStartTime().getNano()));
        sb.append(" end=").append(e.getEndTime().getEpochSecond()).append('.');
        sb.append(String.format("%09d", e.getEndTime().getNano()));
        appendFields(sb, e);
        return sb.toString();
    }

    private static void appendFields(StringBuilder sb, jdk.jfr.consumer.RecordedObject o) {
        for (var f : o.getFields()) {
            String n = f.getName();
            if (n.equals("startTime") || n.equals("stackTrace")) {
                continue;
            }
            sb.append(' ').append(n).append('=');
            Object v = o.getValue(n);
            if (v instanceof jdk.jfr.consumer.RecordedObject ro) {
                sb.append('{');
                appendFields(sb, ro);
                sb.append('}');
            } else {
                sb.append(v);
            }
        }
    }
}

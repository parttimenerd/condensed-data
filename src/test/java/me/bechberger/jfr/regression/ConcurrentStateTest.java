package me.bechberger.jfr.regression;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedObject;
import jdk.jfr.consumer.RecordingFile;
import me.bechberger.condensed.Compression;
import me.bechberger.condensed.CondensedInputStream;
import me.bechberger.condensed.CondensedOutputStream;
import me.bechberger.condensed.Message.StartMessage;
import me.bechberger.condensed.ReadStruct;
import me.bechberger.jfr.BasicJFRReader;
import me.bechberger.jfr.BasicJFRWriter;
import me.bechberger.jfr.CombiningJFRReader;
import me.bechberger.jfr.Configuration;
import me.bechberger.jfr.WritingJFRReader;
import me.bechberger.jfr.cli.Constants;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Many independent readers/writers sharing the JVM-lifetime condensed-data registries. */
class ConcurrentStateTest {
    private static final String CUSTOM = "cd.ConcurrentPayload";
    private static final List<String> SOURCES = List.of("g1", "zgc");
    private static final List<Configuration> TIERS =
            List.of(Configuration.LOSSLESS, Configuration.DEFAULT, Configuration.REDUCED);

    private enum Kind {
        CONDENSE,
        INFLATE,
        COMBINE,
        DIRECT
    }

    private static final Set<String> DIRECT_TYPES =
            Set.of(
                    CUSTOM,
                    "jdk.ZStatisticsCounter",
                    "jdk.ZStatisticsSampler",
                    "jdk.GCPhasePause",
                    "jdk.GCPhaseParallel",
                    "jdk.G1HeapSummary");

    @Name(CUSTOM)
    public static class Payload extends Event {
        long sequence;
        String text;
        long value;
        boolean odd;
    }

    /** Produces real G1 or ZGC events plus deterministic application events. */
    public static class RecordingChild {
        public static void main(String[] args) throws Exception {
            String gc = args[0];
            Path output = Path.of(args[1]);
            try (Recording recording =
                    new Recording(jdk.jfr.Configuration.getConfiguration("profile"))) {
                recording.setMaxSize(2_000_000);
                recording.enable(CUSTOM).withStackTrace();
                recording.enable("jdk.ZStatisticsCounter").withPeriod(Duration.ofMillis(10));
                recording.enable("jdk.ZStatisticsSampler").withPeriod(Duration.ofMillis(10));
                recording.start();
                List<byte[]> live = new ArrayList<>();
                long until = System.nanoTime() + 1_400_000_000L;
                for (int i = 0; System.nanoTime() < until; i++) {
                    Payload event = new Payload();
                    event.sequence = i;
                    event.text = gc + "-payload-" + (i % 17);
                    event.value = 1_000_000L * i + 37;
                    event.odd = (i & 1) != 0;
                    event.commit();
                    live.add(new byte[16_384 + (i % 8) * 4096]);
                    if (live.size() > 256) live.subList(0, 128).clear();
                    if (i % 80 == 0) System.gc();
                    Thread.sleep(3);
                }
                System.gc();
                Thread.sleep(100);
                recording.stop();
                recording.dump(output);
            }
        }
    }

    /**
     * Separate process so an eventual OOM or accumulation of daemon writer threads cannot kill the
     * test JVM. args: cjfr, work-directory, repetitions.
     */
    public static class SequentialInflationChild {
        public static void main(String[] args) {
            Path input = Path.of(args[0]);
            Path output = Path.of(args[1]).resolve("repeated.jfr");
            int repetitions = Integer.parseInt(args[2]);
            List<Long> samples = new ArrayList<>();
            try {
                for (int i = 1; i <= repetitions; i++) {
                    inflate(input, output);
                    if (i % 25 == 0) {
                        Files.deleteIfExists(output);
                        System.gc();
                        Thread.sleep(20);
                        long used =
                                Runtime.getRuntime().totalMemory()
                                        - Runtime.getRuntime().freeMemory();
                        samples.add(used);
                        System.out.println("HEAP " + i + " " + used);
                    }
                }
                int from = Math.min(4, samples.size() - 3);
                long early = median(samples.subList(from, from + 3));
                long late = median(samples.subList(samples.size() - 3, samples.size()));
                long growth = late - early;
                System.out.println(
                        "HEAP_RESULT early=" + early + " late=" + late + " growth=" + growth);
                if (growth > 24L * 1024 * 1024) {
                    System.out.println("LEAK_SUSPECTED");
                    System.exit(2);
                }
            } catch (OutOfMemoryError e) {
                System.out.println(
                        "OOM after " + samples.size() * 25 + " measured inflations: " + e);
                System.exit(73);
            } catch (Throwable e) {
                System.out.println("FAILED " + e.getClass().getName() + ": " + e.getMessage());
                e.printStackTrace(System.out);
                System.exit(74);
            } finally {
                try {
                    Files.deleteIfExists(output);
                } catch (IOException ignored) {
                }
            }
        }

        private static long median(List<Long> values) {
            long[] sorted = values.stream().mapToLong(Long::longValue).sorted().toArray();
            return sorted[sorted.length / 2];
        }
    }

    private static Path root;
    private static final Map<String, Path> sources = new TreeMap<>();
    private static final Map<String, Path> whole = new TreeMap<>();
    private static final Map<String, List<Path>> pieces = new TreeMap<>();
    private static final Map<String, Fingerprint> references = new TreeMap<>();
    private static final Map<String, List<String>> referenceCondenseEvents = new TreeMap<>();

    @BeforeAll
    static void setUp() throws Exception {
        Files.createDirectories(Path.of("target"));
        root = Files.createTempDirectory(Path.of("target"), "condensed-concurrent-");
        for (String source : SOURCES) {
            Path jfr = root.resolve(source + ".jfr");
            record(source, jfr);
            sources.put(source, jfr);
        }
        // Exercise the interesting combined ZGC types in the registry, not just custom pass-through
        // events.
        try (var rf = new RecordingFile(sources.get("zgc"))) {
            boolean counter = false, sampler = false;
            while (rf.hasMoreEvents() && !(counter && sampler)) {
                String type = rf.readEvent().getEventType().getName();
                counter |= type.equals("jdk.ZStatisticsCounter");
                sampler |= type.equals("jdk.ZStatisticsSampler");
            }
            assertThat(counter).as("ZStatisticsCounter coverage").isTrue();
            assertThat(sampler).as("ZStatisticsSampler coverage").isTrue();
        }
        for (String source : SOURCES) {
            for (Configuration tier : TIERS) {
                String key = key(source, tier);
                Path all = root.resolve(key + ".cjfr");
                condense(sources.get(source), all, tier, e -> true);
                whole.put(key, all);
                pieces.put(key, splitIntoSegments(source, tier));
            }
        }
        for (String source : SOURCES) {
            for (Configuration tier : TIERS) {
                String key = key(source, tier);
                references.put("inflate:" + key, inflateFingerprint(whole.get(key)));
                Path referenceSlot = Files.createDirectory(root.resolve("reference-new-" + key));
                try {
                    List<String> events = condenseEvents(sources.get(source), tier, referenceSlot);
                    if (tier != Configuration.LOSSLESS) {
                        events =
                                events.stream()
                                        .filter(e -> !e.startsWith("jdk.ObjectAllocationSample|"))
                                        .toList();
                    }
                    referenceCondenseEvents.put(key, events);
                    references.put("condense:" + key, Fingerprint.of(new ArrayList<>(events)));
                } finally {
                    deleteTree(referenceSlot);
                }
                references.put("combine:" + key, combineFingerprint(pieces.get(key)));
                references.put("direct:" + key, directFingerprint(whole.get(key)));
            }
        }
    }

    @AfterAll
    static void cleanUp() throws IOException {
        if (root == null) return;
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList())
                Files.deleteIfExists(path);
        }
    }

    /**
     * 200 seeded operations on 16 truly concurrent callers; each has a fresh single-thread oracle.
     */
    @Test
    void sixteenThreadsTwoHundredMixedOperationsMatchSingleThreadResults() throws Exception {
        record Operation(String reference, Kind kind, String source, Configuration tier) {}
        List<Operation> operations = new ArrayList<>();
        java.util.Random seeded = new java.util.Random(0xc0ffee6L);
        for (int i = 0; i < 200; i++) {
            String source = SOURCES.get(seeded.nextInt(SOURCES.size()));
            Configuration tier = TIERS.get(seeded.nextInt(TIERS.size()));
            Kind kind = Kind.values()[seeded.nextInt(Kind.values().length)];
            operations.add(new Operation(key(source, tier), kind, source, tier));
        }
        ExecutorService pool =
                Executors.newFixedThreadPool(
                        16,
                        runnable -> {
                            Thread thread = new Thread(runnable, "cjfr-stress");
                            thread.setDaemon(true);
                            return thread;
                        });
        List<Future<String>> results = new ArrayList<>();
        Path work = Files.createDirectory(root.resolve("concurrent-work"));
        try {
            for (int i = 0; i < operations.size(); i++) {
                int iteration = i;
                Operation operation = operations.get(i);
                String operationKey =
                        operation.kind().name().toLowerCase() + ":" + operation.reference();
                results.add(
                        pool.submit(
                                () -> {
                                    Path slot =
                                            Files.createDirectory(work.resolve("op-" + iteration));
                                    try {
                                        Fingerprint actual;
                                        List<String> actualEvents = null;
                                        switch (operation.kind()) {
                                            case CONDENSE -> {
                                                actualEvents =
                                                        condenseEvents(
                                                                sources.get(operation.source()),
                                                                operation.tier(),
                                                                slot);
                                                if (operation.tier() != Configuration.LOSSLESS) {
                                                    // a separate sequential DEFAULT
                                                    // allocation-stack nondeterminism reproducer.
                                                    actualEvents =
                                                            actualEvents.stream()
                                                                    .filter(
                                                                            e ->
                                                                                    !e.startsWith(
                                                                                            "jdk.ObjectAllocationSample|"))
                                                                    .toList();
                                                }
                                                actual =
                                                        Fingerprint.of(
                                                                new ArrayList<>(actualEvents));
                                            }
                                            case INFLATE ->
                                                    actual =
                                                            inflateFingerprint(
                                                                    whole.get(
                                                                            operation.reference()),
                                                                    slot);
                                            case COMBINE ->
                                                    actual =
                                                            combineFingerprint(
                                                                    pieces.get(
                                                                            operation.reference()),
                                                                    slot);
                                            case DIRECT ->
                                                    actual =
                                                            directFingerprint(
                                                                    whole.get(
                                                                            operation.reference()));
                                            default -> throw new AssertionError(operation.kind());
                                        }
                                        Fingerprint expected = references.get(operationKey);
                                        if (actual.equals(expected)) return null;
                                        String details =
                                                actualEvents == null
                                                        ? ""
                                                        : " "
                                                                + firstDifference(
                                                                        referenceCondenseEvents.get(
                                                                                operation
                                                                                        .reference()),
                                                                        actualEvents);
                                        return iteration
                                                + " "
                                                + operationKey
                                                + " expected="
                                                + expected
                                                + " actual="
                                                + actual
                                                + details;
                                    } finally {
                                        deleteTree(slot);
                                    }
                                }));
            }
            List<String> failures = new ArrayList<>();
            for (int i = 0; i < results.size(); i++) {
                try {
                    String failure = results.get(i).get(180, TimeUnit.SECONDS);
                    if (failure != null) failures.add(failure);
                } catch (Exception e) {
                    failures.add("operation " + i + ": " + e);
                }
            }
            assertThat(failures).as("non-deterministic results, exceptions or deadlocks").isEmpty();
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(10, TimeUnit.SECONDS);
            deleteTree(work);
        }
    }

    @Test
    void twoSequentialDefaultCondensesMustProduceSameAllocationStacks() throws Exception {
        Path first = Files.createDirectory(root.resolve("sequential-first"));
        Path second = Files.createDirectory(root.resolve("sequential-second"));
        try {
            // The input JFR itself is stable across reads; only its DEFAULT conversion is
            // nondeterministic.
            assertThat(fingerprintEvents(sources.get("g1")))
                    .isEqualTo(fingerprintEvents(sources.get("g1")));
            List<String> expected = condenseEvents(sources.get("g1"), Configuration.DEFAULT, first);
            List<String> actual = condenseEvents(sources.get("g1"), Configuration.DEFAULT, second);
            assertThat(Fingerprint.of(new ArrayList<>(actual)))
                    .as(
                            "two DEFAULT condenses without concurrency: %s",
                            firstDifference(expected, actual))
                    .isEqualTo(Fingerprint.of(new ArrayList<>(expected)));
        } finally {
            deleteTree(first);
            deleteTree(second);
        }
    }

    @Test
    void fiveHundredSequentialInflationsFitIn192MegabytesWithoutHeapGrowth() throws Exception {
        Path work = Files.createDirectory(root.resolve("small-heap-child"));
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Path logFile = work.resolve("child.log");
        Process process =
                new ProcessBuilder(
                                java,
                                "-Xms32m",
                                "-Xmx192m",
                                "-cp",
                                System.getProperty("java.class.path"),
                                SequentialInflationChild.class.getName(),
                                whole.get(key("zgc", Configuration.LOSSLESS)).toString(),
                                work.toString(),
                                "500")
                        .redirectErrorStream(true)
                        .redirectOutput(logFile.toFile())
                        .start();
        String log;
        try {
            boolean finished = process.waitFor(300, TimeUnit.SECONDS);
            if (!finished) process.destroyForcibly();
            log = Files.exists(logFile) ? Files.readString(logFile) : "";
            assertThat(finished)
                    .as("500-inflate child timed out; possible deadlock: %s", tail(log))
                    .isTrue();
            log.lines().filter(line -> line.startsWith("HEAP_RESULT")).forEach(System.out::println);
            assertThat(process.exitValue())
                    .as("small-heap sequential inflation result: %s", tail(log))
                    .isZero();
        } finally {
            if (process.isAlive()) process.destroyForcibly();
            deleteTree(work);
        }
    }

    private static String tail(String text) {
        String[] lines = text.split("\\R");
        return String.join(
                "\n", Arrays.asList(lines).subList(Math.max(0, lines.length - 12), lines.length));
    }

    private static void record(String gc, Path output) throws Exception {
        String option = gc.equals("zgc") ? "-XX:+UseZGC" : "-XX:+UseG1GC";
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Path logFile = output.resolveSibling(output.getFileName() + ".log");
        Process process =
                new ProcessBuilder(
                                java,
                                "-Xms32m",
                                "-Xmx192m",
                                option,
                                "-cp",
                                System.getProperty("java.class.path"),
                                RecordingChild.class.getName(),
                                gc,
                                output.toString())
                        .redirectErrorStream(true)
                        .redirectOutput(logFile.toFile())
                        .start();
        boolean finished = process.waitFor(60, TimeUnit.SECONDS);
        if (!finished) process.destroyForcibly();
        String log = Files.exists(logFile) ? Files.readString(logFile) : "";
        assertThat(finished).as("recording child timed out: %s", tail(log)).isTrue();
        assertThat(process.exitValue()).as("recording child: %s", tail(log)).isZero();
        Files.deleteIfExists(logFile);
    }

    private static String key(String source, Configuration tier) {
        return source + "-" + tier.name();
    }

    private static List<Path> splitIntoSegments(String source, Configuration tier)
            throws Exception {
        List<Instant> ends = new ArrayList<>();
        try (var rf = new RecordingFile(sources.get(source))) {
            while (rf.hasMoreEvents()) ends.add(rf.readEvent().getEndTime());
        }
        ends.sort(Comparator.naturalOrder());
        Instant start = ends.get(0).minusNanos(1);
        Instant middle = ends.get(ends.size() / 2);
        Instant end = ends.get(ends.size() - 1).plusNanos(1);
        List<Path> result = new ArrayList<>();
        String key = key(source, tier);
        for (int part = 0; part < 2; part++) {
            Instant from = part == 0 ? start : middle;
            Instant to = part == 0 ? middle : end;
            Path path = root.resolve(key + "-part" + part + ".cjfr");
            Instant lo = from, hi = to;
            condense(
                    sources.get(source),
                    path,
                    tier,
                    e -> !e.getEndTime().isBefore(lo) && e.getEndTime().isBefore(hi));
            result.add(path);
        }
        return result;
    }

    private static List<String> condenseEvents(Path source, Configuration tier, Path slot)
            throws Exception {
        Path cjfr = slot.resolve("new.cjfr");
        condense(source, cjfr, tier, e -> true);
        Path jfr = slot.resolve("inflated.jfr");
        inflate(cjfr, jfr);
        return fingerprintEvents(jfr);
    }

    private static String firstDifference(List<String> expected, List<String> actual) {
        Map<String, Integer> left = new TreeMap<>(), right = new TreeMap<>();
        expected.forEach(e -> left.merge(e, 1, Integer::sum));
        actual.forEach(e -> right.merge(e, 1, Integer::sum));
        for (var entry : left.entrySet()) {
            int count = right.getOrDefault(entry.getKey(), 0);
            if (count > 0) {
                entry.setValue(entry.getValue() - count);
                right.compute(entry.getKey(), (k, n) -> n == null || n <= count ? null : n - count);
            }
        }
        String a =
                left.entrySet().stream()
                        .filter(e -> e.getValue() > 0)
                        .map(Map.Entry::getKey)
                        .findFirst()
                        .orElse("-");
        String b =
                right.entrySet().stream()
                        .filter(e -> e.getValue() > 0)
                        .map(Map.Entry::getKey)
                        .findFirst()
                        .orElse("-");
        return "expected-only=" + abbreviate(a) + " actual-only=" + abbreviate(b);
    }

    private static String abbreviate(String text) {
        return text.length() <= 1200 ? text : text.substring(0, 1200) + "…";
    }

    private static Fingerprint inflateFingerprint(Path cjfr) throws Exception {
        Path slot = Files.createDirectory(root.resolve("reference-inflate-" + cjfr.getFileName()));
        try {
            return inflateFingerprint(cjfr, slot);
        } finally {
            deleteTree(slot);
        }
    }

    private static Fingerprint inflateFingerprint(Path cjfr, Path slot) throws Exception {
        Path jfr = slot.resolve("inflated.jfr");
        inflate(cjfr, jfr);
        return fingerprint(jfr);
    }

    private static Fingerprint combineFingerprint(List<Path> inputs) throws Exception {
        Path slot =
                Files.createDirectory(
                        root.resolve("reference-combine-" + inputs.get(0).getFileName()));
        try {
            return combineFingerprint(inputs, slot);
        } finally {
            deleteTree(slot);
        }
    }

    private static Fingerprint combineFingerprint(List<Path> inputs, Path slot) throws Exception {
        Path jfr = slot.resolve("combined.jfr");
        try (CombiningJFRReader reader = CombiningJFRReader.fromPaths(inputs)) {
            WritingJFRReader.toJFRFile(reader, jfr);
        }
        return fingerprint(jfr);
    }

    private static Fingerprint directFingerprint(Path cjfr) throws Exception {
        List<String> events = new ArrayList<>();
        var options =
                BasicJFRReader.Options.DEFAULT
                        .withReconstituteOnlyEventTypes(DIRECT_TYPES)
                        .withSkipRecursiveCompletion(true);
        try (var in =
                new CondensedInputStream(
                        new BufferedInputStream(Files.newInputStream(cjfr), 1 << 16))) {
            BasicJFRReader reader = new BasicJFRReader(in, options);
            ReadStruct event;
            while ((event = reader.readNextEvent()) != null) {
                if (!DIRECT_TYPES.contains(event.getType().getName())) continue;
                event.ensureRecursivelyComplete();
                Map<String, String> fields = new TreeMap<>();
                flatRead(event, "", 0, fields);
                events.add(event.getType().getName() + fields);
            }
        }
        return Fingerprint.of(events);
    }

    private static void flatRead(Object value, String path, int depth, Map<String, String> out) {
        if (value == null) {
            out.put(path, "null");
            return;
        }
        if (value instanceof ReadStruct struct) {
            if (depth > 16) {
                out.put(path, "…");
                return;
            }
            out.put(path + ".<type>", struct.getType().getName());
            for (var field : struct.entrySet())
                flatRead(field.getValue(), path + "." + field.getKey(), depth + 1, out);
            return;
        }
        if (value instanceof List<?> list) {
            out.put(path + ".#", Integer.toString(list.size()));
            for (int i = 0; i < list.size(); i++)
                flatRead(list.get(i), path + "[" + i + "]", depth + 1, out);
            return;
        }
        if (value instanceof Object[] array) {
            flatRead(Arrays.asList(array), path, depth, out);
            return;
        }
        if (value instanceof Double d) {
            out.put(path, Long.toHexString(Double.doubleToRawLongBits(d)));
            return;
        }
        if (value instanceof Float f) {
            out.put(path, Integer.toHexString(Float.floatToRawIntBits(f)));
            return;
        }
        out.put(path, value.toString());
    }

    private static Fingerprint fingerprint(Path file) throws Exception {
        return Fingerprint.of(fingerprintEvents(file));
    }

    private static List<String> fingerprintEvents(Path file) throws Exception {
        List<String> result = new ArrayList<>();
        try (var rf = new RecordingFile(file)) {
            while (rf.hasMoreEvents()) {
                RecordedEvent event = rf.readEvent();
                Map<String, String> fields = new TreeMap<>();
                flat(event, "", 0, fields);
                result.add(
                        event.getEventType().getName()
                                + "|"
                                + event.getStartTime()
                                + "|"
                                + event.getDuration()
                                + fields);
            }
        }
        result.sort(String::compareTo);
        return result;
    }

    /** Copy of the established differential harness's field-level normalization. */
    private static void flat(Object value, String path, int depth, Map<String, String> out) {
        if (value == null) {
            out.put(path, "null");
            return;
        }
        if (value instanceof RecordedObject object) {
            if (depth > 20) {
                out.put(path, "…");
                return;
            }
            for (var field : object.getFields()) {
                if (path.isEmpty()
                        && object instanceof RecordedEvent event
                        && event.getEventType().getName().equals("jdk.ActiveSetting")
                        && field.getName().equals("id")) continue;
                boolean timestamp =
                        "jdk.jfr.Timestamp".equals(field.getContentType())
                                || field.getAnnotationElements().stream()
                                        .anyMatch(a -> a.getTypeName().equals("jdk.jfr.Timestamp"));
                boolean timespan =
                        "jdk.jfr.Timespan".equals(field.getContentType())
                                || field.getAnnotationElements().stream()
                                        .anyMatch(a -> a.getTypeName().equals("jdk.jfr.Timespan"));
                if (timestamp && object.getValue(field.getName()) instanceof Number) {
                    flat(
                            object.getInstant(field.getName()),
                            path + "." + field.getName(),
                            depth + 1,
                            out);
                    continue;
                }
                if (timespan && object.getValue(field.getName()) instanceof Number) {
                    flat(
                            object.getDuration(field.getName()),
                            path + "." + field.getName(),
                            depth + 1,
                            out);
                    continue;
                }
                flat(
                        object.getValue(field.getName()),
                        path + "." + field.getName(),
                        depth + 1,
                        out);
            }
            return;
        }
        if (value instanceof List<?> list) {
            out.put(path + ".#", Integer.toString(list.size()));
            for (int i = 0; i < list.size(); i++)
                flat(list.get(i), path + "[" + i + "]", depth + 1, out);
            return;
        }
        if (value instanceof Object[] array) {
            flat(Arrays.asList(array), path, depth, out);
            return;
        }
        if (value instanceof Double d) {
            out.put(path, Long.toHexString(Double.doubleToRawLongBits(d)));
            return;
        }
        if (value instanceof Float f) {
            out.put(path, Integer.toHexString(Float.floatToRawIntBits(f)));
            return;
        }
        out.put(path, value.toString());
    }

    record Fingerprint(int count, String sha256) {
        static Fingerprint of(List<String> events) throws Exception {
            events.sort(String::compareTo);
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String event : events) {
                digest.update(event.getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
            }
            return new Fingerprint(events.size(), HexFormat.of().formatHex(digest.digest()));
        }
    }

    private static void condense(
            Path source,
            Path cjfr,
            Configuration configuration,
            java.util.function.Predicate<jdk.jfr.consumer.RecordedEvent> keep)
            throws IOException {
        try (OutputStream os = Files.newOutputStream(cjfr);
                var out =
                        new CondensedOutputStream(
                                os,
                                new StartMessage(
                                        Constants.FORMAT_VERSION,
                                        "jfr-companion",
                                        "0.1",
                                        configuration.name(),
                                        Compression.DEFAULT));
                var rf = new RecordingFile(source)) {
            BasicJFRWriter writer = new BasicJFRWriter(out, configuration);
            writer.setInlineStructTypes(BasicJFRWriter.readChunkInlineStructTypes(source));
            writer.setGmtOffsetMillis(BasicJFRWriter.readChunkGmtOffsetMillis(source));
            writer.writeConfigurationAndUniverseIfNeeded(
                    BasicJFRWriter.readChunkStartTimeNanos(source));
            writer.registerEventTypes(rf.readEventTypes());
            while (rf.hasMoreEvents()) {
                RecordedEvent event = rf.readEvent();
                if (keep.test(event)) writer.processEvent(event);
            }
            writer.close();
        }
    }

    private static void inflate(Path cjfr, Path output) throws IOException {
        try (var in =
                new CondensedInputStream(
                        new BufferedInputStream(Files.newInputStream(cjfr), 1 << 16))) {
            WritingJFRReader.toJFRFile(new BasicJFRReader(in), output);
        }
    }

    private static void deleteTree(Path directory) throws IOException {
        if (!Files.exists(directory)) return;
        try (Stream<Path> paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList())
                Files.deleteIfExists(path);
        }
    }
}

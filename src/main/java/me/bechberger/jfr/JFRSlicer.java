package me.bechberger.jfr;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;
import me.bechberger.JFRReader;
import me.bechberger.condensed.CondensedInputStream;
import me.bechberger.condensed.Message.StartMessage;
import me.bechberger.condensed.ReadStruct;
import me.bechberger.condensed.stats.NoopStatistic;
import me.bechberger.jfr.cli.EventFilter.EventFilterInstance;
import org.jetbrains.annotations.Nullable;

/**
 * Cuts an exact time range out of several JFR and condensed JFR files and writes it as one JFR
 * file.
 *
 * <p>Semantics of {@link #slice(List, Instant, Instant, Path)}:
 *
 * <ul>
 *   <li>The inputs can be any mix of {@code .jfr} and {@code .cjfr} files (and folders or zips of
 *       them); they are merged with {@link CombiningJFRReader} (including its rule that drops a
 *       file with the same start time, configuration and first event as an earlier one).
 *   <li>The output is a single JFR chunk that covers the intersection of {@code [from, to)} with
 *       the time span of the inputs (earliest event start to latest event end over all events of
 *       all inputs, also those outside the range), so an open-ended request such as {@code
 *       Instant.EPOCH} to a far future yields a chunk of the data's length, not an absurd one. If
 *       the intersection is empty, the chunk is empty (zero duration, at the data's span edge).
 *   <li>An event is kept if it overlaps {@code [from, to)}: {@code end >= from && start < to}, with
 *       {@code end = start + duration} (an event without a duration is an instant). Events without
 *       a start time are kept.
 *   <li>Context events describe the recording or the JVM rather than activity (see {@link
 *       #isContextEventType(String, Set)}). For every context event type and every input, the
 *       latest batch before {@code from} is kept even though it lies outside the range: the events
 *       of the type that end before {@code from} and start at most {@link #CONTEXT_BATCH_WINDOW}
 *       before the latest of them (JFR emits such events in one go at a chunk boundary). All kept
 *       context events are then deduplicated by content (all fields but the start time, duration,
 *       thread and stack trace), so each configuration value appears once.
 *   <li>Events are ordered by start time, context events from before the range first. Only {@code
 *       jdk.ActiveSetting} and {@code jdk.RecordingSetting} come at the end, as in every inflate
 *       (their type references are resolved after all event types are known).
 *   <li>A range without events yields a valid JFR file without events (except context events).
 * </ul>
 *
 * <p>The events of the slice are held in memory to sort them, so this is meant for slices, not for
 * inflating whole long recordings.
 */
@JMCDependent
public final class JFRSlicer {

    /**
     * Event types treated as context events in addition to those whose {@code period} setting (from
     * {@code jdk.ActiveSetting}) is {@code beginChunk}, {@code endChunk} or {@code everyChunk}:
     * these are emitted once per chunk with the default settings or describe the recording itself.
     */
    public static final Set<String> CONTEXT_EVENT_TYPES =
            Set.of(
                    "jdk.ActiveSetting",
                    "jdk.ActiveRecording",
                    "jdk.RecordingSetting",
                    "jdk.JVMInformation",
                    "jdk.OSInformation",
                    "jdk.CPUInformation",
                    "jdk.VirtualizationInformation",
                    "jdk.ContainerConfiguration",
                    "jdk.CPUTimeStampCounter",
                    "jdk.PhysicalMemory",
                    "jdk.InitialSystemProperty",
                    "jdk.InitialEnvironmentVariable",
                    "jdk.NativeLibrary",
                    "jdk.SystemProcess",
                    "jdk.ModuleRequire",
                    "jdk.ModuleExport",
                    "jdk.GCConfiguration",
                    "jdk.GCHeapConfiguration",
                    "jdk.YoungGenerationConfiguration",
                    "jdk.GCSurvivorConfiguration",
                    "jdk.GCTLABConfiguration",
                    "jdk.CompilerConfiguration",
                    "jdk.CodeCacheConfiguration",
                    "jdk.ShenandoahHeapRegionInformation",
                    "jdk.G1HeapRegionInformation",
                    "jdk.IntFlag",
                    "jdk.UnsignedIntFlag",
                    "jdk.LongFlag",
                    "jdk.UnsignedLongFlag",
                    "jdk.DoubleFlag",
                    "jdk.BooleanFlag",
                    "jdk.StringFlag");

    /** Values of the {@code period} setting that mark an event type as a context event type. */
    public static final Set<String> CHUNK_PERIODS = Set.of("beginChunk", "endChunk", "everyChunk");

    /** Maximum spread of the start times of the context events emitted at one chunk boundary. */
    public static final Duration CONTEXT_BATCH_WINDOW = Duration.ofSeconds(1);

    /** Fields ignored when comparing context events */
    private static final Set<String> NON_CONTENT_FIELDS =
            Set.of("startTime", "duration", "endTime", "eventThread", "stackTrace");

    private JFRSlicer() {}

    /**
     * Writes the events of {@code inputs} that overlap {@code [from, to)}, plus the context events
     * as of {@code from}, to {@code output} as one JFR file. See the class documentation for the
     * exact semantics.
     *
     * @throws IllegalArgumentException if {@code from} is not before {@code to}, or no input file
     *     is found
     */
    public static void slice(List<Path> inputs, Instant from, Instant to, Path output) {
        slice(inputs, from, to, output, true);
    }

    /**
     * As {@link #slice(List, Instant, Instant, Path)}, {@code reconstitute = false} keeps combined
     * events as they are instead of expanding them into the original events.
     */
    public static void slice(
            List<Path> inputs, Instant from, Instant to, Path output, boolean reconstitute) {
        slice(inputs, from, to, output, reconstitute, null);
    }

    /**
     * As {@link #slice(List, Instant, Instant, Path, boolean)}, {@code onTruncated} is called for
     * each input file that is truncated or corrupt: the slice then only holds the events read from
     * it before the damage. Use it to log and skip damaged segments.
     */
    public static void slice(
            List<Path> inputs,
            Instant from,
            Instant to,
            Path output,
            boolean reconstitute,
            @Nullable Consumer<CombiningJFRReader.TruncatedInput> onTruncated) {
        Objects.requireNonNull(output, "output");
        var reader = reader(inputs, from, to, reconstitute, onTruncated);
        WritingJFRReader.toJFRFile(reader, output);
    }

    /** A reader that returns the events of the slice, see {@link #slice} */
    public static JFRReader reader(
            List<Path> inputs, Instant from, Instant to, boolean reconstitute) {
        return reader(inputs, from, to, reconstitute, null);
    }

    /**
     * As {@link #reader(List, Instant, Instant, boolean)}, with the truncation callback of {@link
     * #slice(List, Instant, Instant, Path, boolean, Consumer)}. The inputs are read completely
     * before this returns, so the callback has been called for all damaged inputs by then.
     */
    public static JFRReader reader(
            List<Path> inputs,
            Instant from,
            Instant to,
            boolean reconstitute,
            @Nullable Consumer<CombiningJFRReader.TruncatedInput> onTruncated) {
        Objects.requireNonNull(inputs, "inputs");
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
        if (!from.isBefore(to)) {
            throw new IllegalArgumentException(
                    "The start of the slice " + from + " must be before its end " + to);
        }
        if (inputs.isEmpty()) {
            throw new IllegalArgumentException("No input files given");
        }
        var combined =
                CombiningJFRReader.fromPaths(
                        inputs, (EventFilterInstance) null, reconstitute, new NoopStatistic());
        if (onTruncated != null) {
            combined.setTruncationListener(onTruncated);
        }
        long[] span = {Long.MAX_VALUE, Long.MIN_VALUE};
        var events = collect(combined, from, to, span);
        Instant start = from;
        Instant end = to;
        if (span[0] <= span[1]) {
            long lo = Math.min(Math.max(nanos(from), span[0]), span[1]);
            long hi = Math.max(Math.min(nanos(to), span[1]), lo);
            start = Instant.ofEpochSecond(0, lo);
            end = Instant.ofEpochSecond(0, hi);
        }
        return new SliceReader(combined, events, start, end);
    }

    /** Is the event type a context event type, given the types with a chunk period setting */
    public static boolean isContextEventType(String type, Set<String> chunkPeriodTypes) {
        return CONTEXT_EVENT_TYPES.contains(type) || chunkPeriodTypes.contains(type);
    }

    private record Event(ReadStruct struct, CondensedInputStream source, long start, int index) {}

    /** The context event candidates of one type in one input: the latest batch before the range */
    private static final class Batch {
        private final List<Event> events = new ArrayList<>();
        private long latest = Long.MIN_VALUE;

        void add(Event event) {
            if (!events.isEmpty() && event.start() < latest - CONTEXT_BATCH_WINDOW.toNanos()) {
                return;
            }
            events.add(event);
            if (event.start() > latest) {
                latest = event.start();
                if (events.size() > 1024) {
                    prune();
                }
            }
        }

        List<Event> prune() {
            long min = latest - CONTEXT_BATCH_WINDOW.toNanos();
            events.removeIf(e -> e.start() < min);
            return events;
        }
    }

    /** {@code span} receives the earliest start and latest end of all events in the inputs */
    private static List<Event> collect(
            CombiningJFRReader reader, Instant from, Instant to, long[] span) {
        long fromNanos = nanos(from);
        long toNanos = nanos(to);
        List<Event> inRange = new ArrayList<>();
        // per input and event type
        Map<CondensedInputStream, Map<String, Batch>> before = new IdentityHashMap<>();
        Set<String> chunkPeriodTypes = new HashSet<>();
        int index = 0;
        ReadStruct struct;
        while ((struct = reader.readNextEvent()) != null) {
            struct.ensureRecursivelyComplete();
            var source = reader.getInputStream();
            String type = struct.getType().getName();
            if (BasicJFRWriter.EVENTS_WITH_TYPE_ID_FIELD.contains(type)
                    && "period".equals(struct.get("name"))
                    && CHUNK_PERIODS.contains(String.valueOf(struct.get("value")))
                    && struct.get("id") != null) {
                chunkPeriodTypes.add(String.valueOf(struct.get("id")));
            }
            Instant start = struct.hasField("startTime") ? struct.getInstant("startTime") : null;
            if (start == null) {
                inRange.add(new Event(struct, source, Long.MIN_VALUE, index++));
                continue;
            }
            long startNanos = nanos(start);
            long endNanos = startNanos + durationNanos(struct);
            span[0] = Math.min(span[0], startNanos);
            span[1] = Math.max(span[1], endNanos);
            if (startNanos >= toNanos) {
                continue;
            }
            var event = new Event(struct, source, startNanos, index++);
            if (endNanos >= fromNanos) {
                inRange.add(event);
            } else {
                before.computeIfAbsent(source, s -> new HashMap<>())
                        .computeIfAbsent(type, t -> new Batch())
                        .add(event);
            }
        }
        List<Event> result = new ArrayList<>();
        for (var perType : before.values()) {
            perType.forEach(
                    (type, batch) -> {
                        if (isContextEventType(type, chunkPeriodTypes)) {
                            result.addAll(batch.prune());
                        }
                    });
        }
        result.addAll(inRange);
        result.sort(Comparator.comparingLong(Event::start).thenComparingInt(Event::index));
        Set<String> seenContext = new HashSet<>();
        result.removeIf(
                e ->
                        isContextEventType(e.struct().getType().getName(), chunkPeriodTypes)
                                && !seenContext.add(contentKey(e.struct())));
        return result;
    }

    private static String contentKey(ReadStruct struct) {
        var content = new TreeMap<String, String>();
        for (var entry : struct.entrySet()) {
            if (!NON_CONTENT_FIELDS.contains(entry.getKey())) {
                content.put(entry.getKey(), String.valueOf(entry.getValue()));
            }
        }
        return struct.getType().getName() + content;
    }

    private static long durationNanos(ReadStruct struct) {
        if (!struct.hasField("duration")) {
            return 0;
        }
        Object duration = struct.get("duration");
        if (duration instanceof Duration d) {
            return Math.max(0, d.toNanos());
        }
        if (duration instanceof Long l) {
            return Math.max(0, l);
        }
        return 0;
    }

    private static long nanos(Instant instant) {
        try {
            return Math.addExact(
                    Math.multiplyExact(instant.getEpochSecond(), 1_000_000_000L),
                    instant.getNano());
        } catch (ArithmeticException e) {
            return instant.getEpochSecond() < 0 ? Long.MIN_VALUE : Long.MAX_VALUE;
        }
    }

    /** Returns the collected events, with the slice as its time range */
    private static final class SliceReader implements JFRReader {
        private final CombiningJFRReader combined;
        private final Iterator<Event> events;
        private final Instant from;
        private final Instant to;
        private @Nullable CondensedInputStream current;

        SliceReader(CombiningJFRReader combined, List<Event> events, Instant from, Instant to) {
            this.combined = combined;
            this.events = events.iterator();
            this.from = from;
            this.to = to;
        }

        @Override
        public @Nullable ReadStruct readNextEvent() {
            if (!events.hasNext()) {
                return null;
            }
            var event = events.next();
            current = event.source();
            return event.struct();
        }

        @Override
        public StartMessage getStartMessage() {
            return combined.getStartMessage();
        }

        @Override
        public Instant getStartTime() {
            return from;
        }

        @Override
        public Instant getEndTime() {
            return to;
        }

        @Override
        public long getGmtOffsetMillis() {
            return combined.getGmtOffsetMillis();
        }

        /** The stream of the last returned event, it knows the event's types */
        @Override
        public CondensedInputStream getInputStream() {
            return current != null ? current : combined.getInputStream();
        }
    }
}

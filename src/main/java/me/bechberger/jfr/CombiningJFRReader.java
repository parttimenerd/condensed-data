package me.bechberger.jfr;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import me.bechberger.JFRReader;
import me.bechberger.condensed.Compression;
import me.bechberger.condensed.CondensedInputStream;
import me.bechberger.condensed.Message.StartMessage;
import me.bechberger.condensed.RIOException;
import me.bechberger.condensed.ReadStruct;
import me.bechberger.condensed.stats.NoopStatistic;
import me.bechberger.condensed.stats.Statistic;
import me.bechberger.jfr.cli.CLIUtils;
import me.bechberger.jfr.cli.EventFilter;
import me.bechberger.jfr.cli.EventFilter.EventFilterInstance;
import org.jetbrains.annotations.Nullable;

/**
 * Combines non-overlapping condensed JFR files.
 *
 * <p>Each input file is closed when all its events are read; {@link #close()} closes the files of a
 * reader that is not read to the end.
 */
public class CombiningJFRReader implements JFRReader, AutoCloseable {

    private record ReaderAndReadEvents(
            BasicJFRReader reader,
            StartMessage startMessage,
            List<ReadStruct> alreadyReadEvents,
            byte @Nullable [] condensedBytes) {
        ReaderAndReadEvents(
                BasicJFRReader reader,
                StartMessage startMessage,
                List<ReadStruct> alreadyReadEvents) {
            this(reader, startMessage, alreadyReadEvents, null);
        }
    }

    private final List<ReaderAndReadEvents> readers;
    private final EventFilterInstance filter;
    private final StartMessage startMessage;
    private int currentReaderIndex = 0;
    private ReaderAndReadEvents currentReader;
    private int currentEventIndex = 0;
    private final List<TruncatedInput> truncatedInputs = new ArrayList<>();
    private @Nullable java.util.function.Consumer<TruncatedInput> truncationListener =
            THREAD_DEFAULT_LISTENER.get();

    private static final ThreadLocal<java.util.function.Consumer<TruncatedInput>>
            THREAD_DEFAULT_LISTENER = new ThreadLocal<>();

    /**
     * Sets the truncation listener that readers created by the current thread start with, used by
     * the CLI to warn about damaged inputs in every command.
     *
     * @return the previous default
     */
    public static @Nullable java.util.function.Consumer<TruncatedInput>
            setThreadDefaultTruncationListener(
                    @Nullable java.util.function.Consumer<TruncatedInput> listener) {
        var previous = THREAD_DEFAULT_LISTENER.get();
        if (listener == null) {
            THREAD_DEFAULT_LISTENER.remove();
        } else {
            THREAD_DEFAULT_LISTENER.set(listener);
        }
        return previous;
    }

    /**
     * An input file that ended early or contained damaged data: its events up to that point were
     * returned, the rest is lost.
     *
     * @param file the file name as given (the path, or the path of the {@code .jfr} it was
     *     condensed from)
     * @param eventsRead number of events returned from the file
     * @param corrupt the data is damaged (checksum mismatch, undecodable), not just cut off
     * @param message what went wrong, including the byte offset in the decompressed stream
     */
    public record TruncatedInput(String file, long eventsRead, boolean corrupt, String message) {
        /** One-line warning text for logs and the CLI */
        public String describe() {
            return "file "
                    + file
                    + " is "
                    + (corrupt ? "corrupt" : "truncated")
                    + ": only "
                    + eventsRead
                    + " events could be read ("
                    + message
                    + ")";
        }
    }

    /**
     * The input files found to be truncated or corrupt so far. A file is added when its end is
     * reached, so check after reading all events. Their events up to the damage were returned.
     */
    public List<TruncatedInput> getTruncatedInputs() {
        return List.copyOf(truncatedInputs);
    }

    /**
     * Called once per input file, as soon as its truncation or corruption is found while reading.
     * Use to log and skip damaged segments.
     */
    public CombiningJFRReader setTruncationListener(
            @Nullable java.util.function.Consumer<TruncatedInput> listener) {
        this.truncationListener = listener;
        return this;
    }

    private void checkTruncation(ReaderAndReadEvents r) {
        var reader = r.reader();
        if (!reader.isTruncated()) {
            return;
        }
        var in = reader.getInputStream();
        var info =
                new TruncatedInput(
                        in.getSource() == null ? "<stream>" : in.getSource(),
                        reader.getEventsRead(),
                        reader.isCorrupt(),
                        reader.getTruncationCause() == null
                                ? "unknown"
                                : reader.getTruncationCause().getMessage()
                                        + " at byte "
                                        + in.getPosition());
        truncatedInputs.add(info);
        if (truncationListener != null) {
            truncationListener.accept(info);
        }
    }

    private CombiningJFRReader(
            List<ReaderAndReadEvents> orderedReaders, EventFilterInstance filter) {
        this.readers = orderedReaders;
        this.filter = filter;
        if (orderedReaders.isEmpty()) {
            throw new IllegalArgumentException("No cjfr files given");
        }
        this.startMessage = createCombinedStartMessage(orderedReaders);
    }

    public static CombiningJFRReader fromPaths(List<Path> paths) {
        return fromPaths(paths, (EventFilterInstance) null, true, new NoopStatistic());
    }

    /**
     * Creates a reader for the {@code .cjfr} files in the given paths. This works with nested
     * folders and zip files.
     *
     * <p>Reads the events in two phases if needed for the filtering
     */
    public static <C> CombiningJFRReader fromPaths(
            List<Path> paths,
            @Nullable EventFilter<C> filter,
            boolean reconstitute,
            Statistic statistics) {
        return fromPaths(paths, filter, reconstitute, false, statistics);
    }

    public static <C> CombiningJFRReader fromPaths(
            List<Path> paths,
            @Nullable EventFilter<C> filter,
            boolean reconstitute,
            boolean skipRecursiveCompletion,
            Statistic statistics) {
        if (filter == null) {
            return fromPaths(
                    paths,
                    (EventFilterInstance) null,
                    reconstitute,
                    skipRecursiveCompletion,
                    statistics);
        }
        C context = filter.createContext();
        if (filter.isInformationGathering()) {
            var reader =
                    fromPaths(
                            paths,
                            filter.createAnalyzeFilter(context),
                            reconstitute,
                            false,
                            statistics);
            reader.setTruncationListener(null); // the real pass reports
            while (reader.readNextEvent() != null)
                ;
        }
        return fromPaths(
                paths,
                filter.createTestFilter(context),
                reconstitute,
                skipRecursiveCompletion,
                statistics);
    }

    public static <C> CombiningJFRReader fromPaths(
            List<Path> paths, @Nullable EventFilter<C> filter, boolean reconstitute) {
        return fromPaths(paths, filter, reconstitute, new NoopStatistic());
    }

    /**
     * As the generic {@link #fromPaths(List, EventFilter, boolean, Statistic)}, but restricts
     * on-the-fly {@code .jfr} condensation to the given event types (see the {@link
     * EventFilterInstance}-typed overload for the rationale). A {@code null} set condenses all.
     */
    public static <C> CombiningJFRReader fromPaths(
            List<Path> paths,
            @Nullable EventFilter<C> filter,
            boolean reconstitute,
            Statistic statistics,
            @Nullable Set<String> onlyEventTypes) {
        return fromPaths(paths, filter, reconstitute, false, statistics, onlyEventTypes);
    }

    /**
     * As the generic {@link #fromPaths(List, EventFilter, boolean, Statistic, Set)}, but also lets
     * the caller request lazy materialization ({@code skipRecursiveCompletion}) — the read-back
     * does not eagerly decode the whole reference tree (stack traces, methods, classes) per event,
     * so a query that reads only a few fields never builds the objects it discards. See {@link
     * BasicJFRReader.Options}.
     */
    public static <C> CombiningJFRReader fromPaths(
            List<Path> paths,
            @Nullable EventFilter<C> filter,
            boolean reconstitute,
            boolean skipRecursiveCompletion,
            Statistic statistics,
            @Nullable Set<String> onlyEventTypes) {
        if (filter == null) {
            return fromPaths(
                    paths,
                    (EventFilterInstance) null,
                    reconstitute,
                    skipRecursiveCompletion,
                    statistics,
                    onlyEventTypes);
        }
        C context = filter.createContext();
        if (filter.isInformationGathering()) {
            var reader =
                    fromPaths(
                            paths,
                            filter.createAnalyzeFilter(context),
                            reconstitute,
                            false,
                            statistics,
                            onlyEventTypes);
            reader.setTruncationListener(null); // the real pass reports
            while (reader.readNextEvent() != null)
                ;
        }
        return fromPaths(
                paths,
                filter.createTestFilter(context),
                reconstitute,
                skipRecursiveCompletion,
                statistics,
                onlyEventTypes);
    }

    /**
     * Creates a reader for the {@code .cjfr} files in the given paths. This works with nested
     * folders and zip files.
     */
    public static CombiningJFRReader fromPaths(
            List<Path> paths,
            EventFilterInstance filter,
            boolean reconstitute,
            Statistic statistics) {
        return fromPaths(paths, filter, reconstitute, false, statistics);
    }

    public static CombiningJFRReader fromPaths(
            List<Path> paths,
            EventFilterInstance filter,
            boolean reconstitute,
            boolean skipRecursiveCompletion,
            Statistic statistics) {
        return fromPaths(paths, filter, reconstitute, skipRecursiveCompletion, statistics, null);
    }

    /**
     * As {@link #fromPaths(List, EventFilterInstance, boolean, boolean, Statistic)}, but when a
     * {@code .jfr} input is condensed on the fly, only events whose fully-qualified type is in
     * {@code onlyEventTypes} are condensed (a {@code null} set condenses everything). Callers that
     * already discard all other types after the read (e.g. named-view rendering, which knows its
     * required event types up front) pass the required set here so the ~millions of irrelevant
     * events in a large recording are never condensed — a large speedup with no output change.
     */
    public static CombiningJFRReader fromPaths(
            List<Path> paths,
            EventFilterInstance filter,
            boolean reconstitute,
            boolean skipRecursiveCompletion,
            Statistic statistics,
            @Nullable Set<String> onlyEventTypes) {
        return new CombiningJFRReader(
                orderedUniqueReaders(
                        paths.stream()
                                .flatMap(
                                        p ->
                                                readersForPath(
                                                        p,
                                                        reconstitute,
                                                        skipRecursiveCompletion,
                                                        statistics,
                                                        onlyEventTypes)
                                                        .stream())
                                .toList()),
                filter);
    }

    public static CombiningJFRReader fromPaths(
            List<Path> paths, EventFilterInstance filter, boolean reconstitute) {
        return fromPaths(paths, filter, reconstitute, new NoopStatistic());
    }

    private static List<ReaderAndReadEvents> orderedUniqueReaders(
            List<ReaderAndReadEvents> readers) {
        var sorted =
                readers.stream()
                        .sorted(
                                Comparator.comparingLong(
                                        a -> a.reader().getUniverse().getStartTimeNanos()))
                        .toList();
        // remove all readers that have the same start time and configuration, log a warning
        var seen = new HashSet<String>();
        var uniqueReaders = new ArrayList<ReaderAndReadEvents>();
        for (var reader : sorted) {
            reader.reader().readTillFirstEvent();
            // files condensed from parts of the same JFR chunk share start time and configuration
            // but hold different events: only a file that also starts with the same event is a
            // duplicate
            var key =
                    reader.reader().getUniverse().getStartTimeNanos()
                            + ":"
                            + reader.startMessage().generatorConfiguration()
                            + ":"
                            + (reader.alreadyReadEvents().isEmpty()
                                    ? ""
                                    : reader.alreadyReadEvents().get(0).toString());
            if (seen.add(key)) {
                uniqueReaders.add(reader);
            } else {
                System.err.println(
                        "Warning: Multiple files with the same start time, configuration and first"
                                + " event, only using the first one");
            }
        }
        return uniqueReaders;
    }

    private static List<ReaderAndReadEvents> readersForPath(
            Path path,
            boolean reconstitute,
            boolean skipRecursiveCompletion,
            Statistic statistics,
            @Nullable Set<String> onlyEventTypes) {
        if (Files.isDirectory(path)) {
            var files = path.toFile().listFiles();
            if (files == null) {
                return List.of();
            }
            return Arrays.stream(files)
                    .filter(f -> f.getName().endsWith(".cjfr") || f.getName().endsWith(".jfr"))
                    .map(
                            f ->
                                    readersForPath(
                                            f.toPath(),
                                            reconstitute,
                                            skipRecursiveCompletion,
                                            statistics,
                                            onlyEventTypes))
                    .flatMap(List::stream)
                    .toList();
        }
        if (Files.isRegularFile(path) && path.toString().endsWith(".cjfr")) {
            try {
                return List.of(
                        readerForInputStream(
                                path.toString(),
                                Files.newInputStream(path),
                                reconstitute,
                                skipRecursiveCompletion,
                                statistics,
                                onlyEventTypes));
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }
        if (Files.isRegularFile(path) && path.toString().endsWith(".jfr")) {
            return List.of(
                    readerForJFRFile(
                            path,
                            reconstitute,
                            skipRecursiveCompletion,
                            statistics,
                            onlyEventTypes));
        }
        // check if file is zip or tar.gz file
        if (isZip(path)) {
            return readersForZip(
                    path, reconstitute, skipRecursiveCompletion, statistics, onlyEventTypes);
        }
        return List.of();
    }

    private static ReaderAndReadEvents readerForInputStream(
            String source,
            InputStream is,
            boolean reconstitute,
            boolean skipRecursiveCompletion,
            Statistic statistics,
            @Nullable Set<String> onlyEventTypes) {
        var reader =
                new BasicJFRReader(
                        new CondensedInputStream(new java.io.BufferedInputStream(is, 65536))
                                .setSource(source),
                        BasicJFRReader.Options.DEFAULT
                                .withReconstitute(reconstitute)
                                .withSkipRecursiveCompletion(skipRecursiveCompletion)
                                .withReconstituteOnlyEventTypes(onlyEventTypes));
        reader.setStatistics(statistics);
        var alreadyReadEvents = new ArrayList<ReadStruct>();
        var event = reader.readNextEvent();
        if (event != null) {
            alreadyReadEvents.add(event);
        } else if (reader.getUniverse().getStartTimeNanos() == -1) {
            // No events and no valid universe metadata — file is truncated or corrupt
            throw new RIOException(
                    "File appears to be truncated or corrupt: "
                            + "no events or valid metadata found in "
                            + source);
        }
        var startMessage = reader.getStartMessage();
        return new ReaderAndReadEvents(reader, startMessage, alreadyReadEvents);
    }

    /**
     * Configuration for on-the-fly condensation of JFR files. All combiners and dedup are disabled
     * so that (a) events are not incorrectly dropped as duplicates due to lossy field coercion
     * (e.g. BFloat16), (b) the general-purpose combiner cannot crash on unfamiliar event layouts,
     * and (c) view/inflate of raw .jfr files shows unmodified event structure.
     */
    private static final Configuration ON_THE_FLY_CONFIG =
            Configuration.LOSSLESS
                    .withName("on-the-fly")
                    .withIgnoreUnnecessaryEvents(false)
                    .withCombineEventsWithoutDataLoss(false)
                    .withCombinePLABPromotionEvents(false)
                    .withCombineG1HeapRegionTypeChangeEvents(false)
                    .withCombineThreadParkLossless(false);

    /** Condense a .jfr file on-the-fly and return a reader for the condensed data */
    private static ReaderAndReadEvents readerForJFRFile(
            Path jfrPath,
            boolean reconstitute,
            boolean skipRecursiveCompletion,
            Statistic statistics,
            @Nullable Set<String> onlyEventTypes) {
        try {
            var baos = new java.io.ByteArrayOutputStream();
            try (var out =
                    new me.bechberger.condensed.CondensedOutputStream(
                            baos,
                            new me.bechberger.condensed.Message.StartMessage(
                                    me.bechberger.jfr.cli.Constants.FORMAT_VERSION,
                                    "condensed jfr cli",
                                    me.bechberger.jfr.cli.Constants.VERSION,
                                    ON_THE_FLY_CONFIG.name(),
                                    Compression.DEFAULT))) {
                var writer = new BasicJFRWriter(out, ON_THE_FLY_CONFIG);
                writer.setInlineStructTypes(BasicJFRWriter.readChunkInlineStructTypes(jfrPath));
                try {
                    writer.setGmtOffsetMillis(
                            me.bechberger.jfr.BasicJFRWriter.readChunkGmtOffsetMillis(jfrPath));
                    writer.writeConfigurationAndUniverseIfNeeded(
                            me.bechberger.jfr.BasicJFRWriter.readChunkStartTimeNanos(jfrPath));
                } catch (Exception ignored) {
                    // fall back to first-event start time
                }
                try (var recording = new jdk.jfr.consumer.RecordingFile(jfrPath)) {
                    writer.registerEventTypes(recording.readEventTypes());
                    while (recording.hasMoreEvents()) {
                        var event = recording.readEvent();
                        // When the caller only needs specific event types (named views know their
                        // required types up front), skip condensing everything else. Each event
                        // carries its own resolved struct values, so dropping an unwanted type
                        // cannot corrupt a wanted one — this is a pure ingestion filter.
                        if (onlyEventTypes != null
                                && !onlyEventTypes.contains(event.getEventType().getName())) {
                            continue;
                        }
                        writer.processEvent(event);
                    }
                }
                writer.close();
            }
            byte[] condensedBytes = baos.toByteArray();
            var result =
                    readerForInputStream(
                            jfrPath.toString(),
                            new java.io.ByteArrayInputStream(condensedBytes),
                            reconstitute,
                            skipRecursiveCompletion,
                            statistics,
                            onlyEventTypes);
            return new ReaderAndReadEvents(
                    result.reader(),
                    result.startMessage(),
                    result.alreadyReadEvents(),
                    condensedBytes);
        } catch (IOException e) {
            throw new RuntimeException("Failed to condense JFR file: " + jfrPath, e);
        }
    }

    private static List<ReaderAndReadEvents> readersForZip(
            Path path,
            boolean reconstitute,
            boolean skipRecursiveCompletion,
            Statistic statistics,
            @Nullable Set<String> onlyEventTypes) {
        // unpack all .cjfr/.jfr files to a temp folder
        // reading directly from the zip file is not possible because individual files are read
        // independently and may need random access
        List<Path> cjfrFiles;
        try {
            cjfrFiles =
                    CLIUtils.extractMatchingZipEntries(
                            path,
                            entryName -> entryName.endsWith(".cjfr") || entryName.endsWith(".jfr"),
                            "jfr-cli");
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        return cjfrFiles.stream()
                .flatMap(
                        p ->
                                readersForPath(
                                        p,
                                        reconstitute,
                                        skipRecursiveCompletion,
                                        statistics,
                                        onlyEventTypes)
                                        .stream())
                .toList();
    }

    @Override
    public ReadStruct readNextEvent() {
        while (true) {
            if (currentReader == null) {
                if (currentReaderIndex >= readers.size()) {
                    return null;
                }
                currentReader = readers.get(currentReaderIndex);
            }
            if (currentEventIndex >= currentReader.alreadyReadEvents.size()) {
                var event = currentReader.reader().readNextEvent();
                if (event == null) {
                    // all events are read (and materialized), free the file handle
                    checkTruncation(currentReader);
                    closeQuietly(currentReader);
                    currentReader = null;
                    currentReaderIndex++;
                    currentEventIndex = 0;
                    continue;
                }
                if (filter != null && !filter.test(event)) {
                    continue;
                }
                return event;
            }
            var event = currentReader.alreadyReadEvents.get(currentEventIndex++);
            if (filter != null && !filter.test(event)) {
                continue;
            }
            return event;
        }
    }

    private static void closeQuietly(ReaderAndReadEvents reader) {
        try {
            reader.reader().getInputStream().close();
        } catch (RuntimeException ignored) {
            // nothing left to read from it anyway
        }
    }

    /** Closes the input files that are not yet read to the end */
    @Override
    public void close() {
        for (var reader : readers) {
            closeQuietly(reader);
        }
    }

    /**
     * Get the combined start message. Each file is decoded with its own format version and
     * compression, so files that differ in them (e.g. segments re-condensed with another
     * compression, or written by an older version) can be combined: the combined message has the
     * newest version and, if they differ, the compression of the first file.
     */
    private static StartMessage createCombinedStartMessage(List<ReaderAndReadEvents> readers) {
        Set<Integer> versions = new HashSet<>();
        Set<String> generatorNames = new HashSet<>();
        Set<String> generatorVersions = new HashSet<>();
        Set<String> generatorConfigurations = new HashSet<>();
        for (var reader : readers) {
            versions.add(reader.startMessage.version());
            generatorNames.add(reader.startMessage.generatorName());
            generatorVersions.add(reader.startMessage.generatorVersion());
            generatorConfigurations.add(reader.startMessage.generatorConfiguration());
        }
        return new StartMessage(
                Collections.max(versions),
                String.join(", ", generatorNames),
                String.join(", ", generatorVersions),
                String.join(", ", generatorConfigurations),
                readers.get(0).startMessage.compression());
    }

    @Override
    public StartMessage getStartMessage() {
        return startMessage;
    }

    @Override
    public Instant getStartTime() {
        return Instant.ofEpochSecond(0, readers.get(0).reader().getUniverse().getStartTimeNanos());
    }

    @Override
    public long getGmtOffsetMillis() {
        return readers.get(0).reader().getUniverse().getGmtOffsetMillis();
    }

    @Override
    public Instant getEndTime() {
        return readers.stream()
                .map(reader -> reader.reader().getEndTime())
                .max(Comparator.naturalOrder())
                .orElseGet(this::getStartTime);
    }

    /**
     * Returns footers parsed from in-memory condensed bytes (on-the-fly .jfr condensations). Each
     * reader that was created from a byte array (not a disk file) contributes one entry. The result
     * is used by the view command to get the full eventTypeLabels map without re-reading the JFR.
     */
    public List<me.bechberger.condensed.CJFRFooter> inMemoryFooters() {
        List<me.bechberger.condensed.CJFRFooter> result = new ArrayList<>();
        for (var r : readers) {
            if (r.condensedBytes() == null) continue;
            me.bechberger.condensed.CJFRFooterReader.tryRead(r.condensedBytes())
                    .ifPresent(result::add);
        }
        return result;
    }

    /** Returns all event type names defined in the underlying streams (including 0-count types). */
    public Set<String> getAllKnownTypeNames() {
        Set<String> names = new HashSet<>();
        for (var r : readers) {
            r.reader()
                    .getInputStream()
                    .getTypeCollection()
                    .getTypes()
                    .forEach(
                            t -> {
                                if (t.getName() != null) names.add(t.getName());
                            });
        }
        return names;
    }

    @Override
    public CondensedInputStream getInputStream() {
        if (currentReader != null) {
            return currentReader.reader().getInputStream();
        }
        int index = Math.min(currentReaderIndex, readers.size() - 1);
        return readers.get(index).reader().getInputStream();
    }

    /**
     * Check if the file is a readable ZIP or GZIP file, based only on the first 4 bytes of the file
     */
    private static boolean isZip(Path path) {
        try (InputStream is = Files.newInputStream(path)) {
            byte[] signature = new byte[4];
            if (is.read(signature) != 4) {
                return false;
            }
            // Check for ZIP file signature
            if (signature[0] == 0x50
                    && signature[1] == 0x4B
                    && signature[2] == 0x03
                    && signature[3] == 0x04) {
                return true;
            }
        } catch (IOException e) {
            return false;
        }
        return false;
    }
}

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

    /**
     * What is known about one input file without keeping it open: opened when it is its turn,
     * closed as soon as it is exhausted (so combining many segments holds one at a time).
     */
    private record Source(
            String name,
            @Nullable Path cjfr,
            @Nullable Path jfr,
            long startNanos,
            long gmtOffsetMillis,
            long endNanos,
            StartMessage startMessage,
            String key,
            Set<String> typeNames) {}

    /** How the readers of the inputs are set up */
    private record ReaderConfig(
            boolean reconstitute,
            boolean skipRecursiveCompletion,
            Statistic statistics,
            @Nullable Set<String> onlyEventTypes) {}

    /** An opened input */
    private record Open(BasicJFRReader reader, byte @Nullable [] condensedBytes) {}

    private final List<Source> sources;
    private final ReaderConfig config;
    private final EventFilterInstance filter;
    private final StartMessage startMessage;
    private int currentSourceIndex = 0;
    private @Nullable BasicJFRReader currentReader;
    private @Nullable CondensedInputStream lastStream;
    private long maxEndNanos;
    private final Set<String> knownTypeNames = new HashSet<>();
    private final List<me.bechberger.condensed.CJFRFooter> inMemoryFooters = new ArrayList<>();
    private @Nullable SchemaRegistry schemaRegistry;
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

    private void checkTruncation(BasicJFRReader reader) {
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
            List<Source> orderedSources, ReaderConfig config, EventFilterInstance filter) {
        this.sources = orderedSources;
        this.config = config;
        this.filter = filter;
        if (orderedSources.isEmpty()) {
            throw new IllegalArgumentException("No cjfr files given");
        }
        this.startMessage = createCombinedStartMessage(orderedSources);
        this.maxEndNanos = orderedSources.get(0).startNanos();
        for (var source : orderedSources) {
            maxEndNanos = Math.max(maxEndNanos, source.endNanos());
            knownTypeNames.addAll(source.typeNames());
        }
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
        var config =
                new ReaderConfig(reconstitute, skipRecursiveCompletion, statistics, onlyEventTypes);
        var found = new ArrayList<Source>();
        for (Path path : paths) {
            sourcesForPath(path, config, found);
        }
        return new CombiningJFRReader(orderedUniqueSources(found), config, filter);
    }

    public static CombiningJFRReader fromPaths(
            List<Path> paths, EventFilterInstance filter, boolean reconstitute) {
        return fromPaths(paths, filter, reconstitute, new NoopStatistic());
    }

    private static List<Source> orderedUniqueSources(List<Source> found) {
        var sorted = new ArrayList<>(found);
        sorted.sort(Comparator.comparingLong(Source::startNanos));
        // remove all inputs with the same content, log a warning
        var seen = new HashSet<String>();
        var unique = new ArrayList<Source>();
        for (var source : sorted) {
            if (seen.add(source.key())) {
                unique.add(source);
            } else {
                System.err.println(
                        "Warning: Multiple files with the same start time, configuration and"
                                + " content, only using the first one: "
                                + source.name());
            }
        }
        return unique;
    }

    /**
     * Probes the files: opens each one, reads up to its first event and closes it again, so nothing
     * stays open until it is read.
     */
    private static void sourcesForPath(Path path, ReaderConfig config, List<Source> into) {
        if (Files.isDirectory(path)) {
            var files = path.toFile().listFiles();
            if (files == null) {
                return;
            }
            for (var f : files) {
                if (f.getName().endsWith(".cjfr") || f.getName().endsWith(".jfr")) {
                    sourcesForPath(f.toPath(), config, into);
                }
            }
            return;
        }
        if (Files.isRegularFile(path) && path.toString().endsWith(".cjfr")) {
            into.add(probeCjfr(path, config));
            return;
        }
        if (Files.isRegularFile(path) && path.toString().endsWith(".jfr")) {
            into.add(probeJfr(path));
            return;
        }
        // check if file is zip or tar.gz file
        if (isZip(path)) {
            // unpack all .cjfr/.jfr files to a temp folder
            // reading directly from the zip file is not possible because individual files are
            // read independently and may need random access
            List<Path> cjfrFiles;
            try {
                cjfrFiles =
                        CLIUtils.extractMatchingZipEntries(
                                path,
                                entryName ->
                                        entryName.endsWith(".cjfr") || entryName.endsWith(".jfr"),
                                "jfr-cli");
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
            for (Path p : cjfrFiles) {
                sourcesForPath(p, config, into);
            }
        }
    }

    private static BasicJFRReader newReader(InputStream is, String source, ReaderConfig config) {
        var reader =
                new BasicJFRReader(
                        new CondensedInputStream(new java.io.BufferedInputStream(is, 65536))
                                .setSource(source),
                        BasicJFRReader.Options.DEFAULT
                                .withReconstitute(config.reconstitute())
                                .withSkipRecursiveCompletion(config.skipRecursiveCompletion())
                                .withReconstituteOnlyEventTypes(config.onlyEventTypes()));
        reader.setStatistics(config.statistics());
        return reader;
    }

    private static Source probeCjfr(Path path, ReaderConfig config) {
        String source = path.toString();
        InputStream is = null;
        try {
            is = Files.newInputStream(path);
            var reader = newReader(is, source, config);
            var event = reader.readNextEvent();
            if (reader.getTruncationCause()
                            instanceof RIOException.UnsupportedFormatVersionException
                    || reader.getTruncationCause()
                            instanceof RIOException.UnsupportedOldFormatVersionException) {
                // not damaged: written by an older or newer tool, say so
                throw reader.getTruncationCause();
            }
            if (event == null && reader.getUniverse().getStartTimeNanos() == -1) {
                // No events and no valid universe metadata — file is truncated or corrupt
                throw new RIOException(
                        "File appears to be truncated or corrupt: "
                                + "no events or valid metadata found in "
                                + source);
            }
            var universe = reader.getUniverse();
            var footer = me.bechberger.condensed.CJFRFooterReader.tryRead(path).orElse(null);
            // the content identity: two inputs are the same only if they have the same bytes (a
            // shared start time, configuration and first event does not make them the same)
            String content = contentIdentity(path, footer);
            Set<String> typeNames = new HashSet<>();
            if (footer != null) {
                typeNames.addAll(footer.eventCounts().keySet());
                typeNames.addAll(footer.eventTypeLabels().keySet());
            }
            return new Source(
                    source,
                    path,
                    null,
                    universe.getStartTimeNanos(),
                    universe.getGmtOffsetMillis(),
                    endNanos(reader),
                    reader.getStartMessage(),
                    universe.getStartTimeNanos()
                            + ":"
                            + reader.getStartMessage().generatorConfiguration()
                            + ":"
                            + content,
                    typeNames);
        } catch (IOException e) {
            throw new RuntimeException(e);
        } finally {
            closeQuietly(is);
        }
    }

    private static String contentIdentity(
            Path path, @Nullable me.bechberger.condensed.CJFRFooter footer) throws IOException {
        if (footer != null && footer.mainStreamCrc32() != 0) {
            return "crc" + footer.mainStreamCrc32() + ":" + Files.size(path);
        }
        var crc = new java.util.zip.CRC32();
        byte[] buffer = new byte[65536];
        try (InputStream in = Files.newInputStream(path)) {
            int n;
            while ((n = in.read(buffer)) > 0) {
                crc.update(buffer, 0, n);
            }
        }
        return "full" + crc.getValue() + ":" + Files.size(path);
    }

    private static Source probeJfr(Path path) {
        long start;
        try {
            start = BasicJFRWriter.readChunkStartTimeNanos(path);
        } catch (IOException | RuntimeException e) {
            start = Long.MAX_VALUE; // unknown: sorted last
        }
        long gmt = BasicJFRWriter.readChunkGmtOffsetMillis(path);
        String key;
        try {
            key =
                    "jfr:"
                            + path.toRealPath()
                            + ":"
                            + Files.size(path)
                            + ":"
                            + Files.getLastModifiedTime(path).toMillis();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        return new Source(
                path.toString(),
                null,
                path,
                start,
                gmt,
                start,
                new StartMessage(
                        me.bechberger.jfr.cli.Constants.FORMAT_VERSION,
                        "condensed jfr cli",
                        me.bechberger.jfr.cli.Constants.VERSION,
                        ON_THE_FLY_CONFIG.name(),
                        Compression.DEFAULT),
                key,
                Set.of());
    }

    private static void closeQuietly(@Nullable AutoCloseable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (Exception ignored) {
                // nothing left to read from it anyway
            }
        }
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
    private static Open openJfr(Path jfrPath, ReaderConfig config) {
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
                        if (config.onlyEventTypes() != null
                                && !config.onlyEventTypes()
                                        .contains(event.getEventType().getName())) {
                            continue;
                        }
                        writer.processEvent(event);
                    }
                }
                writer.close();
            }
            byte[] condensedBytes = baos.toByteArray();
            return new Open(
                    newReader(
                            new java.io.ByteArrayInputStream(condensedBytes),
                            jfrPath.toString(),
                            config),
                    condensedBytes);
        } catch (IOException e) {
            throw new RuntimeException("Failed to condense JFR file: " + jfrPath, e);
        }
    }

    private Open open(Source source) {
        try {
            if (source.jfr() != null) {
                return openJfr(source.jfr(), config);
            }
            return new Open(
                    newReader(Files.newInputStream(source.cjfr()), source.name(), config), null);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public ReadStruct readNextEvent() {
        while (true) {
            if (currentReader == null) {
                if (currentSourceIndex >= sources.size()) {
                    return null;
                }
                openCurrent();
            }
            var event = currentReader.readNextEvent();
            if (event == null) {
                // all events are read (and materialized), free the file handle
                finishCurrent();
                continue;
            }
            if (filter != null && !filter.test(event)) {
                continue;
            }
            return event;
        }
    }

    private static long endNanos(BasicJFRReader reader) {
        var end = reader.getEndTime();
        return end.getEpochSecond() * 1_000_000_000L + end.getNano();
    }

    private void openCurrent() {
        var opened = open(sources.get(currentSourceIndex));
        currentReader = opened.reader();
        if (opened.condensedBytes() != null) {
            me.bechberger.condensed.CJFRFooterReader.tryRead(opened.condensedBytes())
                    .ifPresent(inMemoryFooters::add);
        }
    }

    /** The current input is exhausted: keep what is needed of it, close it */
    private void finishCurrent() {
        var reader = currentReader;
        currentReader = null;
        currentSourceIndex++;
        checkTruncation(reader);
        maxEndNanos = Math.max(maxEndNanos, endNanos(reader));
        retainTypes(reader);
        // only the types of the last segment are kept (and no cached values)
        lastStream = reader.getInputStream();
        if (!config.skipRecursiveCompletion()) {
            // the events are fully materialized, nothing reads the caches any more (lazy events
            // resolve their references through them, so keep them then)
            lastStream.getUniverse().getReadingCaches().clear();
        }
        closeQuietly(reader.getInputStream());
    }

    private void retainTypes(BasicJFRReader reader) {
        reader.getInputStream()
                .getTypeCollection()
                .getTypes()
                .forEach(
                        t -> {
                            if (t.getName() != null) knownTypeNames.add(t.getName());
                        });
    }

    /** Closes the input files that are not yet read to the end */
    @Override
    public void close() {
        if (currentReader != null) {
            closeQuietly(currentReader.getInputStream());
            currentReader = null;
        }
        currentSourceIndex = sources.size();
    }

    /**
     * Get the combined start message. Each file is decoded with its own format version and
     * compression, so files that differ in them (e.g. segments re-condensed with another
     * compression, or written by an older version) can be combined: the combined message has the
     * newest version and, if they differ, the compression of the first file.
     */
    private static StartMessage createCombinedStartMessage(List<Source> sources) {
        Set<Integer> versions = new HashSet<>();
        Set<String> generatorNames = new HashSet<>();
        Set<String> generatorVersions = new HashSet<>();
        Set<String> generatorConfigurations = new HashSet<>();
        for (var source : sources) {
            versions.add(source.startMessage().version());
            generatorNames.add(source.startMessage().generatorName());
            generatorVersions.add(source.startMessage().generatorVersion());
            generatorConfigurations.add(source.startMessage().generatorConfiguration());
        }
        return new StartMessage(
                Collections.max(versions),
                String.join(", ", generatorNames),
                String.join(", ", generatorVersions),
                String.join(", ", generatorConfigurations),
                sources.get(0).startMessage().compression());
    }

    @Override
    public StartMessage getStartMessage() {
        return startMessage;
    }

    @Override
    public Instant getSegmentStartTime() {
        int index = Math.min(currentSourceIndex, sources.size() - 1);
        return Instant.ofEpochSecond(0, sources.get(index).startNanos());
    }

    private SchemaMigrations migrations = SchemaMigrations.defaults();

    /**
     * The migrations the {@linkplain #getSchemaRegistry() union schema} applies (default: the
     * {@linkplain SchemaMigrations#defaults() defaults}); call before reading
     */
    public CombiningJFRReader setMigrations(SchemaMigrations migrations) {
        this.migrations = migrations;
        this.schemaRegistry = null;
        return this;
    }

    @Override
    public Instant getStartTime() {
        return Instant.ofEpochSecond(0, sources.get(0).startNanos());
    }

    @Override
    public long getGmtOffsetMillis() {
        return sources.get(0).gmtOffsetMillis();
    }

    @Override
    public Instant getEndTime() {
        long end = maxEndNanos;
        if (currentReader != null) {
            end = Math.max(end, endNanos(currentReader));
        }
        return Instant.ofEpochSecond(0, end);
    }

    /**
     * Returns footers parsed from in-memory condensed bytes (on-the-fly .jfr condensations) of the
     * inputs read so far. The result is used by the view command to get the full eventTypeLabels
     * map without re-reading the JFR.
     */
    public List<me.bechberger.condensed.CJFRFooter> inMemoryFooters() {
        return List.copyOf(inMemoryFooters);
    }

    /**
     * Returns all event type names defined in the underlying streams (including 0-count types): the
     * types of the inputs read so far, and the event types the footers of all inputs list.
     */
    public Set<String> getAllKnownTypeNames() {
        Set<String> names = new HashSet<>(knownTypeNames);
        if (currentReader != null) {
            currentReader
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
        if (currentReader == null && currentSourceIndex < sources.size()) {
            openCurrent(); // the first input, for callers that look at its types before reading
        }
        if (currentReader != null) {
            return currentReader.getInputStream();
        }
        return Objects.requireNonNull(lastStream);
    }

    /**
     * The union of the layouts of all inputs (see {@link SchemaRegistry}): reads the inputs once,
     * one at a time, when there are several. Null for a single input.
     */
    @Override
    public @Nullable SchemaRegistry getSchemaRegistry() {
        if (sources.size() <= 1) {
            return null;
        }
        if (schemaRegistry == null) {
            var registry = new SchemaRegistry(migrations);
            for (var source : sources) {
                var opened = open(source);
                try {
                    registry.scan(opened.reader());
                } finally {
                    closeQuietly(opened.reader().getInputStream());
                }
            }
            schemaRegistry = registry.freeze();
        }
        return schemaRegistry;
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

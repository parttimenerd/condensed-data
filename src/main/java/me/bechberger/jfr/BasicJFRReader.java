package me.bechberger.jfr;

import java.time.Instant;
import java.util.*;
import me.bechberger.JFRReader;
import me.bechberger.condensed.CondensedInputStream;
import me.bechberger.condensed.CorruptFileException;
import me.bechberger.condensed.Message.ReadInstance;
import me.bechberger.condensed.Message.StartMessage;
import me.bechberger.condensed.RIOException;
import me.bechberger.condensed.ReadStruct;
import me.bechberger.condensed.stats.Statistic;
import me.bechberger.condensed.types.Reductions;
import me.bechberger.jfr.JFREventCombiner.JFREventReadStructReconstitutor;
import org.jetbrains.annotations.Nullable;

/** Read JFR data from a {@link CondensedInputStream} which was written by {@link BasicJFRWriter} */
public class BasicJFRReader implements JFRReader {

    private final CondensedInputStream in;
    private Configuration configuration = Configuration.LOSSLESS;
    private final Universe universe = new Universe();
    private final @Nullable JFREventReadStructReconstitutor reconstitutor;

    /**
     * Ignore {@link RIOException.UnexpectedEOFException}, this might be due to the condensed not
     * being finished
     */
    private final boolean ignoreCloseErrors;

    /** See {@link Options#reconstituteOnlyEventTypes}. */
    private final @Nullable Set<String> reconstituteOnlyEventTypes;

    private final Queue<ReadStruct> eventsToEmit = new ArrayDeque<>();
    private final Map<String, Integer> combinedEventCount = new HashMap<>();
    private boolean closed = false;
    private boolean isTruncated = false;
    private boolean isCorrupt = false;
    private long eventsRead = 0;

    public static class Options {
        final boolean reconstitute;
        final boolean ignoreCloseErrors;
        final boolean skipRecursiveCompletion;

        /**
         * If non-null, combined events are only reconstituted when their output event type is in
         * this set; combined events producing an unneeded type are dropped BEFORE the expensive
         * expand. Null = reconstitute everything (default).
         */
        final @Nullable Set<String> reconstituteOnlyEventTypes;

        public static Options DEFAULT = new Options(true, true, false, null);

        private Options(
                boolean reconstitute,
                boolean ignoreCloseErrors,
                boolean skipRecursiveCompletion,
                @Nullable Set<String> reconstituteOnlyEventTypes) {
            this.reconstitute = reconstitute;
            this.ignoreCloseErrors = ignoreCloseErrors;
            this.skipRecursiveCompletion = skipRecursiveCompletion;
            this.reconstituteOnlyEventTypes = reconstituteOnlyEventTypes;
        }

        public Options withReconstitute(boolean reconstitute) {
            return new Options(
                    reconstitute,
                    this.ignoreCloseErrors,
                    this.skipRecursiveCompletion,
                    this.reconstituteOnlyEventTypes);
        }

        public Options withIgnoreCloseErrors(boolean ignoreCloseErrors) {
            return new Options(
                    this.reconstitute,
                    ignoreCloseErrors,
                    this.skipRecursiveCompletion,
                    this.reconstituteOnlyEventTypes);
        }

        public Options withSkipRecursiveCompletion(boolean skipRecursiveCompletion) {
            return new Options(
                    this.reconstitute,
                    this.ignoreCloseErrors,
                    skipRecursiveCompletion,
                    this.reconstituteOnlyEventTypes);
        }

        public Options withReconstituteOnlyEventTypes(
                @Nullable Set<String> reconstituteOnlyEventTypes) {
            return new Options(
                    this.reconstitute,
                    this.ignoreCloseErrors,
                    this.skipRecursiveCompletion,
                    reconstituteOnlyEventTypes);
        }
    }

    public BasicJFRReader(CondensedInputStream in) {
        this(in, Options.DEFAULT);
    }

    public BasicJFRReader(CondensedInputStream in, Options options) {
        this.in = in;
        this.reconstitutor = options.reconstitute ? new JFREventReadStructReconstitutor(in) : null;
        this.ignoreCloseErrors = options.ignoreCloseErrors;
        this.reconstituteOnlyEventTypes = options.reconstituteOnlyEventTypes;
        in.setSkipRecursiveCompletion(options.skipRecursiveCompletion);
    }

    public void enableFullStatistics() {
        in.enableFullStatistics();
    }

    public void setStatistics(Statistic statistics) {
        in.setStatistics(statistics);
    }

    public Statistic getStatistics() {
        return in.getStatistics();
    }

    private ReadInstance<?, ?> alreadReadNextInstance = null;

    public void readTillFirstEvent() {
        try {
            ReadInstance<?, ?> msg;
            while ((msg = in.readNextInstance()) != null) {
                if (isUniverseType(msg)) {
                    processUniverse(msg);
                } else if (isConfigurationType(msg)) {
                    processConfiguration(msg);
                } else {
                    // We reached the first event
                    in.setReductions(new JFRReduction.JFRReductions(configuration, universe));
                    alreadReadNextInstance = msg;
                    return;
                }
            }
        } catch (RIOException.UnexpectedEOFException e) {
            markTruncated(e);
            if (ignoreCloseErrors) {
                closed = true;
            } else {
                throw e;
            }
        } catch (RIOException e) {
            if (ignoreCloseErrors) {
                markTruncated(e);
                closed = true;
            } else {
                throw e;
            }
        } catch (RuntimeException | StackOverflowError e) {
            var corrupt = corrupt(e);
            if (ignoreCloseErrors) {
                markTruncated(corrupt);
                closed = true;
            } else {
                throw corrupt;
            }
        }
    }

    /**
     * Decoding corrupt data can fail in many ways (invalid ids, bad indices, missing types): report
     * all of them as the one documented exception. Callers' own exceptions don't pass through here,
     * only the decoding is inside the try blocks.
     */
    private CorruptFileException corrupt(Throwable e) {
        return new CorruptFileException(in.getSource(), in.getPosition(), e);
    }

    private @Nullable RIOException truncationCause;

    /** The exception that ended the file early, null if not {@link #isTruncated()} */
    public @Nullable RIOException getTruncationCause() {
        return truncationCause;
    }

    private void markTruncated(RIOException e) {
        isTruncated = true;
        truncationCause = e;
        if (e instanceof RIOException.UnexpectedEOFException eof && eof.isCorrupt()) {
            isCorrupt = true;
        } else if (!(e instanceof RIOException.UnexpectedEOFException)) {
            isCorrupt = true;
        }
    }

    @Override
    public @Nullable ReadStruct readNextEvent() {
        var event = readNextEventImpl();
        if (event != null) {
            eventsRead++;
            trackEventStart(event);
        }
        return event;
    }

    /** The latest start time of an event read so far, epoch nanos, -1 if none */
    private long maxEventStartNanos = -1;

    private void trackEventStart(ReadStruct event) {
        try {
            if (event.get("startTime") instanceof Instant start && !start.equals(Instant.MIN)) {
                maxEventStartNanos =
                        Math.max(
                                maxEventStartNanos,
                                start.getEpochSecond() * 1_000_000_000L + start.getNano());
            }
        } catch (RuntimeException ignored) {
            // an event without a usable start time does not move the end
        }
    }

    /** Set by {@link #readNextEventStep()} when it consumed a message without an event to return */
    private boolean readAgain;

    /** Iterative, so that any number of empty or skipped combined events keep the stack flat */
    private @Nullable ReadStruct readNextEventImpl() {
        ReadStruct event;
        do {
            readAgain = false;
            event = readNextEventStep();
        } while (readAgain);
        return event;
    }

    private @Nullable ReadStruct readNextEventStep() {
        try {
            ReadInstance<?, ?> msg = alreadReadNextInstance;
            if (alreadReadNextInstance == null) {
                if (!eventsToEmit.isEmpty()) {
                    return eventsToEmit.poll();
                }
                if (closed) {
                    return null;
                }
                msg = in.readNextInstance();
                if (msg == null) {
                    closed = true;
                    return null;
                }
            } else {
                alreadReadNextInstance = null; // reset for next call
            }
            while (isUniverseType(msg) || isConfigurationType(msg)) {
                if (isUniverseType(msg)) {
                    processUniverse(msg);
                } else {
                    processConfiguration(msg);
                }
                if (in.getReductions() == Reductions.NONE) {
                    in.setReductions(new JFRReduction.JFRReductions(configuration, universe));
                }
                msg = in.readNextInstance();
                if (msg == null) {
                    closed = true;
                    return null;
                }
            }
            if (configuration == null) {
                throw new IllegalStateException(
                        "Configuration and Universe must be read before events");
            }
            var event = (ReadStruct) msg.value();
            if (reconstitutor != null && reconstitutor.isCombinedEvent(event)) {
                // Skip the expensive expand when the events this combined struct would produce are
                // a
                // type the caller doesn't need (e.g. a named view whose FROM excludes this type).
                if (reconstituteOnlyEventTypes != null) {
                    List<String> outputTypes = reconstitutor.outputEventTypeNames(event);
                    if (outputTypes != null
                            && outputTypes.stream()
                                    .noneMatch(reconstituteOnlyEventTypes::contains)) {
                        readAgain = true;
                        return null;
                    }
                }
                combinedEventCount.put(
                        event.getType().getName(),
                        combinedEventCount.getOrDefault(event.getType().getName(), 0) + 1);
                eventsToEmit.addAll(reconstitutor.reconstitute(getInputStream(), event));
                readAgain = true; // the expansion is queued, read it (possibly empty)
                return null;
            }
            return event;
        } catch (RIOException.UnexpectedEOFException e) {
            markTruncated(e);
            if (ignoreCloseErrors) {
                closed = true;
                return null;
            } else {
                throw e;
            }
        } catch (RIOException e) {
            if (ignoreCloseErrors) {
                markTruncated(e);
                closed = true;
                return null;
            } else {
                throw e;
            }
        } catch (RuntimeException | StackOverflowError e) {
            var corrupt = corrupt(e);
            if (ignoreCloseErrors) {
                markTruncated(corrupt);
                closed = true;
                return null;
            } else {
                throw corrupt;
            }
        }
    }

    /**
     * Did the file end early or contain damaged data? The events before that point were returned
     * (this requires {@link Options#withIgnoreCloseErrors ignoreCloseErrors}, the default).
     */
    public boolean isTruncated() {
        return isTruncated;
    }

    /**
     * Is the file damaged (checksum mismatch, undecodable data), not just cut off? Only meaningful
     * if {@link #isTruncated()}
     */
    public boolean isCorrupt() {
        return isCorrupt;
    }

    /** Number of events returned by {@link #readNextEvent()} so far */
    public long getEventsRead() {
        return eventsRead;
    }

    public Map<String, Integer> getCombinedEventCount() {
        return Collections.unmodifiableMap(combinedEventCount);
    }

    public Configuration getConfiguration() {
        return configuration;
    }

    private static boolean isUniverseType(ReadInstance<?, ?> msg) {
        return msg.type().getName().equals(Universe.class.getCanonicalName());
    }

    private static boolean isConfigurationType(ReadInstance<?, ?> msg) {
        return msg.type().getName().equals(Configuration.class.getCanonicalName());
    }

    private void processUniverse(ReadInstance<?, ?> msg) {
        universe.update(
                ReadStructUtil.createInstanceFromReadStruct(
                        Universe.class, ((ReadStruct) msg.value()).ensureComplete()));
    }

    private void processConfiguration(ReadInstance<?, ?> msg) {
        configuration =
                ReadStructUtil.createInstanceFromReadStruct(
                        Configuration.class, ((ReadStruct) msg.value()).ensureComplete());
    }

    public Universe getUniverse() {
        return universe;
    }

    @Override
    public CondensedInputStream getInputStream() {
        return in;
    }

    @Override
    public StartMessage getStartMessage() {
        return getInputStream().getUniverse().getStartMessage();
    }

    @Override
    public Instant getStartTime() {
        return Instant.ofEpochSecond(0, getUniverse().getStartTimeNanos());
    }

    /**
     * The start of the latest event read (the end of the recording as far as read): not the last
     * timestamp-valued field of any kind, an application timestamp in the year 2200 is not the end
     * of the recording
     */
    @Override
    public Instant getEndTime() {
        return Instant.ofEpochSecond(
                0, Math.max(maxEventStartNanos, getUniverse().getStartTimeNanos()));
    }

    @Override
    public long getGmtOffsetMillis() {
        return getUniverse().getGmtOffsetMillis();
    }
}

package me.bechberger;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import me.bechberger.condensed.CondensedInputStream;
import me.bechberger.condensed.Message.StartMessage;
import me.bechberger.condensed.ReadStruct;
import org.jetbrains.annotations.Nullable;

public interface JFRReader {

    @Nullable
    ReadStruct readNextEvent();

    default List<ReadStruct> readAll() {
        var result = new ArrayList<ReadStruct>();
        ReadStruct event;
        while ((event = readNextEvent()) != null) {
            result.add(event);
        }
        return result;
    }

    StartMessage getStartMessage();

    default Duration getDuration() {
        var start = getStartTime();
        var end = getEndTime();
        if (start == null || end == null) {
            return Duration.ZERO;
        }
        return Duration.between(start, end);
    }

    Instant getStartTime();

    Instant getEndTime();

    /**
     * The source recording's {@code gmtOffset} (milliseconds east of UTC) captured at condense
     * time, or {@code Long.MIN_VALUE} when unknown. Used at inflate to restore the recording's
     * original timezone in the JFR metadata region.
     */
    default long getGmtOffsetMillis() {
        return Long.MIN_VALUE;
    }

    CondensedInputStream getInputStream();

    /**
     * The start time of the segment the last event came from: for migrations that apply to the
     * segments before a point in time. A reader that chains segments overrides it.
     */
    default Instant getSegmentStartTime() {
        return getStartTime();
    }

    /**
     * The union of the layouts of all same-named types of the segments this reader reads, if it
     * reads several (oldest first) and can tell them up front, so that {@link
     * me.bechberger.jfr.WritingJFRReader} can write one metadata entry per type name. Null: the
     * reader reads one layout per type name, or cannot tell.
     */
    default @org.jetbrains.annotations.Nullable me.bechberger.jfr.SchemaRegistry
            getSchemaRegistry() {
        return null;
    }
}

package me.bechberger.condensed;

public class Constants {

    public static final String START_STRING = "CondensedData";
    // v2: Universe carries the source recording's gmtOffset so the timezone survives
    // condense->inflate (older v1 files remain readable; the new field defaults to unset).
    // v3: with nanosecond timestamps, jdk.TenuringDistribution entries carry their start-time delta
    // (struct {size, startDelta}) instead of a bare size; v2 files still inflate as before.
    // v4 (breaking, files of v1-v3 must be re-condensed): adaptive floats (a custom double in a
    // lossy
    // tier is stored as float16/float32 only if the value fits), string keys of the
    // MetaspaceChunkFreeListSummary combiner, and the exact combiner set of the lossless
    // configuration (see CHANGELOG). Older files are rejected with a clear error.
    public static final int VERSION = 4;

    /** The oldest format version this build can read: older files must be re-condensed */
    public static final int MIN_VERSION = 4; // keep equal to FormatVersions.oldestReadable()

    /** Reserved message-type ID used as the footer magic sentinel. */
    public static final int FOOTER_TYPE_ID = CJFRFooter.FOOTER_TYPE_ID;
}

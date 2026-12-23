package me.bechberger.condensed;

import org.jetbrains.annotations.Nullable;

/**
 * The data of a condensed file could not be decoded: it is damaged (bit flips, overwritten or
 * missing parts), or not a condensed file at all.
 *
 * <p>Readers report every decode failure as a {@link RIOException}: either one of its more specific
 * subclasses, or, for failures that the decoder reports with an unchecked exception of its own
 * (invalid type ids, indices out of range, missing types, ...), as this exception, with the
 * original exception as {@linkplain #getCause() cause}. Exceptions thrown by caller code are never
 * wrapped.
 */
public class CorruptFileException extends RIOException {
    private final @Nullable String file;
    private final long offset;

    /**
     * @param file the file (or stream) name, if known
     * @param offset the number of decompressed bytes read when the failure happened, so the damage
     *     is at or shortly before this offset
     */
    public CorruptFileException(@Nullable String file, long offset, Throwable cause) {
        super(
                "Corrupt condensed data in "
                        + (file == null ? "<stream>" : file)
                        + " at byte "
                        + offset
                        + ": "
                        + cause,
                cause);
        this.file = file;
        this.offset = offset;
    }

    /** The name of the damaged file, null if the stream has no name */
    public @Nullable String getFile() {
        return file;
    }

    /** Number of decompressed bytes read when the failure was detected */
    public long getOffset() {
        return offset;
    }
}

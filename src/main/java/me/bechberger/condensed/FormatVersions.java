package me.bechberger.condensed;

import java.util.Map;
import java.util.TreeMap;

/**
 * The one place that decides which format versions this build reads. Today only the current version
 * 4 exists; older versions are rejected with a clear error.
 *
 * <p>To read an older version after a format change, register an {@link Adapter} for it in {@link
 * #ADAPTERS}: the adapter holds whatever differs between that version and the current format (for
 * example how a type description is read) and the reader asks it. See {@code
 * docs/format-changes.md} for the checklist.
 */
public final class FormatVersions {

    private FormatVersions() {}

    /**
     * What differs between a format version and the current format (nothing for the current one)
     */
    public interface Adapter {
        int version();
    }

    private static Adapter adapter(int version) {
        return () -> version;
    }

    /** The readable versions and their adapters */
    private static final Map<Integer, Adapter> ADAPTERS = new TreeMap<>();

    static {
        ADAPTERS.put(Constants.VERSION, adapter(Constants.VERSION));
    }

    /** The oldest version that is read */
    public static int oldestReadable() {
        return ((TreeMap<Integer, Adapter>) ADAPTERS).firstKey();
    }

    /**
     * The adapter for the version a file declares
     *
     * @throws RIOException.UnsupportedFormatVersionException if the file is newer than this build
     * @throws RIOException.UnsupportedOldFormatVersionException if it is older than this build
     *     reads: re-condense the original recording
     */
    public static Adapter adapterFor(int version) {
        if (version > Constants.VERSION) {
            throw new RIOException.UnsupportedFormatVersionException(version, Constants.VERSION);
        }
        Adapter adapter = ADAPTERS.get(version);
        if (adapter == null) {
            throw new RIOException.UnsupportedOldFormatVersionException(version, oldestReadable());
        }
        return adapter;
    }
}

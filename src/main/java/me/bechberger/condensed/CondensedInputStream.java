package me.bechberger.condensed;

import static me.bechberger.condensed.CompletableContainer.ensureRecursivelyComplete;
import static me.bechberger.condensed.Constants.START_STRING;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UnsupportedEncodingException;
import me.bechberger.condensed.Message.CondensedTypeMessage;
import me.bechberger.condensed.Message.ReadInstance;
import me.bechberger.condensed.Message.StartMessage;
import me.bechberger.condensed.RIOException.NoStartStringException;
import me.bechberger.condensed.stats.BasicStatistic;
import me.bechberger.condensed.stats.NoopStatistic;
import me.bechberger.condensed.stats.Statistic;
import me.bechberger.condensed.stats.WriteCause;
import me.bechberger.condensed.stats.WriteMode;
import me.bechberger.condensed.types.CondensedType;
import me.bechberger.condensed.types.Reductions;
import me.bechberger.condensed.types.TypeCollection;
import me.bechberger.femtolz4.LZ4Exception;
import org.jetbrains.annotations.Nullable;

/**
 * Wraps an {@see InputStream} to offer additional methods for reading condensed data.
 *
 * <p>It e.g., supports signed and unsigned varint encoding
 *
 * <p>Unsigned varint format: MSB of each byte is set if there are more bytes to read
 *
 * <p>Signed varint format: Like the unsigned varint but using the second to MSB of the whole int to
 * store the sign
 *
 * <p>String format: The length of the string is encoded as an unsigned varint followed by the
 * string data
 */
public class CondensedInputStream extends InputStream {

    private final Universe universe;
    private final TypeCollection typeCollection;
    private InputStream inputStream;
    private Reductions reductions = Reductions.NONE;
    private boolean startStringRead = false;
    private boolean skipRecursiveCompletion = false;
    private boolean footerSentinelSeen = false;

    private Statistic statistic = new NoopStatistic();

    /** Name of the file the stream reads from, for error messages, or null */
    private @Nullable String source;

    /** Number of (decompressed) bytes read so far */
    private long position = 0;

    /**
     * Lengths and counts read from the stream up to this size are allocated directly; for larger
     * ones (possibly corrupt) the memory grows with the data actually read
     */
    public static final int MAX_UNCHECKED_ALLOCATION = 1 << 16;

    public CondensedInputStream(InputStream inputStream) {
        this.universe = new Universe();
        this.typeCollection = new TypeCollection();
        this.inputStream = inputStream;
    }

    public CondensedInputStream(byte[] data) {
        this(new ByteArrayInputStream(data));
    }

    /** Set the name of the file this stream reads from, it is used in error messages */
    public CondensedInputStream setSource(@Nullable String source) {
        this.source = source;
        return this;
    }

    public @Nullable String getSource() {
        return source;
    }

    /** Number of (decompressed) bytes read so far, the offset an error happened at */
    public long getPosition() {
        return position;
    }

    public void enableFullStatistics() {
        if (statistic instanceof BasicStatistic) {
            this.statistic = new Statistic();
        }
    }

    public void setStatistics(Statistic statistic) {
        this.statistic = statistic;
    }

    public Statistic getStatistics() {
        return statistic;
    }

    public TypeCollection getTypeCollection() {
        return typeCollection;
    }

    /**
     * Skip recursive completion of ReadStructs on read. Use when the caller will traverse all
     * fields anyway (e.g. toTypedValue in inflate).
     */
    public void setSkipRecursiveCompletion(boolean skip) {
        this.skipRecursiveCompletion = skip;
    }

    /**
     * Reads the next message (collects type specifications) and returns it
     *
     * @return returns the read message
     */
    public @Nullable Message readNextMessageAndProcess() {
        if (!startStringRead) {
            try (var t = statistic.withWriteCauseContext(WriteCause.Start)) {
                readAndProcessStartString();
            }
        }
        if (footerSentinelSeen) {
            return null;
        }
        long typeIdLong = readUnsignedVarintOrEnd();
        if (typeIdLong == -1) {
            return null;
        }
        if (typeIdLong < 0 || typeIdLong > Integer.MAX_VALUE) {
            throw new RIOException.UnexpectedEOFException(
                    new RIOException(
                            "Invalid message type id: " + Long.toUnsignedString(typeIdLong)),
                    true);
        }
        int typeId = (int) typeIdLong;
        // Footer sentinel: stop reading here (the remaining bytes are the compressed footer blob)
        if (typeId == CJFRFooter.FOOTER_TYPE_ID) {
            footerSentinelSeen = true;
            return null;
        }
        if (TypeCollection.isSpecifiedType(typeId)) {
            statistic.setModeAndCount(WriteMode.TYPE);
            try (var t = statistic.withWriteCauseContext(WriteCause.TypeSpecification)) {
                return readAndProcessSpecifiedTypeMessage(typeId);
            }
        }
        if (typeCollection.hasType(typeId)) {
            statistic.setModeAndCount(WriteMode.INSTANCE);
            return readAndProcessInstanceMessage(typeId);
        }
        throw new TypeCollection.NoSuchTypeException(typeId);
    }

    /**
     * Reads the next instance message and returns it
     *
     * @return message read or null if at end of stream
     */
    public @Nullable ReadInstance<?, ?> readNextInstance() {
        while (true) {
            Message message = readNextMessageAndProcess();
            if (message == null) {
                return null;
            }
            if (message instanceof ReadInstance<?, ?> instance) {
                return instance;
            }
        }
    }

    @SuppressWarnings("unchecked")
    <T, R> @Nullable CondensedType<T, R> readNextTypeMessageAndProcess() {
        var msg = readNextMessageAndProcess();
        return msg == null ? null : (CondensedType<T, R>) ((CondensedTypeMessage) msg).type();
    }

    private CondensedTypeMessage readAndProcessSpecifiedTypeMessage(int typeId) {
        return new CondensedTypeMessage(
                TypeCollection.getSpecifiedType(typeId).readTypeSpecification(this));
    }

    private void readAndProcessStartString() {
        String startString;
        try {
            startString = readString();
        } catch (RIOException e) {
            throw new NoStartStringException(e);
        }
        if (!startString.equals(START_STRING)) {
            throw new NoStartStringException(startString);
        }
        startStringRead = true;
        int version = (int) readUnsignedVarint();
        // the one place that knows the readable versions (and their adapters)
        FormatVersions.adapterFor(version);
        String generatorName = readString();
        String generatorVersion = readString();
        String generatorConfiguration = readString();
        String compressionName = readString();
        Compression compression;
        try {
            compression = Compression.valueOf(compressionName);
        } catch (IllegalArgumentException e) {
            throw new RIOException.UnknownCompressionException(compressionName, e);
        }
        int levelOrdinal = (int) readUnsignedVarint();
        Compression.CompressionLevel[] levels = Compression.CompressionLevel.values();
        if (levelOrdinal < 0 || levelOrdinal >= levels.length) {
            throw new RIOException(
                    "Invalid compression level ordinal in start header: " + levelOrdinal);
        }
        Compression.CompressionLevel compressionLevel = levels[levelOrdinal];
        StartMessage message =
                new StartMessage(
                        version,
                        generatorName,
                        generatorVersion,
                        generatorConfiguration,
                        compression,
                        compressionLevel);
        try {
            this.inputStream = message.compression().wrap(inputStream);
        } catch (LZ4Exception e) {
            throw lz4Failure(e);
        }
        universe.setStartMessage(message);
    }

    @SuppressWarnings("unchecked")
    private Message readAndProcessInstanceMessage(int typeId) {
        var type = typeCollection.getType(typeId);
        var value = type.readFrom(this);
        if (!skipRecursiveCompletion) {
            value = ensureRecursivelyComplete(value);
        }
        return new ReadInstance<>((CondensedType<Object, Object>) type, value);
    }

    /**
     * Reads a varlong from the stream and returns it as a long.
     *
     * @return the decoded varlong or -1 if at end of stream
     */
    public long readUnsignedVarintOrEnd() {
        long result = 0;
        int shift = 0;
        int b;
        do {
            b = read();
            if (b < 0) {
                if (shift > 0) {
                    throw new RIOException.UnexpectedEOFException();
                }
                return -1;
            }
            if (shift >= 64) {
                throw new RIOException("Varint too long");
            }
            result |= (long) (b & 0x7F) << shift;
            shift += 7;
        } while ((b & 0x80) != 0);
        return result;
    }

    /**
     * Reads a varlong from the stream and returns it as a long.
     *
     * <p>The varlong is read from the stream and decoded as an unsigned long.
     *
     * @return the decoded varlong
     */
    public long readUnsignedVarint() {
        long result = 0;
        int shift = 0;
        int b;
        do {
            b = read();
            if (b < 0) {
                throw new RIOException.UnexpectedEOFException();
            }
            if (shift >= 64) {
                throw new RIOException("Varint too long");
            }
            result |= (long) (b & 0x7F) << shift;
            shift += 7;
        } while ((b & 0x80) != 0);
        return result;
    }

    /**
     * Reads a varlong from the stream and returns it as a long.
     *
     * @return the decoded varlong
     */
    public long readSignedVarint() {
        long unsigned = readUnsignedVarint();
        return (unsigned >>> 1) ^ -(unsigned & 1);
    }

    /** Read UFT-8 encoded string */
    public String readString() {
        return readString(null);
    }

    /**
     * Reads a string from the stream.
     *
     * @param encoding the encoding of the string or null for UTF-8
     * @return the decoded string
     */
    public String readString(@Nullable String encoding) {
        try (var t = statistic.withWriteCauseContext(WriteCause.String)) {
            long bytesBefore = statistic.getBytes();
            long lengthL = readUnsignedVarint();
            if (lengthL < 0 || lengthL > Integer.MAX_VALUE) {
                throw new RIOException("Invalid string length: " + lengthL);
            }
            int length = (int) lengthL;
            if (length == 0) {
                statistic.recordString(statistic.getBytes() - bytesBefore);
                return "";
            }
            byte[] data;
            try {
                if (length <= MAX_UNCHECKED_ALLOCATION) {
                    data = new byte[length];
                    int res = read(data);
                    if (res != length) {
                        throw new RIOException.UnexpectedEOFException();
                    }
                } else {
                    // a corrupt length must not allocate gigabytes before the stream ends:
                    // readNBytes grows its buffer with the bytes actually read
                    data = readNBytes(length);
                    if (data.length != length) {
                        throw new RIOException.UnexpectedEOFException();
                    }
                }
            } catch (IOException e) {
                throw new RIOException("Can't read string", e);
            }
            statistic.recordString(statistic.getBytes() - bytesBefore);
            try {
                return new String(data, encoding != null ? encoding : "UTF-8");
            } catch (UnsupportedEncodingException e) {
                throw new RIOException("Can't read string", e);
            }
        }
    }

    /**
     * Reads a signed long from the stream encoded with the given number of bytes.
     *
     * @param bytes the number of bytes to read
     * @return the decoded signed long
     */
    public long readSignedLong(long bytes) {
        long result = readUnsignedLong(bytes);
        if (bytes == 8) {
            return result;
        }
        // sign extend
        long signBit = 1L << ((bytes * 8) - 1);
        if ((result & signBit) != 0) { // negative
            result |= -1L << (bytes * 8);
        }
        return result;
    }

    /**
     * Reads an unsigned long from the stream encoded with the given number of bytes.
     *
     * @param bytes the number of bytes to read
     * @return the decoded unsigned long
     */
    public long readUnsignedLong(long bytes) {
        long result = 0;
        for (int i = 0; i < bytes; i++) {
            int b = read();
            if (b < 0) {
                throw new RIOException.UnexpectedEOFException();
            }
            result |= (long) (b & 0xFF) << (i * 8);
        }
        return result;
    }

    public float readFloat() {
        return Float.intBitsToFloat((int) readUnsignedLong(4));
    }

    public float readFloat16() {
        return Util.fp16ToFloat((short) readUnsignedLong(2));
    }

    public float readBFloat16() {
        return Util.bf16ToFloat((short) readUnsignedLong(2));
    }

    public double readDouble() {
        return Double.longBitsToDouble(readUnsignedLong(8));
    }

    /** Reads a single byte from the stream and returns it as an array of 8 booleans */
    public boolean[] readFlags() {
        int b = read();
        if (b < 0) {
            throw new RIOException.UnexpectedEOFException();
        }
        // lowest to highest bit
        boolean[] result = new boolean[8];
        for (int i = 0; i < 8; i++) {
            result[i] = (b & (1 << i)) != 0;
        }
        return result;
    }

    /**
     * Reads a single byte from the stream
     *
     * @return the byte read
     */
    @Override
    public int read() {
        try {
            int result = inputStream.read();
            if (result != -1) {
                position++;
                statistic.record(1);
            }
            return result;
        } catch (java.io.EOFException e) {
            return -1; // a stream that ends inside its framing: end of stream
        } catch (IOException e) {
            // a storage failure is not the end of the stream: report it as damaged data
            throw new RIOException.UnexpectedEOFException(e, true);
        } catch (LZ4Exception e) {
            // the LZ4 frame decoder reports a truncated (or corrupt) frame with an unchecked
            // exception: report it like any other early end, so readers can keep the events read
            throw lz4Failure(e);
        }
    }

    /** A checksum mismatch or invalid block means damaged data, not a cut-off file */
    private static RIOException.UnexpectedEOFException lz4Failure(LZ4Exception e) {
        String message = e.getMessage();
        boolean cutOff = message != null && message.contains("EOF");
        return new RIOException.UnexpectedEOFException(e, !cutOff);
    }

    @Override
    public void close() {
        try {
            inputStream.close();
        } catch (IOException e) {
            throw new RIOException.CannotCloseStreamException(e);
        }
    }

    public Universe getUniverse() {
        return universe;
    }

    public CondensedInputStream setReductions(Reductions reductions) {
        this.reductions = reductions;
        return this;
    }

    public Reductions getReductions() {
        return reductions;
    }
}

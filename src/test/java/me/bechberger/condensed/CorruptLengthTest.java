package me.bechberger.condensed;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.lang.management.ManagementFactory;
import java.util.function.Consumer;
import me.bechberger.condensed.types.ArrayType;
import me.bechberger.condensed.types.IntType;
import org.junit.jupiter.api.Test;

/**
 * A corrupt length or element count in a .cjfr file fails with an {@link RIOException}, without
 * first allocating memory for the claimed size (an OutOfMemoryError for a few corrupt bytes).
 */
public class CorruptLengthTest {

    private static final long MAX_ALLOCATION = 64L * 1024 * 1024;

    private static byte[] varint(long value, int... trailing) {
        var out = new ByteArrayOutputStream();
        while ((value & 0xFFFFFFFFFFFFFF80L) != 0L) {
            out.write((int) ((value & 0x7F) | 0x80));
            value >>>= 7;
        }
        out.write((int) (value & 0x7F));
        for (int b : trailing) {
            out.write(b);
        }
        return out.toByteArray();
    }

    private static void assertFailsCheaply(byte[] data, Consumer<CondensedInputStream> read) {
        var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        long before = threads.getCurrentThreadAllocatedBytes();
        try (var in = new CondensedInputStream(data)) {
            assertThrows(RIOException.class, () -> read.accept(in));
        }
        long allocated = threads.getCurrentThreadAllocatedBytes() - before;
        assertTrue(allocated < MAX_ALLOCATION, "allocated " + allocated + " bytes");
    }

    private static ArrayType<Long, Long> intArrayType() {
        var intType = IntType.SPECIFIED_TYPE.getDefaultType(IntType.SPECIFIED_TYPE.id());
        return new ArrayType<>(100, intType);
    }

    @Test
    public void hugeStringLength() {
        assertFailsCheaply(
                varint(Integer.MAX_VALUE - 16, 'a', 'b'), CondensedInputStream::readString);
    }

    @Test
    public void negativeStringLength() {
        assertFailsCheaply(varint(-5, 'a'), CondensedInputStream::readString);
    }

    @Test
    public void hugeArraySize() {
        assertFailsCheaply(varint(Integer.MAX_VALUE - 16, 1, 2), in -> intArrayType().readFrom(in));
    }

    @Test
    public void negativeArraySize() {
        assertFailsCheaply(varint(-5, 1), in -> intArrayType().readFrom(in));
    }
}

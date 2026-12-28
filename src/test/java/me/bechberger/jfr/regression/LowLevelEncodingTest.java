package me.bechberger.jfr.regression;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import me.bechberger.condensed.CJFRFooterReader;
import me.bechberger.condensed.Compression;
import me.bechberger.condensed.CondensedInputStream;
import me.bechberger.condensed.CondensedOutputStream;
import me.bechberger.condensed.CondensedOutputStream.OverflowMode;
import me.bechberger.condensed.Message.ReadInstance;
import me.bechberger.condensed.Message.StartMessage;
import me.bechberger.condensed.RIOException;
import me.bechberger.condensed.ReadStruct;
import me.bechberger.condensed.Universe.EmbeddingType;
import me.bechberger.condensed.types.ArrayType;
import me.bechberger.condensed.types.BooleanType;
import me.bechberger.condensed.types.CondensedType;
import me.bechberger.condensed.types.FloatType;
import me.bechberger.condensed.types.IntType;
import me.bechberger.condensed.types.StringType;
import me.bechberger.condensed.types.StructType;
import me.bechberger.condensed.types.VarIntType;
import me.bechberger.jfr.BasicJFRReader;
import me.bechberger.jfr.BasicJFRWriter;
import me.bechberger.jfr.Configuration;
import me.bechberger.jfr.cli.Constants;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openjdk.jmc.flightrecorder.writer.RecordingImpl;
import org.openjdk.jmc.flightrecorder.writer.api.Recordings;
import org.openjdk.jmc.flightrecorder.writer.api.Type;
import org.openjdk.jmc.flightrecorder.writer.api.Types;

/** Direct, deterministic and jqwik property coverage of the low-level CJFR codecs. */
class LowLevelEncodingTest {

    @TempDir Path dir;

    private static byte[] write(Consumer<CondensedOutputStream> action) {
        var bytes = new ByteArrayOutputStream();
        try (var out = new CondensedOutputStream(bytes, StartMessage.DEFAULT)) {
            action.accept(out);
        }
        return bytes.toByteArray();
    }

    private static ReadInstance<?, ?> readSingle(byte[] bytes) {
        try (var in = new CondensedInputStream(bytes)) {
            ReadInstance<?, ?> result = in.readNextInstance();
            assertThat(result).isNotNull();
            assertThat(in.readNextInstance()).isNull();
            return result;
        }
    }

    private static <T, R> R roundTrip(
            Function<Integer, ? extends CondensedType<T, R>> factory, T value) {
        byte[] bytes =
                write(
                        out -> {
                            CondensedType<T, R> type = out.writeAndStoreType(factory);
                            out.writeMessage(type, value);
                        });
        @SuppressWarnings("unchecked")
        R result = (R) readSingle(bytes).value();
        return result;
    }

    private static long signedRoundTrip(int width, long value) {
        return LowLevelEncodingTest.<Long, Long>roundTrip(
                id -> new IntType(id, width, true, OverflowMode.ERROR), value);
    }

    private static long unsignedRoundTrip(int width, long value) {
        return LowLevelEncodingTest.<Long, Long>roundTrip(
                id -> new IntType(id, width, false, OverflowMode.ERROR), value);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static CondensedType<Object, Object> objectType(CondensedType<?, ?> type) {
        return (CondensedType) type;
    }

    @Property(tries = 400)
    void signedVarIntsRoundTripAllLongs(@ForAll long value) {
        assertThat(this.<Long, Long>roundTrip(id -> new VarIntType(id), value)).isEqualTo(value);
    }

    @Property(tries = 400)
    void unsignedVarIntsRoundTripAllBitPatterns(@ForAll long value) {
        assertThat(this.<Long, Long>roundTrip(id -> new VarIntType(id, false), value))
                .isEqualTo(value);
    }

    @Test
    void varIntAndFixedIntegerBoundariesRoundTrip() {
        long[] values = {
            Long.MIN_VALUE,
            Long.MIN_VALUE + 1,
            -(1L << 35),
            -(1L << 28),
            -(1L << 21),
            -(1L << 14),
            -(1L << 7),
            -1,
            0,
            1,
            (1L << 7) - 1,
            1L << 7,
            (1L << 14) - 1,
            1L << 14,
            (1L << 21) - 1,
            1L << 21,
            (1L << 28) - 1,
            1L << 28,
            (1L << 35) - 1,
            1L << 35,
            Long.MAX_VALUE - 1,
            Long.MAX_VALUE
        };
        for (long value : values) {
            assertThat(this.<Long, Long>roundTrip(id -> new VarIntType(id), value))
                    .isEqualTo(value);
            assertThat(this.<Long, Long>roundTrip(id -> new VarIntType(id, false), value))
                    .isEqualTo(value);
            assertThat(signedRoundTrip(8, value)).isEqualTo(value);
            assertThat(unsignedRoundTrip(8, value)).isEqualTo(value);
        }
        for (int width = 1; width < 8; width++) {
            long signBit = 1L << (width * 8 - 1);
            long min = -signBit;
            long max = signBit - 1;
            for (long value : new long[] {min, -1, 0, 1, max}) {
                assertThat(signedRoundTrip(width, value))
                        .as("signed width %s value %s", width, value)
                        .isEqualTo(value);
            }
            long unsignedMax = (signBit << 1) - 1;
            for (long value : new long[] {0, 1, unsignedMax - 1, unsignedMax}) {
                assertThat(unsignedRoundTrip(width, value))
                        .as("unsigned width %s value %s", width, value)
                        .isEqualTo(value);
            }
        }
    }

    @Property(tries = 300)
    void signedFixedIntegersRoundTripInRange(
            @ForAll @IntRange(min = 1, max = 8) int width, @ForAll long value) {
        long min = width == 8 ? Long.MIN_VALUE : -(1L << (width * 8 - 1));
        long max = width == 8 ? Long.MAX_VALUE : (1L << (width * 8 - 1)) - 1;
        long inRange = Math.max(min, Math.min(max, value));
        assertThat(signedRoundTrip(width, inRange)).isEqualTo(inRange);
    }

    @Property(tries = 300)
    void unsignedFixedIntegersRoundTripInRange(
            @ForAll @IntRange(min = 1, max = 8) int width, @ForAll long value) {
        long inRange = width == 8 ? value : value & ((1L << (width * 8)) - 1);
        assertThat(unsignedRoundTrip(width, inRange)).isEqualTo(inRange);
    }

    @Test
    void scaledVarIntsRoundTripExactMultiples() {
        for (long multiplier : new long[] {2, 7, 1_000, 1_000_000}) {
            for (long quotient :
                    new long[] {
                        Long.MIN_VALUE / multiplier, -1, 0, 1, Long.MAX_VALUE / multiplier
                    }) {
                long value = quotient * multiplier;
                assertThat(
                                this.<Long, Long>roundTrip(
                                        id -> new VarIntType(id, true, multiplier), value))
                        .isEqualTo(value);
            }
        }
    }

    @Property(tries = 300)
    void float32PreservesEveryRawBitPattern(@ForAll int bits) {
        float value = Float.intBitsToFloat(bits);
        Float result =
                (Float)
                        this.<Number, Number>roundTrip(
                                id -> new FloatType(id, FloatType.Type.FLOAT32), value);
        assertThat(Float.floatToRawIntBits(result)).isEqualTo(bits);
    }

    @Property(tries = 300)
    void float64PreservesEveryRawBitPattern(@ForAll long bits) {
        double value = Double.longBitsToDouble(bits);
        Double result =
                (Double)
                        this.<Number, Number>roundTrip(
                                id -> new FloatType(id, FloatType.Type.FLOAT64), value);
        assertThat(Double.doubleToRawLongBits(result)).isEqualTo(bits);
    }

    @Property(tries = 300)
    void float16MatchesTheJdkEncoder(@ForAll int bits) {
        float value = Float.intBitsToFloat(bits);
        Float result =
                (Float)
                        this.<Number, Number>roundTrip(
                                id -> new FloatType(id, FloatType.Type.FLOAT16), value);
        float expected = f16ToFloat(f16(value));
        if (Float.isNaN(value)) {
            // FLOAT16 is a lossy encoding; NaN sign/payload bits are not an application payload
            // guarantee.
            assertThat(result).isNaN();
        } else {
            assertThat(Float.floatToRawIntBits(result))
                    .isEqualTo(Float.floatToRawIntBits(expected));
        }
    }

    @Test
    void utf8RoundTripsEveryUnicodeCodePointAndMillionCharacterStrings() {
        var all = new StringBuilder(2_100_000);
        for (int cp = 0; cp <= Character.MAX_CODE_POINT; cp++) {
            if (cp < Character.MIN_SURROGATE || cp > Character.MAX_SURROGATE) {
                all.appendCodePoint(cp);
            }
        }
        for (String value : List.of("", "x".repeat(1_000_000), all.toString())) {
            assertThat(this.<String, String>roundTrip(id -> new StringType(id, "UTF-8"), value))
                    .isEqualTo(value);
        }
    }

    @Test
    void emptyAndMillionElementArraysRoundTrip() {
        for (int size : new int[] {0, 1, 1_000_000}) {
            List<Boolean> value = new ArrayList<>(Collections.nCopies(size, Boolean.TRUE));
            if (size > 1) {
                value.set(size - 1, Boolean.FALSE);
            }
            List<?> result =
                    this.<List<Boolean>, List<Boolean>>roundTrip(
                            id -> new ArrayType<>(id, "booleans", "", new BooleanType(2)), value);
            assertThat(result).hasSize(size);
            if (size > 0) {
                assertThat(result.get(0)).isEqualTo(Boolean.TRUE);
                assertThat(result.get(result.size() - 1))
                        .isEqualTo(size == 1 ? Boolean.TRUE : Boolean.FALSE);
            }
        }
    }

    @Test
    void emptyAndFiveThousandFieldStructsRoundTrip() {
        for (int count : new int[] {0, 5_000}) {
            List<StructType.Field<Map<String, Object>, ?, ?>> fields = new ArrayList<>();
            Map<String, Object> value = new java.util.HashMap<>();
            for (int i = 0; i < count; i++) {
                String name = "f" + i;
                long n = i;
                fields.add(new StructType.Field<>(name, "", new VarIntType(1), m -> m.get(name)));
                value.put(name, n);
            }
            ReadStruct result =
                    this.<Map<String, Object>, ReadStruct>roundTrip(
                            id -> new StructType<>(id, "wide", "", fields, Function.identity()),
                            value);
            assertThat(result.size()).isEqualTo(count);
            for (int i = 0; i < count; i++) {
                assertThat(result.get("f" + i)).isEqualTo((long) i);
            }
        }
    }

    @Test
    void oneHundredNestedStructsRoundTrip() {
        CondensedType<Object, Object> type = objectType(new VarIntType(1));
        Object value = 42L;
        // Constructing this through the type-registration callback keeps every referenced id valid.
        byte[] bytes =
                write(
                        out -> {
                            CondensedType<Object, Object> current = type;
                            Object currentValue = value;
                            for (int depth = 0; depth < 100; depth++) {
                                CondensedType<Object, Object> child = current;
                                var field =
                                        new StructType.Field<Object, Object, Object>(
                                                "child",
                                                "",
                                                child,
                                                m -> ((Map<?, ?>) m).get("child"),
                                                EmbeddingType.INLINE,
                                                0);
                                current =
                                        out.writeAndStoreType(
                                                id ->
                                                        new StructType<Object, Object>(
                                                                id,
                                                                "nested",
                                                                "",
                                                                List.of(field),
                                                                r -> r));
                                currentValue = Map.of("child", currentValue);
                            }
                            out.writeMessage(current, currentValue);
                        });
        Object result = readSingle(bytes).value();
        for (int depth = 0; depth < 100; depth++) {
            result = ((ReadStruct) result).get("child");
        }
        assertThat(result).isEqualTo(42L);
    }

    @Test
    void nullableInlineZeroAndOneRoundTrip() {
        for (Object value : new Object[] {0L, 1L}) {
            var field =
                    new StructType.Field<Map<String, Object>, Object, Object>(
                            "value",
                            "",
                            objectType(new VarIntType(1)),
                            m -> m.get("value"),
                            EmbeddingType.NULLABLE_INLINE,
                            0);
            ReadStruct result =
                    this.<Map<String, Object>, ReadStruct>roundTrip(
                            id ->
                                    new StructType<>(
                                            id,
                                            "nullable",
                                            "",
                                            List.of(field),
                                            Function.identity()),
                            Map.of("value", value));
            assertThat(result.get("value")).isEqualTo(value);
        }
    }

    @Test
    void nullableInlineNullRoundTrips() {
        var field =
                new StructType.Field<Map<String, Object>, Object, Object>(
                        "value",
                        "",
                        objectType(new VarIntType(1)),
                        m -> m.get("value"),
                        EmbeddingType.NULLABLE_INLINE,
                        0);
        var value = new java.util.HashMap<String, Object>();
        value.put("value", null);
        ReadStruct result =
                this.<Map<String, Object>, ReadStruct>roundTrip(
                        id ->
                                new StructType<>(
                                        id, "nullable", "", List.of(field), Function.identity()),
                        value);
        assertThat(result.get("value")).isNull();
    }

    @Test
    void referenceArraysKeepNullsDuplicatesAndCacheDefinitions() {
        List<String> value = java.util.Arrays.asList("a", null, "a", "b", null, "a");
        List<?> result =
                this.<List<String>, List<String>>roundTrip(
                        id ->
                                new ArrayType<>(
                                        id,
                                        "strings",
                                        "",
                                        new StringType(4, "UTF-8"),
                                        EmbeddingType.REFERENCE),
                        value);
        assertThat(result).hasSameSizeAs(value);
        for (int i = 0; i < value.size(); i++) {
            assertThat(result.get(i)).isEqualTo(value.get(i));
        }
    }

    @Test
    void oneHundredThousandDistinctReferencedStringsSurviveDictionaryGrowthAndEviction() {
        int count = 100_000;
        var bytes = new ByteArrayOutputStream();
        try (var out =
                new CondensedOutputStream(
                        bytes, StartMessage.DEFAULT, new me.bechberger.condensed.Universe(128))) {
            var strings = out.writeAndStoreType(id -> new StringType(id, "UTF-8"));
            var field =
                    new StructType.Field<Map<String, Object>, String, String>(
                            "text",
                            "",
                            strings,
                            m -> (String) m.get("text"),
                            EmbeddingType.REFERENCE,
                            0);
            var event =
                    out.writeAndStoreType(
                            id ->
                                    new StructType<Map<String, Object>, ReadStruct>(
                                            id, "dictionary", "", List.of(field), r -> r));
            for (int i = 0; i < count; i++) {
                out.writeMessage(event, Map.of("text", "unique-" + i));
            }
        }
        assertThat(bytes.size()).isLessThan(4_000_000);
        try (var in = new CondensedInputStream(bytes.toByteArray())) {
            for (int i = 0; i < count; i++) {
                ReadInstance<?, ?> instance = in.readNextInstance();
                assertThat(instance).isNotNull();
                assertThat(((ReadStruct) instance.value()).get("text")).isEqualTo("unique-" + i);
            }
            assertThat(in.readNextInstance()).isNull();
        }
    }

    @Test
    void fiveThousandSequentialCustomTypeIdsRoundTrip() {
        int count = 5_000;
        byte[] bytes =
                write(
                        out -> {
                            for (int i = 0; i < count; i++) {
                                int index = i;
                                var type =
                                        out.writeAndStoreType(
                                                id ->
                                                        new VarIntType(
                                                                id, "custom-" + index, "", true));
                                out.writeMessage(type, (long) index);
                            }
                        });
        try (var in = new CondensedInputStream(bytes)) {
            for (int i = 0; i < count; i++) {
                ReadInstance<?, ?> instance = in.readNextInstance();
                assertThat(instance).isNotNull();
                assertThat(instance.type().getId()).isEqualTo(16 + i);
                assertThat(instance.value()).isEqualTo((long) i);
            }
            assertThat(in.readNextInstance()).isNull();
        }
    }

    @Test
    void sharedTypeObjectsWithIndependentUniversesDoNotShareDictionaryIds() {
        var sharedString = new StringType(16, "shared-string", "", "UTF-8");
        var field =
                new StructType.Field<Map<String, Object>, String, String>(
                        "text",
                        "",
                        sharedString,
                        m -> (String) m.get("text"),
                        EmbeddingType.REFERENCE,
                        0);
        var sharedEvent =
                new StructType<Map<String, Object>, ReadStruct>(
                        17, "shared-event", "", List.of(field), r -> r);
        for (int file = 0; file < 2; file++) {
            var bytes = new ByteArrayOutputStream();
            try (var out =
                    new CondensedOutputStream(
                            bytes, StartMessage.DEFAULT, new me.bechberger.condensed.Universe())) {
                out.writeAndStoreType(id -> sharedString);
                out.writeAndStoreType(id -> sharedEvent);
                out.writeMessage(sharedEvent, Map.of("text", "same-text"));
                out.writeMessage(sharedEvent, Map.of("text", "same-text"));
            }
            try (var in = new CondensedInputStream(bytes.toByteArray())) {
                assertThat(((ReadStruct) in.readNextInstance().value()).get("text"))
                        .isEqualTo("same-text");
                assertThat(((ReadStruct) in.readNextInstance().value()).get("text"))
                        .isEqualTo("same-text");
                assertThat(in.readNextInstance()).isNull();
            }
        }
    }

    @Test
    void losslessPrimitiveAndStructStreamsAreByteExactAfterDecodeAndReencode() {
        assertVarIntReencodeIsByteExact(Long.MIN_VALUE);
        assertVarIntReencodeIsByteExact(0);
        assertVarIntReencodeIsByteExact(Long.MAX_VALUE);
        var text =
                new StructType.Field<Map<String, Object>, String, String>(
                        "text", "", new StringType(4, "UTF-8"), m -> (String) m.get("text"));
        var number =
                new StructType.Field<Map<String, Object>, Long, Long>(
                        "number", "", new VarIntType(1), m -> (Long) m.get("number"));
        var structType =
                new StructType<Map<String, Object>, ReadStruct>(
                        16, "byte-exact", "", List.of(text, number), r -> r);
        byte[] original =
                write(
                        out -> {
                            out.writeAndStoreType(id -> structType);
                            out.writeMessage(
                                    structType, Map.of("text", "nul\000-雪-😀", "number", 1L << 35));
                            out.writeMessage(structType, Map.of("text", "", "number", -1L));
                        });
        assertReencodeIsByteExact(original, 2, structType);
    }

    private static void assertVarIntReencodeIsByteExact(long value) {
        var type = new VarIntType(16);
        byte[] original =
                write(
                        out -> {
                            out.writeAndStoreType(id -> type);
                            out.writeMessage(type, value);
                        });
        assertReencodeIsByteExact(original, 1, type);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static void assertReencodeIsByteExact(
            byte[] original, int instances, CondensedType<?, ?> originalType) {
        List<ReadInstance<?, ?>> decoded = new ArrayList<>();
        try (var in = new CondensedInputStream(original)) {
            for (int i = 0; i < instances; i++) {
                decoded.add(in.readNextInstance());
            }
            assertThat(in.readNextInstance()).isNull();
        }
        byte[] reencoded =
                write(
                        out -> {
                            CondensedType registered = null;
                            for (ReadInstance<?, ?> instance : decoded) {
                                if (registered == null) {
                                    registered = out.writeAndStoreType(id -> originalType);
                                }
                                out.writeMessage(registered, instance.value());
                            }
                        });
        assertThat(reencoded).isEqualTo(original);
    }

    @Test
    void everyFloat16AndBFloat16BitPatternReencodesExactlyExceptNanPayloads() {
        for (int bits = 0; bits <= 0xffff; bits++) {
            short encoded = (short) bits;
            float half = f16ToFloat(encoded);
            Float halfResult =
                    (Float)
                            this.<Number, Number>roundTrip(
                                    id -> new FloatType(id, FloatType.Type.FLOAT16), half);
            if (Float.isNaN(half)) {
                assertThat(halfResult).isNaN();
            } else {
                assertThat(Float.floatToRawIntBits(halfResult))
                        .isEqualTo(Float.floatToRawIntBits(half));
            }
            float bfloat = Float.intBitsToFloat(bits << 16);
            Float bfloatResult =
                    (Float)
                            this.<Number, Number>roundTrip(
                                    id -> new FloatType(id, FloatType.Type.BFLOAT16), bfloat);
            if (Float.isNaN(bfloat)) {
                assertThat(bfloatResult).isNaN();
            } else {
                assertThat(Float.floatToRawIntBits(bfloatResult))
                        .isEqualTo(Float.floatToRawIntBits(bfloat));
            }
        }
    }

    @Test
    void nineByteIntegerTypeIsRejectedWhenItsSpecificationIsRead() {
        assertThatThrownBy(
                        () -> {
                            byte[] bytes =
                                    write(
                                            out -> {
                                                var type =
                                                        out.writeAndStoreType(
                                                                id ->
                                                                        new IntType(
                                                                                id,
                                                                                9,
                                                                                true,
                                                                                OverflowMode
                                                                                        .ERROR));
                                                out.writeUnsignedVarInt(type.getId());
                                                for (int i = 0; i < 9; i++) {
                                                    out.write(0);
                                                }
                                            });
                            try (var in = new CondensedInputStream(bytes)) {
                                in.readNextInstance();
                            }
                        })
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("byte");
    }

    @Test
    void strictBasicReaderRejectsRealCjfrCutImmediatelyBeforeBooleanPayload() throws Exception {
        Path falseJfr = booleanSource(false);
        Path trueJfr = booleanSource(true);
        Path falseCjfr = condenseUncompressed(falseJfr, dir.resolve("false.cjfr"));
        Path trueCjfr = condenseUncompressed(trueJfr, dir.resolve("true.cjfr"));
        byte[] falseBytes = Files.readAllBytes(falseCjfr);
        byte[] trueBytes = Files.readAllBytes(trueCjfr);
        int mainEnd = Math.toIntExact(CJFRFooterReader.footerStart(falseCjfr).orElseThrow());
        int trueMainEnd = Math.toIntExact(CJFRFooterReader.footerStart(trueCjfr).orElseThrow());
        assertThat(trueMainEnd).isEqualTo(mainEnd);
        List<Integer> differences = new ArrayList<>();
        for (int i = 0; i < mainEnd; i++) {
            if (falseBytes[i] != trueBytes[i]) {
                differences.add(i);
            }
        }
        assertThat(readBooleanFlag(falseCjfr)).isFalse();
        assertThat(readBooleanFlag(trueCjfr)).isTrue();
        int booleanOffset = differences.get(differences.size() - 1);
        assertThat(falseBytes[booleanOffset]).isZero();
        assertThat(trueBytes[booleanOffset]).isOne();
        byte[] cut = Arrays.copyOf(falseBytes, booleanOffset);
        List<Object> flags = new ArrayList<>();
        Throwable thrown =
                org.assertj.core.api.Assertions.catchThrowable(
                        () -> {
                            try (var in = new CondensedInputStream(cut)) {
                                var reader =
                                        new BasicJFRReader(
                                                in,
                                                BasicJFRReader.Options.DEFAULT
                                                        .withIgnoreCloseErrors(false));
                                ReadStruct event;
                                while ((event = reader.readNextEvent()) != null) {
                                    if (event.getType().getName().equals("cd.Round21Boolean")) {
                                        flags.add(event.get("flag"));
                                    }
                                }
                            }
                        });
        assertThat(thrown)
                .as("missing Boolean payload was accepted; decoded flags=" + flags)
                .isInstanceOf(RIOException.UnexpectedEOFException.class);
    }

    private static boolean readBooleanFlag(Path condensed) throws Exception {
        try (var in =
                new CondensedInputStream(
                        new BufferedInputStream(Files.newInputStream(condensed)))) {
            var reader = new BasicJFRReader(in);
            ReadStruct event;
            while ((event = reader.readNextEvent()) != null) {
                if (event.getType().getName().equals("cd.Round21Boolean")) {
                    return (Boolean) event.get("flag");
                }
            }
        }
        throw new AssertionError("custom Boolean event missing");
    }

    private Path booleanSource(boolean flag) throws Exception {
        Path source = dir.resolve("boolean-" + flag + ".jfr");
        try (OutputStream output = Files.newOutputStream(source)) {
            var recording =
                    (RecordingImpl)
                            Recordings.newRecording(
                                    output,
                                    options -> {
                                        options.withStartTicks(0);
                                        options.withTimestamp(
                                                Instant.parse("2024-01-01T00:00:00Z").toEpochMilli()
                                                        * 1_000_000L);
                                    });
            Type event =
                    recording.registerType(
                            "cd.Round21Boolean",
                            "jdk.jfr.Event",
                            fields -> {
                                fields.addField("startTime", Types.Builtin.LONG);
                                fields.addField("duration", Types.Builtin.LONG);
                                fields.addField("flag", Types.Builtin.BOOLEAN);
                            });
            recording.writeEvent(
                    event.asValue(
                            value -> {
                                value.putField("startTime", 1_000_000L);
                                value.putField("duration", 0L);
                                value.putField("flag", flag);
                            }));
            recording.close();
        }
        assertThat(Files.size(source)).isLessThan(100_000);
        return source;
    }

    private static Path condenseUncompressed(Path source, Path target) throws Exception {
        try (OutputStream output = Files.newOutputStream(target);
                var out =
                        new CondensedOutputStream(
                                output,
                                new StartMessage(
                                        Constants.FORMAT_VERSION,
                                        "round21",
                                        "1",
                                        Configuration.LOSSLESS.name(),
                                        Compression.NONE))) {
            var writer = new BasicJFRWriter(out, Configuration.LOSSLESS);
            writer.processJFRFile(source);
            writer.close();
        }
        return target;
    }

    @Test
    void truncatedBooleanPayloadIsRejectedRatherThanDecodedAsTrue() {
        byte[] bytes =
                write(
                        out -> {
                            var field =
                                    new StructType.Field<Map<String, Object>, Boolean, Boolean>(
                                            "flag",
                                            "",
                                            new BooleanType(2),
                                            m -> (Boolean) m.get("flag"));
                            var type =
                                    out.writeAndStoreType(
                                            id ->
                                                    new StructType<>(
                                                            id,
                                                            "event",
                                                            "",
                                                            List.of(field),
                                                            Function.identity()));
                            out.writeUnsignedVarInt(
                                    type.getId()); // instance header, but deliberately no
                            // boolean payload
                        });
        try (var in = new CondensedInputStream(bytes)) {
            assertThatThrownBy(in::readNextInstance)
                    .isInstanceOf(RIOException.UnexpectedEOFException.class);
        }
    }

    @Test
    void zeroWidthIntegerTypeIsRejectedWhenItsSpecificationIsRead() {
        assertThatThrownBy(
                        () -> {
                            byte[] bytes =
                                    write(
                                            out -> {
                                                var type =
                                                        out.writeAndStoreType(
                                                                id ->
                                                                        new IntType(
                                                                                id,
                                                                                0,
                                                                                true,
                                                                                OverflowMode
                                                                                        .ERROR));
                                                out.writeUnsignedVarInt(
                                                        type.getId()); // zero-width payload
                                                // needs no bytes
                                            });
                            try (var in = new CondensedInputStream(bytes)) {
                                in.readNextInstance();
                            }
                        })
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("byte");
    }

    private static short f16(float value) {
        try {
            return (short) Float.class.getMethod("floatToFloat16", float.class).invoke(null, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static float f16ToFloat(short value) {
        try {
            return (float) Float.class.getMethod("float16ToFloat", short.class).invoke(null, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}

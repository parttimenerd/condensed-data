package me.bechberger.jfr;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import me.bechberger.jfr.SchemaTransitions.Base;
import me.bechberger.jfr.SchemaTransitions.Kind;
import org.junit.jupiter.api.Test;

/**
 * The table of schema transitions against an independent oracle: a literal merge matrix and value
 * conversions written with BigInteger/BigDecimal, for every ordered pair of kinds and the boundary
 * values of every kind, a seeded random history of six layouts, and the generated documentation.
 */
class SchemaTransitionsTest {

    // ------------------------------------------------------------ the oracle

    private static final String[] BASES = {
        "boolean", "byte", "char", "short", "int", "long", "float", "double", "String", "struct"
    };

    /** merge result for scalar (older row, newer column), written out literally */
    private static final String[][] MERGE = {
        // newer:  boolean   byte      char      short     int       long      float     double
        // String    struct
        /*boolean*/ {
            "boolean", "byte", "char", "short", "int", "long", "float", "double", "String", "struct"
        },
        /*byte   */ {
            "boolean", "byte", "int", "short", "int", "long", "float", "double", "String", "struct"
        },
        /*char   */ {
            "boolean", "int", "char", "int", "int", "long", "float", "double", "String", "struct"
        },
        /*short  */ {
            "boolean", "short", "int", "short", "int", "long", "float", "double", "String", "struct"
        },
        /*int    */ {
            "boolean", "int", "int", "int", "int", "long", "double", "double", "String", "struct"
        },
        /*long   */ {
            "boolean", "long", "long", "long", "long", "long", "double", "double", "String",
            "struct"
        },
        /*float  */ {
            "boolean", "float", "float", "float", "double", "double", "float", "double", "String",
            "struct"
        },
        /*double */ {
            "boolean", "double", "double", "double", "double", "double", "double", "double",
            "String", "struct"
        },
        /*String */ {
            "boolean", "byte", "char", "short", "int", "long", "float", "double", "String", "struct"
        },
        /*struct */ {
            "boolean", "byte", "char", "short", "int", "long", "float", "double", "String", "struct"
        },
    };

    private static int index(Base base) {
        return switch (base) {
            case OTHER_STRUCT -> 9;
            default -> List.of(BASES).indexOf(base.label);
        };
    }

    /** the merged kind according to the literal matrix and the array rule */
    static Kind oracleMerge(Kind older, Kind newer) {
        String cell = MERGE[index(older.base())][index(newer.base())];
        Base merged =
                cell.equals("struct")
                        ? (newer.base() == Base.OTHER_STRUCT ? Base.OTHER_STRUCT : Base.STRUCT)
                        : Base.valueOf(cell.toUpperCase());
        if (older.array() == newer.array()) {
            return new Kind(merged, newer.array());
        }
        // scalar and array: the newest, as an array of the merged element if it is one
        return newer.array() ? new Kind(merged, true) : new Kind(newer.base(), false);
    }

    private static BigInteger[] rangeOf(Base base) {
        int bits =
                switch (base) {
                    case BYTE -> 8;
                    case CHAR, SHORT -> 16;
                    case INT -> 32;
                    default -> 64;
                };
        BigInteger min =
                base == Base.CHAR ? BigInteger.ZERO : BigInteger.ONE.shiftLeft(bits - 1).negate();
        BigInteger max = BigInteger.ONE.shiftLeft(bits).subtract(BigInteger.ONE);
        if (bits == 64) {
            max = BigInteger.valueOf(Long.MAX_VALUE); // a long is carried as a Java long
            min = BigInteger.valueOf(Long.MIN_VALUE);
        }
        return new BigInteger[] {min, max};
    }

    /** the converted value, or CONFLICT */
    static Object oracleConvert(Kind from, Kind to, Object v) {
        if (v == null) {
            return null;
        }
        if (from.array() && to.array()) {
            List<Object> out = new ArrayList<>();
            for (Object e : (List<?>) v) {
                Object c = oracleConvert(from.element(), to.element(), e);
                out.add(c == SchemaTransitions.CONFLICT ? null : c);
            }
            return out;
        }
        if (!from.array() && to.array()) {
            Object c = oracleConvert(from, to.element(), v);
            return c == SchemaTransitions.CONFLICT
                    ? c
                    : new ArrayList<>(java.util.Collections.singletonList(c));
        }
        if (from.array()) {
            List<?> l = (List<?>) v;
            return l.size() == 1
                    ? oracleConvert(from.element(), to, l.get(0))
                    : SchemaTransitions.CONFLICT;
        }
        Base f = from.base(), t = to.base();
        if (f == t) {
            return v;
        }
        if (f.isStruct() || t.isStruct()) {
            return SchemaTransitions.CONFLICT;
        }
        if (t == Base.STRING) {
            return switch (f) {
                case BOOLEAN -> (Boolean) v ? "true" : "false";
                case CHAR -> String.valueOf((char) ((Number) v).longValue());
                case FLOAT -> Float.toString((Float) v);
                case DOUBLE -> Double.toString((Double) v);
                default -> new BigInteger(v.toString()).toString();
            };
        }
        if (f == Base.STRING) {
            String s = ((String) v).trim();
            switch (t) {
                case BOOLEAN:
                    return s.equals("true")
                            ? (Object) true
                            : s.equals("false") ? (Object) false : SchemaTransitions.CONFLICT;
                case CHAR:
                    return ((String) v).length() == 1
                            ? (Object) (long) ((String) v).charAt(0)
                            : SchemaTransitions.CONFLICT;
                case FLOAT:
                case DOUBLE:
                    try {
                        double d = Double.parseDouble(s);
                        return t == Base.FLOAT ? (Object) (float) d : (Object) d;
                    } catch (NumberFormatException e) {
                        return SchemaTransitions.CONFLICT;
                    }
                default:
                    if (!s.matches("[+-]?[0-9]+")) {
                        return SchemaTransitions.CONFLICT;
                    }
                    BigInteger n = new BigInteger(s.startsWith("+") ? s.substring(1) : s);
                    BigInteger[] r = rangeOf(t);
                    return n.compareTo(r[0]) >= 0 && n.compareTo(r[1]) <= 0
                            ? (Object) n.longValue()
                            : SchemaTransitions.CONFLICT;
            }
        }
        if (f == Base.BOOLEAN) {
            long one = (Boolean) v ? 1 : 0;
            return switch (t) {
                case FLOAT -> (float) one;
                case DOUBLE -> (double) one;
                default -> one;
            };
        }
        if (t == Base.BOOLEAN) {
            BigDecimal d = decimal(v);
            if (d == null) {
                return SchemaTransitions.CONFLICT;
            }
            return d.compareTo(BigDecimal.ZERO) == 0
                    ? (Object) false
                    : d.compareTo(BigDecimal.ONE) == 0 ? (Object) true : SchemaTransitions.CONFLICT;
        }
        if (f.isIntegral() && t.isIntegral()) {
            BigInteger n = new BigInteger(v.toString());
            BigInteger[] r = rangeOf(t);
            return n.compareTo(r[0]) >= 0 && n.compareTo(r[1]) <= 0
                    ? (Object) n.longValue()
                    : SchemaTransitions.CONFLICT;
        }
        if (f.isIntegral()) {
            BigDecimal d = new BigDecimal(v.toString());
            return t == Base.FLOAT ? (Object) d.floatValue() : (Object) d.doubleValue();
        }
        if (f == Base.FLOAT && t == Base.DOUBLE) {
            return (double) (Float) v;
        }
        if (f == Base.DOUBLE && t == Base.FLOAT) {
            double d = (Double) v;
            return Double.isNaN(d) || (double) (float) d == d
                    ? (Object) (float) d
                    : SchemaTransitions.CONFLICT;
        }
        // floating to integral: whole numbers in range
        BigDecimal d = decimal(v);
        if (d == null || d.stripTrailingZeros().scale() > 0) {
            return SchemaTransitions.CONFLICT;
        }
        BigInteger n = d.toBigIntegerExact();
        BigInteger[] r = rangeOf(t);
        return n.compareTo(r[0]) >= 0 && n.compareTo(r[1]) <= 0
                ? (Object) n.longValue()
                : SchemaTransitions.CONFLICT;
    }

    private static BigDecimal decimal(Object v) {
        if (v instanceof Float f) {
            return f.isNaN() || f.isInfinite() ? null : new BigDecimal(f.doubleValue());
        }
        if (v instanceof Double d) {
            return d.isNaN() || d.isInfinite() ? null : new BigDecimal(d);
        }
        return new BigDecimal(v.toString());
    }

    // ------------------------------------------------------------ the values

    private static final Object STRUCT_VALUE = new Object();

    static List<Object> values(Base base) {
        return switch (base) {
            case BOOLEAN -> List.of(false, true);
            case BYTE -> List.of(-128L, -1L, 0L, 1L, 127L, 128L, 255L);
            case CHAR -> List.of(0L, 65L, 65535L);
            case SHORT -> List.of(-32768L, -1L, 0L, 32767L, 32768L, 65535L);
            case INT ->
                    List.of(
                            (long) Integer.MIN_VALUE,
                            -1L,
                            0L,
                            16777217L,
                            (long) Integer.MAX_VALUE,
                            4294967295L);
            case LONG -> List.of(Long.MIN_VALUE, -1L, 0L, 1L, 9007199254740993L, Long.MAX_VALUE);
            case FLOAT ->
                    List.of(
                            0f,
                            -0f,
                            1.5f,
                            3f,
                            16777216f,
                            Float.MAX_VALUE,
                            Float.MIN_VALUE,
                            Float.NaN,
                            Float.POSITIVE_INFINITY,
                            -1f);
            case DOUBLE ->
                    List.of(
                            0d,
                            0.1d,
                            1d,
                            255d,
                            65536d,
                            4294967296d,
                            9.007199254740992E15,
                            1e300,
                            -1e300,
                            Double.NaN,
                            Double.NEGATIVE_INFINITY,
                            9.223372036854775807E18);
            case STRING ->
                    List.of(
                            "",
                            "0",
                            "1",
                            "12",
                            "-129",
                            "+7",
                            " 5 ",
                            "256",
                            "true",
                            "false",
                            "1.5",
                            "x",
                            "99999999999999999999",
                            "A");
            default -> List.of(STRUCT_VALUE);
        };
    }

    static List<Object> values(Kind kind) {
        List<Object> scalars = values(kind.base());
        if (!kind.array()) {
            return scalars;
        }
        List<Object> arrays = new ArrayList<>();
        arrays.add(new ArrayList<>());
        for (Object a : scalars) {
            arrays.add(new ArrayList<>(List.of(a)));
        }
        arrays.add(new ArrayList<>(List.of(scalars.get(0), scalars.get(scalars.size() - 1))));
        return arrays;
    }

    static boolean same(Object a, Object b) {
        if (a instanceof List<?> x && b instanceof List<?> y) {
            if (x.size() != y.size()) {
                return false;
            }
            for (int i = 0; i < x.size(); i++) {
                if (!same(x.get(i), y.get(i))) {
                    return false;
                }
            }
            return true;
        }
        if (a instanceof Float x && b instanceof Float y) {
            return Float.compare(x, y) == 0;
        }
        if (a instanceof Double x && b instanceof Double y) {
            return Double.compare(x, y) == 0;
        }
        return Objects.equals(a, b);
    }

    // ------------------------------------------------------------ the tests

    @Test
    void everyPairOfKindsHasTheResultOfTheOracle() {
        int pairs = 0;
        for (Kind older : SchemaTransitions.olderKinds()) {
            for (Kind newer : SchemaTransitions.newerKinds()) {
                var t = SchemaTransitions.of(older, newer);
                assertThat(t.result())
                        .as(older + " then " + newer)
                        .isEqualTo(oracleMerge(older, newer));
                pairs++;
            }
        }
        assertThat(pairs).isEqualTo(20 * 22);
    }

    @Test
    void everyConversionOfEveryBoundaryValueIsTheOracles() {
        for (Kind older : SchemaTransitions.olderKinds()) {
            for (Kind newer : SchemaTransitions.newerKinds()) {
                var t = SchemaTransitions.of(older, newer);
                for (var side : List.of(older, newer)) {
                    Kind from = side.base() == Base.OTHER_STRUCT ? side : side;
                    for (Object v : values(from)) {
                        Object actual = SchemaTransitions.convert(from, t.result(), v);
                        Object expected = oracleConvert(from, t.result(), v);
                        String label =
                                older
                                        + " then "
                                        + newer
                                        + ": "
                                        + from
                                        + " "
                                        + v
                                        + " -> "
                                        + t.result();
                        assertThat(same(actual, expected))
                                .as(label + " was " + actual + " expected " + expected)
                                .isTrue();
                        // the flags claim at least what happens
                        if (expected == SchemaTransitions.CONFLICT) {
                            assertThat(t.conflict()).as(label + " is a conflict").isTrue();
                            assertThat(t.lossy()).as(label + " is lossy").isTrue();
                        } else if (changed(expected, v)) {
                            assertThat(t.lossy()).as(label + " changed the value").isTrue();
                        }
                    }
                }
            }
        }
    }

    /** a number that is not the same number afterwards (rounded) */
    private static boolean changed(Object result, Object original) {
        if (original instanceof List<?> l && result instanceof List<?> r) {
            for (int i = 0; i < l.size(); i++) {
                if (changed(r.get(i), l.get(i))) {
                    return true;
                }
            }
            return false;
        }
        if (original instanceof Number a && result instanceof Number b) {
            BigDecimal x = decimal(a), y = decimal(b);
            return x != null && y != null && x.compareTo(y) != 0;
        }
        return false;
    }

    @Test
    void aWiderTypeAfterANarrowerOneKeepsEveryValue() {
        for (Base narrow : List.of(Base.BYTE, Base.SHORT, Base.INT)) {
            var t = SchemaTransitions.of(Kind.of(narrow), Kind.of(Base.LONG));
            assertThat(t.lossy()).isFalse();
            assertThat(t.conflict()).isFalse();
        }
        assertThat(SchemaTransitions.of(Kind.of(Base.LONG), Kind.of(Base.DOUBLE)).lossy()).isTrue();
        assertThat(SchemaTransitions.of(Kind.of(Base.LONG), Kind.of(Base.DOUBLE)).conflict())
                .isFalse();
    }

    @Test
    void aSeededRandomHistoryOfSixLayoutsConvertsAsTheOracle() {
        Random random = new Random(20261228L);
        List<Kind> choices = new ArrayList<>();
        for (Base b :
                List.of(
                        Base.BOOLEAN,
                        Base.BYTE,
                        Base.CHAR,
                        Base.SHORT,
                        Base.INT,
                        Base.LONG,
                        Base.FLOAT,
                        Base.DOUBLE,
                        Base.STRING,
                        Base.STRUCT)) {
            choices.add(Kind.of(b));
            choices.add(Kind.of(b).asArray());
        }
        for (int run = 0; run < 2000; run++) {
            List<Kind> history = new ArrayList<>();
            List<String> structNames = new ArrayList<>();
            for (int version = 1; version <= 6; version++) {
                Kind k = choices.get(random.nextInt(choices.size()));
                history.add(k);
                structNames.add(k.base() == Base.STRUCT ? (random.nextBoolean() ? "A" : "B") : "");
            }
            // fold the merge: kind and name of the merged field
            Kind merged = history.get(0);
            String mergedName = structNames.get(0);
            Kind oracleMerged = history.get(0);
            for (int i = 1; i < 6; i++) {
                Kind newer = history.get(i);
                boolean otherName =
                        merged.base() == Base.STRUCT
                                && newer.base() == Base.STRUCT
                                && !mergedName.equals(structNames.get(i));
                Kind newerKind = otherName ? new Kind(Base.OTHER_STRUCT, newer.array()) : newer;
                merged = SchemaTransitions.of(merged, newerKind).result();
                oracleMerged = oracleMerge(oracleMerged, newerKind);
                if (merged.base().isStruct()) {
                    mergedName = structNames.get(i);
                }
                assertThat(merged).as("history " + history + " step " + i).isEqualTo(oracleMerged);
            }
            // every version converts to the final kind as the oracle says
            for (int i = 0; i < 6; i++) {
                Kind from = history.get(i);
                Kind to = merged;
                if (from.base() == Base.STRUCT && to.base().isStruct()) {
                    to =
                            new Kind(
                                    structNames.get(i).equals(mergedName)
                                            ? Base.STRUCT
                                            : Base.OTHER_STRUCT,
                                    to.array());
                }
                List<Object> samples = values(from);
                Object v = samples.get(random.nextInt(samples.size()));
                Object actual = SchemaTransitions.convert(from, to, v);
                Object expected = oracleConvert(from, to, v);
                assertThat(same(actual, expected))
                        .as(
                                "history "
                                        + history
                                        + " v"
                                        + (i + 1)
                                        + " "
                                        + v
                                        + " -> "
                                        + to
                                        + ": "
                                        + actual
                                        + " vs "
                                        + expected)
                        .isTrue();
            }
        }
    }

    // ------------------------------------------------------------ the documentation

    private static final String BEGIN = "<!-- BEGIN GENERATED TRANSITIONS -->";
    private static final String END = "<!-- END GENERATED TRANSITIONS -->";

    @Test
    void theDocumentationTableIsGeneratedFromTheCode() throws Exception {
        Path doc = Path.of("docs/schema-evolution.md");
        String text = Files.readString(doc);
        int begin = text.indexOf(BEGIN);
        int end = text.indexOf(END);
        assertThat(begin).as("generated block in " + doc).isGreaterThanOrEqualTo(0);
        String expected = BEGIN + "\n\n" + SchemaTransitions.markdownTable() + "\n" + END;
        if (Boolean.getBoolean("regenerate.docs")) {
            Files.writeString(
                    doc, text.substring(0, begin) + expected + text.substring(end + END.length()));
            return;
        }
        assertThat(text.substring(begin, end + END.length()))
                .as(
                        "docs/schema-evolution.md is out of date: run the test with"
                                + " -Dregenerate.docs=true")
                .isEqualTo(expected);
    }
}

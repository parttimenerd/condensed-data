package me.bechberger.jfr;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jetbrains.annotations.Nullable;

/**
 * The table of every schema transition: what happens to a field when its kind changes between two
 * segments (for every ordered pair of field kinds), as data. {@link SchemaRegistry} merges layouts
 * with {@link #of(Kind, Kind)}, {@link me.bechberger.jfr.WritingJFRReader} converts values with
 * {@link #convert(Kind, Kind, Object)}, and {@code docs/schema-evolution.md} is generated from
 * {@link #markdownTable()} (a test fails when they differ).
 *
 * <p>A <em>kind</em> is the JFR type of a field (boolean, byte, char, short, int, long, float,
 * double, String, a struct) with the array flag. For a pair (older, newer) the table gives
 *
 * <ul>
 *   <li>the <b>result</b> kind of the merged field,
 *   <li>the <b>conversion</b> of the values of older segments and of newer segments into it,
 *   <li>whether that is <b>lossy</b> (a value can change: rounding, wrapping) and whether a value
 *       can be a <b>conflict</b> (it cannot be converted and becomes null, or zero for a primitive,
 *       and is reported).
 * </ul>
 *
 * Not in the table because they need no per-kind rule: fields added or removed or reordered (the
 * union, in order of first appearance, missing values are null or zero), event types added or
 * removed, annotation changes (labels, descriptions, categories, {@code @Timespan},
 * {@code @Timestamp}, {@code @DataAmount}, {@code @Percentage}, {@code @Unsigned}: those of the
 * newest segment, values of {@code Duration} and {@code Instant} are converted from the unit of
 * their own segment), constant pool versus inline structs (the newest), and names (case-sensitive:
 * {@code Value} and {@code value} are two fields).
 */
public final class SchemaTransitions {

    private SchemaTransitions() {}

    /** The base kinds of a field */
    public enum Base {
        BOOLEAN("boolean"),
        BYTE("byte"),
        CHAR("char"),
        SHORT("short"),
        INT("int"),
        LONG("long"),
        FLOAT("float"),
        DOUBLE("double"),
        STRING("String"),
        /** A struct (event, stack trace, thread, class, ...) */
        STRUCT("struct"),
        /** Only as the newer kind: a struct with another type name than the older struct */
        OTHER_STRUCT("other struct");

        public final String label;

        Base(String label) {
            this.label = label;
        }

        public boolean isIntegral() {
            return this == BYTE || this == CHAR || this == SHORT || this == INT || this == LONG;
        }

        public boolean isFloating() {
            return this == FLOAT || this == DOUBLE;
        }

        public boolean isNumeric() {
            return isIntegral() || isFloating();
        }

        public boolean isStruct() {
            return this == STRUCT || this == OTHER_STRUCT;
        }
    }

    /** A field kind: base and array flag */
    public record Kind(Base base, boolean array) {

        public static Kind of(Base base) {
            return new Kind(base, false);
        }

        public Kind asArray() {
            return new Kind(base, true);
        }

        public Kind element() {
            return new Kind(base, false);
        }

        /** Parses {@code int}, {@code long[]}, {@code struct}, ... */
        public static Kind parse(String text) {
            boolean array = text.endsWith("[]");
            String name = array ? text.substring(0, text.length() - 2) : text;
            for (Base b : Base.values()) {
                if (b.label.equals(name)) {
                    return new Kind(b, array);
                }
            }
            throw new IllegalArgumentException("Unknown field kind: " + text);
        }

        /** The kind of a JFR type name ({@code int}, {@code String}, anything else is a struct) */
        public static Kind ofJfrType(String typeName, boolean array) {
            Base base =
                    switch (typeName) {
                        case "boolean" -> Base.BOOLEAN;
                        case "byte" -> Base.BYTE;
                        case "char" -> Base.CHAR;
                        case "short" -> Base.SHORT;
                        case "int" -> Base.INT;
                        case "long" -> Base.LONG;
                        case "float" -> Base.FLOAT;
                        case "double" -> Base.DOUBLE;
                        case "String", "java.lang.String" -> Base.STRING;
                        default -> Base.STRUCT;
                    };
            return new Kind(base, array);
        }

        @Override
        public String toString() {
            return base.label + (array ? "[]" : "");
        }
    }

    /** The marker of a value that cannot be converted */
    public static final Object CONFLICT = new Object();

    /** How a value is converted. All conversions take and return the values of the reader. */
    public enum Conversion {
        /** The value is unchanged */
        IDENTITY("unchanged"),
        /** An integral value is kept if it fits the range of the target, else conflict */
        INTEGRAL_RANGE("kept if it fits the range, else conflict"),
        /** An integral value (or boolean) as a floating point number */
        TO_FLOATING("as floating point"),
        /** A floating point value as an integral number, only if it is a whole number in range */
        FLOATING_TO_INTEGRAL("kept if whole and in range, else conflict"),
        /** double to float: only if exactly representable */
        DOUBLE_TO_FLOAT("kept if exact, else conflict"),
        /** false is 0, true is 1 */
        BOOLEAN_TO_NUMBER("0 or 1"),
        /** 0 is false, 1 is true, anything else is a conflict */
        NUMBER_TO_BOOLEAN("0 and 1 only, else conflict"),
        /** The text of the value (a char as its character) */
        TO_STRING("as text"),
        /** A number from its text, if it parses */
        PARSE_NUMBER("parsed, else conflict"),
        /** A boolean from {@code true} or {@code false} */
        PARSE_BOOLEAN("true/false, else conflict"),
        /** A char from a text of one character */
        PARSE_CHAR("one character, else conflict"),
        /** The value is dropped, a conflict */
        CONFLICT_NULL("null, conflict"),
        /** The element conversion on every element of an array */
        ELEMENTWISE("each element converted"),
        /** A scalar as an array of one element */
        WRAP("array of one element"),
        /** An array of one element as its element, else conflict */
        UNWRAP("the element if there is exactly one, else conflict");

        public final String description;

        Conversion(String description) {
            this.description = description;
        }
    }

    /**
     * One row of the table
     *
     * @param older the kind in the older segments
     * @param newer the kind in the newer segments
     * @param result the kind of the merged field
     * @param olderToResult conversion of the values of older segments
     * @param newerToResult conversion of the values of newer segments
     * @param lossy a value can change
     * @param conflict a value can be a conflict
     */
    public record Transition(
            Kind older,
            Kind newer,
            Kind result,
            Conversion olderToResult,
            Conversion newerToResult,
            boolean lossy,
            boolean conflict) {}

    // ------------------------------------------------------------------ the rules

    private static final Map<Base, long[]> RANGES = new EnumMap<>(Base.class);

    static {
        // the range of values an integral kind carries: signed and unsigned values of its width
        RANGES.put(Base.BYTE, new long[] {-128L, 255L});
        RANGES.put(Base.SHORT, new long[] {-32768L, 65535L});
        RANGES.put(Base.CHAR, new long[] {0L, 65535L});
        RANGES.put(Base.INT, new long[] {Integer.MIN_VALUE, 4294967295L});
        RANGES.put(Base.LONG, new long[] {Long.MIN_VALUE, Long.MAX_VALUE});
    }

    /** Range of an integral kind: {min, max} */
    public static long[] range(Base integral) {
        return RANGES.get(integral).clone();
    }

    private static boolean fits(Base from, Base to) {
        long[] f = RANGES.get(from);
        long[] t = RANGES.get(to);
        return f[0] >= t[0] && f[1] <= t[1];
    }

    /** The merge result of two scalar bases (older, newer) */
    static Base mergeBase(Base older, Base newer) {
        if (older == newer) {
            return newer;
        }
        if (older.isIntegral() && newer.isIntegral()) {
            if (older == Base.LONG || newer == Base.LONG) {
                return Base.LONG;
            }
            if (older == Base.INT || newer == Base.INT) {
                return Base.INT;
            }
            // byte, short, char: the same kind or char with byte or short
            if (older == Base.CHAR || newer == Base.CHAR) {
                return Base.INT;
            }
            return Base.SHORT; // byte with short
        }
        if (older.isFloating() && newer.isFloating()) {
            return Base.DOUBLE;
        }
        if (older.isNumeric() && newer.isNumeric()) {
            Base integral = older.isIntegral() ? older : newer;
            Base floating = older.isFloating() ? older : newer;
            if (floating == Base.FLOAT
                    && (integral == Base.BYTE || integral == Base.SHORT || integral == Base.CHAR)) {
                return Base.FLOAT;
            }
            return Base.DOUBLE;
        }
        // incompatible (boolean, String, struct with something else): the newest
        return newer;
    }

    /** Merge result of two kinds */
    static Kind mergeKinds(Kind older, Kind newer) {
        if (older.array() && newer.array()) {
            return new Kind(mergeBase(older.base(), newer.base()), true);
        }
        if (!older.array() && !newer.array()) {
            return new Kind(mergeBase(older.base(), newer.base()), false);
        }
        // scalar and array: the newest, an array of the merged element kind if the newest is one
        Base merged = mergeBase(older.base(), newer.base());
        return newer.array() ? new Kind(merged, true) : new Kind(newer.base(), false);
    }

    /** The conversion for values of {@code from} into {@code to}, for every pair */
    public static Conversion conversion(Kind from, Kind to) {
        if (from.array() && to.array()) {
            return from.base() == to.base() ? Conversion.IDENTITY : Conversion.ELEMENTWISE;
        }
        if (!from.array() && to.array()) {
            return Conversion.WRAP;
        }
        if (from.array()) {
            return Conversion.UNWRAP;
        }
        return scalarConversion(from.base(), to.base());
    }

    private static Conversion scalarConversion(Base from, Base to) {
        if (from == to) {
            return Conversion.IDENTITY;
        }
        if (from.isStruct() || to.isStruct()) {
            // a struct becomes the same struct by name (converted by its own layout)
            return from.isStruct() && to == Base.STRUCT && from == Base.STRUCT
                    ? Conversion.IDENTITY
                    : Conversion.CONFLICT_NULL;
        }
        if (to == Base.STRING) {
            return Conversion.TO_STRING;
        }
        if (from == Base.STRING) {
            return switch (to) {
                case BOOLEAN -> Conversion.PARSE_BOOLEAN;
                case CHAR -> Conversion.PARSE_CHAR;
                default -> Conversion.PARSE_NUMBER;
            };
        }
        if (from == Base.BOOLEAN) {
            return to.isNumeric() ? Conversion.BOOLEAN_TO_NUMBER : Conversion.CONFLICT_NULL;
        }
        if (to == Base.BOOLEAN) {
            return Conversion.NUMBER_TO_BOOLEAN;
        }
        if (from.isIntegral() && to.isIntegral()) {
            return fits(from, to) ? Conversion.IDENTITY : Conversion.INTEGRAL_RANGE;
        }
        if (from.isIntegral() && to.isFloating()) {
            return Conversion.TO_FLOATING;
        }
        if (from.isFloating() && to.isIntegral()) {
            return Conversion.FLOATING_TO_INTEGRAL;
        }
        // float and double
        return from == Base.FLOAT ? Conversion.TO_FLOATING : Conversion.DOUBLE_TO_FLOAT;
    }

    /** Can the conversion change a value (rounding) or lose it (conflict)? */
    private static boolean isLossy(Kind from, Kind to) {
        if (from.array() && !to.array()) {
            return true;
        }
        if (to.array()) {
            return isLossy(from.element(), to.element());
        }
        Conversion c = scalarConversion(from.base(), to.base());
        return switch (c) {
            case IDENTITY, BOOLEAN_TO_NUMBER, TO_STRING -> false;
            // an int is rounded as a float, a long as a float or a double
            case TO_FLOATING ->
                    (from.base() == Base.INT && to.base() == Base.FLOAT)
                            || from.base() == Base.LONG;
            default -> true;
        };
    }

    /** Can the conversion produce a conflict? */
    private static boolean canConflict(Kind from, Kind to) {
        if (from.array() && !to.array()) {
            return true;
        }
        if (to.array()) {
            return canConflict(from.element(), to.element());
        }
        return switch (scalarConversion(from.base(), to.base())) {
            case IDENTITY, TO_FLOATING, BOOLEAN_TO_NUMBER, TO_STRING -> false;
            default -> true;
        };
    }

    private static final Map<Kind, Map<Kind, Transition>> TABLE = new HashMap<>();
    private static final List<Kind> OLDER_KINDS = new ArrayList<>();
    private static final List<Kind> NEWER_KINDS = new ArrayList<>();

    static {
        for (Base base : Base.values()) {
            for (boolean array : new boolean[] {false, true}) {
                Kind kind = new Kind(base, array);
                NEWER_KINDS.add(kind);
                if (base != Base.OTHER_STRUCT) {
                    OLDER_KINDS.add(kind);
                }
            }
        }
        for (Kind older : OLDER_KINDS) {
            Map<Kind, Transition> row = new HashMap<>();
            for (Kind newer : NEWER_KINDS) {
                Kind result = mergeKinds(older, newer);
                Conversion olderConversion = conversion(older, result);
                Conversion newerConversion = conversion(newer, result);
                boolean lossy = isLossy(older, result) || isLossy(newer, result);
                boolean conflict = canConflict(older, result) || canConflict(newer, result);
                row.put(
                        newer,
                        new Transition(
                                older,
                                newer,
                                result,
                                olderConversion,
                                newerConversion,
                                lossy,
                                conflict));
            }
            TABLE.put(older, row);
        }
    }

    /**
     * The row of the table for a pair of kinds (the newer struct kind: {@code OTHER_STRUCT} for
     * another name)
     */
    public static Transition of(Kind older, Kind newer) {
        var row =
                TABLE.get(
                        older.base() == Base.OTHER_STRUCT
                                ? new Kind(Base.STRUCT, older.array())
                                : older);
        return row.get(newer);
    }

    /** All older kinds of the table */
    public static List<Kind> olderKinds() {
        return List.copyOf(OLDER_KINDS);
    }

    /** All newer kinds of the table */
    public static List<Kind> newerKinds() {
        return List.copyOf(NEWER_KINDS);
    }

    // ------------------------------------------------------------------ values

    /**
     * Converts a value of kind {@code from} to kind {@code to}.
     *
     * @return the converted value, null for null, {@link #CONFLICT} if it cannot be converted (the
     *     caller writes null or zero and reports it)
     */
    public static @Nullable Object convert(Kind from, Kind to, @Nullable Object value) {
        if (value == null) {
            return null;
        }
        Conversion conversion = conversion(from, to);
        return convert(conversion, from, to, value);
    }

    @SuppressWarnings("unchecked")
    private static @Nullable Object convert(
            Conversion conversion, Kind from, Kind to, Object value) {
        // timestamps and timespans are a long that the reader gives as Instant and Duration
        Object plain = value;
        switch (conversion) {
            case IDENTITY:
                return value;
            case CONFLICT_NULL:
                return CONFLICT;
            case WRAP:
                {
                    Object element = convert(from.element(), to.element(), value);
                    if (element == CONFLICT) {
                        return CONFLICT;
                    }
                    List<Object> list = new ArrayList<>();
                    list.add(element);
                    return list;
                }
            case UNWRAP:
                {
                    List<Object> list = (List<Object>) value;
                    if (list.size() != 1) {
                        return CONFLICT;
                    }
                    return convert(from.element(), to, list.get(0));
                }
            case ELEMENTWISE:
                {
                    List<Object> result = new ArrayList<>();
                    for (Object element : (List<Object>) value) {
                        Object converted = convert(from.element(), to.element(), element);
                        // an element that cannot be converted has no value
                        result.add(converted == CONFLICT ? null : converted);
                    }
                    return result;
                }
            default:
                break;
        }
        if (conversion == Conversion.TO_STRING
                && (plain instanceof Instant || plain instanceof Duration)) {
            return plain.toString();
        }
        if (plain instanceof Instant instant) {
            plain = instant.getEpochSecond() * 1_000_000_000L + instant.getNano();
        } else if (plain instanceof Duration duration) {
            plain = duration.toNanos();
        }
        return convertScalar(conversion, from.base(), to.base(), plain);
    }

    private static Object convertScalar(Conversion conversion, Base from, Base to, Object value) {
        switch (conversion) {
            case INTEGRAL_RANGE:
                {
                    long v = ((Number) value).longValue();
                    long[] range = RANGES.get(to);
                    return v >= range[0] && v <= range[1] ? (Object) v : CONFLICT;
                }
            case TO_FLOATING:
                {
                    if (value instanceof Boolean b) {
                        return to == Base.FLOAT ? (Object) (b ? 1f : 0f) : (Object) (b ? 1d : 0d);
                    }
                    if (from == Base.FLOAT) {
                        return (double) ((Number) value).floatValue();
                    }
                    // integral to float or double: rounded once, from the long
                    long v = ((Number) value).longValue();
                    return to == Base.FLOAT ? (Object) (float) v : (Object) (double) v;
                }
            case FLOATING_TO_INTEGRAL:
                {
                    double d = ((Number) value).doubleValue();
                    if (Double.isNaN(d) || Double.isInfinite(d) || d != Math.rint(d)) {
                        return CONFLICT;
                    }
                    long[] range = RANGES.get(to);
                    if (d < range[0] || d > range[1] || d >= 9.223372036854775807E18) {
                        return CONFLICT;
                    }
                    return (long) d;
                }
            case DOUBLE_TO_FLOAT:
                {
                    double d = ((Number) value).doubleValue();
                    float f = (float) d;
                    return (double) f == d || Double.isNaN(d) ? (Object) f : CONFLICT;
                }
            case BOOLEAN_TO_NUMBER:
                {
                    long v = ((Boolean) value) ? 1L : 0L;
                    if (to.isFloating()) {
                        return to == Base.FLOAT ? (Object) (float) v : (Object) (double) v;
                    }
                    return v;
                }
            case NUMBER_TO_BOOLEAN:
                {
                    double d = ((Number) value).doubleValue();
                    return d == 0 ? (Object) false : d == 1 ? (Object) true : CONFLICT;
                }
            case TO_STRING:
                {
                    if (from == Base.CHAR) {
                        return String.valueOf((char) ((Number) value).longValue());
                    }
                    if (from == Base.FLOAT) {
                        return Float.toString(((Number) value).floatValue());
                    }
                    return String.valueOf(value);
                }
            case PARSE_BOOLEAN:
                {
                    String s = ((String) value).trim();
                    return s.equals("true")
                            ? (Object) true
                            : s.equals("false") ? (Object) false : CONFLICT;
                }
            case PARSE_CHAR:
                {
                    String s = (String) value;
                    return s.length() == 1 ? (Object) (long) s.charAt(0) : CONFLICT;
                }
            case PARSE_NUMBER:
                {
                    String s = ((String) value).trim();
                    try {
                        if (to.isIntegral()) {
                            long v = Long.parseLong(s);
                            long[] range = RANGES.get(to);
                            return v >= range[0] && v <= range[1] ? (Object) v : CONFLICT;
                        }
                        double d = Double.parseDouble(s);
                        return to == Base.FLOAT ? (Object) (float) d : (Object) d;
                    } catch (NumberFormatException e) {
                        return CONFLICT;
                    }
                }
            default:
                throw new IllegalStateException("No scalar conversion " + conversion);
        }
    }

    // ------------------------------------------------------------------ docs

    /** The Markdown of every row of the table, as in {@code docs/schema-evolution.md} */
    public static String markdownTable() {
        StringBuilder sb = new StringBuilder();
        sb.append("| older | newer | result | older values | newer values | lossy | conflict |\n");
        sb.append("|---|---|---|---|---|---|---|\n");
        for (Kind older : OLDER_KINDS) {
            for (Kind newer : NEWER_KINDS) {
                Transition t = of(older, newer);
                sb.append("| ")
                        .append(older)
                        .append(" | ")
                        .append(newer)
                        .append(" | ")
                        .append(t.result())
                        .append(" | ")
                        .append(t.olderToResult().description)
                        .append(" | ")
                        .append(t.newerToResult().description)
                        .append(" | ")
                        .append(t.lossy() ? "yes" : "no")
                        .append(" | ")
                        .append(t.conflict() ? "yes" : "no")
                        .append(" |\n");
            }
        }
        return sb.toString();
    }
}

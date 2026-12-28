package me.bechberger.jfr;

import static me.bechberger.condensed.Util.toNanoSeconds;

import java.time.Duration;
import java.time.Instant;
import org.jetbrains.annotations.Nullable;
import org.openjdk.jmc.flightrecorder.writer.api.TypedField;
import org.openjdk.jmc.flightrecorder.writer.api.TypedValue;

@JMCDependent
public class TypeUtil {
    public static long toLong(Object longable) {
        if (longable instanceof Float) {
            return (long) (float) (Float) longable;
        }
        if (longable instanceof Double) {
            return (long) (double) (Double) longable;
        }
        return (long) longable;
    }

    /**
     * Turns a value read from a segment into a value of the (merged) JFR type of the field, with
     * the conversions of schema evolution: integral types widen, numbers, booleans and characters
     * become strings, strings that parse become numbers.
     *
     * @return the value, null if the value is not a primitive/string, or cannot be converted
     *     (callers tell a struct value from a conflict)
     */
    public static @Nullable TypedValue getTypedPrimitiveValue(TypedField field, Object value) {
        if (value == null) {
            return null;
        }
        var type = field.getType();
        String typeName = type.getTypeName();
        boolean stringTarget = typeName.equals("String") || typeName.equals("java.lang.String");
        if (stringTarget) {
            if (value instanceof String s) {
                return type.asValue(s);
            }
            if (value instanceof Number
                    || value instanceof Boolean
                    || value instanceof Character
                    || value instanceof Instant
                    || value instanceof Duration) {
                return type.asValue(String.valueOf(value));
            }
            return null;
        }
        if (value instanceof Instant) {
            // improve
            return type.asValue(toNanoSeconds((Instant) value));
        }
        if (value instanceof Duration) {
            return type.asValue(((Duration) value).toNanos());
        }
        return switch (typeName) {
            case "boolean" -> {
                if (value instanceof Boolean b) {
                    yield type.asValue((boolean) b);
                }
                if (value instanceof String s && (s.equals("true") || s.equals("false"))) {
                    yield type.asValue(Boolean.parseBoolean(s));
                }
                yield null;
            }
            case "byte", "char", "short", "int", "long" -> {
                Long number = toIntegral(value);
                if (number == null) {
                    yield null;
                }
                long l = number;
                yield switch (typeName) {
                    case "byte" -> type.asValue((byte) l);
                    case "char" -> type.asValue((char) l);
                    case "short" -> type.asValue((short) l);
                    case "int" -> type.asValue((int) l);
                    default -> type.asValue(l);
                };
            }
            case "float", "double" -> {
                Double number = toFloating(value);
                if (number == null) {
                    yield null;
                }
                yield typeName.equals("float")
                        ? type.asValue((float) (double) number)
                        : type.asValue((double) number);
            }
            default -> {
                if (value instanceof String) {
                    yield type.asValue((String) value);
                }
                yield null;
            }
        };
    }

    private static @Nullable Long toIntegral(Object value) {
        if (value instanceof Long
                || value instanceof Integer
                || value instanceof Short
                || value instanceof Byte) {
            return ((Number) value).longValue();
        }
        if (value instanceof Character c) {
            return (long) c;
        }
        if (value instanceof Double || value instanceof Float) {
            double d = ((Number) value).doubleValue();
            if (d == Math.rint(d) && d >= Long.MIN_VALUE && d < Long.MAX_VALUE) {
                return (long) d;
            }
            return null;
        }
        if (value instanceof String s) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private static @Nullable Double toFloating(Object value) {
        if (value instanceof Number n) {
            return n.doubleValue();
        }
        if (value instanceof String s) {
            try {
                return Double.parseDouble(s.trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }
}

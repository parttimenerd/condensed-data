package me.bechberger.condensed.types;

import static me.bechberger.condensed.types.TypeCollection.FLOAT_ID;

import me.bechberger.condensed.CondensedInputStream;
import me.bechberger.condensed.CondensedOutputStream;

/** A floating point type */
public class FloatType extends CondensedType<Number, Number> {

    public enum Type {
        FLOAT32(32),
        FLOAT64(64),
        /** Same range as float32 but less precision */
        BFLOAT16(16),
        /** IEEE 754 binary16 */
        FLOAT16(16),
        /**
         * Per value float32 if the value fits (finite values within the normal range of a float,
         * zero, NaN, infinities), else float64: one tag byte per value. Not readable by versions
         * before 0.1.5.
         */
        ADAPTIVE32(32),
        /** Per value float16, else float32, else float64 (as {@link #ADAPTIVE32}) */
        ADAPTIVE16(16);

        public final int width;

        Type(int width) {
            this.width = width;
        }

        public static Type fromId(int id) {
            if (id < 0 || id >= values().length) {
                throw new me.bechberger.condensed.RIOException("Invalid float type: " + id);
            }
            return values()[id];
        }

        @Override
        public String toString() {
            return name().toLowerCase();
        }
    }

    private final Type type;

    public FloatType(int id, String name, String description, Type type) {
        super(id, name, description);
        this.type = type;
    }

    public FloatType(int id, String name, String description) {
        this(id, name, description, Type.FLOAT32);
    }

    public FloatType(int id) {
        this(id, "float", "A floating point number", Type.FLOAT32);
    }

    public FloatType(int id, Type type) {
        this(id, type.toString(), "", type);
    }

    @Override
    public boolean equals(Object obj) {
        if (!super.equals(obj)) {
            return false;
        }
        if (!(obj instanceof FloatType other)) {
            return false;
        }
        return this.type == other.type;
    }

    @Override
    public int hashCode() {
        return super.hashCode() * 31 + type.hashCode();
    }

    @Override
    public SpecifiedType<FloatType> getSpecifiedType() {
        return SPECIFIED_TYPE;
    }

    /** Adaptive tags */
    private static final int TAG_FLOAT16 = 0, TAG_FLOAT32 = 1, TAG_FLOAT64 = 2;

    private static boolean fitsFloat16(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value) || value == 0) {
            return true;
        }
        double magnitude = Math.abs(value);
        // the normal range of a half float: 2^-14 .. 65504
        return magnitude >= 0.00006103515625 && magnitude <= 65504.0;
    }

    private static boolean fitsFloat32(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value) || value == 0) {
            return true;
        }
        double magnitude = Math.abs(value);
        return magnitude >= Float.MIN_NORMAL && magnitude <= Float.MAX_VALUE;
    }

    @Override
    public void writeTo(CondensedOutputStream out, Number value) {
        switch (type) {
            case ADAPTIVE16, ADAPTIVE32 -> {
                double d = value.doubleValue();
                if (type == Type.ADAPTIVE16 && fitsFloat16(d)) {
                    out.writeSingleByte(TAG_FLOAT16);
                    out.writeFloat16((float) d);
                } else if (fitsFloat32(d)) {
                    out.writeSingleByte(TAG_FLOAT32);
                    out.writeFloat((float) d);
                } else {
                    out.writeSingleByte(TAG_FLOAT64);
                    out.writeDouble(d);
                }
            }
            case FLOAT32 -> out.writeFloat(value.floatValue());
            case FLOAT64 -> out.writeDouble(value.doubleValue());
            case BFLOAT16 -> out.writeBFloat16(value.floatValue());
            case FLOAT16 -> out.writeFloat16(value.floatValue());
        }
    }

    @Override
    public Number readFrom(CondensedInputStream in) {
        return switch (type) {
            case FLOAT32 -> in.readFloat();
            case FLOAT64 -> in.readDouble();
            case BFLOAT16 -> in.readBFloat16();
            case FLOAT16 -> in.readFloat16();
            case ADAPTIVE16, ADAPTIVE32 -> {
                int tag = (int) in.readUnsignedLong(1);
                yield switch (tag) {
                    case TAG_FLOAT16 -> (Number) (double) in.readFloat16();
                    case TAG_FLOAT32 -> (Number) (double) in.readFloat();
                    case TAG_FLOAT64 -> (Number) in.readDouble();
                    default ->
                            throw new me.bechberger.condensed.RIOException(
                                    "Invalid adaptive float tag: " + tag);
                };
            }
        };
    }

    public static final SpecifiedType<FloatType> SPECIFIED_TYPE =
            new SpecifiedType<>() {
                @Override
                public int id() {
                    return FLOAT_ID;
                }

                @Override
                public String name() {
                    return "float";
                }

                @Override
                public void writeInnerTypeSpecification(
                        CondensedOutputStream out, FloatType typeInstance) {
                    out.writeSingleByte(typeInstance.type.ordinal());
                }

                @Override
                public FloatType readInnerTypeSpecification(
                        CondensedInputStream in, int id, String name, String description) {
                    return (FloatType)
                            in.getTypeCollection()
                                    .addType(
                                            new FloatType(
                                                    id,
                                                    name,
                                                    description,
                                                    Type.fromId((int) in.readUnsignedLong(1))));
                }

                @Override
                public FloatType getDefaultType(int id) {
                    return new FloatType(id);
                }

                @Override
                public boolean isPrimitive() {
                    return true;
                }
            };
}

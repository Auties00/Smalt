package com.github.auties00.smalt.image.tiff;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;

/**
 * Holds one entry of a TIFF image file directory: its tag number, its field type and its values.
 *
 * <p>{@link TiffPages#tags(int)} reads the entries of a page this way, whatever their tag, and
 * {@link TiffEncoderOptions.Builder#tag(TiffTag)} writes entries the encoder does not otherwise write.
 * The values are held in a byte order of their own and written in the file's byte order, element by
 * element. Integer values of any width read as {@code long}s ({@link #longs()}), numeric values of any
 * type as {@code double}s ({@link #doubles()}), and text as a string ({@link #text()}).
 *
 * <p>Instances are immutable and thread-safe; {@link #bytes()} returns a copy.
 */
public final class TiffTag {
    /**
     * The tag number, from 0 to 65535.
     */
    private final int number;

    /**
     * The field type.
     */
    private final Type type;

    /**
     * The values, little-endian element by element (each half of a rational on its own).
     */
    private final byte[] values;

    /**
     * Enumerates the field types of TIFF 6.0 (section 2), TIFF Technical Note 1 ({@code IFD}) and
     * BigTIFF ({@code LONG8}, {@code SLONG8}, {@code IFD8}).
     */
    public enum Type {
        /**
         * An 8-bit unsigned integer (code 1).
         */
        BYTE(1, 1),

        /**
         * An 8-bit byte holding a 7-bit ASCII code; text ends with a NUL (code 2).
         */
        ASCII(2, 1),

        /**
         * A 16-bit unsigned integer (code 3).
         */
        SHORT(3, 2),

        /**
         * A 32-bit unsigned integer (code 4).
         */
        LONG(4, 4),

        /**
         * Two {@link #LONG} values, a numerator and a denominator (code 5).
         */
        RATIONAL(5, 8),

        /**
         * An 8-bit signed integer (code 6).
         */
        SBYTE(6, 1),

        /**
         * An 8-bit byte whose meaning the tag defines (code 7).
         */
        UNDEFINED(7, 1),

        /**
         * A 16-bit signed integer (code 8).
         */
        SSHORT(8, 2),

        /**
         * A 32-bit signed integer (code 9).
         */
        SLONG(9, 4),

        /**
         * Two {@link #SLONG} values, a numerator and a denominator (code 10).
         */
        SRATIONAL(10, 8),

        /**
         * A single precision IEEE 754 number (code 11).
         */
        FLOAT(11, 4),

        /**
         * A double precision IEEE 754 number (code 12).
         */
        DOUBLE(12, 8),

        /**
         * A 32-bit offset of a sub-directory (code 13).
         */
        IFD(13, 4),

        /**
         * A 64-bit unsigned integer, in BigTIFF files only (code 16).
         */
        LONG8(16, 8),

        /**
         * A 64-bit signed integer, in BigTIFF files only (code 17).
         */
        SLONG8(17, 8),

        /**
         * A 64-bit offset of a sub-directory, in BigTIFF files only (code 18).
         */
        IFD8(18, 8);

        /**
         * The type code.
         */
        private final int code;

        /**
         * The size of one element in bytes.
         */
        private final int size;

        /**
         * Constructs a constant.
         *
         * @param code the type code
         * @param size the size of one element in bytes
         */
        Type(int code, int size) {
            this.code = code;
            this.size = size;
        }

        /**
         * {@return the type code stored in a directory entry}
         */
        public int code() {
            return code;
        }

        /**
         * {@return the size of one element in bytes: 1, 2, 4 or 8}
         */
        public int size() {
            return size;
        }

        /**
         * {@return whether the elements are integers}
         */
        public boolean isInteger() {
            return switch (this) {
                case BYTE, SHORT, LONG, SBYTE, SSHORT, SLONG, IFD, LONG8, SLONG8, IFD8 -> true;
                default -> false;
            };
        }

        /**
         * {@return whether the type exists only in BigTIFF files}
         */
        public boolean isBigTiff() {
            return this == LONG8 || this == SLONG8 || this == IFD8;
        }

        /**
         * Returns the type of a type code.
         *
         * @param code the type code
         * @return the type
         * @throws IllegalArgumentException if no type has the code
         */
        public static Type of(int code) {
            var type = find(code);
            if (type == null) {
                throw new IllegalArgumentException("TIFF field type " + code + " is not defined");
            }
            return type;
        }

        /**
         * Returns the type of a type code, or {@code null}.
         *
         * @param code the type code
         * @return the type, or {@code null} when no type has the code
         */
        static Type find(int code) {
            for (var type : values()) {
                if (type.code == code) {
                    return type;
                }
            }
            return null;
        }
    }

    /**
     * Constructs an entry over little-endian values.
     *
     * @param number the tag number
     * @param type the field type
     * @param values the values, little-endian, a whole number of elements; not copied
     */
    private TiffTag(int number, Type type, byte[] values) {
        if (number < 0 || number > 0xFFFF) {
            throw new IllegalArgumentException("TIFF tag number " + number + " is not in [0, 65535]");
        }
        this.number = number;
        this.type = Objects.requireNonNull(type, "type");
        this.values = values;
    }

    /**
     * Reads an entry from the bytes of a directory entry.
     *
     * @param number the tag number
     * @param type the field type
     * @param stored the values as the file stores them
     * @param little whether the file is little-endian
     * @return the entry
     */
    static TiffTag read(int number, Type type, byte[] stored, boolean little) {
        var length = stored.length - stored.length % type.size();
        var values = Arrays.copyOf(stored, length);
        if (!little) {
            swap(values, type);
        }
        return new TiffTag(number, type, values);
    }

    /**
     * Returns an entry of integers.
     *
     * @param number the tag number, from 0 to 65535
     * @param type an integer type other than {@link Type#IFD} and {@link Type#IFD8}, whose offsets
     * would not survive the write
     * @param values the elements, each in the range of the type; copied
     * @return the entry
     * @throws IllegalArgumentException if the number is out of range, the type is not an integer type or
     * is a sub-directory type, or an element does not fit the type
     */
    public static TiffTag ofIntegers(int number, Type type, long... values) {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(values, "values");
        if (!type.isInteger() || type == Type.IFD || type == Type.IFD8) {
            throw new IllegalArgumentException(type + " is not a type of integer values");
        }
        var bytes = new byte[values.length * type.size()];
        for (var i = 0; i < values.length; i++) {
            var value = values[i];
            var fits = switch (type) {
                case BYTE -> value >= 0 && value <= 0xFF;
                case SBYTE -> value >= Byte.MIN_VALUE && value <= Byte.MAX_VALUE;
                case SHORT -> value >= 0 && value <= 0xFFFF;
                case SSHORT -> value >= Short.MIN_VALUE && value <= Short.MAX_VALUE;
                case LONG -> value >= 0 && value <= 0xFFFF_FFFFL;
                case SLONG -> value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE;
                case LONG8 -> value >= 0;
                default -> true;
            };
            if (!fits) {
                throw new IllegalArgumentException("value " + value + " does not fit a " + type);
            }
            put(bytes, i * type.size(), value, type.size());
        }
        return new TiffTag(number, type, bytes);
    }

    /**
     * Returns an entry of fractions.
     *
     * @param number the tag number, from 0 to 65535
     * @param type {@link Type#RATIONAL} or {@link Type#SRATIONAL}
     * @param terms the numerator and the denominator of each fraction, alternating, each in the range of a
     * {@link Type#LONG} (unsigned) or a {@link Type#SLONG} (signed); copied
     * @return the entry
     * @throws IllegalArgumentException if the number is out of range, the type is not a fraction type, the
     * number of terms is odd or a term does not fit the type
     */
    public static TiffTag ofRationals(int number, Type type, long... terms) {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(terms, "terms");
        if (type != Type.RATIONAL && type != Type.SRATIONAL) {
            throw new IllegalArgumentException(type + " is not a fraction type");
        }
        if (terms.length % 2 != 0) {
            throw new IllegalArgumentException("a fraction needs a numerator and a denominator");
        }
        var bytes = new byte[terms.length * 4];
        for (var i = 0; i < terms.length; i++) {
            var term = terms[i];
            var fits = type == Type.RATIONAL ? term >= 0 && term <= 0xFFFF_FFFFL
                    : term >= Integer.MIN_VALUE && term <= Integer.MAX_VALUE;
            if (!fits) {
                throw new IllegalArgumentException("term " + term + " does not fit a " + type);
            }
            put(bytes, i * 4, term, 4);
        }
        return new TiffTag(number, type, bytes);
    }

    /**
     * Returns an entry of floating-point numbers.
     *
     * @param number the tag number, from 0 to 65535
     * @param type {@link Type#FLOAT}, whose elements are the values rounded to the nearest float, or
     * {@link Type#DOUBLE}
     * @param values the elements; copied
     * @return the entry
     * @throws IllegalArgumentException if the number is out of range or the type is not a floating-point
     * type
     */
    public static TiffTag ofReals(int number, Type type, double... values) {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(values, "values");
        if (type != Type.FLOAT && type != Type.DOUBLE) {
            throw new IllegalArgumentException(type + " is not a floating-point type");
        }
        var bytes = new byte[values.length * type.size()];
        for (var i = 0; i < values.length; i++) {
            var bits = type == Type.FLOAT ? Float.floatToRawIntBits((float) values[i]) & 0xFFFF_FFFFL
                    : Double.doubleToRawLongBits(values[i]);
            put(bytes, i * type.size(), bits, type.size());
        }
        return new TiffTag(number, type, bytes);
    }

    /**
     * Returns an {@link Type#ASCII} entry holding a text and its terminating NUL.
     *
     * @param number the tag number, from 0 to 65535
     * @param text the text, written as UTF-8 (which is ASCII for ASCII text); a NUL inside it separates
     * strings, as TIFF 6.0 allows
     * @return the entry
     * @throws IllegalArgumentException if the number is out of range
     */
    public static TiffTag ofAscii(int number, String text) {
        Objects.requireNonNull(text, "text");
        var encoded = text.getBytes(StandardCharsets.UTF_8);
        return new TiffTag(number, Type.ASCII, Arrays.copyOf(encoded, encoded.length + 1));
    }

    /**
     * Returns an entry of bytes of type {@link Type#UNDEFINED}, {@link Type#BYTE} or {@link Type#SBYTE}.
     *
     * @param number the tag number, from 0 to 65535
     * @param type {@link Type#UNDEFINED}, {@link Type#BYTE} or {@link Type#SBYTE}
     * @param bytes the elements; copied
     * @return the entry
     * @throws IllegalArgumentException if the number is out of range or the type is not a byte type
     */
    public static TiffTag ofBytes(int number, Type type, byte[] bytes) {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(bytes, "bytes");
        if (type != Type.UNDEFINED && type != Type.BYTE && type != Type.SBYTE) {
            throw new IllegalArgumentException(type + " is not a byte type");
        }
        return new TiffTag(number, type, bytes.clone());
    }

    /**
     * {@return the tag number, from 0 to 65535}
     */
    public int number() {
        return number;
    }

    /**
     * {@return the field type}
     */
    public Type type() {
        return type;
    }

    /**
     * {@return the number of values: of elements, a fraction counting as one}
     */
    public int count() {
        return values.length / type.size();
    }

    /**
     * Returns the values as bytes, each element little-endian.
     *
     * @return a copy of the values; for text, the stored bytes with their NUL characters
     */
    public byte[] bytes() {
        return values.clone();
    }

    /**
     * Returns the values of an integer entry, sign-extended for signed types and zero-extended otherwise.
     *
     * <p>A {@link Type#LONG8} or {@link Type#IFD8} element of {@code 2^63} or more is returned as the
     * negative {@code long} with the same bits.
     *
     * @return the elements
     * @throws IllegalStateException if the entry is not of an integer type
     */
    public long[] longs() {
        if (!type.isInteger()) {
            throw new IllegalStateException("the TIFF tag " + number + " holds " + type + " values, not integers");
        }
        var result = new long[count()];
        for (var i = 0; i < result.length; i++) {
            result[i] = integer(i * type.size(), type);
        }
        return result;
    }

    /**
     * Returns the values of a numeric entry as reals: integers as their value, fractions as their
     * quotient ({@code NaN} or an infinity for a zero denominator) and floating-point numbers widened.
     *
     * @return the elements
     * @throws IllegalStateException if the entry holds text or {@link Type#UNDEFINED} bytes
     */
    public double[] doubles() {
        if (type == Type.ASCII || type == Type.UNDEFINED) {
            throw new IllegalStateException("the TIFF tag " + number + " holds " + type + " values, not numbers");
        }
        var result = new double[count()];
        for (var i = 0; i < result.length; i++) {
            var at = i * type.size();
            result[i] = switch (type) {
                case RATIONAL -> (double) integer(at, Type.LONG) / integer(at + 4, Type.LONG);
                case SRATIONAL -> (double) integer(at, Type.SLONG) / integer(at + 4, Type.SLONG);
                case FLOAT -> Float.intBitsToFloat((int) integer(at, Type.LONG));
                case DOUBLE -> Double.longBitsToDouble(integer(at, Type.LONG8));
                case LONG8, IFD8 -> {
                    var value = integer(at, type);
                    yield value >= 0 ? value : 0x1p64 + value;
                }
                default -> integer(at, type);
            };
        }
        return result;
    }

    /**
     * Returns the text of an {@link Type#ASCII}, {@link Type#BYTE} or {@link Type#UNDEFINED} entry, up to
     * its first NUL.
     *
     * @return the text, decoded as UTF-8
     * @throws IllegalStateException if the entry holds numbers of another type
     */
    public String text() {
        if (type != Type.ASCII && type != Type.BYTE && type != Type.UNDEFINED) {
            throw new IllegalStateException("the TIFF tag " + number + " holds " + type + " values, not text");
        }
        var end = 0;
        while (end < values.length && values[end] != 0) {
            end++;
        }
        return new String(values, 0, end, StandardCharsets.UTF_8);
    }

    /**
     * Returns the values in a byte order.
     *
     * @param little whether the elements are little-endian
     * @return the bytes, a copy when big-endian
     */
    byte[] stored(boolean little) {
        if (little) {
            return values;
        }
        var swapped = values.clone();
        swap(swapped, type);
        return swapped;
    }

    /**
     * Reads one little-endian element.
     *
     * @param at the offset of the element
     * @param as the type the element is read as
     * @return the element, sign-extended for signed types
     */
    private long integer(int at, Type as) {
        var size = as == Type.RATIONAL || as == Type.SRATIONAL ? 4 : as.size();
        var value = 0L;
        for (var i = size - 1; i >= 0; i--) {
            value = value << 8 | (values[at + i] & 0xFF);
        }
        return switch (as) {
            case SBYTE -> (byte) value;
            case SSHORT -> (short) value;
            case SLONG, SRATIONAL -> (int) value;
            default -> value;
        };
    }

    /**
     * Writes one little-endian value.
     *
     * @param out the destination
     * @param at the index of the first byte
     * @param value the value; bits above {@code 8 * size} are ignored
     * @param size the number of bytes
     */
    private static void put(byte[] out, int at, long value, int size) {
        for (var i = 0; i < size; i++) {
            out[at + i] = (byte) (value >>> (8 * i));
        }
    }

    /**
     * Reverses the bytes of each element (each term of a fraction).
     *
     * @param data the values, changed in place
     * @param type the field type
     */
    private static void swap(byte[] data, Type type) {
        var size = type == Type.RATIONAL || type == Type.SRATIONAL ? 4 : type.size();
        for (var at = 0; at + size <= data.length; at += size) {
            for (int i = at, j = at + size - 1; i < j; i++, j--) {
                var t = data[i];
                data[i] = data[j];
                data[j] = t;
            }
        }
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof TiffTag that && number == that.number && type == that.type
                && Arrays.equals(values, that.values);
    }

    @Override
    public int hashCode() {
        return (31 * number + type.hashCode()) * 31 + Arrays.hashCode(values);
    }

    @Override
    public String toString() {
        var shown = switch (type) {
            case ASCII -> '"' + text() + '"';
            case UNDEFINED -> values.length + " bytes";
            default -> count() > 16 ? count() + " values" : Arrays.toString(doubles());
        };
        return "TiffTag[number=" + number + ", type=" + type + ", count=" + count() + ", values=" + shown + "]";
    }
}

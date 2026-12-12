package com.github.auties00.smalt.image.metadata;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.limits.LimitChecks;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Decodes Concise Binary Object Representation data, RFC 8949, into Java values: the claims and
 * assertions of C2PA manifests.
 *
 * <p>Unsigned and negative integers become {@link Long}, or {@link BigInteger} when they do not
 * fit; byte strings {@code byte[]}; text strings {@link String}; arrays unmodifiable {@link List}s;
 * maps unmodifiable {@link Map}s in encoded order, keyed by the decoded key, a key that is not a
 * text string becoming its {@link String#valueOf(Object) string form}; tagged items their content;
 * {@code false} and {@code true} {@link Boolean}; {@code null} and {@code undefined} {@code null};
 * floating-point numbers {@link Double}. Indefinite-length strings, arrays and maps are accepted.
 */
final class Cbor {
    /**
     * The value of the break code that ends an indefinite-length item.
     */
    private static final Object BREAK = new Object();

    /**
     * The data.
     */
    private final byte[] data;

    private final MediaLimits limits;

    /**
     * The index of the next byte.
     */
    private int position;

    /**
     * The end of the data.
     */
    private final int end;

    /**
     * Creates a decoder.
     *
     * @param data the bytes
     * @param offset the index of the first item
     * @param length the length of the data
     * @param limits the bounds of the nesting
     */
    private Cbor(byte[] data, int offset, int length, MediaLimits limits) {
        this.limits = limits;
        this.data = data;
        this.position = offset;
        this.end = offset + length;
    }

    /**
     * Decodes the one item that fills the data.
     *
     * @param data the bytes
     * @param limits the bounds of the nesting
     * @return the decoded value
     * @throws MediaException.Malformed if the data is not one well-formed item
     * @throws MediaException.LimitExceeded if arrays, maps and tags nest deeper than {@link MediaLimits#maxDepth()}
     */
    static Object decode(byte[] data, MediaLimits limits) throws MediaException.Malformed,
            MediaException.LimitExceeded {
        var decoder = new Cbor(data, 0, data.length, limits);
        var value = decoder.item(1);
        if (value == BREAK) {
            throw new MediaException.Malformed("CBOR break code outside an indefinite-length item");
        }
        if (decoder.position != decoder.end) {
            throw new MediaException.Malformed((decoder.end - decoder.position) + " bytes after the CBOR item");
        }
        return value;
    }

    /**
     * Decodes the next item.
     *
     * @param depth the nesting depth, 1 for the outermost item
     * @return the value, or {@link #BREAK}
     */
    private Object item(int depth) throws MediaException.LimitExceeded, MediaException.Malformed {
        LimitChecks.checkDepth(limits, depth, "CBOR items");
        var initial = next();
        var major = initial >>> 5;
        var info = initial & 0x1F;
        if (major == 7) {
            return simple(info);
        }
        if (info == 31) {
            return indefinite(major, depth);
        }
        var argument = argument(info);
        return switch (major) {
            case 0 -> integer(argument, false);
            case 1 -> integer(argument, true);
            case 2 -> bytes(count(argument));
            case 3 -> new String(bytes(count(argument)), StandardCharsets.UTF_8);
            case 4 -> {
                var count = count(argument);
                var list = new ArrayList<>(Math.min(count, 1024));
                for (var i = 0; i < count; i++) {
                    list.add(value(depth + 1));
                }
                yield Collections.unmodifiableList(list);
            }
            case 5 -> {
                var count = count(argument);
                var map = new LinkedHashMap<String, Object>();
                for (var i = 0; i < count; i++) {
                    var key = value(depth + 1);
                    map.put(key instanceof String text ? text : String.valueOf(key), value(depth + 1));
                }
                yield Collections.unmodifiableMap(map);
            }
            default -> value(depth + 1);
        };
    }

    /**
     * Decodes the next item, which must not be the break code.
     *
     * @param depth the nesting depth
     * @return the value
     */
    private Object value(int depth) throws MediaException.Malformed, MediaException.LimitExceeded {
        var value = item(depth);
        if (value == BREAK) {
            throw new MediaException.Malformed("unexpected CBOR break code");
        }
        return value;
    }

    /**
     * Decodes an indefinite-length item.
     *
     * @param major the major type
     * @param depth the nesting depth
     * @return the value
     */
    private Object indefinite(int major, int depth) throws MediaException.Malformed, MediaException.LimitExceeded {
        switch (major) {
            case 2, 3 -> {
                var out = new ByteArrayOutputStream();
                while (true) {
                    var chunk = item(depth + 1);
                    if (chunk == BREAK) {
                        break;
                    }
                    if (major == 2 && chunk instanceof byte[] bytes) {
                        out.writeBytes(bytes);
                    } else if (major == 3 && chunk instanceof String text) {
                        out.writeBytes(text.getBytes(StandardCharsets.UTF_8));
                    } else {
                        throw new MediaException.Malformed("CBOR indefinite-length string with a chunk of another type");
                    }
                }
                return major == 2 ? out.toByteArray() : out.toString(StandardCharsets.UTF_8);
            }
            case 4 -> {
                var list = new ArrayList<>();
                while (true) {
                    var value = item(depth + 1);
                    if (value == BREAK) {
                        return Collections.unmodifiableList(list);
                    }
                    list.add(value);
                }
            }
            case 5 -> {
                var map = new LinkedHashMap<String, Object>();
                while (true) {
                    var key = item(depth + 1);
                    if (key == BREAK) {
                        return Collections.unmodifiableMap(map);
                    }
                    map.put(key instanceof String text ? text : String.valueOf(key), value(depth + 1));
                }
            }
            default -> throw new MediaException.Malformed("CBOR major type " + major + " with an indefinite length");
        }
    }

    /**
     * Decodes a simple value or floating-point number.
     *
     * @param info the additional information of the initial byte
     * @return the value, or {@link #BREAK}
     */
    private Object simple(int info) throws MediaException.Malformed {
        return switch (info) {
            case 20 -> Boolean.FALSE;
            case 21 -> Boolean.TRUE;
            case 22, 23 -> null;
            case 24 -> {
                next();
                yield null;
            }
            case 25 -> half((int) argument(25));
            case 26 -> (double) Float.intBitsToFloat((int) argument(26));
            case 27 -> Double.longBitsToDouble(argument(27));
            case 31 -> BREAK;
            default -> {
                if (info > 27) {
                    throw new MediaException.Malformed("reserved CBOR simple value " + info);
                }
                yield null;
            }
        };
    }

    /**
     * Converts a half-precision floating-point number.
     *
     * @param bits the 16 bits
     * @return the value
     */
    private static double half(int bits) {
        var exponent = (bits >>> 10) & 0x1F;
        var mantissa = bits & 0x3FF;
        double value;
        if (exponent == 0) {
            value = mantissa * StrictMath.pow(2, -24);
        } else if (exponent == 31) {
            value = mantissa == 0 ? Double.POSITIVE_INFINITY : Double.NaN;
        } else {
            value = (mantissa + 1024) * StrictMath.pow(2, exponent - 25);
        }
        return (bits & 0x8000) != 0 ? -value : value;
    }

    /**
     * Converts an integer argument.
     *
     * @param argument the unsigned 64-bit argument
     * @param negative whether the item is a negative integer
     * @return the value
     */
    private static Object integer(long argument, boolean negative) {
        if (argument >= 0) {
            return negative ? -1 - argument : argument;
        }
        var unsigned = new BigInteger(Long.toUnsignedString(argument));
        return negative ? BigInteger.ONE.negate().subtract(unsigned) : unsigned;
    }

    /**
     * Reads the argument of an item.
     *
     * @param info the additional information of the initial byte
     * @return the argument, an unsigned 64-bit value
     */
    private long argument(int info) throws MediaException.Malformed {
        if (info < 24) {
            return info;
        }
        var length = switch (info) {
            case 24 -> 1;
            case 25 -> 2;
            case 26 -> 4;
            case 27 -> 8;
            default -> throw new MediaException.Malformed("reserved CBOR additional information " + info);
        };
        var value = 0L;
        for (var i = 0; i < length; i++) {
            value = value << 8 | next();
        }
        return value;
    }

    /**
     * Checks the length of a string, array or map against the bytes left.
     *
     * @param argument the declared length
     * @return the length
     */
    private int count(long argument) throws MediaException.Malformed {
        if (argument < 0 || argument > end - position) {
            throw new MediaException.Malformed("CBOR item of " + Long.toUnsignedString(argument) + " elements runs past "
                    + "the data");
        }
        return (int) argument;
    }

    /**
     * Reads bytes.
     *
     * @param length the number of bytes
     * @return the bytes
     */
    private byte[] bytes(int length) {
        var result = new byte[length];
        System.arraycopy(data, position, result, 0, length);
        position += length;
        return result;
    }

    /**
     * Reads the next byte.
     *
     * @return the byte, unsigned
     */
    private int next() throws MediaException.Malformed {
        if (position >= end) {
            throw new MediaException.Malformed("CBOR data ends inside an item");
        }
        return data[position++] & 0xFF;
    }
}

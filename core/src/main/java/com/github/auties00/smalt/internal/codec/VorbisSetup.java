package com.github.auties00.smalt.internal.codec;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.bits.LsbBitReader;

/**
 * Reads what a Vorbis setup header tells about packet durations: the block flag of every mode. Knowing it requires
 * walking the whole setup header (codebooks, floors, residues and mappings precede the modes), which also validates
 * it (Vorbis I section 4.2.4).
 *
 * <p>A packet's duration is then a quarter of the previous block size plus a quarter of its own, the block size
 * being selected by the mode number after the packet type bit.
 */
public final class VorbisSetup {
    /**
     * Prevents instantiation.
     */
    private VorbisSetup() {
        throw new AssertionError();
    }

    /**
     * Walks a setup header and returns the block flag of every mode.
     *
     * @param packet the setup header, its packet type and {@code "vorbis"} included
     * @param channels the channel count of the identification header, positive
     * @return whether each mode uses the long block, by mode number
     * @throws MediaException.Malformed if the setup header is not valid
     */
    public static boolean[] modeBlockFlags(byte[] packet, int channels) throws MediaException.Malformed {
        if (packet.length < 7) {
            throw new MediaException.Malformed("Vorbis setup header truncated");
        }
        var reader = new LsbBitReader(packet, 7, packet.length - 7);
        var codebooks = reader.read(8) + 1;
        for (var i = 0; i < codebooks; i++) {
            skipCodebook(reader);
        }
        var times = reader.read(6) + 1;
        for (var i = 0; i < times; i++) {
            if (reader.read(16) != 0) {
                throw new MediaException.Malformed("invalid Vorbis time domain transform");
            }
        }
        var floors = reader.read(6) + 1;
        for (var i = 0; i < floors; i++) {
            skipFloor(reader);
        }
        var residues = reader.read(6) + 1;
        for (var i = 0; i < residues; i++) {
            skipResidue(reader);
        }
        var mappings = reader.read(6) + 1;
        for (var i = 0; i < mappings; i++) {
            skipMapping(reader, channels);
        }
        var modes = reader.read(6) + 1;
        var modeLong = new boolean[modes];
        for (var i = 0; i < modes; i++) {
            modeLong[i] = reader.read(1) != 0;
            if (reader.read(16) != 0 || reader.read(16) != 0 || reader.read(8) >= mappings) {
                throw new MediaException.Malformed("invalid Vorbis mode " + i);
            }
        }
        if (reader.read(1) != 1) {
            throw new MediaException.Malformed("Vorbis setup header without framing bit");
        }
        reader.checkNotOverrun();
        return modeLong;
    }

    /**
     * Skips one codebook of the setup header.
     *
     * @param reader the setup header reader
     */
    private static void skipCodebook(LsbBitReader reader) throws MediaException.Malformed {
        if (reader.read(24) != 0x564342) {
            throw new MediaException.Malformed("invalid Vorbis codebook sync pattern");
        }
        var dimensions = reader.read(16);
        var entries = reader.read(24);
        if (reader.read(1) == 0) {
            var sparse = reader.read(1) != 0;
            for (var i = 0; i < entries; i++) {
                if (!sparse || reader.read(1) != 0) {
                    reader.read(5);
                }
                checkRemaining(reader);
            }
        } else {
            reader.read(5);
            var current = 0;
            while (current < entries) {
                current += reader.read(ilog(entries - current));
                checkRemaining(reader);
            }
            if (current > entries) {
                throw new MediaException.Malformed("Vorbis codebook lengths exceed its entries");
            }
        }
        var lookup = reader.read(4);
        if (lookup == 0) {
            return;
        }
        if (lookup > 2) {
            throw new MediaException.Malformed("invalid Vorbis codebook lookup type " + lookup);
        }
        reader.read(32);
        reader.read(32);
        var valueBits = reader.read(4) + 1;
        reader.read(1);
        long values;
        if (lookup == 1) {
            if (dimensions == 0) {
                throw new MediaException.Malformed("Vorbis codebook with zero dimensions");
            }
            values = lookup1Values(entries, dimensions);
        } else {
            values = (long) entries * dimensions;
        }
        var bits = values * valueBits;
        if (bits > reader.bitsLeft()) {
            throw new MediaException.Malformed("Vorbis codebook lookup table exceeds the setup header");
        }
        reader.skip(bits);
    }

    /**
     * Returns the largest integer whose {@code dimensions}-th power does not exceed
     * {@code entries} (Vorbis I section 9.2.3).
     *
     * @param entries the codebook entry count
     * @param dimensions the codebook dimension count, positive
     * @return the lookup value count
     */
    private static long lookup1Values(int entries, int dimensions) {
        var root = (long) Math.floor(StrictMath.pow(entries, 1.0 / dimensions));
        while (root > 0 && power(root, dimensions) > entries) {
            root--;
        }
        while (power(root + 1, dimensions) <= entries) {
            root++;
        }
        return root;
    }

    /**
     * Returns {@code base} raised to {@code exponent}, saturating above {@code 2^31}.
     *
     * @param base the base, non-negative
     * @param exponent the exponent, positive
     * @return the power, or a value above {@code 2^31} when it overflows that bound
     */
    private static long power(long base, int exponent) {
        var result = 1L;
        for (var i = 0; i < exponent; i++) {
            result *= base;
            if (result > 1L << 31) {
                return (1L << 31) + 1;
            }
        }
        return result;
    }

    /**
     * Skips one floor configuration.
     *
     * @param reader the setup header reader
     */
    private static void skipFloor(LsbBitReader reader) throws MediaException.Malformed {
        var type = reader.read(16);
        if (type == 0) {
            reader.read(8);
            reader.read(16);
            reader.read(16);
            reader.read(6);
            reader.read(8);
            var books = reader.read(4) + 1;
            reader.skip(8L * books);
            return;
        }
        if (type != 1) {
            throw new MediaException.Malformed("invalid Vorbis floor type " + type);
        }
        var partitions = reader.read(5);
        var classes = new int[partitions];
        var maximumClass = -1;
        for (var i = 0; i < partitions; i++) {
            classes[i] = reader.read(4);
            maximumClass = Math.max(maximumClass, classes[i]);
        }
        var dimensions = new int[maximumClass + 1];
        for (var i = 0; i <= maximumClass; i++) {
            dimensions[i] = reader.read(3) + 1;
            var subclasses = reader.read(2);
            if (subclasses != 0) {
                reader.read(8);
            }
            reader.skip(8L << subclasses);
        }
        reader.read(2);
        var rangeBits = reader.read(4);
        var values = 0;
        for (var i = 0; i < partitions; i++) {
            values += dimensions[classes[i]];
        }
        if (values + 2 > 65) {
            throw new MediaException.Malformed("Vorbis floor 1 with " + (values + 2) + " values");
        }
        reader.skip((long) values * rangeBits);
    }

    /**
     * Skips one residue configuration.
     *
     * @param reader the setup header reader
     */
    private static void skipResidue(LsbBitReader reader) throws MediaException.Malformed {
        var type = reader.read(16);
        if (type > 2) {
            throw new MediaException.Malformed("invalid Vorbis residue type " + type);
        }
        reader.read(24);
        reader.read(24);
        reader.read(24);
        var classifications = reader.read(6) + 1;
        reader.read(8);
        var books = 0;
        for (var i = 0; i < classifications; i++) {
            var cascade = reader.read(3);
            if (reader.read(1) != 0) {
                cascade |= reader.read(5) << 3;
            }
            books += Integer.bitCount(cascade);
        }
        reader.skip(8L * books);
    }

    /**
     * Skips one mapping configuration.
     *
     * @param reader the setup header reader
     * @param channels the channel count
     */
    private static void skipMapping(LsbBitReader reader, int channels) throws MediaException.Malformed {
        if (reader.read(16) != 0) {
            throw new MediaException.Malformed("invalid Vorbis mapping type");
        }
        var submaps = reader.read(1) != 0 ? reader.read(4) + 1 : 1;
        if (reader.read(1) != 0) {
            var steps = reader.read(8) + 1;
            reader.skip(2L * steps * ilog(channels - 1));
        }
        if (reader.read(2) != 0) {
            throw new MediaException.Malformed("invalid Vorbis mapping reserved bits");
        }
        if (submaps > 1) {
            reader.skip(4L * channels);
        }
        reader.skip(24L * submaps);
    }

    /**
     * Fails when the reader ran past the end of the setup header.
     *
     * @param reader the setup header reader
     */
    private static void checkRemaining(LsbBitReader reader) throws MediaException.Malformed {
        if (reader.bitsLeft() < 0) {
            throw new MediaException.Malformed("Vorbis setup header truncated");
        }
    }

    /**
     * Returns the number of bits needed to represent a value (Vorbis I section 9.2.1).
     *
     * @param value a non-negative value
     * @return the bit count, zero for zero and negative values
     */
    public static int ilog(int value) {
        return value <= 0 ? 0 : 32 - Integer.numberOfLeadingZeros(value);
    }
}

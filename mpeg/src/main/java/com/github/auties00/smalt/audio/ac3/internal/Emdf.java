package com.github.auties00.smalt.audio.ac3.internal;

import com.github.auties00.smalt.internal.bits.MsbBitReader;

import java.util.List;

/**
 * Finds the container of the extensible metadata delivery format (EMDF, ETSI TS 102 366 Annex H) in a field of an
 * AC-3 or E-AC-3 sync frame and lists its payloads.
 *
 * <p>A container starts with the sync word {@code 0x5838} and its length in bytes; it may sit at any bit position of
 * the field that holds it (the skip field of an audio block or the auxiliary data, Annex H.1). A candidate counts as
 * the container only when its payload list and protection data parse within its declared length.
 */
public final class Emdf {
    /**
     * The payload identifier of the object audio metadata (ETSI TS 103 420 table 55).
     */
    public static final int OBJECT_AUDIO_METADATA = 11;

    /**
     * The payload identifier of the joint object coding side information (ETSI TS 103 420 table 55).
     */
    public static final int JOINT_OBJECT_CODING = 14;

    /**
     * The container sync word.
     */
    private static final int SYNC = 0x5838;

    /**
     * Prevents instantiation.
     */
    private Emdf() {
        throw new AssertionError();
    }

    /**
     * One payload of a container.
     *
     * @param id the payload identifier
     * @param bitPosition the position of the first payload bit, relative to the reader's first byte
     * @param bytes the payload size in bytes
     * @param sampleOffset the offset of the first sample the payload applies to, from the start of the frame
     */
    public record Payload(int id, long bitPosition, int bytes, int sampleOffset) {
    }

    /**
     * Searches a field for an EMDF container and appends its payloads.
     *
     * @param reader the reader over the frame
     * @param start the bit position of the field
     * @param end the bit position just past the field
     * @param payloads receives the payloads of the first container found
     * @return whether a container was found
     */
    public static boolean find(MsbBitReader reader, long start, long end, List<Payload> payloads) {
        for (var position = start; position + 32 <= end; position++) {
            reader.seek(position);
            if (reader.read(16) != SYNC) {
                continue;
            }
            var length = reader.read(16);
            var containerEnd = position + 32 + 8L * length;
            if (length == 0 || containerEnd > end) {
                continue;
            }
            var count = payloads.size();
            if (container(reader, containerEnd, payloads)) {
                return true;
            }
            payloads.subList(count, payloads.size()).clear();
        }
        return false;
    }

    /**
     * Parses {@code emdf_container()} (Annex H.2.1.2).
     *
     * @param reader the reader, after the sync information
     * @param end the bit position just past the container
     * @param payloads receives the payloads
     * @return whether the container parsed within its length
     */
    private static boolean container(MsbBitReader reader, long end, List<Payload> payloads) {
        var version = reader.read(2);
        if (version != 0) {
            return false;
        }
        if (reader.read(3) == 7 && variableBits(reader, 3, end) < 0) {
            return false;
        }
        while (reader.bitPosition() < end) {
            var id = reader.read(5);
            if (id == 0) {
                return protection(reader, end);
            }
            if (id == 0x1F) {
                var extension = variableBits(reader, 5, end);
                if (extension < 0) {
                    return false;
                }
                id += extension;
            }
            var sampleOffset = 0;
            var offsetPresent = reader.readFlag();
            if (offsetPresent) {
                sampleOffset = reader.read(11);
                reader.skip(1);
            }
            if (reader.readFlag() && variableBits(reader, 11, end) < 0) {
                return false;
            }
            if (reader.readFlag() && variableBits(reader, 2, end) < 0) {
                return false;
            }
            if (reader.readFlag()) {
                reader.skip(8);
            }
            if (!reader.readFlag()) {
                var aligned = false;
                if (!offsetPresent) {
                    aligned = reader.readFlag();
                    if (aligned) {
                        reader.skip(2);
                    }
                }
                if (offsetPresent || aligned) {
                    reader.skip(7);
                }
            }
            var size = variableBits(reader, 8, end);
            var payloadStart = reader.bitPosition();
            if (size < 0 || payloadStart + 8L * size > end) {
                return false;
            }
            payloads.add(new Payload(id, payloadStart, size, sampleOffset));
            reader.skip(8L * size);
        }
        return false;
    }

    /**
     * Reads {@code emdf_protection()} (Annex H.2.1.4) and checks that it ends within the container.
     *
     * @param reader the reader, before the protection data
     * @param end the bit position just past the container
     * @return whether the protection data fit
     */
    private static boolean protection(MsbBitReader reader, long end) {
        var primary = reader.read(2);
        var secondary = reader.read(2);
        if (primary == 0) {
            return false;
        }
        reader.skip(protectionBits(primary) + protectionBits(secondary));
        return !reader.overrun() && reader.bitPosition() <= end;
    }

    /**
     * Returns the length of a protection field (Annex H.2.2.4).
     *
     * @param code the length code
     * @return the length in bits
     */
    private static int protectionBits(int code) {
        return switch (code) {
            case 1 -> 8;
            case 2 -> 32;
            case 3 -> 128;
            default -> 0;
        };
    }

    /**
     * Reads a {@code variable_bits(n)} field (Annex H.2.1.2.1).
     *
     * @param reader the reader at the start of the field
     * @param bits the group size
     * @param end the bit position past which the field may not extend
     * @return the value, or {@code -1} when the field runs past {@code end} or overflows
     */
    static int variableBits(MsbBitReader reader, int bits, long end) {
        var value = 0L;
        while (true) {
            if (reader.bitPosition() + bits + 1 > end) {
                return -1;
            }
            value += reader.read(bits);
            if (!reader.readFlag()) {
                return value > Integer.MAX_VALUE ? -1 : (int) value;
            }
            value = (value << bits) + (1L << bits);
            if (value > Integer.MAX_VALUE) {
                return -1;
            }
        }
    }
}

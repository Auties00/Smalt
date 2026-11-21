package com.github.auties00.smalt.video.av1.internal.encoder;

import com.github.auties00.smalt.video.av1.internal.Obu;

import java.io.ByteArrayOutputStream;

/**
 * Rewrites the temporal units the encoders write, low-overhead OBUs with size fields (AV1
 * specification section 5), in the length-delimited bitstream format of the specification's Annex
 * B: {@code temporal_unit(temporal_unit_size)} holding {@code frame_unit(frame_unit_size)}
 * structures, each holding OBUs preceded by their {@code obu_length}.
 *
 * <p>A frame unit holds the OBUs of one frame: its frame OBU, or its frame header OBU with the
 * tile group and redundant frame header OBUs that follow it; the temporal delimiter, sequence
 * header, metadata and padding OBUs before a frame join that frame's unit (B.3). The OBUs lose their
 * size fields, which {@code obu_length} replaces, as libaom's Annex B writer leaves them.
 */
public final class AnnexB {
    /**
     * The {@code obu_has_size_field} bit of an OBU header.
     */
    private static final int HAS_SIZE_FIELD = 0x02;

    /**
     * The {@code obu_extension_flag} bit of an OBU header.
     */
    private static final int EXTENSION_FLAG = 0x04;

    /**
     * Prevents instantiation.
     */
    private AnnexB() {
        throw new AssertionError();
    }

    /**
     * Rewrites one temporal unit in the length-delimited format.
     *
     * @param unit the low-overhead OBUs of the temporal unit, each with its size field
     * @return the {@code temporal_unit_size} field followed by the temporal unit's frame units
     * @throws IllegalArgumentException if an OBU has no size field or overruns the unit
     */
    public static byte[] temporalUnit(byte[] unit) {
        var frameUnits = new ByteArrayOutputStream(unit.length + 16);
        var current = new ByteArrayOutputStream(unit.length + 8);
        var hasFrame = false;
        var pos = 0;
        while (pos < unit.length) {
            var header = unit[pos] & 0xFF;
            var type = (header >> 3) & 15;
            if ((header & HAS_SIZE_FIELD) == 0) {
                throw new IllegalArgumentException("OBU at " + pos + " has no size field");
            }
            var headerBytes = (header & EXTENSION_FLAG) != 0 ? 2 : 1;
            var sizeAt = pos + headerBytes;
            long size = 0;
            var sizeBytes = 0;
            while (true) {
                if (sizeAt + sizeBytes >= unit.length || sizeBytes == 8) {
                    throw new IllegalArgumentException("truncated OBU size at " + pos);
                }
                var b = unit[sizeAt + sizeBytes] & 0xFF;
                size |= (long) (b & 0x7F) << (7 * sizeBytes);
                sizeBytes++;
                if ((b & 0x80) == 0) {
                    break;
                }
            }
            var payload = sizeAt + sizeBytes;
            if (size > unit.length - payload) {
                throw new IllegalArgumentException("OBU at " + pos + " overruns the temporal unit");
            }
            var startsFrame = type == Obu.OBU_FRAME || type == Obu.OBU_FRAME_HDR;
            var joinsFrame = type == Obu.OBU_TILE_GRP || type == Obu.OBU_REDUNDANT_FRAME_HDR;
            if (hasFrame && !joinsFrame) {
                closeFrameUnit(frameUnits, current);
                hasFrame = false;
            }
            hasFrame |= startsFrame;
            ObuWriter.writeLeb128(current, headerBytes + size);
            current.write(header & ~HAS_SIZE_FIELD);
            if (headerBytes == 2) {
                current.write(unit[pos + 1]);
            }
            current.write(unit, payload, (int) size);
            pos = payload + (int) size;
        }
        if (current.size() > 0) {
            closeFrameUnit(frameUnits, current);
        }
        var out = new ByteArrayOutputStream(frameUnits.size() + 8);
        ObuWriter.writeLeb128(out, frameUnits.size());
        out.writeBytes(frameUnits.toByteArray());
        return out.toByteArray();
    }

    /**
     * Appends a frame unit, preceded by its {@code frame_unit_size}, and empties it.
     *
     * @param frameUnits the frame units of the temporal unit
     * @param current the frame unit
     */
    private static void closeFrameUnit(ByteArrayOutputStream frameUnits, ByteArrayOutputStream current) {
        ObuWriter.writeLeb128(frameUnits, current.size());
        frameUnits.writeBytes(current.toByteArray());
        current.reset();
    }
}

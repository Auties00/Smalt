package com.github.auties00.smalt.internal.codec;

import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.PacketFlag;
import com.github.auties00.smalt.track.Track;

/**
 * Tells from a packet of coded video whether another picture may refer to its own.
 */
public final class ReferencePictures {
    private ReferencePictures() {
    }

    /**
     * {@return whether the stream itself says that no other picture is decoded from a packet's; {@code false} when it
     * does not tell}
     *
     * @param track the video track, whose configuration tells how the packet is framed
     * @param packet the packet, one coded picture
     */
    public static boolean unreferenced(Track track, Packet packet) {
        if (packet.flags().contains(PacketFlag.DISCARDABLE)) {
            return true;
        }
        var config = track.codecConfig().orElse(null);
        var data = packet.data();
        return switch (track.codec()) {
            // nal_ref_idc is zero in every slice (ISO/IEC 14496-10 clause 7.4.1)
            case H264 -> config != null && config.length > 4
                    && slices(data, (config[4] & 3) + 1, 1, 5, header -> (header >> 5 & 3) == 0);
            // the sub-layer non-reference types are even and below 16 (ISO/IEC 23008-2 table 7-1); pictures of a higher
            // temporal layer may still refer to one, so the stream has to have a single layer
            case HEVC -> config != null && config.length > 21 && (config[21] >> 3 & 7) == 1
                    && slices(data, (config[21] & 3) + 1, 0, 31, header -> (header >> 1 & 0x3F) < 16 && (header & 2) == 0);
            // pictures of type B are never referred to (ISO/IEC 13818-2 table 6-12, ISO/IEC 14496-2 table 6-20)
            case MPEG2_VIDEO -> type(data, 0x00, 5, 3, 7) == 3;
            case MPEG4_PART2 -> type(data, 0xB6, 4, 6, 3) == 2;
            default -> false;
        };
    }

    /**
     * A test of the first byte of a NAL unit.
     */
    private interface Header {
        boolean test(int header);
    }

    /**
     * {@return whether a packet of length-prefixed NAL units holds slices and all of them pass a test}
     *
     * @param data the packet
     * @param lengthSize the bytes of a length
     * @param first the lowest type of a slice, whose place in the header tells the codec: 1 for H.264, 0 for HEVC
     * @param last the highest type of a slice
     * @param test the test of the first byte of a slice
     */
    private static boolean slices(byte[] data, int lengthSize, int first, int last, Header test) {
        var found = false;
        for (var position = 0; position + lengthSize < data.length; ) {
            var length = 0L;
            for (var index = 0; index < lengthSize; index++) {
                length = length << 8 | data[position + index] & 0xFF;
            }
            position += lengthSize;
            if (length <= 0 || length > data.length - position) {
                return false;
            }
            var header = data[position] & 0xFF;
            var type = first == 1 ? header & 0x1F : header >> 1 & 0x3F;
            if (type >= first && type <= last) {
                if (!test.test(header)) {
                    return false;
                }
                found = true;
            }
            position += (int) length;
        }
        return found;
    }

    /**
     * {@return the picture type a start-coded picture header holds, or -1 without one}
     *
     * @param data the packet
     * @param code the start code of the header
     * @param offset where the byte with the type is, from the start code on
     * @param shift the bits below the type
     * @param mask the bits of the type
     */
    private static int type(byte[] data, int code, int offset, int shift, int mask) {
        for (var index = 0; index + offset < data.length; index++) {
            if (data[index] == 0 && data[index + 1] == 0 && data[index + 2] == 1 && (data[index + 3] & 0xFF) == code) {
                return data[index + offset] >> shift & mask;
            }
        }
        return -1;
    }
}

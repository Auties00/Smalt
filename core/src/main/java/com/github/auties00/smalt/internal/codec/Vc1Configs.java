package com.github.auties00.smalt.internal.codec;

/**
 * Tells the I frames of a VC-1 simple or main profile track (SMPTE ST 421) from its {@code STRUCT_C}, the 4-byte
 * configuration of SMPTE ST 421 Annex J.
 */
public final class Vc1Configs {
    private Vc1Configs() {
        throw new AssertionError();
    }

    /**
     * Returns whether a simple or main profile frame is an I frame, which decoding can start at: its {@code PTYPE}
     * (SMPTE ST 421 section 7.1.1.4, Tables 33 and 34), after the {@code INTERPFRM}, {@code FRMCNT} and
     * {@code RANGEREDFRM} fields that {@code STRUCT_C} enables. A frame of one byte or less is a skipped frame.
     *
     * @param structC the {@code STRUCT_C} of the track
     * @param frame the coded frame, without emulation prevention
     * @return {@code true} for an I frame
     */
    public static boolean simpleMainIntra(byte[] structC, byte[] frame) {
        if (frame.length <= 1) {
            return false;
        }
        var rangeReduction = (structC[3] & 0x80) != 0;
        var maxBFrames = (structC[3] & 0x70) >>> 4;
        var interpolation = (structC[3] & 0x02) != 0;
        var bit = (interpolation ? 1 : 0) + 2 + (rangeReduction ? 1 : 0);
        var first = bit(frame, bit);
        if (maxBFrames == 0) {
            return !first;
        }
        return !first && bit(frame, bit + 1);
    }

    /**
     * Returns a bit of a buffer, most significant first.
     *
     * @param data the bytes
     * @param index the index of the bit
     * @return the bit
     */
    private static boolean bit(byte[] data, int index) {
        return (data[index >>> 3] & (0x80 >>> (index & 7))) != 0;
    }

}

package com.github.auties00.smalt.internal.codec;

/**
 * Recognizes the JP2 Header box ({@code jp2h}) that the configuration of a Motion JPEG 2000 track
 * ({@link com.github.auties00.smalt.track.Codec#JPEG2000}) holds.
 *
 * <p>Every method treats its input as untrusted: a box that does not fit makes it return {@code false} rather than
 * throw.
 */
public final class Jp2Frames {
    /**
     * The box type of the JP2 Header box ({@code jp2h}).
     */
    private static final int JP2H = 0x6A703268;

    /**
     * The box type of the Image Header box ({@code ihdr}).
     */
    private static final int IHDR = 0x69686472;

    private Jp2Frames() {
        throw new AssertionError();
    }

    /**
     * Returns whether bytes are a JP2 Header box holding an Image Header box first, as ISO/IEC 15444-1 I.5.3
     * requires.
     *
     * @param box the candidate box, header included
     * @return whether it is a JP2 Header box
     */
    public static boolean isHeader(byte[] box) {
        if (box == null || box.length < 8 + 22 || u32(box, 4) != JP2H || u32(box, 0) != box.length) {
            return false;
        }
        return u32(box, 8) >= 22 && u32(box, 12) == IHDR;
    }

    /**
     * Reads a big-endian 32-bit value.
     *
     * @param data the bytes
     * @param at the index of the value
     * @return the value, unsigned
     */
    private static long u32(byte[] data, int at) {
        return (long) (data[at] & 0xFF) << 24 | (data[at + 1] & 0xFF) << 16 | (data[at + 2] & 0xFF) << 8
                | data[at + 3] & 0xFF;
    }
}

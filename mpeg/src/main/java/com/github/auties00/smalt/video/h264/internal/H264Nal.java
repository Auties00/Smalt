package com.github.auties00.smalt.video.h264.internal;

/**
 * The H.264 NAL unit types the codec handles ({@code nal_unit_type}, ITU-T H.264 Table 7-1).
 */
public final class H264Nal {
    /**
     * A coded slice of a non-IDR picture.
     */
    public static final int SLICE = 1;

    /**
     * Coded slice data partition A.
     */
    public static final int SLICE_PARTITION_A = 2;

    /**
     * Coded slice data partition B.
     */
    public static final int SLICE_PARTITION_B = 3;

    /**
     * Coded slice data partition C.
     */
    public static final int SLICE_PARTITION_C = 4;

    /**
     * A coded slice of an IDR picture.
     */
    public static final int IDR_SLICE = 5;

    /**
     * Supplemental enhancement information.
     */
    public static final int SEI = 6;

    /**
     * A sequence parameter set.
     */
    public static final int SPS = 7;

    /**
     * A picture parameter set.
     */
    public static final int PPS = 8;

    /**
     * An access unit delimiter.
     */
    public static final int AUD = 9;

    /**
     * The end of a coded video sequence.
     */
    public static final int END_OF_SEQUENCE = 10;

    /**
     * The end of the bitstream.
     */
    public static final int END_OF_STREAM = 11;

    /**
     * Filler data, {@code 0xFF} bytes that pad an access unit.
     */
    public static final int FILLER = 12;

    /**
     * A sequence parameter set extension, which describes the auxiliary coded pictures.
     */
    public static final int SPS_EXTENSION = 13;

    /**
     * A prefix NAL unit, which carries the scalable or multiview header extension of the base
     * layer or base view slice that follows it: the encoder writes it to mark the temporal layer
     * of a slice, and the decoder skips it.
     */
    public static final int PREFIX = 14;

    /**
     * A coded slice of an auxiliary coded picture without partitioning.
     */
    public static final int AUXILIARY_SLICE = 19;

    /**
     * Returns whether a NAL unit carries coded macroblocks of a primary or auxiliary picture, which take long to
     * decode; every other NAL unit a decoder of the base layer reads only sets state or ends a picture.
     *
     * @param type the {@code nal_unit_type}
     * @return {@code true} for a coded slice or a data partition
     */
    public static boolean isCoded(int type) {
        return type >= SLICE && type <= IDR_SLICE || type == AUXILIARY_SLICE;
    }

    private H264Nal() {
        throw new AssertionError();
    }
}

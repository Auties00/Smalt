package com.github.auties00.smalt.audio.aac;

/**
 * Enumerates the levels at which a downmix mixes the center or the surround channels of an AAC program into the
 * front pair: the values of the 3-bit {@code center_mix_level_value} and {@code surround_mix_level_value} of the
 * MPEG-4 ancillary data of ETSI TS 101 154 (Annex C), whose index is the ordinal.
 */
public enum AacMixLevel {
    /**
     * 0 dB, a gain of 1.
     */
    ZERO_DB(0),

    /**
     * -1.5 dB, a gain of 0.841.
     */
    MINUS_1_5_DB(-1.5),

    /**
     * -3 dB, a gain of 0.707.
     */
    MINUS_3_DB(-3),

    /**
     * -4.5 dB, a gain of 0.595.
     */
    MINUS_4_5_DB(-4.5),

    /**
     * -6 dB, a gain of 0.5.
     */
    MINUS_6_DB(-6),

    /**
     * -7.5 dB, a gain of 0.422.
     */
    MINUS_7_5_DB(-7.5),

    /**
     * -9 dB, a gain of 0.355.
     */
    MINUS_9_DB(-9),

    /**
     * Silence: the channels are left out of the downmix.
     */
    SILENT(Double.NEGATIVE_INFINITY);

    /**
     * The level in decibels.
     */
    private final double decibels;

    AacMixLevel(double decibels) {
        this.decibels = decibels;
    }

    /**
     * {@return the level in decibels, negative infinity for {@link #SILENT}}
     */
    public double decibels() {
        return decibels;
    }

    /**
     * {@return the linear gain of the level, 0 for {@link #SILENT}}
     */
    public double gain() {
        return this == SILENT ? 0 : StrictMath.pow(10, decibels / 20);
    }
}

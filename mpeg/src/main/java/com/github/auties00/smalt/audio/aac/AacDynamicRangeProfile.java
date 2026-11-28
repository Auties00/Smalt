package com.github.auties00.smalt.audio.aac;

import com.github.auties00.smalt.audio.ac3.Ac3DynamicRangeProfile;

/**
 * Enumerates the dynamic range control profiles from which an {@link AacEncoder} computes the compression gains it
 * writes: the {@code dynamic_range_info} gains of ISO/IEC 14496-3 (subclause 4.5.2.7, light compression) and the
 * {@code compression_value} of the MPEG-4 ancillary data of ETSI TS 101 154 (Annex C, heavy compression).
 *
 * <p>A profile is a static curve from the level of the program, relative to its declared loudness, to a gain: a
 * maximum boost of quiet passages, a boost range, a null band around the program loudness where the gain is 0 dB,
 * and cut ranges for loud passages. The curves are those of the profiles of the same names that Dolby publishes,
 * and that {@link Ac3DynamicRangeProfile} describes for a program at -31 dBFS; for another program loudness, the
 * curve moves with it.
 */
public enum AacDynamicRangeProfile {
    /**
     * No dynamic range control: no compression gains are written.
     */
    NONE(Ac3DynamicRangeProfile.NONE),

    /**
     * Film standard; see {@link Ac3DynamicRangeProfile#FILM_STANDARD}.
     */
    FILM_STANDARD(Ac3DynamicRangeProfile.FILM_STANDARD),

    /**
     * Film light; see {@link Ac3DynamicRangeProfile#FILM_LIGHT}.
     */
    FILM_LIGHT(Ac3DynamicRangeProfile.FILM_LIGHT),

    /**
     * Music standard; see {@link Ac3DynamicRangeProfile#MUSIC_STANDARD}.
     */
    MUSIC_STANDARD(Ac3DynamicRangeProfile.MUSIC_STANDARD),

    /**
     * Music light; see {@link Ac3DynamicRangeProfile#MUSIC_LIGHT}.
     */
    MUSIC_LIGHT(Ac3DynamicRangeProfile.MUSIC_LIGHT),

    /**
     * Speech; see {@link Ac3DynamicRangeProfile#SPEECH}.
     */
    SPEECH(Ac3DynamicRangeProfile.SPEECH);

    /**
     * The curve of the profile.
     */
    private final Ac3DynamicRangeProfile curve;

    AacDynamicRangeProfile(Ac3DynamicRangeProfile curve) {
        this.curve = curve;
    }

    /**
     * Returns the gain the profile gives a program level.
     *
     * @param level the program level in dB, shifted so that the declared program loudness falls at -31 dB
     * @return the gain in dB, positive to boost and negative to cut; 0 for {@link #NONE}
     */
    public double gain(double level) {
        return curve.gain(level);
    }
}

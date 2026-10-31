package com.github.auties00.smalt.metadata;

import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Holds an Apple Sound Check volume normalization value, the {@code iTunNORM} tag iTunes stores (an MP4 free-form
 * item {@code ----:com.apple.iTunes:iTunNORM}, an ID3v2 {@code COMM} frame described {@code iTunNORM}), and converts
 * it to and from ReplayGain.
 *
 * <p>The tag is ten 32-bit unsigned hexadecimal numbers, each written as a space and eight digits:
 * <ol>
 *   <li>the volume adjustment of the left and the right channel in thousandths of the reference, so that
 *       {@code 1000} is no adjustment and the gain in decibels is {@code -10 log10(value / 1000)};</li>
 *   <li>the same adjustments relative to {@code 2500};</li>
 *   <li>two numbers iTunes computes for itself, kept but not interpreted;</li>
 *   <li>the peak sample of the left and the right channel, a 16-bit amplitude, {@code 32768} being full scale;</li>
 *   <li>two numbers iTunes computes for itself, kept but not interpreted.</li>
 * </ol>
 * {@link #gainDb()} and {@link #peak()} take the louder channel, and {@link #ofReplayGain(double, double)} writes
 * one gain and one peak for both channels and zero for the numbers it does not interpret; the conversion equates
 * one decibel of Sound Check with one decibel of ReplayGain, as the tools that convert between them do.
 *
 * <p>Instances are immutable and thread-safe.
 *
 * @apiNote {@link com.github.auties00.smalt.audio.loudness.ReplayGain#fromTags(MediaTags) ReplayGain.fromTags} reads
 * the track gain and peak of a file that has only this tag, and
 * {@link com.github.auties00.smalt.audio.loudness.ReplayGain#toTags(MediaTags,
 * com.github.auties00.smalt.audio.loudness.ReplayGain.TagFormat) toTags} with
 * {@link com.github.auties00.smalt.audio.loudness.ReplayGain.TagFormat#SOUND_CHECK SOUND_CHECK} writes it.
 */
public final class SoundCheck {
    /**
     * The tag key iTunes stores the value under, {@code iTunNORM}.
     */
    public static final String KEY = "iTunNORM";

    /**
     * The number of numbers the tag holds.
     */
    private static final int COUNT = 10;

    /**
     * The largest number the tag holds.
     */
    private static final long MAX = 0xFFFFFFFFL;

    /**
     * The adjustment of no gain relative to the first reference.
     */
    private static final double REFERENCE_1000 = 1000;

    /**
     * The adjustment of no gain relative to the second reference.
     */
    private static final double REFERENCE_2500 = 2500;

    /**
     * The peak amplitude of full scale.
     */
    private static final double FULL_SCALE = 32768;

    /**
     * Matches the tag: ten hexadecimal numbers of up to eight digits, separated by white space.
     */
    private static final Pattern FORMAT = Pattern.compile("\\s*(?:[0-9A-Fa-f]{1,8}\\s+){9}[0-9A-Fa-f]{1,8}\\s*");

    /**
     * The ten numbers.
     */
    private final long[] values;

    /**
     * Constructs a value.
     *
     * @param values the ten numbers, owned by this instance
     */
    private SoundCheck(long[] values) {
        this.values = values;
    }

    /**
     * Parses the text of an {@code iTunNORM} tag.
     *
     * @param text the ten hexadecimal numbers
     * @return the value, or empty when the text is not ten hexadecimal numbers of up to eight digits
     */
    public static Optional<SoundCheck> parse(String text) {
        if (!FORMAT.matcher(text).matches()) {
            return Optional.empty();
        }
        var parts = text.strip().split("\\s+");
        var values = new long[COUNT];
        for (var i = 0; i < COUNT; i++) {
            values[i] = Long.parseLong(parts[i], 16);
        }
        return Optional.of(new SoundCheck(values));
    }

    /**
     * Returns the Sound Check value of the {@value #KEY} tag of a set of tags.
     *
     * @param tags the tags to read the entry from
     * @return the value of the first {@value #KEY} entry, or empty when there is none or it does not parse
     */
    public static Optional<SoundCheck> of(MediaTags tags) {
        return tags.get(KEY).flatMap(SoundCheck::parse);
    }

    /**
     * Returns the Sound Check value of a ReplayGain gain and peak.
     *
     * @param gainDb the gain in decibels, negative to attenuate
     * @param peak the peak amplitude, {@code 1} being full scale
     * @return the value, adjustments and peaks clamped to the 32-bit range
     * @throws IllegalArgumentException if the gain or the peak is not finite or the peak is negative
     */
    public static SoundCheck ofReplayGain(double gainDb, double peak) {
        if (!Double.isFinite(gainDb) || !Double.isFinite(peak) || peak < 0) {
            throw new IllegalArgumentException("ReplayGain gain " + gainDb + " dB and peak " + peak
                    + " are not a finite gain and a non-negative peak");
        }
        var scale = StrictMath.pow(10, -gainDb / 10);
        var adjustment = clamp(Math.round(REFERENCE_1000 * scale), 1);
        var wide = clamp(Math.round(REFERENCE_2500 * scale), 1);
        var amplitude = clamp(Math.round(peak * FULL_SCALE), 0);
        return new SoundCheck(new long[]{adjustment, adjustment, wide, wide, 0, 0, amplitude, amplitude, 0, 0});
    }

    /**
     * Clamps a number to the range the tag holds.
     *
     * @param value the number
     * @param min the smallest number accepted
     * @return the clamped number
     */
    private static long clamp(long value, long min) {
        return Math.max(min, Math.min(MAX, value));
    }

    /**
     * Returns one of the ten numbers.
     *
     * @param index the index, from 0 to 9
     * @return the number, from 0 to {@code 0xFFFFFFFF}
     * @throws IndexOutOfBoundsException if the index is not from 0 to 9
     */
    public long value(int index) {
        return values[index];
    }

    /**
     * Returns the gain of the louder channel, the ReplayGain equivalent of the value.
     *
     * @return the gain in decibels, negative to attenuate; an adjustment of zero counts as one thousandth
     */
    public double gainDb() {
        var adjustment = Math.max(1, Math.max(values[0], values[1]));
        return -10 * StrictMath.log10(adjustment / REFERENCE_1000);
    }

    /**
     * Returns the peak of the louder channel.
     *
     * @return the peak amplitude, {@code 1} being full scale
     */
    public double peak() {
        return Math.max(values[6], values[7]) / FULL_SCALE;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof SoundCheck that && Arrays.equals(values, that.values);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(values);
    }

    /**
     * Returns the text of the {@code iTunNORM} tag.
     *
     * @return the ten numbers, each a space and eight upper-case hexadecimal digits
     */
    @Override
    public String toString() {
        var out = new StringBuilder(9 * COUNT);
        for (var value : values) {
            out.append(String.format(Locale.ROOT, " %08X", value));
        }
        return out.toString();
    }
}

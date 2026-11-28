package com.github.auties00.smalt.audio.aac.internal;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.Speaker;
import com.github.auties00.smalt.audio.aac.AacDownmix;

import java.util.Arrays;
import java.util.List;

/**
 * Mixes decoded AAC blocks down to stereo or mono with the downmix metadata of the stream.
 *
 * <p>Three sources of coefficients are used, the first available one winning:
 * <ul>
 *   <li>The downmixing levels of the MPEG-4 ancillary data of ETSI TS 101 154 (Annex C), in a data stream element,
 *   with the extension of ISO/IEC 14496-3 Amd. 4: the center and surround mix levels, the levels A and B that fold a
 *   front center pair, a second surround pair or a back center channel into 5.1, the LFE level, and the global gains
 *   of the 5.1 and stereo downmixes (a front center pair joins the center at A and the front pair at B; with both a
 *   side and a back pair, the side pair forms the surround at A and the back pair joins it at B; a back center joins
 *   both surrounds at B, the surround pair then taking A; the 5.1 gain applies when such a fold takes place). The
 *   levels apply to a layout with a surround pair; a 3/0 or 3/1 layout mixes at
 *   the default levels, as the reference decoder (Fraunhofer FDK AAC) does.</li>
 *   <li>The {@code matrix_mixdown_idx} and {@code pseudo_surround_enable} of a program configuration element, which
 *   ISO/IEC 14496-3 subclause 4.5.1.2.2 defines for a 3/2 layout (center, front pair, surround pair, any LFE left
 *   out): {@code L' = (L + C/sqrt(2) + A Ls) / (1 + 1/sqrt(2) + A)}, and with pseudo surround
 *   {@code L' = (L + C/sqrt(2) - A (Ls + Rs)) / (1 + 1/sqrt(2) + 2A)} and
 *   {@code R' = (R + C/sqrt(2) + A (Ls + Rs)) / (1 + 1/sqrt(2) + 2A)}, A taking 1/sqrt(2), 1/2, 1/(2 sqrt(2))
 *   or 0.</li>
 *   <li>Otherwise the default levels: -3 dB for the center and surround channels, without the LFE.</li>
 * </ul>
 * The stereo downmix is not normalized, as the specifications write it; the mono downmix is the sum of its two
 * channels. Speakers outside the roles above (height, wide and direct surround speakers) join the side of the stereo
 * image they sit on at -3 dB, or both sides at -3 dB when centered. Instances are not thread-safe.
 */
public final class Downmixer {
    /**
     * The sync byte of the MPEG-4 ancillary data of ETSI TS 101 154.
     */
    private static final int ANCILLARY_SYNC = 0xBC;

    /**
     * The gains of the 3-bit center, surround and A/B mix level indexes: 0 to -9 dB in 1.5 dB steps, then silence.
     */
    private static final double[] MIX_LEVELS = {1.0, StrictMath.pow(10, -1.5 / 20), StrictMath.pow(10, -3.0 / 20),
            StrictMath.pow(10, -4.5 / 20), 0.5, StrictMath.pow(10, -7.5 / 20), StrictMath.pow(10, -9.0 / 20), 0};

    /**
     * The decibels of the 4-bit LFE mix level indexes; the last one silences the LFE.
     */
    private static final double[] LFE_LEVELS = {10, 6, 4.5, 3, 1.5, 0, -1.5, -3, -4.5, -6, -10, -15, -20, -30, -40,
            Double.NEGATIVE_INFINITY};

    /**
     * The values of A of the matrix mixdown, indexed by {@code matrix_mixdown_idx}.
     */
    private static final double[] MATRIX_LEVELS = {1 / Math.sqrt(2), 0.5, 1 / (2 * Math.sqrt(2)), 0};

    /**
     * The default mix level, -3 dB.
     */
    private static final double DEFAULT_LEVEL = 1 / Math.sqrt(2);

    private final AacDownmix target;

    /**
     * Whether the stream carried downmixing levels, and their indexes (-1 for a level switched off).
     */
    private boolean levelsPresent;

    private int centerLevel = -1;

    private int surroundLevel = -1;

    /**
     * The extended levels A and B, or -1 when absent.
     */
    private int levelA = -1;

    private int levelB = -1;

    /**
     * The LFE level index, or -1 when absent.
     */
    private int lfeLevel = -1;

    /**
     * The global gains of the 5.1 and the stereo downmix in quarter dB, or {@link Integer#MIN_VALUE} when absent.
     */
    private int gain5 = Integer.MIN_VALUE;

    private int gain2 = Integer.MIN_VALUE;

    /**
     * The matrix mixdown of the program configuration in use, as {@link ProgramConfig#matrixMixdown()} holds it.
     */
    private int matrixMixdown = -1;

    /**
     * The input layout {@link #coefficients} was computed for, or {@code null} when the metadata changed since.
     */
    private ChannelLayout cachedLayout;

    /**
     * The coefficients of the stereo downmix, two rows of one column per input channel.
     */
    private double[][] coefficients;

    /**
     * The output buffer, reused while the format holds.
     */
    private AudioBuffer output;

    /**
     * The left and right channels of the stereo downmix of the block being mixed.
     */
    private float[] left = new float[0];

    private float[] right = new float[0];

    /**
     * Creates a downmixer.
     *
     * @param target the downmix, {@link AacDownmix#MONO} or {@link AacDownmix#STEREO}
     * @throws IllegalArgumentException if {@code target} is {@link AacDownmix#NONE}
     */
    public Downmixer(AacDownmix target) {
        if (target == AacDownmix.NONE) {
            throw new IllegalArgumentException("no downmix");
        }
        this.target = target;
    }

    /**
     * Uses the matrix mixdown of a program configuration from now on.
     *
     * @param matrixMixdown the {@code matrix_mixdown_idx} times two plus the {@code pseudo_surround_enable} flag, or
     * -1 for none
     */
    public void programMixdown(int matrixMixdown) {
        if (matrixMixdown != this.matrixMixdown) {
            this.matrixMixdown = matrixMixdown;
            cachedLayout = null;
        }
    }

    /**
     * Takes the downmixing levels from the payload of a data stream element when it holds the MPEG-4 ancillary data
     * of ETSI TS 101 154 (Table C.22) with its extension; other payloads leave the levels as they are.
     *
     * @param data the array holding the payload
     * @param offset the index of the first payload byte
     * @param count the number of payload bytes
     */
    public void readAncillary(byte[] data, int offset, int count) {
        if (count < 3 || (data[offset] & 0xFF) != ANCILLARY_SYNC) {
            return;
        }
        var status = data[offset + 2] & 0xFF;
        var position = offset + 3;
        var end = offset + count;
        var levels = (status & 0x10) != 0;
        var extension = (status & 0x08) != 0;
        var length = (levels ? 1 : 0) + ((status & 0x04) != 0 ? 2 : 0) + ((status & 0x02) != 0 ? 2 : 0)
                + ((status & 0x01) != 0 ? 2 : 0) + (extension ? 1 : 0);
        if (position + length > end) {
            return;
        }
        var center = -1;
        var surround = -1;
        if (levels) {
            var value = data[position++] & 0xFF;
            center = (value & 0x80) != 0 ? value >> 4 & 7 : -1;
            surround = (value & 0x08) != 0 ? value & 7 : -1;
        }
        position += ((status & 0x04) != 0 ? 2 : 0) + ((status & 0x02) != 0 ? 2 : 0) + ((status & 0x01) != 0 ? 2 : 0);
        var a = -1;
        var b = -1;
        var lfe = -1;
        var global5 = Integer.MIN_VALUE;
        var global2 = Integer.MIN_VALUE;
        if (extension) {
            var flags = data[position++] & 0xFF;
            var extended = (flags & 0x40) != 0;
            var gains = (flags & 0x20) != 0;
            var lfePresent = (flags & 0x10) != 0;
            if (position + (extended ? 1 : 0) + (gains ? 2 : 0) + (lfePresent ? 1 : 0) > end) {
                return;
            }
            if (extended) {
                var value = data[position++] & 0xFF;
                a = value >> 5;
                b = value >> 2 & 7;
            }
            if (gains) {
                var value = (data[position] & 0xFF) << 8 | data[position + 1] & 0xFF;
                position += 2;
                global5 = (value & 0x8000) != 0 ? -(value >> 9 & 0x3F) : value >> 9 & 0x3F;
                global2 = (value & 0x0080) != 0 ? -(value >> 1 & 0x3F) : value >> 1 & 0x3F;
            }
            if (lfePresent) {
                lfe = (data[position] & 0xFF) >> 4;
            }
        }
        if (!levelsPresent || center != centerLevel || surround != surroundLevel || a != levelA || b != levelB
                || lfe != lfeLevel || global5 != gain5 || global2 != gain2) {
            levelsPresent = true;
            centerLevel = center;
            surroundLevel = surround;
            levelA = a;
            levelB = b;
            lfeLevel = lfe;
            gain5 = global5;
            gain2 = global2;
            cachedLayout = null;
        }
    }

    /**
     * Returns the layout of the downmix of a layout.
     *
     * @param layout the decoded layout
     * @return mono or stereo, or {@code layout} itself when it has no more channels than the downmix
     */
    public ChannelLayout layout(ChannelLayout layout) {
        var channels = target == AacDownmix.MONO ? 1 : 2;
        if (layout.channels() <= channels) {
            return layout;
        }
        return channels == 1 ? ChannelLayout.MONO : ChannelLayout.STEREO;
    }

    /**
     * Mixes a block down.
     *
     * @param block the decoded block
     * @return the downmix, valid until the next call, or {@code block} itself when it has no more channels than the
     * downmix
     */
    public AudioBuffer process(AudioBuffer block) {
        var layout = block.layout();
        var outputLayout = layout(layout);
        if (outputLayout == layout) {
            return block;
        }
        if (!layout.equals(cachedLayout)) {
            coefficients = coefficients(layout);
            cachedLayout = layout;
        }
        if (output == null || !output.layout().equals(outputLayout) || output.sampleRate() != block.sampleRate()
                || output.capacity() < block.frames()) {
            output = new AudioBuffer(outputLayout, block.sampleRate(), Math.max(block.frames(), 1));
        }
        var frames = block.frames();
        if (left.length < frames) {
            left = new float[frames];
            right = new float[frames];
        }
        Arrays.fill(left, 0, frames, 0);
        Arrays.fill(right, 0, frames, 0);
        for (var channel = 0; channel < layout.channels(); channel++) {
            var plane = block.plane(channel);
            var toLeft = (float) coefficients[0][channel];
            var toRight = (float) coefficients[1][channel];
            if (toLeft != 0) {
                for (var i = 0; i < frames; i++) {
                    left[i] += toLeft * plane[i];
                }
            }
            if (toRight != 0) {
                for (var i = 0; i < frames; i++) {
                    right[i] += toRight * plane[i];
                }
            }
        }
        if (outputLayout.channels() == 1) {
            var mono = output.plane(0);
            for (var i = 0; i < frames; i++) {
                mono[i] = left[i] + right[i];
            }
        } else {
            System.arraycopy(left, 0, output.plane(0), 0, frames);
            System.arraycopy(right, 0, output.plane(1), 0, frames);
        }
        output.setFrames(frames);
        return output;
    }

    /**
     * Computes the stereo downmix coefficients of a layout from the metadata in use.
     *
     * @param layout the decoded layout, of more channels than the downmix
     * @return two rows, left and right, of one coefficient per input channel
     */
    double[][] coefficients(ChannelLayout layout) {
        var speakers = layout.speakers();
        var n = speakers.size();
        var rows = new double[2][n];
        if (n == 2 && !speakers.contains(Speaker.LOW_FREQUENCY) && !speakers.contains(Speaker.FRONT_CENTER)
                || n == 1) {
            // a pair the mono downmix sums
            rows[0][0] = 1;
            if (n == 2) {
                rows[1][1] = 1;
            }
            return rows;
        }
        var sidePair = has(speakers, Speaker.SIDE_LEFT) && has(speakers, Speaker.SIDE_RIGHT);
        var backPair = has(speakers, Speaker.BACK_LEFT) && has(speakers, Speaker.BACK_RIGHT);
        var surroundPair = sidePair || backPair;
        if (!levelsPresent && matrixMixdown >= 0 && matrixLayout(speakers, sidePair, backPair)) {
            return matrix(speakers, sidePair);
        }
        var metadata = levelsPresent && surroundPair;
        var center = metadata && centerLevel >= 0 ? MIX_LEVELS[centerLevel] : DEFAULT_LEVEL;
        var surround = metadata && surroundLevel >= 0 ? MIX_LEVELS[surroundLevel] : DEFAULT_LEVEL;
        var a = metadata && levelA >= 0 ? MIX_LEVELS[levelA] : DEFAULT_LEVEL;
        var b = metadata && levelB >= 0 ? MIX_LEVELS[levelB] : DEFAULT_LEVEL;
        var lfe = metadata && lfeLevel >= 0 ? decibels(LFE_LEVELS[lfeLevel]) : 0;
        var folded = false;
        for (var channel = 0; channel < n; channel++) {
            var speaker = speakers.get(channel);
            double toLeft;
            double toRight;
            switch (speaker) {
                case FRONT_LEFT -> {
                    toLeft = 1;
                    toRight = 0;
                }
                case FRONT_RIGHT -> {
                    toLeft = 0;
                    toRight = 1;
                }
                case FRONT_CENTER -> {
                    toLeft = center;
                    toRight = center;
                }
                case LOW_FREQUENCY, LOW_FREQUENCY_2 -> {
                    toLeft = lfe;
                    toRight = lfe;
                }
                case FRONT_LEFT_OF_CENTER -> {
                    toLeft = b + a * center;
                    toRight = a * center;
                    folded = true;
                }
                case FRONT_RIGHT_OF_CENTER -> {
                    toLeft = a * center;
                    toRight = b + a * center;
                    folded = true;
                }
                case SIDE_LEFT, BACK_LEFT, SIDE_RIGHT, BACK_RIGHT -> {
                    var leftSide = speaker == Speaker.SIDE_LEFT || speaker == Speaker.BACK_LEFT;
                    double level;
                    if (sidePair && backPair) {
                        level = speaker == Speaker.SIDE_LEFT || speaker == Speaker.SIDE_RIGHT ? a : b;
                        folded = true;
                    } else if (has(speakers, Speaker.BACK_CENTER)) {
                        level = a;
                    } else {
                        level = 1;
                    }
                    toLeft = leftSide ? surround * level : 0;
                    toRight = leftSide ? 0 : surround * level;
                }
                case BACK_CENTER -> {
                    var level = surroundPair ? b : 1;
                    folded |= surroundPair;
                    toLeft = surround * level;
                    toRight = surround * level;
                }
                default -> {
                    var name = speaker.name();
                    toLeft = name.contains("RIGHT") ? 0 : DEFAULT_LEVEL;
                    toRight = name.contains("LEFT") ? 0 : DEFAULT_LEVEL;
                }
            }
            rows[0][channel] = toLeft;
            rows[1][channel] = toRight;
        }
        var scale = 1.0;
        if (metadata && folded && gain5 != Integer.MIN_VALUE) {
            scale *= decibels(gain5 / 4.0);
        }
        if (metadata && gain2 != Integer.MIN_VALUE) {
            scale *= decibels(gain2 / 4.0);
        }
        if (scale != 1) {
            for (var row : rows) {
                for (var channel = 0; channel < n; channel++) {
                    row[channel] *= scale;
                }
            }
        }
        return rows;
    }

    /**
     * Returns whether a layout is the 3/2 layout of the matrix mixdown: a center, a front pair and one surround pair,
     * with or without an LFE.
     */
    private static boolean matrixLayout(List<Speaker> speakers, boolean sidePair, boolean backPair) {
        if (sidePair == backPair || !has(speakers, Speaker.FRONT_CENTER) || !has(speakers, Speaker.FRONT_LEFT)
                || !has(speakers, Speaker.FRONT_RIGHT)) {
            return false;
        }
        var lfe = has(speakers, Speaker.LOW_FREQUENCY) ? 1 : 0;
        return speakers.size() == 5 + lfe;
    }

    /**
     * Computes the coefficients of the matrix mixdown of a 3/2 layout.
     *
     * @param speakers the speakers of the layout
     * @param sidePair whether the surround pair is the side pair
     * @return the two rows
     */
    private double[][] matrix(List<Speaker> speakers, boolean sidePair) {
        var a = MATRIX_LEVELS[matrixMixdown >> 1];
        var pseudo = (matrixMixdown & 1) != 0;
        var norm = 1 / (1 + DEFAULT_LEVEL + (pseudo ? 2 * a : a));
        var rows = new double[2][speakers.size()];
        var surroundLeft = sidePair ? Speaker.SIDE_LEFT : Speaker.BACK_LEFT;
        var surroundRight = sidePair ? Speaker.SIDE_RIGHT : Speaker.BACK_RIGHT;
        for (var channel = 0; channel < speakers.size(); channel++) {
            var speaker = speakers.get(channel);
            if (speaker == Speaker.FRONT_LEFT) {
                rows[0][channel] = norm;
            } else if (speaker == Speaker.FRONT_RIGHT) {
                rows[1][channel] = norm;
            } else if (speaker == Speaker.FRONT_CENTER) {
                rows[0][channel] = norm * DEFAULT_LEVEL;
                rows[1][channel] = norm * DEFAULT_LEVEL;
            } else if (speaker == surroundLeft || speaker == surroundRight) {
                if (pseudo) {
                    rows[0][channel] = -norm * a;
                    rows[1][channel] = norm * a;
                } else {
                    rows[speaker == surroundLeft ? 0 : 1][channel] = norm * a;
                }
            }
        }
        return rows;
    }

    private static boolean has(List<Speaker> speakers, Speaker speaker) {
        return speakers.contains(speaker);
    }

    private static double decibels(double decibels) {
        return decibels == Double.NEGATIVE_INFINITY ? 0 : StrictMath.pow(10, decibels / 20);
    }

}

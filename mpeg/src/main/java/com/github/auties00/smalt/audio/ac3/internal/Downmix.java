package com.github.auties00.smalt.audio.ac3.internal;

import java.util.Arrays;

/**
 * Computes the downmix coefficients of an AC-3 or E-AC-3 program to two channels (Lo/Ro or Lt/Rt)
 * or one, following ATSC A/52 sections 7.8.1 and 7.8.2, Annex D section 3.1 and Annex E section
 * 3.9.
 *
 * <p>The center and surround mix levels come from the frame: the Lo/Ro or Lt/Rt levels of the
 * alternate syntax or of the E-AC-3 mixing metadata when present, the {@code cmixlev} and
 * {@code surmixlev} levels of AC-3 otherwise, and -3 dB when the frame carries neither. The LFE is
 * mixed into the front channels only when an E-AC-3 frame carries an LFE mix level. The
 * coefficients are then scaled down together so that no output can exceed full scale when every
 * input is at full scale.
 */
public final class Downmix {
    /**
     * The output of a downmix.
     */
    public enum Mode {
        /**
         * Two-channel Lo/Ro output.
         */
        STEREO,

        /**
         * Two-channel Lt/Rt (matrix surround compatible) output.
         */
        MATRIX,

        /**
         * One-channel output: the Lo/Ro downmix summed.
         */
        MONO
    }

    /**
     * The levels of the 3-bit mix level codes of Annex D tables D2.3 to D2.6:
     * {@code 2^((2 - code) / 4)} for codes 0 to 6, zero for code 7.
     */
    private static final float[] LEVELS = {1.4142135f, 1.1892071f, 1.0f, 0.8408964f, 0.70710677f, 0.59460354f,
            0.5f, 0.0f};

    /**
     * The center mix levels of {@code cmixlev} (A/52 table 5.9), the reserved code read as -4.5 dB.
     */
    private static final float[] CENTER_LEVELS = {0.70710677f, 0.59460354f, 0.5f, 0.59460354f};

    /**
     * The surround mix levels of {@code surmixlev} (A/52 table 5.10), the reserved code read as
     * -6 dB.
     */
    private static final float[] SURROUND_LEVELS = {0.70710677f, 0.5f, 0.0f, 0.5f};

    /**
     * The level of -3 dB.
     */
    private static final float MINUS_3_DB = 0.70710677f;

    /**
     * Prevents instantiation.
     */
    private Downmix() {
        throw new AssertionError();
    }

    /**
     * Computes the downmix of the coded channels of a frame.
     *
     * @param header the frame header of the independent substream
     * @param mode the output
     * @param out receives the coefficients, by output channel then coded channel (LFE last); at
     * least {@code [2][6]}
     * @return the number of output channels
     */
    public static int coefficients(FrameHeader header, Mode mode, float[][] out) {
        var outputs = mode == Mode.MONO ? 1 : 2;
        var coded = header.channels + (header.lfe ? 1 : 0);
        for (var row = 0; row < outputs; row++) {
            Arrays.fill(out[row], 0, coded, 0);
        }
        var matrix = mode == Mode.MATRIX;
        var acmod = header.acmod;
        if (acmod == 0) {
            if (mode == Mode.MONO) {
                out[0][0] = 0.5f;
                out[0][1] = 0.5f;
            } else {
                out[0][0] = 1;
                out[1][1] = 1;
            }
            return normalize(out, outputs, coded);
        }
        float center;
        float surround;
        if (matrix) {
            center = header.ltrtCenterMixLevel >= 0 ? LEVELS[header.ltrtCenterMixLevel] : MINUS_3_DB;
            surround = header.ltrtSurroundMixLevel >= 0 ? surroundLevel(header.ltrtSurroundMixLevel) : MINUS_3_DB;
        } else {
            center = loroCenter(header);
            surround = loroSurround(header);
        }
        var left = new float[coded];
        var right = new float[coded];
        switch (acmod) {
            case 1 -> {
                left[0] = MINUS_3_DB;
                right[0] = MINUS_3_DB;
            }
            case 2 -> {
                left[0] = 1;
                right[1] = 1;
            }
            case 3 -> {
                left[0] = 1;
                right[2] = 1;
                left[1] = center;
                right[1] = center;
            }
            case 4 -> {
                left[0] = 1;
                right[1] = 1;
                surroundSingle(left, right, 2, surround, matrix);
            }
            case 5 -> {
                left[0] = 1;
                right[2] = 1;
                left[1] = center;
                right[1] = center;
                surroundSingle(left, right, 3, surround, matrix);
            }
            case 6 -> {
                left[0] = 1;
                right[1] = 1;
                surroundPair(left, right, 2, surround, matrix);
            }
            default -> {
                left[0] = 1;
                right[2] = 1;
                left[1] = center;
                right[1] = center;
                surroundPair(left, right, 3, surround, matrix);
            }
        }
        if (header.lfe && header.lfeMixLevel >= 0) {
            var lfeLevel = (float) StrictMath.pow(10, (10 - header.lfeMixLevel - 4.5) / 20);
            left[coded - 1] = lfeLevel;
            right[coded - 1] = lfeLevel;
        }
        if (mode == Mode.MONO) {
            for (var ch = 0; ch < coded; ch++) {
                out[0][ch] = left[ch] + right[ch];
            }
        } else {
            System.arraycopy(left, 0, out[0], 0, coded);
            System.arraycopy(right, 0, out[1], 0, coded);
        }
        return normalize(out, outputs, coded);
    }

    /**
     * Returns the Lo/Ro center mix level of a frame: the {@code lorocmixlev} level of the alternate syntax or the
     * E-AC-3 mixing metadata when the frame carries Lo/Ro levels, its {@code cmixlev} level otherwise, -3 dB without
     * either.
     *
     * @param header the frame header
     * @return the level
     */
    private static float loroCenter(FrameHeader header) {
        if (header.loroCenterMixLevel >= 0 || header.loroSurroundMixLevel >= 0) {
            return header.loroCenterMixLevel >= 0 ? LEVELS[header.loroCenterMixLevel] : MINUS_3_DB;
        }
        return header.centerMixLevel >= 0 ? CENTER_LEVELS[header.centerMixLevel] : MINUS_3_DB;
    }

    /**
     * Returns the Lo/Ro surround mix level of a frame, chosen as {@link #loroCenter(FrameHeader)} chooses the center
     * level.
     *
     * @param header the frame header
     * @return the level
     */
    private static float loroSurround(FrameHeader header) {
        if (header.loroCenterMixLevel >= 0 || header.loroSurroundMixLevel >= 0) {
            return header.loroSurroundMixLevel >= 0 ? surroundLevel(header.loroSurroundMixLevel) : MINUS_3_DB;
        }
        return header.surroundMixLevel >= 0 ? SURROUND_LEVELS[header.surroundMixLevel] : MINUS_3_DB;
    }

    /**
     * Returns whether a frame carries a karaoke program (A/52 Annex C section C.2.1): {@code bsmod} 7 with two or
     * more channels.
     *
     * @param header the frame header of the independent substream
     * @return whether the program is karaoke
     */
    public static boolean karaoke(FrameHeader header) {
        return header.bsmod == 7 && header.acmod >= 2;
    }

    /**
     * Computes the reproduction of a karaoke program (A/52 Annex C section C.2.3): the coefficients of
     * {@code Lk = L + a V1 + b V2 + c M}, {@code Ck = d V1 + e V2 + f M} and {@code Rk = R + g V1 + h V2 + i M} of
     * table C.2.2 for a karaoke-aware decoder, or of table C.2.3 for a karaoke-capable one, scaled down together so
     * that no output can exceed full scale. A selection of V2, or of both vocals, in a program with a single vocal
     * reproduces what that program has: no vocal, or V1 as a single vocal. The LFE channel is not reproduced.
     *
     * @param header the frame header of a karaoke program ({@link #karaoke(FrameHeader)})
     * @param vocals the reproduction: 0 karaoke-aware, 1 no vocal, 2 V1, 3 V2, 4 both vocals
     * @param outputs 3 for the 3/0 reproduction (rows L, R, C), 2 for 2/0 (rows L, R), 1 for the sum of 2/0
     * @param out receives the coefficients, by output channel then coded channel (LFE last); at least {@code [3][6]}
     * @return {@code outputs}
     */
    public static int karaoke(FrameHeader header, int vocals, int outputs, float[][] out) {
        var coded = header.channels + (header.lfe ? 1 : 0);
        for (var row = 0; row < 3; row++) {
            Arrays.fill(out[row], 0, coded, 0);
        }
        var acmod = header.acmod;
        var melody = (acmod & 1) != 0 ? 1 : -1;
        var right = melody > 0 ? 2 : 1;
        var vocal1 = acmod >= 4 ? right + 1 : -1;
        var vocal2 = acmod >= 6 ? right + 2 : -1;
        var clev = loroCenter(header);
        var slev = loroSurround(header);
        var two = outputs < 3;
        var lk = new float[3];
        var ck = new float[3];
        var rk = new float[3];
        var single = vocal2 < 0;
        var selection = vocals;
        if (single && selection == 3) {
            selection = 1;
        } else if (single && selection == 4) {
            selection = 2;
        }
        switch (selection) {
            case 0 -> {
                if (two) {
                    var level = single ? MINUS_3_DB * slev : slev;
                    lk[0] = level;
                    rk[single ? 0 : 1] = level;
                } else if (single) {
                    ck[0] = slev;
                } else {
                    lk[0] = slev;
                    rk[1] = slev;
                }
            }
            case 2 -> {
                if (two) {
                    lk[0] = MINUS_3_DB;
                    rk[0] = MINUS_3_DB;
                } else {
                    ck[0] = 1;
                }
            }
            case 3 -> {
                if (two) {
                    lk[1] = MINUS_3_DB;
                    rk[1] = MINUS_3_DB;
                } else {
                    ck[1] = 1;
                }
            }
            case 4 -> {
                lk[0] = 1;
                rk[1] = 1;
            }
            default -> {
            }
        }
        if (two) {
            lk[2] = clev;
            rk[2] = clev;
        } else {
            ck[2] = 1;
        }
        var rows = new float[][]{lk, rk, ck};
        var sources = new int[]{vocal1, vocal2, melody};
        out[0][0] = 1;
        out[1][right] = 1;
        for (var row = 0; row < 3; row++) {
            for (var k = 0; k < 3; k++) {
                if (sources[k] >= 0) {
                    out[row][sources[k]] += rows[row][k];
                }
            }
        }
        if (outputs == 1) {
            for (var ch = 0; ch < coded; ch++) {
                out[0][ch] += out[1][ch];
            }
        }
        return normalize(out, outputs, coded);
    }

    /**
     * Returns the level of a 3-bit surround mix level code, whose reserved codes 0 to 2 read as
     * -1.5 dB (Annex D tables D2.4 and D2.6).
     *
     * @param code the 3-bit mix level code
     * @return the level
     */
    private static float surroundLevel(int code) {
        return code < 3 ? LEVELS[3] : LEVELS[code];
    }

    /**
     * Mixes a single surround channel.
     *
     * @param left the left output coefficients
     * @param right the right output coefficients
     * @param channel the coded index of the surround channel
     * @param level the surround mix level
     * @param matrix whether the output is Lt/Rt
     */
    private static void surroundSingle(float[] left, float[] right, int channel, float level, boolean matrix) {
        if (matrix) {
            left[channel] = -level;
            right[channel] = level;
        } else {
            left[channel] = MINUS_3_DB * level;
            right[channel] = MINUS_3_DB * level;
        }
    }

    /**
     * Mixes a pair of surround channels.
     *
     * @param left the left output coefficients
     * @param right the right output coefficients
     * @param first the coded index of the left surround channel
     * @param level the surround mix level
     * @param matrix whether the output is Lt/Rt
     */
    private static void surroundPair(float[] left, float[] right, int first, float level, boolean matrix) {
        if (matrix) {
            left[first] = -level;
            left[first + 1] = -level;
            right[first] = level;
            right[first + 1] = level;
        } else {
            left[first] = level;
            right[first + 1] = level;
        }
    }

    /**
     * Scales the coefficients so that the absolute coefficients of every output sum to at most one.
     *
     * @param out the coefficients, scaled in place
     * @param outputs the number of outputs
     * @param coded the number of coded channels
     * @return {@code outputs}
     */
    private static int normalize(float[][] out, int outputs, int coded) {
        var largest = 0.0f;
        for (var row = 0; row < outputs; row++) {
            var sum = 0.0f;
            for (var ch = 0; ch < coded; ch++) {
                sum += Math.abs(out[row][ch]);
            }
            largest = Math.max(largest, sum);
        }
        if (largest > 1) {
            var scale = 1 / largest;
            for (var row = 0; row < outputs; row++) {
                for (var ch = 0; ch < coded; ch++) {
                    out[row][ch] *= scale;
                }
            }
        }
        return outputs;
    }
}

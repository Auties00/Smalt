package com.github.auties00.smalt.audio.mp3;

/**
 * Turns the subband samples of a granule into its 576 spectral lines with the forward MDCT of
 * ISO/IEC 11172-3 Annex C.1.5.3.
 *
 * <p>Each subband's MDCT spans 36 samples: the 18 of the previous granule and the 18 of the
 * current one. Every odd sample of every odd subband is negated first, which undoes the
 * frequency inversion the decoder applies after its IMDCT. Long, start and stop blocks window
 * the 36 samples and produce 18 lines per subband, in frequency order, followed by the
 * alias-reduction butterflies that the decoder's butterflies invert. Short blocks apply three
 * 12-sample MDCTs at offsets 6, 12 and 18 and produce 6 lines per subband and window; their
 * output is window-major: line {@code f} of window {@code w} at index {@code 192 w + f}. Mixed
 * blocks transform subbands 0 and 1 as a long block, with the one alias-reduction butterfly between
 * them, and the others as short blocks.
 *
 * <p>The decoder windows the two low subbands of a mixed block with the normal window, but those of
 * the start block before it and of the stop block after it with the start and stop windows (ISO/IEC
 * 11172-3 2.4.3.4.10.3), which do not cancel each other's aliasing. Around a mixed block the
 * encoder therefore analyses the two low subbands with biorthogonal windows: for a synthesis tail
 * {@code f} of the earlier granule and a synthesis head {@code g} of the later one, the analysis
 * tail {@code g(17 - n) / d(n)} and head {@code f(17 - n) / d(n)}, with
 * {@code d(n) = f(n) g(17 - n) + g(n) f(17 - n)}, make the overlap-add exact (both the time-domain
 * aliasing and the gain conditions of the lapped transform hold), so a decoder following the
 * standard's windows reconstructs those subbands exactly.
 *
 * @implNote This implementation scales the long transform by {@code 2/18} and the short one by
 * {@code 2/6}, the normalization under which the decoder's unscaled IMDCT and window overlap
 * reconstruct the subband samples exactly.
 */
final class Mp3HybridTransform {
    /**
     * The 36 by 18 cosine table of the long MDCT, scaled: entry {@code 18 i + m} holds
     * {@code cos(pi / 72 * (2 i + 19) * (2 m + 1)) / 9}.
     */
    static final float[] LONG_TABLE = new float[36 * 18];

    /**
     * The 12 by 6 cosine table of the short MDCT, scaled: entry {@code 6 i + m} holds
     * {@code cos(pi / 24 * (2 i + 7) * (2 m + 1)) / 3}.
     */
    private static final float[] SHORT_TABLE = new float[12 * 6];

    /**
     * The 36-sample windows of the long, start, short (unused) and stop block types.
     */
    private static final float[][] WINDOWS = new float[4][36];

    /**
     * The 12-sample window of each short block.
     */
    private static final float[] SHORT_WINDOW = new float[12];

    /**
     * The analysis window of the two low subbands of a start block followed by a mixed block.
     */
    static final float[] START_BEFORE_MIXED = new float[36];

    /**
     * The analysis window of the two low subbands of a stop block that follows a mixed block.
     */
    static final float[] STOP_AFTER_MIXED = new float[36];

    /**
     * The analysis windows of the two low subbands of a mixed block, indexed by whether a start
     * block precedes it and whether a stop block follows it.
     */
    private static final float[][][] MIXED_WINDOWS = new float[2][2][36];

    /**
     * The alias-reduction cosines {@code cs} (ISO/IEC 11172-3 Table B.9).
     */
    private static final float[] CS = Mp3Tables.ANTIALIAS[0];

    /**
     * The alias-reduction sines {@code ca} (ISO/IEC 11172-3 Table B.9).
     */
    private static final float[] CA = Mp3Tables.ANTIALIAS[1];

    static {
        for (var i = 0; i < 36; i++) {
            for (var m = 0; m < 18; m++) {
                LONG_TABLE[18 * i + m] = (float) (StrictMath.cos(Math.PI / 72 * (2 * i + 19) * (2 * m + 1)) / 9);
            }
        }
        for (var i = 0; i < 12; i++) {
            for (var m = 0; m < 6; m++) {
                SHORT_TABLE[6 * i + m] = (float) (StrictMath.cos(Math.PI / 24 * (2 * i + 7) * (2 * m + 1)) / 3);
            }
            SHORT_WINDOW[i] = (float) StrictMath.sin(Math.PI / 12 * (i + 0.5));
        }
        for (var i = 0; i < 36; i++) {
            WINDOWS[Mp3CodedGranule.LONG][i] = (float) StrictMath.sin(Math.PI / 36 * (i + 0.5));
        }
        var start = WINDOWS[Mp3CodedGranule.START];
        var stop = WINDOWS[Mp3CodedGranule.STOP];
        for (var i = 0; i < 18; i++) {
            start[i] = WINDOWS[Mp3CodedGranule.LONG][i];
            stop[35 - i] = WINDOWS[Mp3CodedGranule.LONG][35 - i];
        }
        for (var i = 18; i < 24; i++) {
            start[i] = 1;
            stop[35 - i] = 1;
        }
        for (var i = 24; i < 30; i++) {
            start[i] = (float) StrictMath.sin(Math.PI / 12 * (i - 18 + 0.5));
            stop[35 - i] = start[i];
        }
        var normal = WINDOWS[Mp3CodedGranule.LONG];
        var afterStart = biorthogonal(start, normal);
        var beforeStop = biorthogonal(normal, stop);
        for (var i = 0; i < 18; i++) {
            START_BEFORE_MIXED[i] = normal[i];
            START_BEFORE_MIXED[18 + i] = afterStart[0][i];
            STOP_AFTER_MIXED[i] = beforeStop[1][i];
            STOP_AFTER_MIXED[18 + i] = normal[18 + i];
            for (var head = 0; head < 2; head++) {
                for (var tail = 0; tail < 2; tail++) {
                    MIXED_WINDOWS[head][tail][i] = head == 1 ? afterStart[1][i] : normal[i];
                    MIXED_WINDOWS[head][tail][18 + i] = tail == 1 ? beforeStop[0][i] : normal[18 + i];
                }
            }
        }
    }

    /**
     * Returns the analysis windows that make the overlap of two granules exact under given synthesis
     * windows.
     *
     * @param earlier the 36-sample synthesis window of the earlier granule, whose second half overlaps
     * @param later the 36-sample synthesis window of the later granule, whose first half overlaps
     * @return the 18-sample analysis tail of the earlier granule and head of the later one
     */
    private static float[][] biorthogonal(float[] earlier, float[] later) {
        var tail = new float[18];
        var head = new float[18];
        for (var n = 0; n < 18; n++) {
            var m = 17 - n;
            double f = earlier[18 + n];
            double fm = earlier[18 + m];
            double g = later[n];
            double gm = later[m];
            var d = f * gm + g * fm;
            tail[n] = (float) (gm / d);
            head[n] = (float) (fm / d);
        }
        return new float[][]{tail, head};
    }

    /**
     * Returns the analysis window of the two low subbands of a mixed block.
     *
     * @param afterStart whether a start block precedes the mixed block
     * @param beforeStop whether a stop block follows it
     * @return the 36-sample window
     */
    static float[] mixedWindow(boolean afterStart, boolean beforeStop) {
        return MIXED_WINDOWS[afterStart ? 1 : 0][beforeStop ? 1 : 0];
    }

    /**
     * The DSP kernel.
     */
    private final Mp3EncoderKernel kernel;

    /**
     * The windowed MDCT inputs of the 32 subbands, 36 samples each.
     */
    private final float[] blocks = new float[32 * 36];

    /**
     * Creates a transform.
     *
     * @param kernel the DSP kernel
     */
    Mp3HybridTransform(Mp3EncoderKernel kernel) {
        this.kernel = kernel;
    }

    /**
     * Transforms one granule.
     *
     * @param previous  the subband samples of the previous granule, subband {@code k}, slot
     *                  {@code t} at {@code 18 k + t}
     * @param current   the subband samples of this granule, in the same layout
     * @param blockType the block type of {@link Mp3CodedGranule}
     * @param lines     receives the 576 lines
     */
    void transform(float[] previous, float[] current, int blockType, float[] lines) {
        transform(previous, current, blockType, null, lines);
    }

    /**
     * Transforms one long, start, stop or short granule, analysing its two low subbands with another
     * window.
     *
     * @param previous  the subband samples of the previous granule
     * @param current   the subband samples of this granule
     * @param blockType the block type of {@link Mp3CodedGranule}
     * @param lowWindow the 36-sample analysis window of subbands 0 and 1 of a long, start or stop
     *                  block, or {@code null} for the block type's window; short blocks ignore it
     * @param lines     receives the 576 lines
     */
    void transform(float[] previous, float[] current, int blockType, float[] lowWindow, float[] lines) {
        if (blockType == Mp3CodedGranule.SHORT) {
            transformShort(previous, current, lines);
            return;
        }
        var z = blocks;
        for (var sb = 0; sb < 32; sb++) {
            var window = sb < 2 && lowWindow != null ? lowWindow : WINDOWS[blockType];
            var base = 36 * sb;
            var sign = (sb & 1) != 0;
            for (var t = 0; t < 18; t++) {
                var p = previous[18 * sb + t];
                var c = current[18 * sb + t];
                if (sign && (t & 1) != 0) {
                    p = -p;
                    c = -c;
                }
                z[base + t] = p * window[t];
                z[base + 18 + t] = c * window[18 + t];
            }
        }
        kernel.mdct(z, LONG_TABLE, lines);
        for (var b = 18; b < 576; b += 18) {
            for (var i = 0; i < 8; i++) {
                var upper = lines[b + i];
                var lower = lines[b - 1 - i];
                lines[b + i] = upper * CS[i] + lower * CA[i];
                lines[b - 1 - i] = lower * CS[i] - upper * CA[i];
            }
        }
    }

    /**
     * Transforms one granule into a mixed block.
     *
     * @param previous    the subband samples of the previous granule
     * @param current     the subband samples of this granule
     * @param lowWindow   the 36-sample analysis window of subbands 0 and 1, from
     *                    {@link #mixedWindow}
     * @param shortLines  receives the window-major short spectra of all 32 subbands, as
     *                    {@link #transform} gives for a short block
     * @param lines       receives the mixed block: the 36 long lines of subbands 0 and 1, then the
     *                    short lines of subbands 2 to 31 window-major, line {@code f} of window
     *                    {@code w} at {@code 36 + 180 w + f - 12}
     */
    void transformMixed(float[] previous, float[] current, float[] lowWindow, float[] shortLines, float[] lines) {
        transformShort(previous, current, shortLines);
        var z = blocks;
        for (var sb = 0; sb < 2; sb++) {
            for (var t = 0; t < 18; t++) {
                var p = previous[18 * sb + t];
                var c = current[18 * sb + t];
                if (sb == 1 && (t & 1) != 0) {
                    p = -p;
                    c = -c;
                }
                z[t] = p * lowWindow[t];
                z[18 + t] = c * lowWindow[18 + t];
            }
            for (var m = 0; m < 18; m++) {
                var acc = 0.0f;
                for (var i = 0; i < 36; i++) {
                    acc += z[i] * LONG_TABLE[18 * i + m];
                }
                lines[18 * sb + m] = acc;
            }
        }
        for (var i = 0; i < 8; i++) {
            var upper = lines[18 + i];
            var lower = lines[17 - i];
            lines[18 + i] = upper * CS[i] + lower * CA[i];
            lines[17 - i] = lower * CS[i] - upper * CA[i];
        }
        for (var w = 0; w < 3; w++) {
            System.arraycopy(shortLines, 192 * w + 12, lines, Mp3BandLayout.MIXED_LONG_LINES + 180 * w, 180);
        }
    }

    /**
     * Transforms one granule into three short blocks.
     *
     * @param previous the subband samples of the previous granule
     * @param current  the subband samples of this granule
     * @param lines    receives the window-major short spectra
     */
    private void transformShort(float[] previous, float[] current, float[] lines) {
        var z = blocks;
        for (var sb = 0; sb < 32; sb++) {
            var sign = (sb & 1) != 0;
            for (var t = 0; t < 18; t++) {
                var p = previous[18 * sb + t];
                var c = current[18 * sb + t];
                if (sign && (t & 1) != 0) {
                    p = -p;
                    c = -c;
                }
                z[t] = p;
                z[18 + t] = c;
            }
            for (var w = 0; w < 3; w++) {
                var offset = 6 + 6 * w;
                for (var m = 0; m < 6; m++) {
                    var acc = 0.0f;
                    for (var i = 0; i < 12; i++) {
                        acc += z[offset + i] * SHORT_WINDOW[i] * SHORT_TABLE[6 * i + m];
                    }
                    lines[192 * w + 6 * sb + m] = acc;
                }
            }
        }
    }

    /**
     * Returns what puts the overlap of the previous granule back to this time, for an encoder that takes calls back.
     *
     * @return what restores it; it may be run more than once
     */
    Runnable undo() {
        var blocks = this.blocks.clone();
        return () -> System.arraycopy(blocks, 0, this.blocks, 0, blocks.length);
    }
}

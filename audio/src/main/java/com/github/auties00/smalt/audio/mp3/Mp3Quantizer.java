package com.github.auties00.smalt.audio.mp3;

import com.github.auties00.smalt.internal.bits.MsbBitWriter;

import java.util.Arrays;

/**
 * Quantizes the spectrum of one granule of one channel so that the noise of every coding band
 * stays under a target, and counts the bits of the result.
 *
 * <p>{@link #prepare} takes a granule's transform lines, band energies and masking thresholds.
 * {@link #quantize} then codes the granule for a noise offset {@code lambda} in decibels: every
 * band's target is its masking threshold raised by {@code lambda}. A band whose energy is under
 * its target is set to zero. Every other band gets the quantizer step whose estimated noise meets
 * its target; the coarsest of these steps becomes the global gain, and the scalefactors (with
 * {@code scalefac_scale}, {@code preflag} and, for short blocks, the subblock gains) refine the
 * others. The noise of each band is then measured and its scalefactor corrected up to two times.
 * Raising {@code lambda} lowers the bit count, which the frame encoder's rate control uses to fit
 * its budget.
 *
 * @implNote This implementation estimates a band's step from the noise of the power-law
 * quantizer, {@code N = 4/27 Q^(3/2) sum sqrt|x|}, the estimate 3GPP TS 26.403 5.6.2.1 uses for
 * AAC, whose quantizer is the same; the Layer III rounding offset of 0.4054 follows
 * ISO/IEC 11172-3 C.1.5.4.4.1.
 */
final class Mp3Quantizer {
    /**
     * The offset of {@link #SCALES} and {@link #STEPS}: the lowest effective gain they cover is
     * {@code -OFFSET}.
     */
    private static final int OFFSET = 256;

    /**
     * The quantizer scale {@code 2^(-3 (g - 210) / 16)} of every effective gain {@code g} from
     * {@code -256} to {@code 255}.
     */
    private static final float[] SCALES = new float[512];

    /**
     * The quantizer step {@code 2^((g - 210) / 4)} of every effective gain {@code g} from
     * {@code -256} to {@code 255}.
     */
    private static final float[] STEPS = new float[512];

    /**
     * The noise ratio over which a band's scalefactor is raised.
     */
    private static final float NOISE_HIGH = 1.4f;

    /**
     * The noise ratio under which a band's scalefactor is lowered.
     */
    private static final float NOISE_LOW = 0.35f;

    /**
     * The largest scalefactor of the long bands with 4-bit scalefactors (0 to 10) and the short
     * bands 0 to 5.
     */
    private static final int MAX_SF_LOW = 15;

    /**
     * The largest scalefactor of the long bands 11 to 20 and the short bands 6 to 11.
     */
    private static final int MAX_SF_HIGH = 7;

    /**
     * The change of a band's desired gain, in quarter steps, per decibel of noise offset:
     * {@code 8/3 log2(10) / 10}.
     */
    private static final float GAIN_PER_DECIBEL = (float) (8.0 / 3 * StrictMath.log(10) / StrictMath.log(2) / 10);

    static {
        for (var i = 0; i < 512; i++) {
            var g = i - OFFSET;
            SCALES[i] = (float) StrictMath.pow(2, -3.0 * (g - 210) / 16);
            STEPS[i] = (float) StrictMath.pow(2, (g - 210) / 4.0);
        }
    }

    /**
     * The DSP kernel.
     */
    private final Mp3EncoderKernel kernel;

    /**
     * Whether the stream is MPEG-1 (two granules, 4-bit {@code scalefac_compress}).
     */
    private final boolean mpeg1;

    /**
     * The Huffman coder.
     */
    private final Mp3Huffman huffman = new Mp3Huffman();

    /**
     * The magnitudes of the transform lines.
     */
    private final float[] magnitude = new float[576];

    /**
     * The magnitudes raised to the power 3/4.
     */
    private final float[] pow34 = new float[576];

    /**
     * Whether each line is negative.
     */
    private final boolean[] negative = new boolean[576];

    /**
     * The quantized magnitudes, in transform layout.
     */
    private final int[] quantized = new int[576];

    /**
     * The band layout of the prepared granule.
     */
    private Mp3BandLayout layout;

    /**
     * The block type of the prepared granule.
     */
    private int blockType;

    /**
     * The energy of each band.
     */
    private final float[] energy = new float[39];

    /**
     * The masking threshold of each band.
     */
    private final float[] threshold = new float[39];

    /**
     * The largest magnitude raised to the power 3/4 of each band.
     */
    private final float[] maxPow34 = new float[39];

    /**
     * The noise target of each band in the current pass.
     */
    private final float[] target = new float[39];

    /**
     * The desired effective gain of each band, {@link Integer#MIN_VALUE} for bands set to zero.
     */
    private final int[] desired = new int[39];

    /**
     * The desired gain of each band at a zero noise offset:
     * {@code 210 + 8/3 log2(6.75 T / sum sqrt|x|)}.
     */
    private final float[] baseGain = new float[39];

    /**
     * The coarsest gain at which each band keeps a non-zero value, less one quarter step.
     */
    private final float[] zeroGain = new float[39];

    /**
     * The smallest effective gain that keeps each band's values codable.
     */
    private final int[] minimumGain = new int[39];

    /**
     * The number of passes that measure every band's noise and correct its scalefactor.
     */
    private final int refinements;

    /**
     * The intensity stereo position of each coding band of the prepared granule (or
     * {@link Mp3CodedGranule#ILLEGAL_POSITION}) when it is the right channel of an intensity stereo
     * frame, otherwise {@code null}.
     */
    private int[] positions;

    /**
     * The MPEG-2 {@code intensity_scale} of the intensity positions.
     */
    private int intensityScale;

    /**
     * Whether each scalefactor of the coded granule lies above the channel's last non-zero band,
     * where the decoder reads it as an intensity position.
     */
    private final boolean[] aboveTop = new boolean[39];

    /**
     * The four MPEG-2 scalefactor lengths of the last choice.
     */
    private final int[] lengths = new int[4];

    /**
     * The last non-zero coding band of each short window, or of the whole granule at index 0.
     */
    private final int[] top = new int[3];

    /**
     * Creates a quantizer.
     *
     * @param kernel the DSP kernel
     * @param mpeg1 whether the stream is MPEG-1
     * @param refinements the number of passes that measure every band's noise and correct its
     * scalefactor
     */
    Mp3Quantizer(Mp3EncoderKernel kernel, boolean mpeg1, int refinements) {
        this.kernel = kernel;
        this.mpeg1 = mpeg1;
        this.refinements = refinements;
    }

    /**
     * Takes the spectrum of a granule.
     *
     * @param lines the transform lines: frequency order, or window-major for short blocks
     * @param blockType the block type of {@link Mp3CodedGranule}
     * @param layout the band layout matching the block type
     * @param bandEnergy the energy of each band
     * @param bandThreshold the masking threshold of each band
     */
    void prepare(float[] lines, int blockType, Mp3BandLayout layout, float[] bandEnergy, float[] bandThreshold) {
        this.layout = layout;
        this.blockType = blockType;
        for (var i = 0; i < 576; i++) {
            var x = lines[i];
            var a = Math.abs(x);
            magnitude[i] = a;
            negative[i] = x < 0;
            pow34[i] = (float) Math.sqrt(a * Math.sqrt(a));
        }
        for (var b = 0; b < layout.count; b++) {
            var sum = 0.0f;
            var max = 0.0f;
            for (var i = layout.start[b]; i < layout.end[b]; i++) {
                sum += (float) Math.sqrt(magnitude[i]);
                max = Math.max(max, pow34[i]);
            }
            maxPow34[b] = max;
            energy[b] = bandEnergy[b];
            threshold[b] = bandThreshold[b];
            minimumGain[b] = max == 0 ? -OFFSET : (int) Math.ceil(210 + 16.0 / 3 * log2(max / 8206.0 * 1.001));
            if (max > 0 && sum > 0 && threshold[b] > 0) {
                baseGain[b] = (float) (210 + 8.0 / 3 * log2(6.75 * threshold[b] / sum));
                zeroGain[b] = (float) (210 + 16.0 / 3 * log2(max / 0.5946) - 1);
            }
        }
    }

    /**
     * Sets the intensity stereo positions of the prepared granule, the right channel of an intensity
     * stereo frame, or clears them.
     *
     * <p>{@link #quantize} then writes, into every scalefactor above the channel's last non-zero
     * band (per window for short blocks, as the decoder finds the intensity bound), the band's
     * position, and codes the scalefactors with the intensity tables of MPEG-2.
     *
     * @param positions the position of each coding band, from 0 (or
     * {@link Mp3CodedGranule#ILLEGAL_POSITION} for the bands coded as left/right or mid/side), or
     * {@code null} outside intensity stereo; read when {@link #quantize} runs
     * @param scale the MPEG-2 {@code intensity_scale}, 0 or 1
     */
    void intensity(int[] positions, int scale) {
        this.positions = positions;
        this.intensityScale = scale;
    }

    /**
     * Returns the energy of a band of the prepared granule.
     *
     * @param band the coding band
     * @return the energy
     */
    float energy(int band) {
        return energy[band];
    }

    /**
     * Quantizes the prepared granule for a noise offset and counts its bits.
     *
     * @param lambda the offset of every band's noise target over its masking threshold, in
     * decibels
     * @param granule receives the coding; its block type is set by this method
     * @param previous the first granule of the frame when this is the second granule of an
     * MPEG-1 frame of the same channel, to share scalefactors, or {@code null}
     * @param search whether to search the Huffman region split exhaustively
     * @return the number of main data bits, {@code part2_3_length}
     */
    int quantize(float lambda, Mp3CodedGranule granule, Mp3CodedGranule previous, boolean search) {
        var layout = this.layout;
        var count = layout.count;
        var factor = (float) StrictMath.pow(10, lambda / 10);
        var anyActive = false;
        for (var b = 0; b < count; b++) {
            var t = threshold[b] * factor;
            target[b] = t;
            if (energy[b] <= t || maxPow34[b] == 0) {
                desired[b] = Integer.MIN_VALUE;
                continue;
            }
            anyActive = true;
            var gain = Math.min(baseGain[b] + GAIN_PER_DECIBEL * lambda, zeroGain[b]);
            desired[b] = Math.max((int) Math.floor(gain), minimumGain[b]);
        }
        granule.clear();
        granule.blockType = blockType;
        granule.mixed = layout.mixed;
        granule.intensity = positions != null;
        if (!anyActive) {
            granule.globalGain = 0;
            granule.scalefacCompress = 0;
            granule.part2Length = 0;
            if (positions != null) {
                Arrays.fill(quantized, 0);
                if (!mpeg1) {
                    keepBoundary(granule, true);
                    fillValues(granule);
                }
                placePositions(granule);
                granule.part2Length = scalefactorBits(granule, previous);
            }
            huffman.code(granule, layout.widths, false);
            return granule.part23Length();
        }
        var shortBlock = layout.shortBlocks;
        var scale = 0;
        var globalGain = chooseGlobalGain(0);
        if (globalGain < coarsestGain()) {
            var wider = chooseGlobalGain(1);
            if (wider > globalGain) {
                scale = 1;
                globalGain = wider;
            }
        }
        globalGain = Math.clamp(globalGain, 0, 255);
        granule.globalGain = globalGain;
        granule.scalefacScale = scale;
        var unit = scale == 0 ? 2 : 4;
        var sf = granule.scalefactors;
        if (shortBlock) {
            for (var w = 0; w < 3; w++) {
                var room = Integer.MAX_VALUE;
                for (var b = 0; b < count; b++) {
                    if (layout.window[b] == w && desired[b] != Integer.MIN_VALUE) {
                        room = Math.min(room, globalGain - desired[b]);
                    }
                }
                granule.subblockGain[w] = room == Integer.MAX_VALUE ? 0 : Math.clamp(room / 8, 0, 7);
            }
        }
        var preflag = false;
        for (var b = 0; b < count; b++) {
            var index = layout.scalefactor[b];
            if (index < 0 || desired[b] == Integer.MIN_VALUE) {
                continue;
            }
            var refine = globalGain - subblockSteps(granule, b) - desired[b];
            sf[index] = Math.clamp(Math.round((float) refine / unit), 0, maxScalefactor(b));
        }
        if (!shortBlock && mpeg1) {
            preflag = usePreemphasis(sf, globalGain, unit);
        }
        granule.preflag = preflag;
        for (var pass = 0; pass <= refinements; pass++) {
            var changed = false;
            for (var b = 0; b < count; b++) {
                if (desired[b] == Integer.MIN_VALUE) {
                    zeroBand(b);
                    continue;
                }
                var gain = effectiveGain(granule, b);
                var noise = quantizeBand(b, gain);
                var index = layout.scalefactor[b];
                if (pass == refinements || index < 0) {
                    continue;
                }
                var limit = maxScalefactor(b);
                if (noise > target[b] * NOISE_HIGH && sf[index] < limit && gain - unit >= minimumGain[b]) {
                    sf[index]++;
                    changed = true;
                } else if (noise < target[b] * NOISE_LOW && sf[index] > 0) {
                    sf[index]--;
                    var coarser = quantizeBand(b, effectiveGain(granule, b));
                    if (coarser > target[b] * NOISE_HIGH) {
                        sf[index]++;
                        quantizeBand(b, effectiveGain(granule, b));
                    } else {
                        changed = true;
                    }
                }
            }
            if (!changed) {
                break;
            }
        }
        if (positions != null && !mpeg1) {
            keepBoundary(granule, false);
        }
        fillValues(granule);
        if (positions != null) {
            placePositions(granule);
        }
        granule.part2Length = scalefactorBits(granule, previous);
        huffman.code(granule, layout.widths, search);
        return granule.part23Length();
    }

    /**
     * Writes the quantized magnitudes and signs into the granule's values, in coding order.
     *
     * @param granule the coded granule
     */
    private void fillValues(Mp3CodedGranule granule) {
        var values = granule.values;
        var order = layout.order;
        for (var i = 0; i < 576; i++) {
            var line = order[i];
            var q = quantized[line];
            values[i] = negative[line] ? -q : q;
        }
    }

    /**
     * Makes the band just below the intensity stereo region of an MPEG-2 right channel non-zero
     * (in every window of a short block), so that the decoder's intensity bound falls exactly at
     * the region and no band needs an illegal position.
     *
     * <p>Decoders disagree on the MPEG-2 illegal position: ISO/IEC 13818-3 makes it the largest
     * value of the band's scalefactor length, FFmpeg any position from 16 up, and the old mpglib
     * (LAME's decoder) position 7. With the bound in place every band above it holds a legal
     * position of the same meaning in all of them. The band is quantized at the coarsest step that
     * keeps its largest line non-zero, lowering its scalefactor as far as needed, so the added
     * noise stays near the band's own (masked) energy; a band of exact zeros gets one value of the
     * finest step its scalefactor reaches.
     *
     * @param granule the coded granule
     * @param free whether no other band is coded, so that the global gain may be set for this band
     */
    private void keepBoundary(Mp3CodedGranule granule, boolean free) {
        var windows = layout.shortBlocks ? 3 : 1;
        var sf = granule.scalefactors;
        for (var w = 0; w < windows; w++) {
            var bound = -1;
            for (var c = 0; c < layout.count && bound < 0; c++) {
                if ((!layout.shortBlocks || layout.window[c] == w) && positions[c] >= 0) {
                    bound = c;
                }
            }
            var below = bound - (layout.shortBlocks ? 3 : 1);
            if (bound < 0 || below < 0 || bandNonZero(below)) {
                continue;
            }
            var target = maxPow34[below] > 0
                    ? (int) Math.floor(210 + 16.0 / 3 * log2(maxPow34[below] / 0.5946) - 1) : Integer.MIN_VALUE;
            if (free) {
                granule.globalGain = Math.clamp(target, 0, 255);
                free = false;
            }
            var index = layout.scalefactor[below];
            var limit = maxScalefactor(below);
            sf[index] = 0;
            while (sf[index] < limit && effectiveGain(granule, below) > target) {
                sf[index]++;
            }
            quantizeBand(below, effectiveGain(granule, below));
            if (!bandNonZero(below)) {
                var loudest = layout.start[below];
                for (var i = layout.start[below]; i < layout.end[below]; i++) {
                    if (magnitude[i] > magnitude[loudest]) {
                        loudest = i;
                    }
                }
                quantized[loudest] = 1;
            }
        }
    }

    /**
     * Returns whether a coding band holds a non-zero quantized value.
     *
     * @param band the coding band
     * @return {@code true} when one of its values is non-zero
     */
    private boolean bandNonZero(int band) {
        for (var i = layout.start[band]; i < layout.end[band]; i++) {
            if (quantized[i] != 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Writes the Huffman-coded spectrum of a granule this quantizer coded.
     *
     * @param granule the coded granule
     * @param out the destination
     */
    void writeSpectrum(Mp3CodedGranule granule, MsbBitWriter out) {
        huffman.write(granule, layout.widths, out);
    }

    /**
     * Returns the global gain that lets every active band reach its desired gain with
     * scalefactors of a given step, or the coarsest desired gain when that is reachable.
     *
     * @param scale the {@code scalefac_scale} value
     * @return the global gain
     */
    private int chooseGlobalGain(int scale) {
        var unit = scale == 0 ? 2 : 4;
        var coarsest = Integer.MIN_VALUE;
        var limit = Integer.MAX_VALUE;
        for (var b = 0; b < layout.count; b++) {
            if (desired[b] == Integer.MIN_VALUE) {
                continue;
            }
            coarsest = Math.max(coarsest, desired[b]);
            limit = Math.min(limit, desired[b] + maxRefinement(b, unit));
        }
        return Math.min(coarsest, limit);
    }

    /**
     * Returns the coarsest desired gain of the active bands.
     *
     * @return the gain
     */
    private int coarsestGain() {
        var coarsest = Integer.MIN_VALUE;
        for (var b = 0; b < layout.count; b++) {
            coarsest = Math.max(coarsest, desired[b]);
        }
        return coarsest;
    }

    /**
     * Returns how many quarter steps finer than the global gain a band can be quantized.
     *
     * @param band the coding band
     * @param unit the quarter steps of one scalefactor step
     * @return the largest refinement
     */
    private int maxRefinement(int band, int unit) {
        var subblock = layout.isShort(band) ? 8 * 7 : 0;
        if (layout.scalefactor[band] < 0) {
            return subblock;
        }
        return subblock + unit * maxScalefactor(band);
    }

    /**
     * Returns the largest scalefactor a coding band's scalefactor length allows.
     *
     * @param codingBand the coding band
     * @return the largest scalefactor
     */
    private int maxScalefactor(int codingBand) {
        var band = layout.band[codingBand];
        if (layout.isShort(codingBand)) {
            return band < 6 ? MAX_SF_LOW : MAX_SF_HIGH;
        }
        return band < 11 ? MAX_SF_LOW : MAX_SF_HIGH;
    }

    /**
     * Returns the quarter steps the subblock gain of a coding band's window lowers its quantizer
     * step by.
     *
     * @param granule the coded granule
     * @param band the coding band
     * @return the steps, zero for long bands
     */
    private int subblockSteps(Mp3CodedGranule granule, int band) {
        return layout.isShort(band) ? 8 * granule.subblockGain[layout.window[band]] : 0;
    }

    /**
     * Writes the intensity positions into the scalefactors above the last non-zero band of the
     * quantized granule, the bands a decoder reads as intensity stereo: per window for short blocks,
     * over the whole granule for long ones.
     *
     * @param granule the coded granule, whose scalefactors are set
     */
    private void placePositions(Mp3CodedGranule granule) {
        var top = this.top;
        Arrays.fill(top, -1);
        for (var b = 0; b < layout.count; b++) {
            for (var i = layout.start[b]; i < layout.end[b]; i++) {
                if (quantized[i] != 0) {
                    top[layout.shortBlocks ? layout.window[b] : 0] = b;
                    break;
                }
            }
        }
        var sf = granule.scalefactors;
        Arrays.fill(aboveTop, false);
        for (var b = 0; b < layout.count; b++) {
            var index = layout.scalefactor[b];
            if (index >= 0 && b > top[layout.shortBlocks ? layout.window[b] : 0]) {
                sf[index] = positions[b];
                aboveTop[index] = true;
            }
        }
    }

    /**
     * Decides whether the preemphasis of the high long bands pays and, when it does, subtracts
     * it from their scalefactors.
     *
     * @param sf the scalefactors
     * @param globalGain the global gain
     * @param unit the quarter steps of one scalefactor step
     * @return whether {@code preflag} is set
     */
    private boolean usePreemphasis(int[] sf, int globalGain, int unit) {
        var pretab = Mp3EncoderTables.PRETAB;
        for (var b = 11; b < 21; b++) {
            if (desired[b] == Integer.MIN_VALUE) {
                continue;
            }
            var refine = Math.round((float) (globalGain - desired[b]) / unit);
            if (refine < pretab[b]) {
                return false;
            }
        }
        for (var b = 11; b < 21; b++) {
            if (desired[b] == Integer.MIN_VALUE) {
                sf[b] = 0;
                continue;
            }
            var refine = Math.round((float) (globalGain - desired[b]) / unit);
            sf[b] = Math.clamp(refine - pretab[b], 0, MAX_SF_HIGH);
        }
        return true;
    }

    /**
     * Returns the effective gain of a band under the granule's current scalefactors.
     *
     * @param granule the coded granule
     * @param band the coding band
     * @return the gain in quarter steps
     */
    private int effectiveGain(Mp3CodedGranule granule, int band) {
        var unit = granule.scalefacScale == 0 ? 2 : 4;
        var gain = granule.globalGain - subblockSteps(granule, band);
        var index = layout.scalefactor[band];
        if (index >= 0) {
            var sf = granule.scalefactors[index];
            if (granule.preflag) {
                sf += Mp3EncoderTables.PRETAB[layout.band[band]];
            }
            gain -= unit * sf;
        }
        return gain;
    }

    /**
     * Quantizes one band at a gain and returns its noise energy.
     *
     * @param band the coding band
     * @param gain the effective gain
     * @return the energy of the quantization error
     */
    private float quantizeBand(int band, int gain) {
        var start = layout.start[band];
        var end = layout.end[band];
        gain = Math.max(gain, minimumGain[band]);
        var index = Math.clamp(gain + OFFSET, 0, 511);
        var max = kernel.quantize(pow34, start, end, SCALES[index], quantized);
        if (max > Mp3EncoderTables.MAX_QUANTIZED) {
            for (var i = start; i < end; i++) {
                quantized[i] = Math.min(quantized[i], Mp3EncoderTables.MAX_QUANTIZED);
            }
        }
        var step = STEPS[index];
        var pow43 = Mp3EncoderTables.POW43;
        var noise = 0.0f;
        for (var i = start; i < end; i++) {
            var error = magnitude[i] - pow43[quantized[i]] * step;
            noise += error * error;
        }
        return noise;
    }

    /**
     * Sets a band's quantized values to zero.
     *
     * @param band the coding band
     */
    private void zeroBand(int band) {
        Arrays.fill(quantized, layout.start[band], layout.end[band], 0);
    }

    /**
     * Chooses the {@code scalefac_compress} value (and, for the second MPEG-1 granule, the
     * scalefactor sharing) of a granule and returns the scalefactor bits.
     *
     * @param granule the granule, whose scalefactors are set
     * @param previous the first granule of the frame for MPEG-1 sharing, or {@code null}
     * @return {@code part2_length}
     */
    private int scalefactorBits(Mp3CodedGranule granule, Mp3CodedGranule previous) {
        var sf = granule.scalefactors;
        if (mpeg1) {
            if (granule.blockType == Mp3CodedGranule.SHORT) {
                var entries = granule.mixed ? 35 : 36;
                var first = granule.mixed ? 17 : 18;
                var max1 = 0;
                var max2 = 0;
                for (var i = 0; i < first; i++) {
                    max1 = Math.max(max1, mpeg1Value(sf[i]));
                }
                for (var i = first; i < entries; i++) {
                    max2 = Math.max(max2, mpeg1Value(sf[i]));
                }
                var best = bestCompress(max1, max2);
                granule.scalefacCompress = best;
                return first * Mp3EncoderTables.SLEN1[best] + (entries - first) * Mp3EncoderTables.SLEN2[best];
            }
            var shared = previous != null && previous.blockType != Mp3CodedGranule.SHORT;
            var groups = Mp3EncoderTables.SCFSI_BANDS;
            var max1 = 0;
            var max2 = 0;
            for (var g = 0; g < 4; g++) {
                var same = shared;
                for (var b = groups[g]; b < groups[g + 1] && same; b++) {
                    same = sf[b] == previous.scalefactors[b];
                }
                granule.scfsi[g] = same;
                if (same) {
                    continue;
                }
                for (var b = groups[g]; b < groups[g + 1]; b++) {
                    if (b < 11) {
                        max1 = Math.max(max1, mpeg1Value(sf[b]));
                    } else {
                        max2 = Math.max(max2, mpeg1Value(sf[b]));
                    }
                }
            }
            var best = bestCompress(max1, max2);
            granule.scalefacCompress = best;
            var bits = 0;
            for (var g = 0; g < 4; g++) {
                if (!granule.scfsi[g]) {
                    var slen = g < 2 ? Mp3EncoderTables.SLEN1[best] : Mp3EncoderTables.SLEN2[best];
                    bits += (groups[g + 1] - groups[g]) * slen;
                }
            }
            return bits;
        }
        return granule.intensity ? lsfIntensityBits(granule) : lsfScalefactorBits(granule);
    }

    /**
     * Returns the value an MPEG-1 scalefactor is written as: the scalefactor, or 7 for an illegal
     * intensity position.
     *
     * @param scalefactor the scalefactor or {@link Mp3CodedGranule#ILLEGAL_POSITION}
     * @return the coded value
     */
    static int mpeg1Value(int scalefactor) {
        return scalefactor == Mp3CodedGranule.ILLEGAL_POSITION ? 7 : scalefactor;
    }

    /**
     * Returns the MPEG-1 {@code scalefac_compress} value with the fewest bits whose lengths hold
     * two maxima.
     *
     * @param max1 the largest scalefactor coded with {@code slen1}
     * @param max2 the largest scalefactor coded with {@code slen2}
     * @return the value, from 0 to 15
     */
    private static int bestCompress(int max1, int max2) {
        var best = 15;
        var bestBits = Integer.MAX_VALUE;
        for (var c = 0; c < 16; c++) {
            var s1 = Mp3EncoderTables.SLEN1[c];
            var s2 = Mp3EncoderTables.SLEN2[c];
            if (max1 >= 1 << s1 || max2 >= 1 << s2) {
                continue;
            }
            var bits = 11 * s1 + 10 * s2;
            if (bits < bestBits) {
                bestBits = bits;
                best = c;
            }
        }
        return best;
    }

    /**
     * Chooses the MPEG-2 {@code scalefac_compress} value of a granule, switching to the
     * preemphasis table when it holds the scalefactors, and returns the scalefactor bits.
     *
     * @param granule the coded granule
     * @return {@code part2_length}
     */
    private int lsfScalefactorBits(Mp3CodedGranule granule) {
        var sf = granule.scalefactors;
        var kind = kind(granule);
        var entries = entries(kind);
        var bestBits = Integer.MAX_VALUE;
        var bestCompress = 0;
        for (var table = 0; table < 2; table++) {
            var partitions = Mp3EncoderTables.LSF_PARTITIONS[table][kind];
            var slen = new int[4];
            var position = 0;
            for (var p = 0; p < 4; p++) {
                var max = 0;
                for (var k = 0; k < partitions[p]; k++, position++) {
                    max = Math.max(max, sf[position]);
                }
                slen[p] = 32 - Integer.numberOfLeadingZeros(max);
            }
            var limits = table == 0 ? new int[]{4, 4, 3, 3} : new int[]{4, 4, 3, 0};
            var fits = true;
            for (var p = 0; p < 4; p++) {
                fits &= slen[p] <= limits[p];
            }
            if (!fits || position < entries) {
                continue;
            }
            var bits = 0;
            for (var p = 0; p < 4; p++) {
                bits += partitions[p] * slen[p];
            }
            if (bits < bestBits) {
                bestBits = bits;
                bestCompress = table == 0
                        ? ((slen[0] * 5 + slen[1]) << 4) + (slen[2] << 2) + slen[3]
                        : 400 + ((slen[0] * 5 + slen[1]) << 2) + slen[2];
            }
        }
        if (bestBits == Integer.MAX_VALUE) {
            for (var i = 0; i < entries; i++) {
                sf[i] = Math.min(sf[i], i < entries * 0.5 ? 15 : 7);
            }
            return lsfScalefactorBits(granule);
        }
        granule.scalefacCompress = bestCompress;
        return bestBits;
    }

    /**
     * Chooses the MPEG-2 intensity stereo {@code scalefac_compress} value of the right channel of an
     * intensity stereo frame and returns the scalefactor bits.
     *
     * <p>Each partition takes the shortest length that holds its scalefactors, keeps the largest
     * value of that length free in the bands above the channel's last non-zero band (where the
     * decoder reads it as an illegal position) and holds the illegal positions; values from 500 up,
     * which some decoders read as {@code preflag}, are not used. The lowest bit holds
     * {@code intensity_scale}.
     *
     * @param granule the coded granule
     * @return {@code part2_length}
     */
    private int lsfIntensityBits(Mp3CodedGranule granule) {
        var sf = granule.scalefactors;
        var kind = kind(granule);
        var entries = entries(kind);
        var bestBits = Integer.MAX_VALUE;
        var bestCompress = 0;
        var slen = lengths;
        for (var table = 3; table < 6; table++) {
            var partitions = Mp3EncoderTables.LSF_PARTITIONS[table][kind];
            var moduli = Mp3EncoderTables.LSF_MODULI[table];
            var position = 0;
            var fits = true;
            var bits = 0;
            for (var p = 0; p < 4; p++) {
                var need = 0;
                for (var k = 0; k < partitions[p]; k++, position++) {
                    var value = sf[position];
                    var length = value == Mp3CodedGranule.ILLEGAL_POSITION ? 1
                            : 32 - Integer.numberOfLeadingZeros(aboveTop[position] ? value + 1 : value);
                    need = Math.max(need, length);
                }
                fits &= need < moduli[p];
                slen[p] = need;
                bits += partitions[p] * need;
            }
            if (!fits || position < entries) {
                continue;
            }
            var compress = Mp3EncoderTables.lsfCompress(table, slen) | intensityScale;
            if (compress < 500 && bits < bestBits) {
                bestBits = bits;
                bestCompress = compress;
            }
        }
        if (bestBits == Integer.MAX_VALUE) {
            throw new AssertionError("no intensity scalefactor table holds the scalefactors");
        }
        granule.scalefacCompress = bestCompress;
        return bestBits;
    }

    /**
     * Returns the block kind of a granule in {@link Mp3EncoderTables#LSF_PARTITIONS}.
     *
     * @param granule the coded granule
     * @return the kind
     */
    static int kind(Mp3CodedGranule granule) {
        if (granule.blockType != Mp3CodedGranule.SHORT) {
            return Mp3EncoderTables.LONG_KIND;
        }
        return granule.mixed ? Mp3EncoderTables.MIXED_KIND : Mp3EncoderTables.SHORT_KIND;
    }

    /**
     * Returns the number of MPEG-2 scalefactors of a block kind.
     *
     * @param kind the block kind of {@link Mp3EncoderTables}
     * @return 21, 36 or 33
     */
    private static int entries(int kind) {
        return switch (kind) {
            case Mp3EncoderTables.LONG_KIND -> 21;
            case Mp3EncoderTables.SHORT_KIND -> 36;
            default -> 33;
        };
    }

    /**
     * Returns the base-2 logarithm.
     *
     * @param value the value, positive
     * @return {@code log2(value)}
     */
    private static double log2(double value) {
        return StrictMath.log(value) * 1.4426950408889634;
    }
}

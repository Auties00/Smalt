package com.github.auties00.smalt.audio.mp3;

import com.github.auties00.smalt.internal.bits.MsbBitWriter;
import com.github.auties00.smalt.internal.header.Crc16;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;

/**
 * Encodes granules of input into MPEG audio Layer III frames.
 *
 * <p>The encoder runs the analysis filterbank one granule ahead of the transform so the attack
 * detector can see the next granule: a granule followed by an attack becomes a start block, a
 * granule with an attack becomes three short blocks, and the granule after the last short one a
 * stop block. With mixed blocks every short granule becomes a mixed block, and the filterbank runs
 * two granules ahead so that the windows of the two low subbands around a mixed block can follow
 * the block types on both sides of it (see {@link Mp3HybridTransform}). In joint stereo both
 * channels share their block types so that a frame can use mid/side stereo, which it does when the
 * perceptual entropy of the mid and side spectra under the common masking threshold is lower than
 * that of the left and right ones, counting only the bands below the intensity stereo region.
 *
 * <p>With intensity stereo, a joint stereo frame without mixed blocks codes the scalefactor bands
 * from a frequency that falls with the bitrate as intensity stereo: the left channel carries, per
 * band, the least-squares fit {@code x} of {@code L = kl x} and {@code R = kr x} for the position
 * whose gains {@code kl}, {@code kr} best match the band's left/right energy ratio, scaled to keep
 * the band's energy, and the right channel carries zeros and the positions. Every scalefactor of
 * the right channel above its last non-zero band holds a position: in MPEG-1 an illegal one (7)
 * for the bands below the intensity region; in MPEG-2, whose illegal position decoders read
 * differently, the band just below the region is kept non-zero instead (see
 * {@link Mp3Quantizer#intensity}), so that every band above the decoder's intensity bound is an
 * intensity band. The band without a scalefactor at the top takes the position of the band below
 * it, as every decoder reads it.
 *
 * <p>Rate control searches one noise offset for every granule and channel of a frame (see
 * {@link Mp3Quantizer#quantize}): in constant bitrate mode the smallest offset whose bits fit the
 * frame's budget, which draws on the bit reservoir when the frame needs more than its own slots
 * and refills it otherwise; in variable bitrate mode the offset of the quality setting, after
 * which the frame takes the lowest bitrate that holds it. Average bitrate mode is variable
 * bitrate mode whose offset follows the distance between the bitrate so far and the target.
 *
 * <p>Main data is laid out with the bit reservoir of ISO/IEC 11172-3 2.4.3.1: a frame's main data
 * starts up to {@code main_data_begin} bytes before its own slots, in the unused tail of earlier
 * frames. A frame is complete, and handed out, once no later frame can still write into it.
 *
 * <p>An instance is not thread-safe.
 */
final class Mp3FrameEncoder {
    /**
     * Receives the complete frames.
     */
    interface FrameSink {
        /**
         * Accepts one frame.
         *
         * @param frame the frame bytes, header included
         */
        void frame(byte[] frame);
    }

    /**
     * The noise offset of each variable bitrate quality, in decibels, chosen so that 44.1 kHz
     * stereo music lands near the customary bitrates of the MP3 quality scale (about 245 kbit/s
     * at quality 0, 190 at 2, 150 at 4, 105 at 6 and 65 at 9).
     */
    private static final float[] VBR_LAMBDA = {-12, -10, -8, -6.5f, -5, -3.5f, -2, 0, 2, 4.5f};

    /**
     * The time constant of the recent bitrate that steers average bitrate mode after a retarget, in seconds.
     */
    private static final double RECENT_SECONDS = 0.25;

    /**
     * The change of the noise offset, in decibels, per frame and unit of relative deviation of the recent bitrate
     * from the target.
     */
    private static final double RECENT_GAIN = 1.0;

    /**
     * The intensity stereo start frequency by bitrate per channel: pairs of kilobits per second and
     * hertz, interpolated linearly.
     */
    private static final int[] INTENSITY_FREQUENCY = {24, 4000, 32, 6000, 48, 8000, 64, 11000, 80, 13000, 96, 14000};

    /**
     * The bitrate per channel, in kilobits per second, that each variable bitrate quality stands for
     * when it picks the intensity stereo start frequency.
     */
    private static final int[] QUALITY_BITRATE = {122, 108, 95, 85, 75, 63, 52, 45, 38, 32};

    /**
     * The largest MPEG-2 intensity position the encoder writes.
     */
    private static final int MAX_LSF_POSITION = 14;

    /**
     * The noise offset range searched by constant bitrate rate control, in half decibels.
     */
    private static final int LAMBDA_MIN = -80;

    /**
     * The largest noise offset searched, in half decibels.
     */
    private static final int LAMBDA_MAX = 160;

    /**
     * The largest {@code part2_3_length} of one granule and channel.
     */
    private static final int MAX_GRANULE_BITS = 4095;

    /**
     * The fraction of the reservoir a frame of long blocks may draw.
     */
    private static final float RESERVOIR_DRAW_LONG = 0.6f;

    /**
     * The fraction of the reservoir a frame with short blocks may draw.
     */
    private static final float RESERVOIR_DRAW_SHORT = 1.0f;

    /**
     * The validated configuration.
     */
    private Mp3EncoderOptions options;

    /**
     * The index of the sampling rate in {@link Mp3EncoderTables#SAMPLE_RATES}.
     */
    private final int rateIndex;

    /**
     * The MPEG version: 0 for MPEG-1, 1 for MPEG-2, 2 for MPEG-2.5.
     */
    private final int version;

    /**
     * Whether the stream is MPEG-1.
     */
    private final boolean mpeg1;

    /**
     * The number of granules per frame.
     */
    private final int granules;

    /**
     * The number of channels.
     */
    private final int channels;

    /**
     * The header channel mode.
     */
    private final int mode;

    /**
     * Whether the frame header carries a CRC.
     */
    private final boolean crc;

    /**
     * The largest {@code main_data_begin}, zero when the reservoir is disabled.
     */
    private final int maxReservoir;

    /**
     * The side information size in bytes.
     */
    private final int sideInfoBytes;

    /**
     * The long-block band layout.
     */
    private final Mp3BandLayout longLayout;

    /**
     * The short-block band layout.
     */
    private final Mp3BandLayout shortLayout;

    /**
     * The analysis filterbank of each channel.
     */
    private final Mp3AnalysisFilterbank[] filterbanks;

    /**
     * The attack detector of each channel.
     */
    private final Mp3AttackDetector[] detectors;

    /**
     * The psychoacoustic model of each channel.
     */
    private final Mp3Psychoacoustics[] models;

    /**
     * The hybrid transform.
     */
    private final Mp3HybridTransform transform;

    /**
     * The quantizer of each granule and channel of a frame, indexed {@code granule * 2 + channel}.
     */
    private final Mp3Quantizer[] quantizers;

    /**
     * The coding of each granule and channel of a frame.
     */
    private final Mp3CodedGranule[] coded;

    /**
     * The subband samples of the previous, current and next granule of each channel.
     */
    private final float[][][] subbands;

    /**
     * The attack masks of {@link Mp3AttackDetector#detect} of the previous, current and next
     * granule of each channel.
     */
    private final int[][] attacks;

    /**
     * The block type of the last transformed granule of each channel.
     */
    private final int[] lastBlockType;

    /**
     * The transform lines of each granule and channel of a frame.
     */
    private final float[][] lines;

    /**
     * The band energies of each granule and channel of a frame.
     */
    private final float[][] energies;

    /**
     * The masking thresholds of each granule and channel of a frame.
     */
    private final float[][] thresholds;

    /**
     * The lowpass gain of each long-block line.
     */
    private final float[] lowpassLong = new float[576];

    /**
     * The lowpass gain of each short-block line.
     */
    private final float[] lowpassShort = new float[192];

    /**
     * The mixed-block band layout, or {@code null} without mixed blocks.
     */
    private final Mp3BandLayout mixedLayout;

    /**
     * The number of granules the block switching looks ahead: 2 with mixed blocks, 1 otherwise.
     */
    private final int lookahead;

    /**
     * Whether each granule and channel of the frame is a mixed block.
     */
    private final boolean[] mixedGranule = new boolean[4];

    /**
     * The short spectra of the mixed granule being analysed.
     */
    private final float[] mixedShortLines = new float[576];

    /**
     * The short-layout band energies of the mixed granule being analysed.
     */
    private final float[] shortEnergies = new float[39];

    /**
     * The short-layout masking thresholds of the mixed granule being analysed.
     */
    private final float[] shortThresholds = new float[39];

    /**
     * Whether the coded frame searches its Huffman region split.
     */
    private final boolean finalSearch;

    /**
     * Whether every trial coding of rate control searches its Huffman region split.
     */
    private final boolean trialSearch;

    /**
     * The step of the noise offset searched by rate control, in half decibels.
     */
    private final int lambdaStep;

    /**
     * The first scalefactor band of the intensity stereo region of each granule of the frame.
     */
    private final int[] intensityBand = new int[2];

    /**
     * The intensity stereo positions of each coding band of the frame's right channels, indexed
     * like {@link #coded}.
     */
    private final int[][] positions = new int[4][39];

    /**
     * The MPEG-2 {@code intensity_scale} of the frame.
     */
    private int intensityScale;

    /**
     * The intensity stereo lines of the left channel of each granule of the frame.
     */
    private final float[][] intensityLines = new float[2][576];

    /**
     * The energy of each intensity stereo band of each granule of the frame.
     */
    private final float[][] intensityEnergy = new float[2][39];

    /**
     * The masking threshold of each intensity stereo band of each granule of the frame.
     */
    private final float[][] intensityThreshold = new float[2][39];

    /**
     * The MPEG-2 scalefactor lengths of the scalefactors being written.
     */
    private final int[] lengths = new int[4];

    /**
     * The number of granules pushed so far.
     */
    private long pushed;

    /**
     * The number of granules of the frame being assembled that are transformed.
     */
    private int frameGranules;

    /**
     * The fractional frame size accumulator of constant bitrate padding.
     */
    private int paddingRemainder;

    /**
     * The noise offset of average bitrate mode, in decibels.
     */
    private float averageLambda;

    /**
     * The noise offset of the last constant bitrate search, where the next search starts.
     */
    private float lastLambda;

    /**
     * The bits written so far, for average bitrate mode.
     */
    private long bitsWritten;

    /**
     * The frames written so far, for average bitrate mode.
     */
    private long framesWritten;

    /**
     * The recent bitrate of average bitrate mode after a retarget, in bits per second, or a negative value while
     * the stream keeps its first target and is steered by its whole average.
     */
    private double recentBitrate = -1;

    /**
     * The frames assembled so far, handed out or pending.
     */
    private long assembled;

    /**
     * The frames whose slots may still receive main data, oldest first.
     */
    private final ArrayDeque<PendingFrame> pending = new ArrayDeque<>();

    /**
     * The position, in the concatenated slot space of all frames, where the next frame's slots
     * begin.
     */
    private long slotEnd;

    /**
     * The position, in the slot space, where the main data written so far ends.
     */
    private long dataEnd;

    /**
     * The main data of the frame being written.
     */
    private final MsbBitWriter mainData = new MsbBitWriter(4096);

    /**
     * The side information of the frame being written.
     */
    private final MsbBitWriter sideInfo = new MsbBitWriter(64);

    /**
     * Receives the complete frames.
     */
    private final FrameSink sink;

    /**
     * A frame whose slots may still receive main data of later frames.
     *
     * @param bytes the whole frame
     * @param slotStart the slot-space position of its first slot
     * @param slotCount the number of slots
     * @param offset the index in {@code bytes} of its first slot
     */
    private record PendingFrame(byte[] bytes, long slotStart, int slotCount, int offset) {
    }

    /**
     * Creates a frame encoder.
     *
     * @param options the configuration
     * @param kernel the DSP kernel
     * @param sink receives the complete frames
     */
    Mp3FrameEncoder(Mp3EncoderOptions options, Mp3EncoderKernel kernel, FrameSink sink) {
        this.options = options;
        this.sink = sink;
        this.rateIndex = Mp3EncoderTables.sampleRateIndex(options.sampleRate());
        this.version = rateIndex / 3;
        this.mpeg1 = version == 0;
        this.granules = mpeg1 ? 2 : 1;
        this.channels = options.layout().channels();
        this.mode = channels == 1 ? 3 : switch (options.stereoMode()) {
            case STEREO -> 0;
            case JOINT_STEREO -> 1;
            case DUAL_CHANNEL -> 2;
        };
        this.crc = options.crc();
        this.maxReservoir = options.bitReservoir() ? (mpeg1 ? 511 : 255) : 0;
        this.sideInfoBytes = Mp3EncoderTables.sideInfoBytes(mpeg1, channels);
        this.longLayout = new Mp3BandLayout(rateIndex, false);
        this.shortLayout = new Mp3BandLayout(rateIndex, true);
        this.mixedLayout = options.mixedBlocks() ? new Mp3BandLayout(rateIndex, Mp3EncoderTables.MIXED_KIND) : null;
        this.lookahead = mixedLayout != null ? 2 : 1;
        var complexity = options.complexity();
        this.finalSearch = complexity >= 7;
        this.trialSearch = complexity >= 8;
        this.lambdaStep = complexity <= 1 ? 2 : 1;
        var refinements = complexity <= 1 ? 0 : complexity <= 3 ? 1 : complexity <= 7 ? 2 : complexity - 5;
        this.filterbanks = new Mp3AnalysisFilterbank[channels];
        this.detectors = new Mp3AttackDetector[channels];
        this.models = new Mp3Psychoacoustics[channels];
        this.subbands = new float[channels][lookahead + 2][576];
        this.attacks = new int[channels][lookahead + 2];
        this.lastBlockType = new int[channels];
        for (var ch = 0; ch < channels; ch++) {
            filterbanks[ch] = new Mp3AnalysisFilterbank(kernel);
            detectors[ch] = new Mp3AttackDetector(options.sampleRate());
            models[ch] = new Mp3Psychoacoustics(rateIndex, longLayout, shortLayout, 0);
        }
        this.transform = new Mp3HybridTransform(kernel);
        this.quantizers = new Mp3Quantizer[4];
        this.coded = new Mp3CodedGranule[4];
        this.lines = new float[4][576];
        this.energies = new float[4][39];
        this.thresholds = new float[4][39];
        for (var i = 0; i < 4; i++) {
            quantizers[i] = new Mp3Quantizer(kernel, mpeg1, refinements);
            coded[i] = new Mp3CodedGranule();
        }
        var cutoff = options.effectiveBandwidth();
        var rate = options.sampleRate();
        fillLowpass(lowpassLong, rate / 1152.0, cutoff);
        fillLowpass(lowpassShort, rate / 384.0, cutoff);
        this.averageLambda = options.bitrateMode() == Mp3BitrateMode.ABR ? 0 : vbrLambda(options.vbrQuality());
    }

    /**
     * Changes the bitrate of the frames coded from now on: takes the options' bitrate and bandwidth, and from now
     * on steers average bitrate mode by its recent bitrate, starting from the new target.
     *
     * @param retargeted the options, differing from the current ones only in their bitrate
     */
    void retarget(Mp3EncoderOptions retargeted) {
        this.options = retargeted;
        var cutoff = retargeted.effectiveBandwidth();
        var rate = retargeted.sampleRate();
        fillLowpass(lowpassLong, rate / 1152.0, cutoff);
        fillLowpass(lowpassShort, rate / 384.0, cutoff);
        recentBitrate = retargeted.bitrate();
    }

    /**
     * Fills the gains of a frequency-domain lowpass with a raised-cosine transition ending at the
     * cutoff.
     *
     * @param gains receives the gain of each line
     * @param lineWidth the width of one line in hertz
     * @param cutoff the cutoff in hertz
     */
    private static void fillLowpass(float[] gains, double lineWidth, double cutoff) {
        var transition = Math.max(cutoff * 0.05, 2 * lineWidth);
        for (var i = 0; i < gains.length; i++) {
            var f = (i + 0.5) * lineWidth;
            if (f <= cutoff - transition) {
                gains[i] = 1;
            } else if (f >= cutoff) {
                gains[i] = 0;
            } else {
                var x = (f - (cutoff - transition)) / transition;
                var c = StrictMath.cos(x * Math.PI / 2);
                gains[i] = (float) (c * c);
            }
        }
    }

    /**
     * Returns the noise offset of a variable bitrate quality.
     *
     * @param quality the quality, from 0 (best) to 9, interpolated linearly between integers
     * @return the offset in decibels
     */
    static float vbrLambda(double quality) {
        var low = (int) quality;
        var high = Math.min(low + 1, VBR_LAMBDA.length - 1);
        return (float) (VBR_LAMBDA[low] + (quality - low) * (VBR_LAMBDA[high] - VBR_LAMBDA[low]));
    }

    /**
     * Returns the number of samples per channel of one frame.
     *
     * @return 1152 for MPEG-1, 576 otherwise
     */
    int frameSize() {
        return granules * 576;
    }

    /**
     * Encodes one granule of input, emitting a frame when one completes.
     *
     * @param planes the input planes, one per channel
     * @param offset the index of the granule's first sample in each plane
     */
    void push(float[][] planes, int offset) {
        var last = lookahead + 1;
        for (var ch = 0; ch < channels; ch++) {
            var bands = subbands[ch];
            var oldest = bands[0];
            System.arraycopy(bands, 1, bands, 0, last);
            bands[last] = oldest;
            filterbanks[ch].process(planes[ch], offset, oldest);
            System.arraycopy(attacks[ch], 1, attacks[ch], 0, last);
            attacks[ch][last] = detectors[ch].detect(oldest);
        }
        pushed++;
        if (pushed < 1 + lookahead) {
            return;
        }
        transformGranule(frameGranules);
        frameGranules++;
        if (frameGranules == granules) {
            encodeFrame();
            frameGranules = 0;
        }
    }

    /**
     * Returns the number of frames assembled so far, handed out or still pending.
     *
     * @return the count
     */
    long writtenFrames() {
        return assembled;
    }

    /**
     * Returns whether the frame being assembled has no transformed granule.
     *
     * @return {@code true} at a frame boundary
     */
    boolean atFrameBoundary() {
        return frameGranules == 0;
    }

    /**
     * Decides the block type of the current granule of every channel, transforms it and runs the
     * psychoacoustic model.
     *
     * @param granule the index of the granule within its frame
     */
    private void transformGranule(int granule) {
        var shared = channels == 2 && mode == 1;
        var currentAttack = false;
        var nextAttack = false;
        var laterAttack = false;
        for (var ch = 0; ch < channels; ch++) {
            currentAttack |= wantsShort(ch, 1);
            nextAttack |= wantsShort(ch, 2);
            laterAttack |= lookahead > 1 && wantsShort(ch, 3);
        }
        for (var ch = 0; ch < channels; ch++) {
            var current = shared ? currentAttack : wantsShort(ch, 1);
            var next = shared ? nextAttack : wantsShort(ch, 2);
            var previous = lastBlockType[ch];
            var afterShort = previous == Mp3CodedGranule.SHORT || previous == Mp3CodedGranule.START;
            int type;
            if (afterShort) {
                type = current || next ? Mp3CodedGranule.SHORT : Mp3CodedGranule.STOP;
            } else {
                type = next || current ? Mp3CodedGranule.START : Mp3CodedGranule.LONG;
            }
            lastBlockType[ch] = type;
            var index = granule * 2 + ch;
            var out = lines[index];
            coded[index].blockType = type;
            if (mixedLayout != null) {
                var later = shared ? laterAttack : wantsShort(ch, 3);
                var nextShort = (type == Mp3CodedGranule.SHORT || type == Mp3CodedGranule.START) && (next || later);
                transformMixedMode(ch, index, type, previous, nextShort);
                continue;
            }
            transform.transform(subbands[ch][0], subbands[ch][1], type, out);
            if (type == Mp3CodedGranule.SHORT) {
                for (var w = 0; w < 3; w++) {
                    for (var f = 0; f < 192; f++) {
                        out[192 * w + f] *= lowpassShort[f];
                    }
                }
                models[ch].analyzeShort(out, energies[index], thresholds[index]);
            } else {
                for (var i = 0; i < 576; i++) {
                    out[i] *= lowpassLong[i];
                }
                models[ch].analyzeLong(out, energies[index], thresholds[index]);
            }
        }
    }

    /**
     * Transforms and analyses the current granule of a channel when short granules are mixed
     * blocks: a short granule becomes a mixed block, and a start block before one or a stop block
     * after one analyses its two low subbands with the window that makes the decoder's overlap with
     * the mixed block exact.
     *
     * @param ch the channel
     * @param index the index of the granule and channel in the frame
     * @param type the block type
     * @param previous the block type of the channel's previous granule
     * @param nextShort whether the next granule is a short (mixed) block
     */
    private void transformMixedMode(int ch, int index, int type, int previous, boolean nextShort) {
        var out = lines[index];
        mixedGranule[index] = type == Mp3CodedGranule.SHORT;
        if (type != Mp3CodedGranule.SHORT) {
            float[] low = null;
            if (type == Mp3CodedGranule.START && nextShort) {
                low = Mp3HybridTransform.START_BEFORE_MIXED;
            } else if (type == Mp3CodedGranule.STOP && previous == Mp3CodedGranule.SHORT) {
                low = Mp3HybridTransform.STOP_AFTER_MIXED;
            }
            transform.transform(subbands[ch][0], subbands[ch][1], type, low, out);
            for (var i = 0; i < 576; i++) {
                out[i] *= lowpassLong[i];
            }
            models[ch].analyzeLong(out, energies[index], thresholds[index]);
            return;
        }
        var window = Mp3HybridTransform.mixedWindow(previous == Mp3CodedGranule.START, !nextShort);
        var shortLines = mixedShortLines;
        transform.transformMixed(subbands[ch][0], subbands[ch][1], window, shortLines, out);
        for (var w = 0; w < 3; w++) {
            for (var f = 0; f < 192; f++) {
                shortLines[192 * w + f] *= lowpassShort[f];
            }
            for (var f = 12; f < 192; f++) {
                out[Mp3BandLayout.MIXED_LONG_LINES + 180 * w + f - 12] *= lowpassShort[f];
            }
        }
        for (var i = 0; i < Mp3BandLayout.MIXED_LONG_LINES; i++) {
            out[i] *= lowpassLong[i];
        }
        models[ch].analyzeShort(shortLines, shortEnergies, shortThresholds);
        analyzeMixed(out, energies[index], thresholds[index]);
    }

    /**
     * Derives the band energies and thresholds of a mixed granule from the short-block analysis of
     * its whole spectrum: the short bands keep theirs, and each long band takes its measured energy
     * and, as its threshold, the smallest over the three windows of the short thresholds covering
     * its frequencies (a long band's noise spreads over the whole granule, and a third of it falls
     * in each window, where the short lines carry three times the long lines' energy per line).
     *
     * @param out the mixed block's lines
     * @param energy receives the energy of each coding band of the mixed layout
     * @param threshold receives the threshold of each coding band of the mixed layout
     */
    private void analyzeMixed(float[] out, float[] energy, float[] threshold) {
        var layout = mixedLayout;
        for (var c = 0; c < layout.count; c++) {
            if (layout.window[c] >= 0) {
                var source = 3 * layout.band[c] + layout.window[c];
                energy[c] = shortEnergies[source];
                threshold[c] = shortThresholds[source];
                continue;
            }
            var sum = 0.0f;
            for (var i = layout.start[c]; i < layout.end[c]; i++) {
                sum += out[i] * out[i];
            }
            energy[c] = sum;
            var low = layout.start[c] / 3.0f;
            var high = layout.end[c] / 3.0f;
            var smallest = Float.MAX_VALUE;
            for (var w = 0; w < 3; w++) {
                var covered = 0.0f;
                for (var b = 0; b < 13; b++) {
                    var source = 3 * b + w;
                    var from = shortLayout.start[source] - 192 * w;
                    var to = shortLayout.end[source] - 192 * w;
                    var overlap = Math.min(high, to) - Math.max(low, from);
                    if (overlap > 0) {
                        covered += shortThresholds[source] * overlap / (to - from);
                    }
                }
                smallest = Math.min(smallest, covered);
            }
            threshold[c] = smallest;
        }
    }

    /**
     * Returns whether a granule of a channel calls for short blocks: it holds an attack, or the
     * granule before it holds one in its last third, where the window of the following granule
     * would still cover it.
     *
     * @param channel the channel index
     * @param granule {@code 1} for the current granule, {@code 2} for the next one, {@code 3} for
     * the one after (with mixed blocks)
     * @return {@code true} for short blocks
     */
    private boolean wantsShort(int channel, int granule) {
        return attacks[channel][granule] != 0 || (attacks[channel][granule - 1] & 0b110000) != 0;
    }

    /**
     * Codes and writes the assembled frame.
     */
    private void encodeFrame() {
        var intensity = chooseIntensity();
        var midSide = channels == 2 && mode == 1 && chooseMidSide(intensity);
        if (intensity) {
            prepareIntensity();
        }
        if (midSide) {
            toMidSide();
        }
        if (intensity) {
            applyIntensity();
        }
        for (var gr = 0; gr < granules; gr++) {
            for (var ch = 0; ch < channels; ch++) {
                var index = gr * 2 + ch;
                quantizers[index].prepare(lines[index], coded[index].blockType, layout(index), energies[index], thresholds[index]);
                quantizers[index].intensity(intensity && ch == 1 ? positions[index] : null, intensityScale);
            }
        }
        var reservoirBytes = Math.min(maxReservoir, (int) Math.min(Integer.MAX_VALUE, slotEnd - dataEnd));
        var reservoirBits = 8 * reservoirBytes;
        int bitrateIndex;
        int padding;
        float lambda;
        if (options.bitrateMode() == Mp3BitrateMode.CBR) {
            bitrateIndex = options.freeFormat() ? 0 : cbrIndex();
            padding = nextPadding(bitrateIndex);
            var slots = frameBytes(bitrateIndex, padding) - 4 - (crc ? 2 : 0) - sideInfoBytes;
            var own = 8 * slots;
            var demand = codeAll(0, false);
            var hasShort = false;
            for (var i = 0; i < granules * 2; i++) {
                hasShort |= i % 2 < channels && coded[i].blockType == Mp3CodedGranule.SHORT;
            }
            var budget = demand <= own ? demand
                    : Math.min(demand, own + (int) ((hasShort ? RESERVOIR_DRAW_SHORT : RESERVOIR_DRAW_LONG) * reservoirBits));
            budget = Math.max(budget, own + reservoirBits - 8 * maxReservoir);
            budget = Math.min(budget, own + reservoirBits);
            lambda = search(budget);
        } else {
            lambda = options.bitrateMode() == Mp3BitrateMode.ABR ? averageLambda : vbrLambda(options.vbrQuality());
            var bits = codeAll(lambda, false);
            var maxIndex = 14;
            var maxBits = 8 * (frameBytes(maxIndex, 0) - 4 - (crc ? 2 : 0) - sideInfoBytes) + reservoirBits;
            if (bits > maxBits || bits == Integer.MAX_VALUE) {
                lambda = search(maxBits);
                bits = codeAll(lambda, false);
            }
            bitrateIndex = maxIndex;
            for (var index = 1; index <= maxIndex; index++) {
                var own = 8 * (frameBytes(index, 0) - 4 - (crc ? 2 : 0) - sideInfoBytes);
                if (own + reservoirBits >= bits) {
                    bitrateIndex = index;
                    break;
                }
            }
            padding = 0;
        }
        var total = codeAll(lambda, true);
        var slots = frameBytes(bitrateIndex, padding) - 4 - (crc ? 2 : 0) - sideInfoBytes;
        if (total > 8 * slots + reservoirBits) {
            throw new AssertionError("frame overflow: " + total + " > " + (8 * slots + reservoirBits));
        }
        writeFrame(bitrateIndex, padding, (midSide ? 2 : 0) | (intensity ? 1 : 0), reservoirBytes, slots);
        if (options.bitrateMode() == Mp3BitrateMode.ABR) {
            updateAverageLambda(bitrateIndex, padding);
        }
    }

    /**
     * Returns the bitrate index of constant bitrate mode.
     *
     * @return the index
     */
    private int cbrIndex() {
        var table = Mp3EncoderTables.BITRATES[mpeg1 ? 0 : 1];
        for (var i = 1; i < table.length; i++) {
            if (table[i] == options.bitrate() / 1000) {
                return i;
            }
        }
        throw new AssertionError("invalid bitrate " + options.bitrate());
    }

    /**
     * Returns whether the next constant bitrate frame needs the padding slot that keeps the
     * average frame size exact.
     *
     * @param bitrateIndex the bitrate index
     * @return {@code 1} to pad, {@code 0} otherwise
     */
    private int nextPadding(int bitrateIndex) {
        var numerator = (mpeg1 ? 144L : 72L) * bitsPerSecond(bitrateIndex);
        var rate = options.sampleRate();
        paddingRemainder += (int) (numerator % rate);
        if (paddingRemainder >= rate) {
            paddingRemainder -= rate;
            return 1;
        }
        return 0;
    }

    /**
     * Returns the size of a frame in bytes.
     *
     * @param bitrateIndex the bitrate index
     * @param padding the padding bit
     * @return the size, header included
     */
    private int frameBytes(int bitrateIndex, int padding) {
        return (int) ((mpeg1 ? 144L : 72L) * bitsPerSecond(bitrateIndex) / options.sampleRate()) + padding;
    }

    /**
     * Returns the bitrate of a bitrate index.
     *
     * @param bitrateIndex the bitrate index, 0 for the free-format bitrate of the options
     * @return the bitrate in bits per second
     */
    private long bitsPerSecond(int bitrateIndex) {
        return bitrateIndex == 0 ? options.bitrate() : 1000L * Mp3EncoderTables.BITRATES[mpeg1 ? 0 : 1][bitrateIndex];
    }

    /**
     * Returns the smallest noise offset whose frame fits a bit budget.
     *
     * @param budget the main data bits available
     * @return the offset in decibels
     */
    private float search(int budget) {
        var unit = lambdaStep;
        var guess = Math.clamp(Math.round(lastLambda * 2 / unit) * unit, LAMBDA_MIN, LAMBDA_MAX);
        int low;
        int high;
        if (codeAll(guess * 0.5f, false) <= budget) {
            high = guess;
            low = guess;
            var step = 4 * unit;
            while (low > LAMBDA_MIN) {
                low = Math.max(LAMBDA_MIN, low - step);
                if (codeAll(low * 0.5f, false) > budget) {
                    break;
                }
                high = low;
                step *= 2;
            }
            if (high == LAMBDA_MIN) {
                lastLambda = high * 0.5f;
                return lastLambda;
            }
        } else {
            low = guess;
            high = guess;
            var step = 4 * unit;
            while (high < LAMBDA_MAX) {
                high = Math.min(LAMBDA_MAX, high + step);
                if (codeAll(high * 0.5f, false) <= budget) {
                    break;
                }
                low = high;
                step *= 2;
            }
        }
        while (high - low > unit) {
            var middle = Math.floorDiv(low + high, 2 * unit) * unit;
            if (codeAll(middle * 0.5f, false) <= budget) {
                high = middle;
            } else {
                low = middle;
            }
        }
        var lambda = high * 0.5f;
        while (codeAll(lambda, true) > budget && lambda < 200) {
            lambda += 0.5f * unit;
        }
        lastLambda = lambda;
        return lambda;
    }

    /**
     * Codes every granule and channel of the frame at a noise offset, raising the offset of any
     * granule over the {@code part2_3_length} limit, and returns the main data bits.
     *
     * @param lambda the noise offset in decibels
     * @param written whether this is the coding of the frame to write rather than a trial, which
     * selects whether the Huffman region split is searched
     * @return the bits
     */
    private int codeAll(float lambda, boolean written) {
        var search = written ? finalSearch : trialSearch;
        var total = 0;
        for (var gr = 0; gr < granules; gr++) {
            for (var ch = 0; ch < channels; ch++) {
                var index = gr * 2 + ch;
                var previous = mpeg1 && gr == 1 ? coded[ch] : null;
                var local = lambda;
                var bits = quantizers[index].quantize(local, coded[index], previous, search);
                while (bits > MAX_GRANULE_BITS) {
                    local += 1;
                    bits = quantizers[index].quantize(local, coded[index], previous, search);
                }
                total += bits;
            }
        }
        return total;
    }

    /**
     * Decides whether the frame codes mid and side rather than left and right.
     *
     * @param intensity whether the frame codes intensity stereo, whose bands do not count
     * @return {@code true} for mid/side stereo
     */
    private boolean chooseMidSide(boolean intensity) {
        var leftRight = 0.0;
        var midSide = 0.0;
        for (var gr = 0; gr < granules; gr++) {
            var left = gr * 2;
            var right = left + 1;
            if (coded[left].blockType != coded[right].blockType || mixedGranule[left] != mixedGranule[right]) {
                return false;
            }
            var layout = layout(left);
            var l = lines[left];
            var r = lines[right];
            for (var b = 0; b < layout.count; b++) {
                if (intensity && layout.band[b] >= intensityBand[gr]) {
                    continue;
                }
                var mid = 0.0f;
                var side = 0.0f;
                for (var i = layout.start[b]; i < layout.end[b]; i++) {
                    var m = l[i] + r[i];
                    var s = l[i] - r[i];
                    mid += m * m;
                    side += s * s;
                }
                mid *= 0.5f;
                side *= 0.5f;
                var width = layout.end[b] - layout.start[b];
                var common = Math.min(thresholds[left][b], thresholds[right][b]);
                leftRight += entropy(energies[left][b], thresholds[left][b], width)
                        + entropy(energies[right][b], thresholds[right][b], width);
                midSide += entropy(mid, common, width) + entropy(side, common, width);
            }
        }
        return midSide < leftRight;
    }

    /**
     * Returns the perceptual entropy of a band, the bits needed to code it at its threshold.
     *
     * @param energy the band energy
     * @param threshold the masking threshold
     * @param width the number of lines
     * @return the entropy estimate in bits
     */
    private static double entropy(float energy, float threshold, int width) {
        if (energy <= threshold) {
            return 0;
        }
        return 0.5 * width * StrictMath.log(energy / threshold) * 1.4426950408889634;
    }

    /**
     * Rotates the frame's left and right lines into mid and side, with their energies and the
     * common threshold.
     */
    private void toMidSide() {
        var scale = (float) Math.sqrt(0.5);
        for (var gr = 0; gr < granules; gr++) {
            var left = gr * 2;
            var right = left + 1;
            var l = lines[left];
            var r = lines[right];
            for (var i = 0; i < 576; i++) {
                var m = (l[i] + r[i]) * scale;
                var s = (l[i] - r[i]) * scale;
                l[i] = m;
                r[i] = s;
            }
            var layout = layout(left);
            for (var b = 0; b < layout.count; b++) {
                var common = Math.min(thresholds[left][b], thresholds[right][b]);
                thresholds[left][b] = common;
                thresholds[right][b] = common;
                var mid = 0.0f;
                var side = 0.0f;
                for (var i = layout.start[b]; i < layout.end[b]; i++) {
                    mid += l[i] * l[i];
                    side += r[i] * r[i];
                }
                energies[left][b] = mid;
                energies[right][b] = side;
            }
        }
    }

    /**
     * Returns the band layout of a granule and channel of the frame.
     *
     * @param index the index in {@link #coded}
     * @return the long, short or mixed layout
     */
    private Mp3BandLayout layout(int index) {
        if (coded[index].blockType != Mp3CodedGranule.SHORT) {
            return longLayout;
        }
        return mixedGranule[index] ? mixedLayout : shortLayout;
    }

    /**
     * Decides whether the frame codes intensity stereo and finds the first scalefactor band of the
     * intensity region of each granule: the first band starting at or above the intensity
     * frequency, which must leave the right channel's top band with a scalefactor (band 20 of long
     * blocks, 11 of short ones) inside the region.
     *
     * @return {@code true} for intensity stereo
     */
    private boolean chooseIntensity() {
        if (!options.intensityStereo() || channels != 2 || mode != 1) {
            return false;
        }
        var frequency = intensityFrequency();
        if (frequency >= options.effectiveBandwidth()) {
            return false;
        }
        var rate = options.sampleRate();
        for (var gr = 0; gr < granules; gr++) {
            var left = gr * 2;
            if (mixedGranule[left] || mixedGranule[left + 1]) {
                return false;
            }
            var shortBlock = coded[left].blockType == Mp3CodedGranule.SHORT;
            if (shortBlock && !mpeg1) {
                return false;
            }
            var last = shortBlock ? 11 : 20;
            var band = -1;
            for (var b = 0; b <= last && band < 0; b++) {
                var edge = shortBlock ? shortLayout.start[3 * b] * rate / 384.0 : longLayout.start[b] * rate / 1152.0;
                if (edge >= frequency) {
                    band = b;
                }
            }
            if (band < 0) {
                return false;
            }
            intensityBand[gr] = band;
        }
        return mpeg1 || chooseIntensityScale();
    }

    /**
     * Chooses the MPEG-2 {@code intensity_scale} of the frame: 0 (positions in steps of 1.5 dB)
     * when the left/right level difference of every intensity band is within the 10.5 dB of
     * position 14, 1 (steps of 3 dB) when it is within 21 dB, and no intensity stereo when a band
     * is panned further, which no position could reproduce. MPEG-1 positions reach hard left and
     * right.
     *
     * @return whether a scale holds every band's level difference
     */
    private boolean chooseIntensityScale() {
        var widest = 0.0;
        for (var gr = 0; gr < granules; gr++) {
            var left = gr * 2;
            var layout = layout(left);
            for (var c = 0; c < layout.count; c++) {
                if (layout.band[c] < intensityBand[gr] || layout.scalefactor[c] < 0) {
                    continue;
                }
                var leftEnergy = 0.0;
                var rightEnergy = 0.0;
                for (var i = layout.start[c]; i < layout.end[c]; i++) {
                    leftEnergy += (double) lines[left][i] * lines[left][i];
                    rightEnergy += (double) lines[left + 1][i] * lines[left + 1][i];
                }
                if (leftEnergy == 0 && rightEnergy == 0) {
                    continue;
                }
                if (leftEnergy == 0 || rightEnergy == 0) {
                    return false;
                }
                widest = Math.max(widest, Math.abs(levelSteps(leftEnergy, rightEnergy)));
            }
        }
        if (widest <= MAX_LSF_POSITION / 2 + 0.5) {
            intensityScale = 0;
            return true;
        }
        if (widest <= MAX_LSF_POSITION + 1) {
            intensityScale = 1;
            return true;
        }
        return false;
    }

    /**
     * Returns the level difference of a band's left and right channels in steps of 1.5 dB, the
     * position step of MPEG-2 {@code intensity_scale} 0.
     *
     * @param leftEnergy the left energy, positive
     * @param rightEnergy the right energy, positive
     * @return the difference, positive when the left channel is louder
     */
    private static double levelSteps(double leftEnergy, double rightEnergy) {
        return 2 * StrictMath.log(leftEnergy / rightEnergy) / StrictMath.log(2);
    }

    /**
     * Returns the frequency the intensity stereo region starts at, from the bitrate per channel or
     * the bitrate a variable bitrate quality stands for.
     *
     * @return the frequency in hertz
     */
    private double intensityFrequency() {
        double perChannel;
        if (options.bitrateMode() == Mp3BitrateMode.VBR) {
            var quality = options.vbrQuality();
            var low = (int) quality;
            var high = Math.min(low + 1, QUALITY_BITRATE.length - 1);
            perChannel = QUALITY_BITRATE[low] + (quality - low) * (QUALITY_BITRATE[high] - QUALITY_BITRATE[low]);
        } else {
            perChannel = options.bitrate() / 2000.0;
        }
        var table = INTENSITY_FREQUENCY;
        if (perChannel <= table[0]) {
            return table[1];
        }
        for (var i = 2; i < table.length; i += 2) {
            if (perChannel <= table[i]) {
                var fraction = (perChannel - table[i - 2]) / (table[i] - table[i - 2]);
                return table[i - 1] + fraction * (table[i + 1] - table[i - 1]);
            }
        }
        return table[table.length - 1];
    }

    /**
     * Computes, from the left and right lines, the position, the coded lines, the energy and the
     * threshold of every intensity stereo band of the frame. A band without a scalefactor takes the
     * position of the band below it in the same window, as the decoder does.
     */
    private void prepareIntensity() {
        for (var gr = 0; gr < granules; gr++) {
            var left = gr * 2;
            var right = left + 1;
            var layout = layout(left);
            var l = lines[left];
            var r = lines[right];
            var bandPositions = positions[right];
            Arrays.fill(bandPositions, Mp3CodedGranule.ILLEGAL_POSITION);
            var x = intensityLines[gr];
            for (var c = 0; c < layout.count; c++) {
                if (layout.band[c] < intensityBand[gr]) {
                    continue;
                }
                var leftEnergy = 0.0;
                var rightEnergy = 0.0;
                for (var i = layout.start[c]; i < layout.end[c]; i++) {
                    leftEnergy += (double) l[i] * l[i];
                    rightEnergy += (double) r[i] * r[i];
                }
                var index = layout.scalefactor[c];
                var position = index >= 0 ? intensityPosition(leftEnergy, rightEnergy)
                        : bandPositions[c - (layout.shortBlocks ? 3 : 1)];
                bandPositions[c] = position;
                double kl;
                double kr;
                if (mpeg1) {
                    kl = Mp3Tables.INTENSITY_PAN[2 * position];
                    kr = Mp3Tables.INTENSITY_PAN[2 * position + 1];
                } else {
                    var gain = StrictMath.pow(2, -(((position + 1) >> 1) << intensityScale) / 4.0);
                    kl = (position & 1) != 0 ? gain : 1;
                    kr = (position & 1) != 0 ? 1 : gain;
                }
                var norm = kl * kl + kr * kr;
                var fitted = 0.0;
                for (var i = layout.start[c]; i < layout.end[c]; i++) {
                    var value = (kl * l[i] + kr * r[i]) / norm;
                    x[i] = (float) value;
                    fitted += value * value;
                }
                var scale = fitted > 0 ? Math.min(2, Math.sqrt((leftEnergy + rightEnergy) / (norm * fitted))) : 0;
                var energy = 0.0f;
                for (var i = layout.start[c]; i < layout.end[c]; i++) {
                    x[i] = (float) (x[i] * scale);
                    energy += x[i] * x[i];
                }
                intensityEnergy[gr][c] = energy;
                var threshold = Float.MAX_VALUE;
                if (kl > 0) {
                    threshold = (float) Math.min(threshold, thresholds[left][c] / (kl * kl));
                }
                if (kr > 0) {
                    threshold = (float) Math.min(threshold, thresholds[right][c] / (kr * kr));
                }
                intensityThreshold[gr][c] = threshold;
            }
        }
    }

    /**
     * Returns the intensity position whose left/right gains best match a band's energies.
     *
     * <p>MPEG-2 position 7 (the right channel 6 dB louder) is legal, but decoders derived from the
     * old mpglib, LAME's among them, read it as the illegal position of MPEG-1 and decode the band
     * as left/right; the encoder codes its neighbour 5 or 9 instead.
     *
     * @param leftEnergy the energy of the band in the left channel
     * @param rightEnergy the energy of the band in the right channel
     * @return the position: 0 to 6 for MPEG-1; for MPEG-2 an even position for a louder left
     * channel or an odd one other than 7 for a louder right channel, in steps of the frame's
     * {@link #intensityScale}, at most {@value #MAX_LSF_POSITION}, the positions every decoder
     * reads alike (FFmpeg reads 16 and above as illegal)
     */
    private int intensityPosition(double leftEnergy, double rightEnergy) {
        if (mpeg1) {
            if (rightEnergy == 0) {
                return 6;
            }
            var angle = StrictMath.atan(Math.sqrt(leftEnergy / rightEnergy));
            return Math.clamp(Math.round(angle * 12 / Math.PI), 0, 6);
        }
        var limit = MAX_LSF_POSITION;
        if (leftEnergy == rightEnergy) {
            return 0;
        }
        var steps = rightEnergy == 0 ? limit : leftEnergy == 0 ? -limit
                : Math.clamp(levelSteps(leftEnergy, rightEnergy) / (1 << intensityScale), -limit, limit);
        var louder = (int) Math.round(Math.abs(steps));
        if (steps >= 0) {
            return Math.min(2 * louder, limit);
        }
        if (louder == 0) {
            return 0;
        }
        var position = Math.min(2 * louder - 1, limit - 1);
        return position == 7 ? (-steps >= 4 ? 9 : 5) : position;
    }

    /**
     * Writes the intensity stereo bands of the frame: the coded lines into the left (or mid)
     * channel and zeros into the right one, with their energies and thresholds.
     */
    private void applyIntensity() {
        for (var gr = 0; gr < granules; gr++) {
            var left = gr * 2;
            var right = left + 1;
            var layout = layout(left);
            for (var c = 0; c < layout.count; c++) {
                if (layout.band[c] < intensityBand[gr]) {
                    continue;
                }
                for (var i = layout.start[c]; i < layout.end[c]; i++) {
                    lines[left][i] = intensityLines[gr][i];
                    lines[right][i] = 0;
                }
                energies[left][c] = intensityEnergy[gr][c];
                thresholds[left][c] = intensityThreshold[gr][c];
                energies[right][c] = 0;
            }
        }
    }

    /**
     * Moves the noise offset of average bitrate mode towards the target bitrate.
     *
     * @param bitrateIndex the bitrate index of the frame just written
     * @param padding its padding bit
     */
    private void updateAverageLambda(int bitrateIndex, int padding) {
        bitsWritten += 8L * frameBytes(bitrateIndex, padding);
        framesWritten++;
        if (recentBitrate >= 0) {
            var duration = (double) frameSize() / options.sampleRate();
            var weight = Math.min(1, duration / RECENT_SECONDS);
            recentBitrate += weight * (8L * frameBytes(bitrateIndex, padding) / duration - recentBitrate);
            var error = (recentBitrate - options.bitrate()) / options.bitrate();
            averageLambda = (float) Math.clamp(averageLambda + RECENT_GAIN * error, -8, 20);
            return;
        }
        var seconds = framesWritten * (double) frameSize() / options.sampleRate();
        var average = bitsWritten / seconds;
        var error = (average - options.bitrate()) / options.bitrate();
        averageLambda = (float) Math.clamp(averageLambda + 0.5 * error, -8, 20);
    }

    /**
     * Assembles the frame: header, CRC, side information and main data, the latter placed in the
     * reservoir.
     *
     * @param bitrateIndex the bitrate index
     * @param padding the padding bit
     * @param modeExtension the {@code mode_extension} bits: 2 for mid/side stereo, 1 for intensity
     * stereo
     * @param reservoirBytes the {@code main_data_begin} value
     * @param slots the number of main data bytes the frame itself holds
     */
    private void writeFrame(int bitrateIndex, int padding, int modeExtension, int reservoirBytes, int slots) {
        var size = frameBytes(bitrateIndex, padding);
        var frame = new byte[size];
        assembled++;
        var header = 0xFFE00000 | (version == 0 ? 3 : version == 1 ? 2 : 0) << 19 | 1 << 17 | (crc ? 0 : 1) << 16
                | bitrateIndex << 12 | (rateIndex % 3) << 10 | padding << 9 | (options.privateBit() ? 1 : 0) << 8
                | mode << 6 | modeExtension << 4 | (options.copyright() ? 1 : 0) << 3 | (options.original() ? 1 : 0) << 2
                | options.emphasis().code();
        frame[0] = (byte) (header >>> 24);
        frame[1] = (byte) (header >>> 16);
        frame[2] = (byte) (header >>> 8);
        frame[3] = (byte) header;

        var side = sideInfo;
        side.reset();
        side.write(reservoirBytes, mpeg1 ? 9 : 8);
        side.write(0, mpeg1 ? (channels == 1 ? 5 : 3) : channels);
        if (mpeg1) {
            for (var ch = 0; ch < channels; ch++) {
                var granule = coded[2 + ch];
                for (var g = 0; g < 4; g++) {
                    side.write(granule.scfsi[g] ? 1 : 0, 1);
                }
            }
        }
        for (var gr = 0; gr < granules; gr++) {
            for (var ch = 0; ch < channels; ch++) {
                var granule = coded[gr * 2 + ch];
                side.write(granule.part23Length(), 12);
                side.write(granule.bigValues, 9);
                side.write(granule.globalGain, 8);
                side.write(granule.scalefacCompress, mpeg1 ? 4 : 9);
                if (granule.blockType != Mp3CodedGranule.LONG) {
                    side.write(1, 1);
                    side.write(granule.blockType, 2);
                    side.write(granule.mixed ? 1 : 0, 1);
                    side.write(granule.tableSelect[0], 5);
                    side.write(granule.tableSelect[1], 5);
                    for (var w = 0; w < 3; w++) {
                        side.write(granule.subblockGain[w], 3);
                    }
                } else {
                    side.write(0, 1);
                    side.write(granule.tableSelect[0], 5);
                    side.write(granule.tableSelect[1], 5);
                    side.write(granule.tableSelect[2], 5);
                    side.write(granule.region0Count, 4);
                    side.write(granule.region1Count, 3);
                }
                if (mpeg1) {
                    side.write(granule.preflag ? 1 : 0, 1);
                }
                side.write(granule.scalefacScale, 1);
                side.write(granule.count1Table, 1);
            }
        }
        var sideOffset = 4 + (crc ? 2 : 0);
        System.arraycopy(side.array(), 0, frame, sideOffset, sideInfoBytes);
        if (crc) {
            var check = Crc16.crc16(Crc16.crc16(0xFFFF, frame, 2, 2), frame, sideOffset, sideInfoBytes);
            frame[4] = (byte) (check >>> 8);
            frame[5] = (byte) check;
        }

        var data = mainData;
        data.reset();
        for (var gr = 0; gr < granules; gr++) {
            for (var ch = 0; ch < channels; ch++) {
                var index = gr * 2 + ch;
                writeScalefactors(coded[index], gr, data);
                quantizers[index].writeSpectrum(coded[index], data);
            }
        }
        data.alignWithZeros();

        var slotStart = slotEnd;
        var dataStart = slotStart - reservoirBytes;
        var pendingFrame = new PendingFrame(frame, slotStart, slots, sideOffset + sideInfoBytes);
        pending.addLast(pendingFrame);
        slotEnd += slots;
        place(data.array(), data.size(), dataStart);
        dataEnd = dataStart + data.size();
        release(false);
    }

    /**
     * Copies main data bytes into the slots of the pending frames.
     *
     * @param bytes the main data
     * @param length the number of bytes
     * @param start the slot-space position of the first byte
     */
    private void place(byte[] bytes, int length, long start) {
        for (var frame : pending) {
            var from = Math.max(start, frame.slotStart());
            var to = Math.min(start + length, frame.slotStart() + frame.slotCount());
            if (from < to) {
                System.arraycopy(bytes, (int) (from - start), frame.bytes(), frame.offset() + (int) (from - frame.slotStart()),
                        (int) (to - from));
            }
        }
    }

    /**
     * Hands out the pending frames that no later frame can write into.
     *
     * @param all whether to hand out every pending frame, at the end of the stream
     */
    private void release(boolean all) {
        while (!pending.isEmpty()) {
            var frame = pending.peekFirst();
            var end = frame.slotStart() + frame.slotCount();
            if (!all && dataEnd < end && slotEnd - maxReservoir < end) {
                break;
            }
            pending.removeFirst();
            sink.frame(frame.bytes());
        }
    }

    /**
     * Hands out every pending frame; the encoder accepts no more input afterwards.
     */
    void finish() {
        release(true);
    }

    /**
     * Writes the scalefactors of one granule and channel.
     *
     * @param granule the coded granule whose scalefactors are written
     * @param gr the granule index within the frame
     * @param out the destination
     */
    private void writeScalefactors(Mp3CodedGranule granule, int gr, MsbBitWriter out) {
        var sf = granule.scalefactors;
        if (mpeg1) {
            var slen1 = Mp3EncoderTables.SLEN1[granule.scalefacCompress];
            var slen2 = Mp3EncoderTables.SLEN2[granule.scalefacCompress];
            if (granule.blockType == Mp3CodedGranule.SHORT) {
                var entries = granule.mixed ? 35 : 36;
                var first = granule.mixed ? 17 : 18;
                for (var i = 0; i < entries; i++) {
                    out.write(Mp3Quantizer.mpeg1Value(sf[i]), i < first ? slen1 : slen2);
                }
                return;
            }
            var groups = Mp3EncoderTables.SCFSI_BANDS;
            for (var g = 0; g < 4; g++) {
                if (gr == 1 && granule.scfsi[g]) {
                    continue;
                }
                for (var b = groups[g]; b < groups[g + 1]; b++) {
                    out.write(Mp3Quantizer.mpeg1Value(sf[b]), b < 11 ? slen1 : slen2);
                }
            }
            return;
        }
        var slen = lengths;
        var table = Mp3EncoderTables.lsfLengths(granule.scalefacCompress, granule.intensity, slen);
        var partitions = Mp3EncoderTables.LSF_PARTITIONS[table][Mp3Quantizer.kind(granule)];
        var position = 0;
        for (var p = 0; p < 4; p++) {
            for (var k = 0; k < partitions[p]; k++, position++) {
                var value = sf[position];
                out.write(value == Mp3CodedGranule.ILLEGAL_POSITION ? (1 << slen[p]) - 1 : value, slen[p]);
            }
        }
    }

    /**
     * Returns what puts the encoder back to this time, for an encoder that takes a finish back (see
     * {@code EncoderCheckpoints}): the history of the filter banks, attack detectors, psychoacoustic models and hybrid
     * transform, the granules of the look-ahead and their analysis, the coded granules, the bit reservoir with the
     * frames waiting for its data, the rate control and the counts. The bit writers and the quantizers start every
     * use afresh, so they are left out.
     *
     * @return what restores that state; it may be run more than once
     */
    Runnable undo() {
        var options = this.options;
        var intensityScale = this.intensityScale;
        var pushed = this.pushed;
        var frameGranules = this.frameGranules;
        var paddingRemainder = this.paddingRemainder;
        var averageLambda = this.averageLambda;
        var lastLambda = this.lastLambda;
        var bitsWritten = this.bitsWritten;
        var framesWritten = this.framesWritten;
        var recentBitrate = this.recentBitrate;
        var assembled = this.assembled;
        var slotEnd = this.slotEnd;
        var dataEnd = this.dataEnd;
        var frames = pending.stream()
                .map(frame -> new PendingFrame(frame.bytes().clone(), frame.slotStart(), frame.slotCount(), frame.offset()))
                .toList();
        var subbands = new float[this.subbands.length][][];
        for (var ch = 0; ch < subbands.length; ch++) {
            subbands[ch] = copy(this.subbands[ch]);
        }
        var attacks = copy(this.attacks);
        var lastBlockType = this.lastBlockType.clone();
        var lines = copy(this.lines);
        var energies = copy(this.energies);
        var thresholds = copy(this.thresholds);
        var mixedGranule = this.mixedGranule.clone();
        var codedGranules = new Mp3CodedGranule[coded.length];
        for (var i = 0; i < coded.length; i++) {
            codedGranules[i] = new Mp3CodedGranule();
            codedGranules[i].copyFrom(coded[i]);
        }
        var histories = new ArrayList<Runnable>();
        for (var filterbank : filterbanks) {
            histories.add(filterbank.undo());
        }
        for (var detector : detectors) {
            histories.add(detector.undo());
        }
        for (var model : models) {
            histories.add(model.undo());
        }
        histories.add(transform.undo());
        return () -> {
            this.options = options;
            this.intensityScale = intensityScale;
            this.pushed = pushed;
            this.frameGranules = frameGranules;
            this.paddingRemainder = paddingRemainder;
            this.averageLambda = averageLambda;
            this.lastLambda = lastLambda;
            this.bitsWritten = bitsWritten;
            this.framesWritten = framesWritten;
            this.recentBitrate = recentBitrate;
            this.assembled = assembled;
            this.slotEnd = slotEnd;
            this.dataEnd = dataEnd;
            pending.clear();
            for (var frame : frames) {
                pending.addLast(new PendingFrame(frame.bytes().clone(), frame.slotStart(), frame.slotCount(),
                        frame.offset()));
            }
            for (var ch = 0; ch < subbands.length; ch++) {
                paste(subbands[ch], this.subbands[ch]);
            }
            paste(attacks, this.attacks);
            System.arraycopy(lastBlockType, 0, this.lastBlockType, 0, lastBlockType.length);
            paste(lines, this.lines);
            paste(energies, this.energies);
            paste(thresholds, this.thresholds);
            System.arraycopy(mixedGranule, 0, this.mixedGranule, 0, mixedGranule.length);
            for (var i = 0; i < coded.length; i++) {
                coded[i].copyFrom(codedGranules[i]);
            }
            histories.forEach(Runnable::run);
        };
    }

    /**
     * Copies the rows of a table.
     *
     * @param rows the table to copy
     * @return their copy
     */
    private static float[][] copy(float[][] rows) {
        var copy = new float[rows.length][];
        for (var i = 0; i < rows.length; i++) {
            copy[i] = rows[i].clone();
        }
        return copy;
    }

    /**
     * Copies the rows of a table.
     *
     * @param rows the table to copy
     * @return their copy
     */
    private static int[][] copy(int[][] rows) {
        var copy = new int[rows.length][];
        for (var i = 0; i < rows.length; i++) {
            copy[i] = rows[i].clone();
        }
        return copy;
    }

    /**
     * Writes saved rows back into a table of the same shape.
     *
     * @param saved the saved rows
     * @param rows the rows written
     */
    private static void paste(float[][] saved, float[][] rows) {
        for (var i = 0; i < saved.length; i++) {
            System.arraycopy(saved[i], 0, rows[i], 0, saved[i].length);
        }
    }

    /**
     * Writes saved rows back into a table of the same shape.
     *
     * @param saved the saved rows
     * @param rows the rows written
     */
    private static void paste(int[][] saved, int[][] rows) {
        for (var i = 0; i < saved.length; i++) {
            System.arraycopy(saved[i], 0, rows[i], 0, saved[i].length);
        }
    }

    /**
     * Forgets every buffered sample and pending frame, as for a new stream.
     */
    void reset() {
        for (var ch = 0; ch < channels; ch++) {
            filterbanks[ch].reset();
            for (var b : subbands[ch]) {
                Arrays.fill(b, 0);
            }
            Arrays.fill(attacks[ch], 0);
            lastBlockType[ch] = Mp3CodedGranule.LONG;
        }
        pushed = 0;
        frameGranules = 0;
        pending.clear();
        slotEnd = 0;
        dataEnd = 0;
    }
}

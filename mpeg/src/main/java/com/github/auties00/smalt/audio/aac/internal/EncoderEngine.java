/* Ports vo-aacenc 0.1.3 (aacenc/src/qc_main.c, ms_stereo.c). Copyright 2003-2010 VisualOn, Inc.; Apache License 2.0.
   Modified for Smalt. */
package com.github.auties00.smalt.audio.aac.internal;

import com.github.auties00.smalt.internal.bits.MsbBitWriter;

import java.util.Arrays;

/**
 * Encodes planar float samples into AAC Low Complexity raw data blocks, or USAC frames coded with the frequency domain
 * coder.
 *
 * <p>Samples are appended with {@link #push}; once {@link #frameReady()} holds, each
 * {@link #encodeFrame()} codes the next frame (1024 or 960 samples) of every channel. The first
 * frame codes an encoder delay of one silent frame, so a decoder reproduces input sample {@code i}
 * at output sample {@code i + frameLength}. Each frame needs half a frame of look-ahead for block
 * switching; {@link #pad(int)} appends silence at the end of the input.
 *
 * <p>The channel elements, their instance tags and the input channel of each coded channel come
 * from an {@link EncoderLayout}; LFE elements code only long windows below 240 Hz, without TNS, and
 * count as a fifth of a channel when the bitrate is shared out. In constant bitrate mode
 * the frame budget follows a bit reservoir of {@code 6144 * channels} bits minus the mean frame
 * size, filled with fill elements whenever it would overflow, so the long-term bitrate is exact.
 * In variable bitrate mode every frame is coded at the same rate control parameter, a
 * level-independent quality derived from the nominal bitrate, so frame sizes follow the signal
 * and no fill elements are written.
 *
 * @implNote This implementation's block switching, M/S decision and bit reservoir control
 * follow 3GPP TS 26.403. Its rate control differs: it bisects one threshold parameter shared by all channels on
 * the bit counts of actual quantizations, so frames use their budget closely.
 */
public final class EncoderEngine {
    /**
     * The largest number of bits one channel may use in a frame.
     */
    private static final int CHANNEL_BITS = 6144;

    /**
     * The smallest magnitude of the normalized correlation of a band's two channels that intensity stereo codes.
     */
    private static final double INTENSITY_CORRELATION = 0.85;

    /**
     * The first parameter of the rate control's unprotected regime.
     */
    private static final float UNPROTECTED = 1.0001f;

    /**
     * The width below which the rate control stops bisecting its parameter.
     */
    private static final float SEARCH_TOLERANCE = 0.008f;

    /**
     * The sampling rate.
     */
    private final int sampleRate;

    /**
     * The frame length, 1024 or 960.
     */
    private final int frameLength;

    /**
     * The look-ahead of block switching beyond the frame's window, half a frame.
     */
    private final int lookahead;

    /**
     * The capacity of each channel's input buffer, three frames.
     */
    private final int bufferLength;

    /**
     * The number of channels.
     */
    private final int channels;

    /**
     * The bitrate in bits per second.
     */
    private int bitrate;

    /**
     * The part of {@link #bitrate} the channel elements are tuned for.
     */
    private int codingBitrate;

    /**
     * The number of frames encoded when {@link #bitrate} took effect.
     */
    private long rateOrigin;

    /**
     * Whether the encoder codes at constant quality.
     */
    private final boolean vbr;

    /**
     * Whether the object type is USAC: frames of the USAC syntax coded with the frequency domain coder.
     */
    private final boolean usac;

    /**
     * Whether the USAC single channel and channel pair elements use noise filling.
     */
    private boolean noiseFilling;

    /**
     * The number of frames from one independent USAC frame to the next: about one second.
     */
    private final int independencyInterval;

    /**
     * Whether the frame last encoded is independent: always for the object types other than USAC.
     */
    private boolean independent = true;

    /**
     * The channel encoders, in coded order.
     */
    private final EncoderChannel[] coded;

    /**
     * The input channel feeding each coded channel.
     */
    private final int[] inputChannel;

    /**
     * Whether each coded channel is an LFE channel.
     */
    private final boolean[] lfe;

    /**
     * The number of LFE channels.
     */
    private final int lfeChannels;

    /**
     * The element types, in coded order.
     */
    private final int[] elementTypes;

    /**
     * The instance tag of each element.
     */
    private final int[] elementTags;

    /**
     * The input buffer of each coded channel; index 0 holds the first sample of the next
     * frame's window.
     */
    private final float[][] buffers;

    /**
     * The number of valid samples in each buffer.
     */
    private int filled;

    /**
     * The number of frames encoded.
     */
    private long frames;

    /**
     * Whether each coded channel's current frame holds an attack.
     */
    private final boolean[] attacks;

    /**
     * The attack segment of each coded channel's current frame.
     */
    private final int[] attackIndexes;

    /**
     * The largest segment energy of each coded channel's current frame.
     */
    private final float[] attackEnergies;

    /**
     * Whether each coded channel's next frame holds an attack.
     */
    private final boolean[] nextAttacks;

    /**
     * The attack segment of each coded channel's next frame.
     */
    private final int[] nextIndexes;

    /**
     * The largest segment energy of each coded channel's next frame.
     */
    private final float[] nextEnergies;

    /**
     * The window sequence of the previous frame of each element.
     */
    private final int[] previousSequences;

    /**
     * The M/S flag of every band of each channel pair, indexed by element.
     */
    private final boolean[][] msUsed;

    /**
     * The M/S mask mode of each channel pair: 0 none, 1 some, 2 all.
     */
    private final int[] msModes;

    /**
     * The bit reservoir fullness in bits.
     */
    private int reservoir;

    /**
     * The bit reservoir capacity in bits.
     */
    private int reservoirSize;

    /**
     * The smallest perceptual entropy of the bit reservoir control's interpolation range.
     */
    private float peMin;

    /**
     * The largest perceptual entropy of the bit reservoir control's interpolation range.
     */
    private float peMax;

    /**
     * The constant threshold parameter of variable bitrate mode.
     */
    private float vbrParameter;

    /**
     * The threshold parameter the rate control chose for the previous frame.
     */
    private float lastParameter;

    /**
     * Whether intensity stereo may code the bands of channel pairs.
     */
    private boolean intensityStereo;

    /**
     * The bitstream writer, reused frame after frame.
     */
    private final MsbBitWriter writer = new MsbBitWriter(8192);

    /**
     * The metadata written after the channel elements of every frame, or {@code null}.
     */
    private EncoderMetadata metadata;

    /**
     * The number of bits the metadata of the frame being encoded takes.
     */
    private int metadataBits;

    /**
     * The extension payload written after each element in the next frame, or {@code null} for none.
     */
    private final byte[][] extensions;

    /**
     * The number of bits of each payload of {@link #extensions}.
     */
    private final int[] extensionBits;

    /**
     * Creates an engine.
     *
     * @param sampleRate a standard AAC sampling rate
     * @param frameLength the frame length, 1024 or 960
     * @param layout the channel elements and the input channel of each coded channel
     * @param bitrate the bitrate in bits per second
     * @param vbr whether to code at constant quality instead of constant bitrate
     * @param bandwidth the audio bandwidth in hertz
     * @param kernel the DSP kernel
     */
    public EncoderEngine(int sampleRate, int frameLength, EncoderLayout layout, int bitrate, boolean vbr,
                         int bandwidth, AacKernel kernel) {
        this(sampleRate, frameLength, layout, bitrate, bitrate, vbr, bandwidth, kernel);
    }

    /**
     * Creates an engine whose channels are tuned for a share of the bitrate, the rest going to extension
     * payloads such as spectral band replication data.
     *
     * @param sampleRate a standard AAC sampling rate
     * @param frameLength the frame length, 1024 or 960
     * @param layout the channel elements and the input channel of each coded channel
     * @param bitrate the bitrate in bits per second, extension payloads included
     * @param codingBitrate the part of {@code bitrate} the channel elements are tuned for
     * @param vbr whether to code at constant quality instead of constant bitrate
     * @param bandwidth the audio bandwidth in hertz
     * @param kernel the DSP kernel
     */
    public EncoderEngine(int sampleRate, int frameLength, EncoderLayout layout, int bitrate, int codingBitrate,
                         boolean vbr, int bandwidth, AacKernel kernel) {
        this(sampleRate, frameLength, layout, bitrate, codingBitrate, vbr, bandwidth, AudioSpecificConfig.AOT_LC,
                kernel);
    }

    /**
     * Creates an engine of an object type.
     *
     * <p>USAC writes frames of the USAC syntax
     * ({@code UsacFrame}, ISO/IEC 23003-3 subclause 5.3) with the frequency domain coder only: every frame
     * independent once a second (the arithmetic coder's context continuing from frame to frame in between), the
     * spectra arithmetic coded, and fill extension elements in place of fill elements; the
     * configuration must declare a fill extension element after the channel elements, as
     * {@link AudioSpecificConfig#usac} does.
     *
     * @param sampleRate a standard AAC sampling rate
     * @param frameLength the frame length, 1024 or 960
     * @param layout the channel elements and the input channel of each coded channel
     * @param bitrate the bitrate in bits per second, extension payloads included
     * @param codingBitrate the part of {@code bitrate} the channel elements are tuned for
     * @param vbr whether to code at constant quality instead of constant bitrate
     * @param bandwidth the audio bandwidth in hertz
     * @param objectType {@link AudioSpecificConfig#AOT_LC} or {@link AudioSpecificConfig#AOT_USAC}
     * @param kernel the DSP kernel
     */
    public EncoderEngine(int sampleRate, int frameLength, EncoderLayout layout, int bitrate, int codingBitrate,
                         boolean vbr, int bandwidth, int objectType, AacKernel kernel) {
        this.usac = objectType == AudioSpecificConfig.AOT_USAC;
        this.independencyInterval = Math.max(1, Math.round(sampleRate / (float) frameLength));
        this.sampleRate = sampleRate;
        this.frameLength = frameLength;
        this.lookahead = frameLength / 2;
        this.bufferLength = 3 * frameLength;
        this.channels = layout.inputChannels().length;
        this.bitrate = bitrate;
        this.vbr = vbr;
        this.elementTypes = layout.elementTypes().clone();
        this.elementTags = layout.elementTags().clone();
        this.inputChannel = layout.inputChannels().clone();
        this.lfe = layout.lfe().clone();
        this.lfeChannels = layout.lfeChannels();
        this.codingBitrate = codingBitrate;
        var perChannel = channelBitrate(codingBitrate);
        coded = new EncoderChannel[channels];
        for (var i = 0; i < channels; i++) {
            coded[i] = new EncoderChannel(sampleRate, frameLength, lfe[i] ? Math.min(bandwidth, 240) : bandwidth,
                    lfe[i] ? Math.max(perChannel / 5, 1000) : perChannel, !lfe[i], kernel);
        }
        buffers = new float[channels][bufferLength];
        filled = frameLength;
        attacks = new boolean[channels];
        attackIndexes = new int[channels];
        attackEnergies = new float[channels];
        nextAttacks = new boolean[channels];
        nextIndexes = new int[channels];
        nextEnergies = new float[channels];
        previousSequences = new int[elementTypes.length];
        msUsed = new boolean[elementTypes.length][8 * EncoderChannel.MAX_BANDS];
        msModes = new int[elementTypes.length];
        var mean = meanFrameBits();
        reservoirSize = Math.max(0, (CHANNEL_BITS * channels - mean) & ~7);
        reservoir = reservoirSize;
        var meanPe = 10.0f * frameLength * Math.min(bandwidth, sampleRate / 2) / (sampleRate / 2.0f) * channels;
        peMin = 0.8f * meanPe;
        peMax = 1.2f * meanPe;
        vbrParameter = vbrParameter(codingBitrate / channelWeight());
        extensions = new byte[elementTypes.length][];
        extensionBits = new int[elementTypes.length];
    }

    /**
     * Returns the number of channels.
     *
     * @return the channel count
     */
    public int channels() {
        return channels;
    }

    /**
     * Returns the number of frames encoded so far.
     *
     * @return the frame count
     */
    public long frames() {
        return frames;
    }

    /**
     * Returns the number of input samples the engine can accept before the next frame must be
     * encoded.
     *
     * @return the free capacity in samples per channel
     */
    public int capacity() {
        return bufferLength - filled;
    }

    /**
     * Appends input samples, clipped to {@code [-1, 1]}.
     *
     * @param planes the input planes in input channel order
     * @param offset the index of the first sample
     * @param count the number of samples, at most {@link #capacity()}
     */
    public void push(float[][] planes, int offset, int count) {
        for (var channel = 0; channel < channels; channel++) {
            var source = planes[inputChannel[channel]];
            var target = buffers[channel];
            for (var i = 0; i < count; i++) {
                var value = source[offset + i];
                target[filled + i] = value > 1 ? 1 : value < -1 ? -1 : value == value ? value : 0;
            }
        }
        filled += count;
    }

    /**
     * Appends silence.
     *
     * @param count the number of samples, at most {@link #capacity()}
     */
    public void pad(int count) {
        for (var channel = 0; channel < channels; channel++) {
            Arrays.fill(buffers[channel], filled, filled + count, 0);
        }
        filled += count;
    }

    /**
     * Returns whether enough samples are buffered to encode the next frame.
     *
     * @return {@code true} when the window and the look-ahead are complete
     */
    public boolean frameReady() {
        return filled >= 2 * frameLength + lookahead;
    }

    /**
     * Sets the extension payload written in a fill element right after one channel element of the next frame.
     *
     * <p>The payload is an {@code extension_payload} from its {@code extension_type} on; it is padded with zero
     * bits to whole bytes and counts against the frame's bits. It applies to the next {@link #encodeFrame()} only.
     *
     * @param element the index of the channel element, in coded order
     * @param payload the payload bits, most significant bit first
     * @param bits the number of payload bits, at most 8 times 269 in a fill element
     */
    public void setExtension(int element, byte[] payload, int bits) {
        extensions[element] = payload;
        extensionBits[element] = bits;
    }

    /**
     * Lets perceptual noise substitution and intensity stereo code the bands they suit from the next frame on; see
     * {@link EncoderChannel#setCodingTools}.
     *
     * <p>Intensity stereo codes a band of a channel pair's second channel when the band's two channels correlate by
     * at least {@link #INTENSITY_CORRELATION} and both channels have the same TNS data in the frame.
     *
     * @param noise whether perceptual noise substitution may be used
     * @param intensity whether intensity stereo may be used
     */
    public void setCodingTools(boolean noise, boolean intensity) {
        this.intensityStereo = intensity;
        for (var channel = 0; channel < channels; channel++) {
            coded[channel].setCodingTools(noise && !lfe[channel], intensity);
        }
    }

    /**
     * Returns whether the frame last encoded is independent: a USAC frame whose {@code usacIndependencyFlag} is set,
     * which a decoder can start from, or any frame of the other object types.
     *
     * @return {@code true} when the frame is a random access point
     */
    public boolean independent() {
        return independent;
    }

    /**
     * Lets the USAC single channel and channel pair elements fill the lines quantized to zero with noise from the
     * next frame on, as their configuration's {@code noiseFilling} flag declares; see {@link EncoderChannel#usacCost}.
     *
     * @param noiseFilling whether the configuration enables noise filling
     * @throws IllegalStateException if the engine does not code USAC
     */
    public void setNoiseFilling(boolean noiseFilling) {
        if (!usac) {
            throw new IllegalStateException("noise filling is a USAC tool");
        }
        this.noiseFilling = noiseFilling;
    }

    /**
     * Writes loudness, dynamic range control and downmix metadata after the channel elements of every frame from
     * now on, its bits counting against the frame's.
     *
     * @param metadata the metadata to write
     * @throws IllegalStateException if the engine writes the USAC syntax, which has no fill or data stream elements
     */
    public void setMetadata(EncoderMetadata metadata) {
        if (usac) {
            throw new IllegalStateException("the USAC syntax carries no metadata elements");
        }
        this.metadata = metadata;
    }

    /**
     * Returns whether each coded channel is an LFE channel.
     *
     * @return a new array, in coded order
     */
    public boolean[] lfeChannels() {
        return lfe.clone();
    }

    /**
     * Returns the number of channel elements.
     *
     * @return the element count
     */
    public int elements() {
        return elementTypes.length;
    }

    /**
     * Returns the type of a channel element.
     *
     * @param element the index of the element, in coded order
     * @return the {@link ElementId} constant
     */
    public int elementType(int element) {
        return elementTypes[element];
    }

    /**
     * Encodes the next frame.
     *
     * @return the raw data block
     */
    public byte[] encodeFrame() {
        if (frames == 0) {
            for (var channel = 0; channel < channels; channel++) {
                detect(channel, frameLength - lookahead);
            }
        }
        for (var channel = 0; channel < channels; channel++) {
            var detector = coded[channel].detector();
            detector.analyze(buffers[channel], 2 * frameLength - lookahead);
            nextAttacks[channel] = detector.attack();
            nextIndexes[channel] = detector.attackIndex();
            nextEnergies[channel] = detector.peakEnergy();
        }
        var channel = 0;
        for (var element = 0; element < elementTypes.length; element++) {
            var width = elementTypes[element] == ElementId.CPE ? 2 : 1;
            var sequence = ChannelStream.ONLY_LONG_SEQUENCE;
            var attackIndex = -1;
            if (elementTypes[element] != ElementId.LFE) {
                var current = false;
                var next = false;
                var strongest = -1.0f;
                for (var i = channel; i < channel + width; i++) {
                    current |= attacks[i];
                    next |= nextAttacks[i];
                    if (attacks[i] && attackEnergies[i] > strongest) {
                        strongest = attackEnergies[i];
                        attackIndex = attackIndexes[i];
                    }
                }
                sequence = nextSequence(previousSequences[element], current, next);
                if (sequence != ChannelStream.EIGHT_SHORT_SEQUENCE || !current) {
                    attackIndex = -1;
                }
            }
            previousSequences[element] = sequence;
            for (var i = channel; i < channel + width; i++) {
                coded[i].analyze(buffers[i], 0, sequence, attackIndex);
            }
            if (width == 2) {
                if (intensityStereo) {
                    decideIntensity(coded[channel], coded[channel + 1]);
                }
                decideMidSide(element, coded[channel], coded[channel + 1]);
            }
            channel += width;
        }
        for (var i = 0; i < channels; i++) {
            attacks[i] = nextAttacks[i];
            attackIndexes[i] = nextIndexes[i];
            attackEnergies[i] = nextEnergies[i];
            coded[i].prepare();
        }
        if (metadata != null) {
            metadata.analyze(buffers, 2 * frameLength);
            metadataBits = metadata.bits();
        }
        var block = encodeBlock();
        Arrays.fill(extensions, null);
        Arrays.fill(extensionBits, 0);
        for (var i = 0; i < channels; i++) {
            System.arraycopy(buffers[i], frameLength, buffers[i], 0, filled - frameLength);
        }
        filled -= frameLength;
        frames++;
        return block;
    }

    /**
     * Runs attack detection for the block centered on a buffer position.
     *
     * @param channel the coded channel
     * @param offset the index of the block's first sample
     */
    private void detect(int channel, int offset) {
        var detector = coded[channel].detector();
        detector.analyze(buffers[channel], offset);
        attacks[channel] = detector.attack();
        attackIndexes[channel] = detector.attackIndex();
        attackEnergies[channel] = detector.peakEnergy();
    }

    /**
     * Chooses the window sequence of a frame from its neighborhood.
     *
     * @param previous the previous frame's sequence
     * @param current whether the frame holds an attack
     * @param next whether the next frame holds an attack
     * @return the sequence
     */
    private int nextSequence(int previous, boolean current, boolean next) {
        return switch (previous) {
            case ChannelStream.LONG_START_SEQUENCE -> ChannelStream.EIGHT_SHORT_SEQUENCE;
            case ChannelStream.EIGHT_SHORT_SEQUENCE -> current || next
                    ? ChannelStream.EIGHT_SHORT_SEQUENCE : ChannelStream.LONG_STOP_SEQUENCE;
            default -> {
                if (current && frames == 0) {
                    yield ChannelStream.EIGHT_SHORT_SEQUENCE;
                }
                yield next ? ChannelStream.LONG_START_SEQUENCE : ChannelStream.ONLY_LONG_SEQUENCE;
            }
        };
    }

    /**
     * Codes the strongly correlated bands of a channel pair by intensity stereo.
     *
     * <p>A band of the second channel is a candidate as {@link EncoderChannel#intensityCandidate} says, when both
     * channels have the same TNS data in the frame (the decoder filters the copied band with the second channel's
     * filters) and the first channel's band is not noise-substituted. If the normalized
     * correlation {@code c = <L, R> / sqrt(E_L E_R)} of the band reaches {@link #INTENSITY_CORRELATION} in
     * magnitude, the first channel's band becomes {@code L + sign(c) R} scaled to the energy {@code E_L}, and the
     * second channel's band the intensity position {@code round(2 log2(E_L / E_R))}, in phase when {@code c} is
     * positive: the decoder scales the first channel's band by {@code 2^(-position / 4)}, restoring the energy
     * {@code E_R}.
     *
     * @param left the first channel
     * @param right the second channel
     */
    private void decideIntensity(EncoderChannel left, EncoderChannel right) {
        if (!left.sameTns(right)) {
            return;
        }
        var l = left.grouped();
        var r = right.grouped();
        var energyL = left.energies();
        var energyR = right.energies();
        for (var group = 0; group < left.groupCount(); group++) {
            for (var band = 0; band < left.bandCount(); band++) {
                var index = group * EncoderChannel.MAX_BANDS + band;
                if (!right.intensityCandidate(group, band) || left.specialBook(index) != Codebooks.ZERO_HCB) {
                    continue;
                }
                var eL = (double) energyL[index];
                var eR = (double) energyR[index];
                if (eL <= 0 || eR <= 0) {
                    continue;
                }
                var start = left.bandStart(index);
                var end = left.bandEnd(index);
                var dot = 0.0;
                for (var k = start; k < end; k++) {
                    dot += (double) l[k] * r[k];
                }
                var correlation = dot / Math.sqrt(eL * eR);
                if (Math.abs(correlation) < INTENSITY_CORRELATION) {
                    continue;
                }
                var sign = correlation >= 0 ? 1.0f : -1.0f;
                var combined = 0.0;
                for (var k = start; k < end; k++) {
                    var value = l[k] + sign * r[k];
                    combined += (double) value * value;
                }
                var scale = (float) Math.sqrt(eL / combined);
                for (var k = start; k < end; k++) {
                    l[k] = (l[k] + sign * r[k]) * scale;
                }
                var position = (int) Math.round(2 * StrictMath.log(eL / eR) / StrictMath.log(2));
                right.setIntensity(index, position, sign > 0);
            }
        }
    }

    /**
     * Decides M/S stereo band by band for a channel pair and converts the chosen bands.
     *
     * <p>A band is coded as mid and side when the product of its threshold-to-energy ratios in
     * M/S (with the smaller threshold for both) exceeds that in L/R.
     *
     * @param element the element index
     * @param left the left channel
     * @param right the right channel
     */
    private void decideMidSide(int element, EncoderChannel left, EncoderChannel right) {
        var used = msUsed[element];
        var l = left.grouped();
        var r = right.grouped();
        var energyL = left.energies();
        var energyR = right.energies();
        var thresholdL = left.thresholds();
        var thresholdR = right.thresholds();
        var some = false;
        var all = true;
        for (var group = 0; group < left.groupCount(); group++) {
            for (var band = 0; band < left.bandCount(); band++) {
                var index = group * EncoderChannel.MAX_BANDS + band;
                used[index] = false;
                if (band >= left.activeBands()) {
                    continue;
                }
                if (left.specialBook(index) != Codebooks.ZERO_HCB || right.specialBook(index) != Codebooks.ZERO_HCB) {
                    all = false;
                    continue;
                }
                var start = left.bandStart(index);
                var end = left.bandEnd(index);
                var mid = 0.0f;
                var side = 0.0f;
                for (var k = start; k < end; k++) {
                    var m = (l[k] + r[k]) * 0.5f;
                    var s = (l[k] - r[k]) * 0.5f;
                    mid += m * m;
                    side += s * s;
                }
                var tL = thresholdL[index];
                var tR = thresholdR[index];
                var minimum = Math.min(tL, tR);
                var lr = (tL / Math.max(energyL[index], tL)) * (tR / Math.max(energyR[index], tR));
                var ms = (minimum / Math.max(mid, minimum)) * (minimum / Math.max(side, minimum));
                if (ms > lr) {
                    used[index] = true;
                    some = true;
                    for (var k = start; k < end; k++) {
                        var a = l[k];
                        var b = r[k];
                        l[k] = (a + b) * 0.5f;
                        r[k] = (a - b) * 0.5f;
                    }
                    energyL[index] = mid;
                    energyR[index] = side;
                    thresholdL[index] = minimum;
                    thresholdR[index] = minimum;
                } else {
                    all = false;
                }
            }
        }
        msModes[element] = !some ? 0 : all ? 2 : 1;
    }

    /**
     * Returns the number of channels the bitrate is shared among, each LFE channel counting as a fifth of one.
     *
     * @return the weighted channel count
     */
    private double channelWeight() {
        var fullBand = channels - lfeChannels;
        return lfeChannels == 0 ? fullBand : fullBand + 0.2 * lfeChannels;
    }

    /**
     * Returns the bitrate of each full-band channel at a total bitrate, each LFE channel taking a fifth of one.
     *
     * <p>When every channel is an LFE channel, the result is five times the bitrate of each LFE channel, so that the
     * fifth an LFE channel codes at is its share of the total.
     *
     * @param total the bitrate of all channels in bits per second
     * @return the bitrate per full-band channel
     */
    private int channelBitrate(int total) {
        var fullBand = channels - lfeChannels;
        if (fullBand == 0) {
            return 5 * total / lfeChannels;
        }
        var fullBitrate = lfeChannels == 0 ? total : total * fullBand / channelWeight();
        return (int) (fullBitrate / fullBand);
    }

    /**
     * Changes the bitrate and the bandwidth of the frames encoded from now on.
     *
     * <p>The mean frame size restarts its exact rounding at the next frame, the bit reservoir keeps its fullness up
     * to the capacity of the new rate, and every channel retunes its bands and psychoacoustic model.
     *
     * @param newBitrate the bitrate in bits per second
     * @param bandwidth the audio bandwidth in hertz
     */
    public void retarget(int newBitrate, int bandwidth) {
        retarget(newBitrate, newBitrate, bandwidth);
    }

    /**
     * Changes the bitrate, the share of it the channel elements are tuned for and the bandwidth of the frames
     * encoded from now on.
     *
     * @param newBitrate the bitrate in bits per second, extension payloads included
     * @param newCodingBitrate the part of {@code newBitrate} the channel elements are tuned for
     * @param bandwidth the audio bandwidth in hertz
     */
    public void retarget(int newBitrate, int newCodingBitrate, int bandwidth) {
        this.bitrate = newBitrate;
        this.codingBitrate = newCodingBitrate;
        this.rateOrigin = frames;
        reservoirSize = Math.max(0, (CHANNEL_BITS * channels - meanFrameBits()) & ~7);
        reservoir = Math.min(reservoir, reservoirSize);
        var meanPe = 10.0f * frameLength * Math.min(bandwidth, sampleRate / 2) / (sampleRate / 2.0f) * channels;
        peMin = 0.8f * meanPe;
        peMax = 1.2f * meanPe;
        vbrParameter = vbrParameter(newCodingBitrate / channelWeight());
        var perChannel = channelBitrate(newCodingBitrate);
        for (var i = 0; i < channels; i++) {
            coded[i].retune(sampleRate, lfe[i] ? Math.min(bandwidth, 240) : bandwidth,
                    lfe[i] ? Math.max(perChannel / 5, 1000) : perChannel);
        }
    }

    /**
     * Returns the mean number of bits of the next frame at the configured bitrate.
     *
     * @return the bits, the exact long-term average since the bitrate took effect, rounded frame by frame
     */
    private int meanFrameBits() {
        var elapsed = frames - rateOrigin;
        var before = elapsed * frameLength * (long) bitrate / sampleRate;
        var after = (elapsed + 1) * frameLength * (long) bitrate / sampleRate;
        return (int) (after - before);
    }

    /**
     * Runs the rate control, then writes the raw data block of the analyzed frame.
     *
     * @return the block
     */
    private byte[] encodeBlock() {
        independent = !usac || frames % independencyInterval == 0;
        var mean = meanFrameBits();
        var hardLimit = vbr ? CHANNEL_BITS * channels : Math.min(CHANNEL_BITS * channels, mean + reservoir);
        var reach = 0.0f;
        var pe = 0.0f;
        for (var channel : coded) {
            reach = Math.max(reach, channel.loudnessReach());
            pe += channel.perceptualEntropy();
        }
        float parameter;
        if (vbr && evaluate(vbrParameter, reach, false) <= hardLimit - 8) {
            parameter = vbrParameter;
        } else {
            parameter = search(Math.min(hardLimit - 8, vbr ? hardLimit : desiredBits(mean, pe)), reach);
        }
        var bits = evaluate(parameter, reach, true);
        while (bits > hardLimit - 8 && parameter < 2) {
            parameter = Math.min(2, parameter + 0.05f);
            bits = evaluate(parameter, reach, true);
        }
        writer.reset();
        if (usac) {
            return writeUsacFrame(mean, independent);
        }
        writeElements();
        var used = (int) writer.bitCount() + 3;
        var target = used;
        if (!vbr) {
            var after = reservoir + mean - ((used + 7) & ~7);
            if (after > reservoirSize) {
                target = used + (after - reservoirSize);
            }
        }
        writeFill(target - used);
        writer.write(ElementId.END, 3);
        writer.alignWithZeros();
        var block = writer.toByteArray();
        if (!vbr) {
            reservoir = Math.min(reservoirSize, reservoir + mean - block.length * 8);
            if (reservoir < 0) {
                reservoir = 0;
            }
        }
        return block;
    }

    /**
     * Finds, to within a small tolerance, the smallest threshold parameter whose frame fits a
     * bit budget.
     *
     * <p>The hole-avoiding regime (parameters from -1 to 1) is searched unless even its end
     * exceeds the budget, in which case the unprotected regime (1 to 2) is. Within the regime,
     * the search brackets the answer by doubling steps away from the previous frame's parameter,
     * which is usually close, and then bisects the bracket.
     *
     * @param budget the bit budget
     * @param reach the loudness reach of the frame
     * @return the parameter, from -1 to 2
     */
    private float search(int budget, float reach) {
        float result;
        if (lastParameter <= 1) {
            result = searchRange(budget, reach, -1, 1, lastParameter);
            if (Float.isNaN(result)) {
                result = searchRange(budget, reach, UNPROTECTED, 2, UNPROTECTED);
            }
        } else if (evaluate(1, reach, false) <= budget) {
            result = searchRange(budget, reach, -1, 1, 1);
        } else {
            result = searchRange(budget, reach, UNPROTECTED, 2, lastParameter);
        }
        lastParameter = result;
        return result;
    }

    /**
     * Searches one regime of the threshold parameter.
     *
     * @param budget the bit budget
     * @param reach the loudness reach of the frame
     * @param floor the lowest parameter of the regime
     * @param ceiling the highest parameter of the regime
     * @param start the first parameter to try
     * @return the smallest fitting parameter to within {@link #SEARCH_TOLERANCE}, or NaN when
     * even the ceiling does not fit
     */
    private float searchRange(int budget, float reach, float floor, float ceiling, float start) {
        start = Math.clamp(start, floor, ceiling);
        float low;
        float high;
        var step = 0.0625f;
        if (evaluate(start, reach, false) <= budget) {
            high = start;
            low = Math.max(floor, high - step);
            while (high > floor && evaluate(low, reach, false) <= budget) {
                high = low;
                step *= 2;
                low = Math.max(floor, high - step);
            }
            if (high == floor) {
                return high;
            }
        } else {
            low = start;
            high = Math.min(ceiling, low + step);
            while (low < ceiling && evaluate(high, reach, false) > budget) {
                low = high;
                step *= 2;
                high = Math.min(ceiling, low + step);
            }
            if (low == ceiling) {
                return ceiling == 2 ? 2 : Float.NaN;
            }
        }
        while (high - low > SEARCH_TOLERANCE) {
            var middle = (low + high) / 2;
            if (evaluate(middle, reach, false) <= budget) {
                high = middle;
            } else {
                low = middle;
            }
        }
        return high;
    }

    /**
     * Quantizes every channel at a threshold parameter and returns the frame's bits.
     *
     * @param parameter the threshold parameter
     * @param reach the loudness reach of the frame
     * @param exhaustive whether to plan the sections exactly
     * @return the bits of every element and the end marker, before fill and alignment
     */
    private int evaluate(float parameter, float reach, boolean exhaustive) {
        if (usac) {
            return evaluateUsac(parameter, reach);
        }
        var bits = 3 + (metadata == null ? 0 : metadataBits);
        var channel = 0;
        for (var element = 0; element < elementTypes.length; element++) {
            if (elementTypes[element] == ElementId.CPE) {
                var left = coded[channel];
                var right = coded[channel + 1];
                var required = Math.max(left.requiredBands(), right.requiredBands());
                left.quantize(parameter, reach, required);
                right.quantize(parameter, reach, required);
                var shared = Math.max(left.maxBands(), right.maxBands());
                left.setMaxBands(shared);
                right.setMaxBands(shared);
                bits += headerBits(true) + left.infoBits() + 2;
                if (msModes[element] == 1) {
                    bits += left.groupCount() * shared;
                }
                bits += left.sideBits(true) + left.cost(exhaustive);
                bits += right.sideBits(true) + right.cost(exhaustive);
                channel += 2;
            } else {
                var single = coded[channel];
                single.quantize(parameter, reach, single.requiredBands());
                bits += headerBits(false) + single.sideBits(false) + single.cost(exhaustive);
                channel++;
            }
            bits += extensionElementBits(element);
        }
        return bits;
    }

    /**
     * Quantizes every channel at a threshold parameter and returns the bits of the USAC frame: the
     * {@code usacIndependencyFlag}, every channel element and the absent fill extension element.
     *
     * <p>With noise filling, every band below the low-pass line is transmitted, so that the decoder fills the bands
     * the quantization empties up to the bandwidth.
     *
     * @param parameter the threshold parameter
     * @param reach the loudness reach of the frame
     * @return the bits, before the fill payload and the alignment
     */
    private int evaluateUsac(float parameter, float reach) {
        var bits = 1 + 1;
        var channel = 0;
        for (var element = 0; element < elementTypes.length; element++) {
            if (elementTypes[element] == ElementId.CPE) {
                var left = coded[channel];
                var right = coded[channel + 1];
                var required = Math.max(left.requiredBands(), right.requiredBands());
                if (noiseFilling) {
                    required = Math.max(required, Math.max(left.activeBands(), right.activeBands()));
                }
                left.quantize(parameter, reach, required);
                right.quantize(parameter, reach, required);
                var shared = Math.max(left.maxBands(), right.maxBands());
                left.setMaxBands(shared);
                right.setMaxBands(shared);
                bits += 2 + 1 + 1 + left.usacInfoBits() + 1 + 2;
                if (msModes[element] == 1) {
                    bits += left.groupCount() * shared;
                }
                if (left.tnsActive() || right.tnsActive()) {
                    bits += 3 + (left.tnsActive() && right.tnsActive() ? 0 : 1);
                }
                bits += left.usacCost(noiseFilling, independent) + right.usacCost(noiseFilling, independent);
                channel += 2;
            } else {
                var single = coded[channel];
                var lfe = elementTypes[element] == ElementId.LFE;
                single.quantize(parameter, reach, noiseFilling && !lfe
                        ? Math.max(single.requiredBands(), single.activeBands()) : single.requiredBands());
                if (lfe) {
                    bits += single.usacInfoBits() + single.usacCost(false, independent);
                } else {
                    bits += 2 + single.usacInfoBits() + single.usacCost(noiseFilling, independent);
                }
                channel++;
            }
        }
        return bits;
    }

    /**
     * Writes the USAC frame of the analyzed and quantized channels, padded in constant bitrate mode with a fill
     * extension element whenever the bit reservoir would overflow, and updates the reservoir.
     *
     * @param mean the mean frame bits
     * @param independent whether the frame is independent
     * @return the access unit
     */
    private byte[] writeUsacFrame(int mean, boolean independent) {
        writer.write(independent ? 1 : 0, 1);
        var channel = 0;
        for (var element = 0; element < elementTypes.length; element++) {
            var type = elementTypes[element];
            if (type == ElementId.CPE) {
                var left = coded[channel];
                var right = coded[channel + 1];
                writer.write(0, 2);
                var tns = left.tnsActive() || right.tnsActive();
                writer.write(tns ? 1 : 0, 1);
                writer.write(1, 1);
                left.writeUsacInfo(writer);
                writer.write(1, 1);
                writer.write(msModes[element], 2);
                if (msModes[element] == 1) {
                    for (var group = 0; group < left.groupCount(); group++) {
                        for (var band = 0; band < left.maxBands(); band++) {
                            writer.write(msUsed[element][group * EncoderChannel.MAX_BANDS + band] ? 1 : 0, 1);
                        }
                    }
                }
                if (tns) {
                    writer.write(0, 1);
                    writer.write(1, 1);
                    var both = left.tnsActive() && right.tnsActive();
                    writer.write(both ? 1 : 0, 1);
                    if (!both) {
                        writer.write(right.tnsActive() ? 1 : 0, 1);
                    }
                }
                left.writeUsac(writer, true, noiseFilling, independent);
                right.writeUsac(writer, true, noiseFilling, independent);
                channel += 2;
            } else if (type == ElementId.LFE) {
                coded[channel++].writeUsac(writer, false, false, independent);
            } else {
                var single = coded[channel++];
                writer.write(0, 1);
                writer.write(single.tnsActive() ? 1 : 0, 1);
                single.writeUsac(writer, false, noiseFilling, independent);
            }
        }
        var used = (int) writer.bitCount() + 1;
        var length = -1;
        if (!vbr) {
            var after = reservoir + mean - ((used + 7) & ~7);
            var extra = after - reservoirSize;
            if (extra > 9) {
                length = (extra - 9 + 7) / 8;
                if (length >= 255) {
                    length = Math.max(255, (extra - 25 + 7) / 8);
                }
            }
        }
        if (length < 0) {
            writer.write(0, 1);
        } else {
            writer.write(1, 1);
            writer.write(0, 1);
            if (length >= 255) {
                writer.write(255, 8);
                writer.write(length - 253, 16);
            } else {
                writer.write(length, 8);
            }
            for (var i = 0; i < length; i++) {
                writer.write(0xA5, 8);
            }
        }
        writer.alignWithZeros();
        var block = writer.toByteArray();
        if (!vbr) {
            reservoir = Math.max(0, Math.min(reservoirSize, reservoir + mean - block.length * 8));
        }
        return block;
    }

    /**
     * Returns the bits ahead of an element's channel data: the element identifier and instance tag, and for a
     * channel pair the {@code common_window} flag.
     *
     * @param pair whether the element is a channel pair
     * @return the bits
     */
    private static int headerBits(boolean pair) {
        return 3 + 4 + (pair ? 1 : 0);
    }

    /**
     * Returns the bits the bit reservoir control grants the frame.
     *
     * @param mean the mean frame bits
     * @param pe the frame's perceptual entropy
     * @return the desired bits
     */
    private int desiredBits(int mean, float pe) {
        var shortFrame = false;
        for (var channel : coded) {
            shortFrame |= channel.sequence() == ChannelStream.EIGHT_SHORT_SEQUENCE;
        }
        var fill = reservoirSize == 0 ? 0 : 100f * reservoir / reservoirSize;
        float save;
        float spend;
        if (shortFrame) {
            save = interpolate(fill, 20, 75, 20, 0);
            spend = interpolate(fill, 20, 75, -5, 50);
        } else {
            save = interpolate(fill, 20, 95, 30, -5);
            spend = interpolate(fill, 20, 95, -10, 40);
        }
        var clamped = Math.clamp(pe, peMin, peMax);
        var factor = peMax > peMin ? (100 - save) + (spend + save) * (clamped - peMin) / (peMax - peMin) : 100;
        factor = Math.min(factor, 100 - 30 + 100f * reservoir / Math.max(mean, 1));
        adjustPeRange(pe);
        return (int) (mean * factor / 100);
    }

    /**
     * Interpolates linearly between two values over a clipped range.
     *
     * @param x the abscissa
     * @param low the start of the range
     * @param high the end of the range
     * @param atLow the value at the start
     * @param atHigh the value at the end
     * @return the interpolated value
     */
    private static float interpolate(float x, float low, float high, float atLow, float atHigh) {
        var clamped = Math.clamp(x, low, high);
        return atLow + (atHigh - atLow) * (clamped - low) / (high - low);
    }

    /**
     * Tracks the perceptual entropy range the reservoir control interpolates over.
     *
     * @param pe the frame's perceptual entropy
     */
    private void adjustPeRange(float pe) {
        var minDifference = pe / 6;
        if (pe > peMax) {
            var difference = pe - peMax;
            peMin += difference * 0.3f;
            peMax += difference;
        } else if (pe < peMin) {
            var difference = peMin - pe;
            peMin -= difference * 0.14f;
            peMax -= difference * 0.07f;
        } else {
            peMin += (pe - peMin) * 0.3f;
            peMax -= (peMax - pe) * 0.07f;
        }
        if (peMax - peMin < minDifference) {
            var below = Math.max(0, pe - peMin);
            var above = Math.max(0, peMax - pe);
            var sum = below + above;
            if (sum > 0) {
                peMax = pe + above * minDifference / sum;
                peMin = Math.max(0, pe - below * minDifference / sum);
            }
        }
    }

    /**
     * Writes every channel element of the frame.
     */
    private void writeElements() {
        var channel = 0;
        for (var element = 0; element < elementTypes.length; element++) {
            var type = elementTypes[element];
            writer.write(type, 3);
            writer.write(elementTags[element], 4);
            if (type == ElementId.CPE) {
                var left = coded[channel];
                var right = coded[channel + 1];
                writer.write(1, 1);
                left.writeInfo(writer);
                writer.write(msModes[element], 2);
                if (msModes[element] == 1) {
                    for (var group = 0; group < left.groupCount(); group++) {
                        for (var band = 0; band < left.maxBands(); band++) {
                            writer.write(msUsed[element][group * EncoderChannel.MAX_BANDS + band] ? 1 : 0, 1);
                        }
                    }
                }
                left.write(writer, true);
                right.write(writer, true);
                channel += 2;
            } else {
                coded[channel].write(writer, false);
                channel++;
            }
            writeExtension(element);
        }
        if (metadata != null) {
            metadata.write(writer);
        }
    }

    /**
     * Returns the bits of the fill element carrying an element's extension payload.
     *
     * @param element the element index
     * @return the bits, 0 without a payload
     */
    private int extensionElementBits(int element) {
        if (extensions[element] == null) {
            return 0;
        }
        var count = (extensionBits[element] + 7) >> 3;
        return 3 + 4 + (count >= 15 ? 8 : 0) + 8 * count;
    }

    /**
     * Writes the fill element carrying an element's extension payload, if any.
     *
     * @param element the element index
     */
    private void writeExtension(int element) {
        var payload = extensions[element];
        if (payload == null) {
            return;
        }
        var bits = extensionBits[element];
        var count = (bits + 7) >> 3;
        writer.write(ElementId.FIL, 3);
        if (count >= 15) {
            writer.write(15, 4);
            writer.write(count - 14, 8);
        } else {
            writer.write(count, 4);
        }
        var whole = bits >> 3;
        for (var i = 0; i < whole; i++) {
            writer.write(payload[i] & 0xFF, 8);
        }
        var rest = bits & 7;
        if (rest != 0) {
            writer.write((payload[whole] & 0xFF) >> (8 - rest), rest);
        }
        if (8 * count > bits) {
            writer.write(0, 8 * count - bits);
        }
    }

    /**
     * Writes fill elements carrying at least {@code bits} bits.
     *
     * <p>Each fill element holds an {@code EXT_FILL} extension payload; the elements may exceed
     * the request by less than the escape overhead of one element.
     *
     * @param bits the bits to fill
     */
    private void writeFill(int bits) {
        while (bits > 0) {
            int count;
            int size;
            if (bits <= 7 + 8 * 14) {
                count = Math.max(0, (bits - 7 + 7) / 8);
                size = 7 + 8 * count;
            } else {
                count = Math.clamp((bits - 15 + 7) / 8, 15, 269);
                size = 15 + 8 * count;
            }
            writer.write(ElementId.FIL, 3);
            if (count >= 15) {
                writer.write(15, 4);
                writer.write(count - 14, 8);
            } else {
                writer.write(count, 4);
            }
            if (count > 0) {
                writer.write(0, 8);
                for (var i = 1; i < count; i++) {
                    writer.write(0xA5, 8);
                }
            }
            bits -= size;
        }
    }

    /**
     * Returns the rate control parameter that codes at about the nominal bitrate.
     *
     * @implNote This implementation interpolates a table calibrated so that the mean bitrate of
     * synthetic speech and music at 48 kHz, coded with the automatic bandwidth, meets the nominal
     * bitrate per channel; the parameter scales every frame's thresholds with its own loudness,
     * so the quality does not depend on the level and the bitrate follows the signal's
     * complexity. The bitrate saturates above about 200 kbps per channel.
     *
     * @param channelBitrate the nominal bitrate per full-band channel
     * @return the parameter, from -1 to 2
     */
    private static float vbrParameter(double channelBitrate) {
        double[] rates = {8000, 12000, 16000, 24000, 32000, 48000, 64000, 80000, 96000, 128000, 160000, 200000};
        double[] parameters = {1.23, 1.14, 1.11, 0.187, 0.123, 0.0715, 0.040, 0.0217, 0.0137, 0.0012, -0.28, -1};
        if (channelBitrate <= rates[0]) {
            return (float) parameters[0];
        }
        for (var i = 1; i < rates.length; i++) {
            if (channelBitrate <= rates[i]) {
                var t = (channelBitrate - rates[i - 1]) / (rates[i] - rates[i - 1]);
                return (float) (parameters[i - 1] + t * (parameters[i] - parameters[i - 1]));
            }
        }
        return -1;
    }

    /**
     * Records the whole state the object carries between calls, for an encoder checkpoint.
     *
     * @return puts the object back to this time; it may be run more than once
     */
    public Runnable undo() {
        var bitrate = this.bitrate;
        var codingBitrate = this.codingBitrate;
        var rateOrigin = this.rateOrigin;
        var noiseFilling = this.noiseFilling;
        var independent = this.independent;
        var coded = new Runnable[this.coded.length];
        for (var i = 0; i < coded.length; i++) {
            coded[i] = this.coded[i] == null ? () -> { } : this.coded[i].undo();
        }
        var inputChannel = this.inputChannel == null ? null : this.inputChannel.clone();
        var lfe = this.lfe == null ? null : this.lfe.clone();
        var elementTypes = this.elementTypes == null ? null : this.elementTypes.clone();
        var elementTags = this.elementTags == null ? null : this.elementTags.clone();
        var buffers = this.buffers == null ? null : new float[this.buffers.length][];
        if (buffers != null) {
            for (var i = 0; i < buffers.length; i++) {
                buffers[i] = this.buffers[i].clone();
            }
        }
        var filled = this.filled;
        var frames = this.frames;
        var attacks = this.attacks == null ? null : this.attacks.clone();
        var attackIndexes = this.attackIndexes == null ? null : this.attackIndexes.clone();
        var attackEnergies = this.attackEnergies == null ? null : this.attackEnergies.clone();
        var nextAttacks = this.nextAttacks == null ? null : this.nextAttacks.clone();
        var nextIndexes = this.nextIndexes == null ? null : this.nextIndexes.clone();
        var nextEnergies = this.nextEnergies == null ? null : this.nextEnergies.clone();
        var previousSequences = this.previousSequences == null ? null : this.previousSequences.clone();
        var msUsed = this.msUsed == null ? null : new boolean[this.msUsed.length][];
        if (msUsed != null) {
            for (var i = 0; i < msUsed.length; i++) {
                msUsed[i] = this.msUsed[i].clone();
            }
        }
        var msModes = this.msModes == null ? null : this.msModes.clone();
        var reservoir = this.reservoir;
        var reservoirSize = this.reservoirSize;
        var peMin = this.peMin;
        var peMax = this.peMax;
        var vbrParameter = this.vbrParameter;
        var lastParameter = this.lastParameter;
        var intensityStereo = this.intensityStereo;
        var metadataBits = this.metadataBits;
        // the payloads are the caller's and are not changed: the slots are kept by reference
        var extensions = this.extensions.clone();
        var extensionBits = this.extensionBits == null ? null : this.extensionBits.clone();
        var metadata = this.metadata;
        var metadataUndo = metadata == null ? null : metadata.undo();
        return () -> {
            this.bitrate = bitrate;
            this.codingBitrate = codingBitrate;
            this.rateOrigin = rateOrigin;
            this.noiseFilling = noiseFilling;
            this.independent = independent;
            for (var undo : coded) {
                undo.run();
            }
            if (inputChannel != null) {
                System.arraycopy(inputChannel, 0, this.inputChannel, 0, inputChannel.length);
            }
            if (lfe != null) {
                System.arraycopy(lfe, 0, this.lfe, 0, lfe.length);
            }
            if (elementTypes != null) {
                System.arraycopy(elementTypes, 0, this.elementTypes, 0, elementTypes.length);
            }
            if (elementTags != null) {
                System.arraycopy(elementTags, 0, this.elementTags, 0, elementTags.length);
            }
            if (buffers != null) {
                for (var i = 0; i < buffers.length; i++) {
                    System.arraycopy(buffers[i], 0, this.buffers[i], 0, buffers[i].length);
                }
            }
            this.filled = filled;
            this.frames = frames;
            if (attacks != null) {
                System.arraycopy(attacks, 0, this.attacks, 0, attacks.length);
            }
            if (attackIndexes != null) {
                System.arraycopy(attackIndexes, 0, this.attackIndexes, 0, attackIndexes.length);
            }
            if (attackEnergies != null) {
                System.arraycopy(attackEnergies, 0, this.attackEnergies, 0, attackEnergies.length);
            }
            if (nextAttacks != null) {
                System.arraycopy(nextAttacks, 0, this.nextAttacks, 0, nextAttacks.length);
            }
            if (nextIndexes != null) {
                System.arraycopy(nextIndexes, 0, this.nextIndexes, 0, nextIndexes.length);
            }
            if (nextEnergies != null) {
                System.arraycopy(nextEnergies, 0, this.nextEnergies, 0, nextEnergies.length);
            }
            if (previousSequences != null) {
                System.arraycopy(previousSequences, 0, this.previousSequences, 0, previousSequences.length);
            }
            if (msUsed != null) {
                for (var i = 0; i < msUsed.length; i++) {
                    System.arraycopy(msUsed[i], 0, this.msUsed[i], 0, msUsed[i].length);
                }
            }
            if (msModes != null) {
                System.arraycopy(msModes, 0, this.msModes, 0, msModes.length);
            }
            this.reservoir = reservoir;
            this.reservoirSize = reservoirSize;
            this.peMin = peMin;
            this.peMax = peMax;
            this.vbrParameter = vbrParameter;
            this.lastParameter = lastParameter;
            this.intensityStereo = intensityStereo;
            this.metadataBits = metadataBits;
            System.arraycopy(extensions, 0, this.extensions, 0, extensions.length);
            if (extensionBits != null) {
                System.arraycopy(extensionBits, 0, this.extensionBits, 0, extensionBits.length);
            }
            this.metadata = metadata;
            if (metadataUndo != null) {
                metadataUndo.run();
            }
        };
    }
}

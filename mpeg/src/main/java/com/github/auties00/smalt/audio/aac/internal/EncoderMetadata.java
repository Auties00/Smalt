package com.github.auties00.smalt.audio.aac.internal;

import com.github.auties00.smalt.audio.aac.AacDynamicRangeProfile;
import com.github.auties00.smalt.audio.aac.AacMixLevel;
import com.github.auties00.smalt.audio.aac.internal.drc.UniDrcWriter;
import com.github.auties00.smalt.internal.bits.MsbBitWriter;

/**
 * Computes and writes the loudness, dynamic range control and downmix metadata an AAC encoder adds to each raw data
 * block, after its channel elements:
 * <ul>
 *   <li>a fill element with a {@code dynamic_range_info} (ISO/IEC 14496-3 subclause 4.5.2.7, extension type
 *   {@code EXT_DYNAMIC_RANGE}) for all channels and one band, holding the program reference level and the light
 *   compression gain of the frame;</li>
 *   <li>a data stream element with the MPEG-4 ancillary data of ETSI TS 101 154 (Annex C), holding the downmixing
 *   levels and the heavy compression value of the frame;</li>
 *   <li>a fill element with a {@code uniDrc()} payload (ISO/IEC 23003-4, extension type {@code EXT_UNI_DRC}) that
 *   holds the program loudness, in the first frame and then once a second.</li>
 * </ul>
 *
 * <p>The level of a frame is the power of the full-band channels of its transform window summed over the channels,
 * in dB relative to the power of a full-scale sine, shifted so that the program loudness (-31 LKFS when none is
 * declared) falls at -31 dB. The light compression gain follows the profile's gain of each frame's level at once
 * when it falls and with a time constant of one second when it rises; the heavy compression gain is the profile's
 * gain of the frame's level, lowered so that the frame's peak stays below full scale. Instances are not thread-safe.
 *
 * @implNote This implementation chooses the level measurement without frequency weighting and the release time, as
 * the AC-3 encoder does; neither is specified, and both change only the gains, never the validity of the metadata.
 */
public final class EncoderMetadata {
    /**
     * The extension type of a fill element holding a {@code dynamic_range_info}.
     */
    private static final int EXT_DYNAMIC_RANGE = 11;

    /**
     * The sync byte of the MPEG-4 ancillary data of ETSI TS 101 154.
     */
    private static final int ANCILLARY_SYNC = 0xBC;

    /**
     * The time constant of a rising light compression gain, in seconds.
     */
    private static final double RELEASE_SECONDS = 1.0;

    private final double programLoudness;

    private final double samplePeak;

    private final AacDynamicRangeProfile light;

    private final AacDynamicRangeProfile heavy;

    private final AacMixLevel centerLevel;

    private final AacMixLevel surroundLevel;

    private final int channels;

    private final boolean[] lfe;

    /**
     * The number of channels a decoder outputs, which the MPEG-D DRC configuration declares.
     */
    private final int outputChannels;

    /**
     * The number of frames between two {@code uniDrc()} payloads.
     */
    private final int loudnessPeriod;

    /**
     * The fraction of the remaining rise a light compression gain makes per frame.
     */
    private final double release;

    /**
     * The light compression gain in dB of the last frame, or {@code NaN} before the first.
     */
    private double lightGain = Double.NaN;

    /**
     * The heavy compression gain in dB of the frame analyzed last.
     */
    private double heavyGain;

    /**
     * The number of frames written.
     */
    private long frames;

    /**
     * Creates the metadata of a stream.
     *
     * @param programLoudness the program loudness in LKFS, or {@code NaN} when undeclared
     * @param samplePeak the sample peak of the program in dBFS, or {@code NaN} when unknown
     * @param light the profile of the light compression gains
     * @param heavy the profile of the heavy compression value
     * @param centerLevel the center downmix level, or {@code null} to leave the downmixing levels out
     * @param surroundLevel the surround downmix level, or {@code null} to leave the downmixing levels out
     * @param channels the number of coded channels
     * @param lfe whether each coded channel is an LFE channel
     * @param outputChannels the number of channels a decoder outputs: the coded ones, or two for parametric
     * stereo
     * @param sampleRate the sampling rate of the coded channels
     * @param frameLength the number of samples per frame of the coded channels
     */
    public EncoderMetadata(double programLoudness, double samplePeak, AacDynamicRangeProfile light,
                           AacDynamicRangeProfile heavy, AacMixLevel centerLevel, AacMixLevel surroundLevel,
                           int channels, boolean[] lfe, int outputChannels, int sampleRate, int frameLength) {
        this.programLoudness = programLoudness;
        this.samplePeak = samplePeak;
        this.light = light;
        this.heavy = heavy;
        this.centerLevel = centerLevel;
        this.surroundLevel = surroundLevel;
        this.channels = channels;
        this.lfe = lfe.clone();
        this.outputChannels = outputChannels;
        this.loudnessPeriod = Math.max(1, (int) Math.ceil(sampleRate / (double) frameLength));
        this.release = 1 - StrictMath.exp(-frameLength / (RELEASE_SECONDS * sampleRate));
    }

    /**
     * {@return whether the metadata writes anything}
     */
    public boolean active() {
        return !Double.isNaN(programLoudness) || light != AacDynamicRangeProfile.NONE
                || heavy != AacDynamicRangeProfile.NONE || centerLevel != null;
    }

    /**
     * Measures the transform window of the next frame.
     *
     * @param buffers the samples of each coded channel, from -1 to 1
     * @param length the number of samples of the window
     */
    public void analyze(float[][] buffers, int length) {
        var power = 0.0;
        var peak = 0.0;
        for (var channel = 0; channel < channels; channel++) {
            if (lfe[channel]) {
                continue;
            }
            var plane = buffers[channel];
            var sum = 0.0;
            for (var i = 0; i < length; i++) {
                var value = plane[i];
                sum += value * value;
                peak = Math.max(peak, Math.abs(value));
            }
            power += sum / length;
        }
        var shift = -31 - (Double.isNaN(programLoudness) ? -31 : programLoudness);
        var level = power > 0 ? 10 * StrictMath.log10(power / 0.5) + shift : Double.NEGATIVE_INFINITY;
        var target = level == Double.NEGATIVE_INFINITY ? light.gain(-200) : light.gain(level);
        if (Double.isNaN(lightGain) || target < lightGain) {
            lightGain = target;
        } else {
            lightGain += (target - lightGain) * release;
        }
        var heavyTarget = level == Double.NEGATIVE_INFINITY ? heavy.gain(-200) : heavy.gain(level);
        if (peak > 0) {
            heavyTarget = Math.min(heavyTarget, -20 * StrictMath.log10(peak));
        }
        heavyGain = heavyTarget;
    }

    /**
     * Returns the number of bits {@link #write} writes for the next frame.
     *
     * @return the bits
     */
    public int bits() {
        var writer = new MsbBitWriter(64);
        write(writer, false);
        return (int) writer.bitCount();
    }

    /**
     * Writes the elements of the next frame and moves on to the frame after it.
     *
     * @param writer the bit sink, at the end of the channel elements of a raw data block
     */
    public void write(MsbBitWriter writer) {
        write(writer, true);
    }

    private void write(MsbBitWriter writer, boolean advance) {
        if (!Double.isNaN(programLoudness) || light != AacDynamicRangeProfile.NONE) {
            writeDynamicRange(writer);
        }
        if (heavy != AacDynamicRangeProfile.NONE || centerLevel != null) {
            writeAncillary(writer);
        }
        if (!Double.isNaN(programLoudness) && frames % loudnessPeriod == 0) {
            var payload = new MsbBitWriter(32);
            payload.write(OutputStage.EXT_UNI_DRC, 4);
            UniDrcWriter.writeLoudness(payload, outputChannels, programLoudness, samplePeak);
            writeFill(writer, payload);
        }
        if (advance) {
            frames++;
        }
    }

    /**
     * Writes a fill element with a {@code dynamic_range_info} for every channel.
     *
     * @param writer the bit sink
     */
    private void writeDynamicRange(MsbBitWriter writer) {
        var payload = new MsbBitWriter(8);
        payload.write(EXT_DYNAMIC_RANGE, 4);
        payload.write(0, 1);
        payload.write(0, 1);
        payload.write(0, 1);
        if (Double.isNaN(programLoudness)) {
            payload.write(0, 1);
        } else {
            payload.write(1, 1);
            payload.write(Math.clamp(Math.round(-programLoudness * 4), 0, 127), 7);
            payload.write(0, 1);
        }
        var steps = Double.isNaN(lightGain) ? 0 : (int) Math.clamp(Math.round(lightGain * 4), -127, 127);
        payload.write(steps < 0 ? 1 : 0, 1);
        payload.write(Math.abs(steps), 7);
        writeFill(writer, payload);
    }

    /**
     * Writes a data stream element with the MPEG-4 ancillary data of ETSI TS 101 154.
     *
     * @param writer the bit sink
     */
    private void writeAncillary(MsbBitWriter writer) {
        var levels = centerLevel != null;
        var compression = heavy != AacDynamicRangeProfile.NONE;
        var count = 3 + (levels ? 1 : 0) + (compression ? 2 : 0);
        writer.write(ElementId.DSE, 3);
        writer.write(0, 4);
        writer.write(0, 1);
        writer.write(count, 8);
        writer.write(ANCILLARY_SYNC, 8);
        writer.write(3 << 6, 8);
        writer.write((levels ? 0x10 : 0) | (compression ? 0x04 : 0), 8);
        if (levels) {
            writer.write(0x88 | centerLevel.ordinal() << 4 | surroundLevel.ordinal(), 8);
        }
        if (compression) {
            writer.write(1, 8);
            writer.write(compressionValue(heavyGain), 8);
        }
    }

    /**
     * Returns the {@code compression_value} whose gain, {@code 48.164 - 6.0206 X - 0.4014 Y} dB for the high
     * nibble X and the low nibble Y, is closest to a gain.
     *
     * @param decibels the gain in dB
     * @return the value
     */
    static int compressionValue(double decibels) {
        var best = 0;
        var error = Double.POSITIVE_INFINITY;
        for (var value = 0; value < 256; value++) {
            var gain = 48.164 - 6.0206 * (value >> 4) - 0.4014 * (value & 15);
            if (Math.abs(gain - decibels) < error) {
                error = Math.abs(gain - decibels);
                best = value;
            }
        }
        return best;
    }

    /**
     * Writes a fill element holding an extension payload, padded with zero bits to whole bytes.
     *
     * @param writer the bit sink
     * @param payload the payload from its extension type on
     */
    private static void writeFill(MsbBitWriter writer, MsbBitWriter payload) {
        payload.alignWithZeros();
        var bytes = payload.toByteArray();
        writer.write(ElementId.FIL, 3);
        if (bytes.length >= 15) {
            writer.write(15, 4);
            writer.write(bytes.length - 14, 8);
        } else {
            writer.write(bytes.length, 4);
        }
        for (var value : bytes) {
            writer.write(value & 0xFF, 8);
        }
    }

    /**
     * Records the whole state the object carries between calls, for an encoder checkpoint.
     *
     * @return puts the object back to this time; it may be run more than once
     */
    public Runnable undo() {
        var lfe = this.lfe == null ? null : this.lfe.clone();
        var lightGain = this.lightGain;
        var heavyGain = this.heavyGain;
        var frames = this.frames;
        return () -> {
            if (lfe != null) {
                System.arraycopy(lfe, 0, this.lfe, 0, lfe.length);
            }
            this.lightGain = lightGain;
            this.heavyGain = heavyGain;
            this.frames = frames;
        };
    }
}

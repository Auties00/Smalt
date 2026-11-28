package com.github.auties00.smalt.audio.aac.internal.drc;

import com.github.auties00.smalt.internal.bits.MsbBitWriter;

import static com.github.auties00.smalt.audio.aac.internal.drc.DrcModel.MEASUREMENT_SYSTEM_BS_1770_4;
import static com.github.auties00.smalt.audio.aac.internal.drc.DrcModel.METHOD_DEFINITION_PROGRAM_LOUDNESS;
import static com.github.auties00.smalt.audio.aac.internal.drc.DrcModel.RELIABILITY_ACCURATE;

/**
 * Writes the {@code uniDrc()} payloads of ISO/IEC 23003-4 (clause 7) that carry the loudness of a program and no
 * DRC set: a {@code uniDrcConfig()} with the channel count of the base layout and nothing else, a
 * {@code loudnessInfoSet()} with one {@code loudnessInfo()} of the program loudness, measured with ITU-R BS.1770-4,
 * and its sample peak, and an empty {@code uniDrcGain()}.
 */
public final class UniDrcWriter {
    /**
     * Prevents instantiation.
     */
    private UniDrcWriter() {
        throw new AssertionError();
    }

    /**
     * Writes a {@code uniDrc()} payload with the configuration and loudness information of a program.
     *
     * @param writer the bit sink
     * @param channels the number of channels of the base layout, from 1 to 127
     * @param programLoudness the integrated loudness of the program in LKFS, from -57.75 to 6
     * @param samplePeak the sample peak of the program in dBFS, from -107.96875 to 20, or {@code NaN} when unknown
     * @throws IllegalArgumentException if a value is out of range
     */
    public static void writeLoudness(MsbBitWriter writer, int channels, double programLoudness, double samplePeak) {
        if (channels < 1 || channels > 127) {
            throw new IllegalArgumentException("channel count " + channels + " is not in [1, 127]");
        }
        writer.write(1, 1);
        writer.write(1, 1);
        writeConfig(writer, channels);
        writeLoudnessInfoSet(writer, programLoudness, samplePeak);
        writer.write(0, 1);
    }

    /**
     * Returns the {@code loudnessInfoSet()} of {@link #writeLoudnessInfoSet}, padded with zero bits to whole bytes.
     *
     * @param programLoudness the integrated loudness of the program in LKFS, from -57.75 to 6
     * @param samplePeak the sample peak of the program in dBFS, from -107.96875 to 20, or {@code NaN} when unknown
     * @return the bytes
     * @throws IllegalArgumentException if a value is out of range
     */
    public static byte[] loudnessInfoSet(double programLoudness, double samplePeak) {
        var writer = new MsbBitWriter(16);
        writeLoudnessInfoSet(writer, programLoudness, samplePeak);
        writer.alignWithZeros();
        return writer.toByteArray();
    }

    /**
     * Writes a {@code loudnessInfoSet()} (ISO/IEC 23003-4 clause 7.3) with one {@code loudnessInfo()} of the program
     * loudness, measured with ITU-R BS.1770-4, and its sample peak, for no DRC set and the base layout; the form a USAC
     * configuration carries in its {@code ID_CONFIG_EXT_LOUDNESS_INFO} extension.
     *
     * @param writer the bit sink
     * @param programLoudness the integrated loudness of the program in LKFS, from -57.75 to 6
     * @param samplePeak the sample peak of the program in dBFS, from -107.96875 to 20, or {@code NaN} when unknown
     * @throws IllegalArgumentException if a value is out of range
     */
    public static void writeLoudnessInfoSet(MsbBitWriter writer, double programLoudness, double samplePeak) {
        if (!(programLoudness >= -57.75 && programLoudness <= 6)) {
            throw new IllegalArgumentException("program loudness " + programLoudness + " is not in [-57.75, 6]");
        }
        if (!Double.isNaN(samplePeak) && !(samplePeak >= 20 - 4095 * 0.03125 && samplePeak <= 20)) {
            throw new IllegalArgumentException("sample peak " + samplePeak + " is out of range");
        }
        writer.write(0, 6);
        writer.write(1, 6);
        writer.write(0, 6);
        writer.write(0, 7);
        if (Double.isNaN(samplePeak)) {
            writer.write(0, 1);
        } else {
            writer.write(1, 1);
            writer.write(Math.clamp(Math.round((20 - samplePeak) / 0.03125), 1, 4095), 12);
        }
        writer.write(0, 1);
        writer.write(1, 4);
        writer.write(METHOD_DEFINITION_PROGRAM_LOUDNESS, 4);
        writer.write((int) Math.clamp(Math.round((programLoudness + 57.75) * 4), 0, 255), 8);
        writer.write(MEASUREMENT_SYSTEM_BS_1770_4, 4);
        writer.write(RELIABILITY_ACCURATE, 2);
        writer.write(0, 1);
    }

    /**
     * Writes a {@code uniDrcConfig()} without DRC sets, downmix instructions or extension.
     *
     * @param writer the bit sink
     * @param channels the number of channels of the base layout
     */
    private static void writeConfig(MsbBitWriter writer, int channels) {
        writer.write(0, 1);
        writer.write(0, 7);
        writer.write(0, 1);
        writer.write(0, 3);
        writer.write(0, 6);
        writer.write(channels, 7);
        writer.write(0, 1);
        writer.write(0, 1);
    }
}

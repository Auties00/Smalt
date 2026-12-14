package com.github.auties00.smalt.container.internal;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.bits.MsbBitWriter;

/**
 * Writes the {@code AudioSyncStream} frames of LOAS (ISO/IEC 14496-3 clause 1.7.2) that carry one AAC, CELP or HVXC
 * stream, one access unit per frame: the sync word {@code 0x2B7}, the 13-bit length and an {@code AudioMuxElement}
 * of one subframe of one program and layer, whose payload length is coded in the element ({@code frameLengthType} 0,
 * a buffer fullness of {@code 0xFF}, variable bitrate).
 *
 * <p>An element written with the configuration carries the {@code StreamMuxConfig}; the others set
 * {@code useSameStreamMux} and refer back to the last one. The configuration is written with {@code audioMuxVersion}
 * 0, as most readers expect, unless the {@code AudioSpecificConfig} carries data after its {@code GASpecificConfig}
 * (an explicit, backward-compatible signaling of HE-AAC), which only {@code audioMuxVersion} 1 delimits. The
 * {@code AudioSpecificConfig} must be one whose length a reader of {@code audioMuxVersion} 0 can find (see
 * {@link Latm#audioSpecificConfigBits(byte[])}).
 *
 * <p>Instances are not thread-safe.
 */
public final class LatmWriter {
    /**
     * The largest {@code AudioMuxElement}, in bytes: the 13-bit length of an {@code AudioSyncStream} frame.
     */
    public static final int MAX_ELEMENT = 8191;

    /**
     * The writer of the frames, reused from frame to frame.
     */
    private final MsbBitWriter writer = new MsbBitWriter(1024);

    /**
     * The {@code AudioSpecificConfig} in force.
     */
    private byte[] config;

    /**
     * The length of the syntax of {@link #config} that a reader parses, in bits.
     */
    private long configBits;

    /**
     * Whether {@link #config} needs {@code audioMuxVersion} 1.
     */
    private boolean version1;

    /**
     * Constructs a writer of the frames of a stream.
     *
     * @param config the {@code AudioSpecificConfig} of the stream
     * @throws MediaException.Malformed if the configuration is truncated
     * @throws MediaException.Unsupported if the configuration is not one LOAS can carry
     */
    public LatmWriter(byte[] config) throws MediaException.Malformed, MediaException.Unsupported {
        configure(config);
    }

    /**
     * Returns whether LOAS can carry an {@code AudioSpecificConfig}: one of AAC Main, Low Complexity, Scalable Sample
     * Rate or Long Term Prediction, alone or under HE-AAC or HE-AAC v2, or the base layer of a CELP, ER CELP, HVXC or
     * ER HVXC object without error protection or with the error protection tool.
     *
     * @param config the configuration
     * @return {@code true} when a reader of {@code audioMuxVersion} 0 can find its length
     */
    public static boolean canCarry(byte[] config) {
        return config != null && Latm.audioSpecificConfigBits(config) >= 0
                && Latm.audioSpecificConfigFrameSamples(config) != 0;
    }

    /**
     * Takes an {@code AudioSpecificConfig} as the one in force.
     *
     * @param config the configuration
     * @throws MediaException.Malformed if the configuration is truncated
     * @throws MediaException.Unsupported if the configuration is not one LOAS can carry
     */
    public void configure(byte[] config) throws MediaException.Malformed, MediaException.Unsupported {
        var bits = Latm.carriedConfigBits(config);
        var trailing = false;
        for (var bit = bits; bit < 8L * config.length; bit++) {
            if ((config[(int) (bit >>> 3)] >>> (7 - (bit & 7)) & 1) != 0) {
                trailing = true;
                break;
            }
        }
        this.config = config.clone();
        this.configBits = bits;
        this.version1 = trailing;
    }

    /**
     * Writes the {@code AudioSyncStream} frame of one access unit.
     *
     * @param data the access unit: a raw AAC {@code raw_data_block}, or a CELP or HVXC frame
     * @param withConfig whether the element carries the {@code StreamMuxConfig}
     * @return the frame
     * @throws MediaException.CapacityExceeded if the access unit does not fit a frame
     */
    public byte[] frame(byte[] data, boolean withConfig) throws MediaException.CapacityExceeded {
        writer.reset();
        writer.write(0, 24);
        writer.write(withConfig ? 0 : 1, 1);
        if (withConfig) {
            writeStreamMuxConfig();
        }
        var length = data.length;
        while (length >= 255) {
            writer.write(255, 8);
            length -= 255;
        }
        writer.write(length, 8);
        if (writer.isByteAligned()) {
            writer.writeBytes(data, 0, data.length);
        } else {
            for (var value : data) {
                writer.write(value & 0xFF, 8);
            }
        }
        writer.alignWithZeros();
        var bytes = writer.toByteArray();
        var element = bytes.length - 3;
        if (element > MAX_ELEMENT) {
            throw new MediaException.CapacityExceeded("an access unit of " + data.length + " bytes does not fit a"
                    + " LOAS frame");
        }
        bytes[0] = 0x56;
        bytes[1] = (byte) (0xE0 | element >>> 8);
        bytes[2] = (byte) element;
        return bytes;
    }

    /**
     * Writes the {@code StreamMuxConfig} of one program, one layer and one subframe per element (ISO/IEC 14496-3
     * clause 1.7.3.1, table 1.42).
     */
    private void writeStreamMuxConfig() {
        writer.write(version1 ? 1 : 0, 1);
        if (version1) {
            writer.write(0, 1);
            writeLatmValue(0xFF);
        }
        writer.write(1, 1);
        writer.write(0, 6);
        writer.write(0, 4);
        writer.write(0, 3);
        var bits = version1 ? 8L * config.length : configBits;
        if (version1) {
            writeLatmValue(bits);
        }
        var whole = (int) (bits >>> 3);
        for (var index = 0; index < whole; index++) {
            writer.write(config[index] & 0xFF, 8);
        }
        var rest = (int) (bits & 7);
        if (rest > 0) {
            writer.write((config[whole] & 0xFF) >>> (8 - rest), rest);
        }
        writer.write(0, 3);
        writer.write(0xFF, 8);
        writer.write(0, 1);
        writer.write(0, 1);
    }

    /**
     * Writes a {@code LatmGetValue()} field.
     *
     * @param value the value, below {@code 2^32}
     */
    private void writeLatmValue(long value) {
        var bytes = value < 1 << 8 ? 1 : value < 1 << 16 ? 2 : value < 1 << 24 ? 3 : 4;
        writer.write(bytes - 1, 2);
        writer.writeLong(value, 8 * bytes);
    }
}

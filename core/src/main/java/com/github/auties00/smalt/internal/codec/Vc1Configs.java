package com.github.auties00.smalt.internal.codec;

import java.util.Arrays;

/**
 * Reads the codec configuration of a VC-1 track (SMPTE ST 421) in the forms containers store it, and builds the
 * configurations muxers write.
 *
 * <p>A simple or main profile configuration is the 4-byte {@code STRUCT_C} of SMPTE ST 421 Annex J, or the 36-byte
 * sequence layer of Annex L that holds it (as an RCV file starts). An advanced profile configuration holds the
 * sequence header and entry point bitstream data units with their start codes, possibly after the one-byte ASF
 * binding of Annex J.
 */
public final class Vc1Configs {
    /**
     * The start code suffix of a sequence header.
     */
    private static final int SEQUENCE_HEADER = 0x0F;

    /**
     * The profile code of the advanced profile, as SMPTE RP 2025 and RP 227 number profiles.
     */
    public static final int ADVANCED = 12;

    private Vc1Configs() {
        throw new AssertionError();
    }

    /**
     * Returns the index of the first start code with a suffix in a buffer.
     *
     * @param data the bytes
     * @param from the index to search from
     * @param suffix the byte after {@code 00 00 01}
     * @return the index of the start code, or {@code -1} when there is none
     */
    private static int find(byte[] data, int from, int suffix) {
        for (var index = Math.max(from, 0); index + 3 < data.length; index++) {
            if (data[index] == 0 && data[index + 1] == 0 && data[index + 2] == 1 && (data[index + 3] & 0xFF) == suffix) {
                return index;
            }
        }
        return -1;
    }

    /**
     * Returns the sequence header and entry point of an advanced profile configuration, from the sequence header's
     * start code on.
     *
     * @param config the configuration, or {@code null}
     * @return the bitstream data units, or {@code null} when the configuration holds no sequence header
     */
    public static byte[] headers(byte[] config) {
        if (config == null) {
            return null;
        }
        var start = find(config, 0, SEQUENCE_HEADER);
        return start < 0 ? null : Arrays.copyOfRange(config, start, config.length);
    }

    /**
     * Returns the {@code STRUCT_C} of a simple or main profile configuration.
     *
     * @param config the configuration, or {@code null}
     * @return the four bytes, or {@code null} for an advanced profile configuration or one shorter than four bytes
     */
    public static byte[] structC(byte[] config) {
        if (config == null || config.length < 4 || headers(config) != null) {
            return null;
        }
        // the Annex L sequence layer: 0xC5 and the frame count, the constant 4 (little-endian), then STRUCT_C
        if (config.length >= 12 && (config[0] & 0xFF) == 0xC5 && config[4] == 4 && config[5] == 0 && config[6] == 0
                && config[7] == 0) {
            return Arrays.copyOfRange(config, 8, 12);
        }
        return Arrays.copyOf(config, 4);
    }

    /**
     * Returns the profile of a configuration as SMPTE RP 2025 and RP 227 number it: {@code 0} simple, {@code 4} main,
     * {@code 8} the Windows Media Video 9 complex profile and {@link #ADVANCED} advanced.
     *
     * @param config the configuration
     * @return the profile, or {@code -1} when the configuration is neither form
     */
    public static int profile(byte[] config) {
        var headers = headers(config);
        if (headers != null) {
            return ADVANCED;
        }
        var structC = structC(config);
        return structC == null ? -1 : (structC[0] & 0xFF) >>> 4;
    }

    /**
     * Returns the {@code LEVEL} of the sequence header of an advanced profile configuration.
     *
     * @param headers the bitstream data units from the sequence header on
     * @return the level, 0 to 4 for the defined levels
     */
    public static int level(byte[] headers) {
        return headers.length > 4 ? (headers[4] & 0x38) >>> 3 : 0;
    }

    /**
     * Returns whether the sequence header of an advanced profile configuration allows interlaced coding: its
     * {@code INTERLACE} flag, bit 41 of the header after the start code.
     *
     * @param headers the bitstream data units from the sequence header on
     * @return the flag
     */
    public static boolean interlaced(byte[] headers) {
        return headers.length > 9 && (headers[9] & 0x40) != 0;
    }

    /**
     * Returns the FourCC of a VC-1 track in a {@code BITMAPINFOHEADER}: {@code WVC1} for the advanced profile,
     * {@code WMV3} for the simple and main profiles.
     *
     * @param config the configuration
     * @return the FourCC
     */
    public static String fourCc(byte[] config) {
        return headers(config) != null ? "WVC1" : "WMV3";
    }

    /**
     * Returns whether a simple or main profile frame is an I frame, which decoding can start at: its {@code PTYPE}
     * (SMPTE ST 421 section 7.1.1.4, Tables 33 and 34), after the {@code INTERPFRM}, {@code FRMCNT} and
     * {@code RANGEREDFRM} fields that {@code STRUCT_C} enables. A frame of one byte or less is a skipped frame.
     *
     * @param structC the {@code STRUCT_C} of the track
     * @param frame the coded frame, without emulation prevention
     * @return {@code true} for an I frame
     */
    public static boolean simpleMainIntra(byte[] structC, byte[] frame) {
        if (frame.length <= 1) {
            return false;
        }
        var rangeReduction = (structC[3] & 0x80) != 0;
        var maxBFrames = (structC[3] & 0x70) >>> 4;
        var interpolation = (structC[3] & 0x02) != 0;
        var bit = (interpolation ? 1 : 0) + 2 + (rangeReduction ? 1 : 0);
        var first = bit(frame, bit);
        if (maxBFrames == 0) {
            return !first;
        }
        return !first && bit(frame, bit + 1);
    }

    /**
     * Returns a bit of a buffer, most significant first.
     *
     * @param data the bytes
     * @param index the index of the bit
     * @return the bit
     */
    private static boolean bit(byte[] data, int index) {
        return (data[index >>> 3] & (0x80 >>> (index & 7))) != 0;
    }

}

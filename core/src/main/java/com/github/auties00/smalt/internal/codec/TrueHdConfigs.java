package com.github.auties00.smalt.internal.codec;

import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.Speaker;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Reads the access unit header and the major sync of Dolby TrueHD streams, as the Dolby TrueHD bitstream format
 * defines them (the {@code format_info} of the major sync is the one an ISO base media {@code dmlp} box repeats).
 *
 * <p>An access unit starts with a 4-bit check nibble, its 12-bit length in 16-bit words and a 16-bit input timing in
 * samples; a major sync follows that header when the unit is a restart point. Its {@code format_sync} is
 * {@code 0xF8726FBA}.
 *
 * <p>Arguments are not checked; values outside the documented ranges give unspecified results.
 */
public final class TrueHdConfigs {
    /**
     * The size of an access unit header and a major sync's {@code format_sync} and {@code format_info}, in bytes.
     */
    public static final int MAJOR_SYNC_SIZE = 12;

    /**
     * The speakers of the bits of the 13-bit 8-channel presentation assignment, a pair for the bits that name a
     * pair.
     */
    private static final Speaker[][] ASSIGNMENT = {
            {Speaker.FRONT_LEFT, Speaker.FRONT_RIGHT},
            {Speaker.FRONT_CENTER},
            {Speaker.LOW_FREQUENCY},
            {Speaker.SIDE_LEFT, Speaker.SIDE_RIGHT},
            {Speaker.TOP_FRONT_LEFT, Speaker.TOP_FRONT_RIGHT},
            {Speaker.FRONT_LEFT_OF_CENTER, Speaker.FRONT_RIGHT_OF_CENTER},
            {Speaker.BACK_LEFT, Speaker.BACK_RIGHT},
            {Speaker.BACK_CENTER},
            {Speaker.TOP_CENTER},
            {Speaker.SURROUND_DIRECT_LEFT, Speaker.SURROUND_DIRECT_RIGHT},
            {Speaker.WIDE_LEFT, Speaker.WIDE_RIGHT},
            {Speaker.TOP_FRONT_CENTER},
            {Speaker.LOW_FREQUENCY_2}
    };

    /**
     * Prevents instantiation.
     */
    private TrueHdConfigs() {
        throw new AssertionError();
    }

    /**
     * Returns the sampling rate a major sync declares.
     *
     * @param data the bytes
     * @param offset the index of the unit's first byte
     * @return the rate in hertz, or 0 for a reserved code
     */
    public static int sampleRate(byte[] data, int offset) {
        return rateOfCode((data[offset + 8] & 0xFF) >> 4);
    }

    /**
     * Returns the sampling rate of a 4-bit rate code: 48, 96 and 192 kHz for 0 to 2, 44.1, 88.2 and 176.4 kHz for 8
     * to 10.
     *
     * @param code the rate code of the major sync
     * @return the rate in hertz, or 0 for a reserved code
     */
    private static int rateOfCode(int code) {
        return switch (code) {
            case 0, 1, 2 -> 48000 << code;
            case 8, 9, 10 -> 44100 << (code - 8);
            default -> 0;
        };
    }

    /**
     * Returns the channel layout a {@code format_info} declares; see {@link #layout(byte[], int)}.
     *
     * @param formatInfo the 32-bit {@code format_info} of a major sync
     * @return the layout
     */
    public static ChannelLayout layoutOfFormatInfo(int formatInfo) {
        var unit = new byte[MAJOR_SYNC_SIZE];
        unit[8] = (byte) (formatInfo >>> 24);
        unit[9] = (byte) (formatInfo >>> 16);
        unit[10] = (byte) (formatInfo >>> 8);
        unit[11] = (byte) formatInfo;
        return layout(unit, 0);
    }

    /**
     * Returns the sampling rate a {@code format_info} declares; see {@link #sampleRate(byte[], int)}.
     *
     * @param formatInfo the 32-bit {@code format_info} of a major sync
     * @return the rate in hertz, or 0 for a reserved code
     */
    public static int sampleRateOfFormatInfo(int formatInfo) {
        var unit = new byte[MAJOR_SYNC_SIZE];
        unit[8] = (byte) (formatInfo >>> 24);
        return sampleRate(unit, 0);
    }

    /**
     * Returns the channel layout of the richest presentation a major sync declares: the 8-channel presentation, or
     * the 6-channel one when that is empty, or stereo, in WAVE order.
     *
     * @param data the bytes
     * @param offset the index of the unit's first byte
     * @return the layout
     */
    public static ChannelLayout layout(byte[] data, int offset) {
        var info = (data[offset + 8] & 0xFF) << 24 | (data[offset + 9] & 0xFF) << 16 | (data[offset + 10] & 0xFF) << 8
                | data[offset + 11] & 0xFF;
        var assignment = info & 0x1FFF;
        if (assignment == 0) {
            assignment = info >>> 15 & 0x1F;
        }
        if (assignment == 0) {
            return ChannelLayout.STEREO;
        }
        var speakers = new ArrayList<Speaker>();
        for (var bit = 0; bit < ASSIGNMENT.length; bit++) {
            if ((assignment >>> bit & 1) != 0) {
                speakers.addAll(List.of(ASSIGNMENT[bit]));
            }
        }
        speakers.sort(Comparator.comparingInt(speaker -> speaker == Speaker.UNKNOWN ? Integer.MAX_VALUE
                : speaker.ordinal()));
        return new ChannelLayout(speakers);
    }
}

/* Ports libopus 1.6.1 (silk/control.h). Copyright Skype Limited; BSD 3-Clause License. Modified for Smalt. */
package com.github.auties00.smalt.audio.opus.internal.silk;

/**
 * Carries the parameters the Opus layer passes to {@link SilkDecoder#decode} and the status it
 * reads back.
 *
 * @implNote This implementation keeps the libopus field names.
 */
public final class SilkDecControl {
    /**
     * The number of output channels, 1 or 2 (input).
     */
    public int nChannelsAPI;

    /**
     * The number of coded channels, 1 or 2 (input).
     */
    public int nChannelsInternal;

    /**
     * The output sampling rate in Hz: 8000, 12000, 16000, 24000, 32000, 44100 or 48000 (input).
     */
    public int API_sampleRate;

    /**
     * The internal sampling rate in Hz: 8000, 12000 or 16000 (input).
     */
    public int internalSampleRate;

    /**
     * The duration of the packet in milliseconds: 10, 20, 40 or 60 (input).
     */
    public int payloadSize_ms;

    /**
     * The pitch lag of the previous frame in samples at 48 kHz, or zero when unvoiced (output).
     */
    public int prevPitchLag;

    /**
     * Whether the deep PLC conceals lost 16 kHz frames on its own, without queued DRED features (input).
     */
    public boolean enable_deep_plc;

    /**
     * The OSCE method of the decoder, one of the {@code Osce.METHOD_*} constants (input).
     */
    public int osce_method;

    /**
     * Whether the Opus layer may extend 16 kHz SILK speech to 48 kHz with the OSCE bandwidth extension
     * ({@code OPUS_SET_OSCE_BWE}).
     */
    public boolean enable_osce_bwe;

    /**
     * The mode of the frame, one of the {@code OsceBwe.MODE_*} constants: {@code MODE_SILK_BBWE} has the SILK
     * decoder extend its output instead of resampling it (input).
     */
    public int osce_extended_mode;

    /**
     * The mode of the previous frame, one of the {@code OsceBwe.MODE_*} constants or zero before the first one; the
     * SILK decoder copies {@link #osce_extended_mode} into it after each frame, the Opus layer sets it after a CELT
     * frame.
     */
    public int prev_osce_extended_mode;

    /**
     * Creates zeroed controls.
     */
    public SilkDecControl() {
    }
}

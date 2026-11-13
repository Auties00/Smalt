package com.github.auties00.smalt.audio.opus;

import com.github.auties00.smalt.audio.opus.internal.OpusDefines;

/**
 * The tuning of an {@link OpusEncoder}, which biases its mode and bandwidth decisions.
 *
 * <p>The application is fixed when the encoder is created.
 */
public enum OpusApplication {
    /**
     * Speech tuning, which favors SILK and high-pass filters the input.
     */
    VOIP(OpusDefines.OPUS_APPLICATION_VOIP),

    /**
     * General audio tuning, which favors fidelity to the input.
     */
    AUDIO(OpusDefines.OPUS_APPLICATION_AUDIO),

    /**
     * CELT-only coding, for the lowest algorithmic delay.
     */
    RESTRICTED_LOWDELAY(OpusDefines.OPUS_APPLICATION_RESTRICTED_LOWDELAY),

    /**
     * SILK-only coding (libopus 1.6): every packet is SILK at narrowband to wideband, so packets of 10 ms or more
     * only, and the encoder never codes CELT, not even the redundant frames of a bandwidth switch.
     */
    RESTRICTED_SILK(OpusDefines.OPUS_APPLICATION_RESTRICTED_SILK),

    /**
     * CELT-only coding (libopus 1.6), like {@link #RESTRICTED_LOWDELAY} with the same 2.5 ms look-ahead, for
     * encoders that never need SILK.
     */
    RESTRICTED_CELT(OpusDefines.OPUS_APPLICATION_RESTRICTED_CELT);

    private final int code;

    OpusApplication(int code) {
        this.code = code;
    }

    /**
     * {@return the {@code OPUS_APPLICATION_*} code of this application}
     */
    int code() {
        return code;
    }
}

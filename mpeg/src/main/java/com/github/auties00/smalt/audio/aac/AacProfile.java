package com.github.auties00.smalt.audio.aac;

/**
 * Selects the MPEG-4 audio object type an {@link AacEncoder} produces.
 */
public enum AacProfile {
    /**
     * AAC Low Complexity, audio object type 2: the full band coded by the AAC core at the input rate.
     */
    LC,

    /**
     * HE-AAC (HE-AAC v1), audio object type 5: an AAC Low Complexity core at half the input rate, the band above
     * its crossover reconstructed by spectral band replication.
     */
    HE,

    /**
     * HE-AAC v2, audio object type 29: HE-AAC of a mono downmix of a stereo input, the stereo image restored by
     * parametric stereo.
     */
    HE_V2,

    /**
     * USAC, audio object type 42 (ISO/IEC 23003-3): the unified speech and audio coding core of xHE-AAC, frames of
     * 1024 samples coded with its frequency domain coder, whose quantized spectra a context-adaptive arithmetic coder
     * codes, without spectral band replication.
     */
    USAC
}

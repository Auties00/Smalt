package com.github.auties00.smalt.audio.aac;

/**
 * Enumerates the output channel configurations an {@link AacDecoder} can mix a multichannel program down to.
 *
 * <p>The stereo downmix follows the metadata of the stream, in this order of preference: the downmixing levels of
 * the MPEG-4 ancillary data of ETSI TS 101 154 (Annex C) carried in a data stream element (ISO/IEC 14496-3 as
 * amended by Amd. 4, with its extended levels, global gains and LFE level), then the {@code matrix_mixdown_idx} of
 * a program configuration element (ISO/IEC 14496-3 subclause 4.5.1.2.2, which applies to a 3/2 program), then the
 * default levels of -3 dB. A layout with no more channels than the downmix keeps its channels.
 */
public enum AacDownmix {
    /**
     * Outputs every decoded channel.
     */
    NONE,

    /**
     * Outputs one channel: the sum of the left and right channels of the stereo downmix.
     */
    MONO,

    /**
     * Outputs a conventional stereo (Lo/Ro) downmix.
     */
    STEREO
}

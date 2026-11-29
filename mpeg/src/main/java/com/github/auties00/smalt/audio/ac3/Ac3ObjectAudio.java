package com.github.auties00.smalt.audio.ac3;

/**
 * Enumerates what an {@link Ac3Decoder} outputs for an E-AC-3 program with object audio (Dolby Atmos joint object
 * coding, ETSI TS 103 420).
 *
 * <p>Object audio rides on a backward compatible channel bed: a 5.1, 7.1 or 5.1.2 downmix of the objects, plus side
 * information that reconstructs the objects from it (joint object coding) and the metadata that places them in the
 * room (object audio metadata).
 */
public enum Ac3ObjectAudio {
    /**
     * Outputs the channel bed, as a decoder of ETSI TS 102 366 alone does: the objects are neither reconstructed
     * nor rendered.
     */
    BED,

    /**
     * Outputs the object essences, as the decoder interface of ETSI TS 103 420 clause 4.4 defines them: one channel
     * per object, in the order of the object audio metadata, with {@link Ac3Decoder#objectUpdates()} describing
     * where each object is.
     */
    OBJECTS,

    /**
     * Renders the objects onto the loudspeakers of {@link Ac3DecoderOptions#objectLayout()}, through the
     * conversion of the metadata to the Audio Definition Model of ETSI TS 103 420 Annex B and the object renderer
     * of Recommendation ITU-R BS.2127.
     */
    RENDERED
}

package com.github.auties00.smalt.audio.ac3;

import com.github.auties00.smalt.container.matroska.MatroskaMuxer;
import com.github.auties00.smalt.track.Codec;
import java.io.IOException;

/**
 * Carries a raw AC-3 or E-AC-3 stream (a vector or an encoder's output) in Matroska, the container the I/O behavior
 * harness reads it through: Smalt reads no raw AC-3 or E-AC-3 files.
 */
public final class Ac3Matroska {
    private Ac3Matroska() {
    }

    /**
     * Muxes a raw stream into Matroska, one access unit per block (an AC-3 frame, or an independent E-AC-3 frame
     * with its dependent substreams), the track declaring the sample rate and the channel layout the decoder outputs.
     *
     * @param stream the raw AC-3 or E-AC-3 stream
     * @return the Matroska file
     */
    public static byte[] of(byte[] stream) throws Exception {
        var codec = ((stream[5] & 0xFF) >> 3) > 10 ? Codec.EAC3 : Codec.AC3;
        var decoded = Ac3TestSupport.decode(stream, Ac3DecoderOptions.defaults());
        return Ac3ContainersTest.mux(Ac3ContainersTest.track(codec, decoded.sampleRate(), decoded.layout()),
                Ac3ContainersTest.units(stream), MatroskaMuxer::new);
    }
}

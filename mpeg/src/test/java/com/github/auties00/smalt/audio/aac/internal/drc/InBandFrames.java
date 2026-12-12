package com.github.auties00.smalt.audio.aac.internal.drc;

import com.github.auties00.smalt.audio.aac.internal.AacBitReader;
import com.github.auties00.smalt.exception.MediaException;

import java.util.ArrayList;
import java.util.List;

/**
 * Splits an in-band MPEG-D DRC bit stream of the ISO/IEC 23003-4 conformance (the {@code uniDrc()} payloads of
 * consecutive frames, without byte alignment between them) into the payload of each frame, by running the decoder
 * over it.
 */
public final class InBandFrames {
    /**
     * The payload of one frame.
     *
     * @param data the payload bits, from the most significant bit of the first byte
     * @param bits the number of payload bits
     */
    public record Payload(byte[] data, int bits) {
    }

    private InBandFrames() {
    }

    /**
     * Splits a stream.
     *
     * @param stream the in-band bit stream
     * @param sampleRate the sampling rate of its audio
     * @param channels the channel count of its audio
     * @param frameSize the DRC frame size
     * @return the payload of each frame, in order
     */
    public static List<Payload> split(byte[] stream, int sampleRate, int channels, int frameSize)
            throws MediaException.Malformed {
        var decoder = MpegDrcDecoder.inBand(sampleRate, channels, frameSize, DrcModel.DELAY_MODE_REGULAR_DELAY, null);
        var reader = new AacBitReader(stream);
        var audio = new float[channels][frameSize];
        var payloads = new ArrayList<Payload>();
        while (reader.bitsLeft() >= 8) {
            var start = reader.bitPosition();
            try {
                decoder.processInBand(audio, reader);
            } catch (MediaException.Malformed exception) {
                break;
            }
            var end = reader.bitPosition();
            var bits = (int) (end - start);
            var data = new byte[(bits + 7) >> 3];
            for (var i = 0; i < bits; i++) {
                var index = start + i;
                if ((stream[(int) (index >> 3)] & (0x80 >>> (index & 7))) != 0) {
                    data[i >> 3] |= (byte) (0x80 >>> (i & 7));
                }
            }
            payloads.add(new Payload(data, bits));
        }
        return payloads;
    }
}

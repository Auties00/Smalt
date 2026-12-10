package com.github.auties00.smalt.audio;

import com.github.auties00.smalt.audio.pcm.PcmEncoder;
import com.github.auties00.smalt.audio.pcm.PcmEncoderOptions;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Covers the codec-neutral real-time additions to the audio codec interfaces: a decoder that does not override
 * {@link AudioDecoder#conceal(int)} reports no concealment and rejects the call as an unsupported operation, as it does
 * a poll of an exact form it lacks, and an encoder that does not override {@link AudioEncoder#setTargetBitrate(long)}
 * rejects a bitrate change as unsupported, as {@code VideoEncoder} does.
 */
class RealtimeAudioApiTest {
    /** A decoder that implements only the abstract methods. */
    private static final class PlainDecoder implements AudioDecoder {
        @Override
        public int sampleRate() {
            return 8000;
        }

        @Override
        public ChannelLayout layout() {
            return ChannelLayout.MONO;
        }

        @Override
        public void decode(Packet packet) {
        }

        @Override
        public AudioBuffer poll() {
            return null;
        }

        @Override
        public void finish() {
        }
    }

    @Test
    @DisplayName("a decoder without concealment reports none and rejects conceal as unsupported")
    void decoderDefault() {
        var decoder = new PlainDecoder();
        assertFalse(decoder.supportsConcealment());
        assertThrows(UnsupportedOperationException.class, () -> decoder.conceal(160));
        assertThrows(UnsupportedOperationException.class, decoder::pollIntegers);
        assertThrows(UnsupportedOperationException.class, decoder::pollDoubles);
    }

    @Test
    @DisplayName("an encoder without live retargeting rejects setTargetBitrate as unsupported")
    void encoderDefault() {
        try (var encoder = new PcmEncoder(PcmEncoderOptions.of(Codec.PCM_S16LE, 8000, ChannelLayout.MONO))) {
            var failure = assertThrows(MediaException.Unsupported.Feature.class, () -> encoder.setTargetBitrate(64_000));
            assertEquals("bitrate change", failure.feature());
        }
    }
}

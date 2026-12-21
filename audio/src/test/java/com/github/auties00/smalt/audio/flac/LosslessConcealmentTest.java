package com.github.auties00.smalt.audio.flac;

import com.github.auties00.smalt.audio.AudioDecoder;
import com.github.auties00.smalt.audio.AudioEncoder;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.alac.AlacDecoder;
import com.github.auties00.smalt.audio.alac.AlacEncoder;
import com.github.auties00.smalt.audio.alac.AlacEncoderOptions;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.audio.PacketLoss;
import com.github.auties00.smalt.track.AudioTrack;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks the waveform substitution concealment of the FLAC and ALAC decoders: the span is produced exactly, the
 * repetition of the last pitch periods joins the signal without clicks, and the packets after the one that follows
 * a loss decode bit for bit as without the loss.
 */
class LosslessConcealmentTest {
    static void check(AudioEncoder encoder, Throwing.Function<AudioTrack, AudioDecoder> decoders, double seconds)
            throws Exception {
        PacketLoss.Encoded encoded;
        try (encoder) {
            encoded = PacketLoss.encode(encoder, PacketLoss.signal(encoder.sampleRate(), encoder.layout().channels(),
                    seconds));
        }
        var packets = encoded.packets();
        // the first 10 ms repeat the last pitch period at full gain, so they keep the level of the signal
        var bounds = new PacketLoss.Bounds(true, 2.0, 6, encoded.track().sampleRate() / 100, 10, 1, 200);
        for (var lost : List.of(PacketLoss.bursts(5, 1, 12, 2), PacketLoss.random(packets.size(), packets.size(), 15,
                1.5, 2, 3))) {
            PacketLoss.assertConceals(() -> decoders.apply(encoded.track()), packets, lost, bounds);
        }
    }

    @ParameterizedTest(name = "FLAC {0} Hz {1} channels {2} bits, blocks of {3}")
    @CsvSource({"44100, 2, 16, 1152", "48000, 1, 24, 4096", "16000, 1, 16, 320", "96000, 2, 24, 2048"})
    @DisplayName("conceals FLAC blocks")
    void flac(int rate, int channels, int bits, int blockSize) throws Exception {
        var options = FlacEncoderOptions.of(rate, ChannelLayout.defaultFor(channels), bits).toBuilder()
                .blockSize(blockSize).build();
        check(new FlacEncoder(options), FlacDecoder::new, 3);
    }

    @ParameterizedTest(name = "ALAC {0} Hz {1} channels {2} bits, frames of {3}")
    @CsvSource({"44100, 2, 16, 4096", "48000, 1, 24, 1024"})
    @DisplayName("conceals ALAC frames")
    void alac(int rate, int channels, int bits, int frameLength) throws Exception {
        var options = AlacEncoderOptions.of(rate, ChannelLayout.defaultFor(channels), bits).toBuilder()
                .frameLength(frameLength).build();
        check(new AlacEncoder(options), AlacDecoder::new, 4);
    }

    @Test
    @DisplayName("conceals with silence before the first FLAC block, in the declared format")
    void beforeFirst() throws Exception {
        PacketLoss.Encoded encoded;
        try (var encoder = new FlacEncoder(FlacEncoderOptions.of(22050, ChannelLayout.STEREO, 16))) {
            encoded = PacketLoss.encode(encoder, PacketLoss.signal(22050, 2, 0.3));
        }
        var decoder = new FlacDecoder(encoded.track());
        var handed = new int[1];
        assertEquals(5000, Codecs.conceal(decoder, 5000, buffer -> {
            assertEquals(22050, buffer.sampleRate());
            assertEquals(2, buffer.channels());
            handed[0] += buffer.frames();
            for (var i = 0; i < buffer.frames(); i++) {
                assertEquals(0, buffer.plane(1)[i]);
            }
        }));
        assertEquals(5000, handed[0]);
        assertTrue(decoder.supportsConcealment());
    }

    /**
     * Decodes the first packets through one output, conceals a span and returns the concealed float samples.
     *
     * @param output 0 for floats, 1 for integers, 2 for doubles
     */
    static float[] concealAfter(AudioDecoder decoder, List<com.github.auties00.smalt.track.Packet> packets, int output,
            int lost) throws Exception {
        try (decoder) {
            for (var packet : packets) {
                decoder.decode(packet);
                switch (output) {
                    case 0 -> {
                        while (decoder.poll() != null) {
                            // drained
                        }
                    }
                    case 1 -> {
                        while (decoder.pollIntegers() != null) {
                            // drained
                        }
                    }
                    default -> {
                        while (decoder.pollDoubles() != null) {
                            // drained
                        }
                    }
                }
            }
            var concealed = new ArrayList<Float>();
            Codecs.conceal(decoder, lost, buffer -> {
                for (var i = 0; i < buffer.frames(); i++) {
                    concealed.add(buffer.plane(0)[i]);
                }
            });
            var samples = new float[concealed.size()];
            for (var i = 0; i < samples.length; i++) {
                samples[i] = concealed.get(i);
            }
            return samples;
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"flac", "alac"})
    @DisplayName("conceals a loss as smoothly after integer and double output as after float output")
    void exactOutputHistory(String codec) throws Exception {
        PacketLoss.Encoded encoded;
        var signal = PacketLoss.signal(44100, 2, 0.5);
        try (var encoder = codec.equals("flac")
                ? new FlacEncoder(FlacEncoderOptions.of(44100, ChannelLayout.STEREO, 16))
                : (AudioEncoder) new AlacEncoder(AlacEncoderOptions.of(44100, ChannelLayout.STEREO, 16))) {
            encoded = PacketLoss.encode(encoder, signal);
        }
        Throwing.Supplier<AudioDecoder> decoders = () -> codec.equals("flac")
                ? new FlacDecoder(encoded.track()) : new AlacDecoder(encoded.track());
        var packets = encoded.packets().subList(0, 4);
        var floats = concealAfter(decoders.get(), packets, 0, 2000);
        assertTrue(PacketLoss.energy(new float[][]{floats}, 0, 441) > 0, "the float-driven concealment is silent");
        assertArrayEquals(floats, concealAfter(decoders.get(), packets, 1, 2000), "after integer output");
        assertArrayEquals(floats, concealAfter(decoders.get(), packets, 2, 2000), "after double output");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"flac", "alac"})
    @DisplayName("keeps the integer output after a loss exact")
    void exactOutputAfterLoss(String codec) throws Exception {
        PacketLoss.Encoded encoded;
        var signal = PacketLoss.signal(44100, 1, 0.5);
        try (var encoder = codec.equals("flac")
                ? new FlacEncoder(FlacEncoderOptions.of(44100, ChannelLayout.MONO, 16))
                : (AudioEncoder) new AlacEncoder(AlacEncoderOptions.of(44100, ChannelLayout.MONO, 16))) {
            encoded = PacketLoss.encode(encoder, signal);
        }
        Throwing.Supplier<AudioDecoder> decoders = () -> codec.equals("flac")
                ? new FlacDecoder(encoded.track()) : new AlacDecoder(encoded.track());
        var packets = encoded.packets();
        int[] reference;
        try (var decoder = decoders.get()) {
            decoder.decode(packets.get(3));
            var block = decoder.pollIntegers();
            reference = Arrays.copyOf(block.plane(0), block.frames());
        }
        try (var decoder = decoders.get()) {
            for (var i = 0; i < 2; i++) {
                decoder.decode(packets.get(i));
                while (decoder.pollIntegers() != null) {
                    // drained
                }
            }
            Codecs.conceal(decoder, 1000, _ -> {
            });
            decoder.decode(packets.get(3));
            var block = decoder.pollIntegers();
            assertArrayEquals(reference, Arrays.copyOf(block.plane(0), block.frames()));
        }
    }
}

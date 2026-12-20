package com.github.auties00.smalt.audio.pcm;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.testkit.EncoderCheckpointChecks;
import com.github.auties00.smalt.track.Codec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * The checkpoint of the PCM encoder, which a writer takes to give an interrupted finish back whole: with dither its
 * random generators and noise-shaping errors are part of it, so a restored encoder dithers the same samples to the
 * same codes again.
 */
@DisplayName("PCM encoder checkpoints")
final class PcmEncoderCheckpointTest {
    private static final int RATE = 44_100;

    private static final int BLOCK = 1500;

    static Stream<Arguments> encoders() {
        return Stream.of(Arguments.of(Codec.PCM_S16LE, PcmDither.NONE),
                Arguments.of(Codec.PCM_S16LE, PcmDither.TRIANGULAR),
                Arguments.of(Codec.PCM_S16BE, PcmDither.TRIANGULAR_HIGH_PASS),
                Arguments.of(Codec.PCM_S24LE, PcmDither.TRIANGULAR_HIGH_PASS),
                Arguments.of(Codec.PCM_U8, PcmDither.TRIANGULAR),
                Arguments.of(Codec.PCM_F32LE, PcmDither.TRIANGULAR));
    }

    private static PcmEncoderOptions options(Codec codec, PcmDither dither) {
        return PcmEncoderOptions.builder().codec(codec).format(RATE, ChannelLayout.STEREO).framesPerPacket(1024)
                .dither(dither).build();
    }

    @ParameterizedTest(name = "{0}, dither {1}")
    @MethodSource("encoders")
    @DisplayName("a checkpoint takes a finish back, more than once, and the encoder goes on as if never finished")
    void checkpoint(Codec codec, PcmDither dither) throws Throwable {
        EncoderCheckpointChecks.assertCheckpoint(codec + " " + dither, new EncoderCheckpointChecks.Driver<PcmEncoder>(
                () -> new PcmEncoder(options(codec, dither)), encoder -> feed(encoder, 0, 3),
                encoder -> feed(encoder, 3, 2), PcmEncoder::finish, PcmEncoder::poll, PcmEncoder::codecConfig));
    }

    @Test
    @DisplayName("dither changes the codes, so the checkpoint has random state to keep")
    void ditherIsStateful() throws Exception {
        assertFalse(Arrays.equals(encode(PcmDither.NONE), encode(PcmDither.TRIANGULAR)));
    }

    private static byte[] encode(PcmDither dither) throws Exception {
        var encoder = new PcmEncoder(options(Codec.PCM_S16LE, dither));
        feed(encoder, 0, 2);
        encoder.finish();
        List<byte[]> parts = new ArrayList<>();
        var size = 0;
        for (var packet = encoder.poll(); packet != null; packet = encoder.poll()) {
            parts.add(packet.data().clone());
            size += packet.data().length;
        }
        var all = new byte[size];
        var at = 0;
        for (var part : parts) {
            System.arraycopy(part, 0, all, at, part.length);
            at += part.length;
        }
        return all;
    }

    private static void feed(PcmEncoder encoder, int first, int count) throws InterruptedException {
        for (var index = first; index < first + count; index++) {
            var planes = new float[2][BLOCK];
            for (var channel = 0; channel < 2; channel++) {
                for (var frame = 0; frame < BLOCK; frame++) {
                    var time = frame + (long) index * BLOCK;
                    // a quiet tone, whose low bits the dither decides
                    planes[channel][frame] = (float) (0.001 * Math.sin(time * (0.01 + 0.003 * channel)));
                }
            }
            encoder.encode(new AudioBuffer(ChannelLayout.STEREO, RATE, planes, BLOCK));
        }
    }
}

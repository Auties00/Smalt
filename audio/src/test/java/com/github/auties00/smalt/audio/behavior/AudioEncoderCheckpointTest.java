package com.github.auties00.smalt.audio.behavior;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.AudioEncoder;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.alac.AlacEncoder;
import com.github.auties00.smalt.audio.alac.AlacEncoderOptions;
import com.github.auties00.smalt.audio.flac.FlacEncoder;
import com.github.auties00.smalt.audio.flac.FlacEncoderOptions;
import com.github.auties00.smalt.audio.mp3.Mp3Encoder;
import com.github.auties00.smalt.audio.opus.OpusEncoder;
import com.github.auties00.smalt.audio.opus.OpusEncoderOptions;
import com.github.auties00.smalt.audio.vorbis.VorbisEncoder;
import com.github.auties00.smalt.audio.vorbis.VorbisEncoderOptions;
import com.github.auties00.smalt.testkit.EncoderCheckpointChecks;
import com.github.auties00.smalt.testkit.Throwing;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

/**
 * The internal checkpoints of the audio encoders, through which an audio writer takes an interrupted finish back
 * whole: a finish taken back and made again gives the same packets, and an encoder taken back goes on as if it had
 * never finished.
 */
@DisplayName("audio encoder checkpoints")
final class AudioEncoderCheckpointTest {
    /**
     * The frames of one block of input, a size no encoder's frame divides, so samples stay buffered.
     */
    private static final int BLOCK = 3001;

    static Stream<Arguments> encoders() {
        return Stream.of(
                Arguments.of("FLAC", (Throwing.Supplier<AudioEncoder>) FlacEncoder::new),
                Arguments.of("FLAC loose mid-side",
                        (Throwing.Supplier<AudioEncoder>) () -> new FlacEncoder(FlacEncoderOptions.ofCompressionLevel(1))),
                Arguments.of("FLAC level 8",
                        (Throwing.Supplier<AudioEncoder>) () -> new FlacEncoder(FlacEncoderOptions.ofCompressionLevel(8))),
                Arguments.of("ALAC", (Throwing.Supplier<AudioEncoder>) AlacEncoder::new),
                Arguments.of("ALAC fast",
                        (Throwing.Supplier<AudioEncoder>) () -> new AlacEncoder(AlacEncoderOptions.forSpeed())),
                Arguments.of("MP3", (Throwing.Supplier<AudioEncoder>) Mp3Encoder::new),
                Arguments.of("Vorbis", (Throwing.Supplier<AudioEncoder>) VorbisEncoder::new),
                Arguments.of("Vorbis bitrate limits", (Throwing.Supplier<AudioEncoder>)
                        () -> new VorbisEncoder(VorbisEncoderOptions.ofBitrateLimits(64_000, 128_000))),
                Arguments.of("Vorbis average bitrate", (Throwing.Supplier<AudioEncoder>)
                        () -> new VorbisEncoder(VorbisEncoderOptions.ofAverageBitrate(96_000))),
                Arguments.of("Opus", (Throwing.Supplier<AudioEncoder>) OpusEncoder::new),
                Arguments.of("Opus speech", (Throwing.Supplier<AudioEncoder>)
                        () -> new OpusEncoder(OpusEncoderOptions.forSpeech(16_000))),
                Arguments.of("Opus VoIP with FEC", (Throwing.Supplier<AudioEncoder>)
                        () -> new OpusEncoder(OpusEncoderOptions.forVoip(48_000, 2).toBuilder().inbandFec(true)
                                .packetLossPercent(10).build())),
                Arguments.of("Opus DRED", (Throwing.Supplier<AudioEncoder>)
                        () -> new OpusEncoder(OpusEncoderOptions.forSpeech(24_000).toBuilder()
                                .dredDurationMillis(100).build())),
                Arguments.of("Opus 5.1", (Throwing.Supplier<AudioEncoder>)
                        () -> new OpusEncoder(OpusEncoderOptions.builder()
                                .format(48_000, ChannelLayout.SURROUND_5_1).build())));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("encoders")
    @DisplayName("a checkpoint takes a finish back, more than once, and the encoder goes on as if never finished")
    void checkpoint(String name, Throwing.Supplier<AudioEncoder> factory) throws Throwable {
        EncoderCheckpointChecks.assertCheckpoint(name, new EncoderCheckpointChecks.Driver<>(factory,
                encoder -> feed(encoder, 0, 3), encoder -> feed(encoder, 3, 2), AudioEncoder::finish,
                AudioEncoder::poll, AudioEncoder::codecConfig));
    }

    /**
     * Encodes blocks of a signal that differs with the block, without polling.
     *
     * @param encoder the encoder
     * @param first the index of the first block
     * @param count the number of blocks
     * @throws InterruptedException never: the thread is not interrupted
     */
    static void feed(AudioEncoder encoder, int first, int count) throws InterruptedException {
        var layout = encoder.layout();
        var channels = layout.channels();
        for (var index = first; index < first + count; index++) {
            var planes = new float[channels][BLOCK];
            for (var channel = 0; channel < channels; channel++) {
                for (var frame = 0; frame < BLOCK; frame++) {
                    var time = frame + (long) index * BLOCK;
                    planes[channel][frame] = (float) (0.4 * Math.sin(time * (0.013 + 0.007 * channel))
                            + 0.1 * Math.sin(time * 0.31 + index));
                }
            }
            encoder.encode(new AudioBuffer(layout, encoder.sampleRate(), planes, BLOCK));
        }
    }
}

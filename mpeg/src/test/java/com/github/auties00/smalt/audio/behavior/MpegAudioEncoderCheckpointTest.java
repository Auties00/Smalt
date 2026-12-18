package com.github.auties00.smalt.audio.behavior;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.AudioEncoder;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.aac.AacBitrateMode;
import com.github.auties00.smalt.audio.aac.AacDynamicRangeProfile;
import com.github.auties00.smalt.audio.aac.AacEncoder;
import com.github.auties00.smalt.audio.aac.AacEncoderOptions;
import com.github.auties00.smalt.audio.aac.AacProfile;
import com.github.auties00.smalt.audio.ac3.Ac3DynamicRangeProfile;
import com.github.auties00.smalt.audio.amr.AmrEncoder;
import com.github.auties00.smalt.audio.amr.AmrEncoderOptions;
import com.github.auties00.smalt.audio.amr.AmrVad;
import com.github.auties00.smalt.audio.ac3.Ac3Encoder;
import com.github.auties00.smalt.audio.ac3.Ac3EncoderOptions;
import com.github.auties00.smalt.audio.ac3.Ac3Metadata;
import com.github.auties00.smalt.audio.ac3.Eac3Encoder;
import com.github.auties00.smalt.audio.ac3.Eac3EncoderOptions;
import com.github.auties00.smalt.testkit.EncoderCheckpointChecks;
import com.github.auties00.smalt.testkit.Throwing;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

/**
 * The checkpoints of the audio encoders of this module, which a writer takes to give an interrupted finish back
 * whole: a restored encoder finishes again to the same packets and, given more input instead, codes the stream of an
 * encoder that never finished.
 */
@DisplayName("mpeg audio encoder checkpoints")
final class MpegAudioEncoderCheckpointTest {
    private static final int BLOCK = 3001;

    static Stream<Arguments> encoders() {
        return Stream.of(
                Arguments.of("AC-3", (Throwing.Supplier<AudioEncoder>) () -> new Ac3Encoder(Ac3EncoderOptions.defaults())),
                Arguments.of("AC-3 5.1", (Throwing.Supplier<AudioEncoder>)
                        () -> new Ac3Encoder(Ac3EncoderOptions.of(48_000, ChannelLayout.SURROUND_5_1))),
                Arguments.of("AC-3 dynamic range", (Throwing.Supplier<AudioEncoder>)
                        () -> new Ac3Encoder(Ac3EncoderOptions.defaults().toBuilder().metadata(Ac3Metadata.builder()
                                .lineModeProfile(Ac3DynamicRangeProfile.FILM_STANDARD)
                                .rfModeProfile(Ac3DynamicRangeProfile.MUSIC_STANDARD).build()).build())),
                Arguments.of("E-AC-3", (Throwing.Supplier<AudioEncoder>)
                        () -> new Eac3Encoder(Eac3EncoderOptions.defaults())),
                Arguments.of("E-AC-3 5.1 spectral extension", (Throwing.Supplier<AudioEncoder>)
                        () -> new Eac3Encoder(Eac3EncoderOptions.of(48_000, ChannelLayout.SURROUND_5_1).toBuilder()
                                .spectralExtension(true).build())),
                Arguments.of("E-AC-3 hybrid transform", (Throwing.Supplier<AudioEncoder>)
                        () -> new Eac3Encoder(Eac3EncoderOptions.defaults().toBuilder().hybridTransform(true).build())),
                Arguments.of("E-AC-3 pre-noise", (Throwing.Supplier<AudioEncoder>)
                        () -> new Eac3Encoder(Eac3EncoderOptions.defaults().toBuilder().preNoiseProcessing(true).build())),
                Arguments.of("E-AC-3 enhanced coupling", (Throwing.Supplier<AudioEncoder>)
                        () -> new Eac3Encoder(Eac3EncoderOptions.of(48_000, ChannelLayout.SURROUND_5_1).toBuilder()
                                .enhancedCoupling(true).build())),
                Arguments.of("AAC-LC", (Throwing.Supplier<AudioEncoder>) () -> new AacEncoder(AacEncoderOptions.defaults())),
                Arguments.of("AAC-LC VBR intensity stereo", (Throwing.Supplier<AudioEncoder>)
                        () -> new AacEncoder(AacEncoderOptions.defaults().toBuilder().bitrateMode(AacBitrateMode.VBR)
                                .intensityStereo(true).noiseSubstitution(true).build())),
                Arguments.of("AAC-LC 5.1 dynamic range", (Throwing.Supplier<AudioEncoder>)
                        () -> new AacEncoder(AacEncoderOptions.of(48_000, ChannelLayout.SURROUND_5_1, 320_000).toBuilder()
                                .dynamicRangeProfile(AacDynamicRangeProfile.FILM_STANDARD).programLoudness(-23)
                                .build())),
                Arguments.of("HE-AAC", (Throwing.Supplier<AudioEncoder>)
                        () -> new AacEncoder(AacEncoderOptions.of(44_100, ChannelLayout.STEREO, 48_000).toBuilder()
                                .profile(AacProfile.HE).build())),
                Arguments.of("HE-AAC v2", (Throwing.Supplier<AudioEncoder>)
                        () -> new AacEncoder(AacEncoderOptions.of(44_100, ChannelLayout.STEREO, 32_000).toBuilder()
                                .profile(AacProfile.HE_V2).build())),
                Arguments.of("USAC", (Throwing.Supplier<AudioEncoder>)
                        () -> new AacEncoder(AacEncoderOptions.of(44_100, ChannelLayout.STEREO, 64_000).toBuilder()
                                .profile(AacProfile.USAC).build())),
                Arguments.of("AMR-NB", (Throwing.Supplier<AudioEncoder>) () -> new AmrEncoder(AmrEncoderOptions.narrowband())),
                Arguments.of("AMR-NB DTX VAD1", (Throwing.Supplier<AudioEncoder>)
                        () -> new AmrEncoder(AmrEncoderOptions.narrowband().toBuilder().dtx(true).vad(AmrVad.OPTION_1).build())),
                Arguments.of("AMR-NB DTX VAD2", (Throwing.Supplier<AudioEncoder>)
                        () -> new AmrEncoder(AmrEncoderOptions.narrowband().toBuilder().dtx(true).vad(AmrVad.OPTION_2).build())),
                Arguments.of("AMR-WB", (Throwing.Supplier<AudioEncoder>) () -> new AmrEncoder(AmrEncoderOptions.wideband())),
                Arguments.of("AMR-WB DTX", (Throwing.Supplier<AudioEncoder>)
                        () -> new AmrEncoder(AmrEncoderOptions.wideband().toBuilder().dtx(true).build())));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("encoders")
    @DisplayName("a checkpoint takes a finish back, more than once, and the encoder goes on as if never finished")
    void checkpoint(String name, Throwing.Supplier<AudioEncoder> factory) throws Throwable {
        EncoderCheckpointChecks.assertCheckpoint(name, new EncoderCheckpointChecks.Driver<>(factory,
                encoder -> feed(encoder, 0, 3), encoder -> feed(encoder, 3, 2), AudioEncoder::finish,
                AudioEncoder::poll, AudioEncoder::codecConfig));
    }

    static void feed(AudioEncoder encoder, int first, int count) throws InterruptedException {
        var layout = encoder.layout();
        var channels = layout.channels();
        for (var index = first; index < first + count; index++) {
            var planes = new float[channels][BLOCK];
            for (var channel = 0; channel < channels; channel++) {
                for (var frame = 0; frame < BLOCK; frame++) {
                    var time = frame + (long) index * BLOCK;
                    // a tone with clicks, so that block switching and transient tools have work
                    var click = frame % 997 == 0 ? 0.6 : 0;
                    planes[channel][frame] = (float) (0.4 * Math.sin(time * (0.013 + 0.007 * channel))
                            + 0.1 * Math.sin(time * 0.31 + index) + click);
                }
            }
            encoder.encode(new AudioBuffer(layout, encoder.sampleRate(), planes, BLOCK));
        }
    }
}

package com.github.auties00.smalt.video.behavior;

import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.testkit.EncoderCheckpointChecks;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.video.VideoEncoder;
import com.github.auties00.smalt.video.VideoFrame;
import com.github.auties00.smalt.video.vp9.Vp9Encoder;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.video.av1.Av1Encoder;
import com.github.auties00.smalt.video.av1.Av1EncoderOptions;
import com.github.auties00.smalt.video.av1.Av1EncoderSpeed;
import com.github.auties00.smalt.video.av1.Av1EncoderUsage;
import com.github.auties00.smalt.video.av1.Av1ScreenContent;
import com.github.auties00.smalt.video.vp9.Vp9EncoderOptions;
import com.github.auties00.smalt.video.vp9.Vp9EncoderSpeed;
import com.github.auties00.smalt.video.vp9.Vp9EncoderUsage;
import com.github.auties00.smalt.video.vp9.Vp9RateControl;
import com.github.auties00.smalt.video.vp9.Vp9Subsampling;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

/**
 * The checkpoints of the video module's encoders, which a writer takes before it finishes the encoder: they take the
 * finish and the polls after it back, more than once.
 */
@DisplayName("video module encoder checkpoints")
final class VideoModuleEncoderCheckpointTest {
    private static final int WIDTH = 64;

    private static final int HEIGHT = 48;

    static Stream<Arguments> encoders() {
        return Stream.of(Arguments.of("VP9 real-time", false, vp9(Vp9EncoderOptions.builder().threads(1))),
                Arguments.of("VP9 good quality, lookahead and alternate references", false, vp9(good())),
                Arguments.of("VP9 good quality with alpha", true, vp9(good().alpha(true))),
                Arguments.of("VP9 good quality, all pictures held", false, vp9(good().lookahead(25))),
                Arguments.of("VP9 best quality, constant quality", false, vp9(good().usage(Vp9EncoderUsage.BEST_QUALITY)
                        .rateControl(Vp9RateControl.CONSTANT_QUALITY).cqLevel(20))),
                Arguments.of("VP9 good quality, 10-bit 4:4:4", false, vp9(good()
                        .pictureFormat(Vp9Subsampling.YUV444, 10))),
                Arguments.of("AV1 real-time", false, av1(Av1EncoderOptions.builder().usage(Av1EncoderUsage.REALTIME)
                        .threads(1))),
                Arguments.of("AV1 intra only", false, av1(Av1EncoderOptions.builder().usage(Av1EncoderUsage.ALL_INTRA)
                        .quality(30).threads(1))),
                Arguments.of("AV1 good quality, lookahead", false, av1(av1Good())),
                Arguments.of("AV1 good quality, all pictures held", false, av1(av1Good().lookahead(25))),
                Arguments.of("AV1 good quality, two threads", false, av1(av1Good().threads(2))),
                Arguments.of("AV1 good quality, constant quality 10-bit 4:4:4", false, av1(av1Good().quality(30)
                        .pictureFormat(ChromaFormat.YUV444, 10))),
                Arguments.of("AV1 good quality, denoised with film grain", false, av1(av1Good().denoise(10))),
                Arguments.of("AV1 good quality, screen content", false, av1(av1Good()
                        .screenContent(Av1ScreenContent.ALWAYS))));
    }

    private static Av1EncoderOptions.Builder av1Good() {
        return Av1EncoderOptions.builder().usage(Av1EncoderUsage.GOOD_QUALITY).speed(Av1EncoderSpeed.FASTEST)
                .bitrate(200_000).lookahead(4).threads(1);
    }

    private static Throwing.Supplier<VideoEncoder> av1(Av1EncoderOptions.Builder options) {
        return () -> new Av1Encoder(WIDTH, HEIGHT, options.build());
    }

    private static Vp9EncoderOptions.Builder good() {
        return Vp9EncoderOptions.builder().usage(Vp9EncoderUsage.GOOD_QUALITY).speed(Vp9EncoderSpeed.SPEED_4)
                .rateControl(Vp9RateControl.VARIABLE_BITRATE).bitrate(200_000).lookahead(4)
                .alternateReferences(true).threads(1);
    }

    private static Throwing.Supplier<VideoEncoder> vp9(Vp9EncoderOptions.Builder options) {
        return () -> new Vp9Encoder(WIDTH, HEIGHT, options.build());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("encoders")
    @DisplayName("a checkpoint takes a finish back, more than once, and the encoder goes on as if never finished")
    void checkpoint(String name, boolean alpha, Throwing.Supplier<VideoEncoder> factory) throws Throwable {
        EncoderCheckpointChecks.assertCheckpoint(name, new EncoderCheckpointChecks.Driver<>(factory,
                encoder -> feed(encoder, 0, 9, alpha), encoder -> feed(encoder, 9, 3, alpha), VideoEncoder::finish,
                VideoEncoder::poll, VideoEncoder::codecConfig));
    }

    /**
     * Encodes pictures of a pattern that moves two pixels right and one down per picture, over noise.
     */
    static void feed(VideoEncoder encoder, int first, int count, boolean alpha) throws Exception {
        for (var index = first; index < first + count; index++) {
            var picture = RgbaPicture.allocate(WIDTH, HEIGHT, alpha);
            var pixels = picture.pixels();
            for (var y = 0; y < HEIGHT; y++) {
                for (var x = 0; x < WIDTH; x++) {
                    var offset = 4 * (y * WIDTH + x);
                    var sx = x - 2 * index;
                    var sy = y - index;
                    var base = ((sx >> 3) + (sy >> 3) & 1) * 120 + sx * 3 + sy * 2;
                    var noise = (x * 31 + y * 17 + index * 7) % 11;
                    pixels[offset] = (byte) (base + noise);
                    pixels[offset + 1] = (byte) (base * 2 + noise);
                    pixels[offset + 2] = (byte) (255 - base + noise);
                    pixels[offset + 3] = (byte) (alpha ? x * 4 + y + index * 5 : 255);
                }
            }
            encoder.encode(new VideoFrame(picture, index * 40_000L, 40_000L, true));
        }
    }
}

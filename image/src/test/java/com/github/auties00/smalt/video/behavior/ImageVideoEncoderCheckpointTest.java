package com.github.auties00.smalt.video.behavior;

import com.github.auties00.smalt.video.vp8.Vp8Encoder;
import com.github.auties00.smalt.video.vp8.Vp8EncoderOptions;
import com.github.auties00.smalt.video.vp8.Vp8EncoderSpeed;
import com.github.auties00.smalt.video.vp8.Vp8EncoderUsage;
import com.github.auties00.smalt.video.vp8.Vp8RateControl;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.jpeg.MjpegEncoder;
import com.github.auties00.smalt.image.jpeg.MjpegEncoderOptions;
import com.github.auties00.smalt.testkit.EncoderCheckpointChecks;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.video.VideoEncoder;
import com.github.auties00.smalt.video.VideoFrame;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

/**
 * The checkpoints of the image module's video encoders, which a writer takes before it finishes the encoder: they
 * take the finish and the polls after it back, more than once.
 */
@DisplayName("image module video encoder checkpoints")
final class ImageVideoEncoderCheckpointTest {
    private static final int WIDTH = 64;

    private static final int HEIGHT = 48;

    static Stream<Arguments> encoders() {
        return Stream.of(Arguments.of("MJPEG", false, (Throwing.Supplier<VideoEncoder>)
                        () -> new MjpegEncoder(WIDTH, HEIGHT, MjpegEncoderOptions.builder().threads(1).build())),
                Arguments.of("VP8 real-time", false, vp8(Vp8EncoderOptions.builder().threads(1))),
                Arguments.of("VP8 real-time with alpha", true, vp8(Vp8EncoderOptions.builder().threads(1)
                        .alpha(true))),
                Arguments.of("VP8 good quality, lookahead and alternate references", false, vp8(good())),
                Arguments.of("VP8 good quality with alpha", true, vp8(good().alpha(true))),
                Arguments.of("VP8 constant quality, no alternate references", false, vp8(good()
                        .rateControl(Vp8RateControl.CONSTANT_QUALITY).cqLevel(20).alternateReferences(false))));
    }

    private static Vp8EncoderOptions.Builder good() {
        return Vp8EncoderOptions.builder().usage(Vp8EncoderUsage.GOOD_QUALITY).speed(Vp8EncoderSpeed.SPEED_2)
                .rateControl(Vp8RateControl.VARIABLE_BITRATE).bitrate(200_000)
                .lookahead(4).alternateReferences(true).threads(1);
    }

    private static Throwing.Supplier<VideoEncoder> vp8(Vp8EncoderOptions.Builder options) {
        return () -> new Vp8Encoder(WIDTH, HEIGHT, options.build());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("encoders")
    @DisplayName("a checkpoint takes a finish back, more than once, and the encoder goes on as if never finished")
    void checkpoint(String name, boolean alpha, Throwing.Supplier<VideoEncoder> factory) throws Throwable {
        EncoderCheckpointChecks.assertCheckpoint(name, new EncoderCheckpointChecks.Driver<>(factory,
                encoder -> feed(encoder, 0, 9, alpha), encoder -> feed(encoder, 9, 3, alpha), VideoEncoder::finish,
                VideoEncoder::poll, VideoEncoder::codecConfig));
    }

    static void feed(VideoEncoder encoder, int first, int count, boolean alpha) throws Exception {
        for (var index = first; index < first + count; index++) {
            var picture = RgbaPicture.allocate(WIDTH, HEIGHT, alpha);
            var pixels = picture.pixels();
            for (var offset = 0; offset < pixels.length; offset++) {
                pixels[offset] = (byte) (offset * 7 + index * 13);
            }
            encoder.encode(new VideoFrame(picture, index * 40_000L, 40_000L, true));
        }
    }
}

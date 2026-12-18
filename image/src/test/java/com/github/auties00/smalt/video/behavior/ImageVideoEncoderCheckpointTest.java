package com.github.auties00.smalt.video.behavior;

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
        return Stream.of(Arguments.of("MJPEG", (Throwing.Supplier<VideoEncoder>)
                () -> new MjpegEncoder(WIDTH, HEIGHT, MjpegEncoderOptions.builder().threads(1).build())));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("encoders")
    @DisplayName("a checkpoint takes a finish back, more than once, and the encoder goes on as if never finished")
    void checkpoint(String name, Throwing.Supplier<VideoEncoder> factory) throws Throwable {
        EncoderCheckpointChecks.assertCheckpoint(name, new EncoderCheckpointChecks.Driver<>(factory,
                encoder -> feed(encoder, 0, 3), encoder -> feed(encoder, 3, 2), VideoEncoder::finish,
                VideoEncoder::poll, VideoEncoder::codecConfig));
    }

    static void feed(VideoEncoder encoder, int first, int count) throws Exception {
        for (var index = first; index < first + count; index++) {
            var picture = RgbaPicture.allocate(WIDTH, HEIGHT, false);
            var pixels = picture.pixels();
            for (var offset = 0; offset < pixels.length; offset++) {
                pixels[offset] = (byte) (offset * 7 + index * 13);
            }
            encoder.encode(new VideoFrame(picture, index * 40_000L, 40_000L, true));
        }
    }
}

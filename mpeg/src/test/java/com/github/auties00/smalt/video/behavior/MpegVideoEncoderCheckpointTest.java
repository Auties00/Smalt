package com.github.auties00.smalt.video.behavior;

import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.testkit.EncoderCheckpointChecks;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.video.FieldOrder;
import com.github.auties00.smalt.video.VideoEncoder;
import com.github.auties00.smalt.video.VideoFrame;
import com.github.auties00.smalt.video.h264.encoder.H264Encoder;
import com.github.auties00.smalt.video.h264.encoder.H264EncoderOptions;
import com.github.auties00.smalt.video.h264.encoder.H264FieldCoding;
import com.github.auties00.smalt.video.h264.encoder.H264Profile;
import com.github.auties00.smalt.video.hevc.encoder.HevcEncoder;
import com.github.auties00.smalt.video.hevc.encoder.HevcEncoderOptions;
import com.github.auties00.smalt.video.hevc.encoder.HevcProfile;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

/**
 * The checkpoints of the video encoders of this module, which a writer takes to give an interrupted finish back
 * whole: a restored encoder finishes again to the same packets and, given more input instead, codes the stream of an
 * encoder that never finished. The pictures move, so that the finish codes predicted pictures against references
 * that the pictures after the checkpoint replace.
 */
@DisplayName("mpeg video encoder checkpoints")
final class MpegVideoEncoderCheckpointTest {
    private static final int WIDTH = 96;

    private static final int HEIGHT = 64;

    static Stream<Arguments> encoders() {
        return Stream.of(
                Arguments.of("H.264 defaults", h264(H264EncoderOptions.builder().threads(1))),
                Arguments.of("H.264 B pictures, lookahead 8, CAVLC", h264(H264EncoderOptions.builder().threads(1)
                        .lookahead(8).bFrames(3).cavlc(true))),
                Arguments.of("H.264 HRD, two threads", h264(H264EncoderOptions.builder().threads(2).hrd(true)
                        .lookahead(6).bFrames(2))),
                Arguments.of("H.264 real-time", h264(H264EncoderOptions.builder().threads(1).realtime(true))),
                Arguments.of("H.264 extended engine: 10-bit, B pictures, lookahead 6", h264(H264EncoderOptions
                        .builder().threads(1).profile(H264Profile.HIGH_10).bitDepth(10).lookahead(6).bFrames(2))),
                Arguments.of("H.264 extended engine: 4:4:4 lossless", h264(H264EncoderOptions.builder().threads(1)
                        .profile(H264Profile.HIGH_444_PREDICTIVE).chromaFormat(ChromaFormat.YUV444).lossless(true))),
                Arguments.of("H.264 extended engine: field pictures, B pictures, lookahead 5",
                        h264(H264EncoderOptions.builder().threads(1).fieldOrder(FieldOrder.TOP_FIRST)
                                .fieldCoding(H264FieldCoding.FIELD_PICTURES).bFrames(2).lookahead(5))),
                Arguments.of("H.264 extended engine: MBAFF 4:2:2, HRD, lookahead 4", h264(H264EncoderOptions
                        .builder().threads(1).profile(H264Profile.HIGH_422).chromaFormat(ChromaFormat.YUV422)
                        .fieldOrder(FieldOrder.TOP_FIRST).fieldCoding(H264FieldCoding.MBAFF).hrd(true).lookahead(4))),
                Arguments.of("H.264 extended engine: separate planes, temporal layers, lookahead 4",
                        h264(H264EncoderOptions.builder().threads(1).profile(H264Profile.HIGH_444_PREDICTIVE)
                                .chromaFormat(ChromaFormat.YUV444).separateColorPlanes(true).bFrames(0)
                                .temporalLayers(2).lookahead(4))),
                Arguments.of("H.264 extended engine: 10-bit intra refresh, lookahead 4", h264(H264EncoderOptions
                        .builder().threads(1).profile(H264Profile.HIGH_10).bitDepth(10).bFrames(0).intraRefresh(4)
                        .lookahead(4))),
                Arguments.of("HEVC defaults", hevc(HevcEncoderOptions.builder().threads(1))),
                Arguments.of("HEVC B pictures, HRD, two threads", hevc(HevcEncoderOptions.builder().threads(2)
                        .bFrames(4).hrd(true))),
                Arguments.of("HEVC temporal layers", hevc(HevcEncoderOptions.builder().threads(1).bFrames(0)
                        .temporalLayers(2))),
                Arguments.of("HEVC intra refresh", hevc(HevcEncoderOptions.builder().threads(1).bFrames(0)
                        .intraRefresh(4))),
                Arguments.of("HEVC 10-bit 4:2:2, weighted prediction", hevc(HevcEncoderOptions.builder().threads(1)
                        .bFrames(2).profile(HevcProfile.MAIN_422_10).bitDepth(10).chromaFormat(ChromaFormat.YUV422)
                        .weightedPrediction(true))));
    }

    private static Throwing.Supplier<VideoEncoder> hevc(HevcEncoderOptions.Builder options) {
        return () -> new HevcEncoder(WIDTH, HEIGHT, options.build());
    }

    private static Throwing.Supplier<VideoEncoder> h264(H264EncoderOptions.Builder options) {
        return () -> new H264Encoder(WIDTH, HEIGHT, options.build());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("encoders")
    @DisplayName("a checkpoint takes a finish back, more than once, and the encoder goes on as if never finished")
    void checkpoint(String name, Throwing.Supplier<VideoEncoder> factory) throws Throwable {
        EncoderCheckpointChecks.assertCheckpoint(name, new EncoderCheckpointChecks.Driver<>(factory,
                encoder -> feed(encoder, 0, 12), encoder -> feed(encoder, 12, 5), VideoEncoder::finish,
                VideoEncoder::poll, VideoEncoder::codecConfig));
    }

    /**
     * Encodes pictures of a pattern that moves two pixels right and one down per picture, over noise.
     *
     * @param encoder the encoder
     * @param first the index of the first picture
     * @param count the number of pictures
     */
    static void feed(VideoEncoder encoder, int first, int count) throws Exception {
        for (var index = first; index < first + count; index++) {
            var picture = RgbaPicture.allocate(WIDTH, HEIGHT, false);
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
                    pixels[offset + 3] = (byte) 255;
                }
            }
            encoder.encode(new VideoFrame(picture, index * 40_000L, 40_000L, true));
        }
    }
}

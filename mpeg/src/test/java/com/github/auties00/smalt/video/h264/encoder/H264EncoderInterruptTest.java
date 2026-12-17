package com.github.auties00.smalt.video.h264.encoder;

import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.testkit.io.InterruptedVideoEncoder;
import com.github.auties00.smalt.testkit.io.InterruptedVideoEncoder.Case;
import com.github.auties00.smalt.video.FieldOrder;
import com.github.auties00.smalt.track.Rational;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An interrupted call of the encoder has no effect: the frame may be given again, dropped, or be the end of the stream,
 * with the packets of a stream that was never interrupted.
 */
class H264EncoderInterruptTest {
    private static Case of(String name, int width, int height, int frames, int cut, boolean bitrates,
                           UnaryOperator<H264EncoderOptions.Builder> options) {
        var built = options.apply(H264EncoderOptions.builder().frameRate(new Rational(25, 1))
                .timeBase(new Rational(1, 25)).rateControl(H264RateControl.AVERAGE_BITRATE).bitrate(400_000)
                .keyframeInterval(7)).build();
        return new Case(name, () -> new H264Encoder(width, height, built),
                InterruptedVideoEncoder.frames(width, height, frames, cut), built.threads(), (encoder, frame) -> {
            if (bitrates && frame % 3 == 2) {
                encoder.setTargetBitrate(300_000 + 50_000L * frame);
            }
            if (frame == 5) {
                encoder.requestKeyframe();
            }
        });
    }

    private static H264FirstPassStats stats(int width, int height, int frames) throws Exception {
        var options = H264EncoderOptions.builder().frameRate(new Rational(25, 1)).timeBase(new Rational(1, 25))
                .rateControl(H264RateControl.AVERAGE_BITRATE).bitrate(400_000).lookahead(6).bFrames(2).build();
        var pass = new H264FirstPass(width, height, options);
        for (var frame : InterruptedVideoEncoder.frames(width, height, frames, 6)) {
            pass.add(frame);
        }
        return pass.finish();
    }

    static List<Case> cases() throws Exception {
        var stats = stats(144, 112, 11);
        return List.of(
                of("real time", 176, 144, 9, 9, true, builder -> builder.realtime(true)),
                of("real time, 4 threads", 320, 240, 9, 4, true, builder -> builder.realtime(true).threads(4)),
                of("real time, layers", 160, 96, 10, 10, true, builder -> builder.realtime(true).temporalLayers(3)),
                of("real time, refresh", 160, 96, 10, 10, false, builder -> builder.realtime(true).intraRefresh(4)),
                of("look-ahead", 160, 128, 11, 6, true, builder -> builder.lookahead(6).bFrames(2)),
                of("look-ahead, 4 threads", 320, 240, 10, 6, false, builder -> builder.lookahead(5).bFrames(3)
                        .threads(4).speed(H264EncoderSpeed.SLOW)),
                of("constant quality, limited slices", 160, 96, 7, 7, false, builder -> builder
                        .rateControl(H264RateControl.CONSTANT_QUALITY).quality(30).lookahead(0).bFrames(0)
                        .maxSliceBytes(900)),
                of("decoder model", 176, 144, 9, 5, false, builder -> builder
                        .rateControl(H264RateControl.CONSTANT_BITRATE).hrd(true).lookahead(4).bFrames(1)),
                of("second pass", 144, 112, 11, 6, true, builder -> builder.lookahead(6).bFrames(2)
                        .firstPassStats(stats)),
                of("4:2:2, 10 bits", 144, 112, 9, 5, true, builder -> builder.profile(H264Profile.HIGH_422)
                        .chromaFormat(ChromaFormat.YUV422).bitDepth(10).lookahead(4).bFrames(1)),
                of("field pictures", 144, 128, 8, 8, false, builder -> builder.fieldOrder(FieldOrder.TOP_FIRST)
                        .fieldCoding(H264FieldCoding.FIELD_PICTURES).lookahead(3).bFrames(1)),
                of("field pictures, decoder model", 144, 128, 6, 6, false, builder -> builder
                        .fieldOrder(FieldOrder.TOP_FIRST).fieldCoding(H264FieldCoding.FIELD_PICTURES).lookahead(0)
                        .bFrames(0).rateControl(H264RateControl.CONSTANT_BITRATE).hrd(true)),
                of("lossless 4:4:4", 96, 80, 5, 5, false, builder -> builder.profile(H264Profile.HIGH_444_PREDICTIVE)
                        .chromaFormat(ChromaFormat.YUV444).lossless(true).separateColorPlanes(true)),
                of("look-ahead, screen content", 192, 160, 9, -1, false, builder -> builder.lookahead(4).bFrames(2)
                        .speed(H264EncoderSpeed.SLOW)),
                of("real time, screen content", 192, 160, 8, -1, false, builder -> builder.realtime(true)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    @DisplayName("an interrupted call has no effect")
    void interrupted(Case input) throws Exception {
        var checks = InterruptedVideoEncoder.check(input, 45);
        // at least a few rows of every frame, and the start of every call
        assertTrue(checks > input.checksExceed(8), () -> input + ": " + checks + " unit checks");
    }
}

package com.github.auties00.smalt.video.hevc.encoder;

import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.testkit.io.InterruptedVideoEncoder;
import com.github.auties00.smalt.testkit.io.InterruptedVideoEncoder.Case;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.video.FieldOrder;
import com.github.auties00.smalt.video.VideoFrame;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An interrupted call of the encoder has no effect, and a call codes at most one picture.
 */
class HevcEncoderInterruptTest {
    private static HevcEncoderOptions.Builder builder() {
        return HevcEncoderOptions.builder().frameRate(new Rational(25, 1)).timeBase(new Rational(1, 50))
                .rateControl(HevcRateControl.AVERAGE_BITRATE).bitrate(300_000).keyframeInterval(7)
                .speed(HevcEncoderSpeed.FASTEST);
    }

    private static List<VideoFrame> frames(int width, int height, int count, int cut) {
        return InterruptedVideoEncoder.frames(width, height, count, cut).stream()
                .map(frame -> new VideoFrame(frame.picture(), 2 * frame.pts(), 2, false)).toList();
    }

    private static Case of(String name, int width, int height, int frames, int cut, boolean bitrates,
                           UnaryOperator<HevcEncoderOptions.Builder> options) {
        var built = options.apply(builder()).build();
        return new Case(name, () -> new HevcEncoder(width, height, built),
                frames(width, height, frames, cut), built.threads(), (encoder, frame) -> {
            if (bitrates && frame % 3 == 2) {
                encoder.setTargetBitrate(200_000 + 50_000L * frame);
            }
            if (frame == 5) {
                encoder.requestKeyframe();
            }
        });
    }

    private static HevcFirstPassStats stats(int width, int height, int frames) throws Exception {
        var pass = new HevcFirstPass(width, height, builder().bFrames(3).build());
        for (var frame : frames(width, height, frames, 6)) {
            pass.add(frame);
        }
        return pass.finish();
    }

    static List<Case> cases() throws Exception {
        var stats = stats(96, 80, 11);
        return List.of(
                of("real time", 128, 96, 8, 8, true, builder -> builder.realtime(true)
                        .rateControl(HevcRateControl.CONSTANT_BITRATE)),
                of("real time, 4 threads", 256, 192, 7, 4, true, builder -> builder.realtime(true).threads(4)),
                of("layers", 128, 96, 9, 9, true, builder -> builder.realtime(true).temporalLayers(3)),
                of("refresh", 128, 128, 8, 8, false, builder -> builder.realtime(true).intraRefresh(2)),
                of("B pictures", 128, 96, 17, 10, true, builder -> builder.bFrames(3).keyframeInterval(11)
                        .weightedPrediction(true)),
                of("B pictures, 4 threads", 192, 160, 11, 11, true, builder -> builder.bFrames(7)
                        .noPeriodicKeyframes().threads(4).speed(HevcEncoderSpeed.FAST)),
                of("tiles", 512, 128, 4, 4, false, builder -> builder.tiles(2, 1).bFrames(1)),
                of("decoder model", 128, 96, 9, 5, false, builder -> builder.hrd(true).bFrames(2)
                        .rateControl(HevcRateControl.CONSTANT_BITRATE)),
                of("second pass", 96, 80, 11, 6, true, builder -> builder.bFrames(3).firstPassStats(stats)),
                of("fields", 96, 128, 8, 8, true, builder -> builder.fieldOrder(FieldOrder.BOTTOM_FIRST).bFrames(3)),
                of("4:2:2, 10 bits", 96, 80, 6, 6, false, builder -> builder.profile(HevcProfile.MAIN_422_10)
                        .chromaFormat(ChromaFormat.YUV422).bitDepth(10).bFrames(1)),
                of("B pictures, screen content", 192, 160, 9, -1, false, builder -> builder.bFrames(3)),
                of("real time, screen content", 192, 160, 8, -1, false, builder -> builder.realtime(true)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    @DisplayName("an interrupted call has no effect")
    void interrupted(Case input) throws Exception {
        var checks = InterruptedVideoEncoder.check(input, 18);
        // the coding tree blocks of every picture, and the start of every call
        assertTrue(checks > input.checksExceed(10), () -> input + ": " + checks + " unit checks");
    }

    @Test
    @DisplayName("a call codes one picture")
    void onePicture() throws Exception {
        try (var encoder = new HevcEncoder(96, 80, builder().bFrames(3).noPeriodicKeyframes().build())) {
            var frames = frames(96, 80, 11, 11);
            var held = 0;
            for (var index = 0; index < frames.size(); index++) {
                encoder.encode(frames.get(index));
                held++;
                var packet = encoder.poll();
                if (index == 0 || index >= 4) {
                    // the first group of B pictures is complete at the fifth frame
                    assertNotNull(packet, "frame " + index);
                    held--;
                }
                assertNull(encoder.poll(), "frame " + index);
                assertTrue(held <= 3, "frame " + index + " holds " + held);
            }
            encoder.finish();
            while (encoder.poll() != null) {
                held--;
                assertEquals(frames.size() - held, encoder.stats().framesEncoded());
            }
            assertEquals(0, held);
        }
    }
}

package com.github.auties00.smalt.video.vp8;

import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.testkit.io.InterruptedVideoEncoder;
import com.github.auties00.smalt.testkit.io.InterruptedVideoEncoder.Case;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.video.VideoFrame;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.function.UnaryOperator;

import static com.github.auties00.smalt.video.vp8.Vp8EncoderUsage.BEST_QUALITY;
import static com.github.auties00.smalt.video.vp8.Vp8EncoderUsage.GOOD_QUALITY;
import static com.github.auties00.smalt.video.vp8.Vp8EncoderUsage.REALTIME;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An interrupted call of the encoder has no effect: the frame may be given again, dropped, or be the end of the stream,
 * with the packets of a stream that was never interrupted.
 */
class Vp8EncoderInterruptTest {
    private static Vp8EncoderOptions.Builder base(Vp8EncoderUsage usage) {
        var options = usage == Vp8EncoderUsage.REALTIME ? Vp8EncoderOptions.builder()
                : Vp8EncoderOptions.ofBitrate(300_000).toBuilder();
        return options.usage(usage).frameRate(new Rational(25, 1)).timeBase(new Rational(1, 25)).bitrate(300_000);
    }

    private static Case of(String name, Vp8EncoderUsage usage, int width, int height, int frames, int cut,
                           boolean bitrates, UnaryOperator<Vp8EncoderOptions.Builder> options) {
        var built = options.apply(base(usage)).build();
        var input = InterruptedVideoEncoder.frames(width, height, frames, cut);
        return new Case(name, () -> new Vp8Encoder(width, height, built), built.alpha() ? withAlpha(input) : input,
                built.threads(), (encoder, frame) -> {
                    if (bitrates && frame % 3 == 2) {
                        encoder.setTargetBitrate(150_000 + 50_000L * frame);
                    }
                    if (frame == 5) {
                        encoder.requestKeyframe();
                    }
                });
    }

    private static List<VideoFrame> withAlpha(List<VideoFrame> frames) {
        return frames.stream().map(frame -> {
            var yuv = (YuvPicture) frame.picture();
            var alpha = new byte[yuv.width() * yuv.height()];
            for (var index = 0; index < alpha.length; index++) {
                alpha[index] = (byte) (index + 11 * frame.pts());
            }
            return new VideoFrame(YuvPicture.builder().size(yuv.width(), yuv.height())
                    .chromaFormat(ChromaFormat.YUV420).color(yuv.color()).luma(yuv.y(), yuv.yStride())
                    .chroma(yuv.u(), yuv.v(), yuv.uvStride()).alpha(alpha, yuv.width()).build(), frame.pts(),
                    frame.duration(), false);
        }).toList();
    }

    private static Vp8FirstPassStats stats(int width, int height, int frames) throws Exception {
        var pass = new Vp8FirstPass(width, height, base(Vp8EncoderUsage.GOOD_QUALITY).build());
        for (var frame : InterruptedVideoEncoder.frames(width, height, frames, 7)) {
            pass.add(frame);
        }
        return pass.finish();
    }

    static List<Case> cases() throws Exception {
        var stats = stats(144, 112, 12);
        return List.of(
                of("real time", REALTIME, 176, 144, 10, 7, true, builder -> builder
                        .speed(Vp8EncoderSpeed.SPEED_10)),
                of("real time, 4 threads", REALTIME, 320, 240, 10, 10, true, builder -> builder
                        .threads(4).tokenPartitions(4).keyframeInterval(8)),
                of("real time, slow, dropping", REALTIME, 160, 112, 10, 10, true, builder -> builder
                        .speed(Vp8EncoderSpeed.SPEED_4).dropFrames(true).bitrate(60_000)),
                of("real time, layers", REALTIME, 160, 112, 10, 10, true, builder -> builder
                        .temporalLayers(3)),
                of("real time, alpha", REALTIME, 130, 98, 7, 7, false, builder -> builder
                        .alpha(true)),
                of("good quality", GOOD_QUALITY, 160, 128, 14, 9, false, builder -> builder
                        .lookahead(6)),
                of("good quality, 4 threads", GOOD_QUALITY, 320, 240, 12, 12, false, builder -> builder
                        .lookahead(7).threads(4)),
                of("good quality, second pass, alpha", GOOD_QUALITY, 144, 112, 12, 7, false, builder -> builder
                        .lookahead(8).alpha(true).firstPassStats(stats)),
                of("best quality, no look-ahead", BEST_QUALITY, 96, 80, 7, 7, false, builder -> builder
                        .lookahead(0)),
                of("good quality, screen content", GOOD_QUALITY, 192, 160, 8, -1, false, builder -> builder
                        .lookahead(5)),
                of("real time, screen content", REALTIME, 192, 160, 8, -1, false, builder -> builder));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    @DisplayName("an interrupted call has no effect")
    void interrupted(Case input) throws Exception {
        var checks = InterruptedVideoEncoder.check(input, 24);
        // at least a few rows of every frame, and the start of every call
        assertTrue(checks > input.checksExceed(8), () -> input + ": " + checks + " unit checks");
    }
}

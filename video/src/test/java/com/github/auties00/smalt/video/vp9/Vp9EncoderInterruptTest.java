package com.github.auties00.smalt.video.vp9;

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

import static com.github.auties00.smalt.video.vp9.Vp9EncoderUsage.BEST_QUALITY;
import static com.github.auties00.smalt.video.vp9.Vp9EncoderUsage.GOOD_QUALITY;
import static com.github.auties00.smalt.video.vp9.Vp9EncoderUsage.REALTIME;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An interrupted call of the encoder has no effect: the frame may be given again, dropped, or be the end of the stream,
 * with the packets of a stream that was never interrupted.
 */
class Vp9EncoderInterruptTest {
    private static Vp9EncoderOptions.Builder base(Vp9EncoderUsage usage) {
        var options = usage == Vp9EncoderUsage.REALTIME ? Vp9EncoderOptions.builder()
                : Vp9EncoderOptions.ofBitrate(300_000).toBuilder();
        return options.usage(usage).frameRate(new Rational(25, 1)).timeBase(new Rational(1, 25)).bitrate(300_000);
    }

    private static Case of(String name, Vp9EncoderUsage usage, int width, int height, int frames, int cut,
                           boolean bitrates, UnaryOperator<Vp9EncoderOptions.Builder> options) {
        var built = options.apply(base(usage)).build();
        var input = InterruptedVideoEncoder.frames(width, height, frames, cut);
        return new Case(name, () -> new Vp9Encoder(width, height, built), built.alpha() ? withAlpha(input) : input,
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

    private static Vp9FirstPassStats stats(int width, int height, int frames) throws Exception {
        var pass = new Vp9FirstPass(width, height, base(Vp9EncoderUsage.GOOD_QUALITY).build());
        for (var frame : InterruptedVideoEncoder.frames(width, height, frames, 7)) {
            pass.add(frame);
        }
        return pass.finish();
    }

    static List<Case> cases() throws Exception {
        var stats = stats(144, 112, 12);
        return List.of(
                of("real time", REALTIME, 176, 144, 11, 7, true, builder -> builder),
                of("real time, 4 threads", REALTIME, 576, 320, 10, 10, true, builder -> builder.threads(4)
                        .tileColumnsLog2(1).keyframeInterval(8)),
                of("real time, slow, dropping", REALTIME, 200, 136, 10, 10, true, builder -> builder
                        .speed(Vp9EncoderSpeed.SPEED_5).dropFrames(true).bitrate(40_000)),
                of("real time, layers", REALTIME, 160, 112, 11, 11, true, builder -> builder.temporalLayers(3)),
                of("real time, spatial layers", REALTIME, 256, 192, 7, 7, false, builder -> builder.spatialLayers(3)),
                of("real time, alpha", REALTIME, 130, 98, 7, 7, false, builder -> builder.alpha(true)),
                of("real time, 10 bits", REALTIME, 136, 136, 6, 6, false, builder -> builder
                        .pictureFormat(Vp9Subsampling.YUV422, 10)),
                of("good quality", GOOD_QUALITY, 160, 128, 12, 9, false, builder -> builder.lookahead(6)
                        .speed(Vp9EncoderSpeed.SPEED_4)),
                of("good quality, 4 threads", GOOD_QUALITY, 256, 192, 10, 10, false, builder -> builder.lookahead(7)
                        .speed(Vp9EncoderSpeed.SPEED_4).threads(4)),
                of("good quality, second pass, alpha", GOOD_QUALITY, 144, 112, 12, 7, false, builder -> builder
                        .lookahead(8).speed(Vp9EncoderSpeed.SPEED_4).alpha(true).firstPassStats(stats)),
                of("best quality, no look-ahead", BEST_QUALITY, 96, 72, 4, 4, false, builder -> builder
                        .lookahead(0)),
                of("good quality, screen content", GOOD_QUALITY, 192, 160, 8, -1, false, builder -> builder.lookahead(5)
                        .speed(Vp9EncoderSpeed.SPEED_4)),
                of("real time, screen content", REALTIME, 192, 160, 8, -1, false, builder -> builder));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    @DisplayName("an interrupted call has no effect")
    void interrupted(Case input) throws Exception {
        var checks = InterruptedVideoEncoder.check(input, 18);
        // the rows of superblocks of every frame, and the start of every call
        assertTrue(checks > input.checksExceed(5), () -> input + ": " + checks + " unit checks");
    }
}

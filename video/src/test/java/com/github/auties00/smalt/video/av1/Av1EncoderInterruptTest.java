package com.github.auties00.smalt.video.av1;

import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.testkit.io.InterruptedVideoEncoder;
import com.github.auties00.smalt.testkit.io.InterruptedVideoEncoder.Case;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.video.FrameSideData;
import com.github.auties00.smalt.video.VideoFrame;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;

import static com.github.auties00.smalt.video.av1.Av1EncoderUsage.ALL_INTRA;
import static com.github.auties00.smalt.video.av1.Av1EncoderUsage.GOOD_QUALITY;
import static com.github.auties00.smalt.video.av1.Av1EncoderUsage.REALTIME;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An interrupted call of the encoder has no effect: the frame may be given again, dropped, or be the end of the stream,
 * with the packets of a stream that was never interrupted. A call of a good-quality encoder codes one picture.
 */
class Av1EncoderInterruptTest {
    private static Av1EncoderOptions.Builder base(Av1EncoderUsage usage) {
        return Av1EncoderOptions.builder().usage(usage).frameRate(new Rational(25, 1)).timeBase(new Rational(1, 25))
                .bitrate(200_000);
    }

    private static Case of(String name, Av1EncoderUsage usage, int width, int height, int frames, int cut,
                           boolean bitrates, UnaryOperator<Av1EncoderOptions.Builder> options) {
        var built = options.apply(base(usage)).build();
        var input = InterruptedVideoEncoder.frames(width, height, frames, cut).stream().map(frame -> {
            var captions = FrameSideData.builder().closedCaptions(new byte[]{(byte) 0xFC, (byte) frame.pts(), 7}).build();
            return new VideoFrame(frame.picture(), frame.pts(), 1, false, captions);
        }).toList();
        return new Case(name, () -> new Av1Encoder(width, height, built), input, (encoder, frame) -> {
            if (bitrates && frame % 3 == 2) {
                encoder.setTargetBitrate(100_000 + 40_000L * frame);
            }
            if (frame == 5) {
                encoder.requestKeyframe();
            }
        });
    }

    /**
     * Returns a page of glyphs a window moves over, with one textured picture between: the pictures switch the tools for
     * screen content on and off.
     */
    private static Case screen() {
        var width = 256;
        var height = 192;
        var input = new ArrayList<>(InterruptedVideoEncoder.frames(width, height, 6, 6));
        for (var index = 0; index < input.size(); index++) {
            if (index == 2) {
                continue;
            }
            var picture = YuvPicture.allocate(width, height, ChromaFormat.YUV420, false, ColorInfo.BT709_LIMITED);
            for (var row = 0; row < height; row++) {
                for (var column = 0; column < width; column++) {
                    var glyph = column % 24 < 10 && row % 20 < 12 && (column % 24 * 7 + row % 20 * 5) % 11 < 6;
                    var window = column >= 20 + index * 30 && column < 100 + index * 30 && row >= 40 + index * 12
                            && row < 90 + index * 12;
                    picture.y()[row * picture.yStride() + column] = (byte) (window ? 90 + column / 40 * 20 : glyph ? 30 : 235);
                    picture.u()[row / 2 * picture.uvStride() + column / 2] = (byte) (window ? 90 : 128);
                    picture.v()[row / 2 * picture.uvStride() + column / 2] = (byte) (window ? 170 : 128);
                }
            }
            input.set(index, new VideoFrame(picture, index, 1, false));
        }
        var options = Av1EncoderOptions.ofQuality(60).toBuilder().speed(Av1EncoderSpeed.FAST)
                .frameRate(new Rational(25, 1)).timeBase(new Rational(1, 25)).build();
        return new Case("good quality, screen content", () -> new Av1Encoder(width, height, options), input);
    }

    private static Av1FirstPassStatistics stats(int width, int height, int frames) throws Exception {
        var pass = new Av1FirstPass(width, height, base(GOOD_QUALITY).build());
        for (var frame : InterruptedVideoEncoder.frames(width, height, frames, 7)) {
            pass.analyze(frame.picture());
        }
        return pass.statistics();
    }

    static List<Case> cases() throws Exception {
        var stats = stats(128, 96, 12);
        return List.of(
                of("real time", REALTIME, 192, 144, 11, 7, true, builder -> builder),
                of("real time, 4 threads", REALTIME, 384, 256, 10, 10, true, builder -> builder.threads(4)
                        .keyframeInterval(8)),
                of("real time, dropping", REALTIME, 192, 144, 10, 10, true, builder -> builder.dropFrames(true)
                        .bitrate(20_000)),
                of("real time, temporal layers", REALTIME, 160, 128, 11, 11, true, builder -> builder
                        .temporalLayers(3)),
                of("real time, spatial layers", REALTIME, 256, 192, 8, 8, false, builder -> builder.spatialLayers(3)
                        .temporalLayers(2)),
                of("real time, timing information", REALTIME, 128, 128, 8, 8, false, builder -> builder
                        .timingInfo(Av1TimingInfo.DECODER_MODEL)),
                of("real time, denoising", REALTIME, 128, 128, 6, 6, false, builder -> builder.denoise(20)),
                of("all intra", ALL_INTRA, 128, 96, 4, 4, false, builder -> builder.quality(60)),
                of("good quality", GOOD_QUALITY, 128, 96, 14, 9, true, builder -> builder.lookahead(6)),
                of("good quality, long look-ahead, 4 threads", GOOD_QUALITY, 128, 128, 34, 34, false,
                        builder -> builder.lookahead(19).threads(4).speed(Av1EncoderSpeed.FAST)),
                of("good quality, second pass, 10 bits", GOOD_QUALITY, 128, 96, 12, 7, false, builder -> builder
                        .lookahead(8).speed(Av1EncoderSpeed.FAST).pictureFormat(ChromaFormat.YUV420, 10).firstPassStatistics(stats)),
                of("good quality, no look-ahead", GOOD_QUALITY, 96, 64, 6, 6, false, builder -> builder.lookahead(1)),
                screen());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    @DisplayName("an interrupted call has no effect")
    void interrupted(Case input) throws Exception {
        var checks = InterruptedVideoEncoder.check(input, 15);
        // the superblocks of every frame, and the start of every call
        assertTrue(checks > 8 * input.frames().size(), () -> input + ": " + checks + " unit checks");
    }

    @Test
    @DisplayName("a good-quality encoder codes as many pictures as it takes frames")
    void onePicture() throws Exception {
        var options = base(GOOD_QUALITY).lookahead(6).build();
        var frames = InterruptedVideoEncoder.frames(64, 64, 40, 40);
        var sizes = new ArrayList<Integer>();
        try (var encoder = new Av1Encoder(64, 64, options)) {
            var packets = 0;
            for (var index = 0; index < frames.size(); index++) {
                encoder.encode(frames.get(index));
                var count = 0;
                while (encoder.poll() != null) {
                    count++;
                }
                packets += count;
                sizes.add(count);
                // a group is at most 16 frames, and its frames leave once the last is coded
                assertTrue(index + 1 - packets <= 6 + 16, "frame " + index + ": " + packets + " packets");
            }
            assertTrue(sizes.stream().allMatch(count -> count <= 3), () -> "packets per call " + sizes);
            encoder.finish();
            while (encoder.poll() != null) {
                packets++;
            }
            assertEquals(frames.size(), packets);
        }
    }
}

package com.github.auties00.smalt.video.behavior;

import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.io.InterruptedWriters;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.video.VideoWriter;
import com.github.auties00.smalt.video.VideoWriterOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Video writers with the encoders of this module under interrupts: every write and the finish, interrupted at each
 * sink call, has no effect, and the file equals the one of an uninterrupted run, made again or followed by another
 * call. The good quality encoders hold pictures for their lookahead and alternate references, so the finish codes
 * pictures and is taken back through the encoder checkpoint.
 */
@DisplayName("video writers with video module encoders under interrupts")
final class VideoModuleWriterInterruptTest {
    /**
     * The fields that only hold scratch between calls or what earlier calls owe the muxer.
     */
    private static final Set<String> CACHES = Set.of("VideoWriter.owed", "VideoWriter.polling",
            "VideoWriter.trackOwed", "VideoWriter.tagsOwed", "CallOutput.owed",
            // Matroska: the size fields of the master elements closed again
            "EbmlOutput.open",
            // VP9: the slots of the per-call checkpoints and the progress of the call
            "Vp9Encoder.savedPackets", "Vp9Encoder.operation", "RealtimeEncoderClock.savedPts",
            "RealtimeEncoderClock.savedBytes", "RealtimeEncoderClock.savedFrameBytes",
            "RealtimeEncoderClock.savedFrames", "RealtimeEncoderClock.savedKeyFrames",
            "RealtimeEncoderClock.savedDropped", "RealtimeEncoderClock.savedRequest",
            "AlphaStreamEncoder.savedPending", "AlphaStreamEncoder.savedFree", "Vp9GoodEncoder.savedRc",
            "Vp9GoodEncoder.savedQueue", "Vp9GoodEncoder.savedFree", "Vp9GoodEncoder.savedHidden",
            "Vp9GoodEncoder.savedHiddenSizes", "Vp9GoodEncoder.savedHiddenCount", "Vp9GoodEncoder.savedShowIdx",
            "Vp9GoodEncoder.savedPushed", "Vp9GoodEncoder.savedLastQindex", "Vp9GoodEncoder.savedLastKey",
            "Vp9GoodEncoder.savedForcedKeyFrames", "Vp9GoodEncoder.savedCodedFrames", "Vp9GoodEncoder.savedCodings",
            "Vp9FirstPassAnalyzer.savedSource", "Vp9FirstPassAnalyzer.savedSpareSource",
            "Vp9FirstPassAnalyzer.savedLastRecon", "Vp9FirstPassAnalyzer.savedGoldenRecon",
            "Vp9FirstPassAnalyzer.savedUpdateLag", "Vp9FirstPassAnalyzer.savedFrames", "Vp9RtEncoder.checkpoint",
            // VP9: the alpha picture a pending plane is wrapped in when coded, the record of the picture measured
            // last, the quantizer of the frame coded last, the records past the count (the rate control shares the
            // array with its copy and appends past the count only), and the analysis buffers written whole before
            // they are read (the references among them are compared through the fields that hold them)
            "Pending.picture", "Vp9GoodEncoder.record", "Vp9GoodEncoder.codedQindex", "Vp9GoodRateControl.stats",
            "Vp9FirstPassAnalyzer.recon", "Vp9FirstPassAnalyzer.recons", "Vp9FirstPassAnalyzer.rowInts",
            "Vp9FirstPassAnalyzer.rowDoubles", "Vp9FirstPassAnalyzer.scratch",
            // VP9: the pool of pictures and motion vector buffers (the references and the motion vectors of the
            // previous frame are compared through the fields that hold them), the choice of transform kernels (the
            // scalar and vector kernels give the same samples), and what the start of each frame sets before it is
            // read: the mode info grid and the above contexts, the frame's probabilities, counts and costs, the speed
            // features and thresholds of its quantizer and speed, the filter search, the view of its reconstruction
            // and the coding helpers
            "Vp9RtEncoder.pool", "Vp9RtEncoder.frameMvs", "Vp9RtEncoder.curFrameMvs", "Vp9RtEncoder.usePrevFrameMvs",
            "Vp9RtEncoder.transformWindow", "Vp9RtEncoder.transformWindowFrames", "Vp9RtEncoder.miGrid",
            "Vp9RtEncoder.miPool", "Vp9RtEncoder.aboveEntropy", "Vp9RtEncoder.abovePartition",
            "Vp9RtEncoder.blockModeContext", "Vp9RtEncoder.blockRefMv", "Vp9RtEncoder.blockRefMv1",
            "Vp9RtEncoder.fc", "Vp9RtEncoder.frameCounts", "Vp9RtEncoder.goodRefDeltas", "Vp9RtEncoder.goodSpeed",
            "Vp9RtEncoder.sf", "Vp9RtEncoder.speed", "Vp9RtEncoder.interModeCost", "Vp9RtEncoder.kfYModeCosts",
            "Vp9RtEncoder.mbmodeCost", "Vp9RtEncoder.mvCostColHp", "Vp9RtEncoder.mvCostRowHp",
            "Vp9RtEncoder.mvJointCost", "Vp9RtEncoder.mvStepParam", "Vp9RtEncoder.levelErrors",
            "Vp9RtEncoder.lfParams", "Vp9RtEncoder.rdBoostFactor", "Vp9RtEncoder.rdFrameTypeFactor",
            "Vp9RtEncoder.rdMult", "Vp9RtEncoder.rdThreshes", "Vp9RtEncoder.switchableInterpCosts",
            "Vp9RtEncoder.threshMult", "Vp9RtEncoder.tokens", "Vp9RtEncoder.unfiltered8", "Vp9RtEncoder.bitstream",
            "Vp9RtEncoder.wavefront", "Vp9RtEncoder.coders", "Vp9RtEncoder.rdCosts", "Vp9RtEncoder.loopFilters",
            "Vp9RtEncoder.recon", "Vp9RtEncoder.frameMaxMvMagnitude",
            // VP9: the motion vector costs of the other precision and the one in use (a good quality frame builds
            // those it reads), the inverse transforms moved to the vector kernels (they give the same samples as
            // the scalar ones), the alternate reference filter, which writes its picture and scratch whole in each
            // call, and the spare source of the first pass, written whole before it is read
            "Vp9RtEncoder.mvCostRow", "Vp9RtEncoder.mvCostCol", "Vp9RtEncoder.mvCostRowLp",
            "Vp9RtEncoder.mvCostColLp", "Vp9RtEncoder.vectorTransforms", "Vp9TemporalFilter.output",
            "Vp9TemporalFilter.frameCount", "Vp9TemporalFilter.center", "Vp9TemporalFilter.strength",
            "Vp9TemporalFilter.meshSubBlocks", "Vp9TemporalFilter.workers", "Vp9FirstPassAnalyzer.spareSource",
            // AV1: the slots of the per-call checkpoints, the progress of the call and the parameters of the frame
            // being coded, which each frame fills before it is read
            "Av1GoodEncoder.checkpoint", "FrameEncoder.checkpoint", "Av1Encoder.operation", "Av1GoodEncoder.params",
            "FrameEncoder.params", "Av1PicturePool.savedFree", "Av1PicturePool.taken", "Av1PicturePool.spare",
            "Av1PicturePool.keeping", "Av1Encoder.savedGrainSeed", "Av1Encoder.savedEstimator",
            "Av1Encoder.savedCaptions",
            // AV1: what the start of each frame sets before it is read: the frame context with its motion field
            // and filter buffers, the tile coders and workers, the per-row and per-tile layout, the header being
            // written and parsed, the speed features and costs of its speed and quantizer, the translation search
            // and the CDF buffers the slots copy from (the references, their headers and CDFs are compared through
            // the fields that hold them; the header pool only lends headers no slot holds)
            "FrameEncoder.f", "FrameEncoder.tiles", "FrameEncoder.workers", "FrameEncoder.filterTasks",
            "FrameEncoder.filterTask", "FrameEncoder.quantizers", "FrameEncoder.rd", "FrameEncoder.speed",
            "FrameEncoder.draft", "FrameEncoder.headers", "FrameEncoder.headerReader", "FrameEncoder.obuWriter",
            "FrameEncoder.refCdfStore", "FrameEncoder.defaultCdf", "FrameEncoder.outCdf", "FrameEncoder.wavefront",
            "FrameEncoder.logs", "FrameEncoder.tileData", "FrameEncoder.tileSizes", "FrameEncoder.unitTile",
            "FrameEncoder.unitRow", "FrameEncoder.unitAbove", "FrameEncoder.tileMvs", "FrameEncoder.rowParallel",
            "FrameEncoder.globalMv", "FrameEncoder.dsp", "FrameEncoder.deblockedInLoop", "FrameEncoder.baseQindex");

    private static final int WIDTH = 64;

    private static final int HEIGHT = 48;

    private static final int LONG = 12;

    static Stream<Arguments> cases() {
        return Stream.of(Arguments.of(OutputContainer.WEBM, Codec.VP9, false, false, 6),
                Arguments.of(OutputContainer.MATROSKA, Codec.VP9, false, false, 6),
                Arguments.of(OutputContainer.WEBM, Codec.VP9, true, false, 6),
                Arguments.of(OutputContainer.WEBM, Codec.VP9, false, true, 6),
                Arguments.of(OutputContainer.MATROSKA, Codec.VP9, true, true, 6),
                Arguments.of(OutputContainer.WEBM, Codec.AV1, false, false, 6),
                Arguments.of(OutputContainer.MATROSKA, Codec.AV1, false, false, 6),
                Arguments.of(OutputContainer.WEBM, Codec.AV1, true, false, 6),
                // enough pictures that the finish codes filtered alternate references and takes pooled pictures
                Arguments.of(OutputContainer.WEBM, Codec.VP9, false, true, LONG),
                Arguments.of(OutputContainer.WEBM, Codec.AV1, false, false, LONG));
    }

    private static InterruptedWriters.Scenario<VideoWriter> scenario(OutputContainer container, Codec codec,
                                                                      boolean realtime, boolean alpha, int pictures) {
        var options = VideoWriterOptions.of(WIDTH, HEIGHT, new Rational(25, 1)).toBuilder().codec(codec)
                .realtime(realtime).alpha(alpha).build();
        List<Throwing.Consumer<VideoWriter>> calls = new ArrayList<>();
        for (var index = 0; index < pictures; index++) {
            var picture = picture(index, alpha);
            calls.add(writer -> writer.write(picture));
        }
        var late = picture(pictures + 3, alpha);
        return new InterruptedWriters.Scenario<>(sink -> VideoWriter.open(sink, container, options), List.of(),
                List.copyOf(calls), writer -> writer.write(late), VideoWriter::finish, true, CACHES, false, true);
    }

    /**
     * Returns a picture of a pattern that moves two pixels right and one down per picture, over noise.
     *
     * @param index the index of the picture
     * @param alpha whether the picture has a varying alpha channel
     * @return the picture
     */
    private static RgbaPicture picture(int index, boolean alpha) {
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
                pixels[offset + 3] = (byte) (alpha ? x * 4 + index : 255);
            }
        }
        return picture;
    }

    @ParameterizedTest(name = "{1} in {0}, real-time {2}, alpha {3}, {4} pictures")
    @MethodSource("cases")
    @DisplayName("each write and the finish is atomic, on a seekable sink and on a stream")
    void atomic(OutputContainer container, Codec codec, boolean realtime, boolean alpha, int pictures)
            throws Exception {
        var scenario = scenario(container, codec, realtime, alpha, pictures);
        var name = "VideoWriter " + codec + " (real-time " + realtime + ", alpha " + alpha + ", " + pictures
                + " pictures) to " + container;
        InterruptedWriters.assertAtomic(name, scenario, true);
        // the encoder state is the same on a stream, which the short cases cover
        if (pictures < LONG) {
            InterruptedWriters.assertAtomic(name, scenario, false);
        }
    }
}

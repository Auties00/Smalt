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
 * call. The good quality VP8 encoder holds pictures for its lookahead and alternate references, so the finish codes
 * pictures and is taken back through the encoder checkpoint.
 */
@DisplayName("video writers with image encoders under interrupts")
final class ImageVideoWriterInterruptTest {
    /**
     * The fields that only hold scratch between calls or what earlier calls owe the muxer.
     */
    private static final Set<String> CACHES = Set.of("VideoWriter.owed", "VideoWriter.polling",
            "VideoWriter.trackOwed", "VideoWriter.tagsOwed", "CallOutput.owed",
            // Matroska: the size fields of the master elements closed again
            "EbmlOutput.open",
            // VP8: the slots of the per-call checkpoints and the progress of the call
            "Vp8Encoder.savedPackets", "Vp8Encoder.savedHiddenBytes", "Vp8Encoder.operation",
            "RealtimeEncoderClock.savedPts", "RealtimeEncoderClock.savedBytes", "RealtimeEncoderClock.savedFrameBytes",
            "RealtimeEncoderClock.savedFrames", "RealtimeEncoderClock.savedKeyFrames",
            "RealtimeEncoderClock.savedDropped", "RealtimeEncoderClock.savedRequest", "GoodEncoder.savedKeyOwed",
            "AlphaStreamEncoder.savedPending", "AlphaStreamEncoder.savedFree", "GoodEncoder.savedRc",
            "GoodEncoder.savedQueue", "GoodEncoder.savedFree", "GoodEncoder.savedShowIdx", "GoodEncoder.savedPushed",
            "GoodEncoder.savedLastQindex", "FirstPassAnalyzer.savedRecon", "FirstPassAnalyzer.savedLast",
            "FirstPassAnalyzer.savedGolden", "FirstPassAnalyzer.savedFrames", "RtEncoder.checkpoint",
            // VP8: the alpha picture a pending plane is wrapped in when coded, the record of the picture measured
            // last, the records past the count (the rate control shares the array with its copy and appends past the
            // count only), and the analysis buffers written whole before they are read
            "Pending.picture", "GoodEncoder.record", "GoodRateControl.stats", "FirstPassAnalyzer.recon",
            "FirstPassAnalyzer.source", "FirstPassAnalyzer.scratch", "FirstPassAnalyzer.rowValues",
            "FirstPassAnalyzer.rowWeights",
            // VP8: the pixels of the buffers that are no reference (the checkpoint puts those of the references back)
            // and what the start of each frame sets before it is read: the references and the buffer coded into, the
            // per-macroblock modes, the probabilities and filter settings a recode starts from, the costs, quantizer
            // matrices and search settings of the frame's quantizer and speed, and the per-row coding helpers
            "RtEncoder.buffers", "RtEncoder.refs", "RtEncoder.cur", "RtEncoder.newIdx", "RtEncoder.pinnedBuffers",
            "RtEncoder.copyToAlt", "RtEncoder.refreshGolden", "RtEncoder.refFrameFlags", "RtEncoder.source",
            "RtEncoder.paddedSource", "RtEncoder.filterScratch", "RtEncoder.skinMap", "RtEncoder.mbMode",
            "RtEncoder.mbUvMode", "RtEncoder.mbRef", "RtEncoder.mbMv", "RtEncoder.mbSkip", "RtEncoder.bModes",
            "RtEncoder.aboveContext", "RtEncoder.goodCoefProbs", "RtEncoder.goodYmodeProbs",
            "RtEncoder.goodUvModeProbs", "RtEncoder.goodMvProbs", "RtEncoder.goodRefLfDeltas",
            "RtEncoder.goodModeLfDeltas", "RtEncoder.goodConsecZeroLast", "RtEncoder.goodConsecZeroLastMvBias",
            "RtEncoder.goodRefProbs", "RtEncoder.goodFilterLevel", "RtEncoder.goodFilterErrors",
            "RtEncoder.goodFramesSinceGolden", "RtEncoder.filterLevels", "RtEncoder.fullFilterSearch",
            "RtEncoder.probSkipFalse", "RtEncoder.baseQ", "RtEncoder.errorPerBit", "RtEncoder.rdMult",
            "RtEncoder.rdDiv", "RtEncoder.rdBaselineThresh", "RtEncoder.sadPerBit16", "RtEncoder.sadPerBit4",
            "RtEncoder.mvCost", "RtEncoder.mbModeCost", "RtEncoder.refFrameCost", "RtEncoder.interBmodeCosts",
            "RtEncoder.kfBmodeCosts", "RtEncoder.builtMvProbs", "RtEncoder.threshMult", "RtEncoder.modeCheckFreq",
            "RtEncoder.searchMethod", "RtEncoder.speed", "RtEncoder.improvedMvPred",
            "RtEncoder.zbinModeBoostEnabled", "RtEncoder.sectionIntraRating", "RtEncoder.nextIIRatio",
            "RtEncoder.y1Matrices", "RtEncoder.y2Matrices", "RtEncoder.uvMatrices", "RtEncoder.coders",
            "RtEncoder.rows", "RtEncoder.stats", "RtEncoder.threadStats", "RtEncoder.bitstream",
            // VP8: the scratch of the loop filter kernels, which every macroblock writes before it reads it (the
            // normal filter uses it only in its kernels of 256 bits or more, so here it changes on such hosts alone)
            "RtEncoder.filterScratchBytes",
            // VP8: what the good quality encoder sets before it codes each frame and the error it measures of it,
            // whether the motion vector costs are built again (a restore asks for it, which builds the same costs),
            // the pictures no frame holds (each is loaded whole when taken), the alternate reference filter, which
            // writes its picture and scratch whole in each call, and statistics only the tests read
            "RtEncoder.showFrame", "RtEncoder.signBiasAlt", "RtEncoder.srcFrameAltRef", "RtEncoder.altRefActive",
            "RtEncoder.forceZeroAltRef", "RtEncoder.measureLumaError", "RtEncoder.goodZbinOverQuant",
            "RtEncoder.unfilteredLumaError", "RtEncoder.mvCostsDirty", "GoodEncoder.free", "TemporalFilter.output",
            "TemporalFilter.frameCount", "TemporalFilter.center", "TemporalFilter.strength", "TemporalFilter.bandCount",
            "TemporalFilter.bands",
            "GoodEncoder.maxZbinOverQuant", "GoodEncoder.forcedKeyFrames");

    private static final int WIDTH = 64;

    private static final int HEIGHT = 48;

    private static final int LONG = 30;

    static Stream<Arguments> cases() {
        return Stream.of(Arguments.of(OutputContainer.WEBM, false, false, 6),
                Arguments.of(OutputContainer.MATROSKA, false, false, 6),
                Arguments.of(OutputContainer.WEBM, true, false, 6),
                Arguments.of(OutputContainer.WEBM, false, true, 6),
                Arguments.of(OutputContainer.MATROSKA, true, true, 6),
                // enough pictures that the finish codes alternate references, filtered and recoded
                Arguments.of(OutputContainer.WEBM, false, true, LONG));
    }

    private static InterruptedWriters.Scenario<VideoWriter> scenario(OutputContainer container, boolean realtime,
                                                                      boolean alpha, int pictures) {
        var options = VideoWriterOptions.of(WIDTH, HEIGHT, new Rational(25, 1)).toBuilder().codec(Codec.VP8)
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

    @ParameterizedTest(name = "VP8 in {0}, real-time {1}, alpha {2}, {3} pictures")
    @MethodSource("cases")
    @DisplayName("each write and the finish is atomic, on a seekable sink and on a stream")
    void atomic(OutputContainer container, boolean realtime, boolean alpha, int pictures) throws Exception {
        var scenario = scenario(container, realtime, alpha, pictures);
        var name = "VideoWriter VP8 (real-time " + realtime + ", alpha " + alpha + ", " + pictures + " pictures) to "
                + container;
        InterruptedWriters.assertAtomic(name, scenario, true);
        // the encoder state is the same on a stream, which the short cases cover
        if (pictures < LONG) {
            InterruptedWriters.assertAtomic(name, scenario, false);
        }
    }
}

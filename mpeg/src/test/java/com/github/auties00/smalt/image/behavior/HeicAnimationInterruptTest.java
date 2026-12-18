package com.github.auties00.smalt.image.behavior;

import com.github.auties00.smalt.image.AnimationWriter;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.heic.HeicCodec;
import com.github.auties00.smalt.image.heic.HeicEncoder;
import com.github.auties00.smalt.image.heic.HeicEncoderOptions;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.io.InterruptedWriters;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * The HEIC animation writer under interrupts: a write or the finish that ends with {@link InterruptedException} had
 * no effect, whether it is made again or another call follows in its place, and the file equals the one of an
 * uninterrupted run. With inter frames the encoders hold pictures back, so the finish codes pictures and is taken
 * back through the encoder checkpoints; the file is written in one call of the sink, after the finish of both
 * sequences.
 */
@DisplayName("HEIC animation writer under interrupts")
final class HeicAnimationInterruptTest {
    private static final int WIDTH = 24;

    private static final int HEIGHT = 16;

    /**
     * What an interrupted finish() may leave changed without an effect on the file: the progress of the call, the
     * alpha planes earlier calls owe, and the scratch of the encoders (as MpegVideoWriterInterruptTest lists it).
     */
    private static final Set<String> CACHES = Set.of("Operation.attained",
            // H.264: the slot of the per-call checkpoint, the free pictures of the pool, the per-picture helpers
            "EncoderCore.checkpoint", "EncoderCore.pool", "EncoderCore.picture", "EncoderCore.analyzers",
            "EncoderCore.deblockers", "EncoderCore.rowSync", "EncoderCore.interpolationTemp", "EncoderCore.nal",
            "EncoderCore.operation", "SliceWriter.cabac", "SliceWriter.ctx", "SliceWriter.out", "SliceWriter.pi",
            "SliceWriter.picture", "SliceWriter.previousQp", "SliceWriter.previousQpDeltaNonZero",
            "SliceWriter.skipRun", "SliceWriter.firstMb", "MacroblockTree.incoming", "MacroblockTree.outgoing",
            // H.264 extended engine: the slot of the per-call checkpoint, the per-picture helpers of the engine, its
            // coder, slice writer and decoder, and the reconstruction the coder writes each picture into
            "WideCore.checkpoint", "WideCore.header", "WideCore.interpolationScratch", "WideCore.nal",
            "WideCore.oneRef", "WideCore.pictureBins", "WideCore.picturePredicted", "WideCore.pictureRefs",
            "WideCore.recon", "WideCore.treeFrames", "WideSliceWriter.cabac", "WideSliceWriter.out",
            "WideSliceWriter.pcmSnapshot", "WideSliceWriter.picture", "WideSliceWriter.previousQp",
            "WideSliceWriter.previousSkipped", "WideSliceWriter.table", "H264DecoderEngine.inlineDecoder",
            "H264DecoderEngine.inlineTask",
            "H264DecoderEngine.listStructures", "H264DecoderEngine.lists", "H264DecoderEngine.rbsp",
            "H264DecoderEngine.scratchList", "WideCoder.at", "WideCoder.availA", "WideCoder.coefficients",
            "WideCoder.dcScratch", "WideCoder.frameRefs", "WideCoder.hadamard", "WideCoder.intra", "WideCoder.lambda",
            "WideCoder.mb", "WideCoder.nxnCost", "WideCoder.pSlice", "WideCoder.parity", "WideCoder.prediction",
            "WideCoder.qp", "WideCoder.rec", "WideCoder.recon", "WideCoder.refs", "WideCoder.refs1",
            "WideCoder.saved", "WideCoder.savedRecon", "WideCoder.searchCost", "WideCoder.source", "WideCoder.src",
            "WideCoder.table", "WideCoder.transform", "WideCoder.x0",
            // HEVC: the slot of the per-call checkpoint, the counters that only grow, the per-picture helpers and
            // what coding a held picture writes into it
            "EncoderEngine.checkpoint", "EncoderEngine.generation", "EncoderEngine.nextId", "EncoderEngine.workers",
            "EncoderEngine.currentRefPlanes", "EncoderEngine.deblocker", "EncoderEngine.saoEncoder",
            "EncoderEngine.saoFilter", "EncoderEngine.sliceHeaders", "EncoderEngine.writtenSizes", "EncoderEngine.nal",
            "EncoderEngine.operation", "EncoderEngine.substreams", "EncoderEngine.wppStates",
            "PictureData.cuInfo", "PictureData.tuInfo", "PictureData.puInfo",
            "PictureData.mvd0", "PictureData.mvd1", "PictureData.levelY", "PictureData.levelCb", "PictureData.levelCr",
            "PictureData.frame", "PictureData.pic", "PictureData.header", "PictureData.params", "PictureData.refList",
            "PictureData.paddedY");

    static Stream<Arguments> cases() {
        var cases = new ArrayList<Arguments>();
        for (var codec : HeicCodec.values()) {
            for (var inter : new boolean[]{false, true}) {
                for (var seekable : new boolean[]{true, false}) {
                    cases.add(Arguments.of(codec, inter, seekable, "default"));
                }
            }
        }
        // the extended engine of H.264 (WideCore)
        for (var seekable : new boolean[]{true, false}) {
            cases.add(Arguments.of(HeicCodec.AVC, true, seekable, "lossless"));
            cases.add(Arguments.of(HeicCodec.AVC, true, seekable, "10-bit"));
        }
        return cases.stream();
    }

    @ParameterizedTest(name = "{0} {3}, inter frames {1}, seekable {2}")
    @MethodSource("cases")
    @DisplayName("an interrupted call has no effect, repeated or with another one in its place")
    void animation(HeicCodec codec, boolean inter, boolean seekable, String coding) throws Exception {
        var builder = HeicEncoderOptions.builder().codec(codec).interFrames(inter);
        switch (coding) {
            case "lossless" -> builder.lossless(true);
            case "10-bit" -> builder.bitDepth(10);
            default -> {
            }
        }
        var options = builder.build();
        var calls = new ArrayList<Throwing.Consumer<AnimationWriter>>();
        for (var index = 0; index < 4; index++) {
            var picture = picture(index);
            var duration = 40_000L + 10_000L * index;
            calls.add(writer -> writer.write(picture, duration));
        }
        var late = picture(9);
        var scenario = new InterruptedWriters.Scenario<AnimationWriter>(
                sink -> HeicEncoder.openAnimationWriter(WIDTH, HEIGHT, options, sink), List.of(), List.copyOf(calls),
                writer -> writer.write(late, 70_000L), AnimationWriter::finish, false, CACHES);
        InterruptedWriters.assertAtomic("HEIC " + codec + " " + coding + " animation, inter frames " + inter,
                scenario, seekable);
    }

    /**
     * {@return a picture with a pattern of its own, with alpha}
     *
     * @param seed what makes the pattern
     */
    private static RgbaPicture picture(int seed) {
        var pixels = new byte[WIDTH * HEIGHT * 4];
        for (var y = 0; y < HEIGHT; y++) {
            for (var x = 0; x < WIDTH; x++) {
                var at = 4 * (y * WIDTH + x);
                pixels[at] = (byte) (x * 10 + seed * 37);
                pixels[at + 1] = (byte) (y * 15 + seed * 11);
                pixels[at + 2] = (byte) ((x ^ y) * 8 + seed);
                pixels[at + 3] = (byte) (x + y < 4 ? 0 : 255);
            }
        }
        return RgbaPicture.of(WIDTH, HEIGHT, WIDTH * 4, pixels, true);
    }
}

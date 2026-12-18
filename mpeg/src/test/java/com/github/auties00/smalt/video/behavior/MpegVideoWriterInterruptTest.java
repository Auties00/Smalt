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
 * call. The encoders hold pictures for their lookahead, so the finish codes pictures and is taken back through the
 * encoder checkpoint.
 */
@DisplayName("video writers with mpeg encoders under interrupts")
final class MpegVideoWriterInterruptTest {
    /**
     * The fields that only hold scratch between calls or what earlier calls owe the muxer.
     */
    private static final Set<String> CACHES = Set.of("VideoWriter.owed", "VideoWriter.polling",
            "VideoWriter.trackOwed", "VideoWriter.tagsOwed", "CallOutput.owed",
            // TS: the buffer each transport packet is built in whole
            "TsMuxer.packet",
            // H.264: the slot of the per-call checkpoint, the free pictures of the pool (filled afresh when taken), and
            // the per-picture context, analysis, deblocking, slice writing and tree propagation
            "EncoderCore.checkpoint", "EncoderCore.pool", "EncoderCore.picture", "EncoderCore.analyzers",
            "EncoderCore.deblockers", "EncoderCore.rowSync", "EncoderCore.interpolationTemp", "EncoderCore.nal",
            "EncoderCore.operation", "SliceWriter.cabac", "SliceWriter.ctx", "SliceWriter.out", "SliceWriter.pi",
            "SliceWriter.picture", "SliceWriter.previousQp", "SliceWriter.previousQpDeltaNonZero",
            "SliceWriter.skipRun", "SliceWriter.firstMb", "MacroblockTree.incoming", "MacroblockTree.outgoing",
            // HEVC: the slot of the per-call checkpoint, the counters that only grow (the workers and the slices tell
            // pictures apart by them), the per-picture coding helpers, and what coding a held picture writes into it,
            // which coding it again after the restore writes afresh
            "EncoderEngine.checkpoint", "EncoderEngine.generation", "EncoderEngine.nextId", "EncoderEngine.workers",
            "EncoderEngine.currentRefPlanes", "EncoderEngine.deblocker", "EncoderEngine.saoEncoder",
            "EncoderEngine.saoFilter", "EncoderEngine.sliceHeaders", "EncoderEngine.writtenSizes", "EncoderEngine.nal",
            "EncoderEngine.operation", "EncoderEngine.substreams", "EncoderEngine.wppStates",
            "PictureData.cuInfo", "PictureData.tuInfo", "PictureData.puInfo",
            "PictureData.mvd0", "PictureData.mvd1", "PictureData.levelY", "PictureData.levelCb", "PictureData.levelCr",
            "PictureData.frame", "PictureData.pic", "PictureData.header", "PictureData.params", "PictureData.refList",
            "PictureData.paddedY");

    private static final int WIDTH = 64;

    private static final int HEIGHT = 48;

    static Stream<Arguments> cases() {
        return Stream.of(Arguments.of(OutputContainer.MP4, Codec.H264),
                Arguments.of(OutputContainer.MOV, Codec.H264),
                Arguments.of(OutputContainer.MPEG_TS, Codec.H264),
                Arguments.of(OutputContainer.MP4, Codec.HEVC),
                Arguments.of(OutputContainer.MOV, Codec.HEVC),
                Arguments.of(OutputContainer.MPEG_TS, Codec.HEVC));
    }

    private static InterruptedWriters.Scenario<VideoWriter> scenario(OutputContainer container, Codec codec) {
        var options = VideoWriterOptions.of(WIDTH, HEIGHT, new Rational(25, 1)).toBuilder().codec(codec).build();
        List<Throwing.Consumer<VideoWriter>> calls = new ArrayList<>();
        for (var index = 0; index < 6; index++) {
            var picture = picture(index);
            calls.add(writer -> writer.write(picture));
        }
        var late = picture(9);
        return new InterruptedWriters.Scenario<>(sink -> VideoWriter.open(sink, container, options), List.of(),
                List.copyOf(calls), writer -> writer.write(late), VideoWriter::finish, true, CACHES, false, true);
    }

    /**
     * Returns a picture of a pattern that moves two pixels right and one down per picture, over noise.
     *
     * @param index the index of the picture
     * @return the picture
     */
    private static RgbaPicture picture(int index) {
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
        return picture;
    }

    @ParameterizedTest(name = "{1} in {0}")
    @MethodSource("cases")
    @DisplayName("each write and the finish is atomic, on a seekable sink and on a stream")
    void atomic(OutputContainer container, Codec codec) throws Exception {
        var scenario = scenario(container, codec);
        InterruptedWriters.assertAtomic("VideoWriter " + codec + " to " + container, scenario, true);
        InterruptedWriters.assertAtomic("VideoWriter " + codec + " to " + container, scenario, false);
    }
}

package com.github.auties00.smalt.image.behavior;

import com.github.auties00.smalt.image.AnimationWriter;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.PageWriter;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.io.InterruptedWriters;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * The animation and page writers of every format the module encodes so: a call that ends with
 * {@link InterruptedException} had no effect, whether it is made again or another call follows in its place, and a
 * call that an interrupt reaches after its sink took bytes completes them at the next call. A format added later is
 * checked too.
 */
final class ImageWriterInterruptTest {
    private static final int WIDTH = 24;

    private static final int HEIGHT = 16;

    /**
     * What an interrupted finish() may leave changed without an effect on the file: the time a parallel operation
     * has computed, work buffers and lookup caches the encoders fill again, and frame encodes that were running
     * already and that the finish waited for.
     */
    private static final Set<String> CACHES = Set.of("Operation.attained",
            "GifEncoderCore.work", "GifEncoderCore.emitted", "GifEncoderCore.indices", "GifLzwEncoder.packed",
            "GifLzwEncoder.table", "IndexMapper.errors", "ExactColors.colors", "ExactColors.slots", "GifOutput.buffer",
            "Palette.cacheKeys", "Palette.cacheTags", "Palette.candidateCount", "Palette.candidates",
            "Palette.coarseSizes", "Palette.coarseStarts", "Palette.fineSizes", "Palette.fineStarts", "Palette.far",
            "Palette.near", "Palette.guess",
            "AnimationEncoderCore.running", "FrameInfo.image", "FrameInfo.fileSize", "Candidate.resolved",
            "Candidate.bitstream", "Candidate.alpha",
            "JxlBitWriter.data");

    static Stream<Arguments> animations() {
        return Arrays.stream(ImageFormat.values()).filter(Images::isAnimationEncodable)
                .flatMap(format -> Stream.of(Arguments.of(format, true), Arguments.of(format, false)));
    }

    static Stream<Arguments> pages() {
        return Arrays.stream(ImageFormat.values()).filter(Images::isPageEncodable)
                .flatMap(format -> Stream.of(Arguments.of(format, true), Arguments.of(format, false)));
    }

    @ParameterizedTest(name = "{0}, seekable {1}")
    @MethodSource("animations")
    @DisplayName("Animation writers: an interrupted call has no effect, repeated or with another one in its place")
    void animation(ImageFormat format, boolean seekable) throws Exception {
        var calls = new ArrayList<Throwing.Consumer<AnimationWriter>>();
        for (var index = 0; index < 4; index++) {
            var picture = picture(index);
            var duration = 40_000L + 10_000L * index;
            calls.add(writer -> writer.write(picture, duration));
        }
        var late = picture(9);
        var scenario = new InterruptedWriters.Scenario<AnimationWriter>(
                sink -> Images.openAnimationWriter(format, WIDTH, HEIGHT, sink), List.of(), List.copyOf(calls),
                writer -> writer.write(late, 70_000L), AnimationWriter::finish, false, CACHES);
        InterruptedWriters.assertAtomic(format + " animation", scenario, seekable);
    }

    @ParameterizedTest(name = "{0}, seekable {1}")
    @MethodSource("pages")
    @DisplayName("Page writers: an interrupted call has no effect, repeated or with another one in its place")
    void pages(ImageFormat format, boolean seekable) throws Exception {
        var calls = new ArrayList<Throwing.Consumer<PageWriter>>();
        for (var index = 0; index < 3; index++) {
            var picture = picture(index);
            calls.add(writer -> writer.write(picture));
        }
        var late = picture(9);
        var scenario = new InterruptedWriters.Scenario<PageWriter>(sink -> Images.openPageWriter(format, sink),
                List.of(), List.copyOf(calls), writer -> writer.write(late), PageWriter::finish, false, CACHES);
        InterruptedWriters.assertAtomic(format + " pages", scenario, seekable);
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

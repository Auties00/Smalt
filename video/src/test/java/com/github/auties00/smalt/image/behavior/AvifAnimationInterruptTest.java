package com.github.auties00.smalt.image.behavior;

import com.github.auties00.smalt.image.AnimationWriter;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.avif.AvifEncoder;
import com.github.auties00.smalt.image.avif.AvifEncoderOptions;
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
 * Checks that every call of an AVIF animation writer that ends with an interrupt has no effect, on a seekable sink
 * and on a stream: the writer lays out the file at the end, so its finish codes the pictures the AV1 encoder holds,
 * takes them back through the encoder checkpoint when interrupted and writes the file in one sink call.
 */
@DisplayName("AVIF animation writer under interrupts")
final class AvifAnimationInterruptTest {
    private static final int WIDTH = 24;

    private static final int HEIGHT = 16;

    /**
     * The fields that only hold scratch between calls.
     */
    private static final Set<String> CACHES = Set.of("Operation.attained",
            // AV1: the slots of the per-call checkpoints and the parameters of the frame being coded, which each
            // frame fills before it is read
            "Av1GoodEncoder.checkpoint", "FrameEncoder.checkpoint", "Av1GoodEncoder.params", "FrameEncoder.params",
            // AV1: what the start of each frame sets before it is read (see VideoModuleWriterInterruptTest)
            "FrameEncoder.f", "FrameEncoder.tiles", "FrameEncoder.workers", "FrameEncoder.filterTasks",
            "FrameEncoder.filterTask", "FrameEncoder.quantizers", "FrameEncoder.rd", "FrameEncoder.speed",
            "FrameEncoder.draft", "FrameEncoder.headers", "FrameEncoder.headerReader", "FrameEncoder.obuWriter",
            "FrameEncoder.refCdfStore", "FrameEncoder.defaultCdf", "FrameEncoder.outCdf", "FrameEncoder.wavefront",
            "FrameEncoder.logs", "FrameEncoder.tileData", "FrameEncoder.tileSizes", "FrameEncoder.unitTile",
            "FrameEncoder.unitRow", "FrameEncoder.unitAbove", "FrameEncoder.tileMvs", "FrameEncoder.rowParallel",
            "FrameEncoder.globalMv", "FrameEncoder.dsp", "FrameEncoder.deblockedInLoop", "FrameEncoder.baseQindex");

    static Stream<Arguments> cases() {
        var cases = new ArrayList<Arguments>();
        for (var inter : new boolean[]{false, true}) {
            for (var seekable : new boolean[]{true, false}) {
                cases.add(Arguments.of(inter, seekable));
            }
        }
        return cases.stream();
    }

    @ParameterizedTest(name = "inter frames {0}, seekable {1}")
    @MethodSource("cases")
    @DisplayName("an interrupted call has no effect, repeated or with another one in its place")
    void animation(boolean inter, boolean seekable) throws Exception {
        var options = AvifEncoderOptions.builder().interFrames(inter).speed(8).threads(1).build();
        var calls = new ArrayList<Throwing.Consumer<AnimationWriter>>();
        for (var index = 0; index < 4; index++) {
            var picture = picture(index);
            var duration = 40_000L + 10_000L * index;
            calls.add(writer -> writer.write(picture, duration));
        }
        var late = picture(9);
        var scenario = new InterruptedWriters.Scenario<AnimationWriter>(
                sink -> AvifEncoder.openAnimationWriter(WIDTH, HEIGHT, options, sink), List.of(), List.copyOf(calls),
                writer -> writer.write(late, 70_000L), AnimationWriter::finish, false, CACHES);
        InterruptedWriters.assertAtomic("AVIF animation, inter frames " + inter, scenario, seekable);
    }

    /**
     * Returns a picture whose content depends on a seed, with a transparent corner.
     *
     * @param seed the seed
     * @return the picture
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

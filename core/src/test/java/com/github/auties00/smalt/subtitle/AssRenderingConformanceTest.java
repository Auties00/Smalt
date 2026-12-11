package com.github.auties00.smalt.subtitle;

import com.github.auties00.smalt.container.subtitle.AssDemuxer;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Compares the drawing of ASS scripts with libass's: each case of {@code tools/testdata/subtitle/libass-references.py}
 * is an ASS script, using the synthetic "Smalt Render" fonts, that libass 0.17.4 drew through FFmpeg's {@code ass}
 * filter onto a gray frame at given times. The cases cover the styles and their scaling, wrapping, alignments,
 * colors and alphas, fades, bold, italic, underline and strikeout, rotations with perspective, scales, shears,
 * borders, shadows, opaque boxes, blurs, positions, moves, rectangle and drawing clips, drawings, the four karaoke
 * tags, collisions and layers, {@code \t} animations, the {@code Banner} and {@code Scroll} effects, {@code \r},
 * kerning, and vertical ({@code @}) fonts with and without vertical metrics (the "Smalt Vertical" fonts). The
 * track is drawn through {@link SubtitleRenderer#create(SubtitleStyle, SubtitleMarkup, byte[], List)}
 * with the script as the header and the fonts attached, over the same gray.
 *
 * <p>The pictures must agree to within what the two rasterizers' antialiasing can differ by: libass computes
 * the exact covered area of each pixel, Smalt samples sixteen lines per pixel row, and libass quantizes blur radii
 * and glyph positions to fractions of a pixel. A shift of a glyph by a pixel, a missing or extra effect, a wrong
 * color or a misplaced line all exceed the bounds: the mean difference per channel must stay below 1 (of 255), at
 * most 0.05% of the channels may differ by more than a quarter of the range, and the ink (the summed difference
 * from the background) must match within 4%.
 */
@DisplayName("ASS rendering against libass")
class AssRenderingConformanceTest {
    /**
     * The gray of the frames, 0x303030.
     */
    private static final int BACKGROUND = 0x30;

    static SubtitleFont font(String name) {
        try {
            return SubtitleFont.of(Files.readAllBytes(Conformance.vector(name)));
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    static Stream<Arguments> cases() throws IOException {
        var arguments = new ArrayList<Arguments>();
        for (var line : Files.readAllLines(Conformance.vector("smalt-ass-cases.tsv"), StandardCharsets.UTF_8)) {
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            var fields = line.split("\t");
            for (var time : fields[3].split(",")) {
                arguments.add(Arguments.of(fields[0], Integer.parseInt(fields[1]), Integer.parseInt(fields[2]),
                        Long.parseLong(time)));
            }
        }
        return arguments.stream();
    }

    static byte[] reference(String name, int width, int height) throws IOException {
        try (var stream = new GZIPInputStream(Files.newInputStream(Conformance.vector(name)))) {
            var data = stream.readAllBytes();
            assertEquals(width * height * 3, data.length, name);
            return data;
        }
    }

    /**
     * Paints drawn cues over the gray frame.
     */
    static byte[] composite(List<SubtitleBitmap> bitmaps, int width, int height) {
        var frame = new double[width * height * 3];
        java.util.Arrays.fill(frame, BACKGROUND);
        for (var bitmap : bitmaps) {
            var picture = bitmap.picture();
            var pixels = picture.pixels();
            for (var y = 0; y < picture.height(); y++) {
                for (var x = 0; x < picture.width(); x++) {
                    var frameX = x + bitmap.x();
                    var frameY = y + bitmap.y();
                    if (frameX < 0 || frameY < 0 || frameX >= width || frameY >= height) {
                        continue;
                    }
                    var index = y * picture.stride() + 4 * x;
                    var alpha = (pixels[index + 3] & 0xFF) / 255.0;
                    for (var channel = 0; channel < 3; channel++) {
                        var at = (frameY * width + frameX) * 3 + channel;
                        frame[at] = (pixels[index + channel] & 0xFF) * alpha + frame[at] * (1 - alpha);
                    }
                }
            }
        }
        var result = new byte[frame.length];
        for (var index = 0; index < frame.length; index++) {
            result[index] = (byte) Math.round(frame[index]);
        }
        return result;
    }

    record Track(byte[] header, List<SubtitleCue> cues) {
    }

    static Track track(String caseName) throws IOException, InterruptedException {
        var data = Files.readAllBytes(Conformance.vector("smalt-ass-" + caseName + ".ass"));
        byte[] header;
        try (var demuxer = new AssDemuxer(MediaSource.of(data))) {
            header = demuxer.tracks().getFirst().codecConfig().orElseThrow();
        }
        return new Track(header, Subtitles.read(MediaSource.of(data)));
    }

    @ParameterizedTest(name = "{0} at {3} ms")
    @MethodSource("cases")
    @DisplayName("draws each case as libass does")
    void matches(String caseName, int width, int height, long time) throws IOException, InterruptedException {
        var regular = font("smalt-render-regular.ttf");
        var bold = font("smalt-render-bold.ttf");
        var track = track(caseName);
        var renderer = SubtitleRenderer.create(SubtitleStyle.of(regular), SubtitleMarkup.ASS, track.header(),
                List.of(regular, bold, font("smalt-vertical.ttf"), font("smalt-vertical-plain.ttf")));
        var drawn = composite(renderer.render(track.cues(), time * 1000, width, height), width, height);
        var expected = reference("smalt-ass-" + caseName + "-" + time + ".rgb.gz", width, height);
        var total = 0L;
        var large = 0;
        var inkExpected = 0L;
        var inkDrawn = 0L;
        for (var index = 0; index < expected.length; index++) {
            var a = expected[index] & 0xFF;
            var b = drawn[index] & 0xFF;
            total += Math.abs(a - b);
            if (Math.abs(a - b) > 64) {
                large++;
            }
            inkExpected += Math.abs(a - BACKGROUND);
            inkDrawn += Math.abs(b - BACKGROUND);
        }
        var mean = (double) total / expected.length;
        assertTrue(inkExpected > 0, "the reference draws something");
        assertTrue(mean < 1.0, caseName + ": mean difference " + mean);
        assertTrue(large <= expected.length * 0.0005, caseName + ": " + large + " channels differ by more than 64");
        assertEquals(1.0, (double) inkDrawn / inkExpected, 0.04, caseName + ": ink");
    }

    @Test
    @DisplayName("keeps a placed cue where it is while another comes, and stacks the newcomer above it")
    void placementPersists() throws IOException, InterruptedException {
        var regular = font("smalt-render-regular.ttf");
        var track = track("basic");
        var renderer = SubtitleRenderer.create(SubtitleStyle.of(regular), SubtitleMarkup.ASS, track.header(),
                List.of(regular));
        var first = track.cues().getFirst();
        var alone = renderer.render(List.of(first), 500_000, 384, 288);
        var later = new SubtitleCue(first.startMicros(), first.endMicros(), "Second", "", first.settings());
        var both = renderer.render(List.of(first, later), 600_000, 384, 288);
        assertEquals(1, alone.size());
        assertEquals(2, both.size());
        assertEquals(alone.getFirst().y(), both.getFirst().y(), "the first cue keeps its place");
        assertTrue(both.get(1).y() < both.getFirst().y(), "the second cue goes above it");
        assertFalse(renderer.isAnimated(first));
        var moving = new SubtitleCue(0, 2_000_000, "{\\move(0,0,100,100)}x", "", first.settings());
        assertTrue(renderer.isAnimated(moving));
    }
}

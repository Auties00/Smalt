package com.github.auties00.smalt.transcode;

import com.github.auties00.smalt.container.subtitle.AssDemuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ColorPrimaries;
import com.github.auties00.smalt.image.ColorRange;
import com.github.auties00.smalt.image.MatrixCoefficients;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.TransferCharacteristics;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.image.color.ColorTransformOptions;
import com.github.auties00.smalt.image.ops.WatermarkOptions;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.subtitle.SubtitleFont;
import com.github.auties00.smalt.subtitle.SubtitleMarkup;
import com.github.auties00.smalt.subtitle.SubtitleRenderer;
import com.github.auties00.smalt.subtitle.SubtitleStyle;
import com.github.auties00.smalt.subtitle.Subtitles;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.video.FieldOrder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks that burned-in ASS colors reach Y'CbCr video through the matrix their script's {@code YCbCr Matrix}
 * names, as the libass documentation describes ({@code ass_types.h}: the video gets the color converted to
 * Y'CbCr with the header's matrix and range, {@code TV.601} when the header is missing or unknown, the color
 * untouched for {@code None}): a cue that fills the frame with one color is drawn by the burn-in onto black
 * BT.709, BT.601 and unspecified 4:4:4 frames, and its Y'CbCr values are compared with those FFmpeg's
 * {@code ass} filter (libass) writes onto the same frames, which follows that rule
 * ({@code tools/testdata/subtitle/ycbcr-matrix-references.py}), within one code value.
 */
@DisplayName("ASS YCbCr Matrix in burn-in")
class SubtitleColorMatrixTest {
    private static final int SIZE = 64;

    static Stream<Arguments> cases() throws IOException {
        var arguments = new ArrayList<Arguments>();
        for (var line : Files.readAllLines(Conformance.vector("smalt-ass-ycbcr-matrix.tsv"), StandardCharsets.UTF_8)) {
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            var fields = line.split("\t");
            arguments.add(Arguments.of(fields[0], fields[1], new int[]{Integer.parseInt(fields[2]),
                    Integer.parseInt(fields[3]), Integer.parseInt(fields[4])}));
        }
        return arguments.stream();
    }

    static String script(String header) {
        var text = new StringBuilder("[Script Info]\nScriptType: v4.00+\nPlayResX: 64\nPlayResY: 64\n");
        if (!header.equals("missing")) {
            text.append("YCbCr Matrix: ").append(header).append('\n');
        }
        text.append("""

                [V4+ Styles]
                Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, \
                Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, \
                MarginL, MarginR, MarginV, Encoding
                Style: Default,Smalt Render,20,&H00FFFFFF,&H000000FF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,0,0,7,\
                0,0,0,1

                [Events]
                Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
                Dialogue: 0,0:00:00.00,0:00:10.00,Default,,0,0,0,,{\\pos(0,0)\\p1\\c&H2080C0&}m 0 0 l 64 0 64 64 0 64{\\p0}
                """);
        return text.toString();
    }

    static ColorInfo color(String video) {
        return switch (video) {
            case "bt709" -> new ColorInfo(MatrixCoefficients.BT709, ColorRange.LIMITED, ColorPrimaries.BT709,
                    TransferCharacteristics.BT709);
            case "bt470bg" -> new ColorInfo(MatrixCoefficients.BT470BG, ColorRange.LIMITED, ColorPrimaries.BT470BG,
                    TransferCharacteristics.BT709);
            default -> new ColorInfo(MatrixCoefficients.UNSPECIFIED, ColorRange.LIMITED, ColorPrimaries.UNSPECIFIED,
                    TransferCharacteristics.UNSPECIFIED);
        };
    }

    static Picture burn(String script, Picture frame) throws IOException, MediaException, InterruptedException {
        var data = script.getBytes(StandardCharsets.UTF_8);
        byte[] header;
        try (var demuxer = new AssDemuxer(MediaSource.of(data))) {
            header = demuxer.tracks().getFirst().codecConfig().orElseThrow();
        }
        var font = SubtitleFont.of(Files.readAllBytes(Conformance.vector("smalt-render-regular.ttf")));
        var renderer = SubtitleRenderer.create(SubtitleStyle.of(font), SubtitleMarkup.ASS, header, List.of(font));
        var output = new Picture[1];
        var step = new OverlayStep(new FrameSink() {
            @Override
            public void accept(Picture picture, long time, long duration, FieldOrder scan) {
                output[0] = picture;
            }

            @Override
            public void finish(long end) {
            }
        }, Subtitles.read(MediaSource.of(data)), renderer, null, WatermarkOptions.defaults(),
                ColorTransformOptions.defaults(), Rational.MICROSECONDS, 0);
        step.accept(frame, 500_000, 40_000, FieldOrder.PROGRESSIVE);
        return output[0];
    }

    static YuvPicture black(ColorInfo color) {
        var frame = YuvPicture.allocate(SIZE, SIZE, ChromaFormat.YUV444, false, color);
        java.util.Arrays.fill(frame.y(), (byte) 16);
        java.util.Arrays.fill(frame.u(), (byte) 128);
        java.util.Arrays.fill(frame.v(), (byte) 128);
        return frame;
    }

    @ParameterizedTest(name = "YCbCr Matrix {0} on {1} video")
    @MethodSource("cases")
    @DisplayName("gives the Y'CbCr values libass's rule gives")
    void matchesLibass(String header, String video, int[] expected) throws IOException, MediaException,
            InterruptedException {
        var marked = (YuvPicture) burn(script(header), black(color(video)));
        int[] actual = {marked.y()[SIZE / 2 * marked.yStride() + SIZE / 2] & 0xFF,
                marked.u()[SIZE / 2 * marked.uvStride() + SIZE / 2] & 0xFF,
                marked.v()[SIZE / 2 * marked.uvStride() + SIZE / 2] & 0xFF};
        for (var plane = 0; plane < 3; plane++) {
            assertTrue(Math.abs(expected[plane] - actual[plane]) <= 1, header + " on " + video + ": expected "
                    + java.util.Arrays.toString(expected) + ", drawn " + java.util.Arrays.toString(actual));
        }
    }

    @Test
    @DisplayName("leaves the colors untouched on RGB pictures, which have no Y'CbCr matrix")
    void rgbVideo() throws IOException, MediaException, InterruptedException {
        var frame = RgbaPicture.allocate(SIZE, SIZE, false);
        var marked = (RgbaPicture) burn(script("TV.709"), frame);
        var at = SIZE / 2 * marked.stride() + 4 * (SIZE / 2);
        assertArrayEquals(new byte[]{(byte) 0xC0, (byte) 0x80, (byte) 0x20},
                java.util.Arrays.copyOfRange(marked.pixels(), at, at + 3));
    }
}

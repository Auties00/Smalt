package com.github.auties00.smalt.capture.internal.convert;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.testkit.Oracle;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.SplittableRandom;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Checks the Bayer demosaic against FFmpeg's libswscale, whose bilinear Bayer to {@code rgb24} conversion
 * it implements: random sensor frames of every arrangement, at 8 bits and in 16-bit little-endian words,
 * must demosaic to FFmpeg's R'G'B' byte for byte, and convert to the 4:2:0 picture core's
 * {@link ImageOps#toYuv} makes of FFmpeg's R'G'B'.
 */
@DisplayName("Bayer demosaic")
class BayerDemosaicTest {
    static Stream<Arguments> frames() {
        var arguments = new ArrayList<Arguments>();
        for (var pattern : BayerDemosaic.Pattern.values()) {
            for (var bits : new int[]{8, 16}) {
                for (var size : new int[][]{{2, 2}, {4, 6}, {64, 48}, {38, 22}}) {
                    arguments.add(Arguments.of(pattern, bits, size[0], size[1]));
                }
            }
        }
        return arguments.stream();
    }

    /**
     * Fills a frame with random samples, 8-bit or 16-bit little-endian.
     */
    private static byte[] frame(long seed, int width, int height, int bytesPerSample) {
        var random = new SplittableRandom(seed);
        var frame = new byte[width * height * bytesPerSample];
        random.nextBytes(frame);
        return frame;
    }

    private static int[] rows(int height, int stride, int offset) {
        var rows = new int[height];
        for (var row = 0; row < height; row++) {
            rows[row] = offset + row * stride;
        }
        return rows;
    }

    /**
     * Demosaics a frame with FFmpeg, whose unscaled Bayer conversion treats the whole frame as one slice
     * only when the filter graph runs on one thread.
     */
    private static byte[] ffmpeg(BayerDemosaic.Pattern pattern, int bits, int width, int height, byte[] frame)
            throws IOException {
        var format = "bayer_" + pattern.name().toLowerCase(Locale.ROOT) + (bits == 8 ? "8" : "16le");
        // one filter thread: a sliced conversion treats the rows at each slice edge as frame borders
        return Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), frame, List.of("-v", "error", "-filter_threads", "1", "-f", "rawvideo",
                "-pix_fmt", format, "-s", width + "x" + height, "-i", "-", "-f", "rawvideo", "-pix_fmt", "rgb24", "-"));
    }

    @ParameterizedTest(name = "{0} {1}-bit {2}x{3}")
    @MethodSource("frames")
    @DisplayName("demosaics to FFmpeg's R'G'B' and converts as core converts that R'G'B'")
    void matchesFfmpeg(BayerDemosaic.Pattern pattern, int bits, int width, int height) throws IOException,
            MediaException.Unsupported, MediaException.CapacityExceeded {
        Oracle.assume(Oracle.Tool.FFMPEG);
        var bytes = bits / 8;
        var frame = frame(31L * width + height + pattern.ordinal() + bits, width, height, bytes);
        var expected = ffmpeg(pattern, bits, width, height, frame);
        assertEquals(3 * width * height, expected.length);

        var demosaic = new BayerDemosaic(pattern, bits, false);
        var bgrx = new byte[4 * width * height];
        demosaic.toBgrx(frame, rows(height, bytes * width, 0), width, height, bgrx);
        var rgb = new byte[3 * width * height];
        var rgba = new byte[4 * width * height];
        for (var pixel = 0; pixel < width * height; pixel++) {
            rgb[3 * pixel] = bgrx[4 * pixel + 2];
            rgb[3 * pixel + 1] = bgrx[4 * pixel + 1];
            rgb[3 * pixel + 2] = bgrx[4 * pixel];
            rgba[4 * pixel] = expected[3 * pixel];
            rgba[4 * pixel + 1] = expected[3 * pixel + 1];
            rgba[4 * pixel + 2] = expected[3 * pixel + 2];
            rgba[4 * pixel + 3] = (byte) 0xFF;
        }
        assertArrayEquals(expected, rgb, "R'G'B' of " + pattern + " " + bits + "-bit");

        var color = ColorInfo.BT709_LIMITED;
        var reference = ImageOps.toYuv(RgbaPicture.of(width, height, 4 * width, rgba, false), ChromaFormat.YUV420, color);
        for (var kernel : List.of(new ScalarConversionKernel(), ConversionKernel.INSTANCE)) {
            var out = YuvPicture.allocate(width, height, ChromaFormat.YUV420, false, color);
            demosaic.convert(frame, rows(height, bytes * width, 0), YuvCoefficients.of(color), kernel, out);
            assertPlanes(reference, out, kernel.getClass().getSimpleName());
        }
    }

    @Test
    @DisplayName("reads big-endian words, samples of fewer than 16 bits and rows at any offset and stride")
    void layouts() {
        var width = 12;
        var height = 8;
        var little = frame(5, width, height, 2);
        for (var index = 0; index < little.length; index += 2) {
            little[index + 1] &= 0x03; // 10 significant bits
        }
        var expected = new byte[4 * width * height];
        new BayerDemosaic(BayerDemosaic.Pattern.GRBG, 10, false).toBgrx(little, rows(height, 2 * width, 0), width, height,
                expected);

        var stride = 2 * width + 6;
        var padded = new byte[7 + stride * height];
        for (var row = 0; row < height; row++) {
            for (var x = 0; x < width; x++) {
                var at = row * 2 * width + 2 * x;
                var to = 7 + row * stride + 2 * x;
                padded[to] = little[at + 1];
                padded[to + 1] = little[at];
            }
        }
        var actual = new byte[4 * width * height];
        new BayerDemosaic(BayerDemosaic.Pattern.GRBG, 10, true).toBgrx(padded, rows(height, stride, 7), width, height, actual);
        assertArrayEquals(expected, actual);

        // a 10-bit sample at its maximum keeps the 8-bit maximum
        var white = new byte[2 * width * height];
        for (var index = 0; index < white.length; index += 2) {
            white[index] = (byte) 0xFF;
            white[index + 1] = 0x03;
        }
        var out = new byte[4 * width * height];
        new BayerDemosaic(BayerDemosaic.Pattern.RGGB, 10, false).toBgrx(white, rows(height, 2 * width, 0), width, height, out);
        for (var pixel = 0; pixel < width * height; pixel++) {
            assertEquals((byte) 0xFF, out[4 * pixel], "blue " + pixel);
            assertEquals((byte) 0xFF, out[4 * pixel + 1], "green " + pixel);
            assertEquals((byte) 0xFF, out[4 * pixel + 2], "red " + pixel);
        }
    }

    @Test
    @DisplayName("refuses depths outside 8 to 16 bits and frames shorter than their rows")
    void invalid() {
        assertThrows(IllegalArgumentException.class, () -> new BayerDemosaic(BayerDemosaic.Pattern.BGGR, 7, false));
        assertThrows(IllegalArgumentException.class, () -> new BayerDemosaic(BayerDemosaic.Pattern.BGGR, 17, false));
        var demosaic = new BayerDemosaic(BayerDemosaic.Pattern.BGGR, 8, false);
        assertThrows(IndexOutOfBoundsException.class,
                () -> demosaic.toBgrx(new byte[10], rows(4, 4, 0), 4, 4, new byte[64]));
    }

    private static void assertPlanes(YuvPicture expected, YuvPicture actual, String what) {
        for (var y = 0; y < expected.height(); y++) {
            for (var x = 0; x < expected.width(); x++) {
                assertEquals(expected.y()[y * expected.yStride() + x], actual.y()[y * actual.yStride() + x],
                        what + " luma " + x + "," + y);
            }
        }
        for (var y = 0; y < expected.chromaHeight(); y++) {
            for (var x = 0; x < expected.chromaWidth(); x++) {
                assertEquals(expected.u()[y * expected.uvStride() + x], actual.u()[y * actual.uvStride() + x],
                        what + " cb " + x + "," + y);
                assertEquals(expected.v()[y * expected.uvStride() + x], actual.v()[y * actual.uvStride() + x],
                        what + " cr " + x + "," + y);
            }
        }
    }
}

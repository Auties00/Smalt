package com.github.auties00.smalt.capture.internal.windows;

import com.github.auties00.smalt.capture.HdrCaptureSession;
import com.github.auties00.smalt.capture.internal.CaptureArea;
import com.github.auties00.smalt.capture.internal.Pictures;
import com.github.auties00.smalt.capture.internal.convert.PqEncoder;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.testkit.Oracle;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Duration;
import java.util.List;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks the conversion of duplicated images to 10-bit BT.2100 PQ pictures: 8-bit sRGB images against zimg
 * (FFmpeg's {@code zscale}), and the geometry of floating-point images (pitch, crop, rotation, rescaling) and
 * their pointer against the encoding of the same light laid out upright.
 */
@DisplayName("HDR frame conversion")
class HdrConverterTest {
    private static Yuv16Picture picture(int width, int height) {
        return Yuv16Picture.allocate(width, height, ChromaFormat.YUV420, 10, false, HdrCaptureSession.COLOR);
    }

    /** Encodes upright linear scRGB pixels (red, green, blue) with the encoder the converter uses. */
    private static Yuv16Picture encode(float[] light, int width, int height) {
        var out = picture(width, height);
        var encoder = new PqEncoder();
        var row = 3 * width;
        for (var y = 0; y < height; y += 2) {
            var upper = new float[row];
            var lower = new float[row];
            System.arraycopy(light, y * row, upper, 0, row);
            System.arraycopy(light, (y + 1) * row, lower, 0, row);
            encoder.encode(upper, lower, 0, width, out, y);
        }
        return out;
    }

    /** Returns random half-precision RGBA pixels and their linear light. */
    private static short[] halves(SplittableRandom random, int pixels) {
        var halves = new short[4 * pixels];
        for (var i = 0; i < halves.length; i++) {
            halves[i] = Float.floatToFloat16(i % 4 == 3 ? 1 : (float) Math.pow(10, -4 + 6 * random.nextDouble()));
        }
        return halves;
    }

    private static float[] light(short[] halves) {
        var light = new float[3 * (halves.length / 4)];
        for (var p = 0; p < light.length / 3; p++) {
            for (var c = 0; c < 3; c++) {
                light[3 * p + c] = Float.float16ToFloat(halves[4 * p + c]);
            }
        }
        return light;
    }

    private static void assertPicture(Yuv16Picture expected, Yuv16Picture actual) {
        assertEquals(expected.width(), actual.width());
        assertEquals(expected.height(), actual.height());
        for (var y = 0; y < expected.height(); y++) {
            for (var x = 0; x < expected.width(); x++) {
                assertEquals(expected.y()[y * expected.yStride() + x], actual.y()[y * actual.yStride() + x], "luma " + x + "," + y);
            }
        }
        for (var y = 0; y < expected.chromaHeight(); y++) {
            for (var x = 0; x < expected.chromaWidth(); x++) {
                assertEquals(expected.u()[y * expected.uvStride() + x], actual.u()[y * actual.uvStride() + x], "cb " + x + "," + y);
                assertEquals(expected.v()[y * expected.uvStride() + x], actual.v()[y * actual.uvStride() + x], "cr " + x + "," + y);
            }
        }
    }

    @Test
    @DisplayName("an 8-bit sRGB image is decoded with the sRGB transfer, white at scRGB 1.0, and encoded as zimg encodes it")
    void srgbMatchesZimg() throws IOException {
        Oracle.assume(Oracle.Tool.FFMPEG);
        Oracle.assumeFilter("zscale");
        var width = 32;
        var height = 16;
        var random = new SplittableRandom(61966);
        var bgra = new byte[4 * width * height];
        random.nextBytes(bgra);
        var rgb = new byte[3 * width * height];
        for (var p = 0; p < width * height; p++) {
            rgb[3 * p] = bgra[4 * p + 2];
            rgb[3 * p + 1] = bgra[4 * p + 1];
            rgb[3 * p + 2] = bgra[4 * p];
        }
        var output = Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), rgb, List.of("-v", "error", "-f", "rawvideo",
                "-pix_fmt", "rgb24", "-s", width + "x" + height, "-i", "-", "-vf",
                "zscale=tin=iec61966-2-1:pin=709:min=gbr:rin=full:npl=80:agamma=false:t=smpte2084:p=2020:m=gbr:r=full,"
                + "format=gbrpf32le", "-f", "rawvideo", "-"));
        var read = ByteBuffer.wrap(output).order(ByteOrder.LITTLE_ENDIAN);
        var signal = new float[3 * width * height];
        for (var channel : new int[]{1, 2, 0}) {
            for (var p = 0; p < width * height; p++) {
                signal[3 * p + channel] = read.getFloat();
            }
        }
        var out = picture(width, height);
        assertTrue(new HdrConverter().convert(MemorySegment.ofArray(bgra), 0, 4L * width, width, height, 0, false, null, 1,
                null, out));
        var worst = 0;
        for (var y = 0; y < height; y++) {
            for (var x = 0; x < width; x++) {
                var p = 3 * (y * width + x);
                var expected = Math.round(64 + 876 * (0.2627 * signal[p] + 0.6780 * signal[p + 1] + 0.0593 * signal[p + 2]));
                worst = (int) Math.max(worst, Math.abs(expected - out.y()[y * out.yStride() + x]));
            }
        }
        for (var y = 0; y < height; y += 2) {
            for (var x = 0; x < width; x += 2) {
                double r = 0, g = 0, b = 0;
                for (var dy = 0; dy < 2; dy++) {
                    for (var dx = 0; dx < 2; dx++) {
                        var p = 3 * ((y + dy) * width + x + dx);
                        r += signal[p] / 4;
                        g += signal[p + 1] / 4;
                        b += signal[p + 2] / 4;
                    }
                }
                var luma = 0.2627 * r + 0.6780 * g + 0.0593 * b;
                var index = (y / 2) * out.uvStride() + x / 2;
                worst = (int) Math.max(worst, Math.abs(Math.round(512 + 896 * (b - luma) / 1.8814) - out.u()[index]));
                worst = (int) Math.max(worst, Math.abs(Math.round(512 + 896 * (r - luma) / 1.4746) - out.v()[index]));
            }
        }
        assertTrue(worst <= 1, "a sample is " + worst + " code values off");
    }

    @Test
    @DisplayName("an 8-bit sRGB image puts its white at the display's SDR white, as the system shows it")
    void srgbAtSdrWhite() {
        var width = 8;
        var height = 4;
        var bgra = new byte[4 * width * height];
        var light = new float[3 * width * height];
        var white = 2.5f;
        for (var p = 0; p < width * height; p++) {
            for (var c = 0; c < 3; c++) {
                var code = (p * 37 + c * 91) & 0xFF;
                bgra[4 * p + 2 - c] = (byte) code;
                light[3 * p + c] = HdrConverter.SRGB_TO_LINEAR[code] * white;
            }
            bgra[4 * p + 3] = (byte) 0xFF;
        }
        var out = picture(width, height);
        assertTrue(new HdrConverter().convert(MemorySegment.ofArray(bgra), 0, 4L * width, width, height, 0, false, null,
                white, null, out));
        assertPicture(encode(light, width, height), out);
    }

    @Test
    @DisplayName("a floating-point image is read through its pitch and its crop, as the upright light encodes")
    void floatCrop() {
        var width = 20;
        var height = 12;
        var pitch = 8 * width + 24;
        var halves = halves(new SplittableRandom(7), width * height);
        var memory = MemorySegment.ofArray(new byte[pitch * height]);
        for (var y = 0; y < height; y++) {
            MemorySegment.copy(MemorySegment.ofArray(halves), 8L * width * y, memory, (long) pitch * y, 8L * width);
        }
        var area = new CaptureArea(4, 2, 10, 8);
        var out = picture(10, 8);
        assertTrue(new HdrConverter().convert(memory, 0, pitch, width, height, 0, true, null, 1, area, out));
        var light = light(halves);
        var cropped = new float[3 * 10 * 8];
        for (var y = 0; y < 8; y++) {
            System.arraycopy(light, 3 * ((y + 2) * width + 4), cropped, 3 * 10 * y, 3 * 10);
        }
        assertPicture(encode(cropped, 10, 8), out);
        assertFalse(new HdrConverter().convert(memory, 0, pitch, width, height, 0, true, null, 1,
                new CaptureArea(19, 0, 2, 2), picture(2, 2)), "an area with no even part converts nothing");
    }

    @ParameterizedTest(name = "rotation {0}")
    @ValueSource(ints = {Dxgi.ROTATE_90, Dxgi.ROTATE_180, Dxgi.ROTATE_270})
    @DisplayName("a rotated floating-point image is turned upright as BgraConverter turns 8-bit images")
    void floatRotation(int rotation) {
        var width = 6;
        var height = 4;
        var halves = halves(new SplittableRandom(rotation), width * height);
        var converter = new HdrConverter();
        var upright = converter.rotate(MemorySegment.ofArray(halves), 0, 8L * width, width, height, rotation).clone();
        var uprightWidth = rotation == Dxgi.ROTATE_180 ? width : height;
        var uprightHeight = rotation == Dxgi.ROTATE_180 ? height : width;
        // the same mapping as the 8-bit rotation, checked through the pixel indices
        var indices = new int[width * height];
        for (var i = 0; i < indices.length; i++) {
            indices[i] = i;
        }
        var mapped = new BgraConverter().rotate(MemorySegment.ofArray(indices), 0, 4L * width, width, height, rotation);
        var packed = MemorySegment.ofArray(halves);
        for (var i = 0; i < uprightWidth * uprightHeight; i++) {
            assertEquals(packed.getAtIndex(java.lang.foreign.ValueLayout.JAVA_LONG_UNALIGNED, mapped[i]), upright[i], "pixel " + i);
        }
        var out = picture(uprightWidth, uprightHeight);
        assertTrue(converter.convert(MemorySegment.ofArray(halves), 0, 8L * width, width, height, rotation, true, null, 1, null, out));
        var uprightHalves = new short[4 * uprightWidth * uprightHeight];
        MemorySegment.copy(MemorySegment.ofArray(upright), 0, MemorySegment.ofArray(uprightHalves), 0, 8L * uprightWidth * uprightHeight);
        assertPicture(encode(light(uprightHalves), uprightWidth, uprightHeight), out);
    }

    @Test
    @DisplayName("an area of another size than the picture is converted at its own size and rescaled")
    void rescales() {
        var width = 16;
        var height = 8;
        var halves = halves(new SplittableRandom(3), width * height);
        var out = picture(8, 4);
        assertTrue(new HdrConverter().convert(MemorySegment.ofArray(halves), 0, 8L * width, width, height, 0, true, null, 1,
                null, out));
        var expected = picture(8, 4);
        Pictures.fit(encode(light(halves), width, height), expected);
        assertPicture(expected, out);
    }

    @Test
    @DisplayName("a color pointer is drawn in linear light at the display's SDR white")
    void pointer() {
        var width = 4;
        var height = 2;
        var halves = halves(new SplittableRandom(11), width * height);
        var overlay = new PointerOverlay();
        overlay.position(1, 0, true);
        // one opaque pixel of sRGB (200, 100, 50), stored as BGRA
        overlay.shape(MemorySegment.ofArray(new byte[]{50, 100, (byte) 200, (byte) 255}), Dxgi.POINTER_COLOR, 1, 1, 4);
        var white = 2.5f;
        var out = picture(width, height);
        assertTrue(new HdrConverter().convert(MemorySegment.ofArray(halves), 0, 8L * width, width, height, 0, true, overlay,
                white, null, out));
        var light = light(halves);
        light[3] = HdrConverter.SRGB_TO_LINEAR[200] * white;
        light[4] = HdrConverter.SRGB_TO_LINEAR[100] * white;
        light[5] = HdrConverter.SRGB_TO_LINEAR[50] * white;
        assertPicture(encode(light, width, height), out);
    }

    @Test
    @DisplayName("the sRGB tables decode and encode every 8-bit code to itself")
    void srgbRoundTrip() {
        var codes = new int[256];
        var decoded = new int[256];
        for (var code = 0; code < 256; code++) {
            codes[code] = code;
            decoded[code] = HdrConverter.srgbEncode(HdrConverter.SRGB_TO_LINEAR[code]);
        }
        assertArrayEquals(codes, decoded);
        assertEquals(0, HdrConverter.srgbEncode(-1));
        assertEquals(0, HdrConverter.srgbEncode(Float.NaN));
        assertEquals(255, HdrConverter.srgbEncode(4));
    }
}

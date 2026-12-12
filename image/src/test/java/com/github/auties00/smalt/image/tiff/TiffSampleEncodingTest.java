package com.github.auties00.smalt.image.tiff;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.Channel16Picture;
import com.github.auties00.smalt.image.Channel8Picture;
import com.github.auties00.smalt.image.ChannelFloatPicture;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.PixelLayout;
import com.github.auties00.smalt.image.Rgba16Picture;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.jpeg.JpegEncoderOptions;
import com.github.auties00.smalt.io.MediaSource;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Covers the sample encodings beyond 8 and 16-bit unsigned integers and 32-bit floats: 32-bit unsigned and
 * signed integers, half and double floats, CIE L*a*b*, and RGB, CMYK and 12-bit JPEG streams. libtiff is the
 * oracle: tiffcp {@code -c none} gives the samples it decodes, compared with the values the encoder must store,
 * and tiff2rgba the pixels it renders, compared with Smalt's decode.
 */
class TiffSampleEncodingTest {
    private static final ImageDecoderOptions CHANNELS = ImageDecoderOptions.builder().keepChannels(true)
            .highBitDepth(true).build();

    private static Channel16Picture rgb16(int width, int height, long seed) {
        var random = new Random(seed);
        var picture = Channel16Picture.allocate(width, height, PixelLayout.RGB);
        var pixels = picture.pixels();
        for (var i = 0; i < pixels.length; i++) {
            pixels[i] = (short) random.nextInt(65536);
        }
        return picture;
    }

    /** The samples libtiff decodes, uncompressed and without a predictor, as unsigned little-endian values. */
    private static long[] libtiffSamples(byte[] file) throws IOException {
        var output = LibTiff.tiffcp(file, List.of("-c", "none", "-s"));
        var raw = LibTiff.RawStrips.read(output);
        var bytes = raw.bits() / 8;
        var data = raw.data();
        var values = new long[data.length / bytes];
        var little = output[0] == 'I';
        for (var i = 0; i < values.length; i++) {
            var value = 0L;
            for (var b = 0; b < bytes; b++) {
                var shift = little ? 8 * b : 8 * (bytes - 1 - b);
                value |= (long) (data[i * bytes + b] & 0xFF) << shift;
            }
            values[i] = value;
        }
        return values;
    }

    @ParameterizedTest(name = "bigEndian={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("32-bit unsigned samples widen 16-bit ones exactly, with the horizontal predictor, and decode back")
    void thirtyTwoBit(boolean bigEndian) throws IOException, MediaException.Unsupported, MediaException,
            InterruptedException {
        LibTiff.assume("tiffcp");
        var picture = rgb16(23, 9, 1);
        var file = TiffEncoder.encode(picture, TiffEncoderOptions.builder().depth(TiffEncoderOptions.Depth.THIRTY_TWO)
                .bigEndian(bigEndian).build());
        var samples = libtiffSamples(file);
        var pixels = picture.pixels();
        for (var i = 0; i < pixels.length; i++) {
            assertEquals((pixels[i] & 0xFFFFL) * 65537, samples[i], "sample " + i);
        }
        assertArrayEquals(pixels, rgb(TiffDecoder.decode(MediaSource.of(file), CHANNELS).picture()));
    }

    /** The red, green and blue samples of a decoded picture, at 16 bits. */
    private static short[] rgb(com.github.auties00.smalt.image.Picture picture) throws MediaException.Unsupported,
            MediaException.CapacityExceeded {
        var rgba = com.github.auties00.smalt.image.ops.ImageOps.toRgba16(picture);
        var out = new short[rgba.width() * rgba.height() * 3];
        for (var i = 0; i < rgba.width() * rgba.height(); i++) {
            var at = (i / rgba.width()) * rgba.stride() + (i % rgba.width()) * 4;
            for (var c = 0; c < 3; c++) {
                out[i * 3 + c] = rgba.pixels()[at + c];
            }
        }
        return out;
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"EIGHT", "SIXTEEN", "THIRTY_TWO"})
    @DisplayName("signed samples store v - 2^(n-1), as libtiff reads them, and decode back")
    void signed(String depthName) throws IOException, MediaException.Unsupported, MediaException, InterruptedException {
        LibTiff.assume("tiffcp");
        var depth = TiffEncoderOptions.Depth.valueOf(depthName);
        var picture = rgb16(17, 11, 2);
        var file = TiffEncoder.encode(picture, TiffEncoderOptions.builder().depth(depth).signedSamples(true)
                .compression(TiffCompression.DEFLATE).build());
        try (var pages = TiffDecoder.openPages(MediaSource.of(file))) {
            assertEquals(TiffSampleFormat.of(2), pages.page(0).sampleFormat());
        }
        var bits = depth == TiffEncoderOptions.Depth.EIGHT ? 8 : depth == TiffEncoderOptions.Depth.SIXTEEN ? 16 : 32;
        var samples = libtiffSamples(file);
        var eight = (Channel8Picture) com.github.auties00.smalt.image.ops.ImageOps.toChannel8(picture);
        var pixels = picture.pixels();
        for (var i = 0; i < pixels.length; i++) {
            long unsigned = switch (bits) {
                case 8 -> eight.pixels()[i] & 0xFF;
                case 16 -> pixels[i] & 0xFFFF;
                default -> (pixels[i] & 0xFFFFL) * 65537;
            };
            var signed = unsigned - (1L << (bits - 1));
            var mask = bits == 64 ? -1L : (1L << bits) - 1;
            assertEquals(signed & mask, samples[i], "sample " + i);
        }
        var decoded = TiffDecoder.decode(MediaSource.of(file), CHANNELS).picture();
        assertArrayEquals(rgb(bits == 8 ? eight : picture), rgb(decoded));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"HALF_FLOAT", "DOUBLE"})
    @DisplayName("half and double floats store the float samples rounded or widened, with the floating-point predictor")
    void floats(String depthName) throws IOException, MediaException.Unsupported, MediaException, InterruptedException {
        LibTiff.assume("tiffcp");
        var depth = TiffEncoderOptions.Depth.valueOf(depthName);
        var random = new Random(3);
        var picture = ChannelFloatPicture.allocate(19, 7, PixelLayout.RGB);
        var pixels = picture.pixels();
        for (var i = 0; i < pixels.length; i++) {
            pixels[i] = (float) (random.nextGaussian() * 3);
        }
        var file = TiffEncoder.encode(picture, TiffEncoderOptions.builder().depth(depth)
                .predictor(TiffPredictor.FLOATING_POINT).compression(TiffCompression.DEFLATE).build());
        var samples = libtiffSamples(file);
        var decoded = (ChannelFloatPicture) TiffDecoder.decode(MediaSource.of(file), CHANNELS).picture();
        for (var i = 0; i < pixels.length; i++) {
            if (depth == TiffEncoderOptions.Depth.HALF_FLOAT) {
                var half = Float.floatToFloat16(pixels[i]);
                assertEquals(half & 0xFFFF, samples[i], "sample " + i);
                assertEquals(Float.float16ToFloat(half), decoded.pixels()[i], "decoded " + i);
            } else {
                assertEquals(Double.doubleToRawLongBits(pixels[i]), samples[i], "sample " + i);
                assertEquals(pixels[i], decoded.pixels()[i], "decoded " + i);
            }
        }
    }

    @ParameterizedTest(name = "16-bit={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("L*a*b* pages hold the CIE values of sRGB colors and render as libtiff renders them")
    void lab(boolean wide) throws IOException, MediaException.Unsupported, MediaException, InterruptedException {
        LibTiff.assume("tiffcp", "tiff2rgba");
        // red, green, blue, white, black: the L*a*b* (D65) of the sRGB primaries, as published to two decimals
        // (Bruce Lindbloom's and EasyRGB's color calculators)
        int[][] colors = {{255, 0, 0}, {0, 255, 0}, {0, 0, 255}, {255, 255, 255}, {0, 0, 0}};
        double[][] expected = {{53.24, 80.09, 67.20}, {87.73, -86.18, 83.18}, {32.30, 79.19, -107.86}, {100, 0, 0},
                {0, 0, 0}};
        var picture = RgbaPicture.allocate(colors.length, 1, false);
        for (var i = 0; i < colors.length; i++) {
            for (var c = 0; c < 3; c++) {
                picture.pixels()[i * 4 + c] = (byte) colors[i][c];
            }
            picture.pixels()[i * 4 + 3] = (byte) 0xFF;
        }
        var file = TiffEncoder.encode(picture, TiffEncoderOptions.builder().layout(TiffEncoderOptions.Layout.LAB)
                .depth(wide ? TiffEncoderOptions.Depth.SIXTEEN : TiffEncoderOptions.Depth.EIGHT).build());
        try (var pages = TiffDecoder.openPages(MediaSource.of(file))) {
            assertEquals(TiffPhotometric.CIELAB, pages.page(0).photometric());
            var whitePoint = pages.tags(0).stream().filter(tag -> tag.number() == 318).findFirst().orElseThrow();
            assertArrayEquals(new double[]{0.3127, 0.3290}, whitePoint.doubles(), 1e-4);
        }
        var samples = libtiffSamples(file);
        for (var i = 0; i < colors.length; i++) {
            double l;
            double a;
            double b;
            if (wide) {
                l = samples[i * 3] * 100.0 / 65535;
                a = (short) samples[i * 3 + 1] / 256.0;
                b = (short) samples[i * 3 + 2] / 256.0;
            } else {
                l = samples[i * 3] * 100.0 / 255;
                a = (byte) samples[i * 3 + 1];
                b = (byte) samples[i * 3 + 2];
            }
            // half a code of quantization, and the two decimals of the published values
            var lStep = 100.0 / (wide ? 65535 : 255) / 2 + 0.005;
            var abStep = (wide ? 1 / 256.0 : 1) / 2 + 0.005;
            assertEquals(expected[i][0], l, lStep, "L* of color " + i);
            assertEquals(expected[i][1], a, abStep, "a* of color " + i);
            assertEquals(expected[i][2], b, abStep, "b* of color " + i);
        }
        var rendered = LibTiff.rgba(file);
        assertNotNull(rendered);
        assertArrayEquals(rendered, rgba(TiffDecoder.decode(MediaSource.of(file)).picture()));
    }

    private static byte[] rgba(com.github.auties00.smalt.image.Picture picture) throws MediaException.Unsupported,
            MediaException.CapacityExceeded {
        var packed = com.github.auties00.smalt.image.ops.ImageOps.toRgba(picture);
        var out = new byte[packed.width() * packed.height() * 4];
        for (var y = 0; y < packed.height(); y++) {
            System.arraycopy(packed.pixels(), y * packed.stride(), out, y * packed.width() * 4, packed.width() * 4);
        }
        return out;
    }

    private static double psnr(byte[] a, byte[] b, int max) {
        var sum = 0.0;
        var count = 0;
        for (var i = 0; i < a.length; i++) {
            if (i % 4 == 3) {
                continue;
            }
            var d = (a[i] & 0xFF) - (b[i] & 0xFF);
            sum += d * d;
            count++;
        }
        return sum == 0 ? Double.POSITIVE_INFINITY : 10 * Math.log10((double) max * max / (sum / count));
    }

    @Test
    @DisplayName("RGB JPEG streams code the RGB samples without a color transform and decode like libtiff")
    void rgbJpeg() throws IOException, MediaException.Unsupported, MediaException, InterruptedException {
        LibTiff.assume("tiff2rgba", "tiffcp");
        var picture = TiffEncoderTest.picture(70, 45, false, false, 4);
        var options = TiffEncoderOptions.builder().compression(TiffCompression.JPEG).layout(TiffEncoderOptions.Layout.RGB)
                .strips(16).jpegOptions(JpegEncoderOptions.builder().quality(92).colorSpace(JpegEncoderOptions.ColorSpace.RGB)
                        .build()).build();
        var file = TiffEncoder.encode(picture, options);
        try (var pages = TiffDecoder.openPages(MediaSource.of(file))) {
            assertEquals(TiffPhotometric.RGB, pages.page(0).photometric());
            assertTrue(pages.tags(0).stream().noneMatch(tag -> tag.number() == 347), "no JPEGTables");
        }
        var smalt = rgba(TiffDecoder.decode(MediaSource.of(file)).picture());
        assertArrayEquals(LibTiff.rgba(file), smalt, "pixels decoded by libtiff");
        assertTrue(psnr(rgba(picture), smalt, 255) > 34, "PSNR " + psnr(rgba(picture), smalt, 255));
    }

    @Test
    @DisplayName("CMYK JPEG streams hold the ink amounts as TIFF stores them, decoded alike by libtiff and Smalt")
    void cmykJpeg() throws IOException, MediaException.Unsupported, MediaException, InterruptedException {
        LibTiff.assume("tiffcp");
        var random = new Random(5);
        var picture = Channel8Picture.allocate(40, 24, PixelLayout.CMYK);
        var pixels = picture.pixels();
        for (var y = 0; y < 24; y++) {
            for (var x = 0; x < 40; x++) {
                for (var c = 0; c < 4; c++) {
                    pixels[(y * 40 + x) * 4 + c] = (byte) (x * 6 + c * 40 + y * 2 + random.nextInt(4));
                }
            }
        }
        var options = TiffEncoderOptions.builder().compression(TiffCompression.JPEG).layout(TiffEncoderOptions.Layout.CMYK)
                .tiles(16, 16).jpegOptions(JpegEncoderOptions.builder().quality(95)
                        .colorSpace(JpegEncoderOptions.ColorSpace.CMYK).build()).build();
        var file = TiffEncoder.encode(picture, options);
        var decoded = (Channel8Picture) TiffDecoder.decode(MediaSource.of(file), CHANNELS).picture();
        var samples = libtiffSamples(file);
        var error = 0.0;
        for (var i = 0; i < pixels.length; i++) {
            assertEquals(samples[i], decoded.pixels()[i] & 0xFF, "sample " + i);
            var d = (pixels[i] & 0xFF) - (decoded.pixels()[i] & 0xFF);
            error += d * d;
        }
        var psnr = 10 * Math.log10(255.0 * 255 / (error / pixels.length));
        assertTrue(psnr > 38, "PSNR " + psnr + ": the inks are not inverted");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"YUV420", "MONOCHROME", "RGB"})
    @DisplayName("12-bit JPEG streams decode in libtiff to Smalt's samples")
    void twelveBitJpeg(String kind) throws IOException, MediaException.Unsupported, MediaException,
            InterruptedException {
        LibTiff.assume("tiffcp");
        var random = new Random(6);
        var picture = Rgba16Picture.allocate(48, 40, false);
        var pixels = picture.pixels();
        for (var y = 0; y < 40; y++) {
            for (var x = 0; x < 48; x++) {
                var at = (y * 48 + x) * 4;
                pixels[at] = (short) (x * 1300 + random.nextInt(64));
                pixels[at + 1] = (short) (y * 1500 + random.nextInt(64));
                pixels[at + 2] = (short) ((x + y) * 700);
                pixels[at + 3] = (short) 0xFFFF;
            }
        }
        var jpeg = JpegEncoderOptions.builder().quality(95).precision(12);
        var layout = TiffEncoderOptions.Layout.AUTO;
        switch (kind) {
            case "YUV420" -> jpeg.chromaFormat(ChromaFormat.YUV420);
            case "MONOCHROME" -> jpeg.chromaFormat(ChromaFormat.MONOCHROME);
            default -> {
                jpeg.colorSpace(JpegEncoderOptions.ColorSpace.RGB);
                layout = TiffEncoderOptions.Layout.RGB;
            }
        }
        var file = TiffEncoder.encode(picture, TiffEncoderOptions.builder().compression(TiffCompression.JPEG)
                .layout(layout).strips(16).jpegOptions(jpeg.build()).build());
        try (var pages = TiffDecoder.openPages(MediaSource.of(file))) {
            assertEquals(12, pages.page(0).bitsPerSample());
        }
        var options = ImageDecoderOptions.builder().highBitDepth(true).build();
        var decoded = (Rgba16Picture) TiffDecoder.decode(MediaSource.of(file), options).picture();
        if (!kind.equals("YUV420")) {
            // libtiff returns the decoded components (Y'CbCr ones are converted only by its RGBA reader)
            var samples = LibTiff.RawStrips.read(LibTiff.tiffcp(file, List.of("-c", "none")));
            assertEquals(12, samples.bits());
            var channels = kind.equals("MONOCHROME") ? 1 : 3;
            var data = samples.data();
            for (var i = 0; i < 48 * 40 * channels; i++) {
                // two 12-bit samples in three bytes, most significant bits first
                var bit = i * 12;
                var value = ((data[bit / 8] & 0xFF) << 8 | (data[bit / 8 + 1] & 0xFF)) >> (4 - bit % 8) & 0xFFF;
                var pixel = i / channels;
                var expected = Math.round((decoded.pixels()[pixel * 4 + i % channels] & 0xFFFF) * 4095.0 / 65535);
                assertEquals(expected, value, "sample " + i);
            }
        }
        var error = 0.0;
        var source = kind.equals("MONOCHROME") ? null : pixels;
        for (var i = 0; i < pixels.length; i++) {
            if (i % 4 == 3 || source == null) {
                continue;
            }
            var d = ((pixels[i] & 0xFFFF) - (decoded.pixels()[i] & 0xFFFF)) / 16.0;
            error += d * d;
        }
        if (source != null) {
            var psnr = 10 * Math.log10(4095.0 * 4095 / (error / (pixels.length * 3 / 4)));
            assertTrue(psnr > 40, "PSNR " + psnr);
        }
    }

    @Test
    @DisplayName("refuses the combinations the encodings cannot hold")
    void refusals() {
        assertThrows(IllegalArgumentException.class, () -> TiffEncoderOptions.builder()
                .layout(TiffEncoderOptions.Layout.LAB).depth(TiffEncoderOptions.Depth.FLOAT).build());
        assertThrows(IllegalArgumentException.class, () -> TiffEncoderOptions.builder().signedSamples(true)
                .depth(TiffEncoderOptions.Depth.FLOAT).build());
        assertThrows(IllegalArgumentException.class, () -> TiffEncoderOptions.builder().signedSamples(true)
                .compression(TiffCompression.JPEG).build());
        assertThrows(IllegalArgumentException.class, () -> TiffEncoderOptions.builder().compression(TiffCompression.JPEG)
                .layout(TiffEncoderOptions.Layout.CMYK).build());
        assertThrows(IllegalArgumentException.class, () -> TiffEncoderOptions.builder().compression(TiffCompression.JPEG)
                .jpegOptions(JpegEncoderOptions.builder().precision(12).build()).depth(TiffEncoderOptions.Depth.EIGHT)
                .build());
    }
}

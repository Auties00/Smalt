package com.github.auties00.smalt.image.jpeg;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.io.MediaSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static com.github.auties00.smalt.image.jpeg.JpegTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks that the encoder reproduces libjpeg's cjpeg byte for byte on the libjpeg-turbo and IJG
 * test images, using the MD5 sums of libjpeg-turbo's CMake test suite and a matrix of MD5 sums of
 * {@code cjpeg -dct int -baseline} (libjpeg-turbo 3.1.3) over crops, subsamplings, qualities,
 * Huffman optimization and restart intervals (cjpeg-md5.csv).
 */
class JpegEncoderConformanceTest {
    static List<Arguments> cjpegMatrix() throws IOException {
        var cases = new ArrayList<Arguments>();
        try (var reader = new BufferedReader(new InputStreamReader(
                JpegEncoderConformanceTest.class.getResourceAsStream("cjpeg-md5.csv"), StandardCharsets.US_ASCII))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                var f = line.split(",");
                cases.add(Arguments.of(Integer.parseInt(f[0]), Integer.parseInt(f[1]), ChromaFormat.valueOf(f[2]),
                        Integer.parseInt(f[3]), Boolean.parseBoolean(f[4]), Integer.parseInt(f[5]), f[6]));
            }
        }
        return cases;
    }

    @ParameterizedTest(name = "{0}x{1} {2} q{3} optimize={4} restart={5}")
    @MethodSource("cjpegMatrix")
    @DisplayName("matches cjpeg -dct int byte for byte")
    void matchesCjpeg(int width, int height, ChromaFormat format, int quality, boolean optimize, int restart, String md5)
            throws IOException, MediaException.Unsupported, MediaException.CapacityExceeded {
        var ppm = parsePnm(JpegTestVectors.testorigPpm());
        var rgb = new byte[width * height * 3];
        for (var y = 0; y < height; y++) {
            System.arraycopy(ppm.pixels(), y * ppm.width() * 3, rgb, y * width * 3, width * 3);
        }
        var jpeg = JpegEncoder.encode(rgba(width, height, rgb), JpegEncoderOptions.builder().quality(quality)
                .chromaFormat(format).optimizeHuffman(optimize).restartInterval(restart).build());
        assertEquals(md5, md5(jpeg));
    }

    private static JpegEncoderOptions standard(ChromaFormat format) {
        return JpegEncoderOptions.builder().quality(75).chromaFormat(format).optimizeHuffman(false).build();
    }

    @Test
    @DisplayName("testorig.ppm at q75 4:2:0 equals libjpeg-turbo's testimgint.jpg (cjpeg -dct int)")
    void testimgint() throws IOException, MediaException.Unsupported, MediaException.CapacityExceeded {
        var ppm = parsePnm(JpegTestVectors.testorigPpm());
        var jpeg = JpegEncoder.encode(rgba(ppm.width(), ppm.height(), ppm.pixels()), standard(ChromaFormat.YUV420));
        assertEquals("9a68f56bc76e466aa7e52f415d0f4a5f", md5(jpeg));
        assertArrayEquals(JpegTestVectors.testimgint(), jpeg);
    }

    @Test
    @DisplayName("encodes libjpeg-turbo 3.2.1's testorig.png, its cjpeg source, as cjpeg -dct int does")
    void testorigPng() throws IOException, MediaException, MediaException.Unsupported, InterruptedException {
        // 3.2.1 replaced testorig.ppm with testorig.png (within one level of it); cjpeg reads its pixels from a PPM
        var png = com.github.auties00.smalt.image.png.PngDecoder.decode(MediaSource.of(java.nio.file.Files.readAllBytes(
                com.github.auties00.smalt.testkit.Conformance.vector("ljt-testorig.png"))), ImageDecoderOptions.defaults());
        var width = png.picture().width();
        var height = png.picture().height();
        var rgba = com.github.auties00.smalt.testkit.image.RasterTesting.tight(png.picture());
        var rgb = new byte[width * height * 3];
        for (var pixel = 0; pixel < rgb.length / 3; pixel++) {
            System.arraycopy(rgba, 4 * pixel, rgb, 3 * pixel, 3);
        }
        var jpeg = JpegEncoder.encode(rgba(width, height, rgb), standard(ChromaFormat.YUV420));
        com.github.auties00.smalt.testkit.Oracle.assume(com.github.auties00.smalt.testkit.Oracle.Tool.CJPEG);
        var input = com.github.auties00.smalt.testkit.image.RasterTesting.write("testorig-png.ppm",
                writePnm(width, height, 3, rgb));
        var theirs = com.github.auties00.smalt.testkit.Oracle.run(com.github.auties00.smalt.testkit.Oracle.Tool.CJPEG,
                java.time.Duration.ofMinutes(1), java.util.List.of("-dct", "int", input.toString()));
        assertArrayEquals(theirs, jpeg, "cjpeg -dct int");
    }

    @Test
    @DisplayName("embeds libjpeg-turbo's 28 kB test3.icc in APP2 segments as cjpeg -icc does")
    void largeIcc() throws IOException, MediaException, MediaException.Unsupported, InterruptedException {
        var icc = java.nio.file.Files.readAllBytes(com.github.auties00.smalt.testkit.Conformance.vector("ljt-test3.icc"));
        var ppm = parsePnm(JpegTestVectors.testorigPpm());
        var jpeg = JpegEncoder.encode(rgba(ppm.width(), ppm.height(), ppm.pixels()), JpegEncoderOptions.builder()
                .quality(75).chromaFormat(ChromaFormat.YUV420).optimizeHuffman(false)
                .colorProfile(com.github.auties00.smalt.image.color.ColorProfile.parse(icc)).build());
        assertArrayEquals(icc, JpegDecoder.decode(MediaSource.of(jpeg)).iccProfile().orElseThrow(), "the profile");
        com.github.auties00.smalt.testkit.Oracle.assume(com.github.auties00.smalt.testkit.Oracle.Tool.CJPEG);
        var input = com.github.auties00.smalt.testkit.image.RasterTesting.write("testorig-icc.ppm",
                JpegTestVectors.testorigPpm());
        var profile = input.resolveSibling("test3.icc");
        java.nio.file.Files.write(profile, icc);
        var theirs = com.github.auties00.smalt.testkit.Oracle.run(com.github.auties00.smalt.testkit.Oracle.Tool.CJPEG,
                java.time.Duration.ofMinutes(1), java.util.List.of("-dct", "int", "-icc", profile.toString(),
                        input.toString()));
        assertArrayEquals(theirs, jpeg, "cjpeg -dct int -icc test3.icc");
    }

    @Test
    @DisplayName("IJG testimg.ppm at q75 4:2:0 equals IJG's testimg.jpg")
    void ijgTestimg() throws IOException, MediaException.Unsupported, MediaException.CapacityExceeded {
        var ppm = parsePnm(JpegTestVectors.ijgTestimgPpm());
        var jpeg = JpegEncoder.encode(rgba(ppm.width(), ppm.height(), ppm.pixels()), standard(ChromaFormat.YUV420));
        assertArrayEquals(JpegTestVectors.ijgTestimgJpg(), jpeg);
    }

    @Test
    @DisplayName("grayscale q75 equals cjpeg -gray -dct int, and decodes to djpeg's reference")
    void gray() throws IOException, MediaException.Unsupported, MediaException, InterruptedException {
        var ppm = parsePnm(JpegTestVectors.testorigPpm());
        var jpeg = JpegEncoder.encode(rgba(ppm.width(), ppm.height(), ppm.pixels()), standard(ChromaFormat.MONOCHROME));
        assertEquals("72b51f894b8f4a10b3ee3066770aa38d", md5(jpeg));
        var decoded = (YuvPicture) JpegDecoder.decode(MediaSource.of(jpeg), ImageDecoderOptions.defaults()).picture();
        assertEquals("8d3596c56eace32f205deccc229aa5ed", md5(writePnm(decoded.width(), decoded.height(), 1, luma(decoded))));
    }

    @Test
    @DisplayName("4:4:4 q75 decodes to djpeg's reference with rows 1..6 skipped")
    void yuv444() throws IOException, MediaException.Unsupported, MediaException, InterruptedException {
        var ppm = parsePnm(JpegTestVectors.testorigPpm());
        var jpeg = JpegEncoder.encode(rgba(ppm.width(), ppm.height(), ppm.pixels()), standard(ChromaFormat.YUV444));
        var decoded = JpegDecoder.decode(MediaSource.of(jpeg), ImageDecoderOptions.defaults()).picture();
        var rgb = toRgb(decoded, true);
        var rowBytes = decoded.width() * 3;
        var kept = new byte[rgb.length - 6 * rowBytes];
        System.arraycopy(rgb, 0, kept, 0, rowBytes);
        System.arraycopy(rgb, 7 * rowBytes, kept, rowBytes, rgb.length - 7 * rowBytes);
        assertEquals("5606f86874cf26b8fcee1117a0a436a6", md5(writePnm(decoded.width(), decoded.height() - 6, 3, kept)));
    }

    @Test
    @DisplayName("testorig.jpg decoded with rows 15..31 skipped matches djpeg -skip 15,31")
    void skip() throws IOException, MediaException, InterruptedException {
        var decoded = JpegDecoder.decode(MediaSource.of(JpegTestVectors.testorig()), ImageDecoderOptions.defaults()).picture();
        var rgb = toRgb(decoded, true);
        var rowBytes = decoded.width() * 3;
        var kept = new byte[rgb.length - 17 * rowBytes];
        System.arraycopy(rgb, 0, kept, 0, 15 * rowBytes);
        System.arraycopy(rgb, 32 * rowBytes, kept, 15 * rowBytes, rgb.length - 32 * rowBytes);
        assertEquals("c4c65c1e43d7275cd50328a61e6534f0", md5(writePnm(decoded.width(), decoded.height() - 17, 3, kept)));
        assertFalse(Arrays.equals(rgb, kept));
    }
}

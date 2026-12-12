package com.github.auties00.smalt.internal.subtitle.bitmap;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Oracle;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Decodes every image of PngSuite (Willem van Schaik's PNG test suite) with the subtitle PNG decoder and compares
 * the pixels with libpng's ({@code smalt-pngdump}, an independent reader): every color type, bit depth, interlace
 * method, palette and transparency chunk. The corrupt images of the suite (those named {@code x...}) must be
 * refused, as libpng refuses them.
 */
@DisplayName("subtitle PNG images")
class SubtitlePngTest {
    private static final String VECTOR = "PngSuite-2017jul19.tgz";

    /** Reads the PNG files of the suite's tar archive. */
    private static Map<String, byte[]> suite() throws IOException {
        var files = new LinkedHashMap<String, byte[]>();
        try (var in = new GZIPInputStream(Conformance.open(Conformance.vector(VECTOR)))) {
            var header = new byte[512];
            while (in.readNBytes(header, 0, 512) == 512) {
                var name = new String(header, 0, 100, StandardCharsets.US_ASCII).replace("\0", "").strip();
                if (name.isEmpty()) {
                    break;
                }
                var size = Long.parseLong(new String(header, 124, 12, StandardCharsets.US_ASCII).replace("\0", "")
                        .strip(), 8);
                var data = in.readNBytes((int) size);
                in.skipNBytes((512 - size % 512) % 512);
                if (name.endsWith(".png")) {
                    files.put(name.substring(name.lastIndexOf('/') + 1), data);
                }
            }
        }
        return files;
    }

    /** Runs libpng over an image: its RGBA expansion, or {@code null} when libpng refuses it. */
    private static byte[] libpng(String name, byte[] png) throws IOException {
        var file = Conformance.cache("subtitle-png").resolve(name);
        Files.write(file, png);
        var result = Oracle.execute(Oracle.Tool.PNGDUMP, Duration.ofMinutes(1), null, List.of("pixels", file.toString()));
        return result.exitCode() == 0 ? result.stdout() : null;
    }

    private static byte[] pixels(RgbaPicture picture) {
        var out = new byte[picture.width() * picture.height() * 4];
        for (var row = 0; row < picture.height(); row++) {
            System.arraycopy(picture.pixels(), row * picture.stride(), out, row * picture.width() * 4,
                    picture.width() * 4);
        }
        return out;
    }

    @TestFactory
    @DisplayName("every PngSuite image decodes to libpng's pixels, every corrupt one is refused")
    Stream<DynamicTest> pngSuite() throws IOException {
        var files = suite();
        assertTrue(files.size() >= 170, "the images of the suite");
        var tests = new ArrayList<DynamicTest>();
        for (var entry : files.entrySet()) {
            tests.add(DynamicTest.dynamicTest(entry.getKey(), () -> check(entry.getKey(), entry.getValue())));
        }
        return tests.stream();
    }

    private static void check(String name, byte[] png) throws IOException, MediaException.Malformed,
            MediaException.Unsupported.Feature, MediaException.LimitExceeded {
        var expected = libpng(name, png);
        if (name.startsWith("x")) {
            assertEquals(null, expected, "libpng refuses " + name);
            assertThrows(MediaException.class, () -> SubtitlePng.decode(png, MediaLimits.defaults()));
            return;
        }
        assertTrue(expected != null, "libpng reads " + name);
        var picture = SubtitlePng.decode(png, MediaLimits.defaults());
        var width = ByteBuffer.wrap(png, 16, 4).getInt();
        var height = ByteBuffer.wrap(png, 20, 4).getInt();
        assertEquals(width, picture.width());
        assertEquals(height, picture.height());
        assertTrue(picture.hasAlpha());
        if (expected.length == width * height * 8) {
            // a 16-bit image: libpng gives big-endian 16-bit samples, which round to 8 bits
            var rounded = new byte[width * height * 4];
            for (var index = 0; index < rounded.length; index++) {
                var value = (expected[index * 2] & 0xFF) << 8 | expected[index * 2 + 1] & 0xFF;
                rounded[index] = (byte) ((value * 255 + 32767) / 65535);
            }
            expected = rounded;
        }
        assertArrayEquals(expected, pixels(picture), name);
    }

    @Test
    @DisplayName("refuses a datastream that is not PNG, a truncated one and one with a bad CRC")
    void refusals() throws IOException {
        var png = suite().get("basn6a08.png");
        assertThrows(MediaException.Malformed.class, () -> SubtitlePng.decode("GIF89a".getBytes(StandardCharsets.US_ASCII),
                MediaLimits.defaults()));
        for (var length = 8; length < png.length; length += 7) {
            var truncated = Arrays.copyOf(png, length);
            assertThrows(MediaException.class, () -> SubtitlePng.decode(truncated, MediaLimits.defaults()));
        }
        var corrupt = png.clone();
        corrupt[40] ^= 1;
        assertThrows(MediaException.Malformed.class, () -> SubtitlePng.decode(corrupt, MediaLimits.defaults()));
    }

    @Test
    @DisplayName("bounds the picture by the limits")
    void limits() throws IOException {
        var png = suite().get("basn6a08.png");
        var limits = MediaLimits.builder().maxPixels(16).build();
        assertThrows(MediaException.LimitExceeded.class, () -> SubtitlePng.decode(png, limits));
    }
}

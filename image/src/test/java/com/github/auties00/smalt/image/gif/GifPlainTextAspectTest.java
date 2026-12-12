package com.github.auties00.smalt.image.gif;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.PixelDensity;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.image.RasterTesting;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the GIF89a Plain Text Extension, which {@link GifDecoder#readPlainTexts} returns and the
 * decoder does not draw (as ffmpeg does not), and the pixel aspect ratio of the logical screen
 * descriptor, decoded into {@link com.github.auties00.smalt.image.DecodedImage#density()} and
 * written from {@link GifEncoderOptions#density()}, against ffprobe and exiftool.
 */
@DisplayName("GIF plain text and pixel aspect ratio")
class GifPlainTextAspectTest {
    private static final int[] PALETTE = {0xFF0000, 0x00FF00, 0x0000FF, 0xFFFFFF};

    private static byte[] withText() {
        var indices = new byte[16];
        Arrays.fill(indices, (byte) 1);
        return GifFiles.create(4, 4, PALETTE)
                .control(0, 50, -1)
                .plainText(1, 2, 32, 16, 8, 16, 3, 0, "Hello, GIF")
                .image(0, 0, 4, 4, null, false, indices, 2, false)
                .plainText(0, 0, 8, 8, 8, 8, 2, 1, "second")
                .trailer().bytes();
    }

    private static String exiftool(byte[] gif, String name, String tag) throws IOException {
        var file = RasterTesting.write(name, gif);
        var out = Oracle.run(Oracle.Tool.EXIFTOOL, Duration.ofMinutes(1), List.of("-s3", "-GIF:" + tag,
                file.toString()));
        return new String(out, StandardCharsets.UTF_8).strip();
    }

    @Nested
    @DisplayName("Plain Text Extension")
    class PlainText {
        @Test
        @DisplayName("every extension is returned with its grid, cells, colors and text")
        void read() throws IOException, MediaException, InterruptedException {
            var texts = GifDecoder.readPlainTexts(MediaSource.of(withText()));
            assertEquals(List.of(new GifPlainText(0, 1, 2, 32, 16, 8, 16, 3, 0, "Hello, GIF"),
                    new GifPlainText(1, 0, 0, 8, 8, 8, 8, 2, 1, "second")), texts);
        }

        @Test
        @DisplayName("exiftool reads the same text")
        void againstExiftool() throws IOException, MediaException, InterruptedException {
            Oracle.assume(Oracle.Tool.EXIFTOOL);
            var first = GifFiles.create(4, 4, PALETTE).plainText(0, 0, 8, 8, 8, 8, 1, 0, "exif text")
                    .image(0, 0, 4, 4, null, false, new byte[16], 2, false).trailer().bytes();
            assertEquals("exif text", exiftool(first, "plaintext.gif", "Text"));
            assertEquals("exif text", GifDecoder.readPlainTexts(MediaSource.of(first)).getFirst().text());
        }

        @Test
        @DisplayName("the text is not drawn, and the graphic control before it applies to the next image, as in ffmpeg")
        void notDrawn() throws IOException, MediaException, InterruptedException {
            var data = withText();
            var image = GifDecoder.decode(MediaSource.of(data));
            var picture = (RgbaPicture) image.picture();
            var pixels = RasterTesting.tight(picture);
            for (var i = 0; i < 16; i++) {
                assertArrayEquals(new byte[]{0, (byte) 0xFF, 0, (byte) 0xFF}, Arrays.copyOfRange(pixels, i * 4,
                        i * 4 + 4), "pixel " + i + " is the image's green");
            }
            try (var reader = GifDecoder.openAnimation(MediaSource.of(data))) {
                assertEquals(500, reader.read().durationMillis());
            }
            Oracle.assume(Oracle.Tool.FFMPEG);
            var expected = RasterTesting.ffmpegFrames(RasterTesting.write("plaintext-pixels.gif", data), "rgba");
            assertArrayEquals(expected, RasterTesting.tight(picture));
        }

        @Test
        @DisplayName("an extension whose header block is not 12 bytes, or that the input ends inside, is left out")
        void damaged() throws IOException, MediaException, InterruptedException {
            var odd = GifFiles.create(2, 2, PALETTE).raw((byte) 0x21, (byte) 0x01, (byte) 4, (byte) 1, (byte) 2,
                    (byte) 3, (byte) 4, (byte) 2, (byte) 'h', (byte) 'i', (byte) 0)
                    .image(0, 0, 2, 2, null, false, new byte[4], 2, false).trailer().bytes();
            assertTrue(GifDecoder.readPlainTexts(MediaSource.of(odd)).isEmpty());
            var whole = GifFiles.create(2, 2, PALETTE).plainText(0, 0, 8, 8, 8, 8, 1, 0, "cut here").bytes();
            var cut = Arrays.copyOf(whole, whole.length - 4);
            assertTrue(GifDecoder.readPlainTexts(MediaSource.of(cut)).isEmpty());
            assertEquals(1, GifDecoder.readPlainTexts(MediaSource.of(whole)).size());
        }
    }

    @Nested
    @DisplayName("pixel aspect ratio")
    class Aspect {
        private static byte[] withAspect(int value) {
            var data = GifFiles.create(4, 4, PALETTE).image(0, 0, 4, 4, null, false, new byte[16], 2, false)
                    .trailer().bytes();
            data[12] = (byte) value;
            return data;
        }

        @ParameterizedTest(name = "N={0}")
        @ValueSource(ints = {1, 33, 49, 113, 255})
        @DisplayName("a stored ratio N decodes to a pixel aspect ratio of (N + 15) / 64, as ffprobe and exiftool do")
        void decoded(int value) throws IOException, MediaException, InterruptedException {
            var data = withAspect(value);
            var density = GifDecoder.decode(MediaSource.of(data)).density().orElseThrow();
            assertEquals(PixelDensity.ofAspectRatio(64, value + 15), density);
            assertEquals((value + 15) / 64.0, density.pixelAspectRatio());
            Oracle.assume(Oracle.Tool.EXIFTOOL);
            assertEquals((value + 15) / 64.0, Double.parseDouble(exiftool(data, "aspect-" + value + ".gif",
                    "PixelAspectRatio")), 1e-4);
            if (value == 255) {
                // ffprobe reports no sample aspect ratio (N/A) for the largest ratio, 270/64; exiftool reads it above
                return;
            }
            Oracle.assume(Oracle.Tool.FFPROBE);
            var probe = new String(Oracle.run(Oracle.Tool.FFPROBE, Duration.ofMinutes(1), List.of("-v", "error",
                    "-show_entries", "stream=sample_aspect_ratio", "-of", "csv=p=0",
                    RasterTesting.write("aspect-ffprobe-" + value + ".gif", data).toString())),
                    StandardCharsets.US_ASCII).strip().split(":");
            assertEquals(density.pixelAspectRatio(), Double.parseDouble(probe[0]) / Double.parseDouble(probe[1]),
                    1e-9);
        }

        @Test
        @DisplayName("no ratio (0) gives no density")
        void none() throws IOException, MediaException, InterruptedException {
            assertTrue(GifDecoder.decode(MediaSource.of(withAspect(0))).density().isEmpty());
        }

        @Test
        @DisplayName("the encoder stores the density's aspect ratio, which the decoder and exiftool read back")
        void encoded() throws IOException, MediaException.Unsupported, MediaException, InterruptedException {
            var picture = RgbaPicture.allocate(6, 3, false);
            var wide = GifEncoder.encode(picture, GifEncoderOptions.builder()
                    .density(PixelDensity.ofDotsPerInch(150, 300)).build());
            assertEquals(113, wide[12] & 0xFF, "2:1 is N = 128 - 15");
            assertEquals(2.0, GifDecoder.decode(MediaSource.of(wide)).density().orElseThrow().pixelAspectRatio());
            var clamped = GifEncoder.encode(picture, GifEncoderOptions.builder()
                    .density(PixelDensity.ofAspectRatio(100, 1)).build());
            assertEquals(1, clamped[12] & 0xFF, "a ratio below 1/4 is clamped");
            var plain = GifEncoder.encode(picture, GifEncoderOptions.defaults());
            assertEquals(0, plain[12]);
            Oracle.assume(Oracle.Tool.EXIFTOOL);
            assertEquals("2", exiftool(wide, "encoded-aspect.gif", "PixelAspectRatio"));
        }
    }
}

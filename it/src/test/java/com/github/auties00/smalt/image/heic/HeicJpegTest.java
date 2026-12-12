package com.github.auties00.smalt.image.heic;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorRange;
import com.github.auties00.smalt.image.MatrixCoefficients;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.image.jpeg.JpegDecoder;
import com.github.auties00.smalt.image.jpeg.JpegEncoder;
import com.github.auties00.smalt.image.jpeg.JpegEncoderOptions;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.HeifBuilder;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Random;

import static com.github.auties00.smalt.testkit.HeifBuilder.essential;
import static com.github.auties00.smalt.testkit.HeifBuilder.plain;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Decodes HEIF files with JPEG items (ISO/IEC 23008-12 Annex H), whose payloads Smalt's own JPEG
 * encoder writes, against the direct decode of each payload. These tests run here because the HEIC
 * decoder of {@code smalt-mpeg} finds the codecs of {@code smalt-image} at run time.
 */
@DisplayName("HEIF with JPEG images")
class HeicJpegTest {
    private static RgbaPicture pattern(int width, int height, long seed, boolean alpha) {
        var picture = RgbaPicture.allocate(width, height, alpha);
        var random = new Random(seed);
        var pixels = picture.pixels();
        for (var y = 0; y < height; y++) {
            for (var x = 0; x < width; x++) {
                var at = y * picture.stride() + 4 * x;
                pixels[at] = (byte) (x * 7 + y);
                pixels[at + 1] = (byte) (y * 5 + random.nextInt(16));
                pixels[at + 2] = (byte) (128 + x - y);
                pixels[at + 3] = (byte) (alpha ? x * 9 + y * 3 : 255);
            }
        }
        return picture;
    }

    private static int[][] planes(Picture picture) {
        return switch (picture) {
            case YuvPicture yuv -> {
                var out = new int[4][];
                out[0] = unpack(yuv.y(), yuv.yStride(), yuv.width(), yuv.height());
                if (yuv.chromaFormat().hasChroma()) {
                    out[1] = unpack(yuv.u(), yuv.uvStride(), yuv.chromaWidth(), yuv.chromaHeight());
                    out[2] = unpack(yuv.v(), yuv.uvStride(), yuv.chromaWidth(), yuv.chromaHeight());
                }
                if (yuv.hasAlpha()) {
                    out[3] = unpack(yuv.alpha(), yuv.alphaStride(), yuv.width(), yuv.height());
                }
                yield out;
            }
            case Yuv16Picture yuv -> {
                var out = new int[4][];
                out[0] = unpack(yuv.y(), yuv.yStride(), yuv.width(), yuv.height());
                if (yuv.chromaFormat().hasChroma()) {
                    out[1] = unpack(yuv.u(), yuv.uvStride(), yuv.chromaWidth(), yuv.chromaHeight());
                    out[2] = unpack(yuv.v(), yuv.uvStride(), yuv.chromaWidth(), yuv.chromaHeight());
                }
                if (yuv.hasAlpha()) {
                    out[3] = unpack(yuv.alpha(), yuv.alphaStride(), yuv.width(), yuv.height());
                }
                yield out;
            }
            default -> throw new AssertionError("not planar: " + picture);
        };
    }

    private static int[] unpack(byte[] plane, int stride, int width, int height) {
        var out = new int[width * height];
        for (var y = 0; y < height; y++) {
            for (var x = 0; x < width; x++) {
                out[y * width + x] = plane[y * stride + x] & 0xFF;
            }
        }
        return out;
    }

    private static int[] unpack(short[] plane, int stride, int width, int height) {
        var out = new int[width * height];
        for (var y = 0; y < height; y++) {
            for (var x = 0; x < width; x++) {
                out[y * width + x] = plane[y * stride + x] & 0xFFFF;
            }
        }
        return out;
    }

    private static void assertSamePlanes(Picture expected, Picture actual) {
        assertEquals(expected.width(), actual.width(), "width");
        assertEquals(expected.height(), actual.height(), "height");
        var want = planes(expected);
        var got = planes(actual);
        for (var plane = 0; plane < 4; plane++) {
            assertArrayEquals(want[plane], got[plane], "plane " + plane);
        }
    }

    private static HeifBuilder heif(String brand) {
        return new HeifBuilder().brands(brand, brand, "mif1", "miaf");
    }

    @Nested
    @DisplayName("JPEG items")
    class Jpeg {
        private static byte[] jpeg(Picture picture) throws MediaException.CapacityExceeded, MediaException.Unsupported {
            return JpegEncoder.encode(picture);
        }

        private static int startOfScan(byte[] jpeg) {
            for (var i = 2; i + 1 < jpeg.length; i++) {
                if ((jpeg[i] & 0xFF) == 0xFF && (jpeg[i + 1] & 0xFF) == 0xDA) {
                    return i;
                }
            }
            throw new AssertionError("no SOS marker");
        }

        @Test
        @DisplayName("an item decodes to the planes of the JPEG decoder, with or without a jpgC property")
        void item() throws IOException, MediaException, InterruptedException {
            var jpeg = jpeg(pattern(70, 45, 1, false));
            var expected = JpegDecoder.decode(MediaSource.of(jpeg)).picture();
            var whole = heif("jpeg");
            whole.primary(whole.item("jpeg", jpeg, plain(HeifBuilder.ispe(70, 45))));
            assertSamePlanes(expected, HeicDecoder.decode(MediaSource.of(whole.build())).picture());
            var split = startOfScan(jpeg);
            var configured = heif("jpeg");
            configured.primary(configured.item("jpeg", Arrays.copyOfRange(jpeg, split, jpeg.length),
                    plain(HeifBuilder.ispe(70, 45)), essential(HeifBuilder.box("jpgC", Arrays.copyOf(jpeg, split)))));
            assertSamePlanes(expected, HeicDecoder.decode(MediaSource.of(configured.build())).picture());
            var info = HeicDecoder.probe(MediaSource.of(configured.build()));
            assertEquals(70, info.width());
            assertEquals(45, info.height());
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = ChromaFormat.class, names = {"MONOCHROME", "YUV422", "YUV444", "YUV440"})
        @DisplayName("an item of another chroma format decodes to the planes of the JPEG decoder")
        void chromaFormats(ChromaFormat format) throws IOException, MediaException.Unsupported, MediaException,
                InterruptedException {
            var jpeg = JpegEncoder.encode(pattern(33, 21, 7, false), JpegEncoderOptions.builder().chromaFormat(format)
                    .build());
            var expected = JpegDecoder.decode(MediaSource.of(jpeg)).picture();
            var builder = heif("jpeg");
            builder.primary(builder.item("jpeg", jpeg, plain(HeifBuilder.ispe(33, 21))));
            var decoded = assertInstanceOf(YuvPicture.class, HeicDecoder.decode(MediaSource.of(builder.build())).picture());
            assertEquals(format, decoded.chromaFormat());
            assertSamePlanes(expected, decoded);
        }

        @Test
        @DisplayName("a grid of JPEG tiles is stitched from the tile decodes")
        void grid() throws IOException, MediaException, InterruptedException {
            var tiles = new ArrayList<Picture>();
            var builder = heif("jpeg");
            var ids = new int[4];
            for (var i = 0; i < 4; i++) {
                var jpeg = jpeg(pattern(32, 32, 10 + i, false));
                tiles.add(JpegDecoder.decode(MediaSource.of(jpeg)).picture());
                ids[i] = builder.item("jpeg", jpeg, plain(HeifBuilder.ispe(32, 32)));
                builder.hidden(ids[i]);
            }
            var grid = builder.idatItem("grid", HeifBuilder.grid(2, 2, 64, 64), plain(HeifBuilder.ispe(64, 64)));
            builder.reference("dimg", grid, ids).primary(grid);
            var decoded = assertInstanceOf(YuvPicture.class, HeicDecoder.decode(MediaSource.of(builder.build())).picture());
            for (var i = 0; i < 4; i++) {
                var tile = (YuvPicture) tiles.get(i);
                var x0 = (i % 2) * 32;
                var y0 = (i / 2) * 32;
                for (var y = 0; y < 32; y++) {
                    for (var x = 0; x < 32; x++) {
                        assertEquals(tile.y()[y * tile.yStride() + x], decoded.y()[(y0 + y) * decoded.yStride() + x0 + x]);
                    }
                }
            }
        }

        @Test
        @DisplayName("the color properties of the item replace the JPEG color")
        void color() throws IOException, MediaException, InterruptedException {
            var jpeg = jpeg(pattern(16, 16, 2, false));
            var builder = heif("jpeg");
            builder.primary(builder.item("jpeg", jpeg, plain(HeifBuilder.ispe(16, 16)),
                    plain(HeifBuilder.nclx(1, 1, 1, false))));
            var picture = assertInstanceOf(YuvPicture.class, HeicDecoder.decode(MediaSource.of(builder.build())).picture());
            assertEquals(MatrixCoefficients.BT709, picture.color().matrix());
            assertEquals(ColorRange.LIMITED, picture.color().range());
        }

        @Test
        @DisplayName("an item that holds no JPEG stream is malformed")
        void notJpeg() {
            var builder = heif("jpeg");
            builder.primary(builder.item("jpeg", new byte[]{1, 2, 3, 4, 5, 6, 7, 8}, plain(HeifBuilder.ispe(8, 8))));
            assertThrows(MediaException.Malformed.class, () -> HeicDecoder.decode(MediaSource.of(builder.build())));
        }
    }


}

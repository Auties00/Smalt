package com.github.auties00.smalt.image.tiff;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.Rgba16Picture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.image.jpeg.JpegEncoder;
import com.github.auties00.smalt.image.jpeg.JpegEncoderOptions;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Throwing;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Covers JPEG-compressed TIFF images (compression 7) whose strips hold lossless JPEG codestreams, as DICOM allows,
 * decoding to exactly the samples coded, and the rejection of DCT strips in a 16-bit image.
 */
@DisplayName("TIFF lossless JPEG strips")
class TiffLosslessJpegTest {
    private static int sample(int x, int y, int c, int bits) {
        return ((x * 37 + y * 11 + c * 101 + (x * y) % 13) * 3) & ((1 << bits) - 1);
    }

    private static YuvPicture gray8(int width, int height, int x0, int y0) {
        var picture = YuvPicture.allocate(width, height, ChromaFormat.MONOCHROME, false, ColorInfo.JPEG);
        for (var y = 0; y < height; y++) {
            for (var x = 0; x < width; x++) {
                picture.y()[y * picture.yStride() + x] = (byte) sample(x0 + x, y0 + y, 0, 8);
            }
        }
        return picture;
    }

    private static Yuv16Picture gray16(int width, int height, int x0, int y0, int bits) {
        var picture = Yuv16Picture.allocate(width, height, ChromaFormat.MONOCHROME, bits, false, ColorInfo.JPEG);
        for (var y = 0; y < height; y++) {
            for (var x = 0; x < width; x++) {
                picture.y()[y * picture.yStride() + x] = (short) sample(x0 + x, y0 + y, 0, bits);
            }
        }
        return picture;
    }

    private interface ChunkCoder {
        Picture picture(int width, int height, int x0, int y0);
    }

    private static List<byte[]> strips(int width, int height, int rows, ChunkCoder coder,
                                       Throwing.Function<Picture, byte[]> encoder) throws Exception {
        var chunks = new ArrayList<byte[]>();
        for (var y0 = 0; y0 < height; y0 += rows) {
            chunks.add(encoder.apply(coder.picture(width, Math.min(rows, height - y0), 0, y0)));
        }
        return chunks;
    }

    private static Picture decode(byte[] tiff) throws IOException, MediaException, InterruptedException {
        return TiffDecoder.decode(MediaSource.of(tiff), ImageDecoderOptions.builder().highBitDepth(true).build())
                .picture();
    }

    @Test
    @DisplayName("12-bit lossless JPEG strips are unpacked most significant bit first")
    void losslessTwelveBit() throws IOException, MediaException, Exception, InterruptedException {
        var options = JpegEncoderOptions.builder().lossless(true).precision(12).chromaFormat(ChromaFormat.MONOCHROME)
                .build();
        var chunks = strips(29, 19, 10, (w, h, x0, y0) -> gray16(w, h, x0, y0, 12),
                picture -> JpegEncoder.encode(picture, options));
        var tiff = CodedTiff.of(29, 19, 1, 12, 7).strips(10).chunks(chunks).bytes();
        var picture = assertInstanceOf(Rgba16Picture.class, decode(tiff));
        for (var y = 0; y < 19; y++) {
            for (var x = 0; x < 29; x++) {
                var value = picture.pixels()[y * picture.stride() + 4 * x] & 0xFFFF;
                assertEquals((sample(x, y, 0, 12) * 65535 * 2 + 4095) / 8190, value, x + "," + y);
            }
        }
    }

    @Test
    @DisplayName("names a DCT strip in a 16-bit image as unsupported")
    void dctSixteenBit() throws Exception {
        var options = JpegEncoderOptions.builder().chromaFormat(ChromaFormat.MONOCHROME).build();
        var chunks = strips(16, 16, 16, TiffLosslessJpegTest::gray8, picture -> JpegEncoder.encode(picture, options));
        var tiff = CodedTiff.of(16, 16, 1, 16, 7).strips(16).chunks(chunks).bytes();
        assertEquals("tiff jpeg 16-bit",
                assertThrows(MediaException.Unsupported.Feature.class, () -> decode(tiff)).feature());
    }
}

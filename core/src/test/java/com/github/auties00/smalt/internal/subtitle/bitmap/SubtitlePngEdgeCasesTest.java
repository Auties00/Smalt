package com.github.auties00.smalt.internal.subtitle.bitmap;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.RgbaPicture;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Decodes PNG images of subtitle bitmaps built byte by byte from the PNG specification (ISO/IEC 15948): the
 * transparency of grayscale and truecolor images in 8 and 16 bits ({@code tRNS}, 11.3.2.1), every filter type
 * (9.2), and the images the decoder rejects: a second or short {@code IHDR}, palettes of an invalid size, an unknown
 * critical chunk (5.4, an ancillary one being skipped), a first chunk other than {@code IHDR}, an indexed image
 * without a palette or with a missing palette entry, invalid sizes, depths, methods and interlace values, and image
 * data that ends early or is not a zlib stream.
 */
@DisplayName("subtitle PNG image edge cases")
class SubtitlePngEdgeCasesTest {
    static byte[] chunk(String type, byte[] body) {
        var out = ByteBuffer.allocate(12 + body.length);
        out.putInt(body.length).put(type.getBytes(StandardCharsets.ISO_8859_1)).put(body);
        var crc = new CRC32();
        crc.update(out.array(), 4, 4 + body.length);
        out.putInt((int) crc.getValue());
        return out.array();
    }

    static byte[] header(int width, int height, int depth, int colorType, int compression, int filter, int interlace) {
        return ByteBuffer.allocate(13).putInt(width).putInt(height).put((byte) depth).put((byte) colorType)
                .put((byte) compression).put((byte) filter).put((byte) interlace).array();
    }

    static byte[] zlib(byte[] raw) {
        var deflater = new Deflater();
        deflater.setInput(raw);
        deflater.finish();
        var out = new ByteArrayOutputStream();
        var buffer = new byte[256];
        while (!deflater.finished()) {
            out.write(buffer, 0, deflater.deflate(buffer));
        }
        deflater.end();
        return out.toByteArray();
    }

    static byte[] png(byte[]... chunks) {
        var out = new ByteArrayOutputStream();
        out.writeBytes(new byte[]{(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'});
        for (var chunk : chunks) {
            out.writeBytes(chunk);
        }
        return out.toByteArray();
    }

    static byte[] bytes(int... values) {
        var result = new byte[values.length];
        for (var index = 0; index < values.length; index++) {
            result[index] = (byte) values[index];
        }
        return result;
    }

    static RgbaPicture decode(byte[] data) throws Exception {
        return SubtitlePng.decode(data, MediaLimits.DEFAULT);
    }

    static int[] pixel(RgbaPicture picture, int x, int y) {
        var at = y * picture.stride() + 4 * x;
        var pixels = picture.pixels();
        return new int[]{pixels[at] & 0xFF, pixels[at + 1] & 0xFF, pixels[at + 2] & 0xFF, pixels[at + 3] & 0xFF};
    }

    static byte[] end() {
        return chunk("IEND", new byte[0]);
    }

    @Nested
    @DisplayName("transparency")
    class Transparency {
        @Test
        @DisplayName("makes the tRNS gray of 8 and 16-bit grayscale images transparent")
        void gray() throws Exception {
            var eight = decode(png(chunk("IHDR", header(2, 1, 8, 0, 0, 0, 0)), chunk("tRNS", bytes(0, 0x40)),
                    chunk("IDAT", zlib(bytes(0, 0x40, 0x80))), end()));
            assertArrayEquals(new int[]{0x40, 0x40, 0x40, 0}, pixel(eight, 0, 0));
            assertArrayEquals(new int[]{0x80, 0x80, 0x80, 255}, pixel(eight, 1, 0));
            var sixteen = decode(png(chunk("IHDR", header(2, 1, 16, 0, 0, 0, 0)), chunk("tRNS", bytes(0x12, 0x34)),
                    chunk("IDAT", zlib(bytes(0, 0x12, 0x34, 0xAB, 0xCD))), end()));
            assertEquals(0, pixel(sixteen, 0, 0)[3]);
            assertArrayEquals(new int[]{0xAB, 0xAB, 0xAB, 255}, pixel(sixteen, 1, 0));
            var shortTransparency = decode(png(chunk("IHDR", header(1, 1, 8, 0, 0, 0, 0)), chunk("tRNS", bytes(0)),
                    chunk("IDAT", zlib(bytes(0, 0))), end()));
            assertEquals(255, pixel(shortTransparency, 0, 0)[3], "a tRNS too short for a gray value is ignored");
        }

        @Test
        @DisplayName("makes the tRNS color of truecolor images transparent, all three samples matching")
        void truecolor() throws Exception {
            var image = decode(png(chunk("IHDR", header(3, 1, 8, 2, 0, 0, 0)),
                    chunk("tRNS", bytes(0, 10, 0, 20, 0, 30)),
                    chunk("IDAT", zlib(bytes(0, 10, 20, 30, 10, 20, 31, 10, 21, 30))), end()));
            assertEquals(0, pixel(image, 0, 0)[3]);
            assertEquals(255, pixel(image, 1, 0)[3], "the blue sample differs");
            assertEquals(255, pixel(image, 2, 0)[3], "the green sample differs");
            var wide = decode(png(chunk("IHDR", header(1, 1, 16, 2, 0, 0, 0)), chunk("tRNS", bytes(0, 1, 0, 2)),
                    chunk("IDAT", zlib(bytes(0, 0, 1, 0, 2, 0, 3))), end()));
            assertEquals(255, pixel(wide, 0, 0)[3], "a tRNS too short for a color is ignored");
        }

        @Test
        @DisplayName("gives palette entries the alphas of tRNS and the others full opacity")
        void palette() throws Exception {
            var image = decode(png(chunk("IHDR", header(2, 1, 8, 3, 0, 0, 0)), chunk("PLTE", bytes(1, 2, 3, 4, 5, 6)),
                    chunk("tRNS", bytes(0x80)), chunk("IDAT", zlib(bytes(0, 0, 1))), end()));
            assertArrayEquals(new int[]{1, 2, 3, 0x80}, pixel(image, 0, 0));
            assertArrayEquals(new int[]{4, 5, 6, 255}, pixel(image, 1, 0));
            assertThrows(MediaException.Malformed.class, () -> decode(png(chunk("IHDR", header(1, 1, 8, 3, 0, 0, 0)),
                    chunk("PLTE", bytes(1, 2, 3)), chunk("IDAT", zlib(bytes(0, 1))), end())));
        }
    }

    @Test
    @DisplayName("reverses every filter type")
    void filters() throws Exception {
        // a 3x5 grayscale image whose rows use filters 0 to 4; each row decodes to 10, 20, 30 plus 5 per row
        var raw = new ByteArrayOutputStream();
        raw.writeBytes(bytes(0, 10, 20, 30));
        raw.writeBytes(bytes(1, 15, 10, 10));
        raw.writeBytes(bytes(2, 5, 5, 5));
        raw.writeBytes(bytes(3, 25 - (20 >> 1), 35 - ((25 + 30) >> 1), 45 - ((35 + 40) >> 1)));
        // paeth: left 0, up 25, corner 0 gives up for the first sample; then each sample predicts from up
        raw.writeBytes(bytes(4, 30 - 25, 40 - 35, 50 - 45));
        var image = decode(png(chunk("IHDR", header(3, 5, 8, 0, 0, 0, 0)), chunk("IDAT", zlib(raw.toByteArray())),
                end()));
        for (var row = 0; row < 5; row++) {
            for (var column = 0; column < 3; column++) {
                assertEquals(10 * (column + 1) + 5 * row, pixel(image, column, row)[0], column + "," + row);
            }
        }
        assertThrows(MediaException.Malformed.class, () -> decode(png(chunk("IHDR", header(1, 1, 8, 0, 0, 0, 0)),
                chunk("IDAT", zlib(bytes(5, 0))), end())));
    }

    @Test
    @DisplayName("skips an unknown ancillary chunk and rejects an unknown critical one")
    void chunks() throws Exception {
        var image = decode(png(chunk("IHDR", header(1, 1, 8, 0, 0, 0, 0)), chunk("tEXt", bytes(65, 0, 66)),
                chunk("IDAT", zlib(bytes(0, 7))), end()));
        assertEquals(7, pixel(image, 0, 0)[0]);
        assertThrows(MediaException.Unsupported.class, () -> decode(png(chunk("IHDR", header(1, 1, 8, 0, 0, 0, 0)),
                chunk("CRIT", bytes(1)), chunk("IDAT", zlib(bytes(0, 7))), end())));
    }

    @Test
    @DisplayName("rejects invalid headers, palettes, chunk orders and image data")
    void invalid() {
        var data = chunk("IDAT", zlib(bytes(0, 7)));
        var good = chunk("IHDR", header(1, 1, 8, 0, 0, 0, 0));
        byte[][][] cases = {
                {good, good, data, end()},
                {chunk("IHDR", new byte[12]), data, end()},
                {chunk("IHDR", header(1, 1, 8, 3, 0, 0, 0)), chunk("PLTE", new byte[0]), data, end()},
                {chunk("IHDR", header(1, 1, 8, 3, 0, 0, 0)), chunk("PLTE", new byte[4]), data, end()},
                {chunk("IHDR", header(1, 1, 8, 3, 0, 0, 0)), chunk("PLTE", new byte[771]), data, end()},
                {chunk("IHDR", header(1, 1, 8, 3, 0, 0, 0)), data, end()},
                {chunk("tEXt", bytes(65, 0, 66)), good, data, end()},
                {chunk("IHDR", header(0, 1, 8, 0, 0, 0, 0)), data, end()},
                {chunk("IHDR", header(1, 0, 8, 0, 0, 0, 0)), data, end()},
                {chunk("IHDR", header(-1, 1, 8, 0, 0, 0, 0)), data, end()},
                {chunk("IHDR", header(1, 1, 3, 0, 0, 0, 0)), data, end()},
                {chunk("IHDR", header(1, 1, 16, 3, 0, 0, 0)), data, end()},
                {chunk("IHDR", header(1, 1, 4, 2, 0, 0, 0)), data, end()},
                {chunk("IHDR", header(1, 1, 8, 5, 0, 0, 0)), data, end()},
                {chunk("IHDR", header(1, 1, 8, 0, 1, 0, 0)), data, end()},
                {chunk("IHDR", header(1, 1, 8, 0, 0, 1, 0)), data, end()},
                {chunk("IHDR", header(1, 1, 8, 0, 0, 0, 2)), data, end()},
                {good, chunk("IDAT", zlib(bytes(0))), end()},
                {good, chunk("IDAT", bytes(1, 2, 3, 4)), end()},
        };
        for (var index = 0; index < cases.length; index++) {
            var image = png(cases[index]);
            assertThrows(MediaException.Malformed.class, () -> decode(image), "case " + index);
        }
    }

    @Test
    @DisplayName("decodes an interlaced image whose passes skip columns and rows it lacks")
    void interlaced() throws Exception {
        // a 2x2 image has pixels in passes 1 (0,0), 6 (1,0) and 7 (0,1 and 1,1)
        var raw = bytes(0, 1, 0, 2, 0, 3, 4);
        var image = decode(png(chunk("IHDR", header(2, 2, 8, 0, 0, 0, 1)), chunk("IDAT", zlib(raw)), end()));
        assertEquals(1, pixel(image, 0, 0)[0]);
        assertEquals(2, pixel(image, 1, 0)[0]);
        assertEquals(3, pixel(image, 0, 1)[0]);
        assertEquals(4, pixel(image, 1, 1)[0]);
    }
}

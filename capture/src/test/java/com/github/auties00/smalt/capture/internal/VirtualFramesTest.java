package com.github.auties00.smalt.capture.internal;

import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.image.ops.ImageOps;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.foreign.Arena;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Checks the memory layouts a virtual camera receives against the layouts the Video4Linux2 and Core Video
 * pixel format definitions give, sample by sample, from pictures whose rows are padded.
 */
@DisplayName("virtual camera frame layouts")
class VirtualFramesTest {
    /**
     * Builds a 4x2 4:2:0 picture with padded rows: luma 10..17, Cb 50..51, Cr 90..91, padding 0xEE.
     */
    private static YuvPicture picture() {
        var pad = (byte) 0xEE;
        var y = new byte[]{10, 11, 12, 13, pad, pad, 14, 15, 16, 17, pad, pad};
        var u = new byte[]{50, 51, pad};
        var v = new byte[]{90, 91, pad};
        return YuvPicture.builder().size(4, 2).chromaFormat(ChromaFormat.YUV420).color(ColorInfo.BT601_LIMITED)
                .luma(y, 6).chroma(u, v, 3).build();
    }

    private static byte[] bytes(int... values) {
        var bytes = new byte[values.length];
        for (var index = 0; index < values.length; index++) {
            bytes[index] = (byte) values[index];
        }
        return bytes;
    }

    @Test
    @DisplayName("planar 4:2:0 keeps the planes at the target strides")
    void planar() {
        try (var arena = Arena.ofConfined()) {
            var luma = arena.allocate(2 * 5);
            var cb = arena.allocate(3);
            var cr = arena.allocate(3);
            VirtualFrames.planar(picture(), luma, 5, cb, cr, 3);
            assertArrayEquals(bytes(10, 11, 12, 13, 0, 14, 15, 16, 17, 0), luma.toArray(JAVA_BYTE));
            assertArrayEquals(bytes(50, 51, 0), cb.toArray(JAVA_BYTE));
            assertArrayEquals(bytes(90, 91, 0), cr.toArray(JAVA_BYTE));
        }
    }

    @Test
    @DisplayName("BGRA holds the RGB the picture's matrix and range give, opaque, at the target stride")
    void bgra() throws Exception {
        var picture = picture();
        var rgba = ImageOps.toRgba(picture);
        try (var arena = Arena.ofConfined()) {
            var target = arena.allocate(2 * 20);
            VirtualFrames.bgra(picture, target, 20);
            for (var y = 0; y < 2; y++) {
                for (var x = 0; x < 4; x++) {
                    var at = y * rgba.stride() + 4 * x;
                    var out = y * 20L + 4L * x;
                    var where = x + "," + y;
                    assertEquals(rgba.pixels()[at + 2], target.get(JAVA_BYTE, out), "blue " + where);
                    assertEquals(rgba.pixels()[at + 1], target.get(JAVA_BYTE, out + 1), "green " + where);
                    assertEquals(rgba.pixels()[at], target.get(JAVA_BYTE, out + 2), "red " + where);
                    assertEquals((byte) 0xFF, target.get(JAVA_BYTE, out + 3), "alpha " + where);
                }
                for (var pad = 16; pad < 20; pad++) {
                    assertEquals(0, target.get(JAVA_BYTE, y * 20L + pad), "padding");
                }
            }
        }
    }

    @Test
    @DisplayName("NV12 interleaves Cb before Cr")
    void semiPlanar() {
        try (var arena = Arena.ofConfined()) {
            var luma = arena.allocate(2 * 4);
            var chroma = arena.allocate(6);
            VirtualFrames.semiPlanar(picture(), luma, 4, chroma, 6);
            assertArrayEquals(bytes(10, 11, 12, 13, 14, 15, 16, 17), luma.toArray(JAVA_BYTE));
            assertArrayEquals(bytes(50, 90, 51, 91, 0, 0), chroma.toArray(JAVA_BYTE));
        }
    }

    @Test
    @DisplayName("UYVY (2vuy) is Cb Y0 Cr Y1, each chroma row covering two luma rows")
    void uyvy() {
        try (var arena = Arena.ofConfined()) {
            var target = arena.allocate(2 * 8);
            VirtualFrames.packed(picture(), target, 8, true);
            assertArrayEquals(bytes(50, 10, 90, 11, 51, 12, 91, 13, 50, 14, 90, 15, 51, 16, 91, 17),
                    target.toArray(JAVA_BYTE));
        }
    }

    @Test
    @DisplayName("YUYV (yuvs) is Y0 Cb Y1 Cr")
    void yuyv() {
        try (var arena = Arena.ofConfined()) {
            var target = arena.allocate(2 * 10);
            VirtualFrames.packed(picture(), target, 10, false);
            assertArrayEquals(bytes(10, 50, 11, 90, 12, 51, 13, 91, 0, 0, 14, 50, 15, 90, 16, 51, 17, 91, 0, 0),
                    target.toArray(JAVA_BYTE));
        }
    }

    @Test
    @DisplayName("a picture of another size or chroma format is refused")
    void check() {
        var picture = picture();
        VirtualFrames.check(picture, 4, 2);
        assertThrows(IllegalArgumentException.class, () -> VirtualFrames.check(picture, 6, 2));
        var full = YuvPicture.allocate(4, 2, ChromaFormat.YUV444, false, ColorInfo.BT601_LIMITED);
        assertThrows(IllegalArgumentException.class, () -> VirtualFrames.check(full, 4, 2));
        assertThrows(NullPointerException.class, () -> VirtualFrames.check(null, 4, 2));
    }
}

package com.github.auties00.smalt.capture.internal;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.image.ops.ImageOps;

import java.lang.foreign.MemorySegment;
import java.util.Objects;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;

/**
 * Lays the pictures written to a virtual camera out in the device's memory formats.
 *
 * <p>Every format starts from an 8-bit planar 4:2:0 {@link YuvPicture}. The planar ({@code I420}) and
 * semi-planar ({@code NV12}) layouts keep its samples; the packed 4:2:2 layouts ({@code UYVY}, {@code YUYV})
 * repeat each chroma row for the two luma rows it covers, which is how 4:2:0 chroma is upsampled
 * vertically without inventing samples. The packed RGB layout ({@code BGRA}) holds the picture converted to
 * R'G'B'.
 */
public final class VirtualFrames {
    /**
     * Prevents instantiation.
     */
    private VirtualFrames() {
        throw new AssertionError();
    }

    /**
     * Checks that a picture can be written to a session of a size.
     *
     * @param picture the picture to write
     * @param width the session's width
     * @param height the session's height
     * @throws NullPointerException if {@code picture} is {@code null}
     * @throws IllegalArgumentException if the picture is not 4:2:0 or not of the session's size
     */
    public static void check(YuvPicture picture, int width, int height) {
        Objects.requireNonNull(picture, "picture");
        if (picture.chromaFormat() != ChromaFormat.YUV420) {
            throw new IllegalArgumentException("a virtual camera takes 4:2:0 pictures, not " + picture.chromaFormat());
        }
        if (picture.width() != width || picture.height() != height) {
            throw new IllegalArgumentException("the picture is " + picture.width() + "x" + picture.height()
                    + ", the virtual camera takes " + width + "x" + height);
        }
    }

    /**
     * Writes a picture as three planes: luma, then Cb, then Cr.
     *
     * @param picture the picture, checked by {@link #check}
     * @param luma the luma plane, {@code lumaStride} by the picture's height
     * @param lumaStride the bytes per luma row, at least the width
     * @param cb the Cb plane
     * @param cr the Cr plane
     * @param chromaStride the bytes per chroma row of both chroma planes, at least half the width
     */
    public static void planar(YuvPicture picture, MemorySegment luma, long lumaStride, MemorySegment cb,
                              MemorySegment cr, long chromaStride) {
        copyPlane(picture.y(), picture.yStride(), picture.width(), picture.height(), luma, lumaStride);
        copyPlane(picture.u(), picture.uvStride(), picture.chromaWidth(), picture.chromaHeight(), cb, chromaStride);
        copyPlane(picture.v(), picture.uvStride(), picture.chromaWidth(), picture.chromaHeight(), cr, chromaStride);
    }

    /**
     * Writes a picture as a luma plane and an interleaved Cb/Cr plane ({@code NV12}).
     *
     * @param picture the picture, checked by {@link #check}
     * @param luma the luma plane
     * @param lumaStride the bytes per luma row, at least the width
     * @param chroma the interleaved chroma plane, Cb first
     * @param chromaStride the bytes per chroma row, at least the width
     */
    public static void semiPlanar(YuvPicture picture, MemorySegment luma, long lumaStride, MemorySegment chroma,
                                  long chromaStride) {
        copyPlane(picture.y(), picture.yStride(), picture.width(), picture.height(), luma, lumaStride);
        var width = picture.chromaWidth();
        var row = new byte[width * 2];
        var u = picture.u();
        var v = picture.v();
        for (var y = 0; y < picture.chromaHeight(); y++) {
            var source = y * picture.uvStride();
            for (var x = 0; x < width; x++) {
                row[2 * x] = u[source + x];
                row[2 * x + 1] = v[source + x];
            }
            MemorySegment.copy(row, 0, chroma, JAVA_BYTE, y * chromaStride, row.length);
        }
    }

    /**
     * Writes a picture as packed 4:2:2, two pixels in four bytes.
     *
     * @param picture the picture, checked by {@link #check}
     * @param target the packed plane
     * @param stride the bytes per row, at least twice the width
     * @param chromaFirst whether the order is {@code Cb Y0 Cr Y1} ({@code UYVY}, Core Video's {@code 2vuy})
     * rather than {@code Y0 Cb Y1 Cr} ({@code YUYV}, Core Video's {@code yuvs})
     */
    public static void packed(YuvPicture picture, MemorySegment target, long stride, boolean chromaFirst) {
        var width = picture.width();
        var row = new byte[width * 2];
        var luma = picture.y();
        var u = picture.u();
        var v = picture.v();
        var lumaIndex = chromaFirst ? 1 : 0;
        var cbIndex = chromaFirst ? 0 : 1;
        var crIndex = chromaFirst ? 2 : 3;
        for (var y = 0; y < picture.height(); y++) {
            var lumaRow = y * picture.yStride();
            var chromaRow = (y >> 1) * picture.uvStride();
            for (var pair = 0; pair < width / 2; pair++) {
                var out = pair * 4;
                row[out + lumaIndex] = luma[lumaRow + 2 * pair];
                row[out + lumaIndex + 2] = luma[lumaRow + 2 * pair + 1];
                row[out + cbIndex] = u[chromaRow + pair];
                row[out + crIndex] = v[chromaRow + pair];
            }
            MemorySegment.copy(row, 0, target, JAVA_BYTE, y * stride, row.length);
        }
    }

    /**
     * Writes a picture as packed 8-bit B, G, R, A, converted with the matrix and range of its color description
     * as {@link ImageOps#toRgba(com.github.auties00.smalt.image.Picture)} converts it, and opaque.
     *
     * @param picture the picture, checked by {@link #check}, whose RGBA form fits one array
     * @param target the packed plane
     * @param stride the bytes per row, at least four times the width
     */
    public static void bgra(YuvPicture picture, MemorySegment target, long stride) {
        RgbaPicture rgba;
        try {
            rgba = ImageOps.toRgba(picture);
        } catch (MediaException.Unsupported | MediaException.CapacityExceeded impossible) {
            throw new AssertionError("a checked 4:2:0 picture converts to RGBA", impossible);
        }
        var width = picture.width();
        var pixels = rgba.pixels();
        var row = new byte[4 * width];
        for (var y = 0; y < picture.height(); y++) {
            var from = y * rgba.stride();
            for (var x = 0; x < width; x++) {
                row[4 * x] = pixels[from + 4 * x + 2];
                row[4 * x + 1] = pixels[from + 4 * x + 1];
                row[4 * x + 2] = pixels[from + 4 * x];
                row[4 * x + 3] = (byte) 0xFF;
            }
            MemorySegment.copy(row, 0, target, JAVA_BYTE, y * stride, row.length);
        }
    }

    /**
     * Copies the rows of a plane.
     *
     * @param source the source samples
     * @param sourceStride the source row stride
     * @param width the samples per row
     * @param height the rows
     * @param target the target memory
     * @param targetStride the target row stride
     */
    private static void copyPlane(byte[] source, int sourceStride, int width, int height, MemorySegment target,
                                  long targetStride) {
        for (var y = 0; y < height; y++) {
            MemorySegment.copy(source, y * sourceStride, target, JAVA_BYTE, y * targetStride, width);
        }
    }
}

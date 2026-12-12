package com.github.auties00.smalt.capture.internal.windows;

import com.github.auties00.smalt.capture.HdrCaptureSession;
import com.github.auties00.smalt.capture.internal.CaptureArea;
import com.github.auties00.smalt.capture.internal.Pictures;
import com.github.auties00.smalt.capture.internal.convert.PqEncoder;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.Yuv16Picture;

import java.lang.foreign.MemorySegment;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_LONG_UNALIGNED;
import static java.lang.foreign.ValueLayout.JAVA_SHORT_UNALIGNED;

/**
 * Converts captured images in native memory to the 10-bit BT.2100 PQ pictures of an
 * {@link HdrCaptureSession}.
 *
 * <p>An image is either 16-bit floating-point RGBA ({@code DXGI_FORMAT_R16G16B16A16_FLOAT}), the linear
 * scRGB of a desktop duplicated in high dynamic range, or 8-bit BGRX, whose sRGB values are decoded with the
 * sRGB transfer of IEC 61966-2-1 into scRGB, white at 1.0 as the system itself maps standard content when
 * it duplicates an SDR desktop in floating point. The image is read two rows at a time, the mouse pointer
 * is composed onto those rows (onto the bytes of an 8-bit image, as {@link BgraConverter} does, and in
 * linear light at the display's SDR white onto a floating-point one) and a {@link PqEncoder} encodes them.
 * An image stored rotated is first turned upright into a heap copy, as {@link BgraConverter#rotate} does;
 * the captured area is converted in its even part, and rescaled when that differs from the picture's size.
 * An instance belongs to one thread.
 */
final class HdrConverter {
    /**
     * The linear value of every 8-bit sRGB code, white at 1.
     */
    static final float[] SRGB_TO_LINEAR = srgbTable();

    /**
     * The encoder of the rows.
     */
    private final PqEncoder encoder = new PqEncoder();

    /**
     * The 8-bit rotation of {@link BgraConverter}, reused for 8-bit images.
     */
    private final BgraConverter bgra = new BgraConverter();

    /**
     * One stored row of a rotated floating-point image.
     */
    private long[] line = new long[0];

    /**
     * The upright copy of a rotated floating-point image.
     */
    private long[] upright = new long[0];

    /**
     * The bytes of the row being read.
     */
    private byte[] bytes = new byte[0];

    /**
     * The half-precision samples of the row being read.
     */
    private short[] halves = new short[0];

    /**
     * The linear light of the upper row.
     */
    private float[] upper = new float[0];

    /**
     * The linear light of the lower row.
     */
    private float[] lower = new float[0];

    /**
     * The picture a differently sized area is converted into before rescaling.
     */
    private Yuv16Picture scratch;

    /**
     * Creates a converter whose buffers grow on first use.
     */
    HdrConverter() {
    }

    /**
     * Converts an image.
     *
     * @param memory the memory holding the image
     * @param origin the offset of the first stored row in {@code memory}
     * @param pitch the byte distance between stored rows; may be negative
     * @param width the stored width in pixels
     * @param height the stored height in pixels
     * @param rotation the {@code DXGI_MODE_ROTATION} of the stored image; values other than
     * {@link Dxgi#ROTATE_90}, {@link Dxgi#ROTATE_180} and {@link Dxgi#ROTATE_270} mean upright
     * @param halfFloat {@code true} for 16-bit floating-point RGBA, {@code false} for 8-bit BGRX
     * @param pointer the pointer to compose, or {@code null}
     * @param white the scRGB value of the display's SDR white, at which the pointer of a floating-point image
     * is drawn
     * @param area the rectangle of the upright image to convert, or {@code null} for all of it; the part
     * outside the image is ignored
     * @param out the picture receiving the frame, 10-bit 4:2:0
     * @return whether the image was converted; {@code false} when the captured area has no even part
     * @throws IndexOutOfBoundsException if the image does not fit in {@code memory}
     */
    boolean convert(MemorySegment memory, long origin, long pitch, int width, int height, int rotation,
                    boolean halfFloat, PointerOverlay pointer, float white, CaptureArea area, Yuv16Picture out)
            throws MediaException.LimitExceeded, MediaException.Unsupported, MediaException.CapacityExceeded {
        var turned = rotation == Dxgi.ROTATE_90 || rotation == Dxgi.ROTATE_270;
        var uprightWidth = turned ? height : width;
        var uprightHeight = turned ? width : height;
        var pixelBytes = halfFloat ? 8 : 4;
        var source = memory;
        var sourceOrigin = origin;
        var sourcePitch = pitch;
        if (rotation == Dxgi.ROTATE_90 || rotation == Dxgi.ROTATE_180 || rotation == Dxgi.ROTATE_270) {
            source = halfFloat
                    ? MemorySegment.ofArray(rotate(memory, origin, pitch, width, height, rotation))
                    : MemorySegment.ofArray(bgra.rotate(memory, origin, pitch, width, height, rotation));
            sourceOrigin = 0;
            sourcePitch = (long) pixelBytes * uprightWidth;
        }
        var cropX = 0;
        var cropY = 0;
        var cropWidth = uprightWidth;
        var cropHeight = uprightHeight;
        if (area != null) {
            cropX = area.x();
            cropY = area.y();
            cropWidth = Math.min(area.width(), uprightWidth - cropX);
            cropHeight = Math.min(area.height(), uprightHeight - cropY);
        }
        var evenWidth = Math.max(0, cropWidth) & ~1;
        var evenHeight = Math.max(0, cropHeight) & ~1;
        if (evenWidth == 0 || evenHeight == 0) {
            return false;
        }
        sourceOrigin += cropY * sourcePitch + (long) pixelBytes * cropX;
        var target = out;
        if (evenWidth != out.width() || evenHeight != out.height()) {
            scratch = Pictures.reuse(scratch, evenWidth, evenHeight, out.bitDepth(), out.color());
            target = scratch;
        }
        if (upper.length < 3 * evenWidth) {
            upper = new float[3 * evenWidth];
            lower = new float[3 * evenWidth];
        }
        for (var row = 0; row < evenHeight; row += 2) {
            read(source, sourceOrigin + row * sourcePitch, evenWidth, halfFloat, pointer, white, cropY + row, cropX, upper);
            read(source, sourceOrigin + (row + 1) * sourcePitch, evenWidth, halfFloat, pointer, white, cropY + row + 1,
                    cropX, lower);
            encoder.encode(upper, lower, 0, evenWidth, target, row);
        }
        if (target != out) {
            Pictures.fit(target, out);
        }
        return true;
    }

    /**
     * Reads one row as linear scRGB light, with the pointer composed.
     *
     * @param source the memory holding the image
     * @param offset the offset of the row's first pixel
     * @param width the number of pixels
     * @param halfFloat whether the pixels are 16-bit floating-point RGBA
     * @param pointer the pointer, or {@code null}
     * @param white the scRGB value of SDR white
     * @param rowY the row's index in the upright image
     * @param originX the column of the upright image that the row's first pixel holds
     * @param linear receives red, green and blue of each pixel
     */
    private void read(MemorySegment source, long offset, int width, boolean halfFloat, PointerOverlay pointer,
                      float white, int rowY, int originX, float[] linear) {
        if (halfFloat) {
            if (halves.length < 4 * width) {
                halves = new short[4 * width];
            }
            MemorySegment.copy(source, JAVA_SHORT_UNALIGNED, offset, halves, 0, 4 * width);
            for (var x = 0; x < width; x++) {
                linear[3 * x] = Float.float16ToFloat(halves[4 * x]);
                linear[3 * x + 1] = Float.float16ToFloat(halves[4 * x + 1]);
                linear[3 * x + 2] = Float.float16ToFloat(halves[4 * x + 2]);
            }
            if (pointer != null) {
                pointer.apply(linear, 0, rowY, originX, width, white);
            }
            return;
        }
        if (bytes.length < 4 * width) {
            bytes = new byte[4 * width];
        }
        MemorySegment.copy(source, JAVA_BYTE, offset, bytes, 0, 4 * width);
        if (pointer != null) {
            pointer.apply(bytes, 0, rowY, originX, width);
        }
        for (var x = 0; x < width; x++) {
            linear[3 * x] = SRGB_TO_LINEAR[bytes[4 * x + 2] & 0xFF];
            linear[3 * x + 1] = SRGB_TO_LINEAR[bytes[4 * x + 1] & 0xFF];
            linear[3 * x + 2] = SRGB_TO_LINEAR[bytes[4 * x] & 0xFF];
        }
    }

    /**
     * Turns a stored floating-point image upright, with the mapping of {@link BgraConverter#rotate}.
     *
     * @param memory the memory holding the image
     * @param origin the offset of the first stored row
     * @param pitch the byte distance between stored rows
     * @param width the stored width
     * @param height the stored height
     * @param rotation the rotation, one of {@link Dxgi#ROTATE_90}, {@link Dxgi#ROTATE_180} and
     * {@link Dxgi#ROTATE_270}
     * @return the upright pixels, one 64-bit RGBA value per pixel in native byte order, rows {@code W}
     * pixels long
     */
    long[] rotate(MemorySegment memory, long origin, long pitch, int width, int height, int rotation) {
        var turned = rotation != Dxgi.ROTATE_180;
        var uprightWidth = turned ? height : width;
        var uprightHeight = turned ? width : height;
        var pixels = uprightWidth * uprightHeight;
        if (upright.length < pixels) {
            upright = new long[pixels];
        }
        if (line.length < width) {
            line = new long[width];
        }
        for (var sy = 0; sy < height; sy++) {
            MemorySegment.copy(memory, JAVA_LONG_UNALIGNED, origin + sy * pitch, line, 0, width);
            switch (rotation) {
                case Dxgi.ROTATE_90 -> {
                    var column = uprightWidth - 1 - sy;
                    for (var sx = 0; sx < width; sx++) {
                        upright[sx * uprightWidth + column] = line[sx];
                    }
                }
                case Dxgi.ROTATE_180 -> {
                    var base = (uprightHeight - 1 - sy) * uprightWidth + uprightWidth - 1;
                    for (var sx = 0; sx < width; sx++) {
                        upright[base - sx] = line[sx];
                    }
                }
                default -> {
                    for (var sx = 0; sx < width; sx++) {
                        upright[(uprightHeight - 1 - sx) * uprightWidth + sy] = line[sx];
                    }
                }
            }
        }
        return upright;
    }

    /**
     * Encodes a linear value as an 8-bit sRGB code, the inverse of {@link #SRGB_TO_LINEAR}.
     *
     * @param linear the linear value, white at 1; clamped to 0..1
     * @return the code, rounded to nearest
     */
    static int srgbEncode(float linear) {
        if (!(linear > 0)) {
            return 0;
        }
        if (linear >= 1) {
            return 255;
        }
        var encoded = linear <= 0.0031308 ? 12.92 * linear : 1.055 * StrictMath.pow(linear, 1 / 2.4) - 0.055;
        return (int) Math.round(encoded * 255);
    }

    /**
     * Tabulates the sRGB transfer of IEC 61966-2-1.
     *
     * @return the linear value of every 8-bit code
     */
    private static float[] srgbTable() {
        var table = new float[256];
        for (var code = 0; code < 256; code++) {
            var encoded = code / 255.0;
            table[code] = (float) (encoded <= 0.04045 ? encoded / 12.92 : StrictMath.pow((encoded + 0.055) / 1.055, 2.4));
        }
        return table;
    }
}

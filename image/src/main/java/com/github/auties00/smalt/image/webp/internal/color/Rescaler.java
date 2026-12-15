/* Ports libwebp 1.6.0 (src/utils/rescaler_utils.c, src/dsp/rescaler.c, src/dec/io_dec.c, src/dec/vp8l_dec.c,
   src/dsp/alpha_processing.c). Copyright 2012 Google Inc.; BSD 3-Clause License. Modified for Smalt. */
package com.github.auties00.smalt.image.webp.internal.color;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.internal.limits.LimitChecks;

/**
 * Resamples decoded WebP pictures to another size as libwebp's decoder does when
 * {@code WebPDecoderOptions.use_scaling} is set ({@code dwebp -scale}).
 *
 * <p>Each channel is resampled on its own by an area-averaging filter when it shrinks and by
 * bilinear interpolation when it grows, in 32-bit fixed point, separately along each axis.
 * {@link #lossy} resamples the luma plane, each chroma plane straight from its 4:2:0 size and the
 * alpha plane, then converts every output pixel to RGB, without chroma upsampling;
 * {@link #lossless} resamples premultiplied RGBA and divides the alpha out again.
 *
 * @implNote This implementation follows {@code WebPRescalerInit}, {@code WebPRescalerImport} and
 * {@code WebPRescalerExportRow} with their C row functions, {@code EmitRescaledRGB} and
 * {@code ExportAlpha} of {@code io_dec.c}, and {@code EmitRescaledRowsRGBA} of {@code vp8l_dec.c}
 * with {@code WebPMultARGBRow}. Every unsigned 32-bit quantity of libwebp is a Java {@code int}
 * whose arithmetic wraps the same way, so the output matches libwebp's byte for byte.
 */
public final class Rescaler {
    /**
     * The fixed-point precision of the multiplications.
     */
    private static final int RFIX = 32;

    /**
     * One in the fixed-point format.
     */
    private static final long ONE = 1L << RFIX;

    /**
     * Half of one, the rounding bias.
     */
    private static final long ROUNDER = ONE >>> 1;

    /**
     * The fixed-point precision of the alpha multiplications.
     */
    private static final int MFIX = 24;

    /**
     * Half of one in the alpha fixed-point format.
     */
    private static final long HALF = (1L << MFIX) >>> 1;

    /**
     * {@code 1 / 255} in the alpha fixed-point format.
     */
    private static final long KINV_255 = (1L << MFIX) / 255;

    /**
     * The YUV to RGB conversion.
     */
    private static final YuvDsp DSP = YuvDsp.INSTANCE;

    /**
     * Whether the width grows.
     */
    private final boolean xExpand;

    /**
     * Whether the height grows.
     */
    private final boolean yExpand;

    /**
     * The number of interleaved channels.
     */
    private final int channels;

    /**
     * The horizontal fixed-point scale.
     */
    private final int fxScale;

    /**
     * The vertical fixed-point scale.
     */
    private final int fyScale;

    /**
     * The combined fixed-point scale of a shrink.
     */
    private final int fxyScale;

    /**
     * The vertical increments.
     */
    private final int yAdd;

    /**
     * The vertical decrement.
     */
    private final int ySub;

    /**
     * The horizontal increment.
     */
    private final int xAdd;

    /**
     * The horizontal decrement.
     */
    private final int xSub;

    /**
     * The source width.
     */
    private final int srcWidth;

    /**
     * The source height.
     */
    private final int srcHeight;

    /**
     * The destination width.
     */
    private final int dstWidth;

    /**
     * The destination height.
     */
    private final int dstHeight;

    /**
     * The exported row.
     */
    private final byte[] dst;

    /**
     * The vertical accumulator.
     */
    private int yAccum;

    /**
     * The number of source rows imported.
     */
    private int srcY;

    /**
     * The number of destination rows exported.
     */
    private int dstY;

    /**
     * The accumulated row.
     */
    private int[] irow;

    /**
     * The last imported row.
     */
    private int[] frow;

    /**
     * Constructs a rescaler, as {@code WebPRescalerInit}.
     *
     * @param srcWidth the source width
     * @param srcHeight the source height
     * @param dstWidth the destination width
     * @param dstHeight the destination height
     * @param channels the number of interleaved channels
     */
    private Rescaler(int srcWidth, int srcHeight, int dstWidth, int dstHeight, int channels) {
        this.xExpand = srcWidth < dstWidth;
        this.yExpand = srcHeight < dstHeight;
        this.srcWidth = srcWidth;
        this.srcHeight = srcHeight;
        this.dstWidth = dstWidth;
        this.dstHeight = dstHeight;
        this.channels = channels;
        this.xAdd = xExpand ? dstWidth - 1 : srcWidth;
        this.xSub = xExpand ? srcWidth - 1 : dstWidth;
        this.fxScale = xExpand ? 0 : frac(1, xSub);
        this.yAdd = yExpand ? srcHeight - 1 : srcHeight;
        this.ySub = yExpand ? dstHeight - 1 : dstHeight;
        this.yAccum = yExpand ? ySub : yAdd;
        if (!yExpand) {
            var ratio = Long.divideUnsigned((long) dstHeight * ONE, (long) xAdd * yAdd);
            this.fxyScale = ratio != (ratio & 0xFFFF_FFFFL) ? 0 : (int) ratio;
            this.fyScale = frac(1, ySub);
        } else {
            this.fxyScale = 0;
            this.fyScale = frac(1, xAdd);
        }
        this.irow = new int[channels * dstWidth];
        this.frow = new int[channels * dstWidth];
        this.dst = new byte[channels * dstWidth];
    }

    /**
     * Resamples a lossy picture to RGBA, as libwebp's {@code InitRGBRescaler} pipeline does.
     *
     * @param picture the decoded 4:2:0 picture, with or without alpha
     * @param width the output width, positive
     * @param height the output height, positive
     * @param limits the limits checked before allocating the output
     * @return the RGBA samples, {@code width * 4} bytes per row; the alpha is 255 without an alpha
     * plane
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.Unsupported.Feature if the picture is not 4:2:0
     * @throws MediaException.LimitExceeded if the output exceeds the limits
     */
    public static byte[] lossy(YuvPicture picture, int width, int height, MediaLimits limits)
            throws MediaException.Malformed, MediaException.Unsupported.Feature, MediaException.LimitExceeded {
        if (picture.chromaFormat() != ChromaFormat.YUV420) {
            throw new MediaException.Unsupported.Feature("webp " + picture.chromaFormat(),
                    "WebP lossy pictures are 4:2:0");
        }
        LimitChecks.checkPicture(limits, width, height);
        LimitChecks.checkAllocation(limits, (long) width * height * 4);
        var srcWidth = picture.width();
        var srcHeight = picture.height();
        var uvWidth = (srcWidth + 1) >> 1;
        var uvHeight = (srcHeight + 1) >> 1;
        var scalerY = new Rescaler(srcWidth, srcHeight, width, height, 1);
        var scalerU = new Rescaler(uvWidth, uvHeight, width, height, 1);
        var scalerV = new Rescaler(uvWidth, uvHeight, width, height, 1);
        var out = new byte[width * height * 4];
        var u = new int[width];
        var v = new int[width];
        var y = 0;
        var uvY = 0;
        var row = 0;
        while (y < srcHeight) {
            y += scalerY.importRows(srcHeight - y, picture.y(), y * picture.yStride(), picture.yStride());
            if (scalerU.neededLines(uvHeight - uvY) > 0) {
                var lines = scalerU.importRows(uvHeight - uvY, picture.u(), uvY * picture.uvStride(),
                        picture.uvStride());
                scalerV.importRows(uvHeight - uvY, picture.v(), uvY * picture.uvStride(), picture.uvStride());
                uvY += lines;
            }
            while (scalerY.hasPendingOutput() && scalerU.hasPendingOutput()) {
                scalerY.exportRow();
                scalerU.exportRow();
                scalerV.exportRow();
                for (var x = 0; x < width; x++) {
                    u[x] = scalerU.dst[x] & 0xFF;
                    v[x] = scalerV.dst[x] & 0xFF;
                }
                DSP.yuvToRgbaRow(scalerY.dst, 0, u, v, out, row * width * 4, width);
                row++;
            }
        }
        if (row != height) {
            throw new IllegalStateException("rescaled " + row + " of " + height + " rows");
        }
        var alpha = picture.alpha();
        if (alpha != null) {
            var scalerA = new Rescaler(srcWidth, srcHeight, width, height, 1);
            var stride = picture.alphaStride();
            var alphaRow = 0;
            var a = 0;
            while (a < srcHeight) {
                a += scalerA.importRows(srcHeight - a, alpha, a * stride, stride);
                while (scalerA.hasPendingOutput()) {
                    scalerA.exportRow();
                    var base = alphaRow * width * 4 + 3;
                    for (var x = 0; x < width; x++) {
                        out[base + x * 4] = scalerA.dst[x];
                    }
                    alphaRow++;
                }
            }
        }
        return out;
    }

    /**
     * Resamples a lossless picture, as libwebp's {@code EmitRescaledRowsRGBA} does: each row is
     * premultiplied by its alpha, the four channels are resampled, and the alpha is divided out of
     * each output row.
     *
     * @param rgba the RGBA samples, {@code srcWidth * 4} bytes per row; not modified
     * @param srcWidth the source width
     * @param srcHeight the source height
     * @param width the output width, positive
     * @param height the output height, positive
     * @param limits the limits checked before allocating the output
     * @return the RGBA samples, {@code width * 4} bytes per row
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.LimitExceeded if the output exceeds the limits
     */
    public static byte[] lossless(byte[] rgba, int srcWidth, int srcHeight, int width, int height,
                                  MediaLimits limits) throws MediaException.Malformed, MediaException.LimitExceeded {
        LimitChecks.checkPicture(limits, width, height);
        LimitChecks.checkAllocation(limits, (long) width * height * 4);
        var scaler = new Rescaler(srcWidth, srcHeight, width, height, 4);
        var out = new byte[width * height * 4];
        var line = new byte[srcWidth * 4];
        var y = 0;
        var row = 0;
        while (y < srcHeight) {
            var needed = scaler.neededLines(srcHeight - y);
            for (var i = 0; i < needed; i++) {
                System.arraycopy(rgba, (y + i) * srcWidth * 4, line, 0, line.length);
                multiplyRow(line, srcWidth, false);
                scaler.importRows(1, line, 0, 0);
            }
            y += needed;
            while (scaler.hasPendingOutput()) {
                scaler.exportRow();
                multiplyRow(scaler.dst, width, true);
                System.arraycopy(scaler.dst, 0, out, row * width * 4, width * 4);
                row++;
            }
        }
        if (row != height) {
            throw new IllegalStateException("rescaled " + row + " of " + height + " rows");
        }
        return out;
    }

    /**
     * Returns {@code (x << 32) / y} truncated to 32 bits, as {@code WEBP_RESCALER_FRAC}.
     *
     * @param x the numerator, below {@code 2^32}
     * @param y the denominator, positive
     * @return the fraction
     */
    private static int frac(long x, long y) {
        return (int) Long.divideUnsigned(x << RFIX, y);
    }

    /**
     * Returns {@code (x * y + 2^31) >> 32} over unsigned 32-bit values, as {@code MULT_FIX}.
     *
     * @param x the first factor, unsigned
     * @param y the second factor, unsigned
     * @return the product, below {@code 2^32}
     */
    private static long multFix(int x, int y) {
        return (Integer.toUnsignedLong(x) * Integer.toUnsignedLong(y) + ROUNDER) >>> RFIX;
    }

    /**
     * Returns {@code (x * y) >> 32} over unsigned 32-bit values, as {@code MULT_FIX_FLOOR}.
     *
     * @param x the first factor, unsigned
     * @param y the second factor, unsigned
     * @return the product, below {@code 2^32}
     */
    private static long multFixFloor(int x, int y) {
        return (Integer.toUnsignedLong(x) * Integer.toUnsignedLong(y)) >>> RFIX;
    }

    /**
     * Clamps a value to a byte, as libwebp's export functions do with a signed {@code int}.
     *
     * @param value the value, below {@code 2^32}
     * @return 255 for a value above 255 as a signed integer, otherwise its low byte
     */
    private static byte clip(long value) {
        var v = (int) value;
        return v > 255 ? (byte) 255 : (byte) v;
    }

    /**
     * Tells whether a destination row is ready, as {@code WebPRescalerHasPendingOutput}.
     *
     * @return whether {@link #exportRow()} produces a row
     */
    private boolean hasPendingOutput() {
        return dstY < dstHeight && yAccum <= 0;
    }

    /**
     * Returns how many source rows the next destination row needs, as
     * {@code WebPRescaleNeededLines}.
     *
     * @param max the most rows available
     * @return the rows, at most {@code max}
     */
    private int neededLines(int max) {
        var lines = (yAccum + ySub - 1) / ySub;
        return Math.min(lines, max);
    }

    /**
     * Imports source rows until a destination row is ready, as {@code WebPRescalerImport}.
     *
     * @param rows the most rows to import
     * @param src the source samples
     * @param offset the index of the first row's first sample
     * @param stride the distance between rows
     * @return the number of rows imported
     */
    private int importRows(int rows, byte[] src, int offset, int stride) {
        var imported = 0;
        while (imported < rows && !hasPendingOutput()) {
            if (yExpand) {
                var swap = irow;
                irow = frow;
                frow = swap;
            }
            if (xExpand) {
                importRowExpand(src, offset);
            } else {
                importRowShrink(src, offset);
            }
            if (!yExpand) {
                for (var x = 0; x < channels * dstWidth; x++) {
                    irow[x] += frow[x];
                }
            }
            srcY++;
            offset += stride;
            imported++;
            yAccum -= ySub;
        }
        return imported;
    }

    /**
     * Interpolates one source row bilinearly, as {@code WebPRescalerImportRowExpand_C}.
     *
     * @param src the source samples
     * @param offset the index of the row's first sample
     */
    private void importRowExpand(byte[] src, int offset) {
        var max = dstWidth * channels;
        for (var channel = 0; channel < channels; channel++) {
            var in = channel;
            var out = channel;
            var accum = xAdd;
            var left = src[offset + in] & 0xFF;
            var right = srcWidth > 1 ? src[offset + in + channels] & 0xFF : left;
            in += channels;
            while (true) {
                frow[out] = right * xAdd + (left - right) * accum;
                out += channels;
                if (out >= max) {
                    break;
                }
                accum -= xSub;
                if (accum < 0) {
                    left = right;
                    in += channels;
                    right = src[offset + in] & 0xFF;
                    accum += xAdd;
                }
            }
        }
    }

    /**
     * Averages one source row over the destination columns, as
     * {@code WebPRescalerImportRowShrink_C}.
     *
     * @param src the source samples
     * @param offset the index of the row's first sample
     */
    private void importRowShrink(byte[] src, int offset) {
        var max = dstWidth * channels;
        for (var channel = 0; channel < channels; channel++) {
            var in = channel;
            var out = channel;
            var sum = 0;
            var accum = 0;
            while (out < max) {
                var base = 0;
                accum += xAdd;
                while (accum > 0) {
                    accum -= xSub;
                    base = src[offset + in] & 0xFF;
                    sum += base;
                    in += channels;
                }
                var fraction = base * -accum;
                frow[out] = sum * xSub - fraction;
                sum = (int) multFix(fraction, fxScale);
                out += channels;
            }
        }
    }

    /**
     * Exports one destination row into {@link #dst}, as {@code WebPRescalerExportRow}.
     */
    private void exportRow() {
        if (yAccum > 0) {
            return;
        }
        var max = dstWidth * channels;
        if (yExpand) {
            if (yAccum == 0) {
                for (var x = 0; x < max; x++) {
                    dst[x] = clip(multFix(frow[x], fyScale));
                }
            } else {
                var b = frac(-yAccum, ySub);
                var a = (int) (ONE - Integer.toUnsignedLong(b));
                for (var x = 0; x < max; x++) {
                    var mixed = Integer.toUnsignedLong(a) * Integer.toUnsignedLong(frow[x])
                            + Integer.toUnsignedLong(b) * Integer.toUnsignedLong(irow[x]);
                    var j = (int) ((mixed + ROUNDER) >>> RFIX);
                    dst[x] = clip(multFix(j, fyScale));
                }
            }
        } else if (fxyScale != 0) {
            var yScale = fyScale * -yAccum;
            if (yScale != 0) {
                for (var x = 0; x < max; x++) {
                    var fraction = (int) multFixFloor(frow[x], yScale);
                    dst[x] = clip(multFix(irow[x] - fraction, fxyScale));
                    irow[x] = fraction;
                }
            } else {
                for (var x = 0; x < max; x++) {
                    dst[x] = clip(multFix(irow[x], fxyScale));
                    irow[x] = 0;
                }
            }
        } else {
            for (var x = 0; x < max; x++) {
                dst[x] = (byte) irow[x];
                irow[x] = 0;
            }
        }
        yAccum += yAdd;
        dstY++;
    }

    /**
     * Multiplies the colors of a row of RGBA pixels by their alpha, or divides it out, as
     * {@code WebPMultARGBRow_C}: a pixel of alpha 255 is left as it is and one of alpha 0 becomes
     * all zero.
     *
     * @param rgba the pixels, modified in place
     * @param width the number of pixels
     * @param inverse whether the alpha is divided out
     */
    private static void multiplyRow(byte[] rgba, int width, boolean inverse) {
        for (var x = 0; x < width; x++) {
            var at = x * 4;
            var alpha = rgba[at + 3] & 0xFF;
            if (alpha == 255) {
                continue;
            }
            if (alpha == 0) {
                rgba[at] = 0;
                rgba[at + 1] = 0;
                rgba[at + 2] = 0;
                continue;
            }
            var scale = inverse ? (255L << MFIX) / alpha : alpha * KINV_255;
            // libwebp ORs each product into its packed BGRA pixel unmasked, so a product above 255
            // also sets bits of the channel above it (blue into green, green into red, red into alpha)
            var red = (int) (((rgba[at] & 0xFF) * scale + HALF) >>> MFIX);
            var green = (int) (((rgba[at + 1] & 0xFF) * scale + HALF) >>> MFIX);
            var blue = (int) (((rgba[at + 2] & 0xFF) * scale + HALF) >>> MFIX);
            var packed = (alpha << 24) | blue | green << 8 | red << 16;
            rgba[at] = (byte) (packed >>> 16);
            rgba[at + 1] = (byte) (packed >>> 8);
            rgba[at + 2] = (byte) packed;
            rgba[at + 3] = (byte) (packed >>> 24);
        }
    }
}

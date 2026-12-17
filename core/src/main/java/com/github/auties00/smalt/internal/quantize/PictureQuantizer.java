package com.github.auties00.smalt.internal.quantize;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.ops.Dithering;
import com.github.auties00.smalt.image.ops.ImageQuantization;
import com.github.auties00.smalt.image.ops.QuantizeOptions;
import com.github.auties00.smalt.internal.task.ParallelBands;

/**
 * Reduces an 8-bit picture to a palette as {@link ImageQuantization} does, as a part of a call an interrupt may end.
 */
public final class PictureQuantizer {
    /**
     * The largest array length the virtual machine reliably allocates.
     */
    private static final int MAX_ARRAY_LENGTH = Integer.MAX_VALUE - 16;

    /**
     * Prevents instantiation.
     */
    private PictureQuantizer() {
        throw new AssertionError();
    }

    /**
     * Quantizes an 8-bit RGBA picture.
     *
     * @param rgba the picture to quantize, 8-bit
     * @param options the palette size, algorithm and dithering
     * @return the quantized image
     * @throws MediaException.CapacityExceeded if the image does not fit one Java array
     * @throws InterruptedException if the thread is interrupted
     */
    public static Indexed quantize(RgbaPicture rgba, QuantizeOptions options)
            throws MediaException.CapacityExceeded, InterruptedException {
        var width = rgba.width();
        var height = rgba.height();
        var count = (long) width * height;
        if (count > MAX_ARRAY_LENGTH) {
            throw new MediaException.CapacityExceeded("an array of " + count + " elements exceeds the largest Java array");
        }
        var pixels = new int[(int) count];
        var opaque = new int[(int) count];
        var opaqueCount = 0;
        var src = rgba.pixels();
        var threshold = options.alphaThreshold();
        for (var y = 0; y < height; y++) {
            ParallelBands.checkStop();
            var p = y * rgba.stride();
            for (var x = 0; x < width; x++, p += 4) {
                var color = (src[p] & 0xFF) | (src[p + 1] & 0xFF) << 8 | (src[p + 2] & 0xFF) << 16;
                if (!rgba.hasAlpha() || (src[p + 3] & 0xFF) >= threshold) {
                    color |= 0xFF00_0000;
                    opaque[opaqueCount++] = color;
                }
                pixels[y * width + x] = color;
            }
        }
        var transparent = opaqueCount < count;
        var limit = options.colors() - (transparent ? 1 : 0);
        var indices = new byte[(int) count];
        if (opaqueCount == 0) {
            return new Indexed(width, height, new int[]{0}, indices, 0);
        }
        var exact = new ExactColors();
        Palette palette;
        var dithering = Dithering.NONE;
        if (exact.collect(opaque, opaqueCount, limit)) {
            palette = new Palette(exact.colors(), exact.size());
        } else {
            var entries = switch (options.method()) {
                case MEDIAN_CUT -> MedianCut.quantize(opaque, opaqueCount, limit);
                case NEUQUANT -> NeuQuant.quantize(opaque, opaqueCount, limit, options.sampleFactor());
            };
            palette = new Palette(entries);
            dithering = options.dithering();
        }
        var size = palette.size();
        var transparentIndex = transparent ? size : -1;
        new IndexMapper().map(pixels, width, height, palette, Math.max(transparentIndex, 0), dithering, indices);
        var colors = new int[size + (transparent ? 1 : 0)];
        for (var i = 0; i < size; i++) {
            var color = palette.color(i);
            colors[i] = 0xFF00_0000 | (color & 0xFF) << 16 | (color & 0xFF00) | (color >>> 16) & 0xFF;
        }
        return new Indexed(width, height, colors, indices, transparentIndex);
    }

    /**
     * A picture reduced to a palette.
     *
     * @param width the width in pixels
     * @param height the height in pixels
     * @param palette the colors, packed ARGB, a transparent entry included
     * @param indices the index of each pixel, row-major
     * @param transparentIndex the index of the transparent entry, or -1
     */
    public record Indexed(int width, int height, int[] palette, byte[] indices, int transparentIndex) {
    }
}

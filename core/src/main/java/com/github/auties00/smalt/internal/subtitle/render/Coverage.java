package com.github.auties00.smalt.internal.subtitle.render;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.font.GlyphOutline;
import com.github.auties00.smalt.internal.font.Rasterizer;
import com.github.auties00.smalt.internal.limits.LimitChecks;

import java.util.Arrays;

/**
 * Holds an 8-bit coverage mask placed on the picture, and the operations libass (ISC License,
 * {@code ass_bitmap.c}, {@code ass_blur.c}) applies to such masks: saturating addition, the Gaussian
 * blur of {@code \blur}, the 3x3 box blur of {@code \be}, the subtraction of the fill from the border,
 * and sub-pixel shifts.
 *
 * <p>An instance is not thread-safe.
 */
final class Coverage {
    private final MediaLimits limits;
    int left;
    int top;
    int width;
    int height;
    byte[] data;

    /**
     * Constructs an empty mask.
     *
     * @param left the picture column of the left edge
     * @param top the picture row of the top edge
     * @param width the width in pixels
     * @param height the height in pixels
     * @param limits the bounds of this mask and of those it grows into
     * @throws MediaException.LimitExceeded if the mask has more than {@link MediaLimits#maxPixels()} pixels
     */
    Coverage(int left, int top, int width, int height, MediaLimits limits) throws MediaException.LimitExceeded {
        LimitChecks.checkArea(limits, width, height, "a subtitle mask");
        this.limits = limits;
        this.left = left;
        this.top = top;
        this.width = width;
        this.height = height;
        this.data = new byte[width * height];
    }

    /**
     * {@return a copy}
     */
    Coverage copy() throws MediaException.LimitExceeded {
        var copy = new Coverage(left, top, width, height, limits);
        System.arraycopy(data, 0, copy.data, 0, data.length);
        return copy;
    }

    /**
     * {@return the coverage at a picture position, 0 outside the mask}
     *
     * @param x the picture column
     * @param y the picture row
     */
    int at(int x, int y) {
        var column = x - left;
        var row = y - top;
        if (column < 0 || row < 0 || column >= width || row >= height) {
            return 0;
        }
        return data[row * width + column] & 0xFF;
    }

    /**
     * Collects lines and fills them into a mask.
     */
    static final class Lines implements GlyphOutline.LineSink {
        private final MediaLimits limits;
        private double[] lines = new double[256];
        private int count;
        private double minX = Double.POSITIVE_INFINITY;
        private double minY = Double.POSITIVE_INFINITY;
        private double maxX = Double.NEGATIVE_INFINITY;
        private double maxY = Double.NEGATIVE_INFINITY;

        Lines(MediaLimits limits) {
            this.limits = limits;
        }

        @Override
        public void line(double x0, double y0, double x1, double y1) throws MediaException.LimitExceeded {
            if (!Double.isFinite(x0) || !Double.isFinite(y0) || !Double.isFinite(x1) || !Double.isFinite(y1)) {
                return;
            }
            LimitChecks.checkEntries(limits, count / 4 + 1L, "segments of a subtitle outline");
            if (count + 4 > lines.length) {
                lines = Arrays.copyOf(lines, Math.max(count + 4, (int) Math.min(2L * lines.length, LimitChecks.MAX_ARRAY_BYTES)));
            }
            lines[count++] = x0;
            lines[count++] = y0;
            lines[count++] = x1;
            lines[count++] = y1;
            minX = Math.min(minX, Math.min(x0, x1));
            maxX = Math.max(maxX, Math.max(x0, x1));
            minY = Math.min(minY, Math.min(y0, y1));
            maxY = Math.max(maxY, Math.max(y0, y1));
        }

        boolean isEmpty() {
            return count == 0;
        }

        /**
         * Fills the lines with the nonzero rule, clipped to a box.
         *
         * @param clipLeft the left edge of the box
         * @param clipTop the top edge of the box
         * @param clipRight the right edge of the box
         * @param clipBottom the bottom edge of the box
         * @return the mask, with a pixel of margin for later shifts, or {@code null} when nothing is covered
         */
        Coverage fill(int clipLeft, int clipTop, int clipRight, int clipBottom) throws MediaException.LimitExceeded {
            if (count == 0) {
                return null;
            }
            var x0 = (int) Math.max(clipLeft, Math.floor(minX) - 1);
            var y0 = (int) Math.max(clipTop, Math.floor(minY) - 1);
            var x1 = (int) Math.min(clipRight, Math.ceil(maxX) + 1);
            var y1 = (int) Math.min(clipBottom, Math.ceil(maxY) + 1);
            if (x1 <= x0 || y1 <= y0) {
                return null;
            }
            var mask = new Coverage(x0, y0, x1 - x0, y1 - y0, limits);
            var raster = new Rasterizer(mask.width, mask.height);
            for (var index = 0; index < count; index += 4) {
                raster.line(lines[index] - x0, lines[index + 1] - y0, lines[index + 2] - x0, lines[index + 3] - y0);
            }
            mask.data = raster.fill();
            return mask;
        }
    }

    /**
     * Adds masks with saturation.
     *
     * @param masks the masks, some {@code null}
     * @param count the number of masks
     * @param margin extra pixels on each side of the union
     * @param limits the bounds of the sum
     * @return the sum, or {@code null} without masks
     */
    static Coverage sum(Coverage[] masks, int count, int margin, MediaLimits limits)
            throws MediaException.LimitExceeded {
        int left = Integer.MAX_VALUE, top = Integer.MAX_VALUE, right = Integer.MIN_VALUE, bottom = Integer.MIN_VALUE;
        for (var index = 0; index < count; index++) {
            var mask = masks[index];
            if (mask == null) {
                continue;
            }
            left = Math.min(left, mask.left);
            top = Math.min(top, mask.top);
            right = Math.max(right, mask.left + mask.width);
            bottom = Math.max(bottom, mask.top + mask.height);
        }
        if (left == Integer.MAX_VALUE) {
            return null;
        }
        var result = new Coverage(left - margin, top - margin, right - left + 2 * margin, bottom - top + 2 * margin,
                limits);
        for (var index = 0; index < count; index++) {
            var mask = masks[index];
            if (mask == null) {
                continue;
            }
            for (var row = 0; row < mask.height; row++) {
                var target = (mask.top - result.top + row) * result.width + mask.left - result.left;
                var source = row * mask.width;
                for (var column = 0; column < mask.width; column++) {
                    var value = (result.data[target + column] & 0xFF) + (mask.data[source + column] & 0xFF);
                    result.data[target + column] = (byte) Math.min(255, value);
                }
            }
        }
        return result;
    }

    /**
     * Grows the mask by a margin on every side.
     *
     * @param margin the pixels added on each side
     */
    void pad(int margin) throws MediaException.LimitExceeded {
        if (margin <= 0) {
            return;
        }
        var grown = new Coverage(left - margin, top - margin, width + 2 * margin, height + 2 * margin, limits);
        for (var row = 0; row < height; row++) {
            System.arraycopy(data, row * width, grown.data, (row + margin) * grown.width + margin, width);
        }
        left = grown.left;
        top = grown.top;
        width = grown.width;
        height = grown.height;
        data = grown.data;
    }

    /**
     * {@return the radius of the kernel {@link #gaussian} uses for a variance, in pixels}
     *
     * @param variance the variance in squared pixels
     */
    static int radius(double variance) {
        return variance > 0.001 ? (int) Math.ceil(3 * Math.sqrt(variance)) : 0;
    }

    /**
     * Blurs the mask with a Gaussian of given variances.
     *
     * @param varianceX the variance in x, in squared pixels
     * @param varianceY the variance in y, in squared pixels
     */
    void gaussian(double varianceX, double varianceY) throws MediaException.LimitExceeded {
        var radiusX = radius(varianceX);
        var radiusY = radius(varianceY);
        if (radiusX == 0 && radiusY == 0) {
            return;
        }
        pad(Math.max(radiusX, radiusY));
        var values = new float[data.length];
        for (var index = 0; index < data.length; index++) {
            values[index] = data[index] & 0xFF;
        }
        if (radiusX > 0) {
            values = convolve(values, width, height, kernel(varianceX, radiusX), true);
        }
        if (radiusY > 0) {
            values = convolve(values, width, height, kernel(varianceY, radiusY), false);
        }
        for (var index = 0; index < data.length; index++) {
            data[index] = (byte) Math.clamp(Math.round(values[index]), 0, 255);
        }
    }

    private static float[] kernel(double variance, int radius) {
        var kernel = new float[2 * radius + 1];
        var sum = 0.0;
        for (var offset = -radius; offset <= radius; offset++) {
            var weight = StrictMath.exp(-offset * offset / (2 * variance));
            kernel[offset + radius] = (float) weight;
            sum += weight;
        }
        for (var index = 0; index < kernel.length; index++) {
            kernel[index] /= (float) sum;
        }
        return kernel;
    }

    private static float[] convolve(float[] values, int width, int height, float[] kernel, boolean horizontal) {
        var radius = kernel.length / 2;
        var result = new float[values.length];
        for (var y = 0; y < height; y++) {
            for (var x = 0; x < width; x++) {
                var sum = 0f;
                for (var k = -radius; k <= radius; k++) {
                    var sx = horizontal ? x + k : x;
                    var sy = horizontal ? y : y + k;
                    if (sx < 0 || sy < 0 || sx >= width || sy >= height) {
                        continue;
                    }
                    sum += values[sy * width + sx] * kernel[k + radius];
                }
                result[y * width + x] = sum;
            }
        }
        return result;
    }

    /**
     * Applies the {@code \be} box blur: a 3x3 kernel of weights 1 2 1 in each direction, run a number
     * of times, the mask grown by the padding libass gives it.
     *
     * @param passes the number of passes
     */
    void boxBlur(int passes) throws MediaException.LimitExceeded {
        if (passes <= 0) {
            return;
        }
        pad(passes <= 3 ? passes : passes <= 7 ? 4 : 5);
        var values = new int[data.length];
        for (var index = 0; index < data.length; index++) {
            values[index] = data[index] & 0xFF;
        }
        var scratch = new int[data.length];
        for (var pass = 0; pass < passes; pass++) {
            for (var y = 0; y < height; y++) {
                for (var x = 0; x < width; x++) {
                    var left = x > 0 ? values[y * width + x - 1] : 0;
                    var right = x + 1 < width ? values[y * width + x + 1] : 0;
                    scratch[y * width + x] = left + 2 * values[y * width + x] + right;
                }
            }
            for (var y = 0; y < height; y++) {
                for (var x = 0; x < width; x++) {
                    var up = y > 0 ? scratch[(y - 1) * width + x] : 0;
                    var down = y + 1 < height ? scratch[(y + 1) * width + x] : 0;
                    values[y * width + x] = (up + 2 * scratch[y * width + x] + down + 8) >> 4;
                }
            }
        }
        for (var index = 0; index < data.length; index++) {
            data[index] = (byte) values[index];
        }
    }

    /**
     * Removes the fill from the border where they overlap, as libass {@code ass_fix_outline} does: a
     * border value larger than the fill loses half the fill, a smaller one becomes 0.
     *
     * @param fill the fill mask
     * @param border the border mask, changed
     */
    static void fixOutline(Coverage fill, Coverage border) {
        if (fill == null || border == null) {
            return;
        }
        var left = Math.max(fill.left, border.left);
        var top = Math.max(fill.top, border.top);
        var right = Math.min(fill.left + fill.width, border.left + border.width);
        var bottom = Math.min(fill.top + fill.height, border.top + border.height);
        for (var y = top; y < bottom; y++) {
            for (var x = left; x < right; x++) {
                var g = fill.data[(y - fill.top) * fill.width + x - fill.left] & 0xFF;
                var at = (y - border.top) * border.width + x - border.left;
                var o = border.data[at] & 0xFF;
                border.data[at] = (byte) (o > g ? o - g / 2 : 0);
            }
        }
    }

    /**
     * Moves the mask by a fraction of a pixel, interpolating linearly.
     *
     * @param dx the x shift, from 0 to 1
     * @param dy the y shift, from 0 to 1
     */
    void shift(double dx, double dy) throws MediaException.LimitExceeded {
        if (dx == 0 && dy == 0) {
            return;
        }
        pad(1);
        var values = new double[data.length];
        for (var index = 0; index < data.length; index++) {
            values[index] = data[index] & 0xFF;
        }
        if (dx != 0) {
            for (var y = 0; y < height; y++) {
                for (var x = width - 1; x >= 0; x--) {
                    var previous = x > 0 ? values[y * width + x - 1] : 0;
                    values[y * width + x] = values[y * width + x] * (1 - dx) + previous * dx;
                }
            }
        }
        if (dy != 0) {
            for (var y = height - 1; y >= 0; y--) {
                for (var x = 0; x < width; x++) {
                    var previous = y > 0 ? values[(y - 1) * width + x] : 0;
                    values[y * width + x] = values[y * width + x] * (1 - dy) + previous * dy;
                }
            }
        }
        for (var index = 0; index < data.length; index++) {
            data[index] = (byte) Math.clamp(Math.round(values[index]), 0, 255);
        }
    }
}

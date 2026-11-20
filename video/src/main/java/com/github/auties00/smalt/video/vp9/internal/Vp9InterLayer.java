package com.github.auties00.smalt.video.vp9.internal;

/**
 * Builds the prediction a VP9 decoder makes, at a zero motion vector, from a reference exactly
 * half the size of the frame it decodes: the inter-layer reference of a spatially scalable
 * stream.
 *
 * <p>The decoder scales such a reference with a step of 8 sixteenths of a sample in each
 * direction ({@code vp9_setup_scale_factors_for_frame}: a scale of {@code 1 << 13}), and a block
 * at a zero motion vector, whose position is even in every plane, starts at phase 0: sample
 * {@code x} of the prediction is the reference filtered at the sixteenth {@code 8 * x}, whatever
 * the block. The filtering is that of the decoder's scaled convolution ({@code vpx_scaled_2d}): an
 * 8-tap pass along the rows, rounded to 8 bits, then one along the columns, on the reference
 * extended by its edge samples, as the decoder's border emulation extends it.
 */
final class Vp9InterLayer {
    private Vp9InterLayer() {
        throw new AssertionError();
    }

    /**
     * Fills a picture with the prediction from a reference half its size, over its whole visible
     * area, and extends its border.
     *
     * @param reference the 8-bit reference, of half the 8-aligned size of {@code out}, rounded
     * up, in each direction
     * @param out the 8-bit prediction, whose visible size is the 8-aligned size of the frame
     * @param filter the interpolation filter, {@link Vp9Constants#EIGHTTAP} to
     * {@link Vp9Constants#BILINEAR}
     */
    static void upscale(Vp9EncPicture reference, Vp9EncPicture out, int filter) {
        var kernels = Vp9Constants.FILTER_KERNELS;
        var base = filter * 16 * 8;
        for (var plane = 0; plane < 3; plane++) {
            var refWidth = reference.cropWidths[plane];
            var refHeight = reference.cropHeights[plane];
            var refStride = reference.strides[plane];
            var refOrigin = reference.origins[plane];
            var src = reference.planes[plane];
            var width = out.cropWidths[plane];
            var height = out.cropHeights[plane];
            var rows = new int[refHeight * width];
            for (var y = 0; y < refHeight; y++) {
                var row = refOrigin + y * refStride;
                for (var x = 0; x < width; x++) {
                    var k = base + (x & 1) * 64;
                    var left = (x >> 1) - 3;
                    var sum = 0;
                    for (var t = 0; t < 8; t++) {
                        sum += (src[row + Math.clamp(left + t, 0, refWidth - 1)] & 0xFF) * kernels[k + t];
                    }
                    rows[y * width + x] = Math.clamp((sum + 64) >> 7, 0, 255);
                }
            }
            var dst = out.planes[plane];
            var dstStride = out.strides[plane];
            var dstOrigin = out.origins[plane];
            for (var y = 0; y < height; y++) {
                var k = base + (y & 1) * 64;
                var top = (y >> 1) - 3;
                var d = dstOrigin + y * dstStride;
                for (var x = 0; x < width; x++) {
                    var sum = 0;
                    for (var t = 0; t < 8; t++) {
                        sum += rows[Math.clamp(top + t, 0, refHeight - 1) * width + x] * kernels[k + t];
                    }
                    dst[d + x] = (byte) Math.clamp((sum + 64) >> 7, 0, 255);
                }
            }
        }
        out.extendBorders();
    }
}

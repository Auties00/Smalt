package com.github.auties00.smalt.internal.subtitle.bitmap;

/**
 * Converts the palette entries of bitmap subtitles to RGBA.
 *
 * <p>A color is packed as {@code 0xRRGGBBAA} in an {@code int}, alpha straight.
 */
public final class Palettes {
    private Palettes() {
        throw new AssertionError();
    }

    /**
     * Converts a limited-range Y'CbCr color to RGBA.
     *
     * @param y the luma, nominally 16 to 235
     * @param cb the blue difference, nominally 16 to 240
     * @param cr the red difference, nominally 16 to 240
     * @param alpha the opacity, 0 (transparent) to 255
     * @param bt709 whether the color uses the ITU-R BT.709 matrix rather than the BT.601 one
     * @return the color as {@code 0xRRGGBBAA}
     */
    public static int ycbcr(int y, int cb, int cr, int alpha, boolean bt709) {
        var luma = (y - 16) * 76309;
        var u = cb - 128;
        var v = cr - 128;
        int r;
        int g;
        int b;
        if (bt709) {
            r = luma + 117489 * v;
            g = luma - 13975 * u - 34925 * v;
            b = luma + 138438 * u;
        } else {
            r = luma + 104597 * v;
            g = luma - 25675 * u - 53279 * v;
            b = luma + 132201 * u;
        }
        return rgba(clamp(r), clamp(g), clamp(b), alpha);
    }

    /**
     * Packs an RGBA color.
     *
     * @param r the red sample, 0 to 255
     * @param g the green sample, 0 to 255
     * @param b the blue sample, 0 to 255
     * @param alpha the opacity, 0 to 255
     * @return the color as {@code 0xRRGGBBAA}
     */
    public static int rgba(int r, int g, int b, int alpha) {
        return r << 24 | g << 16 | b << 8 | alpha;
    }

    /**
     * Rounds a fixed-point sample with 16 fractional bits into 0 to 255.
     *
     * @param value the sample times 65536
     * @return the 8-bit sample
     */
    private static int clamp(int value) {
        var rounded = (value + 32768) >> 16;
        return rounded < 0 ? 0 : Math.min(rounded, 255);
    }
}

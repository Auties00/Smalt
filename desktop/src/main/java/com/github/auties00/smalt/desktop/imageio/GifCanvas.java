package com.github.auties00.smalt.desktop.imageio;

import com.github.auties00.smalt.image.RgbaPicture;

import java.util.Arrays;

/**
 * Composites the frames of a GIF, as the JDK's GIF reader returns them at their own rectangles, onto the logical
 * screen, so that an animation encoder gets whole canvases.
 *
 * <p>Each frame is drawn over the canvas at its position, its transparent pixels keeping what lies under them, and
 * its disposal method ({@code none}, {@code doNotDispose}, {@code restoreToBackgroundColor} or
 * {@code restoreToPrevious}) applies before the next frame is drawn. The background of the canvas, and of a
 * rectangle restored to it, is transparent. Instances are not thread-safe.
 */
final class GifCanvas {
    /**
     * The canvas width in pixels.
     */
    private final int width;

    /**
     * The canvas height in pixels.
     */
    private final int height;

    /**
     * The canvas, 8-bit RGBA, straight alpha, of stride {@code 4 * width}.
     */
    private final byte[] canvas;

    /**
     * The canvas before the last frame was drawn, for {@code restoreToPrevious}, or {@code null}.
     */
    private byte[] previous;

    /**
     * The disposal method of the last frame, applied before the next frame is drawn, or {@code null} for none.
     */
    private String disposal;

    /**
     * The rectangle of the last frame, clipped to the canvas: left, top, right and bottom.
     */
    private final int[] area = new int[4];

    /**
     * Constructs a transparent canvas.
     *
     * @param width the width in pixels, positive
     * @param height the height in pixels, positive
     */
    GifCanvas(int width, int height) {
        this.width = width;
        this.height = height;
        this.canvas = new byte[Math.multiplyExact(Math.multiplyExact(width, height), 4)];
    }

    /**
     * Disposes of the last frame, draws a frame and returns the canvas as it shows it.
     *
     * @param frame the frame's pixels
     * @param left the frame's horizontal position on the canvas
     * @param top the frame's vertical position on the canvas
     * @param disposal the frame's disposal method, applied before the next frame
     * @return a copy of the canvas
     */
    RgbaPicture draw(RgbaPicture frame, int left, int top, String disposal) {
        dispose();
        this.disposal = disposal;
        if ("restoreToPrevious".equals(disposal)) {
            if (previous == null) {
                previous = new byte[canvas.length];
            }
            System.arraycopy(canvas, 0, previous, 0, canvas.length);
        }
        var x0 = Math.clamp(left, 0, width);
        var y0 = Math.clamp(top, 0, height);
        var x1 = (int) Math.clamp((long) left + frame.width(), x0, width);
        var y1 = (int) Math.clamp((long) top + frame.height(), y0, height);
        area[0] = x0;
        area[1] = y0;
        area[2] = x1;
        area[3] = y1;
        var pixels = frame.pixels();
        var stride = frame.stride();
        var opaque = !frame.hasAlpha();
        for (var y = y0; y < y1; y++) {
            var from = (y - top) * stride + (x0 - left) * 4;
            var to = (y * width + x0) * 4;
            for (var x = x0; x < x1; x++, from += 4, to += 4) {
                var alpha = opaque ? 255 : pixels[from + 3] & 0xFF;
                if (alpha == 255) {
                    System.arraycopy(pixels, from, canvas, to, 4);
                } else if (alpha != 0) {
                    over(pixels, from, alpha, to);
                }
            }
        }
        var copy = canvas.clone();
        var hasAlpha = false;
        for (var i = 3; i < copy.length && !hasAlpha; i += 4) {
            hasAlpha = copy[i] != (byte) 255;
        }
        return RgbaPicture.of(width, height, width * 4, copy, hasAlpha);
    }

    /**
     * Blends a partly transparent pixel over the canvas.
     *
     * @param pixels the frame's samples
     * @param from the index of the pixel in {@code pixels}
     * @param alpha the pixel's alpha, from 1 to 254
     * @param to the index of the pixel in the canvas
     */
    private void over(byte[] pixels, int from, int alpha, int to) {
        var under = (canvas[to + 3] & 0xFF) * (255 - alpha);
        var total = alpha * 255 + under;
        for (var c = 0; c < 3; c++) {
            var value = ((pixels[from + c] & 0xFF) * alpha * 255 + (canvas[to + c] & 0xFF) * under + total / 2) / total;
            canvas[to + c] = (byte) value;
        }
        canvas[to + 3] = (byte) ((total + 127) / 255);
    }

    /**
     * Applies the disposal method of the last frame.
     */
    private void dispose() {
        if ("restoreToBackgroundColor".equals(disposal)) {
            for (var y = area[1]; y < area[3]; y++) {
                Arrays.fill(canvas, (y * width + area[0]) * 4, (y * width + area[2]) * 4, (byte) 0);
            }
        } else if ("restoreToPrevious".equals(disposal)) {
            System.arraycopy(previous, 0, canvas, 0, canvas.length);
        }
        disposal = null;
    }
}

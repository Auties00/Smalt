package com.github.auties00.smalt.image.jxl.internal.encode;

import com.github.auties00.smalt.image.jxl.internal.frame.Splines;

import java.util.ArrayList;
import java.util.List;

/**
 * Quantizes splines, draws them for subtraction from the image they are coded on, and writes them to the LF
 * global section (ISO/IEC 18181-1 G.1.5).
 */
public final class SplineWriter {
    /**
     * The dequantization weights of the X, Y, B and sigma coefficients.
     */
    private static final float[] CHANNEL_WEIGHTS = {0.0042f, 0.075f, 0.07f, 0.3333f};

    private SplineWriter() {
        throw new AssertionError();
    }

    /**
     * A spline to code.
     *
     * @param points the control points, as {@code x, y} pairs in frame pixels
     * @param color the 32 DCT coefficients of the X, Y and B intensity along the spline
     * @param sigma the 32 DCT coefficients of the stroke width along the spline
     */
    public record Spec(long[] points, float[][] color, float[] sigma) {
    }

    /**
     * Quantizes splines with no quantization adjustment.
     *
     * @param specs the splines
     * @param corrX the X from Y correlation of the frame
     * @param corrB the B from Y correlation of the frame
     * @return the quantized splines, as the decoder reads them
     */
    public static Splines quantize(List<Spec> specs, float corrX, float corrB) {
        var quantized = new ArrayList<Splines.QuantSpline>(specs.size());
        for (var spec : specs) {
            var xyb = new int[3][32];
            for (var i = 0; i < 32; i++) {
                xyb[1][i] = Math.round(spec.color()[1][i] / CHANNEL_WEIGHTS[1]);
                var y = xyb[1][i] * CHANNEL_WEIGHTS[1];
                xyb[0][i] = Math.round((spec.color()[0][i] - corrX * y) / CHANNEL_WEIGHTS[0]);
                xyb[2][i] = Math.round((spec.color()[2][i] - corrB * y) / CHANNEL_WEIGHTS[2]);
            }
            var sigma = new int[32];
            for (var i = 0; i < 32; i++) {
                sigma[i] = Math.round(spec.sigma()[i] / CHANNEL_WEIGHTS[3]);
            }
            var points = spec.points();
            var manhattan = 0L;
            for (var p = 2; p < points.length; p += 2) {
                manhattan += Math.abs(points[p] - points[p - 2]) + Math.abs(points[p + 1] - points[p - 1]);
            }
            quantized.add(new Splines.QuantSpline(points.clone(), manhattan, xyb, sigma));
        }
        return new Splines(quantized, 0);
    }

    /**
     * Subtracts the splines, as the decoder draws them, from the X, Y and B planes of a frame.
     *
     * @param splines the quantized splines
     * @param xyb the planes, {@code stride} samples wide
     * @param stride the plane stride
     * @param width the frame width
     * @param height the frame height
     * @param corrX the X from Y correlation of the frame
     * @param corrB the B from Y correlation of the frame
     */
    public static void subtract(Splines splines, float[][] xyb, int stride, int width, int height, float corrX,
                                float corrB) {
        var drawn = new float[3][width * height];
        splines.render(drawn[0], drawn[1], drawn[2], width, height, corrX, corrB);
        for (var c = 0; c < 3; c++) {
            for (var y = 0; y < height; y++) {
                for (var x = 0; x < width; x++) {
                    xyb[c][y * stride + x] -= drawn[c][y * width + x];
                }
            }
        }
    }

    /**
     * Writes the splines bundle: its distributions and its tokens.
     *
     * @param splines the quantized splines, at least one
     * @param w the output
     * @throws InterruptedException if the thread is interrupted
     */
    public static void write(Splines splines, JxlBitWriter w) throws InterruptedException {
        var tokens = new Tokens(256);
        var list = splines.splines();
        tokens.add(2, list.size() - 1);
        long px = 0;
        long py = 0;
        for (var i = 0; i < list.size(); i++) {
            var points = list.get(i).points();
            if (i == 0) {
                tokens.add(1, (int) points[0]);
                tokens.add(1, (int) points[1]);
            } else {
                tokens.addSigned(1, (int) (points[0] - px));
                tokens.addSigned(1, (int) (points[1] - py));
            }
            px = points[0];
            py = points[1];
        }
        tokens.addSigned(0, splines.quantAdjust());
        for (var spline : list) {
            var points = spline.points();
            tokens.add(3, points.length / 2 - 1);
            long dx = 0;
            long dy = 0;
            for (var p = 2; p < points.length; p += 2) {
                var nx = points[p] - points[p - 2];
                var ny = points[p + 1] - points[p - 1];
                tokens.addSigned(4, (int) (nx - dx));
                tokens.addSigned(4, (int) (ny - dy));
                dx = nx;
                dy = ny;
            }
            for (var c = 0; c < 3; c++) {
                for (var k = 0; k < 32; k++) {
                    tokens.addSigned(5, spline.xybDct()[c][k]);
                }
            }
            for (var k = 0; k < 32; k++) {
                tokens.addSigned(5, spline.sigmaDct()[k]);
            }
        }
        var code = EntropyEncoder.build(tokens, 6, EntropyEncoder.Params.BEST);
        code.writeHeader(w);
        code.writeTokens(tokens, w);
    }
}

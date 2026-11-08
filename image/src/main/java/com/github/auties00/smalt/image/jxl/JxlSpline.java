package com.github.auties00.smalt.image.jxl;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Describes a spline a {@link JxlEncoder} draws on a lossy image (ISO/IEC 18181-1 G.1.5): a centripetal Catmull-Rom
 * curve through integer control points, along which a stroke with a Gaussian profile is added to the X, Y and B
 * channels of the image's XYB color space. Its intensity and its width vary along the curve as given by 32 DCT
 * coefficients each, evaluated at 32 evenly spaced positions from the start of the curve to its end.
 *
 * <p>The encoder subtracts the spline, as decoders draw it, from the image before coding the rest, so thin
 * strokes such as hair or wires that the spline describes cost few bits. The coefficients are quantized as the
 * format stores them: X in steps of 0.0042, Y of 0.075, B of 0.07 (after subtracting the quantized Y) and the
 * width of 0.3333.
 *
 * <p>Instances are immutable: the arrays are copied in and out.
 *
 * @param points the control points, at least one, no two consecutive ones equal; the first one has non-negative
 * coordinates
 * @param color the 32 DCT coefficients of the X, Y and B intensity, in this order
 * @param sigma the 32 DCT coefficients of the width (the standard deviation of the profile), in pixels
 */
public record JxlSpline(List<Point> points, float[][] color, float[] sigma) {
    /**
     * A control point.
     *
     * @param x the horizontal position, in pixels from the left edge of the image
     * @param y the vertical position, in pixels from the top edge of the image
     */
    public record Point(int x, int y) {
    }

    /**
     * Validates and copies the spline.
     *
     * @throws IllegalArgumentException if there is no point, two consecutive points are equal, the first point
     * has a negative coordinate, or the coefficient arrays do not have 3 times 32 and 32 finite values
     */
    public JxlSpline {
        points = List.copyOf(Objects.requireNonNull(points, "points"));
        Objects.requireNonNull(color, "color");
        Objects.requireNonNull(sigma, "sigma");
        if (points.isEmpty()) {
            throw new IllegalArgumentException("a spline needs a control point");
        }
        if (points.getFirst().x() < 0 || points.getFirst().y() < 0) {
            throw new IllegalArgumentException("the first control point " + points.getFirst()
                    + " has a negative coordinate");
        }
        for (var i = 1; i < points.size(); i++) {
            if (points.get(i).equals(points.get(i - 1))) {
                throw new IllegalArgumentException("consecutive control points " + i + " and " + (i - 1)
                        + " are equal");
            }
        }
        if (color.length != 3) {
            throw new IllegalArgumentException("a spline has 3 color channels, not " + color.length);
        }
        var copy = new float[3][];
        for (var c = 0; c < 3; c++) {
            copy[c] = coefficients(color[c], "color");
        }
        color = copy;
        sigma = coefficients(sigma, "sigma");
    }

    private static float[] coefficients(float[] values, String what) {
        Objects.requireNonNull(values, what);
        if (values.length != 32) {
            throw new IllegalArgumentException("a spline has 32 " + what + " coefficients, not " + values.length);
        }
        for (var v : values) {
            if (!Float.isFinite(v)) {
                throw new IllegalArgumentException("non-finite " + what + " coefficient " + v);
            }
        }
        return values.clone();
    }

    /**
     * Returns a spline of constant color and width.
     *
     * @param points the control points
     * @param x the X intensity
     * @param y the Y intensity
     * @param b the B intensity
     * @param sigma the width, in pixels
     * @return the spline
     */
    public static JxlSpline constant(List<Point> points, float x, float y, float b, float sigma) {
        var color = new float[3][32];
        color[0][0] = x;
        color[1][0] = y;
        color[2][0] = b;
        var width = new float[32];
        width[0] = sigma;
        return new JxlSpline(points, color, width);
    }

    /**
     * {@return a copy of the X, Y and B coefficients}
     */
    @Override
    public float[][] color() {
        return new float[][]{color[0].clone(), color[1].clone(), color[2].clone()};
    }

    /**
     * {@return a copy of the width coefficients}
     */
    @Override
    public float[] sigma() {
        return sigma.clone();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof JxlSpline s && points.equals(s.points) && Arrays.deepEquals(color, s.color)
                && Arrays.equals(sigma, s.sigma);
    }

    @Override
    public int hashCode() {
        return 31 * (31 * points.hashCode() + Arrays.deepHashCode(color)) + Arrays.hashCode(sigma);
    }

    @Override
    public String toString() {
        return "JxlSpline[points=" + points + ", color=" + Arrays.deepToString(color) + ", sigma="
                + Arrays.toString(sigma) + "]";
    }
}

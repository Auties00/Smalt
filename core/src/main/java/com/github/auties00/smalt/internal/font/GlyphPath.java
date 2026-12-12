package com.github.auties00.smalt.internal.font;

import com.github.auties00.smalt.exception.MediaException;
import java.util.Arrays;

/**
 * Holds closed contours of lines and quadratic and cubic Bezier segments, the outline form shared by
 * TrueType ({@code glyf}) and PostScript ({@code CFF}, {@code CFF2}) glyphs, ASS drawings and the
 * decorations drawn with text.
 *
 * <p>Coordinates are doubles in the units of the source (design units with y up for glyphs). Every
 * contour is closed: a {@link #moveTo} starts one and the next {@code moveTo}, or the end, closes it
 * with a line back to its start. Instances are built once, by one thread, and then only read, so a
 * built path may be shared between threads.
 */
public final class GlyphPath {
    /**
     * The verb of a point that starts a contour.
     */
    public static final byte MOVE = 0;

    /**
     * The verb of a line to a point.
     */
    public static final byte LINE = 1;

    /**
     * The verb of a quadratic segment: a control point, then the end point.
     */
    public static final byte QUAD = 2;

    /**
     * The verb of a cubic segment: two control points, then the end point.
     */
    public static final byte CUBIC = 3;

    /**
     * The most segments one curve is split into when flattened.
     */
    private static final int MAX_SPLIT = 128;

    private byte[] verbs = new byte[16];
    private double[] coordinates = new double[64];
    private int verbCount;
    private int coordinateCount;

    /**
     * Constructs an empty path.
     */
    public GlyphPath() {
    }

    /**
     * Starts a contour.
     *
     * @param x the x coordinate
     * @param y the y coordinate
     */
    public void moveTo(double x, double y) {
        add(MOVE, x, y);
    }

    /**
     * Adds a line from the current point.
     *
     * @param x the end x coordinate
     * @param y the end y coordinate
     */
    public void lineTo(double x, double y) {
        startIfNeeded(x, y);
        add(LINE, x, y);
    }

    /**
     * Adds a quadratic segment from the current point.
     *
     * @param cx the control x coordinate
     * @param cy the control y coordinate
     * @param x the end x coordinate
     * @param y the end y coordinate
     */
    public void quadTo(double cx, double cy, double x, double y) {
        startIfNeeded(cx, cy);
        add(QUAD, cx, cy);
        coordinate(x, y);
    }

    /**
     * Adds a cubic segment from the current point.
     *
     * @param c1x the first control x coordinate
     * @param c1y the first control y coordinate
     * @param c2x the second control x coordinate
     * @param c2y the second control y coordinate
     * @param x the end x coordinate
     * @param y the end y coordinate
     */
    public void cubicTo(double c1x, double c1y, double c2x, double c2y, double x, double y) {
        startIfNeeded(c1x, c1y);
        add(CUBIC, c1x, c1y);
        coordinate(c2x, c2y);
        coordinate(x, y);
    }

    /**
     * Appends the contours of another path, mapped by an affine transform.
     *
     * @param other the path to append
     * @param xx the factor of x in the new x
     * @param xy the factor of y in the new x
     * @param yx the factor of x in the new y
     * @param yy the factor of y in the new y
     * @param dx the offset of the new x
     * @param dy the offset of the new y
     */
    public void append(GlyphPath other, double xx, double xy, double yx, double yy, double dx, double dy) {
        var at = 0;
        for (var index = 0; index < other.verbCount; index++) {
            var verb = other.verbs[index];
            var count = points(verb);
            ensure(1, 2 * count);
            verbs[verbCount++] = verb;
            for (var point = 0; point < count; point++) {
                var x = other.coordinates[at++];
                var y = other.coordinates[at++];
                coordinates[coordinateCount++] = xx * x + xy * y + dx;
                coordinates[coordinateCount++] = yx * x + yy * y + dy;
            }
        }
    }

    /**
     * Adds an axis-aligned rectangle as a contour.
     *
     * @param x0 the left edge
     * @param y0 the first horizontal edge
     * @param x1 the right edge
     * @param y1 the second horizontal edge
     */
    public void rectangle(double x0, double y0, double x1, double y1) {
        moveTo(x0, y0);
        lineTo(x1, y0);
        lineTo(x1, y1);
        lineTo(x0, y1);
    }

    /**
     * {@return whether the path has no segments}
     */
    public boolean isEmpty() {
        for (var index = 0; index < verbCount; index++) {
            if (verbs[index] != MOVE) {
                return false;
            }
        }
        return true;
    }

    /**
     * {@return the number of verbs}
     */
    public int size() {
        return verbCount;
    }

    /**
     * {@return a verb}
     *
     * @param index the verb index, below {@link #size()}
     */
    public byte verb(int index) {
        return verbs[index];
    }

    /**
     * {@return the coordinates of every point, x then y, in verb order}
     */
    public double[] coordinates() {
        return Arrays.copyOf(coordinates, coordinateCount);
    }

    /**
     * {@return the bounds of every point, control points included, as {@code xMin, yMin, xMax, yMax};
     * all zero for an empty path}
     */
    public double[] controlBounds() {
        if (coordinateCount == 0) {
            return new double[4];
        }
        var bounds = new double[]{Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY,
                Double.NEGATIVE_INFINITY};
        for (var index = 0; index < coordinateCount; index += 2) {
            bounds[0] = Math.min(bounds[0], coordinates[index]);
            bounds[1] = Math.min(bounds[1], coordinates[index + 1]);
            bounds[2] = Math.max(bounds[2], coordinates[index]);
            bounds[3] = Math.max(bounds[3], coordinates[index + 1]);
        }
        return bounds;
    }

    /**
     * Returns the signed area enclosed by the contours with their segments taken as lines between
     * their points, positive when the contours turn counter-clockwise with y up.
     *
     * @return the signed area of the control polygon
     */
    public double signedArea() {
        var area = 0.0;
        var startX = 0.0;
        var startY = 0.0;
        var lastX = 0.0;
        var lastY = 0.0;
        var at = 0;
        var open = false;
        for (var index = 0; index < verbCount; index++) {
            var verb = verbs[index];
            var count = points(verb);
            for (var point = 0; point < count; point++) {
                var x = coordinates[at++];
                var y = coordinates[at++];
                if (verb == MOVE) {
                    if (open) {
                        area += lastX * startY - startX * lastY;
                    }
                    startX = x;
                    startY = y;
                    open = true;
                } else {
                    area += lastX * y - x * lastY;
                }
                lastX = x;
                lastY = y;
            }
        }
        if (open) {
            area += lastX * startY - startX * lastY;
        }
        return area / 2;
    }

    /**
     * Calls a consumer with the lines that approximate the path after a projective mapping.
     *
     * <p>A point {@code (x, y)} maps to {@code ((m0 x + m1 y + m2) / w, (m3 x + m4 y + m5) / w)} with
     * {@code w = m6 x + m7 y + m8}; the control points are mapped and the curves split in the mapped
     * space until each line lies within {@code tolerance} of its curve. A point whose {@code w} is not
     * positive is moved to a small positive {@code w}, so that a perspective view of text turned past its
     * vanishing line stays bounded.
     *
     * @param matrix the nine factors, row by row
     * @param tolerance the largest distance between a curve and its lines, in mapped units, positive
     * @param lines receives each line
     */
    public void flatten(double[] matrix, double tolerance, GlyphOutline.LineSink lines)
            throws MediaException.LimitExceeded {
        var at = 0;
        var startX = 0.0;
        var startY = 0.0;
        var lastX = 0.0;
        var lastY = 0.0;
        var open = false;
        var mapped = new double[6];
        for (var index = 0; index < verbCount; index++) {
            var verb = verbs[index];
            var count = points(verb);
            for (var point = 0; point < count; point++) {
                map(matrix, coordinates[at++], coordinates[at++], mapped, 2 * point);
            }
            switch (verb) {
                case MOVE -> {
                    if (open && (lastX != startX || lastY != startY)) {
                        lines.line(lastX, lastY, startX, startY);
                    }
                    startX = mapped[0];
                    startY = mapped[1];
                    lastX = startX;
                    lastY = startY;
                    open = true;
                }
                case LINE -> {
                    lines.line(lastX, lastY, mapped[0], mapped[1]);
                    lastX = mapped[0];
                    lastY = mapped[1];
                }
                case QUAD -> {
                    quadratic(lastX, lastY, mapped[0], mapped[1], mapped[2], mapped[3], tolerance, lines);
                    lastX = mapped[2];
                    lastY = mapped[3];
                }
                default -> {
                    cubic(lastX, lastY, mapped[0], mapped[1], mapped[2], mapped[3], mapped[4], mapped[5], tolerance,
                            lines);
                    lastX = mapped[4];
                    lastY = mapped[5];
                }
            }
        }
        if (open && (lastX != startX || lastY != startY)) {
            lines.line(lastX, lastY, startX, startY);
        }
    }

    /**
     * Returns the path converted from a TrueType outline.
     *
     * @param outline the TrueType outline to convert
     * @return the path, with the implied on-curve points made explicit
     */
    public static GlyphPath of(GlyphOutline outline) {
        var path = new GlyphPath();
        var xs = outline.xs();
        var ys = outline.ys();
        var on = outline.onCurve();
        var first = 0;
        for (var end : outline.ends()) {
            var count = end - first;
            if (count < 2) {
                // a lone point draws nothing, but is kept as a contour, as font tools keep it
                if (count == 1) {
                    path.moveTo(xs[first], ys[first]);
                }
                first = end;
                continue;
            }
            var start = -1;
            for (var index = first; index < end; index++) {
                if (on[index]) {
                    start = index;
                    break;
                }
            }
            double startX;
            double startY;
            int following;
            int offset;
            if (start >= 0) {
                startX = xs[start];
                startY = ys[start];
                following = count - 1;
                offset = start - first + 1;
            } else {
                startX = (xs[first] + xs[end - 1]) / 2;
                startY = (ys[first] + ys[end - 1]) / 2;
                following = count;
                offset = 0;
            }
            path.moveTo(startX, startY);
            var control = false;
            var controlX = 0.0;
            var controlY = 0.0;
            for (var step = 0; step < following; step++) {
                var index = first + (offset + step) % count;
                var x = xs[index];
                var y = ys[index];
                if (on[index]) {
                    if (control) {
                        path.quadTo(controlX, controlY, x, y);
                    } else {
                        path.lineTo(x, y);
                    }
                    control = false;
                } else {
                    if (control) {
                        path.quadTo(controlX, controlY, (controlX + x) / 2, (controlY + y) / 2);
                    }
                    controlX = x;
                    controlY = y;
                    control = true;
                }
            }
            if (control) {
                path.quadTo(controlX, controlY, startX, startY);
            }
            first = end;
        }
        return path;
    }

    /**
     * Maps a point.
     *
     * @param m the matrix
     * @param x the x coordinate
     * @param y the y coordinate
     * @param out receives the mapped point
     * @param at the index of its x in {@code out}
     */
    private static void map(double[] m, double x, double y, double[] out, int at) {
        var w = m[6] * x + m[7] * y + m[8];
        var minimum = Math.max(1e-9, 1e-3 * Math.abs(m[8]));
        if (!(w >= minimum)) {
            w = minimum;
        }
        out[at] = (m[0] * x + m[1] * y + m[2]) / w;
        out[at + 1] = (m[3] * x + m[4] * y + m[5]) / w;
    }

    /**
     * Splits a quadratic segment into lines.
     */
    private static void quadratic(double x0, double y0, double cx, double cy, double x1, double y1, double tolerance,
                                  GlyphOutline.LineSink lines) throws MediaException.LimitExceeded {
        var deviation = StrictMath.hypot(x0 - 2 * cx + x1, y0 - 2 * cy + y1) / 4;
        var segments = segments(deviation, tolerance);
        var previousX = x0;
        var previousY = y0;
        for (var index = 1; index <= segments; index++) {
            var t = (double) index / segments;
            var u = 1 - t;
            var x = u * u * x0 + 2 * u * t * cx + t * t * x1;
            var y = u * u * y0 + 2 * u * t * cy + t * t * y1;
            lines.line(previousX, previousY, x, y);
            previousX = x;
            previousY = y;
        }
    }

    /**
     * Splits a cubic segment into lines.
     */
    private static void cubic(double x0, double y0, double c1x, double c1y, double c2x, double c2y, double x1,
                              double y1, double tolerance, GlyphOutline.LineSink lines)
            throws MediaException.LimitExceeded {
        // the distance from a cubic to its chord is at most 3/4 of the largest second difference
        var deviation = 0.75 * Math.max(StrictMath.hypot(x0 - 2 * c1x + c2x, y0 - 2 * c1y + c2y),
                StrictMath.hypot(c1x - 2 * c2x + x1, c1y - 2 * c2y + y1));
        var segments = segments(deviation, tolerance);
        var previousX = x0;
        var previousY = y0;
        for (var index = 1; index <= segments; index++) {
            var t = (double) index / segments;
            var u = 1 - t;
            var a = u * u * u;
            var b = 3 * u * u * t;
            var c = 3 * u * t * t;
            var d = t * t * t;
            var x = a * x0 + b * c1x + c * c2x + d * x1;
            var y = a * y0 + b * c1y + c * c2y + d * y1;
            lines.line(previousX, previousY, x, y);
            previousX = x;
            previousY = y;
        }
    }

    /**
     * {@return the number of lines a curve is split into}
     *
     * @param deviation the bound of the distance between the curve and its chord
     * @param tolerance the allowed distance
     */
    private static int segments(double deviation, double tolerance) {
        if (!(deviation > tolerance)) {
            return 1;
        }
        return (int) Math.min(MAX_SPLIT, Math.ceil(Math.sqrt(deviation / tolerance)));
    }

    /**
     * Starts a contour at a point when none is open.
     */
    private void startIfNeeded(double x, double y) {
        if (verbCount == 0) {
            add(MOVE, x, y);
        }
    }

    private void add(byte verb, double x, double y) {
        ensure(1, 2);
        verbs[verbCount++] = verb;
        coordinates[coordinateCount++] = x;
        coordinates[coordinateCount++] = y;
    }

    private void coordinate(double x, double y) {
        ensure(0, 2);
        coordinates[coordinateCount++] = x;
        coordinates[coordinateCount++] = y;
    }

    private void ensure(int moreVerbs, int moreCoordinates) {
        if (verbCount + moreVerbs > verbs.length) {
            verbs = Arrays.copyOf(verbs, Math.max(2 * verbs.length, verbCount + moreVerbs));
        }
        if (coordinateCount + moreCoordinates > coordinates.length) {
            coordinates = Arrays.copyOf(coordinates, Math.max(2 * coordinates.length, coordinateCount + moreCoordinates));
        }
    }

    /**
     * {@return the number of points a verb carries}
     *
     * @param verb the path verb
     */
    private static int points(byte verb) {
        return switch (verb) {
            case QUAD -> 2;
            case CUBIC -> 3;
            default -> 1;
        };
    }
}

package com.github.auties00.smalt.internal.subtitle.render;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.font.GlyphPath;
import com.github.auties00.smalt.internal.limits.LimitChecks;

import java.util.ArrayList;

/**
 * Parses the drawing commands of ASS ({@code \p} drawings and {@code \clip} vector clips) into an
 * outline.
 *
 * <p>Ports {@code ass_drawing.c} of libass (ISC License): the commands {@code m} (move, closing the
 * open contour), {@code n} (move without closing), {@code l} (lines), {@code b} (cubic Beziers),
 * {@code s} (a uniform cubic B-spline of at least three points), {@code p} (extends the spline) and
 * {@code c} (closes the spline), with the VSFilter rules libass keeps: commands before the first
 * point are ignored, a drawing whose first command is {@code n} is rejected, and partial coordinate
 * pairs are skipped. Coordinates keep the drawing's y-down orientation and are rounded to 1/64 as libass
 * stores them. This class is stateless.
 */
final class AssDrawing {
    private static final int MOVE = 0;
    private static final int MOVE_NC = 1;
    private static final int LINE = 2;
    private static final int CUBIC = 3;
    private static final int SPLINE = 4;
    private static final int EXTEND = 5;

    private AssDrawing() {
        throw new AssertionError();
    }

    /**
     * The result of parsing a drawing.
     *
     * @param path the outline, in drawing units with y down
     * @param minX the left of the points
     * @param minY the top of the points
     * @param maxX the right of the points
     * @param maxY the bottom of the points
     */
    record Shape(GlyphPath path, double minX, double minY, double maxX, double maxY) {
        boolean isEmpty() {
            return minX > maxX;
        }
    }

    /**
     * Parses a drawing.
     *
     * @param text the drawing commands
     * @param limits the bounds of the drawing
     * @return the shape; empty when the text draws nothing
     * @throws MediaException.LimitExceeded if the drawing has more than {@link MediaLimits#maxEntries()} points
     */
    static Shape parse(String text, MediaLimits limits) throws MediaException.LimitExceeded {
        var types = new ArrayList<Integer>();
        var xs = new ArrayList<Double>();
        var ys = new ArrayList<Double>();
        tokenize(text, types, xs, ys, limits);
        var path = new GlyphPath();
        double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY;
        var started = false;
        double penX = 0, penY = 0;
        var index = 0;
        while (index < types.size()) {
            var type = types.get(index);
            switch (type) {
                case MOVE_NC, MOVE -> {
                    penX = xs.get(index);
                    penY = ys.get(index);
                    minX = Math.min(minX, penX);
                    maxX = Math.max(maxX, penX);
                    minY = Math.min(minY, penY);
                    maxY = Math.max(maxY, penY);
                    if (type == MOVE && started) {
                        started = false;
                    }
                    index++;
                }
                case LINE -> {
                    var x = xs.get(index);
                    var y = ys.get(index);
                    minX = Math.min(minX, x);
                    maxX = Math.max(maxX, x);
                    minY = Math.min(minY, y);
                    maxY = Math.max(maxY, y);
                    if (!started) {
                        path.moveTo(penX, penY);
                    }
                    path.lineTo(x, y);
                    started = true;
                    index++;
                }
                case CUBIC, SPLINE -> {
                    var bounds = curve(path, xs, ys, index - 1, type == SPLINE, started);
                    minX = Math.min(minX, bounds[0]);
                    minY = Math.min(minY, bounds[1]);
                    maxX = Math.max(maxX, bounds[2]);
                    maxY = Math.max(maxY, bounds[3]);
                    started = true;
                    index += 3;
                }
                default -> {
                    var bounds = curve(path, xs, ys, index - 3, true, started);
                    minX = Math.min(minX, bounds[0]);
                    minY = Math.min(minY, bounds[1]);
                    maxX = Math.max(maxX, bounds[2]);
                    maxY = Math.max(maxY, bounds[3]);
                    started = true;
                    index++;
                }
            }
        }
        return new Shape(path, minX, minY, maxX, maxY);
    }

    /**
     * Adds a cubic Bezier or a B-spline segment of four points.
     *
     * @return the bounds of the four points
     */
    private static double[] curve(GlyphPath path, ArrayList<Double> xs, ArrayList<Double> ys, int first,
                                  boolean spline, boolean started) {
        var px = new long[4];
        var py = new long[4];
        var bounds = new double[]{Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY,
                Double.NEGATIVE_INFINITY};
        for (var index = 0; index < 4; index++) {
            px[index] = Math.round(xs.get(first + index) * 64);
            py[index] = Math.round(ys.get(first + index) * 64);
            bounds[0] = Math.min(bounds[0], px[index] / 64.0);
            bounds[1] = Math.min(bounds[1], py[index] / 64.0);
            bounds[2] = Math.max(bounds[2], px[index] / 64.0);
            bounds[3] = Math.max(bounds[3], py[index] / 64.0);
        }
        if (spline) {
            var x01 = (px[1] - px[0]) / 3;
            var y01 = (py[1] - py[0]) / 3;
            var x12 = (px[2] - px[1]) / 3;
            var y12 = (py[2] - py[1]) / 3;
            var x23 = (px[3] - px[2]) / 3;
            var y23 = (py[3] - py[2]) / 3;
            px[0] = px[1] + ((x12 - x01) >> 1);
            py[0] = py[1] + ((y12 - y01) >> 1);
            px[3] = px[2] + ((x23 - x12) >> 1);
            py[3] = py[2] + ((y23 - y12) >> 1);
            px[1] += x12;
            py[1] += y12;
            px[2] -= x12;
            py[2] -= y12;
        }
        if (!started) {
            path.moveTo(px[0] / 64.0, py[0] / 64.0);
        }
        path.cubicTo(px[1] / 64.0, py[1] / 64.0, px[2] / 64.0, py[2] / 64.0, px[3] / 64.0, py[3] / 64.0);
        return bounds;
    }

    private static void tokenize(String text, ArrayList<Integer> types, ArrayList<Double> xs, ArrayList<Double> ys,
                                 MediaLimits limits) throws MediaException.LimitExceeded {
        var position = new int[]{0};
        var root = false;
        var mSeen = false;
        var points = 0;
        var splineStart = -1;
        while (position[0] < text.length()) {
            var command = text.charAt(position[0]++);
            switch (command) {
                case 'm', 'n' -> {
                    if (command == 'm') {
                        mSeen = true;
                    }
                    if (!root) {
                        var point = point(text, position);
                        if (point == null) {
                            continue;
                        }
                        if (command == 'n' && !mSeen) {
                            types.clear();
                            return;
                        }
                        add(types, xs, ys, command == 'm' ? MOVE : MOVE_NC, point);
                        root = true;
                        points = 1;
                    }
                    points += many(text, position, types, xs, ys, command == 'm' ? MOVE : MOVE_NC, 1);
                }
                case 'l' -> {
                    if (root) {
                        points += many(text, position, types, xs, ys, LINE, 1);
                    }
                }
                case 'b' -> {
                    if (root) {
                        points += many(text, position, types, xs, ys, CUBIC, 3);
                    }
                }
                case 's', 'p' -> {
                    if (!root) {
                        continue;
                    }
                    if (command == 's') {
                        splineStart = types.size() - 1;
                        var saved = position[0];
                        var first = point(text, position);
                        var second = first == null ? null : point(text, position);
                        var third = second == null ? null : point(text, position);
                        if (third == null) {
                            splineStart = -1;
                            if (first == null) {
                                position[0] = saved;
                            }
                            continue;
                        }
                        add(types, xs, ys, SPLINE, first);
                        add(types, xs, ys, SPLINE, second);
                        add(types, xs, ys, SPLINE, third);
                        points += 3;
                    }
                    if (points < 3) {
                        continue;
                    }
                    points += many(text, position, types, xs, ys, EXTEND, 1);
                }
                case 'c' -> {
                    if (splineStart < 0) {
                        continue;
                    }
                    for (var step = 0; step < 3; step++) {
                        add(types, xs, ys, EXTEND, new double[]{xs.get(splineStart + step), ys.get(splineStart + step)});
                    }
                    splineStart = -1;
                }
                default -> {
                    // other characters are skipped until a known command
                }
            }
            LimitChecks.checkEntries(limits, types.size(), "points of an ASS drawing");
        }
    }

    private static void add(ArrayList<Integer> types, ArrayList<Double> xs, ArrayList<Double> ys, int type,
                            double[] point) {
        types.add(type);
        xs.add(point[0]);
        ys.add(point[1]);
    }

    private static int many(String text, int[] position, ArrayList<Integer> types, ArrayList<Double> xs,
                            ArrayList<Double> ys, int type, int batch) {
        var total = 0;
        var buffered = new ArrayList<double[]>();
        while (position[0] < text.length()) {
            var saved = position[0];
            var point = point(text, position);
            if (point == null) {
                position[0] = saved;
                break;
            }
            buffered.add(point);
            total++;
            if (buffered.size() == batch) {
                for (var each : buffered) {
                    add(types, xs, ys, type, each);
                }
                buffered.clear();
            }
        }
        return total - buffered.size();
    }

    /**
     * Reads a coordinate pair, as {@code strtod} reads two numbers after blanks.
     *
     * @return the point, rounded to 1/64, or {@code null}
     */
    private static double[] point(String text, int[] position) {
        var x = AssText.number(text, position);
        if (x == null) {
            return null;
        }
        var y = AssText.number(text, position);
        if (y == null) {
            return null;
        }
        return new double[]{Math.rint(x * 64) / 64, Math.rint(y * 64) / 64};
    }
}

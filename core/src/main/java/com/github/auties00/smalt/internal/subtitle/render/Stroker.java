package com.github.auties00.smalt.internal.subtitle.render;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.font.GlyphPath;

import java.util.ArrayList;
import java.util.List;

/**
 * Builds the border of an outline: the outline grown by an ellipse (its Minkowski sum with the
 * ellipse), the shape libass (ISC License) strokes with {@code ass_outline_stroke} for {@code \bord},
 * {@code \xbord} and {@code \ybord}.
 *
 * <p>The outline is flattened into polygons; the border is their union with, for each edge, the edge
 * swept by the ellipse (a quadrilateral between the edge moved to the ellipse's two support points
 * across it) and, at each vertex, the ellipse itself. Every part is turned to the winding direction of
 * the outline, so the nonzero rule fills their union. This class is stateless.
 */
final class Stroker {
    private Stroker() {
        throw new AssertionError();
    }

    /**
     * Returns the border of an outline.
     *
     * @param outline the outline, in the units of the radii
     * @param radiusX the horizontal radius of the ellipse, positive
     * @param radiusY the vertical radius of the ellipse, positive
     * @param tolerance the largest error of the flattened curves and ellipses, in the outline's units
     * @return the border as polygons, the outline included
     */
    static GlyphPath stroke(GlyphPath outline, double radiusX, double radiusY, double tolerance)
            throws MediaException.LimitExceeded {
        var polygons = polygons(outline, tolerance);
        var result = new GlyphPath();
        if (polygons.isEmpty()) {
            return result;
        }
        var total = 0.0;
        for (var polygon : polygons) {
            total += area(polygon, polygon.length);
        }
        var sign = total >= 0 ? 1 : -1;
        var radius = Math.max(radiusX, radiusY);
        var segments = (int) Math.clamp(Math.ceil(Math.PI / StrictMath.acos(Math.max(-1, 1 - tolerance / radius))), 8, 96);
        var ellipse = new double[2 * segments];
        for (var index = 0; index < segments; index++) {
            var angle = 2 * Math.PI * index / segments;
            ellipse[2 * index] = radiusX * StrictMath.cos(angle);
            ellipse[2 * index + 1] = radiusY * StrictMath.sin(angle) * sign;
        }
        var quad = new double[8];
        for (var polygon : polygons) {
            add(result, polygon, polygon.length, 0);
            var points = polygon.length / 2;
            for (var index = 0; index < points; index++) {
                var x0 = polygon[2 * index];
                var y0 = polygon[2 * index + 1];
                var next = (index + 1) % points;
                var x1 = polygon[2 * next];
                var y1 = polygon[2 * next + 1];
                var dx = x1 - x0;
                var dy = y1 - y0;
                var length = StrictMath.hypot(dx, dy);
                if (length > 0) {
                    var nx = -dy / length;
                    var ny = dx / length;
                    // the support point of the ellipse along the normal
                    var scale = StrictMath.hypot(radiusX * nx, radiusY * ny);
                    var sx = radiusX * radiusX * nx / scale;
                    var sy = radiusY * radiusY * ny / scale;
                    quad[0] = x0 + sx;
                    quad[1] = y0 + sy;
                    quad[2] = x1 + sx;
                    quad[3] = y1 + sy;
                    quad[4] = x1 - sx;
                    quad[5] = y1 - sy;
                    quad[6] = x0 - sx;
                    quad[7] = y0 - sy;
                    add(result, quad, 8, sign);
                }
                result.moveTo(x0 + ellipse[0], y0 + ellipse[1]);
                for (var step = 1; step < segments; step++) {
                    result.lineTo(x0 + ellipse[2 * step], y0 + ellipse[2 * step + 1]);
                }
            }
        }
        return result;
    }

    /**
     * Adds a polygon, turned to a winding direction.
     *
     * @param path the path receiving it
     * @param polygon the points, x then y
     * @param length the number of coordinates
     * @param sign the sign the polygon's area must have, or 0 to keep it as it is
     */
    private static void add(GlyphPath path, double[] polygon, int length, int sign) {
        var reverse = sign != 0 && area(polygon, length) * sign < 0;
        var points = length / 2;
        for (var step = 0; step < points; step++) {
            var index = reverse ? points - 1 - step : step;
            if (step == 0) {
                path.moveTo(polygon[2 * index], polygon[2 * index + 1]);
            } else {
                path.lineTo(polygon[2 * index], polygon[2 * index + 1]);
            }
        }
    }

    /**
     * {@return the signed area of a polygon}
     *
     * @param polygon the points, x then y
     * @param length the number of coordinates
     */
    private static double area(double[] polygon, int length) {
        var sum = 0.0;
        var points = length / 2;
        for (var index = 0; index < points; index++) {
            var next = (index + 1) % points;
            sum += polygon[2 * index] * polygon[2 * next + 1] - polygon[2 * next] * polygon[2 * index + 1];
        }
        return sum / 2;
    }

    /**
     * Flattens an outline into closed polygons.
     *
     * @param outline the outline to flatten
     * @param tolerance the largest distance between a curve and its lines
     * @return the polygons of three or more points, x then y
     */
    static List<double[]> polygons(GlyphPath outline, double tolerance) throws MediaException.LimitExceeded {
        var collector = new Collector();
        outline.flatten(new double[]{1, 0, 0, 0, 1, 0, 0, 0, 1}, tolerance, collector);
        collector.finish();
        return collector.polygons;
    }

    /**
     * Gathers the lines of a flattened outline into polygons: a line that does not start where the
     * last one ended starts a polygon.
     */
    private static final class Collector implements com.github.auties00.smalt.internal.font.GlyphOutline.LineSink {
        private final List<double[]> polygons = new ArrayList<>();
        private double[] current = new double[64];
        private int count;

        @Override
        public void line(double x0, double y0, double x1, double y1) {
            if (count == 0 || x0 != current[count - 2] || y0 != current[count - 1]) {
                finish();
                append(x0, y0);
            }
            append(x1, y1);
        }

        private void append(double x, double y) {
            if (count + 2 > current.length) {
                current = java.util.Arrays.copyOf(current, 2 * current.length);
            }
            current[count++] = x;
            current[count++] = y;
        }

        void finish() {
            if (count >= 6) {
                polygons.add(java.util.Arrays.copyOf(current, count));
            }
            count = 0;
        }
    }
}

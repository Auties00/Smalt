package com.github.auties00.smalt.internal.subtitle.render;

import com.github.auties00.smalt.internal.font.GlyphPath;

/**
 * Makes an outline bolder without changing its advance, as renderers synthesize a bold face: every
 * point, control points included, moves outward along the bisector of its two edges by half the
 * strength, so straight edges move by exactly half the strength and the outline grows by the strength
 * in each direction.
 *
 * <p>The outward side follows the orientation of the whole outline, so the holes of a glyph shrink as
 * its strokes thicken. This class is stateless.
 */
final class Embolden {
    private Embolden() {
        throw new AssertionError();
    }

    /**
     * Returns an outline made bolder.
     *
     * @param path the outline
     * @param strength the growth of the outline's width and height, in its units
     * @return the bolder outline
     */
    static GlyphPath apply(GlyphPath path, double strength) {
        if (path.isEmpty() || !(strength > 0)) {
            return path;
        }
        var coordinates = path.coordinates();
        var sign = path.signedArea() >= 0 ? 1 : -1;
        var moved = coordinates.clone();
        var half = strength / 2;
        // the points of each contour, from its move to the next
        var contourStart = 0;
        var at = 0;
        for (var index = 0; index <= path.size(); index++) {
            var verb = index < path.size() ? path.verb(index) : GlyphPath.MOVE;
            if (verb == GlyphPath.MOVE && at > contourStart) {
                shift(coordinates, moved, contourStart, at, half, sign);
                contourStart = at;
            }
            if (index < path.size()) {
                at += 2 * switch (verb) {
                    case GlyphPath.QUAD -> 2;
                    case GlyphPath.CUBIC -> 3;
                    default -> 1;
                };
            }
        }
        var result = new GlyphPath();
        at = 0;
        for (var index = 0; index < path.size(); index++) {
            switch (path.verb(index)) {
                case GlyphPath.MOVE -> result.moveTo(moved[at], moved[at + 1]);
                case GlyphPath.LINE -> result.lineTo(moved[at], moved[at + 1]);
                case GlyphPath.QUAD -> result.quadTo(moved[at], moved[at + 1], moved[at + 2], moved[at + 3]);
                default -> result.cubicTo(moved[at], moved[at + 1], moved[at + 2], moved[at + 3], moved[at + 4],
                        moved[at + 5]);
            }
            at += 2 * switch (path.verb(index)) {
                case GlyphPath.QUAD -> 2;
                case GlyphPath.CUBIC -> 3;
                default -> 1;
            };
        }
        return result;
    }

    private static void shift(double[] source, double[] target, int start, int end, double half, int sign) {
        var points = (end - start) / 2;
        if (points < 2) {
            return;
        }
        for (var point = 0; point < points; point++) {
            var x = source[start + 2 * point];
            var y = source[start + 2 * point + 1];
            var previous = point;
            double inX = 0;
            double inY = 0;
            for (var step = 1; step < points; step++) {
                previous = (point - step + points) % points;
                inX = x - source[start + 2 * previous];
                inY = y - source[start + 2 * previous + 1];
                if (inX != 0 || inY != 0) {
                    break;
                }
            }
            double outX = 0;
            double outY = 0;
            for (var step = 1; step < points; step++) {
                var next = (point + step) % points;
                outX = source[start + 2 * next] - x;
                outY = source[start + 2 * next + 1] - y;
                if (outX != 0 || outY != 0) {
                    break;
                }
            }
            var inLength = StrictMath.hypot(inX, inY);
            var outLength = StrictMath.hypot(outX, outY);
            if (inLength == 0 || outLength == 0) {
                continue;
            }
            inX /= inLength;
            inY /= inLength;
            outX /= outLength;
            outY /= outLength;
            // the outward normals of the two edges, averaged and scaled so that each edge moves by half
            var normalX = sign * (inY + outY);
            var normalY = -sign * (inX + outX);
            var cosine = 1 + inX * outX + inY * outY;
            if (cosine < 1e-6) {
                continue;
            }
            var limit = Math.min(inLength, outLength);
            var factor = Math.min(half / cosine, limit);
            target[start + 2 * point] = x + normalX * factor;
            target[start + 2 * point + 1] = y + normalY * factor;
        }
    }
}

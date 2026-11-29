/* Ports the EBU ADM Renderer 2.1.0 (ear/core/point_source.py: AllocentricPanner; ear/core/objectbased/allo_extent.py;
   ear/core/objectbased/gain_calc.py: AlloChannelLockHandler, ZoneExclusionHandler.get_excluded and the Cartesian
   path of GainCalc.render; ear/core/allocentric.py: get_excluded). Copyright (c) 2018-2019 EBU ADM Renderer
   Authors; BSD 3-Clause Clear License. Modified for Smalt. */
package com.github.auties00.smalt.audio.ac3.internal;

import java.util.Arrays;

/**
 * Computes the loudspeaker gains of an object at a Cartesian (allocentric) position with the object-based renderer
 * of Recommendation ITU-R BS.2127: zone exclusion, channel lock, and point source or extent panning over the
 * allocentric loudspeaker positions of the layout.
 *
 * <p>Positions use the Cartesian coordinates of Recommendation ITU-R BS.2076: X from -1 (left) to 1 (right), Y from
 * -1 (back) to 1 (front), Z from -1 (floor) to 1 (ceiling). The LFE channels take no part. Instances are immutable
 * apart from their scratch arrays, and not thread-safe.
 */
final class AllocentricPanner {
    /**
     * The number of virtual sources per axis of the extent panner.
     */
    private static final int VIRTUAL_SOURCES = 40;

    /**
     * The exponent of the lowest gain the extent panner keeps, -130 dB.
     */
    private static final double FLOOR_EXPONENT = 6.5;

    /**
     * The lowest gain the extent panner keeps.
     */
    private static final double FLOOR = StrictMath.pow(10, -FLOOR_EXPONENT);

    /**
     * The tolerance of the zone and channel lock comparisons.
     */
    private static final double TOLERANCE = 1e-5;

    /**
     * The allocentric position of each loudspeaker, X, Y and Z.
     */
    private final double[][] positions;

    /**
     * The nominal position of each loudspeaker on the unit sphere, used for zone exclusion.
     */
    private final double[][] nominal;

    /**
     * The channel lock priority of each loudspeaker: lower wins a tie.
     */
    private final int[] priority;

    /**
     * Constructs a panner for a layout.
     *
     * @param positions the allocentric position of each loudspeaker
     * @param azimuths the nominal azimuth of each loudspeaker in degrees, anticlockwise from the front
     * @param elevations the nominal elevation of each loudspeaker in degrees
     */
    AllocentricPanner(double[][] positions, double[] azimuths, double[] elevations) {
        var count = positions.length;
        this.positions = positions;
        this.nominal = new double[count][];
        for (var i = 0; i < count; i++) {
            var az = Math.toRadians(azimuths[i]);
            var el = Math.toRadians(elevations[i]);
            nominal[i] = new double[]{StrictMath.sin(-az) * StrictMath.cos(el), StrictMath.cos(-az) * StrictMath.cos(el), StrictMath.sin(el)};
        }
        var order = new Integer[count];
        for (var i = 0; i < count; i++) {
            order[i] = i;
        }
        // lowest absolute elevation first, then elevation, absolute azimuth and azimuth
        Arrays.sort(order, (a, b) -> {
            var compare = Double.compare(Math.abs(elevations[a]), Math.abs(elevations[b]));
            if (compare == 0) {
                compare = Double.compare(elevations[a], elevations[b]);
            }
            if (compare == 0) {
                compare = Double.compare(Math.abs(azimuths[a]), Math.abs(azimuths[b]));
            }
            if (compare == 0) {
                compare = Double.compare(azimuths[a], azimuths[b]);
            }
            return compare;
        });
        this.priority = new int[count];
        for (var rank = 0; rank < count; rank++) {
            priority[order[rank]] = rank;
        }
    }

    /**
     * {@return the number of loudspeakers}
     */
    int speakers() {
        return positions.length;
    }

    /**
     * Returns the allocentric position of a loudspeaker.
     *
     * @param speaker the loudspeaker
     * @return its X, Y and Z coordinates
     */
    double[] position(int speaker) {
        return positions[speaker];
    }

    /**
     * Computes the gains of an object (BS.2127 clause 7.3 for Cartesian metadata).
     *
     * @param x the X coordinate
     * @param y the Y coordinate
     * @param z the Z coordinate
     * @param width the object's extent along X
     * @param depth the object's extent along Y
     * @param height the object's extent along Z
     * @param channelLock whether the object locks to the closest loudspeaker within 0.4
     * @param zones the excluded zones, each {@code minX, maxX, minY, maxY, minZ, maxZ}
     * @param gains receives the gain of each loudspeaker
     */
    void gains(double x, double y, double z, double width, double depth, double height, boolean channelLock,
               double[][] zones, double[] gains) {
        var count = positions.length;
        var excluded = excluded(zones);
        var position = new double[]{Math.clamp(x, -1, 1), Math.clamp(y, -1, 1), Math.clamp(z, -1, 1)};
        if (channelLock) {
            position = lock(position, excluded);
        }
        var kept = 0;
        for (var i = 0; i < count; i++) {
            kept += excluded[i] ? 0 : 1;
        }
        var subset = new double[kept][];
        var index = new int[kept];
        var k = 0;
        for (var i = 0; i < count; i++) {
            if (!excluded[i]) {
                subset[k] = positions[i];
                index[k++] = i;
            }
        }
        double[] partial;
        if (width == 0 && height == 0 && depth == 0) {
            partial = point(subset, position);
        } else {
            partial = extent(subset, position, width, height, depth);
        }
        Arrays.fill(gains, 0, count, 0);
        for (var s = 0; s < kept; s++) {
            var gain = partial[s];
            gains[index[s]] = Double.isNaN(gain) ? 0 : gain;
        }
    }

    /**
     * Returns the loudspeakers inside the excluded zones (gain_calc.ZoneExclusionHandler.get_excluded and
     * allocentric.get_excluded).
     *
     * @param zones the excluded zones
     * @return the exclusion mask
     */
    private boolean[] excluded(double[][] zones) {
        var count = positions.length;
        var excluded = new boolean[count];
        var epsilon = 1e-6;
        for (var zone : zones) {
            for (var i = 0; i < count; i++) {
                var p = nominal[i];
                excluded[i] |= p[0] - epsilon < zone[1] && p[1] - epsilon < zone[3] && p[2] - epsilon < zone[5]
                        && p[0] + epsilon > zone[0] && p[1] + epsilon > zone[2] && p[2] + epsilon > zone[4];
            }
        }
        var result = excluded.clone();
        for (var i = 0; i < count; i++) {
            var c = positions[i];
            if (excluded[i] && Math.abs(c[0]) == 1.0 && Math.abs(c[1]) != 1.0) {
                for (var k = 0; k < count; k++) {
                    if (positions[k][1] == c[1] && positions[k][2] == c[2]) {
                        result[k] = true;
                    }
                }
            }
        }
        var all = true;
        for (var value : result) {
            all &= value;
        }
        if (all) {
            Arrays.fill(result, false);
        }
        return result;
    }

    /**
     * Moves a position onto the closest loudspeaker within a distance of 0.4, if any (AlloChannelLockHandler).
     *
     * @param position the object position, X, Y then Z
     * @param excluded the excluded loudspeakers
     * @return the locked position
     */
    private double[] lock(double[] position, boolean[] excluded) {
        var best = -1;
        var bestDistance = Double.POSITIVE_INFINITY;
        var weighted = new double[positions.length];
        for (var i = 0; i < positions.length; i++) {
            if (excluded[i]) {
                continue;
            }
            var c = positions[i];
            var dx = position[0] - c[0];
            var dy = position[1] - c[1];
            var dz = position[2] - c[2];
            if (Math.sqrt(dx * dx + dy * dy + dz * dz) >= 0.4 + TOLERANCE) {
                weighted[i] = Double.NaN;
                continue;
            }
            weighted[i] = Math.sqrt(dx * dx / 16 + 4 * dy * dy + 32 * dz * dz);
            bestDistance = Math.min(bestDistance, weighted[i]);
        }
        for (var i = 0; i < positions.length; i++) {
            if (!excluded[i] && !Double.isNaN(weighted[i]) && weighted[i] < bestDistance + TOLERANCE
                    && (best < 0 || priority[i] < priority[best])) {
                best = i;
            }
        }
        return best < 0 ? position : positions[best].clone();
    }

    /**
     * Pans a point source between the loudspeakers (point_source.AllocentricPanner.handle): a balance between the
     * two closest planes of loudspeakers, in each plane between the two closest rows, in each row between the two
     * closest loudspeakers.
     *
     * @param speakers the loudspeaker positions
     * @param position the source position
     * @return the gain of each loudspeaker
     */
    static double[] point(double[][] speakers, double[] position) {
        var gains = new double[speakers.length];
        var planes = sortedDistinct(speakers, 2, -1, Double.NaN, Double.NaN);
        var zPlanes = bracket(planes, position[2]);
        var zGains = balance(planes[zPlanes[0]], planes[zPlanes[1]], position[2]);
        for (var zi = 0; zi < 2; zi++) {
            var plane = planes[zPlanes[zi]];
            var rows = sortedDistinct(speakers, 1, 2, plane, Double.NaN);
            var yRows = bracket(rows, position[1]);
            var yGains = balance(rows[yRows[0]], rows[yRows[1]], position[1]);
            for (var yi = 0; yi < 2; yi++) {
                var row = rows[yRows[yi]];
                var columns = sortedDistinct(speakers, 0, 2, plane, row);
                var xColumns = bracket(columns, position[0]);
                var xGains = balance(columns[xColumns[0]], columns[xColumns[1]], position[0]);
                for (var xi = 0; xi < 2; xi++) {
                    var column = columns[xColumns[xi]];
                    for (var s = 0; s < speakers.length; s++) {
                        var p = speakers[s];
                        if (p[2] == plane && p[1] == row && p[0] == column) {
                            gains[s] = zGains[zi] * yGains[yi] * xGains[xi];
                        }
                    }
                }
            }
        }
        return gains;
    }

    /**
     * Returns the distinct values of one coordinate among the loudspeakers in a plane and row, in increasing order.
     *
     * @param speakers the loudspeaker positions
     * @param axis the coordinate
     * @param filter the plane coordinate to match, {@code 2}, or {@code -1} for every loudspeaker
     * @param plane the Z coordinate the loudspeakers must have when filtering
     * @param row the Y coordinate the loudspeakers must have, or NaN for any
     * @return the values
     */
    private static double[] sortedDistinct(double[][] speakers, int axis, int filter, double plane, double row) {
        return Arrays.stream(speakers)
                .filter(p -> filter < 0 || (p[2] == plane && (Double.isNaN(row) || p[1] == row)))
                .mapToDouble(p -> p[axis])
                .distinct()
                .sorted()
                .toArray();
    }

    /**
     * Finds the two values bracketing a coordinate ({@code _find_planes}, {@code _find_rows},
     * {@code _find_columns}).
     *
     * @param values the sorted values
     * @param value the coordinate
     * @return the indices of the lower and upper values, equal when the coordinate is outside or on a value
     */
    private static int[] bracket(double[] values, double value) {
        if (value <= values[0]) {
            return new int[]{0, 0};
        }
        for (var i = 0; i < values.length; i++) {
            if (values[i] == value) {
                return new int[]{i, i};
            }
            if (values[i] > value) {
                return new int[]{i - 1, i};
            }
        }
        return new int[]{values.length - 1, values.length - 1};
    }

    /**
     * Pans between two coordinates with a sine law ({@code _single_balance_pan}).
     *
     * @param minimum the lower coordinate
     * @param maximum the upper coordinate
     * @param value the source coordinate
     * @return the gains of the lower and the upper coordinate
     */
    private static double[] balance(double minimum, double maximum, double value) {
        if (minimum == maximum) {
            return new double[]{1, 1};
        }
        if (value <= minimum) {
            return new double[]{0, 1};
        }
        if (value >= maximum) {
            return new double[]{1, 0};
        }
        var angle = (value - minimum) / (maximum - minimum) * Math.PI / 2;
        return new double[]{StrictMath.cos(angle), StrictMath.sin(angle)};
    }

    /**
     * Pans a source of non-zero size (allo_extent.get_gains).
     *
     * @param speakers the loudspeaker positions
     * @param position the source position
     * @param sizeX the width
     * @param sizeY the depth
     * @param sizeZ the height
     * @return the gain of each loudspeaker
     */
    static double[] extent(double[][] speakers, double[] position, double sizeX, double sizeY, double sizeZ) {
        var xo = position[0];
        var yo = position[1];
        var zo = position[2];
        var layers = Arrays.stream(speakers).mapToDouble(p -> p[2]).distinct().count();
        var nz = layers >= 3 ? VIRTUAL_SOURCES : VIRTUAL_SOURCES / 2;
        var xs = linspace(-1, 1, VIRTUAL_SOURCES);
        var ys = linspace(-1, 1, VIRTUAL_SOURCES);
        double[] zs;
        if (layers >= 3) {
            zs = linspace(-1, 1, nz);
        } else {
            zs = linspace(0, 1, nz);
            zo = Math.max(0, zo);
        }
        var sx = Math.max(scaleSize(sizeX), 2.0 / (VIRTUAL_SOURCES - 1));
        var sy = Math.max(scaleSize(sizeY), 2.0 / (VIRTUAL_SOURCES - 1));
        var sz = Math.max(scaleSize(sizeZ), 2.0 / (nz - 1));
        var sEff = effectiveSize(speakers, sx, sy, sz);
        var p = sEff <= 0.5 ? 6.0 : 6.0 - 4.0 * ((sEff - 0.5) / (2.8 - 0.5));
        var dim = dimensions(speakers);
        var mu = mu(dim, sx, sy, sz, xo, yo, zo);
        var wx = new double[xs.length];
        var wy = new double[ys.length];
        var wz = new double[zs.length];
        for (var i = 0; i < xs.length; i++) {
            wx[i] = StrictMath.pow(10, -Math.min(StrictMath.pow(1.5 * (xs[i] - xo) / (2.0 * sx), 4.0), FLOOR_EXPONENT));
        }
        for (var i = 0; i < ys.length; i++) {
            wy[i] = StrictMath.pow(10, -Math.min(StrictMath.pow(1.5 * (ys[i] - yo) / (2.0 * sy), 4.0), FLOOR_EXPONENT));
        }
        for (var i = 0; i < zs.length; i++) {
            wz[i] = StrictMath.pow(10, -Math.min(StrictMath.pow(1.5 * (zs[i] - zo) / sz, 4.0), FLOOR_EXPONENT))
                    * StrictMath.cos(zs[i] * Math.PI * (3.0 / 7.0));
        }
        var gx = separated(speakers, xs, 0);
        var gy = separated(speakers, ys, 1);
        var gz = separated(speakers, zs, 2);
        var count = speakers.length;
        var fx = new double[count];
        var fy = new double[count];
        var fz = new double[count];
        var inside = new double[count];
        for (var s = 0; s < count; s++) {
            fx[s] = sum(gx[s], wx, p);
            fy[s] = sum(gy[s], wy, p);
            fz[s] = sum(gz[s], wz, p);
            inside[s] = fx[s] * fy[s] * fz[s];
        }
        var insideNorm = normalize(inside);
        var size = new double[count];
        for (var s = 0; s < count; s++) {
            var floor = StrictMath.pow(gz[s][0] * wz[0], p);
            var ceiling = StrictMath.pow(gz[s][zs.length - 1] * wz[zs.length - 1], p);
            var left = StrictMath.pow(gx[s][0] * wx[0], p);
            var right = StrictMath.pow(gx[s][xs.length - 1] * wx[xs.length - 1], p);
            var front = StrictMath.pow(gy[s][0] * wy[0], p);
            var back = StrictMath.pow(gy[s][ys.length - 1] * wy[ys.length - 1], p);
            var bound = left * fy[s] * fz[s] + right * fy[s] * fz[s] + fx[s] * front * fz[s]
                    + fx[s] * back * fz[s] + fx[s] * fy[s] * ceiling + fx[s] * fy[s] * floor;
            size[s] = StrictMath.pow(bound + mu * insideNorm[s], 1.0 / p);
        }
        var sizeNorm = normalize(size);
        double alpha;
        double beta;
        var fade = 0.2;
        if (sEff < fade) {
            alpha = StrictMath.cos(sEff * Math.PI / (fade * 2.0));
            beta = StrictMath.sin(sEff * Math.PI / (fade * 2.0));
        } else {
            alpha = 0.0;
            beta = 1.0;
        }
        var px = separated(speakers, new double[]{xo}, 0);
        var py = separated(speakers, new double[]{yo}, 1);
        var pz = separated(speakers, new double[]{zo}, 2);
        var total = new double[count];
        for (var s = 0; s < count; s++) {
            total[s] = alpha * px[s][0] * py[s][0] * pz[s][0] + beta * sizeNorm[s];
        }
        return normalize(total);
    }

    /**
     * Returns {@code count} evenly spaced values from {@code start} to {@code stop} inclusive.
     *
     * @param start the first value
     * @param stop the last value
     * @param count the number of values
     * @return the values
     */
    private static double[] linspace(double start, double stop, int count) {
        var values = new double[count];
        var step = (stop - start) / (count - 1);
        for (var i = 0; i < count; i++) {
            values[i] = start + i * step;
        }
        values[count - 1] = stop;
        return values;
    }

    /**
     * Scales a size to the virtual source space ({@code _scale_size}).
     *
     * @param value the size
     * @return the scaled size
     */
    private static double scaleSize(double value) {
        double[] from = {0.0, 0.2, 0.5, 0.75, 1.0};
        double[] to = {0.0, 0.3, 1.0, 1.8, 2.8};
        var v = Math.min(value, 1.0);
        if (v <= from[0]) {
            return to[0];
        }
        for (var i = 1; i < from.length; i++) {
            if (v <= from[i]) {
                return to[i - 1] + (v - from[i - 1]) * (to[i] - to[i - 1]) / (from[i] - from[i - 1]);
            }
        }
        return to[to.length - 1];
    }

    /**
     * Returns the effective size of the source ({@code _s_eff}).
     *
     * @param speakers the loudspeaker positions
     * @param sx the scaled width
     * @param sy the scaled depth
     * @param sz the scaled height
     * @return the effective size
     */
    private static double effectiveSize(double[][] speakers, double sx, double sy, double sz) {
        var line = true;
        var horizontal = true;
        for (var p : speakers) {
            line &= p[1] == speakers[0][1] && p[2] == speakers[0][2];
            horizontal &= p[2] == speakers[0][2];
        }
        if (line) {
            return sx;
        }
        if (horizontal) {
            var low = Math.min(sx, sy);
            var high = Math.max(sx, sy);
            return 0.75 * high + 0.25 * low;
        }
        double[] sorted = {sx, sy, sz};
        Arrays.sort(sorted);
        return (6.0 / 9.0) * sorted[2] + (2.0 / 9.0) * sorted[1] + (1.0 / 9.0) * sorted[0];
    }

    /**
     * Returns the number of axes along which the loudspeakers differ ({@code _dim}).
     *
     * @param speakers the loudspeaker positions
     * @return the dimension, from 0 to 3
     */
    private static int dimensions(double[][] speakers) {
        var dim = 0;
        for (var axis = 0; axis < 3; axis++) {
            for (var p : speakers) {
                if (p[axis] != speakers[0][axis]) {
                    dim++;
                    break;
                }
            }
        }
        return dim;
    }

    /**
     * Returns the weight of the inside gains ({@code _mu}).
     *
     * @param dim the dimension of the layout
     * @param sx the scaled width
     * @param sy the scaled depth
     * @param sz the scaled height
     * @param xo the source X
     * @param yo the source Y
     * @param zo the source Z
     * @return the weight
     */
    private static double mu(int dim, double sx, double sy, double sz, double xo, double yo, double zo) {
        double bound;
        if (dim == 1) {
            bound = Math.min(xo + 1, 1 - xo);
            var n = h(sx, bound);
            return n * n * n;
        }
        if (dim == 2) {
            bound = Math.min(Math.min(xo + 1, 1 - xo), Math.min(yo + 1, 1 - yo));
            return StrictMath.pow(h(sx, bound) * h(sy, bound), 1.5);
        }
        bound = Math.min(Math.min(Math.min(xo + 1, 1 - xo), Math.min(yo + 1, 1 - yo)), Math.min(zo + 1, 1 - zo));
        return h(sx, bound) * h(sy, bound) * h(sz, bound);
    }

    /**
     * The per-axis term of {@link #mu} ({@code _h}).
     *
     * @param s the scaled size
     * @param bound the distance to the closest boundary
     * @return the term
     */
    private static double h(double s, double bound) {
        if (bound >= 2.0 * s && bound >= 0.4) {
            var n = Math.max(2.0 * s, 0.4);
            return StrictMath.cbrt(n * n * n / (0.16 * 2.0 * s));
        }
        var a = bound / 0.4;
        return StrictMath.cbrt(bound / 2.0 * (a * a));
    }

    /**
     * Returns the point source gain of each loudspeaker along one axis for each virtual source coordinate
     * ({@code _calc_g_point_separated}).
     *
     * @param speakers the loudspeaker positions
     * @param values the virtual source coordinates
     * @param axis the axis: 0 for X (bracketed within the loudspeaker's row), 1 for Y (within its plane), 2 for Z
     * (among every loudspeaker)
     * @return the gains, by loudspeaker and coordinate
     */
    private static double[][] separated(double[][] speakers, double[] values, int axis) {
        var gains = new double[speakers.length][values.length];
        for (var s = 0; s < speakers.length; s++) {
            var pos = speakers[s];
            for (var i = 0; i < values.length; i++) {
                var value = values[i];
                var lo = Double.NaN;
                var hi = Double.NaN;
                for (var other : speakers) {
                    if (axis == 1 && other[2] != pos[2] || axis == 0 && (other[2] != pos[2] || other[1] != pos[1])) {
                        continue;
                    }
                    var c = other[axis];
                    if (c <= value) {
                        lo = Double.isNaN(lo) ? c : Math.max(lo, c);
                    }
                    if (c >= value) {
                        hi = Double.isNaN(hi) ? c : Math.min(hi, c);
                    }
                }
                var mine = pos[axis];
                double g;
                if (Double.isNaN(lo)) {
                    g = mine != hi ? 0.0 : 1.0;
                } else if (Double.isNaN(hi)) {
                    g = mine != lo ? 0.0 : 1.0;
                } else if (lo <= mine && mine <= hi) {
                    if (lo == hi) {
                        g = 1.0;
                    } else if (lo == mine) {
                        g = StrictMath.cos((value - lo) / (hi - lo) * Math.PI / 2.0);
                    } else {
                        g = StrictMath.sin((value - lo) / (hi - lo) * Math.PI / 2.0);
                    }
                } else {
                    g = 0.0;
                }
                gains[s][i] = g;
            }
        }
        return gains;
    }

    /**
     * Sums the weighted point gains of one loudspeaker raised to a power ({@code _calc_f}).
     *
     * @param point the point gains by virtual source
     * @param weights the weights by virtual source
     * @param p the exponent
     * @return the sum, or 0 below -130 dB
     */
    private static double sum(double[] point, double[] weights, double p) {
        var total = 0.0;
        for (var i = 0; i < point.length; i++) {
            total += StrictMath.pow(point[i] * weights[i], p);
        }
        return total < FLOOR ? 0.0 : total;
    }

    /**
     * Normalizes a vector to unit length, or returns zeros for a vector of length below 1e-16.
     *
     * @param vector the vector to normalize
     * @return the normalized vector
     */
    private static double[] normalize(double[] vector) {
        var length = 0.0;
        for (var v : vector) {
            length += v * v;
        }
        length = Math.sqrt(length);
        var result = new double[vector.length];
        if (length > 1e-16) {
            for (var i = 0; i < vector.length; i++) {
                result[i] = vector[i] / length;
            }
        }
        return result;
    }
}

package com.github.auties00.smalt.harness.quality;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.IntStream;

/**
 * The sizes and qualities an encoder reaches on one clip, a point for each setting. Two curves compare at equal
 * quality ({@link #bdRate}) or at equal size ({@link #bdQuality}) by the method of Bjontegaard (ITU-T VCEG-M33), with
 * monotone cubic pieces in place of one polynomial, over what they have in common.
 */
record Curve(List<Point> points) {
    /** The steps of the integrals. */
    private static final int STEPS = 200;

    /** The share of the smaller range two curves must have in common: with less, a few steps would decide. */
    private static final double COMMON = 0.3;

    /**
     * One encode.
     *
     * @param size the coded size, in any unit all points share
     * @param quality a value for each metric, higher for better
     */
    record Point(double size, List<Double> quality) {
    }

    Curve {
        points = points.stream().sorted(Comparator.comparingDouble(Point::size)).toList();
    }

    /**
     * Returns how much larger the files of a curve are than those of another at equal quality.
     *
     * @param reference the curve compared with
     * @param metric the index of the metric
     * @return the mean difference in percent, positive where this curve is worse
     */
    double bdRate(Curve reference, int metric) {
        var ours = pieces(metric, false);
        var theirs = reference.pieces(metric, false);
        return 100 * Math.expm1(ours.meanDifference(theirs));
    }

    /**
     * Returns how much better the quality of a curve is than that of another at equal size.
     *
     * @param reference the curve compared with
     * @param metric the index of the metric
     * @return the mean difference in units of the metric, negative where this curve is worse
     */
    double bdQuality(Curve reference, int metric) {
        return pieces(metric, true).meanDifference(reference.pieces(metric, true));
    }

    /** {@return the most the quality falls from one point to a larger one, 0 if it never does} */
    double fall(int metric) {
        var best = Double.NEGATIVE_INFINITY;
        var fall = 0.0;
        for (var point : points) {
            best = Math.max(best, point.quality.get(metric));
            fall = Math.max(fall, best - point.quality.get(metric));
        }
        return fall;
    }

    /** {@return the share of the smaller range of qualities that two curves have in common} */
    double common(Curve reference, int metric) {
        return pieces(metric, false).common(reference.pieces(metric, false));
    }

    /**
     * Returns the quality at a size between those of the points.
     *
     * @param metric the index of the metric
     * @param size the size
     * @return the interpolated quality
     * @throws IllegalStateException if the size is not between those of the points
     */
    double quality(int metric, double size) {
        var pieces = pieces(metric, true);
        var x = Math.log(size);
        if (x < pieces.x[0] || x > pieces.x[pieces.x.length - 1]) {
            throw new IllegalStateException("no point of the reference near the size " + size + ": " + points);
        }
        return pieces.at(x);
    }

    /**
     * Returns the curve with no quality above a cap, for comparisons in which what is better than that does not count.
     *
     * @param caps the cap of each metric, infinite for none
     * @return the curve
     */
    Curve capped(double... caps) {
        return new Curve(points.stream().map(point -> new Point(point.size, IntStream.range(0, point.quality.size())
                .mapToObj(metric -> Math.min(point.quality.get(metric), caps[metric])).toList())).toList());
    }

    /** Returns quality over the logarithm of the size, or the reverse. */
    private Pieces pieces(int metric, boolean overSize) {
        var kept = new ArrayList<Point>();
        for (var point : points) {
            // a function of the quality needs qualities that grow with the size
            if (overSize ? kept.isEmpty() || point.size > kept.getLast().size
                    : kept.isEmpty() || point.quality.get(metric) > kept.getLast().quality.get(metric)) {
                kept.add(point);
            }
        }
        if (kept.size() < 3) {
            throw new IllegalStateException("the quality does not grow with the size: " + points);
        }
        var sizes = kept.stream().mapToDouble(point -> Math.log(point.size)).toArray();
        var qualities = kept.stream().mapToDouble(point -> point.quality.get(metric)).toArray();
        return overSize ? new Pieces(sizes, qualities) : new Pieces(qualities, sizes);
    }

    /** A monotone piecewise cubic through points of increasing {@code x} (Fritsch and Carlson). */
    private static final class Pieces {
        final double[] x;
        private final double[] y;
        private final double[] slope;

        Pieces(double[] x, double[] y) {
            this.x = x;
            this.y = y;
            var n = x.length;
            var secant = new double[n - 1];
            for (var i = 0; i + 1 < n; i++) {
                secant[i] = (y[i + 1] - y[i]) / (x[i + 1] - x[i]);
            }
            slope = new double[n];
            slope[0] = secant[0];
            slope[n - 1] = secant[n - 2];
            for (var i = 1; i + 1 < n; i++) {
                var before = x[i] - x[i - 1];
                var after = x[i + 1] - x[i];
                slope[i] = secant[i - 1] * secant[i] <= 0 ? 0 : 3 * (before + after)
                        / ((2 * after + before) / secant[i - 1] + (after + 2 * before) / secant[i]);
            }
        }

        double at(double value) {
            var i = 0;
            while (i + 2 < x.length && value > x[i + 1]) {
                i++;
            }
            var width = x[i + 1] - x[i];
            var t = (value - x[i]) / width;
            var u = 1 - t;
            return y[i] * u * u * (1 + 2 * t) + y[i + 1] * t * t * (3 - 2 * t)
                    + width * t * u * (slope[i] * u - slope[i + 1] * t);
        }

        double common(Pieces other) {
            var smaller = Math.min(x[x.length - 1] - x[0], other.x[other.x.length - 1] - other.x[0]);
            return (Math.min(x[x.length - 1], other.x[other.x.length - 1]) - Math.max(x[0], other.x[0])) / smaller;
        }

        double meanDifference(Pieces other) {
            var low = Math.max(x[0], other.x[0]);
            var high = Math.min(x[x.length - 1], other.x[other.x.length - 1]);
            if (common(other) < COMMON) {
                throw new IllegalStateException("the curves have too little in common: " + List.of(x[0],
                        x[x.length - 1], other.x[0], other.x[other.x.length - 1]));
            }
            var sum = 0.0;
            for (var step = 0; step < STEPS; step++) {
                var value = low + (high - low) * (step + 0.5) / STEPS;
                sum += at(value) - other.at(value);
            }
            return sum / STEPS;
        }
    }
}

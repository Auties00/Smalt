package com.github.auties00.smalt.harness.quality;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DisplayName("Rate and quality curves")
class CurveTest {
    /** Returns a curve of a typical shape: about 6 dB for each doubling at first, less later. */
    private static Curve curve(double size, double quality, double shift) {
        var points = new ArrayList<Curve.Point>();
        for (var i = 0; i < 4; i++) {
            var x = i + shift;
            points.add(new Curve.Point(size * StrictMath.pow(2, x), List.of(quality + 6 * x - 0.4 * x * x)));
        }
        return new Curve(points);
    }

    @Test
    @DisplayName("files 10% larger at every quality give 10%, whatever settings the points are at")
    void size() {
        assertEquals(10, curve(1100, 30, 0).bdRate(curve(1000, 30, 0), 0), 1e-9);
        assertEquals(10, curve(1100, 30, 0.5).bdRate(curve(1000, 30, 0), 0), 0.3);
        assertEquals(-9.09, curve(1000, 30, 0).bdRate(curve(1100, 30, 0), 0), 0.01);
    }

    @Test
    @DisplayName("a quality 0.15 dB lower at every size gives -0.15 dB, and is found at a size between the points")
    void quality() {
        assertEquals(-0.15, curve(1000, 29.85, 0).bdQuality(curve(1000, 30, 0), 0), 1e-9);
        assertEquals(30 + 6 * 1.5 - 0.4 * 2.25, curve(1000, 30, 0).quality(0, 1000 * StrictMath.pow(2, 1.5)), 0.03);
    }

    @Test
    @DisplayName("curves that cannot be compared are refused, not passed")
    void incomparable() {
        var curve = curve(1000, 30, 0);
        assertThrows(IllegalStateException.class, () -> curve(1000, 60, 0).bdRate(curve, 0));
        assertThrows(IllegalStateException.class, () -> curve.quality(0, 100));
        var flat = new Curve(List.of(new Curve.Point(1, List.of(30.0)), new Curve.Point(2, List.of(29.0)),
                new Curve.Point(3, List.of(30.0))));
        assertThrows(IllegalStateException.class, () -> flat.bdRate(curve, 0));
    }
}

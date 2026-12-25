package com.github.auties00.smalt.capture.harness.live;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.function.IntUnaryOperator;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Holds the allowance for late screens to what another capture proves; it runs with the ordinary tests. */
@DisplayName("Allowance for a late screen")
class LateScreenTest {
    private static LateScreen of(int count, IntUnaryOperator age) {
        return LateScreen.of(IntStream.range(0, count).mapToObj(at -> new long[]{33L * at, age.applyAsInt(at)}).toList(), 33, 60, 66);
    }

    @Test
    @DisplayName("grows by what the other capture is late, and not at all where that keeps the limits")
    void proven() {
        assertEquals(new LateScreen(50, 0, 0), of(60, _ -> 110));
        assertEquals(LateScreen.NONE, of(60, _ -> 59));
        assertEquals(new LateScreen(60, 34, 0), of(60, at -> at % 2 == 0 ? 20 : 120));
        assertNull(of(5, _ -> 110));
    }

    @Test
    @DisplayName("never grows enough to hide a picture that waited half a second")
    void bounded() {
        assertEquals(new LateScreen(100, 0, 0), of(60, _ -> 990));
        assertEquals(new LateScreen(0, 100, 0), of(60, at -> at >= 56 ? 700 : 0));
    }
}

package com.github.auties00.smalt.capture.harness.live;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.function.IntUnaryOperator;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Holds what the live checks compare with another capture to what that one proves; it runs with the ordinary tests. */
@DisplayName("Allowances another capture proves")
class LateScreenTest {
    private static final long REFRESH = LateScreen.REFRESH_MILLIS;

    private static LateScreen of(int count, IntUnaryOperator age) {
        return LateScreen.of(IntStream.range(0, count).mapToObj(at -> new long[]{33L * at, age.applyAsInt(at), age.applyAsInt(at)}).toList(), 33, 60, 66);
    }

    @Test
    @DisplayName("grows by what the other capture is late, and not at all where that keeps the limits")
    void proven() {
        assertEquals(new LateScreen(50 + REFRESH, 0, 0), of(60, _ -> 110));
        assertEquals(LateScreen.NONE, of(60, _ -> 59));
        assertEquals(new LateScreen(60 + REFRESH, 34 + REFRESH, 0), of(60, at -> at % 2 == 0 ? 20 : 120));
        assertNull(of(5, _ -> 110));
    }

    @Test
    @DisplayName("a recording that ends with the second recorder's is whole, and one that ends before it is not")
    void end() {
        assertTrue(ContinuityLiveTest.toEnd(6 * 48_000, 48_000, 7 * 48_000));
        // a player that began late, as on Linux: both end at 5.1 seconds
        assertTrue(ContinuityLiveTest.toEnd(245_760, 48_000, 240_000));
        assertTrue(ContinuityLiveTest.toEnd(81_920, 16_000, 240_000));
        assertFalse(ContinuityLiveTest.toEnd(216_000, 48_000, 240_000));
        assertFalse(ContinuityLiveTest.toEnd(5 * 48_000, 48_000, 7 * 48_000));
        assertFalse(ContinuityLiveTest.toEnd(245_760, 48_000, -1));
    }

    @Test
    @DisplayName("never grows enough to hide a picture that waited half a second")
    void bounded() {
        assertEquals(new LateScreen(100, 0, 0), of(60, _ -> 990));
        assertEquals(new LateScreen(0, 100, 0), of(60, at -> at >= 56 ? 700 : 0));
        // the pictures of Windows Graphics Capture that a slow session gave a period too late were 990 old
        assertTrue(new LateScreen(100, 100, 100).oldest(60, 33, 500) < 990);
        assertEquals(60 + 33, LateScreen.NONE.oldest(60, 33, 500));
    }
}

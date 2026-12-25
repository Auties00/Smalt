package com.github.auties00.smalt.capture.harness.live;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Holds the allowance for late screens to what the pictures prove; it runs with the ordinary tests. */
@DisplayName("Allowance for a late screen")
class LateScreenTest {
    private static LateScreen of(int count, long least, long most) {
        return LateScreen.of(IntStream.range(0, count).mapToObj(_ -> new long[]{least, most}).toList());
    }

    @Test
    @DisplayName("grows by the proven delay only, and never by a slow picture-taker's own time")
    void proven() {
        assertEquals(new LateScreen(47, 0), of(60, 90, 120));
        assertEquals(LateScreen.NONE, of(60, 5, 400));
        assertEquals(LateScreen.NONE, of(60, -20, 15));
        assertEquals(LateScreen.NONE, of(5, 90, 120));
    }

    @Test
    @DisplayName("never grows enough to hide a picture that waited half a second")
    void bounded() {
        assertEquals(new LateScreen(100, 0), of(60, 990, 1_000));
        var moving = LateScreen.of(IntStream.range(0, 60).mapToObj(shot -> new long[]{shot % 2 * 90, shot % 2 * 90 + 10}).toList());
        assertEquals(37, moving.drift());
    }
}

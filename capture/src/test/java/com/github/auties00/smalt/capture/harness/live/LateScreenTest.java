package com.github.auties00.smalt.capture.harness.live;

import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.YuvPicture;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.function.IntUnaryOperator;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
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
    @DisplayName("a picture of two paintings next to each other is torn, and no other mixture")
    void torn() {
        int now = 0x3A5C10;
        assertArrayEquals(new long[]{now - 11, now}, ClockWindow.seam(painted(row -> row < 52 ? now : now - 11)));
        // one row at the seam with bits of both
        assertArrayEquals(new long[]{now - 11, now}, ClockWindow.seam(painted(row -> row < 52 ? now : row == 52 ? now & ~0x1F | now - 11 & 0x1F : now - 11)));
        assertNull(ClockWindow.seam(painted(_ -> now)), "whole");
        assertNull(ClockWindow.seam(painted(row -> row < 52 ? now - 11 : now)), "the earlier painting above");
        assertNull(ClockWindow.seam(painted(row -> row < 52 ? now : now - 65)), "not next to each other");
        assertNull(ClockWindow.seam(painted(row -> row < 30 || row > 60 ? now : now - 11)), "two seams");
        assertNull(ClockWindow.seam(painted(row -> row < 30 ? now : row < 60 ? now - 5 : now - 11)), "three paintings");
        assertNull(ClockWindow.seam(painted(row -> row < 52 ? now : row == 52 ? 0x555555 : now - 11)), "a row of something else");
        assertNull(ClockWindow.seam(painted(row -> row < 40 ? 0 : 0xFFFFFF)), "one color");
        var whole = ClockWindow.luma(painted(_ -> now));
        var torn = ClockWindow.luma(painted(row -> row < 52 ? now : row < 80 ? now - 11 : now));
        assertTrue(ClockWindow.sameBelow(torn, whole, ClockWindow.WIDTH), "only the painted time differs");
        for (var row : new int[]{80, 160, 239}) {
            var other = torn.clone();
            other[row * ClockWindow.WIDTH + 100] ^= 64;
            assertFalse(ClockWindow.sameBelow(other, whole, ClockWindow.WIDTH), "another pixel in row " + row);
        }
        assertFalse(ClockWindow.sameBelow(torn, Arrays.copyOf(whole, whole.length - ClockWindow.WIDTH), ClockWindow.WIDTH));
    }

    /** {@return the window's picture, each row painted at a time of its own} */
    private static YuvPicture painted(IntUnaryOperator time) {
        var picture = YuvPicture.allocate(ClockWindow.WIDTH, ClockWindow.HEIGHT, ChromaFormat.YUV420, false, ColorInfo.BT709_LIMITED);
        for (var row = 0; row < ClockWindow.HEIGHT; row++) {
            for (var x = 0; x < ClockWindow.WIDTH; x++) {
                var set = (time.applyAsInt(row) >> x * 24 / ClockWindow.WIDTH & 1) != 0;
                picture.y()[row * picture.yStride() + x] = (byte) (set != row >= ClockWindow.HEIGHT / 6 ? 235 : 16);
            }
        }
        return picture;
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

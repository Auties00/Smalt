package com.github.auties00.smalt.video;

import java.util.Objects;
import java.util.OptionalInt;

/**
 * Describes the black bars that letterbox or pillarbox the active picture of a frame, as the bar data of ATSC A/53
 * Part 4 (6.2.3.1) and SMPTE ST 2016-1 signals it.
 *
 * <p>Lines are counted from the top of the frame and pixels from its left edge, both from 0; a bar ends or starts at
 * the line or pixel given, which belongs to the bar. A letterboxed frame carries the top and bottom bars, a
 * pillarboxed one the left and right bars. A bar the data does not mention is absent.
 *
 * <p>Instances are immutable and thread-safe.
 *
 * @param topBarEnd the last line of the top bar ({@code line_number_end_of_top_bar}), from 0 to 16383, or empty
 * @param bottomBarStart the first line of the bottom bar ({@code line_number_start_of_bottom_bar}), from 0 to
 * 16383, or empty
 * @param leftBarEnd the last pixel of the left bar ({@code pixel_number_end_of_left_bar}), from 0 to 16383, or empty
 * @param rightBarStart the first pixel of the right bar ({@code pixel_number_start_of_right_bar}), from 0 to 16383,
 * or empty
 */
public record BarData(OptionalInt topBarEnd, OptionalInt bottomBarStart, OptionalInt leftBarEnd,
                      OptionalInt rightBarStart) {
    /**
     * The largest line or pixel number, the range of the 14-bit fields that carry them.
     */
    private static final int MAX_POSITION = (1 << 14) - 1;

    /**
     * Validates the bars.
     *
     * @throws IllegalArgumentException if a position is outside 0 to 16383 or no bar is given
     */
    public BarData {
        Objects.requireNonNull(topBarEnd, "topBarEnd");
        Objects.requireNonNull(bottomBarStart, "bottomBarStart");
        Objects.requireNonNull(leftBarEnd, "leftBarEnd");
        Objects.requireNonNull(rightBarStart, "rightBarStart");
        check(topBarEnd);
        check(bottomBarStart);
        check(leftBarEnd);
        check(rightBarStart);
        if (topBarEnd.isEmpty() && bottomBarStart.isEmpty() && leftBarEnd.isEmpty() && rightBarStart.isEmpty()) {
            throw new IllegalArgumentException("bar data without any bar");
        }
    }

    /**
     * Returns the bars of a letterboxed frame.
     *
     * @param topBarEnd the last line of the top bar
     * @param bottomBarStart the first line of the bottom bar
     * @return the bar data
     * @throws IllegalArgumentException if a line is outside 0 to 16383
     */
    public static BarData letterbox(int topBarEnd, int bottomBarStart) {
        return new BarData(OptionalInt.of(topBarEnd), OptionalInt.of(bottomBarStart), OptionalInt.empty(),
                OptionalInt.empty());
    }

    /**
     * Returns the bars of a pillarboxed frame.
     *
     * @param leftBarEnd the last pixel of the left bar
     * @param rightBarStart the first pixel of the right bar
     * @return the bar data
     * @throws IllegalArgumentException if a pixel is outside 0 to 16383
     */
    public static BarData pillarbox(int leftBarEnd, int rightBarStart) {
        return new BarData(OptionalInt.empty(), OptionalInt.empty(), OptionalInt.of(leftBarEnd),
                OptionalInt.of(rightBarStart));
    }

    /**
     * Checks the range of one position.
     *
     * @param position the position, or empty
     * @throws IllegalArgumentException if the position is outside 0 to 16383
     */
    private static void check(OptionalInt position) {
        if (position.isPresent() && (position.getAsInt() < 0 || position.getAsInt() > MAX_POSITION)) {
            throw new IllegalArgumentException("bar position outside 0 to " + MAX_POSITION + ": "
                    + position.getAsInt());
        }
    }
}

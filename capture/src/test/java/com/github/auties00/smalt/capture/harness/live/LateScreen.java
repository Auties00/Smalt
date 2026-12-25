package com.github.auties00.smalt.capture.harness.live;

import java.util.List;

/**
 * What the limits of the age of a picture grow by on a machine that shows paintings late, in milliseconds.
 *
 * @param age how much later than the usual two refreshes the machine is
 * @param drift how far that moves
 */
record LateScreen(long age, long drift) {
    /** A machine that is not late. */
    static final LateScreen NONE = new LateScreen(0, 0);

    /** The most a limit grows by: far below the half second between the pictures of the slow cases, which must not hide. */
    private static final long MOST_MILLIS = 100;

    /** What the limits have room for already: the ten between two paintings and two refreshes at 60 Hz. */
    private static final long ROOM_MILLIS = 10 + 2 * 1_000 / 60;

    /** The fewest pictures that prove something. */
    private static final int PICTURES = 10;

    /**
     * Takes only what is proven. The painting in a picture was still the newest on the screen when the call that took the
     * picture began, so the one painted ten milliseconds after it had not arrived by then; and it was there itself when
     * the call returned.
     *
     * @param shots for each picture the least and the most milliseconds between the painting in it and the beginning and the end of the call
     * @return what the limits grow by
     */
    static LateScreen of(List<long[]> shots) {
        if (shots.size() < PICTURES) {
            return NONE;
        }
        var least = shots.stream().map(shot -> shot[0]).toList();
        var most = shots.stream().map(shot -> shot[1]).toList();
        return new LateScreen(within(below(least, 0.5) - ROOM_MILLIS), within(below(least, 0.95) - below(most, 0.05) - ROOM_MILLIS));
    }

    /** Returns the value a share of a list stays below. */
    static long below(List<Long> values, double share) {
        return values.isEmpty() ? 0 : values.stream().sorted().skip((long) (share * (values.size() - 1))).findFirst().orElseThrow();
    }

    private static long within(long millis) {
        return Math.max(0, Math.min(MOST_MILLIS, millis));
    }
}

package com.github.auties00.smalt.capture.harness.live;

import java.util.List;
import java.util.stream.IntStream;

/**
 * What the limits of the age of a picture grow by on a machine that shows paintings late, in milliseconds, as another
 * program's capture of the same screen proves.
 *
 * @param age how much later than the usual two refreshes the pictures are
 * @param drift how far that moves
 * @param gap how much longer than its period that capture waited for a picture
 */
record LateScreen(long age, long drift, long gap) {
    /** A machine that is not late. */
    static final LateScreen NONE = new LateScreen(0, 0, 0);

    /** The most a limit grows by: far below the half second between the pictures of the slow cases, which must not hide. */
    private static final long MOST_MILLIS = 100;

    /** The fewest pictures that prove something. */
    static final int PICTURES = 8;

    /**
     * Compares the pictures of the other capture with the limits. They grow by no more than what it needs itself.
     *
     * @param pictures for each picture when it came and how old the time in it was then, in milliseconds
     * @param period the time between two pictures asked for
     * @param ageLimit the limit of the age
     * @param driftLimit the limit of its spread
     * @return what the limits grow by, or {@code null} for too few pictures
     */
    static LateScreen of(List<long[]> pictures, long period, long ageLimit, long driftLimit) {
        if (pictures.size() < PICTURES) {
            return null;
        }
        var ages = pictures.stream().map(picture -> picture[1]).toList();
        var gaps = IntStream.range(1, pictures.size()).mapToObj(at -> pictures.get(at)[0] - pictures.get(at - 1)[0]).toList();
        return new LateScreen(within(below(ages, 0.9) - ageLimit), within(below(ages, 0.95) - below(ages, 0.05) - driftLimit),
                within(below(gaps, 1) - period));
    }

    /** Returns the value a share of a list stays below. */
    static long below(List<Long> values, double share) {
        return values.isEmpty() ? 0 : values.stream().sorted().skip((long) (share * (values.size() - 1))).findFirst().orElseThrow();
    }

    private static long within(long millis) {
        return Math.max(0, Math.min(MOST_MILLIS, millis));
    }
}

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

    /**
     * How much two captures of one screen differ, a refresh: each gets a painting at the next one, and in four
     * runs Smalt's pictures were between 28 milliseconds younger and 17 older.
     */
    static final long REFRESH_MILLIS = 1_000 / 60;

    /** The fewest pictures that prove something. */
    static final int PICTURES = 8;

    /**
     * Compares the pictures of the other capture with the limits. They grow by what it needs itself, and by a refresh, and
     * not at all where it keeps them.
     *
     * @param pictures for each picture when it came, how old the time in it was then, and how old by its stamp, in
     * milliseconds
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
        var stamps = pictures.stream().map(picture -> picture[2]).toList();
        return new LateScreen(within(below(ages, 0.9) - ageLimit, REFRESH_MILLIS),
                within(below(stamps, 0.95) - below(stamps, 0.05) - driftLimit, REFRESH_MILLIS), within(below(gaps, 1) - period, 0));
    }

    /**
     * Returns the oldest a single picture may be. Where the screen comes later than a period, a session repeats the last
     * picture before the next, as its documentation says.
     *
     * @param ageLimit the limit of the age on a machine that is not late
     * @param starved the longest a thread waits on a machine fit to judge
     * @param period the time between two pictures
     */
    long oldest(long ageLimit, long starved, long period) {
        return ageLimit + age + starved + (gap > 0 ? period : 0);
    }

    /** Returns the value a share of a list stays below. */
    static long below(List<Long> values, double share) {
        return values.isEmpty() ? 0 : values.stream().sorted().skip((long) (share * (values.size() - 1))).findFirst().orElseThrow();
    }

    private static long within(long millis, long more) {
        return millis <= 0 ? 0 : Math.min(MOST_MILLIS, millis + more);
    }
}

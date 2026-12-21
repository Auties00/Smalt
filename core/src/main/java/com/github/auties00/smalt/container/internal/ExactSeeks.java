package com.github.auties00.smalt.container.internal;

import com.github.auties00.smalt.container.Demuxer;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * Tells whether a demuxer's seeks land on packets a read from the start returns too, with the timestamps that read
 * gives them (in MPEG-TS, HLS and DASH, whose audio timestamps follow their 90 kHz times, within the rounding of
 * those), or estimate where they land and the timestamps from there, as a demuxer of a large elementary stream that
 * jumps by the bit rate does. A reader restarts a decoder at a recorded packet, or by a target's timestamp, only
 * through seeks that land exactly; a seek to the start of a track lands exactly in every demuxer.
 *
 * <p>A demuxer whose class registered nothing is taken to land exactly, and one that wraps others registers a test
 * that asks theirs. A demuxer registers its test from the static initializer of its class, which has run once an
 * instance exists.
 */
public final class ExactSeeks {
    /**
     * The tests, by the class of the demuxer.
     */
    private static final Map<Class<?>, Predicate<Object>> TESTS = new ConcurrentHashMap<>();

    /**
     * Prevents instantiation.
     */
    private ExactSeeks() {
        throw new AssertionError();
    }

    /**
     * Registers the test of one kind of demuxer.
     *
     * @param type the demuxer class
     * @param test whether a demuxer of the class lands its seeks exactly
     */
    public static void register(Class<?> type, Predicate<Object> test) {
        TESTS.put(type, test);
    }

    /**
     * Returns whether a demuxer's seeks land on the packets, and the timestamps, a read from the start returns.
     *
     * @param demuxer the demuxer reading the track
     * @return {@code true} unless the demuxer's class registered a test that fails
     */
    public static boolean exact(Demuxer demuxer) {
        var test = TESTS.get(demuxer.getClass());
        return test == null || test.test(demuxer);
    }
}

package com.github.auties00.smalt.internal.codec;

import com.github.auties00.smalt.audio.AudioDecoder;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * Tells whether a decoder that a seek creates afresh and feeds the packets just before a point of the stream would
 * continue from that point exactly as a decoder that decoded the stream from its start, for the codecs whose state
 * can reach back further than any pre-roll: a noise generator that runs from the start of the stream, spectral band
 * replication decided on the first packet. The public decoder contract is unchanged, and no public API offers this.
 *
 * <p>A decoder whose class registered nothing is never taken to be reproduced: only the codecs that know their
 * state register. A codec registers its test from the static initializer of its class, which has run once an
 * instance exists.
 */
public final class DecoderRestarts {
    /**
     * The tests of a restart that reproduces the state exactly, by the class of the decoder.
     */
    private static final Map<Class<?>, Predicate<Object>> TESTS = new ConcurrentHashMap<>();

    /**
     * The tests of a restart whose output converges within the pre-roll but for the documented noise of noise
     * substitution, by the class of the decoder.
     */
    private static final Map<Class<?>, Predicate<Object>> CONVERGING = new ConcurrentHashMap<>();

    /**
     * Prevents instantiation.
     */
    private DecoderRestarts() {
        throw new AssertionError();
    }

    /**
     * Registers the test of one kind of decoder.
     *
     * @param type the decoder class
     * @param test whether a decoder of the class, in its current state, is one a restart reproduces
     */
    public static void register(Class<?> type, Predicate<Object> test) {
        register(type, test, test);
    }

    /**
     * Registers the tests of one kind of decoder whose restarts differ only by the noise a generator that runs from
     * the start of the stream draws, such as the noise substitution of AAC.
     *
     * @param type the decoder class
     * @param test whether a decoder of the class, in its current state, is one a restart reproduces
     * @param converging whether a restart of a decoder of the class, in its current state, gives the same output after
     * the pre-roll but for the substituted noise
     */
    public static void register(Class<?> type, Predicate<Object> test, Predicate<Object> converging) {
        TESTS.put(type, test);
        CONVERGING.put(type, converging);
    }

    /**
     * Returns whether a decoder in its current state is one that a decoder created afresh reaches by decoding the
     * packets just before the current one.
     *
     * @param decoder the decoder to test, of any class
     * @return {@code true} when the decoder's class registered a test that holds
     */
    public static boolean reproducible(AudioDecoder decoder) {
        var test = TESTS.get(decoder.getClass());
        return test != null && test.test(decoder);
    }

    /**
     * Returns whether a decoder in its current state is one whose restart a pre-roll before the target converges to,
     * but for the noise a generator that runs from the start of the stream draws. A decoder whose class registered
     * nothing is taken to converge, as the codecs without such state do.
     *
     * @param decoder the decoder to test, of any class
     * @return {@code false} when the decoder's class registered a test that fails
     */
    public static boolean converges(AudioDecoder decoder) {
        var test = CONVERGING.get(decoder.getClass());
        return test == null || test.test(decoder);
    }
}

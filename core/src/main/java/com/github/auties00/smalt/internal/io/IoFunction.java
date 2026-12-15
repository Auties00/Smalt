package com.github.auties00.smalt.internal.io;

import java.io.IOException;

/**
 * Maps a value to a result computed from a byte source or sink, failing as a source or sink does or with the
 * checked exception {@code X}.
 *
 * @param <T> the argument type
 * @param <R> the result type
 * @param <X> the checked exception, other than those of the source or sink, the computation may throw, or
 * {@link RuntimeException} for none
 */
@FunctionalInterface
public interface IoFunction<T, R, X extends Exception> {
    /**
     * Computes the result.
     *
     * @param value the argument
     * @return the result
     * @throws IOException if reading the source or writing the sink fails
     * @throws X if the computation fails otherwise
     * @throws InterruptedException if the thread is interrupted while it waits for the source or sink, or while the
     * computation runs
     */
    R apply(T value) throws IOException, X, InterruptedException;
}

package com.github.auties00.smalt.internal.io;

import java.io.IOException;

/**
 * Maps a value to a result computed from a byte source or sink, failing as a source or sink does.
 *
 * @param <T> the argument type
 * @param <R> the result type
 */
@FunctionalInterface
public interface IoFunction<T, R> {
    /**
     * Computes the result.
     *
     * @param value the argument
     * @return the result
     * @throws IOException if reading the source or writing the sink fails
     * @throws InterruptedException if the thread is interrupted while it waits for the source or sink
     */
    R apply(T value) throws IOException, InterruptedException;
}

package com.github.auties00.smalt.internal.io;

import java.io.IOException;

/**
 * Supplies a result computed from a byte source or sink, failing as a source or sink does.
 *
 * @param <T> the result type
 */
@FunctionalInterface
public interface IoSupplier<T> {
    /**
     * Computes the result.
     *
     * @return the result
     * @throws IOException if reading the source or writing the sink fails
     * @throws InterruptedException if the thread is interrupted while it waits for the source or sink
     */
    T get() throws IOException, InterruptedException;
}

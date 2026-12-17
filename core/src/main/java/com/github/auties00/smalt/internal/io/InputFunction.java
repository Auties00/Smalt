package com.github.auties00.smalt.internal.io;

import com.github.auties00.smalt.exception.MediaException;

/**
 * Maps a value to a result computed from an {@link Input}, failing as the input does or with a
 * {@link MediaException}, and stopping when its thread is interrupted.
 *
 * <p>A generic caller names the input's exceptions explicitly, as for {@link InputSupplier}.
 *
 * @param <T> the argument type
 * @param <R> the result type
 * @param <X> the exception of a failed read, or {@link RuntimeException} for none
 * @param <Y> the exception of an interrupted wait, or {@link RuntimeException} for none
 */
@FunctionalInterface
public interface InputFunction<T, R, X extends Exception, Y extends Exception> {
    /**
     * Computes the result.
     *
     * @param value the argument
     * @return the result
     * @throws X if reading the input fails
     * @throws MediaException if the content is invalid, unsupported or over a limit
     * @throws Y if the thread is interrupted while it waits for the input
     * @throws InterruptedException if the thread is interrupted while the result is computed
     */
    R apply(T value) throws X, MediaException, Y, InterruptedException;
}

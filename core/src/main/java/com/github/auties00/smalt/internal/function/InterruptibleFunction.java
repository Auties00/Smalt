package com.github.auties00.smalt.internal.function;

/**
 * Maps a value to a result computed by work that stops when its thread is interrupted, failing with the checked
 * exception {@code X} or with {@link InterruptedException}.
 *
 * @param <T> the argument type
 * @param <R> the result type
 * @param <X> the checked exception the computation may throw besides {@link InterruptedException}, or
 * {@link RuntimeException} for none
 */
@FunctionalInterface
public interface InterruptibleFunction<T, R, X extends Exception> {
    /**
     * Computes the result.
     *
     * @param value the argument
     * @return the result
     * @throws X if the computation fails
     * @throws InterruptedException if the thread is interrupted while the result is computed
     */
    R apply(T value) throws X, InterruptedException;
}

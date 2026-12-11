package com.github.auties00.smalt.internal.function;

/**
 * Maps a value to a result, failing with the checked exception {@code X}.
 *
 * @param <T> the argument type
 * @param <R> the result type
 * @param <X> the checked exception the computation may throw, or {@link RuntimeException} for none
 */
@FunctionalInterface
public interface CheckedFunction<T, R, X extends Exception> {
    /**
     * Computes the result.
     *
     * @param value the argument
     * @return the result
     * @throws X if the computation fails
     */
    R apply(T value) throws X;
}

package com.github.auties00.smalt.internal.function;

/**
 * Receives a value, failing with the checked exception {@code X}.
 *
 * @param <T> the argument type
 * @param <X> the checked exception the computation may throw, or {@link RuntimeException} for none
 */
@FunctionalInterface
public interface CheckedConsumer<T, X extends Exception> {
    /**
     * Receives a value.
     *
     * @param value the argument
     * @throws X if the computation fails
     */
    void accept(T value) throws X;
}

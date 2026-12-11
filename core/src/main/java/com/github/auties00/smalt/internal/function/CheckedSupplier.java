package com.github.auties00.smalt.internal.function;

/**
 * Supplies a result, failing with the checked exception {@code X}.
 *
 * @param <T> the result type
 * @param <X> the checked exception the computation may throw, or {@link RuntimeException} for none
 */
@FunctionalInterface
public interface CheckedSupplier<T, X extends Exception> {
    /**
     * Computes the result.
     *
     * @return the result
     * @throws X if the computation fails
     */
    T get() throws X;
}

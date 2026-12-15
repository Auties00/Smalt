package com.github.auties00.smalt.internal.function;

/**
 * Supplies a result computed by work that stops when its thread is interrupted, failing with the checked exception
 * {@code X} or with {@link InterruptedException}.
 *
 * @param <T> the result type
 * @param <X> the checked exception the computation may throw besides {@link InterruptedException}, or
 * {@link RuntimeException} for none
 */
@FunctionalInterface
public interface InterruptibleSupplier<T, X extends Exception> {
    /**
     * Computes the result.
     *
     * @return the result
     * @throws X if the computation fails
     * @throws InterruptedException if the thread is interrupted while the result is computed
     */
    T get() throws X, InterruptedException;
}

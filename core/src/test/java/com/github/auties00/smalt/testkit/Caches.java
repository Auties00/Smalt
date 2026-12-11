package com.github.auties00.smalt.testkit;

import java.util.Map;

/**
 * Fills the caches of test helpers whose values are computed by code that may throw a checked exception, which
 * {@link Map#computeIfAbsent} cannot run.
 */
public final class Caches {
    private Caches() {
        throw new AssertionError();
    }

    /**
     * Computes a value.
     *
     * @param <K> the key type
     * @param <V> the value type
     * @param <X> the exception the computation may throw
     */
    @FunctionalInterface
    public interface Loader<K, V, X extends Exception> {
        /**
         * Computes the value of a key.
         *
         * @param key the key
         * @return the value, not {@code null}
         * @throws X if the computation fails
         */
        V load(K key) throws X;
    }

    /**
     * Returns the value cached for a key, computing and caching it on first use; the cache is locked while the
     * value is computed, so a value is computed once. A failed computation caches nothing.
     *
     * @param <K> the key type
     * @param <V> the value type
     * @param <X> the exception the computation may throw
     * @param cache the cache, used only through this method
     * @param key the key
     * @param loader computes the value of a key that is not cached
     * @return the value
     * @throws X if the computation fails
     */
    public static <K, V, X extends Exception> V get(Map<K, V> cache, K key, Loader<? super K, ? extends V, X> loader)
            throws X {
        synchronized (cache) {
            var value = cache.get(key);
            if (value == null) {
                value = loader.load(key);
                cache.put(key, value);
            }
            return value;
        }
    }
}

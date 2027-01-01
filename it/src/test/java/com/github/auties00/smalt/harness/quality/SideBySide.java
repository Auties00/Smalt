package com.github.auties00.smalt.harness.quality;

import com.github.auties00.smalt.testkit.Throwing;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Runs the encodes and measurements of one case on a few threads; each keeps to its own files. */
final class SideBySide {
    private static final int THREADS = 4;

    private SideBySide() {
        throw new AssertionError();
    }

    /**
     * Applies a function to every input.
     *
     * @param inputs the inputs
     * @param function the function
     * @return the results, in the order of the inputs
     * @throws Exception the first failure in that order
     */
    static <T, R> List<R> map(List<T> inputs, Throwing.Function<T, R> function) throws Exception {
        try (var threads = Executors.newFixedThreadPool(THREADS)) {
            var results = new ArrayList<Future<R>>();
            for (var input : inputs) {
                results.add(threads.submit(() -> function.apply(input)));
            }
            var values = new ArrayList<R>();
            for (var result : results) {
                values.add(result.get());
            }
            return values;
        } catch (ExecutionException exception) {
            switch (exception.getCause()) {
                // a skipped test among them, which the case has to see as itself
                case RuntimeException cause -> throw cause;
                case Error cause -> throw cause;
                case Exception cause -> throw cause;
                default -> throw exception;
            }
        }
    }
}

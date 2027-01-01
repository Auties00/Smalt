package com.github.auties00.smalt.harness.structured;

import java.util.function.Predicate;

/** Cuts a description down to the choices it takes to fail. */
final class Shrinker {
    /**
     * The end of shrinking.
     *
     * @param description the plainest description found
     * @param failure how it fails
     * @param runs how many descriptions were run
     * @param ended whether no plainer one is left to try, rather than the time being over
     */
    record Shrunken(Description description, Trial.Failure failure, int runs, boolean ended) {
    }

    private Shrinker() {
        throw new AssertionError();
    }

    /**
     * Returns the plainest description that still fails in the same way.
     *
     * @param description a description that fails
     * @param same tells whether a failure is the one that is shrunken
     * @param seconds how long to go on
     * @return the plainest one found
     */
    static Shrunken shrink(Description description, Predicate<Trial.Failure> same, long seconds) throws Exception {
        var end = System.nanoTime() + seconds * 1_000_000_000L;
        // without the outside tools where the failure does not need them, which is many times faster
        var asks = failure(description, same, false) == null;
        var plainest = description;
        var failure = failure(description, same, asks);
        if (failure == null) {
            throw new IllegalArgumentException("the description does not fail in that way:\n" + description);
        }
        var runs = 0;
        for (var moved = true; moved; ) {
            moved = false;
            for (var plainer : plainest.plainer()) {
                if (System.nanoTime() > end) {
                    return new Shrunken(plainest, failure, runs, false);
                }
                runs++;
                var found = failure(plainer, same, asks);
                if (found != null) {
                    plainest = plainer;
                    failure = found;
                    moved = true;
                    break;
                }
            }
        }
        return new Shrunken(plainest, failure, runs, true);
    }

    private static Trial.Failure failure(Description description, Predicate<Trial.Failure> same, boolean asks)
            throws Exception {
        return Structured.run(description, asks).failures().stream().filter(failure -> same.test(failure))
                .findFirst().orElse(null);
    }
}

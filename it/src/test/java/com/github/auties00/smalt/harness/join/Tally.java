package com.github.auties00.smalt.harness.join;

import com.github.auties00.smalt.testkit.harness.CaseRun;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** Counts how often each rule holds over the faults of a case, and states each once with a few examples. */
final class Tally {
    private static final int EXAMPLES = 3;

    private static final class Count {
        int asked;
        int broken;
        final List<String> examples = new ArrayList<>();
    }

    private final Map<String, Count> counts = new LinkedHashMap<>();

    private final Map<String, double[]> sums = new LinkedHashMap<>();

    void expect(String rule, boolean holds, Supplier<String> message) {
        var count = counts.computeIfAbsent(rule, ignored -> new Count());
        count.asked++;
        if (!holds) {
            count.broken++;
            if (count.examples.size() < EXAMPLES) {
                count.examples.add(message.get());
            }
        }
    }

    /**
     * Returns the error so far of the places a fault was tried at, what is allowed for them together, how many they are,
     * and what is allowed for the first beside others.
     */
    double[] sums(String fault) {
        return sums.computeIfAbsent(fault, ignored -> new double[4]);
    }

    void state(CaseRun run) {
        sums.forEach((fault, sum) -> expect("recovered.close.all", sum[0] <= sum[1], () -> ("%s: an RMS error of %.2e "
                + "over all places, %.2e allowed").formatted(fault, Math.sqrt(sum[0]), Math.sqrt(sum[1]))));
        counts.forEach((rule, count) -> {
            run.measure(rule + ".asked", count.asked);
            run.expect(rule, count.broken == 0, count.broken + " of " + count.asked + ": "
                    + String.join("; ", count.examples));
        });
    }
}

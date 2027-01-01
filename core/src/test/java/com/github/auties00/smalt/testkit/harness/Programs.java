package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.Throwing;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.Function;

/**
 * Random sequences of operations on one object, each compared with the same operation on a fresh one. The programs come
 * from fixed seeds; {@code smalt.harness.seed} moves them, so that a long run tries new ones. A program that fails is
 * cut down to the operations it takes to fail.
 */
public final class Programs {
    private static final long SEED = 20_261_224;

    private Programs() {
        throw new AssertionError();
    }

    /**
     * States the rule that every program behaves as fresh objects do.
     *
     * @param run the run
     * @param rule the name of the rule
     * @param count the number of programs
     * @param length the operations of a program
     * @param next draws an operation; its {@code toString} goes into the message
     * @param wrong runs a program from its first operation, and returns what differs from fresh objects or {@code null}
     * @param <T> the type of the operations
     */
    public static <T> void check(CaseRun run, String rule, int count, int length, Function<Random, T> next,
                                 Throwing.Function<List<T>, String> wrong) throws Exception {
        var configured = Skip.setting("smalt.harness.seed", "SMALT_HARNESS_SEED");
        check(run, rule, configured.isBlank() ? SEED : Long.parseLong(configured), count, length, next, wrong);
    }

    /**
     * States the rule of {@link #check(CaseRun, String, int, int, Function, Throwing.Function)} for programs of given
     * seeds.
     *
     * @param run the run
     * @param rule the name of the rule
     * @param first the seed of the first program; each other one has the next
     * @param count the number of programs
     * @param length the operations of a program
     * @param next draws an operation
     * @param wrong runs a program and returns what is wrong or {@code null}
     * @param <T> the type of the operations
     */
    public static <T> void check(CaseRun run, String rule, long first, int count, int length,
                                 Function<Random, T> next, Throwing.Function<List<T>, String> wrong)
            throws Exception {
        run.measure("seed", first);
        run.measure("programs", count);
        for (var index = 0; index < count; index++) {
            var random = new Random(first + index);
            var program = new ArrayList<T>();
            for (var step = 0; step < length; step++) {
                program.add(next.apply(random));
            }
            var failure = wrong.apply(program);
            if (failure == null) {
                run.expect(rule, true, "");
                continue;
            }
            var shortest = shrink(program, wrong);
            run.expect(rule, false, "seed " + (first + index) + ": " + shortest + ": " + wrong.apply(shortest)
                    + " (the whole program: " + failure + ")");
        }
    }

    /** Leaves out every operation without which the program still fails. */
    static <T> List<T> shrink(List<T> program, Throwing.Function<List<T>, String> wrong) throws Exception {
        var shortest = new ArrayList<>(program);
        for (var size = shortest.size() / 2; size >= 1; size /= 2) {
            for (var start = 0; start < shortest.size(); ) {
                var shorter = new ArrayList<>(shortest);
                shorter.subList(start, Math.min(shorter.size(), start + size)).clear();
                if (!shorter.isEmpty() && wrong.apply(shorter) != null) {
                    shortest = shorter;
                } else {
                    start += size;
                }
            }
        }
        return shortest;
    }
}

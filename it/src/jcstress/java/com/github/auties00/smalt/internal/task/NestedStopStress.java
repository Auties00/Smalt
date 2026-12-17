package com.github.auties00.smalt.internal.task;

import org.openjdk.jcstress.annotations.Actor;
import org.openjdk.jcstress.annotations.Expect;
import org.openjdk.jcstress.annotations.JCStressTest;
import org.openjdk.jcstress.annotations.Outcome;
import org.openjdk.jcstress.annotations.State;
import org.openjdk.jcstress.infra.results.ZZ_Result;

/**
 * An interrupt that arrives at any moment while the caller starts, waits for or helps with a computation that posts more
 * bands than there are threads: every band stops at its next unit, those a helper posted and the caller runs while it
 * waits included, the call throws, and the interrupt status is clear. The bands end at nothing but the stop, so an
 * interrupt that a thread overlooks shows as a test that never ends. Runs with {@code smalt.threads=4}.
 */
@JCStressTest
@Outcome(id = "true, false", expect = Expect.ACCEPTABLE, desc = "the call threw, and the status is clear")
@Outcome(expect = Expect.FORBIDDEN, desc = "the call completed, or the interrupt stayed set or was lost")
@State
public class NestedStopStress {
    private volatile Thread caller;

    @Actor
    public void call(ZZ_Result result) {
        caller = Thread.currentThread();
        try {
            ParallelBands.<RuntimeException>startInterruptibly(() ->
                    ParallelBands.<RuntimeException>runInterruptibly(8, _ -> {
                        while (true) {
                            ParallelBands.checkStop();
                            Thread.onSpinWait();
                        }
                    })).join();
        } catch (InterruptedException stopped) {
            result.r1 = true;
        }
        result.r2 = Thread.interrupted();
    }

    @Actor
    public void interrupt() {
        Thread target;
        while ((target = caller) == null) {
            Thread.onSpinWait();
        }
        target.interrupt();
    }
}

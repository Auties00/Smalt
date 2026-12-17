package com.github.auties00.smalt.testkit.io;

import com.github.auties00.smalt.internal.task.Uninterruptible;
import com.github.auties00.smalt.testkit.Throwing;
import org.opentest4j.AssertionFailedError;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

/**
 * Interrupts the calling thread from another thread at random moments of its calls, and holds each call to the part of
 * the interrupt contract that only a real interrupt shows: the call answers within {@link #BOUND_NANOS}, with
 * {@link InterruptedException} and the interrupt status clear, or completes with the status set when the interrupt
 * came after its last check; the interrupt is never lost, and no worker thread still runs its work afterwards.
 *
 * <p>A caller makes the calls of a run twice through {@link #call}: once while {@link #measure()} is in force, which
 * times each of them, and again after {@link #interrupt()}, which interrupts each call that took long enough at random
 * moments within the shortest time it took so far. A test of exact units of work uses
 * {@link com.github.auties00.smalt.internal.task.ParallelBands#interruptAt(int)} instead.
 */
public final class TimedInterrupts {
    /**
     * The longest a call may take to answer an interrupt: far above a unit of work, since a machine that runs other
     * builds may not schedule the calling thread at once, and far below a computation that does not check.
     */
    public static final long BOUND_NANOS = TimeUnit.SECONDS.toNanos(10);

    /**
     * The shortest call worth an interrupt: a shorter one is over before another thread can reach it.
     */
    private static final long SHORTEST_NANOS = TimeUnit.MICROSECONDS.toNanos(30);

    /**
     * The time before an interrupt that its thread spins instead of sleeping, since a sleep may last a millisecond
     * longer than asked.
     */
    private static final long SPIN_NANOS = TimeUnit.MILLISECONDS.toNanos(2);

    /**
     * The shortest time a call repeated by {@link #answer} lasts: long enough for the thread that interrupts it to be
     * scheduled, however fast the machine computes.
     */
    private static final long REPEATED_NANOS = TimeUnit.MILLISECONDS.toNanos(20);

    /**
     * The most runs {@link #answer} interrupts.
     */
    private static final int REPEATED_RUNS = 60;

    /**
     * The package of the pool, whose frames an idle worker thread shows.
     */
    private static final String POOL = "com.github.auties00.smalt.internal.task.";

    private final String name;
    private final Random random;
    private final int most;
    private final boolean outlives;
    private long[] durations;
    private int calls;
    private boolean interrupting;
    private int answered;
    private int kept;
    private long worst;

    /**
     * Constructs the interrupts of one run.
     *
     * @param name what the failures name
     * @param seed the seed of the moments
     * @param most the most interrupts sent, once one was answered
     * @param outlives whether the computations of earlier calls may go on after an interrupted one, as the pictures a
     * video decoder of several threads keeps in flight do
     */
    public TimedInterrupts(String name, long seed, int most, boolean outlives) {
        this.name = name;
        this.random = new Random(seed);
        this.most = most;
        this.outlives = outlives;
        this.durations = new long[64];
    }

    /**
     * Starts a run whose calls are only timed.
     *
     * @return this object
     */
    public TimedInterrupts measure() {
        calls = 0;
        interrupting = false;
        Arrays.fill(durations, Long.MAX_VALUE);
        return this;
    }

    /**
     * Starts a run whose calls are interrupted.
     *
     * @return this object
     */
    public TimedInterrupts interrupt() {
        calls = 0;
        interrupting = true;
        return this;
    }

    /**
     * Returns how many calls threw {@link InterruptedException}.
     *
     * @return the count
     */
    public int answered() {
        return answered;
    }

    /**
     * Returns how many calls completed with the interrupt status set.
     *
     * @return the count
     */
    public int kept() {
        return kept;
    }

    /**
     * {@return the number of interrupts answered and kept, and the longest time between an interrupt and the end of the
     * call it reached}
     */
    @Override
    public String toString() {
        return answered + " answered and " + kept + " kept, all within " + worst / 1000 + " us";
    }

    /**
     * Appends this object's line to the file the system property {@code smalt.interrupts.report} names, if it is set:
     * how the worst times to an answer of each codec are measured.
     *
     * @throws IOException if the file cannot be written
     */
    public void report() throws IOException {
        var file = System.getProperty("smalt.interrupts.report");
        if (file != null) {
            Files.writeString(Path.of(file), name + ": " + this + "\n", StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        }
    }

    /**
     * Makes the next call of the run: times it, or interrupts it up to three times, calling it again after each
     * {@link InterruptedException}.
     *
     * @param call the call
     * @param <T> the result
     * @return the result of the call that completed
     * @throws Exception if the call fails
     */
    public <T> T call(Throwing.Supplier<T> call) throws Exception {
        var index = calls++;
        if (!interrupting) {
            if (index == durations.length) {
                durations = Arrays.copyOf(durations, 2 * index);
                Arrays.fill(durations, index, 2 * index, Long.MAX_VALUE);
            }
            return timed(index, call);
        }
        // a run interrupted before may make more calls than the one measured
        var duration = index < durations.length && durations[index] != Long.MAX_VALUE ? durations[index] : 0;
        for (var attempt = 0; attempt < 3 && duration >= SHORTEST_NANOS && mayInterrupt(); attempt++) {
            // a quarter of them near the end of the call, where its last check may already be past
            var delay = random.nextInt(4) == 0 ? duration - random.nextLong(duration / 4) : random.nextLong(duration);
            var start = System.nanoTime();
            var answer = interrupted(call, delay);
            if (answer.completed) {
                durations[index] = Math.min(duration, System.nanoTime() - start);
                return answer.result;
            }
        }
        return timed(index, call);
    }

    private boolean mayInterrupt() {
        return answered == 0 || answered + kept < most;
    }

    /**
     * Makes sure that a call that keeps no state between two uses answered an interrupt: when every one so far came
     * before or after it, as they do when a small input is done within microseconds, makes the call over and over for
     * {@link #REPEATED_NANOS} as one call, and interrupts that until it answers.
     *
     * @param expected the result of the call
     * @param call the call
     * @param <T> the result
     * @throws Exception if the call fails
     */
    public <T> void answer(T expected, Throwing.Supplier<T> call) throws Exception {
        if (answered > 0) {
            return;
        }
        Throwing.Supplier<T> repeated = () -> {
            var start = System.nanoTime();
            T result;
            do {
                result = call.get();
            } while (expected.equals(result) && System.nanoTime() - start < REPEATED_NANOS);
            return result;
        };
        var result = measure().call(repeated);
        for (var run = 0; run < REPEATED_RUNS && answered == 0 && expected.equals(result); run++) {
            result = interrupt().call(repeated);
        }
        if (!expected.equals(result)) {
            throw new AssertionFailedError(name + ": another result after an interrupt", expected, result);
        }
        if (answered == 0) {
            throw new AssertionFailedError(name + " never answered: " + this);
        }
    }

    /**
     * Makes a call and keeps the shortest time it took in any run.
     */
    private <T> T timed(int index, Throwing.Supplier<T> call) throws Exception {
        var start = System.nanoTime();
        var result = call.get();
        if (index < durations.length) {
            durations[index] = Math.min(durations[index], System.nanoTime() - start);
        }
        return result;
    }

    private record Answer<T>(T result, boolean completed) {
    }

    /**
     * Makes a call that another thread interrupts {@code delay} nanoseconds after its start, unless it is over by then.
     */
    private <T> Answer<T> interrupted(Throwing.Supplier<T> call, long delay) throws Exception {
        var caller = Thread.currentThread();
        var lock = new Object();
        var over = new boolean[1];
        var sent = new long[1];
        var due = new AtomicReference<Long>();
        var ready = new CountDownLatch(1);
        var interrupter = Thread.ofPlatform().daemon().name("interrupter").start(() -> {
            ready.countDown();
            // spins, since a short call may be over before a parked thread runs again
            Long moment;
            while ((moment = due.get()) == null) {
                Thread.onSpinWait();
            }
            for (long left; (left = moment - System.nanoTime()) > 0; ) {
                if (left > SPIN_NANOS) {
                    LockSupport.parkNanos(left - SPIN_NANOS);
                } else {
                    Thread.onSpinWait();
                }
            }
            synchronized (lock) {
                if (!over[0]) {
                    sent[0] = System.nanoTime();
                    caller.interrupt();
                }
            }
        });
        Uninterruptible.await(ready);
        due.set(System.nanoTime() + delay);
        T result = null;
        var completed = false;
        long end;
        boolean status;
        try {
            try {
                result = call.get();
                completed = true;
            } catch (InterruptedException _) {
                // the call answered the interrupt
            }
            end = System.nanoTime();
        } finally {
            synchronized (lock) {
                over[0] = true;
                status = Thread.interrupted();
            }
        }
        if (!completed && !outlives) {
            assertIdle(name);
        }
        interrupter.join();
        if (sent[0] == 0) {
            if (!completed) {
                throw new AssertionFailedError(name + ": InterruptedException without an interrupt");
            }
            return new Answer<>(result, true);
        }
        if (completed != status) {
            throw new AssertionFailedError(name + (completed ? ": the call completed and lost the interrupt"
                    : ": the interrupt status is set after the throw"));
        }
        var waited = Math.max(0, end - sent[0]);
        worst = Math.max(worst, waited);
        if (waited > BOUND_NANOS) {
            throw new AssertionFailedError(name + ": answered an interrupt after " + waited / 1_000_000 + " ms");
        }
        if (completed) {
            kept++;
        } else {
            answered++;
        }
        return new Answer<>(result, completed);
    }

    /**
     * Fails if a worker thread of the pool runs a computation.
     *
     * @param name what the failure names
     */
    public static void assertIdle(String name) {
        for (var entry : Thread.getAllStackTraces().entrySet()) {
            if (!entry.getKey().getName().startsWith("smalt-worker-")) {
                continue;
            }
            for (var frame : entry.getValue()) {
                if (frame.getClassName().startsWith("com.github.auties00.smalt.")
                        && !frame.getClassName().startsWith(POOL)) {
                    throw new AssertionFailedError(name + ": " + entry.getKey().getName() + " still runs " + frame);
                }
            }
        }
    }
}

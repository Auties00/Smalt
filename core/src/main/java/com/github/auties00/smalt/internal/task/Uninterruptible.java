package com.github.auties00.smalt.internal.task;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.LockSupport;

/**
 * Parks threads that wait for the module's own worker threads inside a bounded computation, such as a
 * wavefront waiting for the row above.
 *
 * <p>Such a wait is not a blocking method: an interrupt neither ends it nor turns into an exception. A
 * wait parks with {@link #park(Object)} or {@link #parkNanos(Object, long)}, which clear the interrupt status
 * so that the next park waits again instead of returning at once, and ORs their results; once the wait is
 * over it calls {@link #restore(boolean)}, so the computation returns normally with the interrupt status of
 * the thread set, as {@link Condition#awaitUninterruptibly()} specifies, and the
 * caller's next blocking call sees the interrupt.
 *
 * <p>The same holds for a wait for a thread the module started to end, or for one to signal a latch, where the
 * wait is part of releasing a resource or of a computation that cannot report an interrupt: {@link #join(Thread)},
 * {@link #join(Thread, Duration)}, {@link #await(CountDownLatch)} and {@link #await(CountDownLatch, Duration)}; a
 * timed wait on a condition that polls for a stop reports an interrupt with {@link #awaitNanos(Condition, long)}.
 * This class is the one place where such a wait sets the interrupt status again, where a computation that cannot
 * be interrupted on its path runs ({@link #call}, {@link #run}, {@link #runAll}), and where a call that owes what an
 * interrupt stops catches it ({@link #attempt}, {@link #attemptAll}, {@link #interruptedDuring}, {@link #interruption},
 * {@link #complete}).
 */
public final class Uninterruptible {
    /**
     * Prevents instantiation.
     */
    private Uninterruptible() {
        throw new AssertionError();
    }

    /**
     * Parks the calling thread until it is unparked, or spuriously, then clears its interrupt status.
     *
     * @param blocker the object the thread parks on
     * @return whether the thread was interrupted
     */
    public static boolean park(Object blocker) {
        LockSupport.park(blocker);
        return Thread.interrupted();
    }

    /**
     * Parks the calling thread until it is unparked, the time elapses, or spuriously, then clears its
     * interrupt status.
     *
     * @param blocker the object the thread parks on
     * @param nanos the longest wait in nanoseconds
     * @return whether the thread was interrupted
     */
    public static boolean parkNanos(Object blocker, long nanos) {
        LockSupport.parkNanos(blocker, nanos);
        return Thread.interrupted();
    }

    /**
     * Waits for a thread to end; an interrupt does not end the wait and is kept in the interrupt status.
     *
     * @param thread the thread to wait for
     */
    public static void join(Thread thread) {
        var interrupted = false;
        while (interruptedDuring(thread::join)) {
            interrupted = true;
        }
        restore(interrupted);
    }

    /**
     * Waits for a thread to end, for at most a time; an interrupt does not end the wait and is kept in the interrupt
     * status.
     *
     * @param thread the thread to wait for
     * @param timeout the longest wait
     * @return whether the thread ended
     */
    public static boolean join(Thread thread, Duration timeout) {
        var interrupted = false;
        var deadline = System.nanoTime() + timeout.toNanos();
        while (thread.isAlive()) {
            var remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                break;
            }
            interrupted |= interruptedDuring(() -> thread.join(Duration.ofNanos(remaining)));
        }
        restore(interrupted);
        return !thread.isAlive();
    }

    /**
     * Waits until a latch reaches zero; an interrupt does not end the wait and is kept in the interrupt status.
     *
     * @param latch the latch to wait for
     */
    public static void await(CountDownLatch latch) {
        var interrupted = false;
        while (interruptedDuring(latch::await)) {
            interrupted = true;
        }
        restore(interrupted);
    }

    /**
     * Waits until a latch reaches zero, for at most a time; an interrupt does not end the wait and is kept in the
     * interrupt status.
     *
     * @param latch the latch to wait for
     * @param timeout the longest wait
     * @return whether the latch reached zero
     */
    public static boolean await(CountDownLatch latch, Duration timeout) {
        var interrupted = false;
        var deadline = System.nanoTime() + timeout.toNanos();
        while (latch.getCount() > 0) {
            var remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                break;
            }
            interrupted |= interruptedDuring(() -> latch.await(remaining, TimeUnit.NANOSECONDS));
        }
        restore(interrupted);
        return latch.getCount() == 0;
    }

    /**
     * Waits on a condition until it is signalled, the time elapses, or spuriously, as
     * {@link Condition#awaitNanos(long)} does, but reports an interrupt instead of throwing it; the interrupt status
     * is then clear, as after {@link #park(Object)}. The calling thread holds the condition's lock.
     *
     * @param condition the condition to wait on
     * @param nanos the longest wait in nanoseconds
     * @return whether the thread was interrupted
     */
    public static boolean awaitNanos(Condition condition, long nanos) {
        return interruptedDuring(() -> condition.awaitNanos(nanos));
    }

    /**
     * Runs a computation that declares {@link InterruptedException} because it is written for interruptible callers
     * too, as a part of a call that must run to its end: the stop checks and the waits inside it ignore the interrupt
     * status of the calling thread, which stays set for the next check after it, and the stop of the work around it.
     * A picture a pool thread decodes whole, or the reconstruction of a picture whose coding can no longer be taken
     * back.
     *
     * @param body the computation
     * @param <T> the result type
     * @param <X> the checked exception the computation may throw, other than {@link InterruptedException}
     * @return the result of the computation
     * @throws X if the computation fails with it
     */
    public static <T, X extends Exception> T call(ParallelBands.InterruptibleTask<? extends T, ? extends X> body)
            throws X {
        try {
            return ParallelBands.<T, X>shielded(body);
        } catch (InterruptedException impossible) {
            throw new AssertionError("a computation shielded from interrupts was interrupted", impossible);
        }
    }

    /**
     * Runs a computation without a result as {@link #call} does.
     *
     * @param body the computation
     * @param <X> the checked exception the computation may throw, other than {@link InterruptedException}
     * @throws X if the computation fails with it
     */
    public static <X extends Exception> void run(ParallelBands.InterruptibleAction<? extends X> body) throws X {
        Uninterruptible.<Void, X>call(() -> {
            body.run();
            return null;
        });
    }

    /**
     * Runs work of a call that the call is complete without, such as coding a picture ahead: an interrupt ends the
     * work, which must then have had no effect, and stays set for the next call.
     *
     * @param <X> the checked exceptions the work throws besides
     * @param work the work, which throws InterruptedException when an interrupt ends it
     * @return whether the work was completed
     * @throws X if the work fails
     */
    public static <X extends Exception> boolean attempt(ParallelBands.InterruptibleAction<? extends X> work) throws X {
        var interrupted = interruptedDuring(work);
        restore(interrupted);
        return !interrupted;
    }

    /**
     * Runs work of a call as {@link #attempt} does, for work that throws several checked exceptions besides
     * {@link InterruptedException}: inference would widen them to {@link Exception}, so the caller names them as type
     * arguments, repeating one when there are fewer than four.
     *
     * @param <A> a checked exception the work throws
     * @param <B> a checked exception the work throws
     * @param <C> a checked exception the work throws
     * @param <D> a checked exception the work throws
     * @param work the work, which throws InterruptedException when an interrupt ends it and has no effect then
     * @return whether the work was completed
     * @throws A if the work fails with it
     * @throws B if the work fails with it
     * @throws C if the work fails with it
     * @throws D if the work fails with it
     */
    public static <A extends Exception, B extends Exception, C extends Exception, D extends Exception> boolean
            attemptAll(Work<? extends A, ? extends B, ? extends C, ? extends D> work) throws A, B, C, D {
        var interrupted = interruptionAll(work) != null;
        restore(interrupted);
        return !interrupted;
    }

    /**
     * Runs a computation as {@link #run} does, for a computation that throws several checked exceptions besides
     * {@link InterruptedException}, which the caller names as type arguments as for {@link #attemptAll}.
     *
     * @param <A> a checked exception the computation throws
     * @param <B> a checked exception the computation throws
     * @param <C> a checked exception the computation throws
     * @param <D> a checked exception the computation throws
     * @param body the computation
     * @throws A if the computation fails with it
     * @throws B if the computation fails with it
     * @throws C if the computation fails with it
     * @throws D if the computation fails with it
     */
    public static <A extends Exception, B extends Exception, C extends Exception, D extends Exception> void runAll(
            Work<? extends A, ? extends B, ? extends C, ? extends D> body) throws A, B, C, D {
        var interrupt = Uninterruptible.<A, B, C, D>interruptionAll(() -> ParallelBands.<A, B, C, D>shieldedAll(body));
        if (interrupt != null) {
            throw new AssertionError("a computation shielded from interrupts was interrupted", interrupt);
        }
    }

    /**
     * Runs one step of a call that owes what an interrupt stops, such as a sink write that the next call makes
     * again: the caller records the interrupt and sets the status again with {@link #restore(boolean)} when the call
     * returns, so that the rest of the call goes on without seeing it.
     *
     * @param <X> the checked exceptions the step throws besides
     * @param step the step, which throws InterruptedException when an interrupt ends it and has no effect then
     * @return whether an interrupt ended it; the interrupt status is then clear
     * @throws X if the step fails
     */
    public static <X extends Exception> boolean interruptedDuring(ParallelBands.InterruptibleAction<? extends X> step)
            throws X {
        return interruption(step) != null;
    }

    /**
     * Runs one step of a call as {@link #interruptedDuring} does, for a caller that reports some of the interrupts
     * itself.
     *
     * @param <X> the checked exceptions the step throws besides
     * @param step the step, which throws InterruptedException when an interrupt ends it and has no effect then
     * @return the interrupt that ended it, the interrupt status then clear, or {@code null} if the step was completed
     * @throws X if the step fails
     */
    public static <X extends Exception> InterruptedException interruption(
            ParallelBands.InterruptibleAction<? extends X> step) throws X {
        return Uninterruptible.<X, X, X, X>interruptionAll(step::run);
    }

    /**
     * Runs one step as {@link #interruption} does, for a step that throws several checked exceptions: the one place,
     * with {@link #call}, where this class catches an interrupt.
     *
     * @param <A> a checked exception the step throws
     * @param <B> a checked exception the step throws
     * @param <C> a checked exception the step throws
     * @param <D> a checked exception the step throws
     * @param step the step, which throws InterruptedException when an interrupt ends it and has no effect then
     * @return the interrupt that ended it, the interrupt status then clear, or {@code null} if the step was completed
     * @throws A if the step fails with it
     * @throws B if the step fails with it
     * @throws C if the step fails with it
     * @throws D if the step fails with it
     */
    private static <A extends Exception, B extends Exception, C extends Exception, D extends Exception>
            InterruptedException interruptionAll(Work<? extends A, ? extends B, ? extends C, ? extends D> step)
            throws A, B, C, D {
        try {
            step.run();
            return null;
        } catch (InterruptedException exception) {
            return exception;
        }
    }

    /**
     * Runs a step that a call must complete, such as a sink write that takes back an earlier one: each run starts with
     * the interrupt status clear, so that a channel an interrupt closes does not see one that came before or that an
     * earlier step left set, and an interrupt that ends a run makes it again. The caller sets the status again with
     * {@link #restore(boolean)} when the call returns, or leaves it clear when the call reports the interrupt itself.
     *
     * @param <X> the checked exceptions the step throws besides
     * @param step the step, which throws InterruptedException when an interrupt ends it and has no effect then
     * @return whether the status was set before a run or an interrupt ended one; the status is clear before the step
     * returns, unless the step itself sets it
     * @throws X if the step fails
     */
    public static <X extends Exception> boolean complete(ParallelBands.InterruptibleAction<? extends X> step)
            throws X {
        var interrupted = false;
        while (true) {
            interrupted |= Thread.interrupted();
            if (!interruptedDuring(step)) {
                return interrupted;
            }
            interrupted = true;
        }
    }

    /**
     * Sets the interrupt status of the calling thread again after a wait that cleared it.
     *
     * @param interrupted whether a park of the wait reported an interrupt
     */
    public static void restore(boolean interrupted) {
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Work that throws up to four checked exceptions besides {@link InterruptedException}; see {@link #attemptAll}.
     *
     * @param <A> a checked exception the work throws
     * @param <B> a checked exception the work throws
     * @param <C> a checked exception the work throws
     * @param <D> a checked exception the work throws
     */
    @FunctionalInterface
    public interface Work<A extends Exception, B extends Exception, C extends Exception, D extends Exception> {
        /**
         * Runs the work.
         *
         * @throws A if the work fails with it
         * @throws B if the work fails with it
         * @throws C if the work fails with it
         * @throws D if the work fails with it
         * @throws InterruptedException if an interrupt ends the work, which then had no effect
         */
        void run() throws A, B, C, D, InterruptedException;
    }
}

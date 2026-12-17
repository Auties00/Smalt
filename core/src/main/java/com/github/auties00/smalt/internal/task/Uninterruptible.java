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
 * This class is the one place where such a wait sets the interrupt status again, and where a computation that cannot
 * be interrupted on its path runs ({@link #call}, {@link #run}).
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
     * Runs one wait that an interrupt ends with {@link InterruptedException}.
     *
     * @param <X> the checked exceptions the wait throws besides
     * @param wait the wait, which throws InterruptedException when an interrupt ends it
     * @return whether an interrupt ended it; the interrupt status is then clear
     * @throws X if the wait fails
     */
    private static <X extends Exception> boolean interruptedDuring(ParallelBands.InterruptibleAction<? extends X> wait)
            throws X {
        try {
            wait.run();
            return false;
        } catch (InterruptedException exception) {
            return true;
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
}

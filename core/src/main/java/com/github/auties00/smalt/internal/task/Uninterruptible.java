package com.github.auties00.smalt.internal.task;

import java.util.concurrent.locks.LockSupport;

/**
 * Parks threads that wait for the module's own worker threads inside a bounded computation, such as a
 * wavefront waiting for the row above.
 *
 * <p>Such a wait is not a blocking method: an interrupt neither ends it nor turns into an exception. A
 * wait parks with {@link #park(Object)} or {@link #parkNanos(Object, long)}, which clear the interrupt status
 * so that the next park waits again instead of returning at once, and ORs their results; once the wait is
 * over it calls {@link #restore(boolean)}, so the computation returns normally with the interrupt status of
 * the thread set, as {@link java.util.concurrent.locks.Condition#awaitUninterruptibly()} specifies, and the
 * caller's next blocking call sees the interrupt.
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

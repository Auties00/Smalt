package com.github.auties00.smalt.capture.internal.macos;

import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.CaptureTask;
import com.github.auties00.smalt.capture.internal.Native;

import java.util.Objects;

/**
 * Runs Objective-C work on a platform thread inside an autorelease pool.
 *
 * <p>An autorelease pool belongs to the operating system thread that pushed it. A virtual thread
 * may resume on another carrier after any blocking operation, so a pool pushed on a virtual
 * thread could be popped on the wrong thread; work arriving on a virtual thread is therefore
 * moved to a short-lived platform thread and the caller waits for it. Work arriving on a platform
 * thread runs in place. Either way the work runs between {@link ObjC#pushPool()} and
 * {@link ObjC#popPool(java.lang.foreign.MemorySegment)}, may block, and may throw.
 */
final class PlatformThreads {
    /**
     * The name of the threads work is moved to.
     */
    private static final String THREAD_NAME = "smalt-capture-macos";

    private PlatformThreads() {
        throw new AssertionError();
    }

    /**
     * Runs work and returns its result.
     *
     * <p>A caller interrupted while waiting for a moved task interrupts the task's thread and keeps
     * waiting, since the task owns native state: work that gives up its own wait ends the call with its
     * {@link InterruptedException}, and work that completes leaves the caller's interrupt status set.
     * Whatever else the work throws is rethrown as is.
     *
     * @param <T> the type of the result
     * @param <X> what the work throws besides {@link CaptureException}
     * @return the result
     * @throws CaptureException the capture failure of the work
     * @throws X the other failure of the work
     */
    static <T, X extends Exception> T call(CaptureTask<T, X> work) throws CaptureException, X {
        return call(work, PlatformThreads::<T, X>inPool);
    }

    /**
     * Runs work through a runner on a platform thread and returns its result.
     *
     * <p>This is {@link #call(CaptureTask)} with the autorelease pool replaced by {@code runner},
     * which receives the work and runs it on the platform thread.
     *
     * @param runner runs the work on the platform thread
     * @param <T> the type of the result
     * @param <X> what the work throws besides {@link CaptureException}
     * @return the result
     * @throws CaptureException the capture failure of the work
     * @throws X the other failure of the work
     */
    static <T, X extends Exception> T call(CaptureTask<T, X> work, Runner<T, X> runner) throws CaptureException, X {
        Objects.requireNonNull(work, "work");
        Objects.requireNonNull(runner, "runner");
        if (!Thread.currentThread().isVirtual()) {
            return runner.run(work);
        }
        CaptureTask<T, X> moved = () -> runner.run(work);
        return Native.callOnPlatformThread(THREAD_NAME, moved);
    }

    /**
     * Runs work on the platform thread it is called on.
     *
     * @param <T> the type of the result
     * @param <X> what the work throws besides {@link CaptureException}
     */
    @FunctionalInterface
    interface Runner<T, X extends Exception> {
        /**
         * Runs the work.
         *
         * @param work runs to its end before this method returns
         * @return the result
         * @throws CaptureException the capture failure of the work
         * @throws X the other failure of the work
         */
        T run(CaptureTask<T, X> work) throws CaptureException, X;
    }

    /**
     * Runs work that returns nothing, like {@link #call(CaptureTask)}.
     */
    static void run(Runnable work) {
        Objects.requireNonNull(work, "work");
        try {
            call(() -> {
                work.run();
                return null;
            });
        } catch (CaptureException exception) {
            throw new AssertionError("only the work throws a capture exception, and a runnable throws none",
                    exception);
        }
    }

    /**
     * Runs work on the calling platform thread inside an autorelease pool.
     */
    private static <T, X extends Exception> T inPool(CaptureTask<T, X> work) throws CaptureException, X {
        var pool = ObjC.pushPool();
        try {
            return work.run();
        } finally {
            ObjC.popPool(pool);
        }
    }
}

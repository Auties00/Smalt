package com.github.auties00.smalt.internal.check;

import com.github.auties00.smalt.internal.io.IoSupplier;
import com.github.auties00.smalt.internal.task.ParallelBands;

import java.io.IOException;

/**
 * Makes a reader unusable once an interrupt ended one of its calls: what the call had read or decoded by then is lost,
 * so a later call would go on from an unknown place.
 *
 * <p>A reader runs every method that reads its source or decodes through its guard, which also checks the interrupt
 * status at the start of the call. Instances are not thread-safe.
 */
public final class InterruptGuard {
    private boolean interrupted;

    /**
     * Constructs the guard of a reader that was just opened.
     */
    public InterruptGuard() {
    }

    /**
     * Runs a call of the reader that returns a result.
     *
     * @param <T> the result type
     * @param <X> the checked exception of the call other than those of its source
     * @param call what the reader does
     * @return the result of the call
     * @throws IllegalStateException if an interrupt ended an earlier call
     * @throws IOException if the call throws it
     * @throws X if the call throws it
     * @throws InterruptedException if the thread is interrupted or the call throws it, which makes the reader unusable
     */
    public <T, X extends Exception> T call(IoSupplier<T, X> call) throws IOException, X, InterruptedException {
        check();
        try {
            ParallelBands.checkStop();
            return call.get();
        } catch (InterruptedException exception) {
            interrupted = true;
            throw exception;
        }
    }

    /**
     * Runs a call of the reader that returns nothing.
     *
     * @param <X> the checked exception of the call other than those of its source
     * @param call what the reader does
     * @throws IllegalStateException if an interrupt ended an earlier call
     * @throws IOException if the call throws it
     * @throws X if the call throws it
     * @throws InterruptedException if the thread is interrupted or the call throws it, which makes the reader unusable
     */
    public <X extends Exception> void run(Action<X> call) throws IOException, X, InterruptedException {
        check();
        try {
            ParallelBands.checkStop();
            call.run();
        } catch (InterruptedException exception) {
            interrupted = true;
            throw exception;
        }
    }

    /**
     * Checks that no call of the reader was interrupted, for a call that cannot be interrupted itself.
     *
     * @throws IllegalStateException if an interrupt ended an earlier call
     */
    public void check() {
        if (interrupted) {
            throw new IllegalStateException("an earlier call of this reader was interrupted; close it and open the "
                    + "source again");
        }
    }

    /**
     * A call of a reader that returns nothing.
     *
     * @param <X> the checked exception of the call other than those of its source
     */
    @FunctionalInterface
    public interface Action<X extends Exception> {
        /**
         * Runs the call.
         *
         * @throws IOException if reading the source fails
         * @throws X if the call fails otherwise
         * @throws InterruptedException if the thread is interrupted
         */
        void run() throws IOException, X, InterruptedException;
    }
}

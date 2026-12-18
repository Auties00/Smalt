package com.github.auties00.smalt.internal.io;

import java.util.Objects;

/**
 * Takes back a step, such as opening a file, when the block that follows it does not complete. Used as the resource
 * of a try-with-resources statement, it runs when the block ends by throwing, and a failure of its own is added to the
 * block's failure as suppressed, as the failure of any resource is; {@link #cancel()} at the end of the block keeps
 * it from running. It replaces a catch of {@link Throwable} that takes the step back and rethrows. This class is not
 * thread-safe.
 * {@snippet :
 * var channel = FileChannel.open(path);
 * try (var undo = Undo.of(channel::close)) {
 *     check(channel);
 *     undo.cancel();
 *     return channel;
 * }
 * }
 *
 * @param <X> the checked exception the undo may throw
 */
public final class Undo<X extends Exception> implements AutoCloseable {
    /**
     * The step that takes the work back.
     */
    private final Step<? extends X> step;

    /**
     * Whether the block was completed, so that nothing is taken back.
     */
    private boolean canceled;

    /**
     * Creates an undo.
     *
     * @param step the step that takes the work back
     */
    private Undo(Step<? extends X> step) {
        this.step = step;
    }

    /**
     * {@return an undo that runs a step unless it is canceled}
     *
     * @param step the step that takes the work back
     * @param <X> the checked exception the step may throw
     */
    public static <X extends Exception> Undo<X> of(Step<? extends X> step) {
        return new Undo<>(Objects.requireNonNull(step, "step"));
    }

    /**
     * Keeps the step from running: the block it guards was completed.
     */
    public void cancel() {
        canceled = true;
    }

    /**
     * Runs the step, unless the undo was canceled.
     *
     * @throws X if the step fails
     */
    @Override
    public void close() throws X {
        if (!canceled) {
            step.run();
        }
    }

    /**
     * A step that takes work back.
     *
     * @param <X> the checked exception the step may throw
     */
    @FunctionalInterface
    public interface Step<X extends Exception> {
        /**
         * Takes the work back.
         *
         * @throws X if it fails
         */
        void run() throws X;
    }
}

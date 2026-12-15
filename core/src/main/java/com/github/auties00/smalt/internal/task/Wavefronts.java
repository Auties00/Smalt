package com.github.auties00.smalt.internal.task;

import com.github.auties00.smalt.exception.MediaException;

/**
 * Runs the participants of a wavefront: the calling thread and helpers of {@link ParallelBands}, which claim rows in
 * order and wait for one another's progress, and stop together when one of them fails or the call is interrupted.
 *
 * <p>The participants synchronize on a wavefront of the caller's own, whose waits throw a private checked signal
 * {@code A} (an {@code Aborted}) once the wavefront is aborted. A participant that fails, with its own exception or
 * with the {@link InterruptedException} of a stop ({@link ParallelBands#checkStop()} at a row boundary), aborts the
 * wavefront through the given action, so that no participant waits forever for a row that will not progress. The call
 * then waits for every participant, uninterruptibly, so that nothing it started runs after it returns, and reports one
 * failure: the first unchecked failure of a participant, a bug, as itself; otherwise the {@link InterruptedException}
 * of a stop; an abort without either is an {@link AssertionError}, since only a failure aborts. A failure reported in
 * place of a stop leaves the interrupt status set, since the stop consumed it. The wavefront is interruptible work of
 * its own ({@link ParallelBands#captureInterruptibly}) and its helpers are nested in it
 * ({@link ParallelBands#startInterruptibly}), so an interrupt of the calling thread, seen at a row boundary, by a wait
 * of the wavefront ({@link ParallelBands#stopOnInterrupt()}) or while the call waits for the helpers, stops every
 * participant at its next row boundary; a wait that gives up on the stop throws the abort signal, which the stop then
 * reports as an {@link InterruptedException}. The wavefront's state is the caller's: a
 * caller that keeps it across calls resets it before the next run, whether the run ended normally or not.
 */
public final class Wavefronts {
    /**
     * Prevents instantiation.
     */
    private Wavefronts() {
        throw new AssertionError();
    }

    /**
     * The work of one participant of a wavefront.
     *
     * @param <A> the signal a wait of the wavefront throws once the wavefront is aborted
     */
    @FunctionalInterface
    public interface Participant<A extends Exception> {
        /**
         * Runs the participant's part, calling {@link ParallelBands#checkStop()} at its row boundaries.
         *
         * @param index the participant index, 0 for the calling thread
         * @throws A if the wavefront was aborted while the participant waited
         * @throws InterruptedException if the computation was stopped
         */
        void run(int index) throws A, InterruptedException;
    }

    /**
     * Runs a wavefront: starts {@code helpers} helper participants, numbered from 1, runs participant 0 on the
     * calling thread, and returns once every participant has ended.
     *
     * @param helpers the number of helper participants to start, at least 0
     * @param caller the part of the calling thread, participant 0
     * @param helper the part of each helper participant
     * @param abort aborts the wavefront: makes every current and later wait of it throw its signal; called on the
     * thread of the participant that failed, possibly more than once
     * @param signal the class of the wavefront's abort signal
     * @param slots holds the handles of the helper participants, at least {@code helpers} long, all {@code null}
     * before the call and after it
     * @param <A> the signal a wait of the wavefront throws once the wavefront is aborted
     * @throws RuntimeException if a participant threw one, the first in the order the participants are joined
     * @throws Error if a participant threw one, the first in the order the participants are joined
     * @throws InterruptedException if the call was interrupted, and no participant failed otherwise
     */
    public static <A extends Exception> void run(int helpers, Participant<A> caller, Participant<A> helper,
                                                 Runnable abort, Class<A> signal,
                                                 ParallelBands.InterruptiblePending<Void, A>[] slots)
            throws InterruptedException {
        var failure = ParallelBands.captureInterruptibly(() -> {
            for (var i = 0; i < helpers; i++) {
                var index = i + 1;
                slots[i] = ParallelBands.startInterruptibly(() -> {
                    var completed = false;
                    try {
                        helper.run(index);
                        completed = true;
                    } finally {
                        if (!completed) {
                            abort.run();
                        }
                    }
                });
            }
            caller.run(0);
        });
        if (failure != null) {
            abort.run();
        }
        report(join(helpers, slots, failure, signal), signal);
    }

    /**
     * Cancels the helper participants no thread has claimed, waits for the others, and returns the failure to
     * report.
     *
     * @param helpers the number of helper participants that may have been started
     * @param slots the handles of the helper participants, cleared on return
     * @param failure the failure of the calling thread's part, or {@code null}
     * @param signal the class of the wavefront's abort signal
     * @param <A> the signal a wait of the wavefront throws once the wavefront is aborted
     * @return the failure to report, or {@code null}
     */
    public static <A extends Exception> Throwable join(int helpers, ParallelBands.InterruptiblePending<Void, A>[] slots,
                                                       Throwable failure, Class<A> signal) {
        for (var i = 0; i < helpers; i++) {
            var participant = slots[i];
            if (participant != null && participant.tryCancel()) {
                slots[i] = null;
            }
        }
        for (var i = 0; i < helpers; i++) {
            var participant = slots[i];
            if (participant == null) {
                continue;
            }
            slots[i] = null;
            var other = participant.awaitFailure();
            if (other != null) {
                failure = prefer(failure, other, signal);
            }
        }
        return failure;
    }

    /**
     * Returns the failure of a wavefront to report of two: an unchecked failure, a bug, before an
     * {@link InterruptedException}, which comes before any other failure of a participant's own (such as a corrupt
     * input), which comes before an abort signal; of two failures of the same rank, the first.
     *
     * <p>An {@link InterruptedException} dropped for a bug is suppressed in the bug, so that its report sets the
     * interrupt status again (the stop consumed it); a failure of a participant's own dropped for an
     * {@link InterruptedException} is suppressed in it, as {@link ParallelBands} reports a stopped batch.
     *
     * @param current the failure chosen so far, or {@code null}
     * @param other another failure, or {@code null}
     * @param signal the class of the wavefront's abort signal
     * @return the failure to report, or {@code null} when both are
     */
    public static Throwable prefer(Throwable current, Throwable other, Class<?> signal) {
        if (other == null || other == current) {
            return current;
        }
        if (current == null) {
            return other;
        }
        var chosen = rank(other, signal) > rank(current, signal) ? other : current;
        var dropped = chosen == other ? current : other;
        var chosenRank = rank(chosen, signal);
        if (chosenRank == 4 && dropped instanceof InterruptedException
                || chosenRank == 3 && rank(dropped, signal) == 2) {
            chosen.addSuppressed(dropped);
        }
        return chosen;
    }

    /**
     * Ranks a failure of a wavefront for reporting.
     *
     * @param failure the failure, or {@code null}
     * @param signal the class of the wavefront's abort signal
     * @return 4 for an unchecked failure, 3 for an {@link InterruptedException}, 2 for any other failure of a
     * participant's own, 1 for the abort signal, 0 for none
     */
    private static int rank(Throwable failure, Class<?> signal) {
        return switch (failure) {
            case null -> 0;
            case RuntimeException _, Error _ -> 4;
            case InterruptedException _ -> 3;
            default -> signal.isInstance(failure) ? 1 : 2;
        };
    }

    /**
     * Reports the failure of a wavefront.
     *
     * @param failure the failure, or {@code null} for none
     * @param signal the class of the wavefront's abort signal
     * @throws RuntimeException if {@code failure} is one, with the interrupt status set when an interrupt is
     * suppressed in it
     * @throws Error if {@code failure} is one, likewise
     * @throws InterruptedException if {@code failure} is one
     */
    public static void report(Throwable failure, Class<?> signal) throws InterruptedException {
        restoreIfStopped(failure);
        switch (failure) {
            case null -> {
            }
            case RuntimeException runtime -> throw runtime;
            case Error error -> throw error;
            case InterruptedException interrupted -> throw interrupted;
            default -> throw new AssertionError(signal.isInstance(failure)
                    ? "a wavefront aborted without a failure" : "a wavefront failed with an undeclared exception",
                    failure);
        }
    }

    /**
     * Reports the failure of a wavefront whose participants may find the input corrupt or unsupported.
     *
     * @param failure the failure, or {@code null} for none
     * @param signal the class of the wavefront's abort signal
     * @throws MediaException if {@code failure} is one
     * @throws RuntimeException if {@code failure} is one, with the interrupt status set when an interrupt is
     * suppressed in it
     * @throws Error if {@code failure} is one, likewise
     * @throws InterruptedException if {@code failure} is one
     */
    public static void reportMedia(Throwable failure, Class<?> signal) throws MediaException, InterruptedException {
        restoreIfStopped(failure);
        switch (failure) {
            case null -> {
            }
            case RuntimeException runtime -> throw runtime;
            case Error error -> throw error;
            case InterruptedException interrupted -> throw interrupted;
            case MediaException media -> throw media;
            default -> throw new AssertionError(signal.isInstance(failure)
                    ? "a wavefront aborted without a failure" : "a wavefront failed with an undeclared exception",
                    failure);
        }
    }

    /**
     * Sets the interrupt status of the calling thread again before an unchecked failure is reported in place of a
     * stop, which consumed it: when an {@link InterruptedException} is suppressed in the failure.
     *
     * @param failure the failure to report, or {@code null}
     */
    private static void restoreIfStopped(Throwable failure) {
        if (failure instanceof RuntimeException || failure instanceof Error) {
            for (var suppressed : failure.getSuppressed()) {
                if (suppressed instanceof InterruptedException) {
                    Uninterruptible.restore(true);
                    return;
                }
            }
        }
    }
}

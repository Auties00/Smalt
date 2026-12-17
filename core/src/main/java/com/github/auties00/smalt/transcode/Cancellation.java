package com.github.auties00.smalt.transcode;

import com.github.auties00.smalt.internal.task.ParallelBands;

/**
 * Carries the cancellation request of one transcode between the thread that runs it and the
 * threads that may cancel it.
 *
 * <p>The request is a {@link ParallelBands.StopSignal}, so a codec that computes stops at its next unit of work, as it
 * does for an interrupt; the run itself checks the request between packets and frames.
 *
 * <p>An instance is thread-safe.
 */
final class Cancellation {
    /**
     * Signals that cancellation was requested; one preallocated instance, without a stack trace, caught by
     * {@link TranscodeJob#runAll()}, which reports {@link TranscodeOutcome.Canceled}.
     */
    static final class Canceled extends Exception {
        /**
         * The only instance.
         */
        static final Canceled INSTANCE = new Canceled();

        /**
         * Constructs the instance.
         */
        private Canceled() {
            super("the transcode was canceled", null, false, false);
        }
    }

    /**
     * The request.
     */
    private final ParallelBands.StopSignal signal = new ParallelBands.StopSignal();

    /**
     * Constructs an instance that is not canceled.
     */
    Cancellation() {
    }

    /**
     * Requests cancellation.
     */
    void cancel() {
        signal.request();
    }

    /**
     * Returns whether cancellation was requested.
     *
     * @return {@code true} once {@link #cancel()} ran
     */
    boolean isCanceled() {
        return signal.requested();
    }

    /**
     * Makes the codec calls of the calling thread answer the request, until the returned scope is closed.
     *
     * @return the scope to close when the run ends
     */
    ParallelBands.SignalScope heed() {
        return ParallelBands.heed(signal);
    }

    /**
     * Returns whether an {@link InterruptedException} that ended the run stands for the request rather than for an
     * interrupt of the running thread. Called by the running thread.
     *
     * @return {@code true} if a codec call saw the request
     */
    boolean delivered() {
        return signal.delivered();
    }

    /**
     * Stops the transcode when cancellation was requested or the running thread was interrupted.
     *
     * <p>An interrupt is reported as {@link InterruptedException}, which clears the interrupt status as a thrown
     * {@link InterruptedException} does.
     *
     * @throws Canceled if cancellation was requested
     * @throws InterruptedException if the running thread was interrupted
     */
    void check() throws Canceled, InterruptedException {
        if (signal.requested()) {
            throw Canceled.INSTANCE;
        }
        if (Thread.interrupted()) {
            throw new InterruptedException("the transcode thread was interrupted");
        }
    }
}

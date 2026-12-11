package com.github.auties00.smalt.transcode;

/**
 * Carries the cancellation request of one transcode between the thread that runs it and the
 * threads that may cancel it.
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
     * Whether cancellation was requested.
     */
    private volatile boolean canceled;

    /**
     * Constructs an instance that is not canceled.
     */
    Cancellation() {
    }

    /**
     * Requests cancellation.
     */
    void cancel() {
        canceled = true;
    }

    /**
     * Returns whether cancellation was requested.
     *
     * @return {@code true} once {@link #cancel()} ran
     */
    boolean isCanceled() {
        return canceled;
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
        if (canceled) {
            throw Canceled.INSTANCE;
        }
        if (Thread.interrupted()) {
            throw new InterruptedException("the transcode thread was interrupted");
        }
    }
}

package com.github.auties00.smalt.transcode;

import java.util.Objects;

/**
 * The outcome of a {@link TranscodeJob}: either it ran to the end or it stopped because {@link TranscodeJob#cancel()}
 * was called.
 *
 * <p>Cancellation is an outcome the caller asked for, not a failure, so it is a case of this type rather than an
 * exception; a failure of the input, the output or the content is still thrown by the method that runs the job, and
 * an interrupt of the running thread is still {@link InterruptedException}.
 * {@snippet :
 * switch (job.run()) {
 *     case TranscodeOutcome.Completed<TranscodeResult>(var result) -> publish(result);
 *     case TranscodeOutcome.Canceled<TranscodeResult> _ -> discard(output);
 * }
 * }
 *
 * <p>This sealed type is closed: new subtypes come only in a major release.
 *
 * @param <T> the type of what the job wrote: a {@link TranscodeResult}, or a list of them for
 * {@link TranscodeJob#runAll()}
 */
public sealed interface TranscodeOutcome<T> permits TranscodeOutcome.Completed, TranscodeOutcome.Canceled {
    /**
     * A job that ran to the end; every output is complete.
     *
     * @param result what was written
     * @param <T> the type of what the job wrote
     */
    record Completed<T>(T result) implements TranscodeOutcome<T> {
        /**
         * Constructs the outcome.
         *
         * @throws NullPointerException if {@code result} is {@code null}
         */
        public Completed {
            Objects.requireNonNull(result, "result");
        }
    }

    /**
     * A job that stopped because cancellation was requested, before it started or at a packet or frame boundary.
     *
     * <p>The outputs are incomplete: the job never closes a sink, and what a sink holds is undefined, so the
     * caller discards it.
     *
     * @param <T> the type of what the job would have written
     */
    record Canceled<T>() implements TranscodeOutcome<T> {
    }
}

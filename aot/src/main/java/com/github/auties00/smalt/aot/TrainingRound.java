package com.github.auties00.smalt.aot;

/**
 * The work of one round of a {@link TrainingWorkload} made with {@link TrainingWorkload#of(String, TrainingRound)}.
 *
 * <p>A round may fail with any exception: the training run reports it in {@link TrainingReport#skipped()} and goes
 * on with the other workloads.
 */
@FunctionalInterface
public interface TrainingRound {
    /**
     * Runs one round.
     *
     * @throws Exception if the round fails
     */
    void run() throws Exception;
}

package com.github.auties00.smalt.exception;

import java.io.IOException;

/**
 * Signals that a byte source would have to keep more bytes in memory than its memory budget allows, such as a
 * memory-only {@linkplain com.github.auties00.smalt.io.MediaSource#of(java.io.InputStream, long,
 * com.github.auties00.smalt.io.StreamSourceOptions) stream source} asked for bytes beyond its
 * {@linkplain com.github.auties00.smalt.io.StreamSourceOptions#memoryBudget() budget}.
 *
 * <p>This is a failure of the source, not of the content it carries: a larger budget, or a source that may spill to
 * disk, can read the same input.
 */
public final class MemoryBudgetExceededException extends IOException {
    /**
     * The bytes the source would have to keep.
     *
     * @serial
     */
    private final long requested;

    /**
     * The memory budget of the source.
     *
     * @serial
     */
    private final long budget;

    /**
     * Constructs the exception.
     *
     * @param requested the number of bytes the source would have to keep in memory
     * @param budget the memory budget of the source, in bytes
     * @param message the detail message
     * @throws IllegalArgumentException if {@code budget} is negative or {@code requested} is not greater than
     * {@code budget}
     */
    public MemoryBudgetExceededException(long requested, long budget, String message) {
        super(message);
        if (budget < 0) {
            throw new IllegalArgumentException("budget is negative: " + budget);
        }
        if (requested <= budget) {
            throw new IllegalArgumentException("requested " + requested + " does not exceed budget " + budget);
        }
        this.requested = requested;
        this.budget = budget;
    }

    /**
     * {@return the number of bytes the source would have to keep in memory, greater than {@link #budget()}}
     */
    public long requested() {
        return requested;
    }

    /**
     * {@return the memory budget of the source, in bytes}
     */
    public long budget() {
        return budget;
    }
}

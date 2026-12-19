package com.github.auties00.smalt.capture.internal.audio;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

/**
 * Holds a pair of longs that a device thread replaces and other threads read whole, without a lock or an
 * allocation: a sequence lock whose writer never waits.
 *
 * <p>The sequence is even while the pair is stable and odd while it is written. A writer claims an even sequence by
 * making it odd with a compare-and-set; when another writer holds it, the write is skipped rather than waited for, so
 * a device thread never waits here (two device threads write only while a unit is replaced, and the pair is replaced
 * again by the next block). A reader retries while the sequence is odd or moved during its read. The sequence only
 * grows, so a reader never takes a pair that was cleared and written again during its read for the one it began.
 */
final class StampCell {
    /**
     * The handle of {@link #sequence}.
     */
    private static final VarHandle SEQUENCE;

    static {
        try {
            SEQUENCE = MethodHandles.lookup().findVarHandle(StampCell.class, "sequence", long.class);
        } catch (ReflectiveOperationException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    /**
     * The sequence: odd while written.
     */
    @SuppressWarnings("unused")
    private volatile long sequence;

    /**
     * The first value of the pair; guarded by {@link #sequence}.
     */
    private long first;

    /**
     * The second value of the pair; guarded by {@link #sequence}.
     */
    private long second;

    /**
     * Whether the cell holds a pair; guarded by {@link #sequence}.
     */
    private boolean present;

    /**
     * Replaces the pair, unless another writer is replacing it; never waits and never allocates.
     *
     * @param first the first value
     * @param second the second value
     */
    void write(long first, long second) {
        var current = (long) SEQUENCE.getAcquire(this);
        if ((current & 1) != 0 || !SEQUENCE.compareAndSet(this, current, current + 1)) {
            return;
        }
        this.first = first;
        this.second = second;
        present = true;
        SEQUENCE.setRelease(this, current + 2);
    }

    /**
     * Empties the cell, unless a writer is replacing the pair; never waits.
     */
    void clear() {
        var current = (long) SEQUENCE.getAcquire(this);
        if ((current & 1) != 0 || !SEQUENCE.compareAndSet(this, current, current + 1)) {
            return;
        }
        present = false;
        SEQUENCE.setRelease(this, current + 2);
    }

    /**
     * Reads the pair whole.
     *
     * @param into receives the first value at index 0 and the second at index 1
     * @return whether the cell holds a pair; {@code into} is left alone when not
     */
    boolean read(long[] into) {
        while (true) {
            var before = (long) SEQUENCE.getAcquire(this);
            if ((before & 1) != 0) {
                Thread.onSpinWait();
                continue;
            }
            var a = first;
            var b = second;
            var held = present;
            VarHandle.loadLoadFence();
            if ((long) SEQUENCE.getAcquire(this) == before) {
                if (held) {
                    into[0] = a;
                    into[1] = b;
                }
                return held;
            }
        }
    }
}

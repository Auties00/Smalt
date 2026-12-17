package com.github.auties00.smalt.video.av1.internal.encoder;

import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.internal.task.Uninterruptible;
import com.github.auties00.smalt.internal.task.Wavefronts;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Runs the superblock rows of the tiles of a frame of the real-time AV1 encoder in a wavefront:
 * the calling thread and helpers of the module's shared pool claim rows in order, and a superblock
 * waits until the row above it in the same tile has encoded the superblock above and to its right.
 *
 * <p>Rows are units numbered in the order they are claimed: superblock row by superblock row, the
 * tile columns of a row left to right, so every unit a unit waits for was claimed before it.
 * Progress is published per unit with volatile writes and read with volatile reads, so every
 * sample, context and motion record a row wrote before publishing is visible to the row that
 * waited for it. Every unit a participant waits for belongs to a participant that is running it,
 * so the frame completes even when no helper is free. A participant that fails aborts the
 * wavefront, which makes every waiting participant give up instead of waiting forever.
 *
 * @implNote This implementation follows the VP8 encoder's macroblock row wavefront: every unit's
 * counter sits on its own 64-byte cache line, a waiting participant spins briefly, then
 * blocks on a condition of the unit, declaring the wait to the shared pool with
 * {@link ParallelBands#beginBlocking()} so another helper may run posted work. The
 * dependency on the superblock above and to the right is libaom's row-based
 * multithreading synchronization ({@code av1/encoder/ethread.c}:
 * {@code av1_row_mt_sync_read} with {@code nsync} of one superblock).
 */
final class SbRowWavefront {
    /**
     * The number of busy-wait iterations before a waiting participant blocks.
     */
    private static final int SPINS = 256;

    /**
     * How long a blocked participant waits before it looks for a stop again, in nanoseconds; a publication of its
     * unit, or an abort, wakes it earlier.
     */
    private static final long STOP_POLL_NANOS = 1_000_000;

    /**
     * The distance in ints between the counters of consecutive units: one cache line.
     */
    private static final int STRIDE = 16;

    /**
     * Encodes one unit on a participant.
     */
    @FunctionalInterface
    interface UnitCoder {
        /**
         * Encodes a unit.
         *
         * @param participant the participant's index, 0 for the calling thread
         * @param unit the unit index
         * @throws Aborted if another participant failed while the unit waited for another unit
         * @throws InterruptedException if the frame was stopped
         */
        void code(int participant, int unit) throws Aborted, InterruptedException;
    }

    /**
     * Consumes the completed units of a frame on another thread.
     */
    @FunctionalInterface
    interface Follower {
        /**
         * Consumes the units.
         *
         * @throws Aborted if a participant failed while the follower waited for a unit
         * @throws InterruptedException if the frame was stopped
         */
        void run() throws Aborted, InterruptedException;
    }

    /**
     * Signals to a waiting participant or follower that a participant failed; one preallocated instance,
     * without a stack trace, caught by {@link #run(int, int, int, UnitCoder, Follower)}.
     */
    static final class Aborted extends Exception {
        /**
         * The only instance.
         */
        private static final Aborted INSTANCE = new Aborted();

        /**
         * Constructs the instance.
         */
        private Aborted() {
            super("another av1 encoder thread failed", null, false, false);
        }
    }

    /**
     * The progress of each unit at {@code unit * STRIDE}, and the number of participants blocked
     * on the unit at {@code unit * STRIDE + 1}.
     */
    private AtomicIntegerArray progress = new AtomicIntegerArray(0);

    /**
     * The condition of each unit, signaled when the unit publishes while a participant waits for
     * it.
     */
    private Condition[] published = new Condition[0];

    /**
     * The number of units of the current frame.
     */
    private int units;

    /**
     * The next unit to claim.
     */
    private final AtomicInteger nextUnit = new AtomicInteger();

    /**
     * Whether a participant failed.
     */
    private final AtomicBoolean aborted = new AtomicBoolean();

    /**
     * The lock blocked participants wait under.
     */
    private final ReentrantLock lock = new ReentrantLock();

    /**
     * The started helper participants of the current frame.
     */
    private ParallelBands.InterruptiblePending<Void, Aborted>[] participants =
            ParallelBands.InterruptiblePending.array(0);

    /**
     * The unit encoder of the current frame.
     */
    private UnitCoder coder;

    /**
     * The part of every participant of a frame.
     */
    private final Wavefronts.Participant<Aborted> participant = this::participate;

    /**
     * Aborts the current frame.
     */
    private final Runnable abortAction = this::abort;

    /**
     * Creates a wavefront.
     */
    SbRowWavefront() {
    }

    /**
     * The number of progress slots of the current frame: the units and the extra slots.
     */
    private int slots;

    /**
     * The progress a unit publishes once it is completely encoded.
     */
    static final int DONE = Integer.MAX_VALUE;

    /**
     * Encodes every unit of the current frame and returns once all are encoded, leaving a
     * follower computation running.
     *
     * <p>The follower starts alongside the units and may wait for them with {@link #await}; it may
     * still be running when this method returns, and the caller joins it through the returned
     * handle. When a participant fails or the frame is stopped, the follower is canceled or joined before the
     * failure is rethrown, so that nothing of the frame runs after this method throws.
     *
     * <p>Progress slots past the units, which no unit encoder claims, let the unit encoders
     * publish and await other work of the frame, as the units publish their progress.
     *
     * @param units the number of units
     * @param extra the number of progress slots past the units
     * @param participants the most participants, the calling thread included
     * @param coder the unit encoder
     * @param follower the task that consumes the completed units, run on another thread
     * @return the follower's handle
     * @throws InterruptedException if the frame was stopped
     */
    ParallelBands.InterruptiblePending<Void, RuntimeException> run(int units, int extra, int participants,
                                                                   UnitCoder coder, Follower follower)
            throws InterruptedException {
        ensure(units + extra);
        for (var unit = 0; unit < units + extra; unit++) {
            progress.set(unit * STRIDE, 0);
        }
        this.units = units;
        this.slots = units + extra;
        aborted.set(false);
        nextUnit.set(0);
        var helpers = 0;
        if (participants > 1 && units > 1 && ParallelBands.enabled()) {
            helpers = Math.min(participants - 1, ParallelBands.available());
        }
        if (helpers == 0) {
            try {
                for (var unit = 0; unit < units; unit++) {
                    ParallelBands.checkStop();
                    coder.code(0, unit);
                    ParallelBands.checkpoint();
                }
            } catch (Aborted impossible) {
                // the units run in order on this thread, so a unit never waits and nothing aborts it
                throw new AssertionError(impossible);
            }
            return follow(follower);
        }
        if (this.participants.length < helpers) {
            this.participants = ParallelBands.InterruptiblePending.array(helpers);
        }
        this.coder = coder;
        var following = follow(follower);
        var completed = false;
        try {
            Wavefronts.run(helpers, participant, participant, abortAction, Aborted.class, this.participants);
            completed = true;
        } finally {
            this.coder = null;
            if (!completed) {
                // the follower stops on the aborted wavefront: the participants' failure is the one reported
                following.cancel();
            }
        }
        return following;
    }

    /**
     * Starts the follower of a frame.
     *
     * <p>Only a failing or stopped participant aborts the frame, and {@link #run(int, int, int, UnitCoder, Follower)}
     * then reports that failure and never returns the follower's handle, so a follower that stops on an abort ends
     * normally.
     *
     * @param follower the follower that filters behind the participants
     * @return the follower's handle
     */
    private static ParallelBands.InterruptiblePending<Void, RuntimeException> follow(Follower follower) {
        return ParallelBands.startInterruptibly(() -> {
            try {
                follower.run();
            } catch (Aborted aborted) {
                // the participant whose failure aborted the frame reports it
            }
        });
    }

    /**
     * Grows the progress counters and conditions to hold a number of units.
     *
     * @param units the number of units
     */
    private void ensure(int units) {
        if (published.length >= units) {
            return;
        }
        progress = new AtomicIntegerArray(units * STRIDE);
        published = new Condition[units];
        for (var unit = 0; unit < units; unit++) {
            published[unit] = lock.newCondition();
        }
    }

    /**
     * Claims and encodes units until none is left.
     *
     * @param participant the participant's index
     * @throws Aborted if another participant failed
     * @throws InterruptedException if the frame was stopped
     */
    private void participate(int participant) throws Aborted, InterruptedException {
        var unitCoder = coder;
        for (var unit = nextUnit.getAndIncrement(); unit < units; unit = nextUnit.getAndIncrement()) {
            ParallelBands.checkStop();
            unitCoder.code(participant, unit);
        }
    }

    /**
     * Makes every current and future wait of this frame fail.
     */
    private void abort() {
        aborted.set(true);
        lock.lock();
        try {
            for (var unit = 0; unit < slots; unit++) {
                published[unit].signalAll();
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Waits until a unit has published at least the given progress. When the units run in order on
     * the calling thread, the unit is already complete and this returns at once.
     *
     * @param unit the unit index
     * @param needed the number of encoded superblocks to wait for
     * @throws Aborted if the wavefront was aborted
     */
    void await(int unit, int needed) throws Aborted {
        var index = unit * STRIDE;
        var spins = 0;
        while (progress.get(index) < needed) {
            if (aborted.get()) {
                throw Aborted.INSTANCE;
            }
            if (spins >= SPINS) {
                block(unit, needed);
                return;
            }
            Thread.onSpinWait();
            spins++;
        }
    }

    /**
     * Blocks until a unit has published at least the given progress.
     *
     * <p>The wait gives up, as for an abort, once the stop of the work the thread runs was requested
     * ({@link ParallelBands#stopRequested()}), which it looks for at least every {@link #STOP_POLL_NANOS}; an
     * interrupt of the thread that made the call, blocked here, requests that stop
     * ({@link ParallelBands#stopOnInterrupt()}), any other interrupt stays set once the wait is over.
     *
     * @param unit the unit index
     * @param needed the progress to wait for
     * @throws Aborted if the wavefront was aborted or its work was asked to stop
     */
    private void block(int unit, int needed) throws Aborted {
        var index = unit * STRIDE;
        ParallelBands.beginBlocking();
        progress.incrementAndGet(index + 1);
        var interrupted = false;
        lock.lock();
        try {
            while (progress.get(index) < needed) {
                if (aborted.get() || ParallelBands.stopRequested()) {
                    throw Aborted.INSTANCE;
                }
                if (Uninterruptible.awaitNanos(published[unit], STOP_POLL_NANOS)) {
                    interrupted |= !ParallelBands.stopOnInterrupt();
                }
            }
        } finally {
            lock.unlock();
            progress.decrementAndGet(index + 1);
            ParallelBands.endBlocking();
            Uninterruptible.restore(interrupted);
        }
    }

    /**
     * Publishes that a unit is completely encoded.
     *
     * @param unit the unit index
     */
    void complete(int unit) {
        publish(unit, DONE);
    }

    /**
     * Publishes a unit's progress, waking the participants blocked on the unit.
     *
     * @param unit the unit index
     * @param done the number of encoded superblocks of the unit
     */
    void publish(int unit, int done) {
        var index = unit * STRIDE;
        progress.set(index, done);
        if (progress.get(index + 1) > 0) {
            lock.lock();
            try {
                published[unit].signalAll();
            } finally {
                lock.unlock();
            }
        }
    }
}

package com.github.auties00.smalt.container.internal;

import com.github.auties00.smalt.container.Muxer;
import com.github.auties00.smalt.internal.io.CallOutput;
import com.github.auties00.smalt.internal.task.Uninterruptible;

import java.io.IOException;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reaches the internal checkpoints of muxers that other writers of the module drive, such as the Matroska muxer of
 * the WebM segments of a package: a writer whose call is taken back puts the muxer it drives back too. No public API
 * offers this.
 *
 * <p>A checkpoint that holds ({@link #hold(Muxer)}) also keeps what the muxer's next calls write in memory until its
 * {@link Muxer#finish()} writes it with its own bytes in one commit: a writer that encodes takes its whole finish
 * back, the last packets its encoder's flush made included, while nothing of them reached the sink.
 */
public final class MuxerCheckpoints {
    /**
     * The state of a muxer at one time.
     */
    public interface Checkpoint {
        /**
         * Puts the muxer back to the time of the checkpoint; the bytes it wrote since are the caller's to take back.
         */
        void restore();

        /**
         * Lets go of what the checkpoint keeps so that it can be restored, such as a spool file a finish would have
         * deleted: the calls made since stay. Neither method may be called after this one.
         */
        default void release() {
        }

        /**
         * {@return whether the muxer's interrupted finish keeps its place, so it cannot be restored: its sink, which
         * cannot seek, took a part of it, and only finish, which goes on, can follow}
         */
        default boolean kept() {
            return false;
        }
    }

    /**
     * Takes the checkpoint of one kind of muxer.
     */
    @FunctionalInterface
    public interface Taker {
        /**
         * Records the state of a muxer between two of its calls, its output's position included, as far as the
         * kind of muxer documents it (the Matroska muxer: what its cluster cuts and its finish change).
         *
         * @param muxer the muxer, of the kind the taker was registered for
         * @param hold whether the muxer's output gathers what the next calls write until its finish
         * @return the checkpoint, or {@code null} when {@code hold} is asked of a kind of muxer that cannot hold
         * @throws IOException if writing the sink fails
         * @throws InterruptedException if the thread is interrupted while the output of a holding checkpoint writes
         * what earlier calls owe; nothing is held then
         */
        Checkpoint checkpoint(Muxer muxer, boolean hold) throws IOException, InterruptedException;
    }

    /**
     * The takers, by the class of the muxer.
     */
    private static final Map<Class<?>, Taker> TAKERS = new ConcurrentHashMap<>();

    /**
     * Prevents instantiation.
     */
    private MuxerCheckpoints() {
        throw new AssertionError();
    }

    /**
     * Registers the taker of a kind of muxer, from the static initializer of its class.
     *
     * @param type the class of the muxer
     * @param taker what records a muxer of that kind
     */
    public static void register(Class<? extends Muxer> type, Taker taker) {
        TAKERS.put(Objects.requireNonNull(type, "type"), Objects.requireNonNull(taker, "taker"));
    }

    /**
     * Records the state of a muxer between two of its calls; see {@link Taker#checkpoint(Muxer, boolean)}.
     *
     * @param muxer the muxer to record
     * @return the checkpoint
     * @throws UnsupportedOperationException if the kind of muxer has no checkpoint
     */
    public static Checkpoint checkpoint(Muxer muxer) {
        var taker = taker(muxer);
        try {
            // a checkpoint that does not hold waits for nothing
            return Uninterruptible.call(() -> taker.checkpoint(muxer, false));
        } catch (IOException exception) {
            throw new AssertionError("a checkpoint that does not hold asks nothing of the sink", exception);
        }
    }

    /**
     * Records the state of a muxer between two of its calls and holds what its next calls write until its finish.
     *
     * @param muxer the muxer to record and hold
     * @return the checkpoint, or {@code null} if the kind of muxer has none
     * @throws IOException if writing the sink fails
     * @throws InterruptedException if the thread is interrupted while the output writes what earlier calls owe;
     * nothing is held then
     */
    public static Checkpoint hold(Muxer muxer) throws IOException, InterruptedException {
        var taker = TAKERS.get(muxer.getClass());
        return taker == null ? null : taker.checkpoint(muxer, true);
    }

    /**
     * {@return the checkpoint of a muxer whose fields {@code fields} puts back and whose output is {@code output}}
     *
     * @param fields puts the fields of the muxer back
     * @param output the output of the muxer
     * @param hold whether the output gathers what the next calls write until the muxer's finish
     * @throws IOException if writing the sink fails
     * @throws InterruptedException if the thread is interrupted while the output writes what earlier calls owe
     */
    public static Checkpoint of(Runnable fields, CallOutput output, boolean hold)
            throws IOException, InterruptedException {
        var position = hold ? output.hold() : output.checkpoint();
        return new Checkpoint() {
            @Override
            public void restore() {
                fields.run();
                position.run();
            }

            @Override
            public boolean kept() {
                return output.finishing();
            }
        };
    }

    private static Taker taker(Muxer muxer) {
        var taker = TAKERS.get(muxer.getClass());
        if (taker == null) {
            throw new UnsupportedOperationException("no checkpoint for " + muxer.getClass().getName());
        }
        return taker;
    }
}

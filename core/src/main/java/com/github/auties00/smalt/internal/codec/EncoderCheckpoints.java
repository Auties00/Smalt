package com.github.auties00.smalt.internal.codec;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reaches the internal checkpoints of encoders, so that a writer that encodes takes an interrupted finish back
 * whole: it saves the state of its encoder before the flush and puts it back when the flush, or the commit of the
 * bytes the flush made, is interrupted. The public encoder contract is unchanged: a direct {@code finish()} of an
 * encoder stays resumable, and no public API offers this.
 *
 * <p>A checkpoint covers everything that {@code finish()} and the {@code poll()} calls after it change: the input
 * the encoder holds (look-ahead, held pictures, buffered samples), rate control, reference pictures, the packets it
 * queued and the end-of-stream state. An encoder registers its taker from the static initializer of its class, which
 * has run once an instance exists.
 */
public final class EncoderCheckpoints {
    /**
     * The state of an encoder at one time.
     */
    public interface Checkpoint {
        /**
         * Puts the encoder back to the time of the checkpoint, as if the calls made since had not been made.
         */
        void restore();

        /**
         * Lets go of what the checkpoint keeps: the calls made since stay. Neither method may be called after this
         * one. A writer calls it once it is done with the checkpoint, after a {@link #restore()} too: a checkpoint
         * may keep the encoder recording what it overwrites until then (the pictures of the AV1 good-quality loop).
         */
        default void release() {
        }
    }

    /**
     * Takes the checkpoint of one kind of encoder.
     */
    @FunctionalInterface
    public interface Taker {
        /**
         * Records the whole state of an encoder between two of its calls.
         *
         * @param encoder the encoder, of the kind the taker was registered for
         * @return the checkpoint, or {@code null} if this encoder has none (the writer then finishes in steps)
         * @throws InterruptedException if the thread is interrupted while the encoder completes work it deferred to
         * its next call (as a pending reconstruction); the encoder is then as a stopped call leaves it
         */
        Checkpoint checkpoint(Object encoder) throws InterruptedException;
    }

    /**
     * The takers, by the class of the encoder.
     */
    private static final Map<Class<?>, Taker> TAKERS = new ConcurrentHashMap<>();

    /**
     * Prevents instantiation.
     */
    private EncoderCheckpoints() {
        throw new AssertionError();
    }

    /**
     * Registers the taker of a kind of encoder, from the static initializer of its class.
     *
     * @param type the class of the encoder
     * @param taker what records an encoder of that kind
     */
    public static void register(Class<?> type, Taker taker) {
        TAKERS.put(Objects.requireNonNull(type, "type"), Objects.requireNonNull(taker, "taker"));
    }

    /**
     * Records the whole state of an encoder between two of its calls.
     *
     * @param encoder the encoder to record
     * @return the checkpoint, or {@code null} if the kind of encoder has none (an encoder of another provider)
     * @throws InterruptedException if the thread is interrupted while the encoder completes work it deferred to its
     * next call; the encoder is then as a stopped call leaves it
     */
    public static Checkpoint checkpoint(Object encoder) throws InterruptedException {
        var taker = TAKERS.get(encoder.getClass());
        return taker == null ? null : taker.checkpoint(encoder);
    }
}

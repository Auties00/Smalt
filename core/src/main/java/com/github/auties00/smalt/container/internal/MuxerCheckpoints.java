package com.github.auties00.smalt.container.internal;

import com.github.auties00.smalt.container.Muxer;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reaches the internal checkpoints of muxers that other writers of the module drive, such as the Matroska muxer of
 * the WebM segments of a package: a writer whose call is taken back puts the muxer it drives back too. No public API
 * offers this.
 */
public final class MuxerCheckpoints {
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
         * @return puts the muxer back to this time; the bytes it wrote since are the caller's to take back
         */
        Runnable checkpoint(Muxer muxer);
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
     * @param taker the taker
     */
    public static void register(Class<? extends Muxer> type, Taker taker) {
        TAKERS.put(Objects.requireNonNull(type, "type"), Objects.requireNonNull(taker, "taker"));
    }

    /**
     * Records the state of a muxer between two of its calls; see {@link Taker#checkpoint(Muxer)}.
     *
     * @param muxer the muxer
     * @return puts the muxer back to this time
     * @throws UnsupportedOperationException if the kind of muxer has no checkpoint
     */
    public static Runnable checkpoint(Muxer muxer) {
        var taker = TAKERS.get(muxer.getClass());
        if (taker == null) {
            throw new UnsupportedOperationException("no checkpoint for " + muxer.getClass().getName());
        }
        return taker.checkpoint(muxer);
    }
}

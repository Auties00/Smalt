package com.github.auties00.smalt.internal.subtitle;

import com.github.auties00.smalt.subtitle.SubtitleDecoder;

import java.util.Objects;
import java.util.function.Function;

/**
 * Reaches the internal checkpoint of a {@link SubtitleDecoder}, for a writer of the library whose call is taken back
 * after it decoded or flushed cues, such as the finish of a package. No public API offers this.
 */
public final class SubtitleCheckpoints {
    /**
     * Takes the checkpoint of a decoder, set by the decoder's class when it is initialized.
     */
    private static volatile Function<SubtitleDecoder, Runnable> taker;

    /**
     * Prevents instantiation.
     */
    private SubtitleCheckpoints() {
        throw new AssertionError();
    }

    /**
     * Sets the taker, from the static initializer of {@link SubtitleDecoder}.
     *
     * @param taker what records a decoder
     */
    public static void register(Function<SubtitleDecoder, Runnable> taker) {
        SubtitleCheckpoints.taker = Objects.requireNonNull(taker, "taker");
    }

    /**
     * Records the whole state of a decoder between two of its calls.
     *
     * @param decoder the decoder to record
     * @return puts the decoder back to this time
     */
    public static Runnable checkpoint(SubtitleDecoder decoder) {
        Objects.requireNonNull(decoder, "decoder");
        // an instance exists, so its class is initialized and the taker set
        return taker.apply(decoder);
    }
}

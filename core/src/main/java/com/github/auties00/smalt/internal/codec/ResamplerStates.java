package com.github.auties00.smalt.internal.codec;

import com.github.auties00.smalt.audio.process.Resampler;

import java.util.Objects;
import java.util.function.BiConsumer;

/**
 * Reaches the state of a {@link Resampler}, so that a writer that resamples takes an interrupted call back: it saves
 * the resampler's state in a twin before the call and puts it back when the call has no effect. No public API offers
 * this.
 */
public final class ResamplerStates {
    /**
     * Copies the state of the second resampler into the first, registered by {@link Resampler}.
     */
    private static volatile BiConsumer<Resampler, Resampler> copier;

    /**
     * Prevents instantiation.
     */
    private ResamplerStates() {
        throw new AssertionError();
    }

    /**
     * Registers the copier, from the static initializer of {@link Resampler}.
     *
     * @param copier copies the state of its second argument into its first
     */
    public static void register(BiConsumer<Resampler, Resampler> copier) {
        ResamplerStates.copier = Objects.requireNonNull(copier, "copier");
    }

    /**
     * Makes the state of {@code target} that of {@code source}, which were made with the same rates, channels and
     * quality.
     *
     * @param target the resampler that takes the state
     * @param source the resampler whose state is copied
     */
    public static void copy(Resampler target, Resampler source) {
        copier.accept(target, source);
    }
}

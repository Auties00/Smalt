package com.github.auties00.smalt.audio.voice;

import java.util.Objects;
import java.util.OptionalDouble;
import java.util.OptionalInt;

/**
 * The statistics of a {@link VoiceProcessor} after its last capture frame, from
 * {@link VoiceProcessor#statistics()}. Instances are immutable and thread-safe.
 *
 * <p>The echo statistics come from the {@link EchoCancellation#STANDARD} echo canceller and are
 * empty with the other configurations; the speech probability comes from the voice activity
 * detector of {@link VoiceProcessorOptions#voiceDetection()}. Every value is empty before the first
 * capture frame.
 */
public final class VoiceProcessorStatistics {
    /**
     * The speech probability from which a frame counts as speech, the threshold the level
     * controller uses.
     */
    private static final double VOICE_THRESHOLD = 0.95;

    /**
     * The statistics of a processor that has not processed a capture frame.
     */
    static final VoiceProcessorStatistics EMPTY = new VoiceProcessorStatistics(OptionalDouble.empty(),
            OptionalDouble.empty(), OptionalInt.empty(), OptionalDouble.empty());

    private final OptionalDouble echoReturnLossDb;

    private final OptionalDouble echoReturnLossEnhancementDb;

    private final OptionalInt echoDelayMs;

    private final OptionalDouble speechProbability;

    VoiceProcessorStatistics(OptionalDouble echoReturnLossDb, OptionalDouble echoReturnLossEnhancementDb,
                             OptionalInt echoDelayMs, OptionalDouble speechProbability) {
        this.echoReturnLossDb = echoReturnLossDb;
        this.echoReturnLossEnhancementDb = echoReturnLossEnhancementDb;
        this.echoDelayMs = echoDelayMs;
        this.speechProbability = speechProbability;
    }

    /**
     * {@return the echo return loss, the attenuation from the render signal to its echo in the
     * capture signal, in dB}
     *
     * <p>The estimate follows the lowest attenuation measured while the echo canceller's linear
     * filter has converged, from -30 to 20 dB; it is -30 dB until the first measurement, two
     * seconds of converged echo after the start or a delay change at the earliest.
     */
    public OptionalDouble echoReturnLossDb() {
        return echoReturnLossDb;
    }

    /**
     * {@return the echo return loss enhancement, the attenuation the echo canceller's linear filter
     * adds to the echo, in dB}
     *
     * <p>The estimate is smoothed over the blocks where the filter has converged, at least 0 dB;
     * with several capture channels, it is the lowest of them.
     */
    public OptionalDouble echoReturnLossEnhancementDb() {
        return echoReturnLossEnhancementDb;
    }

    /**
     * {@return the delay between the render signal and its echo the echo canceller aligns to, in
     * milliseconds, a multiple of 4}
     */
    public OptionalInt echoDelayMs() {
        return echoDelayMs;
    }

    /**
     * {@return the probability, from 0 to 1, that the last conditioned capture frame holds speech}
     *
     * <p>The voice activity detector of the level controller analyzes the first channel of the
     * output; it is empty unless {@link VoiceProcessorOptions#voiceDetection()} is enabled.
     */
    public OptionalDouble speechProbability() {
        return speechProbability;
    }

    /**
     * {@return whether the last conditioned capture frame holds speech} It does when the
     * {@linkplain #speechProbability() speech probability} is at least 0.95, the threshold from
     * which the level controller treats a frame as speech; never without voice detection.
     */
    public boolean voiceDetected() {
        return speechProbability.isPresent() && speechProbability.getAsDouble() >= VOICE_THRESHOLD;
    }

    @Override
    public boolean equals(Object object) {
        return object instanceof VoiceProcessorStatistics that
                && echoReturnLossDb.equals(that.echoReturnLossDb)
                && echoReturnLossEnhancementDb.equals(that.echoReturnLossEnhancementDb)
                && echoDelayMs.equals(that.echoDelayMs)
                && speechProbability.equals(that.speechProbability);
    }

    @Override
    public int hashCode() {
        return Objects.hash(echoReturnLossDb, echoReturnLossEnhancementDb, echoDelayMs, speechProbability);
    }

    @Override
    public String toString() {
        return "VoiceProcessorStatistics[echoReturnLossDb=" + echoReturnLossDb
                + ", echoReturnLossEnhancementDb=" + echoReturnLossEnhancementDb
                + ", echoDelayMs=" + echoDelayMs
                + ", speechProbability=" + speechProbability + "]";
    }
}

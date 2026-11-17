/* Ports webrtc-audio-processing 2.1 (modules/audio_processing/agc2/vad_wrapper.cc). Copyright (c) 2018, The
   WebRTC project authors; BSD 3-Clause License. Modified for Smalt. */
package com.github.auties00.smalt.audio.voice.internal.agc2;

import com.github.auties00.smalt.audio.voice.internal.PushSincResampler;

/**
 * Estimates the probability that a 10 ms frame holds speech with the neural-network voice activity
 * detector of the gain controller 2, at any sampling rate: the frame is resampled to the
 * detector's 24 kHz, and the detector's state is reset every 1.5 s. Instances are not
 * thread-safe.
 *
 * @implNote This implementation ports {@code VoiceActivityDetectorWrapper} of WebRTC's
 * {@code modules/audio_processing/agc2/vad_wrapper.cc} with the default reset period and the
 * scalar code paths of {@link RnnVad}.
 */
public final class VoiceActivityDetector {
    /**
     * The number of frames between two resets of the detector.
     */
    private static final int RESET_PERIOD_FRAMES = 1500 / 10;

    /**
     * The detector.
     */
    private final RnnVad vad = new RnnVad();

    /**
     * The resampler to 24 kHz, or {@code null} when the frames are at 24 kHz.
     */
    private final PushSincResampler resampler;

    /**
     * The frame at 24 kHz.
     */
    private final float[] frame = new float[RnnVad.FRAME_SIZE_10MS];

    /**
     * The number of frames until the next reset.
     */
    private int timeToReset = RESET_PERIOD_FRAMES;

    /**
     * Creates a detector.
     *
     * @param samplesPerFrame the number of samples of a 10 ms frame, a hundredth of the sampling
     * rate
     */
    public VoiceActivityDetector(int samplesPerFrame) {
        this.resampler = samplesPerFrame != RnnVad.FRAME_SIZE_10MS
                ? new PushSincResampler(samplesPerFrame, RnnVad.FRAME_SIZE_10MS) : null;
        vad.resetNetwork();
    }

    /**
     * Analyzes one frame ({@code VoiceActivityDetectorWrapper::Analyze}).
     *
     * @param samples the samples of the frame, in the 16-bit range, from index 0
     * @return the probability, from 0 to 1, that the frame holds speech
     */
    public float analyze(float[] samples) {
        timeToReset--;
        if (timeToReset <= 0) {
            vad.resetNetwork();
            timeToReset = RESET_PERIOD_FRAMES;
        }
        if (resampler != null) {
            resampler.resample(samples, 0, frame, 0);
        } else {
            System.arraycopy(samples, 0, frame, 0, RnnVad.FRAME_SIZE_10MS);
        }
        return vad.analyze(frame, 0);
    }
}

package com.github.auties00.smalt.audio.ac3.internal;

import java.util.Arrays;

/**
 * Holds the 64-band complex quadrature mirror filter bank of the object audio extension of E-AC-3 (ETSI TS 103 420
 * clause 7): an {@link Analysis} turns 64 time samples into one time slot of 64 complex subband samples and a
 * {@link Synthesis} turns a time slot back into 64 samples, with the 640-tap prototype window of clause 7.4.
 *
 * <p>An analysis followed by a synthesis reconstructs its input delayed by {@link #DELAY} samples.
 *
 * @implNote This implementation follows the modulation matrices of clauses 7.2 and 7.3. The synthesis pseudocode of
 * clause 7.3 writes its exponent as {@code (2 j - 2 n - 1)}, which contradicts the matrix
 * {@code N(j, k) = exp(i pi (k + 1/2)(j - 2 n + 1/2) / n)} printed above it and does not reconstruct the input; the
 * matrix, that is {@code (2 j - 4 n + 1)}, reconstructs it to within 78 dB, so the matrix is used.
 */
public final class ComplexQmf {
    /**
     * The number of subbands, and of time samples per slot.
     */
    public static final int BANDS = 64;

    /**
     * The delay of an analysis followed by a synthesis, in samples.
     */
    public static final int DELAY = 577;

    /**
     * The length of the prototype window.
     */
    private static final int LENGTH = 640;

    /**
     * The real parts of the analysis modulation {@code exp(i pi (k + 1/2)(j - 1/2) / 64)}, at {@code 128 k + j}.
     */
    private static final float[] ANALYSIS_COS = new float[BANDS * 2 * BANDS];

    /**
     * The imaginary parts of the analysis modulation.
     */
    private static final float[] ANALYSIS_SIN = new float[BANDS * 2 * BANDS];

    /**
     * The real parts of the synthesis modulation {@code exp(i pi (2 k + 1)(2 j - 255) / 256) / 64}, at
     * {@code 64 j + k}.
     */
    private static final float[] SYNTHESIS_COS = new float[2 * BANDS * BANDS];

    /**
     * The imaginary parts of the synthesis modulation.
     */
    private static final float[] SYNTHESIS_SIN = new float[2 * BANDS * BANDS];

    static {
        for (var k = 0; k < BANDS; k++) {
            for (var j = 0; j < 2 * BANDS; j++) {
                var angle = Math.PI * (k + 0.5) * (j - 0.5) / BANDS;
                ANALYSIS_COS[2 * BANDS * k + j] = (float) StrictMath.cos(angle);
                ANALYSIS_SIN[2 * BANDS * k + j] = (float) StrictMath.sin(angle);
                var synthesis = Math.PI / (4 * BANDS) * (2 * k + 1) * (2 * j - 4 * BANDS + 1);
                SYNTHESIS_COS[BANDS * j + k] = (float) (StrictMath.cos(synthesis) / BANDS);
                SYNTHESIS_SIN[BANDS * j + k] = (float) (StrictMath.sin(synthesis) / BANDS);
            }
        }
    }

    /**
     * Prevents instantiation.
     */
    private ComplexQmf() {
        throw new AssertionError();
    }

    /**
     * The analysis filter bank of one channel (clause 7.2). Instances are mutable and not thread-safe.
     */
    public static final class Analysis {
        /**
         * The state {@code qana_filt}: the latest 640 samples, newest first.
         */
        private final float[] state = new float[LENGTH];

        /**
         * The windowed sums {@code u}.
         */
        private final float[] sums = new float[2 * BANDS];

        /**
         * Analyses 64 samples into one time slot.
         *
         * @param pcm the samples
         * @param offset the index of the first sample
         * @param real receives the real parts of the 64 subband samples at {@code at}
         * @param imaginary receives the imaginary parts
         * @param at the index of the first subband sample
         */
        public void analyse(float[] pcm, int offset, float[] real, float[] imaginary, int at) {
            System.arraycopy(state, 0, state, BANDS, LENGTH - BANDS);
            for (var j = 0; j < BANDS; j++) {
                state[j] = pcm[offset + BANDS - 1 - j];
            }
            var window = ObjectAudioTables.WINDOW;
            for (var j = 0; j < 2 * BANDS; j++) {
                var sum = 0.0f;
                for (var k = j; k < LENGTH; k += 2 * BANDS) {
                    sum += state[k] * window[k];
                }
                sums[j] = sum;
            }
            for (var k = 0; k < BANDS; k++) {
                var base = 2 * BANDS * k;
                var re = 0.0f;
                var im = 0.0f;
                for (var j = 0; j < 2 * BANDS; j++) {
                    re += sums[j] * ANALYSIS_COS[base + j];
                    im += sums[j] * ANALYSIS_SIN[base + j];
                }
                real[at + k] = re;
                imaginary[at + k] = im;
            }
        }

        /**
         * Clears the state, as before the first sample.
         */
        public void reset() {
            Arrays.fill(state, 0);
        }
    }

    /**
     * The synthesis filter bank of one channel (clause 7.3). Instances are mutable and not thread-safe.
     */
    public static final class Synthesis {
        /**
         * The state {@code qsyn_filt}: the latest 1280 modulated samples, newest first.
         */
        private final float[] state = new float[2 * LENGTH];

        /**
         * Synthesizes 64 samples from one time slot.
         *
         * @param real the real parts of the 64 subband samples, from {@code at}
         * @param imaginary the imaginary parts
         * @param at the index of the first subband sample
         * @param pcm receives the samples
         * @param offset the index of the first sample
         */
        public void synthesize(float[] real, float[] imaginary, int at, float[] pcm, int offset) {
            System.arraycopy(state, 0, state, 2 * BANDS, 2 * LENGTH - 2 * BANDS);
            for (var j = 0; j < 2 * BANDS; j++) {
                var base = BANDS * j;
                var sum = 0.0f;
                for (var k = 0; k < BANDS; k++) {
                    sum += real[at + k] * SYNTHESIS_COS[base + k] - imaginary[at + k] * SYNTHESIS_SIN[base + k];
                }
                state[j] = sum;
            }
            var window = ObjectAudioTables.WINDOW;
            for (var t = 0; t < BANDS; t++) {
                var sum = 0.0f;
                for (var j = 0; j < LENGTH / (2 * BANDS); j++) {
                    sum += state[4 * BANDS * j + t] * window[2 * BANDS * j + t]
                            + state[4 * BANDS * j + 3 * BANDS + t] * window[2 * BANDS * j + BANDS + t];
                }
                pcm[offset + t] = sum;
            }
        }

        /**
         * Clears the state, as before the first slot.
         */
        public void reset() {
            Arrays.fill(state, 0);
        }
    }
}

/* Ports libopus 1.6.1 (dnn/osce.c and dnn/osce_features.c with ENABLE_OSCE_BWE, dnn/osce_structs.h,
   dnn/osce_config.h, the bandwidth extension of silk/dec_API.c). Copyright Amazon; BSD 3-Clause License.
   Modified for Smalt. */
package com.github.auties00.smalt.audio.opus.internal.dnn;

import com.github.auties00.smalt.audio.opus.internal.celt.MathOps;

import java.util.Arrays;

/**
 * Extends 16 kHz SILK speech to a 48 kHz fullband signal with the blind bandwidth extension of the Opus Speech
 * Coding Enhancement of libopus 1.6.1 ({@code silk_OSCE_BWE_struct}, {@code ENABLE_OSCE_BWE}): the BBWENet network
 * predicts, from a log spectrum and the instantaneous frequencies of the decoded signal, the adaptive filters and
 * temporal shapers of a signal path that upsamples by 2 and then by 1.5, generating the missing band through
 * non-linear activations between the stages.
 *
 * <p>One instance serves one SILK channel and processes 10 or 20 ms frames; its output lags the plain resampler's
 * by {@value #OUTPUT_DELAY} samples at 48 kHz. The output is bit-identical to the generic C build of libopus 1.6.1.
 * Instances are not thread-safe.
 */
public final class OsceBwe {
    /**
     * The delay of the extended signal at 48 kHz ({@code OSCE_BWE_OUTPUT_DELAY}).
     */
    public static final int OUTPUT_DELAY = 21;

    /**
     * A SILK-only frame resampled to the output rate ({@code OSCE_MODE_SILK_ONLY}).
     */
    public static final int MODE_SILK_ONLY = 1000;

    /**
     * A hybrid frame ({@code OSCE_MODE_HYBRID}).
     */
    public static final int MODE_HYBRID = 1001;

    /**
     * A CELT-only frame ({@code OSCE_MODE_CELT_ONLY}).
     */
    public static final int MODE_CELT_ONLY = 1002;

    /**
     * A 16 kHz SILK frame extended to 48 kHz by this network ({@code OSCE_MODE_SILK_BBWE}).
     */
    public static final int MODE_SILK_BBWE = 1003;

    private static final int HALF_WINDOW_SIZE = 160;
    private static final int WINDOW_SIZE = 2 * HALF_WINDOW_SIZE;
    private static final int MAX_INSTAFREQ_BIN = 40;
    private static final int NUM_BANDS = 32;
    private static final int FEATURE_DIM = BbwenetModel.BBWENET_FEATURE_DIM;
    private static final int SPEC_NUM_FREQS = 161;
    private static final int COND_DIM = BbwenetModel.BBWENET_COND_DIM;
    private static final int FRAME_SIZE16 = BbwenetModel.BBWENET_FRAME_SIZE16;

    /**
     * The delay line of the 3/2 interpolator ({@code DELAY_SAMPLES}).
     */
    private static final int DELAY_SAMPLES = 8;

    private static final int[] CENTER_BINS = {
        0, 5, 10, 15, 20, 25, 30, 35, 40, 45, 50, 55, 60, 65, 70, 75, 80, 85, 90, 95, 100, 105, 110, 115, 120, 125,
        130, 135, 140, 145, 150, 160
    };

    // The C table holds double literals converted to float.
    private static final float[] BAND_WEIGHTS = {
        (float) 0.333333333, (float) 0.200000000, (float) 0.200000000, (float) 0.200000000,
        (float) 0.200000000, (float) 0.200000000, (float) 0.200000000, (float) 0.200000000,
        (float) 0.200000000, (float) 0.200000000, (float) 0.200000000, (float) 0.200000000,
        (float) 0.200000000, (float) 0.200000000, (float) 0.200000000, (float) 0.200000000,
        (float) 0.200000000, (float) 0.200000000, (float) 0.200000000, (float) 0.200000000,
        (float) 0.200000000, (float) 0.200000000, (float) 0.200000000, (float) 0.200000000,
        (float) 0.200000000, (float) 0.200000000, (float) 0.200000000, (float) 0.200000000,
        (float) 0.200000000, (float) 0.200000000, (float) 0.133333333, (float) 0.181818182
    };

    private static final float[] HQ_2X_EVEN = {(float) 0.026641845703125, (float) 0.228668212890625,
            (float) -0.4036407470703125};
    private static final float[] HQ_2X_ODD = {(float) 0.104583740234375, (float) 0.3932037353515625,
            (float) -0.152496337890625};

    private static final float[] FRAC_01_24 = {
        (float) 0.00576782, (float) -0.01831055, (float) 0.01882935, (float) 0.9328308,
        (float) 0.09143066, (float) -0.04196167, (float) 0.01296997, (float) -0.00140381
    };

    private static final float[] FRAC_17_24 = {
        (float) -3.14331055e-03, (float) 2.73437500e-02, (float) -1.06414795e-01, (float) 3.64685059e-01,
        (float) 8.03863525e-01, (float) -1.02233887e-01, (float) 1.61437988e-02, (float) -1.22070312e-04
    };

    private static final float[] FRAC_09_24 = {
        (float) -0.00146484, (float) 0.02313232, (float) -0.12072754, (float) 0.7315979,
        (float) 0.4621277, (float) -0.12075806, (float) 0.0295105, (float) -0.00326538
    };

    /**
     * The state of the two resamplers of one channel of the signal path ({@code resamp_state}).
     */
    private static final class ResampState {
        final float[] upsampEven = new float[3];
        final float[] upsampOdd = new float[3];
        final float[] interpolBuffer = new float[DELAY_SAMPLES];

        void reset() {
            Arrays.fill(upsampEven, 0);
            Arrays.fill(upsampOdd, 0);
            Arrays.fill(interpolBuffer, 0);
        }
    }

    private final Nnet nnet = new Nnet();
    private final NnDsp dsp = new NnDsp(nnet);
    private final Freq freq = new Freq();
    private BbwenetModel model;
    private final float[] window16 = new float[BbwenetModel.BBWENET_AF1_OVERLAP_SIZE];
    private final float[] window32 = new float[BbwenetModel.BBWENET_AF2_OVERLAP_SIZE];
    private final float[] window48 = new float[BbwenetModel.BBWENET_AF3_OVERLAP_SIZE];

    private final float[] signalHistory = new float[HALF_WINDOW_SIZE];
    private final float[] lastSpec = new float[2 * MAX_INSTAFREQ_BIN + 2];
    private final float[] featureNetConv1State = new float[BbwenetModel.BBWENET_FNET_CONV1_STATE_SIZE];
    private final float[] featureNetConv2State = new float[BbwenetModel.BBWENET_FNET_CONV2_STATE_SIZE];
    private final float[] featureNetGruState = new float[BbwenetModel.BBWENET_FNET_GRU_STATE_SIZE];
    private final short[] outputBuffer = new short[OUTPUT_DELAY];
    private final NnDsp.AdaConvState af1State = new NnDsp.AdaConvState();
    private final NnDsp.AdaConvState af2State = new NnDsp.AdaConvState();
    private final NnDsp.AdaConvState af3State = new NnDsp.AdaConvState();
    private final NnDsp.AdaShapeState tdshape1State = new NnDsp.AdaShapeState();
    private final NnDsp.AdaShapeState tdshape2State = new NnDsp.AdaShapeState();
    private final ResampState[] resamplerState = {new ResampState(), new ResampState(), new ResampState()};

    private final float[] inBuffer = new float[2 * HALF_WINDOW_SIZE];
    private final float[] outBuffer = new float[3 * 2 * HALF_WINDOW_SIZE];
    private final float[] features = new float[2 * FEATURE_DIM];
    private final float[] fftBuffer = new float[2 * Freq.FREQ_SIZE];
    private final float[] spec = new float[2 * MAX_INSTAFREQ_BIN + 2];
    private final float[] buffer = new float[WINDOW_SIZE];
    private final float[] magSpec = new float[SPEC_NUM_FREQS];
    private final float[] latentFeatures = new float[4 * COND_DIM];
    private final float[] netInput = new float[4 * BbwenetModel.BBWENET_FNET_GRU_STATE_SIZE];
    private final float[] netOutput = new float[4 * BbwenetModel.BBWENET_FNET_GRU_STATE_SIZE];
    private final float[] xBuffer1 = new float[3 * 3 * 4 * 3 * FRAME_SIZE16];
    private final float[] xBuffer2 = new float[3 * 3 * 4 * 3 * FRAME_SIZE16];
    private final float[] resampBuffer = new float[8 * FRAME_SIZE16 + DELAY_SAMPLES];
    private final float[] valinBuffer = new float[2 * BbwenetModel.BBWENET_TDSHAPE2_FRAME_SIZE];

    /**
     * Constructs an extension in its reset state.
     */
    public OsceBwe() {
        NnDsp.computeOverlapWindow(window16, BbwenetModel.BBWENET_AF1_OVERLAP_SIZE);
        NnDsp.computeOverlapWindow(window32, BbwenetModel.BBWENET_AF2_OVERLAP_SIZE);
        NnDsp.computeOverlapWindow(window48, BbwenetModel.BBWENET_AF3_OVERLAP_SIZE);
        reset();
    }

    /**
     * Clears the feature and network state ({@code osce_bwe_reset}).
     */
    public void reset() {
        Arrays.fill(signalHistory, 0);
        Arrays.fill(lastSpec, 0);
        // libopus starts the instantaneous frequencies from a spectrum of 1e-9 as its training code does
        for (var k = 0; k <= MAX_INSTAFREQ_BIN; k++) {
            lastSpec[2 * k] = (float) 1e-9;
        }
        Arrays.fill(featureNetConv1State, 0);
        Arrays.fill(featureNetConv2State, 0);
        Arrays.fill(featureNetGruState, 0);
        Arrays.fill(outputBuffer, (short) 0);
        af1State.reset();
        af2State.reset();
        af3State.reset();
        tdshape1State.reset();
        tdshape2State.reset();
        for (var state : resamplerState) {
            state.reset();
        }
    }

    /**
     * Extends one decoded frame to 48 kHz ({@code osce_bwe}).
     *
     * @param xq48 receives {@code 3 * xq16Len} samples
     * @param xq48Offset the index of the first output sample
     * @param xq16 the decoded samples at 16 kHz
     * @param xq16Offset the index of the first input sample
     * @param xq16Len the number of input samples, 160 or 320
     */
    public void process(short[] xq48, int xq48Offset, short[] xq16, int xq16Offset, int xq16Len) {
        var numFrames = xq16Len / 160;
        for (var i = 0; i < xq16Len; i++) {
            inBuffer[i] = ((float) xq16[xq16Offset + i]) * (1.f / 32768.f);
        }
        calculateFeatures(xq16, xq16Offset, xq16Len);
        processFrames(numFrames);
        System.arraycopy(outputBuffer, 0, xq48, xq48Offset, OUTPUT_DELAY);
        for (var i = 0; i < 3 * xq16Len - OUTPUT_DELAY; i++) {
            xq48[xq48Offset + i + OUTPUT_DELAY] = clip(outBuffer[i]);
        }
        for (var i = 0; i < OUTPUT_DELAY; i++) {
            outputBuffer[i] = clip(outBuffer[3 * xq16Len - OUTPUT_DELAY + i]);
        }
    }

    /**
     * Scales a sample to 16 bits, clipped to {@code [-32767, 32767]} and rounded to nearest even.
     */
    private static short clip(float x) {
        var tmp = 32768.f * x;
        if (tmp > 32767.f) {
            tmp = 32767.f;
        }
        if (tmp < -32767.f) {
            tmp = -32767.f;
        }
        return (short) MathOps.float2int(tmp);
    }

    /**
     * Cross-fades the first 10 ms of two 48 kHz signals with the rising half of the OSCE window interpolated to
     * 48 kHz ({@code osce_bwe_cross_fade_10ms}).
     *
     * @param fadeIn the fading-in signal, which receives the cross-fade
     * @param fadeInOffset the index of its first sample
     * @param fadeOut the fading-out signal
     * @param fadeOutOffset the index of its first sample
     */
    public static void crossFade10ms(short[] fadeIn, int fadeInOffset, short[] fadeOut, int fadeOutOffset) {
        var window = Osce.WINDOW;
        var f = 1.f / 3;
        for (var i = 0; i < 160; i++) {
            var diff = i == 159 ? 0.f : window[i + 1] - window[i];
            var wCurr = window[i];
            for (var k = 0; k < 3; k++) {
                var in = fadeInOffset + 3 * i + k;
                var mixed = wCurr * fadeIn[in] + (1.f - wCurr) * fadeOut[fadeOutOffset + 3 * i + k];
                fadeIn[in] = (short) (int) (mixed + 0.5);
                wCurr += diff * f;
            }
        }
    }

    /**
     * Computes the 114 features of each 10 ms frame: a 32-band log magnitude spectrum and the instantaneous
     * frequencies of the first 41 bins as cosine and sine ({@code osce_bwe_calculate_features}).
     */
    private void calculateFeatures(short[] xq, int xqOffset, int numSamples) {
        var numFrames = numSamples / HALF_WINDOW_SIZE;
        for (var frame = 0; frame < numFrames; frame++) {
            var lmspec = frame * FEATURE_DIM;
            var instafreq = lmspec + NUM_BANDS;
            Arrays.fill(features, lmspec, lmspec + FEATURE_DIM, 0);
            System.arraycopy(signalHistory, 0, buffer, 0, HALF_WINDOW_SIZE);
            var x = xqOffset + frame * HALF_WINDOW_SIZE;
            for (var n = 0; n < HALF_WINDOW_SIZE; n++) {
                buffer[n + HALF_WINDOW_SIZE] = (float) xq[x + n] / (1 << 15);
            }
            System.arraycopy(buffer, HALF_WINDOW_SIZE, signalHistory, 0, HALF_WINDOW_SIZE);
            for (var n = 0; n < WINDOW_SIZE; n++) {
                buffer[n] *= Osce.WINDOW[n];
            }
            freq.forwardTransform(fftBuffer, buffer, 0);
            for (var k = 0; k <= MAX_INSTAFREQ_BIN; k++) {
                spec[2 * k] = (float) (WINDOW_SIZE * fftBuffer[2 * k] + 1e-9);
                spec[2 * k + 1] = WINDOW_SIZE * fftBuffer[2 * k + 1];
                var re1 = spec[2 * k];
                var im1 = spec[2 * k + 1];
                var re2 = lastSpec[2 * k];
                var im2 = lastSpec[2 * k + 1];
                var auxR = re1 * re2 + im1 * im2;
                var auxI = im1 * re2 - re1 * im2;
                var auxAbs = (float) StrictMath.sqrt(auxR * auxR + auxI * auxI);
                features[instafreq + k] = (float) (auxR / (auxAbs + 1e-9));
                features[instafreq + k + MAX_INSTAFREQ_BIN + 1] = (float) (auxI / (auxAbs + 1e-9));
            }
            for (var k = 0; k < SPEC_NUM_FREQS; k++) {
                var re = fftBuffer[2 * k];
                var im = fftBuffer[2 * k + 1];
                magSpec[k] = (float) (WINDOW_SIZE * StrictMath.sqrt(re * re + im * im));
            }
            Osce.applyFilterbank(features, lmspec, magSpec, CENTER_BINS, BAND_WEIGHTS, NUM_BANDS);
            for (var k = 0; k < NUM_BANDS; k++) {
                features[lmspec + k] = (float) StrictMath.log(features[lmspec + k] + 1e-9);
            }
            System.arraycopy(spec, 0, lastSpec, 0, 2 * MAX_INSTAFREQ_BIN + 2);
        }
    }

    /**
     * Runs the feature network: two convolutions, a transposed convolution that doubles the frame rate and a GRU
     * ({@code bbwe_feature_net}), into {@link #latentFeatures}.
     */
    private void featureNet(BbwenetModel m, int numFrames) {
        final var size = BbwenetModel.BBWENET_FNET_GRU_STATE_SIZE;
        final var stride = BbwenetModel.BBWENET_FNET_TCONV_STRIDE;
        for (var frame = 0; frame < numFrames; frame++) {
            nnet.conv1d(m.bbwenet_fnet_conv1, netOutput, frame * size, featureNetConv1State, 0, features,
                    frame * FEATURE_DIM, FEATURE_DIM, Nnet.ACTIVATION_TANH);
        }
        System.arraycopy(netOutput, 0, netInput, 0, numFrames * size);
        for (var frame = 0; frame < numFrames; frame++) {
            nnet.conv1d(m.bbwenet_fnet_conv2, netOutput, frame * size, featureNetConv2State, 0, netInput,
                    frame * size, size, Nnet.ACTIVATION_TANH);
        }
        System.arraycopy(netOutput, 0, netInput, 0, numFrames * size);
        for (var frame = 0; frame < numFrames; frame++) {
            nnet.dense(m.bbwenet_fnet_tconv, netOutput, frame * size * stride, netInput, frame * size,
                    Nnet.ACTIVATION_TANH);
        }
        System.arraycopy(netOutput, 0, netInput, 0, numFrames * size * stride);
        for (var s = 0; s < stride * numFrames; s++) {
            nnet.gru(m.bbwenet_fnet_gru_input, m.bbwenet_fnet_gru_recurrent, featureNetGruState, 0, netInput,
                    s * size);
            System.arraycopy(featureNetGruState, 0, latentFeatures, s * size, size);
        }
    }

    /**
     * Applies {@code x * sin(log(|x|))} in place ({@code apply_valin_activation}).
     */
    private void valinActivation(float[] x, int offset, int len) {
        var y = valinBuffer;
        for (var i = 0; i < len; i++) {
            y[i] = (float) (Math.abs(x[offset + i]) + (double) 1e-6f);
        }
        for (var i = 0; i < len; i++) {
            y[i] = NnDsp.celtLog(y[i]);
        }
        for (var i = 0; i < len; i++) {
            x[offset + i] *= celtSin(y[i]);
        }
    }

    /**
     * Approximates {@code sin(pi / 2 * x)} through {@code celt_cos_norm2} ({@code celt_sin} of the float build).
     */
    private static float celtSin(float y) {
        return MathOps.celtCosNorm2((float) ((0.5f * MathOps.PI) * y - 1.0f));
    }

    /**
     * Interpolates by 3/2 with three fixed fractional-delay filters ({@code interpol_3_2}); the output may be the
     * input.
     */
    private void interpol32(ResampState state, float[] xOut, int xOutOffset, float[] xIn, int xInOffset,
                            int numSamples) {
        var b = resampBuffer;
        System.arraycopy(state.interpolBuffer, 0, b, 0, DELAY_SAMPLES);
        System.arraycopy(xIn, xInOffset, b, DELAY_SAMPLES, numSamples);
        var out = xOutOffset;
        for (var s = 0; s < numSamples; s += 2) {
            xOut[out++] = b[s] * FRAC_01_24[0] + b[s + 1] * FRAC_01_24[1] + b[s + 2] * FRAC_01_24[2]
                    + b[s + 3] * FRAC_01_24[3] + b[s + 4] * FRAC_01_24[4] + b[s + 5] * FRAC_01_24[5]
                    + b[s + 6] * FRAC_01_24[6] + b[s + 7] * FRAC_01_24[7];
            xOut[out++] = b[s] * FRAC_17_24[0] + b[s + 1] * FRAC_17_24[1] + b[s + 2] * FRAC_17_24[2]
                    + b[s + 3] * FRAC_17_24[3] + b[s + 4] * FRAC_17_24[4] + b[s + 5] * FRAC_17_24[5]
                    + b[s + 6] * FRAC_17_24[6] + b[s + 7] * FRAC_17_24[7];
            xOut[out++] = b[s + 1] * FRAC_09_24[0] + b[s + 2] * FRAC_09_24[1] + b[s + 3] * FRAC_09_24[2]
                    + b[s + 4] * FRAC_09_24[3] + b[s + 5] * FRAC_09_24[4] + b[s + 6] * FRAC_09_24[5]
                    + b[s + 7] * FRAC_09_24[6] + b[s + 8] * FRAC_09_24[7];
        }
        System.arraycopy(b, numSamples, state.interpolBuffer, 0, DELAY_SAMPLES);
    }

    /**
     * Upsamples by 2 with the third-order all-pass polyphase filters of the SILK resampler, in float
     * ({@code upsamp_2x}); the output may not overlap the input.
     */
    private static void upsamp2x(ResampState state, float[] xOut, int xOutOffset, float[] xIn, int xInOffset,
                                 int numSamples) {
        var even = state.upsampEven;
        var odd = state.upsampOdd;
        for (var k = 0; k < numSamples; k++) {
            var x = xIn[xInOffset + k];
            xOut[xOutOffset + 2 * k] = allpass(even, HQ_2X_EVEN, x);
            xOut[xOutOffset + 2 * k + 1] = allpass(odd, HQ_2X_ODD, x);
        }
    }

    /**
     * Runs one sample through three cascaded first-order all-pass sections.
     */
    private static float allpass(float[] s, float[] c, float x) {
        var y = x - s[0];
        var t = y * c[0];
        var tmp1 = s[0] + t;
        s[0] = x + t;
        y = tmp1 - s[1];
        t = y * c[1];
        var tmp2 = s[1] + t;
        s[1] = tmp1 + t;
        y = tmp2 - s[2];
        t = y * (1 + c[2]);
        var tmp3 = s[2] + t;
        s[2] = tmp2 + t;
        return tmp3;
    }

    /**
     * Runs BBWENet on {@link #inBuffer} into {@link #outBuffer} ({@code bbwenet_process_frames}).
     */
    private void processFrames(int numFrames) {
        var m = model == null ? (model = BbwenetModel.get()) : model;
        var numSubframes = 2 * numFrames;
        var x1 = xBuffer1;
        var x2 = xBuffer2;
        featureNet(m, numFrames);
        final var af1Frame = BbwenetModel.BBWENET_AF1_FRAME_SIZE;
        final var af1Out = BbwenetModel.BBWENET_AF1_OUT_CHANNELS;
        for (var s = 0; s < numSubframes; s++) {
            dsp.adaconv(af1State, x1, s * af1Frame * af1Out, inBuffer, s * af1Frame, latentFeatures, s * COND_DIM,
                    m.bbwenet_af1_kernel, m.bbwenet_af1_gain, af1Frame, BbwenetModel.BBWENET_AF1_OVERLAP_SIZE,
                    BbwenetModel.BBWENET_AF1_IN_CHANNELS, af1Out, BbwenetModel.BBWENET_AF1_KERNEL_SIZE,
                    BbwenetModel.BBWENET_AF1_LEFT_PADDING, BbwenetModel.BBWENET_AF1_FILTER_GAIN_A,
                    BbwenetModel.BBWENET_AF1_FILTER_GAIN_B, window16);
        }
        final var shape1 = BbwenetModel.BBWENET_TDSHAPE1_FRAME_SIZE;
        for (var s = 0; s < numSubframes; s++) {
            for (var c = 0; c < 3; c++) {
                upsamp2x(resamplerState[c], x2, s * shape1 * af1Out + c * shape1, x1, s * af1Frame * af1Out
                        + c * af1Frame, af1Frame);
            }
            var second = s * af1Out * shape1 + shape1;
            dsp.adashape(tdshape1State, x2, second, x2, second, latentFeatures, s * COND_DIM,
                    m.bbwenet_tdshape1_alpha1_f, m.bbwenet_tdshape1_alpha1_t, m.bbwenet_tdshape1_alpha2,
                    BbwenetModel.BBWENET_TDSHAPE1_FEATURE_DIM, shape1, BbwenetModel.BBWENET_TDSHAPE1_AVG_POOL_K,
                    BbwenetModel.BBWENET_TDSHAPE1_INTERPOLATE_K);
            valinActivation(x2, s * af1Out * shape1 + 2 * shape1, shape1);
        }
        final var af2Frame = BbwenetModel.BBWENET_AF2_FRAME_SIZE;
        final var af2Out = BbwenetModel.BBWENET_AF2_OUT_CHANNELS;
        for (var s = 0; s < numSubframes; s++) {
            dsp.adaconv(af2State, x1, s * af2Frame * af2Out, x2, s * af2Frame * af1Out, latentFeatures,
                    s * COND_DIM, m.bbwenet_af2_kernel, m.bbwenet_af2_gain, af2Frame,
                    BbwenetModel.BBWENET_AF2_OVERLAP_SIZE, BbwenetModel.BBWENET_AF2_IN_CHANNELS, af2Out,
                    BbwenetModel.BBWENET_AF2_KERNEL_SIZE, BbwenetModel.BBWENET_AF2_LEFT_PADDING,
                    BbwenetModel.BBWENET_AF2_FILTER_GAIN_A, BbwenetModel.BBWENET_AF2_FILTER_GAIN_B, window32);
        }
        final var shape2 = BbwenetModel.BBWENET_TDSHAPE2_FRAME_SIZE;
        final var af3Frame = BbwenetModel.BBWENET_AF3_FRAME_SIZE;
        for (var s = 0; s < numSubframes; s++) {
            for (var c = 0; c < 3; c++) {
                interpol32(resamplerState[c], x2, s * af3Frame * af2Out + c * shape2, x1, s * shape1 * af2Out
                        + c * shape1, shape1);
            }
            var second = s * af2Out * shape2 + shape2;
            dsp.adashape(tdshape2State, x2, second, x2, second, latentFeatures, s * COND_DIM,
                    m.bbwenet_tdshape2_alpha1_f, m.bbwenet_tdshape2_alpha1_t, m.bbwenet_tdshape2_alpha2,
                    BbwenetModel.BBWENET_TDSHAPE2_FEATURE_DIM, shape2, BbwenetModel.BBWENET_TDSHAPE2_AVG_POOL_K,
                    BbwenetModel.BBWENET_TDSHAPE2_INTERPOLATE_K);
            valinActivation(x2, s * af2Out * shape2 + 2 * shape2, shape2);
        }
        for (var s = 0; s < numSubframes; s++) {
            dsp.adaconv(af3State, outBuffer, s * af3Frame, x2, s * shape2 * af2Out, latentFeatures, s * COND_DIM,
                    m.bbwenet_af3_kernel, m.bbwenet_af3_gain, af3Frame, BbwenetModel.BBWENET_AF3_OVERLAP_SIZE,
                    BbwenetModel.BBWENET_AF3_IN_CHANNELS, BbwenetModel.BBWENET_AF3_OUT_CHANNELS,
                    BbwenetModel.BBWENET_AF3_KERNEL_SIZE, BbwenetModel.BBWENET_AF3_LEFT_PADDING,
                    BbwenetModel.BBWENET_AF3_FILTER_GAIN_A, BbwenetModel.BBWENET_AF3_FILTER_GAIN_B, window48);
        }
    }
}

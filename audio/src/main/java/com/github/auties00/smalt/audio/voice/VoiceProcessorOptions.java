package com.github.auties00.smalt.audio.voice;

import com.github.auties00.smalt.internal.check.Checks;

import java.util.Objects;
import java.util.Optional;

/**
 * Holds the settings of a {@link VoiceProcessor}. Instances are immutable and thread-safe; create
 * them with {@link #builder()} or a preset such as {@link #defaults()}.
 */
public final class VoiceProcessorOptions {
    /**
     * The default sampling rate, in hertz.
     */
    private static final int DEFAULT_SAMPLE_RATE = 16_000;

    /**
     * The lowest sampling rate, in hertz.
     */
    private static final int MIN_SAMPLE_RATE = 8_000;

    /**
     * The highest sampling rate, in hertz.
     */
    private static final int MAX_SAMPLE_RATE = 384_000;

    /**
     * The largest pre-gain or post-gain factor.
     */
    private static final float MAX_GAIN = 1000.f;

    /**
     * The highest number of capture or render channels.
     */
    private static final int MAX_CHANNELS = 8;

    /**
     * The default target level, in dB below full scale.
     */
    private static final int DEFAULT_TARGET_LEVEL_DBFS = 3;

    /**
     * The default compression gain, in dB.
     */
    private static final int DEFAULT_COMPRESSION_GAIN_DB = 9;

    /**
     * The highest target level, in dB below full scale.
     */
    private static final int MAX_TARGET_LEVEL_DBFS = 31;

    /**
     * The highest compression gain, in dB.
     */
    private static final int MAX_COMPRESSION_GAIN_DB = 90;

    /**
     * The options of {@link #defaults()} and {@link #forVoip()}.
     */
    private static final VoiceProcessorOptions VOIP = new Builder().build();

    private final int captureSampleRate;

    private final int outputSampleRate;

    private final int renderSampleRate;

    private final int captureChannels;

    private final int renderChannels;

    private final boolean multichannelCapture;

    private final boolean multichannelRender;

    private final EchoCancellation echoCancellation;

    private final MobileEchoRoute mobileEchoRoute;

    private final boolean comfortNoise;

    private final NoiseSuppression noiseSuppression;

    private final GainControl gainControl;

    private final int targetLevelDbfs;

    private final int compressionGainDb;

    private final boolean limiter;

    private final AnalogGainControllerOptions analogGainController;

    private final LevelControlOptions levelControl;

    private final boolean highPassFilter;

    private final boolean highPassFilterFullBand;

    private final float preGain;

    private final float postGain;

    private final boolean voiceDetection;

    private VoiceProcessorOptions(Builder builder) {
        this.captureSampleRate = builder.captureSampleRate;
        this.outputSampleRate = builder.outputSampleRate;
        this.renderSampleRate = builder.renderSampleRate;
        this.captureChannels = builder.captureChannels;
        this.renderChannels = builder.renderChannels;
        this.multichannelCapture = builder.multichannelCapture;
        this.multichannelRender = builder.multichannelRender;
        this.echoCancellation = builder.echoCancellation;
        this.mobileEchoRoute = builder.mobileEchoRoute;
        this.comfortNoise = builder.comfortNoise;
        this.noiseSuppression = builder.noiseSuppression;
        this.gainControl = builder.gainControl;
        this.targetLevelDbfs = builder.targetLevelDbfs;
        this.compressionGainDb = builder.compressionGainDb;
        this.limiter = builder.limiter;
        this.analogGainController = builder.analogGainController;
        this.levelControl = builder.levelControl;
        this.highPassFilter = builder.highPassFilter;
        this.highPassFilterFullBand = builder.highPassFilterFullBand;
        this.preGain = builder.preGain;
        this.postGain = builder.postGain;
        this.voiceDetection = builder.voiceDetection;
    }

    /**
     * Returns the default options, the same as {@link #forVoip()}.
     *
     * @return the default options
     */
    public static VoiceProcessorOptions defaults() {
        return VOIP;
    }

    /**
     * Returns the options of a two-way voice call: 16 kHz mono, the {@link EchoCancellation#STANDARD}
     * echo canceller, noise suppression at {@link NoiseSuppression#HIGH} and no gain control.
     *
     * @apiNote Gain control is off because it changes the speech level, which a call application
     * may already manage; enable it with {@code toBuilder().gainControl(GainControl.ADAPTIVE_DIGITAL)}
     * to bring quiet and loud talkers to the same level.
     *
     * @return the voice call options
     */
    public static VoiceProcessorOptions forVoip() {
        return VOIP;
    }

    /**
     * Returns a builder initialized with {@link #defaults()}.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Returns a builder initialized with these options.
     *
     * @return a new builder
     */
    public Builder toBuilder() {
        return new Builder(this);
    }

    /**
     * {@return the sampling rate of the capture signal, the microphone audio passed to the
     * processor, in hertz: a multiple of 100 from 8000 to 384000; 16000 by default}
     *
     * <p>The capture signal is processed at 16, 32 or 48 kHz: the lowest of them that is at least
     * the lower of this rate and {@link #outputSampleRate()}, and 48 kHz above that. At 32 and 48
     * kHz the signal is split into bands of 8 kHz: the echo cancellers, the noise suppressor and the
     * gain controller of {@link #gainControl()} analyze the lowest 16 kHz band and apply their gains
     * to every band, while the high-pass filter and the level controller of {@link #levelControl()}
     * work on the full band. A stream at another rate is resampled to the processing rate and back,
     * which adds about 1 ms of delay each way.
     */
    public int captureSampleRate() {
        return captureSampleRate;
    }

    /**
     * {@return the sampling rate of the conditioned capture signal the processor returns, in
     * hertz: a multiple of 100 from 8000 to 384000; 16000 by default}
     *
     * <p>When this rate is 48 kHz and the capture signal is processed at a lower rate (see
     * {@link #captureSampleRate()}), the capture signal is also resampled straight to 48 kHz: the
     * processed bands replace it, upsampled, only when a stage that works on bands is enabled (an
     * echo canceller, noise suppression, {@link #gainControl()} or {@link #highPassFilter()}), and
     * otherwise the output is the capture signal resampled, without {@link #preGain()}, as in
     * WebRTC. The level controller of {@link #levelControl()}, {@link #postGain()} and voice
     * detection then work at 48 kHz.
     */
    public int outputSampleRate() {
        return outputSampleRate;
    }

    /**
     * {@return the sampling rate of the render signal, the audio the loudspeaker plays, in hertz:
     * a multiple of 100 from 8000 to 384000; 16000 by default}
     *
     * <p>With the {@link EchoCancellation#STANDARD} echo canceller the render signal is resampled
     * to the capture signal's processing rate; otherwise to the lowest of 16, 32 and 48 kHz that is
     * at least this rate, and 48 kHz above that.
     */
    public int renderSampleRate() {
        return renderSampleRate;
    }

    /**
     * {@return the number of channels of the capture signal, from 1 to 8; 1 by default}
     *
     * <p>With the {@link EchoCancellation#STANDARD} echo canceller and without
     * {@link #multichannelCapture()}, only the first capture channel is conditioned and the output
     * repeats it on every channel; otherwise every channel is conditioned on its own.
     */
    public int captureChannels() {
        return captureChannels;
    }

    /**
     * {@return the number of channels of the render signal, from 1 to 8; 1 by default}
     *
     * <p>Without {@link #multichannelRender()} the render channels are averaged into one before the
     * echo cancellers see them.
     */
    public int renderChannels() {
        return renderChannels;
    }

    /**
     * {@return whether the {@link EchoCancellation#STANDARD} echo canceller conditions every capture
     * channel; {@code false} by default}
     *
     * <p>The echo canceller then cancels the echo in each channel separately, which costs about one
     * mono canceller per channel. The setting applies only with {@link EchoCancellation#STANDARD};
     * the other configurations always condition every channel.
     */
    public boolean multichannelCapture() {
        return multichannelCapture;
    }

    /**
     * {@return whether the echo cancellers see every render channel instead of their average;
     * {@code false} by default}
     *
     * <p>With {@link EchoCancellation#STANDARD}, a render signal whose channels differ (true stereo
     * rather than a mono signal on several channels) is then modeled with one adaptive filter per
     * render channel, which cancels echo better when the loudspeakers play different signals. With
     * {@link EchoCancellation#MOBILE}, one canceller runs for every pair of capture and render
     * channel.
     */
    public boolean multichannelRender() {
        return multichannelRender;
    }

    /**
     * {@return the echo canceller; {@link EchoCancellation#STANDARD} by default}
     */
    public EchoCancellation echoCancellation() {
        return echoCancellation;
    }

    /**
     * {@return the loudspeaker placement the mobile echo canceller is tuned for;
     * {@link MobileEchoRoute#SPEAKERPHONE} by default}
     *
     * <p>The setting applies only when {@link #echoCancellation()} is
     * {@link EchoCancellation#MOBILE}.
     */
    public MobileEchoRoute mobileEchoRoute() {
        return mobileEchoRoute;
    }

    /**
     * {@return whether the mobile echo canceller fills the bins it suppresses with comfort noise;
     * {@code false} by default}
     *
     * <p>The setting applies only when {@link #echoCancellation()} is
     * {@link EchoCancellation#MOBILE}.
     */
    public boolean comfortNoise() {
        return comfortNoise;
    }

    /**
     * {@return the noise suppression level; {@link NoiseSuppression#HIGH} by default}
     */
    public NoiseSuppression noiseSuppression() {
        return noiseSuppression;
    }

    /**
     * {@return the gain controller of the lowest 16 kHz band; {@link GainControl#OFF} by default}
     */
    public GainControl gainControl() {
        return gainControl;
    }

    /**
     * {@return the peak level the gain controller targets, in dB below full scale from 0 to 31; 3
     * by default}
     *
     * <p>The setting applies only when {@link #gainControl()} is not {@link GainControl#OFF}.
     */
    public int targetLevelDbfs() {
        return targetLevelDbfs;
    }

    /**
     * {@return the largest gain the gain controller's compressor applies to low-level speech, in
     * dB from 0 to 90; 9 by default}
     *
     * <p>The setting applies only when {@link #gainControl()} is not {@link GainControl#OFF}.
     */
    public int compressionGainDb() {
        return compressionGainDb;
    }

    /**
     * {@return whether the gain controller limits its output so that the target level is never
     * exceeded; {@code true} by default}
     *
     * <p>The setting applies only when {@link #gainControl()} is not {@link GainControl#OFF}.
     */
    public boolean limiter() {
        return limiter;
    }

    /**
     * {@return the settings of the managed analog gain controller;
     * {@link AnalogGainControllerOptions#defaults()} by default}
     *
     * <p>The settings apply only when {@link #gainControl()} is {@link GainControl#MANAGED_ANALOG}.
     */
    public AnalogGainControllerOptions analogGainController() {
        return analogGainController;
    }

    /**
     * {@return the level controller that runs after every other stage, or an empty optional for
     * none, the default}
     */
    public Optional<LevelControlOptions> levelControl() {
        return Optional.ofNullable(levelControl);
    }

    /**
     * {@return whether the 100 Hz high-pass filter runs although no stage needs it; {@code false}
     * by default}
     *
     * <p>The filter removes the DC offset and the low-frequency rumble of the microphone. It
     * always runs with an echo canceller or noise suppression, which need it; this setting runs it
     * in the other configurations too.
     */
    public boolean highPassFilter() {
        return highPassFilter;
    }

    /**
     * {@return whether the high-pass filter works on the full band; {@code true} by default}
     *
     * <p>The full-band filter runs first, on every capture channel. Otherwise the filter runs on
     * the lowest 16 kHz band after the band split, on the channels the other stages condition.
     *
     * @implNote This implementation follows the reference: the full-band filter is designed for the rate of the
     * full-band signal, which is 48 kHz when the output is upsampled to 48 kHz (see
     * {@link #outputSampleRate()}) while the filter itself runs at the lower processing rate,
     * where its cut-off frequency is then lower.
     */
    public boolean highPassFilterFullBand() {
        return highPassFilterFullBand;
    }

    /**
     * {@return the linear gain applied to the capture signal before every other stage but the
     * full-band high-pass filter, from 0 to 1000; 1 by default}
     *
     * <p>This is the pre-amplifier of a microphone that records too quietly. The amplified signal
     * saturates at full scale. It is lost when the output is upsampled to 48 kHz without a stage
     * that works on bands (see {@link #outputSampleRate()}).
     */
    public float preGain() {
        return preGain;
    }

    /**
     * {@return the linear gain applied to the conditioned capture signal after every other
     * stage, from 0 to 1000; 1 by default}
     *
     * <p>The amplified signal saturates at full scale.
     */
    public float postGain() {
        return postGain;
    }

    /**
     * {@return whether the processor estimates the probability that the conditioned capture
     * signal holds speech; {@code false} by default}
     *
     * <p>The estimate is reported by {@link VoiceProcessor#statistics()}.
     */
    public boolean voiceDetection() {
        return voiceDetection;
    }

    @Override
    public boolean equals(Object object) {
        return object instanceof VoiceProcessorOptions that
                && captureSampleRate == that.captureSampleRate
                && outputSampleRate == that.outputSampleRate
                && renderSampleRate == that.renderSampleRate
                && captureChannels == that.captureChannels
                && renderChannels == that.renderChannels
                && multichannelCapture == that.multichannelCapture
                && multichannelRender == that.multichannelRender
                && echoCancellation == that.echoCancellation
                && mobileEchoRoute == that.mobileEchoRoute
                && comfortNoise == that.comfortNoise
                && noiseSuppression == that.noiseSuppression
                && gainControl == that.gainControl
                && targetLevelDbfs == that.targetLevelDbfs
                && compressionGainDb == that.compressionGainDb
                && limiter == that.limiter
                && analogGainController.equals(that.analogGainController)
                && Objects.equals(levelControl, that.levelControl)
                && highPassFilter == that.highPassFilter
                && highPassFilterFullBand == that.highPassFilterFullBand
                && Float.compare(preGain, that.preGain) == 0
                && Float.compare(postGain, that.postGain) == 0
                && voiceDetection == that.voiceDetection;
    }

    @Override
    public int hashCode() {
        return Objects.hash(captureSampleRate, outputSampleRate, renderSampleRate, captureChannels, renderChannels,
                multichannelCapture, multichannelRender, echoCancellation, mobileEchoRoute, comfortNoise,
                noiseSuppression, gainControl, targetLevelDbfs, compressionGainDb, limiter, analogGainController,
                levelControl, highPassFilter, highPassFilterFullBand, preGain, postGain, voiceDetection);
    }

    @Override
    public String toString() {
        return "VoiceProcessorOptions[captureSampleRate=" + captureSampleRate
                + ", outputSampleRate=" + outputSampleRate
                + ", renderSampleRate=" + renderSampleRate
                + ", captureChannels=" + captureChannels
                + ", renderChannels=" + renderChannels
                + ", multichannelCapture=" + multichannelCapture
                + ", multichannelRender=" + multichannelRender
                + ", echoCancellation=" + echoCancellation
                + ", mobileEchoRoute=" + mobileEchoRoute
                + ", comfortNoise=" + comfortNoise
                + ", noiseSuppression=" + noiseSuppression
                + ", gainControl=" + gainControl
                + ", targetLevelDbfs=" + targetLevelDbfs
                + ", compressionGainDb=" + compressionGainDb
                + ", limiter=" + limiter
                + ", analogGainController=" + analogGainController
                + ", levelControl=" + levelControl
                + ", highPassFilter=" + highPassFilter
                + ", highPassFilterFullBand=" + highPassFilterFullBand
                + ", preGain=" + preGain
                + ", postGain=" + postGain
                + ", voiceDetection=" + voiceDetection + "]";
    }

    /**
     * A builder of {@link VoiceProcessorOptions}.
     *
     * <p>Setters reject only {@code null}; {@link #build()} checks the ranges. Instances are not
     * thread-safe.
     */
    public static final class Builder {
        private int captureSampleRate;

        private int outputSampleRate;

        private int renderSampleRate;

        private int captureChannels;

        private int renderChannels;

        private boolean multichannelCapture;

        private boolean multichannelRender;

        private EchoCancellation echoCancellation;

        private MobileEchoRoute mobileEchoRoute;

        private boolean comfortNoise;

        private NoiseSuppression noiseSuppression;

        private GainControl gainControl;

        private int targetLevelDbfs;

        private int compressionGainDb;

        private boolean limiter;

        private AnalogGainControllerOptions analogGainController;

        private LevelControlOptions levelControl;

        private boolean highPassFilter;

        private boolean highPassFilterFullBand;

        private float preGain;

        private float postGain;

        private boolean voiceDetection;

        private Builder() {
            this.captureSampleRate = DEFAULT_SAMPLE_RATE;
            this.outputSampleRate = DEFAULT_SAMPLE_RATE;
            this.renderSampleRate = DEFAULT_SAMPLE_RATE;
            this.captureChannels = 1;
            this.renderChannels = 1;
            this.multichannelCapture = false;
            this.multichannelRender = false;
            this.echoCancellation = EchoCancellation.STANDARD;
            this.mobileEchoRoute = MobileEchoRoute.SPEAKERPHONE;
            this.comfortNoise = false;
            this.noiseSuppression = NoiseSuppression.HIGH;
            this.gainControl = GainControl.OFF;
            this.targetLevelDbfs = DEFAULT_TARGET_LEVEL_DBFS;
            this.compressionGainDb = DEFAULT_COMPRESSION_GAIN_DB;
            this.limiter = true;
            this.analogGainController = AnalogGainControllerOptions.defaults();
            this.levelControl = null;
            this.highPassFilter = false;
            this.highPassFilterFullBand = true;
            this.preGain = 1.f;
            this.postGain = 1.f;
            this.voiceDetection = false;
        }

        private Builder(VoiceProcessorOptions options) {
            this.captureSampleRate = options.captureSampleRate;
            this.outputSampleRate = options.outputSampleRate;
            this.renderSampleRate = options.renderSampleRate;
            this.captureChannels = options.captureChannels;
            this.renderChannels = options.renderChannels;
            this.multichannelCapture = options.multichannelCapture;
            this.multichannelRender = options.multichannelRender;
            this.echoCancellation = options.echoCancellation;
            this.mobileEchoRoute = options.mobileEchoRoute;
            this.comfortNoise = options.comfortNoise;
            this.noiseSuppression = options.noiseSuppression;
            this.gainControl = options.gainControl;
            this.targetLevelDbfs = options.targetLevelDbfs;
            this.compressionGainDb = options.compressionGainDb;
            this.limiter = options.limiter;
            this.analogGainController = options.analogGainController;
            this.levelControl = options.levelControl;
            this.highPassFilter = options.highPassFilter;
            this.highPassFilterFullBand = options.highPassFilterFullBand;
            this.preGain = options.preGain;
            this.postGain = options.postGain;
            this.voiceDetection = options.voiceDetection;
        }

        /**
         * Sets the sampling rate of the capture, output and render signals at once; see
         * {@link VoiceProcessorOptions#captureSampleRate()},
         * {@link VoiceProcessorOptions#outputSampleRate()} and
         * {@link VoiceProcessorOptions#renderSampleRate()}.
         *
         * @param sampleRate the value
         * @return this builder
         */
        public Builder sampleRate(int sampleRate) {
            this.captureSampleRate = sampleRate;
            this.outputSampleRate = sampleRate;
            this.renderSampleRate = sampleRate;
            return this;
        }

        /**
         * Sets the sampling rate of the capture signal; see
         * {@link VoiceProcessorOptions#captureSampleRate()}.
         *
         * @param captureSampleRate the value
         * @return this builder
         */
        public Builder captureSampleRate(int captureSampleRate) {
            this.captureSampleRate = captureSampleRate;
            return this;
        }

        /**
         * Sets the sampling rate of the conditioned capture signal; see
         * {@link VoiceProcessorOptions#outputSampleRate()}.
         *
         * @param outputSampleRate the value
         * @return this builder
         */
        public Builder outputSampleRate(int outputSampleRate) {
            this.outputSampleRate = outputSampleRate;
            return this;
        }

        /**
         * Sets the sampling rate of the render signal; see
         * {@link VoiceProcessorOptions#renderSampleRate()}.
         *
         * @param renderSampleRate the value
         * @return this builder
         */
        public Builder renderSampleRate(int renderSampleRate) {
            this.renderSampleRate = renderSampleRate;
            return this;
        }

        /**
         * Sets the number of capture channels; see {@link VoiceProcessorOptions#captureChannels()}.
         *
         * @param captureChannels the value
         * @return this builder
         */
        public Builder captureChannels(int captureChannels) {
            this.captureChannels = captureChannels;
            return this;
        }

        /**
         * Sets the number of render channels; see {@link VoiceProcessorOptions#renderChannels()}.
         *
         * @param renderChannels the value
         * @return this builder
         */
        public Builder renderChannels(int renderChannels) {
            this.renderChannels = renderChannels;
            return this;
        }

        /**
         * Sets whether the standard echo canceller conditions every capture channel; see
         * {@link VoiceProcessorOptions#multichannelCapture()}.
         *
         * @param multichannelCapture the value
         * @return this builder
         */
        public Builder multichannelCapture(boolean multichannelCapture) {
            this.multichannelCapture = multichannelCapture;
            return this;
        }

        /**
         * Sets whether the echo cancellers see every render channel; see
         * {@link VoiceProcessorOptions#multichannelRender()}.
         *
         * @param multichannelRender the value
         * @return this builder
         */
        public Builder multichannelRender(boolean multichannelRender) {
            this.multichannelRender = multichannelRender;
            return this;
        }

        /**
         * Sets the echo canceller; see {@link VoiceProcessorOptions#echoCancellation()}.
         *
         * @param echoCancellation the value
         * @return this builder
         */
        public Builder echoCancellation(EchoCancellation echoCancellation) {
            this.echoCancellation = Objects.requireNonNull(echoCancellation, "echoCancellation");
            return this;
        }

        /**
         * Sets the loudspeaker placement the mobile echo canceller is tuned for; see
         * {@link VoiceProcessorOptions#mobileEchoRoute()}.
         *
         * @param mobileEchoRoute the value
         * @return this builder
         */
        public Builder mobileEchoRoute(MobileEchoRoute mobileEchoRoute) {
            this.mobileEchoRoute = Objects.requireNonNull(mobileEchoRoute, "mobileEchoRoute");
            return this;
        }

        /**
         * Sets whether the mobile echo canceller generates comfort noise; see
         * {@link VoiceProcessorOptions#comfortNoise()}.
         *
         * @param comfortNoise the value
         * @return this builder
         */
        public Builder comfortNoise(boolean comfortNoise) {
            this.comfortNoise = comfortNoise;
            return this;
        }

        /**
         * Sets the noise suppression level; see {@link VoiceProcessorOptions#noiseSuppression()}.
         *
         * @param noiseSuppression the value
         * @return this builder
         */
        public Builder noiseSuppression(NoiseSuppression noiseSuppression) {
            this.noiseSuppression = Objects.requireNonNull(noiseSuppression, "noiseSuppression");
            return this;
        }

        /**
         * Sets the gain controller; see {@link VoiceProcessorOptions#gainControl()}.
         *
         * @param gainControl the value
         * @return this builder
         */
        public Builder gainControl(GainControl gainControl) {
            this.gainControl = Objects.requireNonNull(gainControl, "gainControl");
            return this;
        }

        /**
         * Sets the peak level the gain controller targets; see
         * {@link VoiceProcessorOptions#targetLevelDbfs()}.
         *
         * @param targetLevelDbfs the value
         * @return this builder
         */
        public Builder targetLevelDbfs(int targetLevelDbfs) {
            this.targetLevelDbfs = targetLevelDbfs;
            return this;
        }

        /**
         * Sets the largest gain of the gain controller's compressor; see
         * {@link VoiceProcessorOptions#compressionGainDb()}.
         *
         * @param compressionGainDb the value
         * @return this builder
         */
        public Builder compressionGainDb(int compressionGainDb) {
            this.compressionGainDb = compressionGainDb;
            return this;
        }

        /**
         * Sets whether the gain controller limits its output; see
         * {@link VoiceProcessorOptions#limiter()}.
         *
         * @param limiter the value
         * @return this builder
         */
        public Builder limiter(boolean limiter) {
            this.limiter = limiter;
            return this;
        }

        /**
         * Sets the settings of the managed analog gain controller; see
         * {@link VoiceProcessorOptions#analogGainController()}.
         *
         * @param analogGainController the value
         * @return this builder
         */
        public Builder analogGainController(AnalogGainControllerOptions analogGainController) {
            this.analogGainController = Objects.requireNonNull(analogGainController, "analogGainController");
            return this;
        }

        /**
         * Sets the level controller; see {@link VoiceProcessorOptions#levelControl()}.
         *
         * @param levelControl the value
         * @return this builder
         */
        public Builder levelControl(LevelControlOptions levelControl) {
            this.levelControl = Objects.requireNonNull(levelControl, "levelControl");
            return this;
        }

        /**
         * Removes the level controller; see {@link VoiceProcessorOptions#levelControl()}.
         *
         * @return this builder
         */
        public Builder noLevelControl() {
            this.levelControl = null;
            return this;
        }

        /**
         * Sets whether the high-pass filter always runs; see
         * {@link VoiceProcessorOptions#highPassFilter()}.
         *
         * @param highPassFilter the value
         * @return this builder
         */
        public Builder highPassFilter(boolean highPassFilter) {
            this.highPassFilter = highPassFilter;
            return this;
        }

        /**
         * Sets whether the high-pass filter works on the full band; see
         * {@link VoiceProcessorOptions#highPassFilterFullBand()}.
         *
         * @param highPassFilterFullBand the value
         * @return this builder
         */
        public Builder highPassFilterFullBand(boolean highPassFilterFullBand) {
            this.highPassFilterFullBand = highPassFilterFullBand;
            return this;
        }

        /**
         * Sets the gain applied before processing; see {@link VoiceProcessorOptions#preGain()}.
         *
         * @param preGain the value
         * @return this builder
         */
        public Builder preGain(float preGain) {
            this.preGain = preGain;
            return this;
        }

        /**
         * Sets the gain applied after processing; see {@link VoiceProcessorOptions#postGain()}.
         *
         * @param postGain the value
         * @return this builder
         */
        public Builder postGain(float postGain) {
            this.postGain = postGain;
            return this;
        }

        /**
         * Sets whether the speech probability of the output is estimated; see
         * {@link VoiceProcessorOptions#voiceDetection()}.
         *
         * @param voiceDetection the value
         * @return this builder
         */
        public Builder voiceDetection(boolean voiceDetection) {
            this.voiceDetection = voiceDetection;
            return this;
        }

        /**
         * Returns the options holding the settings of this builder.
         *
         * @return the options
         * @throws IllegalArgumentException if a sampling rate is not a multiple of 100 from 8000 to
         * 384000, either channel count is outside 1 to 8, the target level is outside 0 to 31, the
         * compression gain is outside 0 to 90, a pre-gain or post-gain is outside 0 to 1000 or NaN,
         * or the level controller recommends a microphone volume while
         * {@link VoiceProcessorOptions#gainControl()} is not {@link GainControl#OFF}
         */
        public VoiceProcessorOptions build() {
            checkSampleRate("capture", captureSampleRate);
            checkSampleRate("output", outputSampleRate);
            checkSampleRate("render", renderSampleRate);
            checkGain("pre-gain", preGain);
            checkGain("post-gain", postGain);
            Checks.inRange("capture channels", captureChannels, 1, MAX_CHANNELS);
            Checks.inRange("render channels", renderChannels, 1, MAX_CHANNELS);
            Checks.inRange("target level", targetLevelDbfs, 0, MAX_TARGET_LEVEL_DBFS);
            Checks.inRange("compression gain", compressionGainDb, 0, MAX_COMPRESSION_GAIN_DB);
            if (levelControl != null && levelControl.inputVolumeController() && gainControl != GainControl.OFF) {
                throw new IllegalArgumentException("the input volume controller of the level controller needs "
                        + "the gain control off: " + gainControl);
            }
            return new VoiceProcessorOptions(this);
        }

        /**
         * Rejects a sampling rate that is not a multiple of 100 from 8000 to 384000.
         *
         * @param name the signal, for the message
         * @param rate the sampling rate, in hertz
         * @throws IllegalArgumentException if the rate is invalid
         */
        private static void checkSampleRate(String name, int rate) {
            if (rate < MIN_SAMPLE_RATE || rate > MAX_SAMPLE_RATE || rate % 100 != 0) {
                throw new IllegalArgumentException(name + " sample rate must be a multiple of 100 from 8000 to "
                        + "384000 Hz: " + rate);
            }
        }

        /**
         * Rejects a gain factor outside {@code [0, 1000]}, or NaN.
         *
         * @param name the gain, for the message
         * @param gain the factor
         * @throws IllegalArgumentException if the factor is invalid
         */
        private static void checkGain(String name, float gain) {
            if (!(gain >= 0.f && gain <= MAX_GAIN)) {
                throw new IllegalArgumentException(name + " must be from 0 to 1000: " + gain);
            }
        }
    }
}

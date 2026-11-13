package com.github.auties00.smalt.audio.opus;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.internal.check.Checks;

import java.util.Objects;
import java.util.OptionalInt;

/**
 * Holds the settings of an {@link OpusDecoder}. Instances are immutable and thread-safe; create them
 * with {@link #builder()} or a preset such as {@link #defaults()}.
 */
public final class OpusDecoderOptions {
    /**
     * The options of {@link #defaults()}.
     */
    private static final OpusDecoderOptions DEFAULTS = new Builder().build();

    private final MediaLimits limits;

    private final int sampleRate;

    /**
     * The number of output channels, or {@code 0} for the count the source declares.
     */
    private final int channels;

    /**
     * The decoder complexity, from 0 to 10.
     */
    private final int complexity;

    /**
     * Whether wideband SILK speech is extended to fullband.
     */
    private final boolean bandwidthExtension;

    /**
     * Whether the quality extension is decoded.
     */
    private final boolean qualityExtension;

    /**
     * Whether the padding extensions are ignored.
     */
    private final boolean ignoreExtensions;

    /**
     * Whether the stereo phase inversion is disabled.
     */
    private final boolean phaseInversionDisabled;

    private OpusDecoderOptions(Builder builder) {
        this.limits = builder.limits;
        this.sampleRate = builder.sampleRate;
        this.channels = builder.channels == null ? 0 : builder.channels;
        this.complexity = builder.complexity;
        this.bandwidthExtension = builder.bandwidthExtension;
        this.qualityExtension = builder.qualityExtension;
        this.ignoreExtensions = builder.ignoreExtensions;
        this.phaseInversionDisabled = builder.phaseInversionDisabled;
    }

    /**
     * Returns the options for decoding at 48 kHz into the channel count the source declares, under
     * {@link MediaLimits#DEFAULT}.
     *
     * @return the default options
     */
    public static OpusDecoderOptions defaults() {
        return DEFAULTS;
    }

    /**
     * Returns the options for decoding at a rate into a number of channels under
     * {@link MediaLimits#DEFAULT}, the usual setup of a real-time receiver.
     *
     * @param sampleRate the output sampling rate: 8000, 12000, 16000, 24000, 48000 or 96000 Hz
     * @param channels the number of output channels: 1 or 2
     * @return the options
     * @throws IllegalArgumentException if the rate or the channel count is not supported
     */
    public static OpusDecoderOptions of(int sampleRate, int channels) {
        return new Builder().sampleRate(sampleRate).channels(channels).build();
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
     * {@return the resource bounds the channel count of the {@code OpusHead} is checked against;
     * {@link MediaLimits#DEFAULT} by default}
     */
    public MediaLimits limits() {
        return limits;
    }

    /**
     * {@return the output sampling rate: 8000, 12000, 16000, 24000, 48000 or 96000 Hz; 48000 by default}
     *
     * <p>Opus decodes natively at each of these rates, whatever rate the stream was encoded at. 96000 Hz is the rate
     * of the {@linkplain #qualityExtension() quality extension}, which a decoder at that rate always decodes; a
     * stream without the extension carries nothing above 20 kHz.
     */
    public int sampleRate() {
        return sampleRate;
    }

    /**
     * {@return the number of output channels, 1 or 2, or empty (the default) for the count the
     * track's {@code OpusHead} declares, which is stereo for a decoder created without a track}
     *
     * <p>A single mono or stereo stream decodes to another count natively; any other stream, a
     * multichannel or ambisonic one included, is mixed down to {@link
     * com.github.auties00.smalt.audio.ChannelLayout#MONO MONO} or {@link
     * com.github.auties00.smalt.audio.ChannelLayout#STEREO STEREO} by the matrices the {@link OpusDecoder}
     * class describes.
     */
    public OptionalInt channels() {
        return channels == 0 ? OptionalInt.empty() : OptionalInt.of(channels);
    }

    /**
     * {@return the decoder complexity, from 0 to 10; 0 by default}
     *
     * <p>From 0 to 4 the decoder conceals lost packets with the classic pitch-based and noise-based concealment of
     * RFC 6716. From 5 on it runs the neural networks of libopus 1.5: lost speech is concealed by the deep PLC, which
     * predicts the features of the missing frames and synthesizes them with the FARGAN vocoder, and the Deep
     * REDundancy of later packets can rebuild lost ones ({@link OpusDecoder#recover(OpusDred, int, float[], int,
     * int)}). At 6 the LACE enhancer, and from 7 the larger NoLACE enhancer, improve 20 ms frames of wideband SILK
     * speech. Each step costs more processing time than the one before; the networks load when a decoder first
     * needs them, a few megabytes in all.
     */
    public int complexity() {
        return complexity;
    }

    /**
     * {@return whether the decoder extends wideband SILK speech to fullband; false by default}
     *
     * <p>When enabled, at a {@linkplain #complexity() complexity} of 4 or more and an output rate of 48 kHz, the
     * blind bandwidth extension of libopus 1.6 (BBWENet, {@code OPUS_SET_OSCE_BWE}) synthesizes the band above
     * 8 kHz of wideband SILK-only frames and of their concealment instead of resampling them, cross-fading over
     * 10 ms when it starts or stops. Hybrid and CELT frames, other bandwidths and other output rates decode as
     * usual. The extension delays the SILK signal by 21 samples at 48 kHz, costs more processing time than NoLACE,
     * and its network loads when a decoder first extends a frame, about 1.6 megabytes.
     */
    public boolean bandwidthExtension() {
        return bandwidthExtension;
    }

    /**
     * {@return whether the decoder decodes the quality extension of libopus 1.6 (QEXT); false by default}
     *
     * <p>When enabled, the decoder decodes the extension payload of CELT frames (padding extension 124) as libopus
     * built with {@code --enable-qext} does: the refinement of the main bands and, at 48 kHz, the band from 20 to
     * 24 kHz. Such a decoder also computes the gains of the band splits as that build does, so every CELT frame,
     * with or without the extension, rounds slightly differently from the default. A decoder at a
     * {@linkplain #sampleRate() sampling rate} of 96000 Hz always decodes the extension, the band from 20 to 48 kHz
     * included. {@linkplain #ignoreExtensions() Ignoring the extensions} skips the payloads.
     */
    public boolean qualityExtension() {
        return qualityExtension;
    }

    /**
     * {@return whether the decoder ignores the padding extensions of the packets; false by default}
     *
     * <p>With the {@linkplain #qualityExtension() quality extension} the decoder then decodes only the main layer of
     * each frame, as libopus does with {@code OPUS_SET_IGNORE_EXTENSIONS}; Deep REDundancy is parsed separately and
     * is not affected.
     */
    public boolean ignoreExtensions() {
        return ignoreExtensions;
    }

    /**
     * {@return whether the decoder disables the stereo phase inversion; false by default}
     *
     * <p>A CELT encoder may code a band of a stereo frame as intensity stereo with the phase of the second channel
     * inverted, which the decoder undoes. When disabled, as with libopus {@code OPUS_SET_PHASE_INVERSION_DISABLED},
     * the decoder outputs both channels of such a band in phase: the stereo image is slightly less wide, but a
     * downmix of the two channels (by the multichannel downmix of the {@link OpusDecoder}, or later by a spatializer)
     * no longer cancels the band. A single stream decoded to one channel is decoded by a mono decoder, which never
     * inverts, as in libopus, whatever this setting.
     */
    public boolean phaseInversionDisabled() {
        return phaseInversionDisabled;
    }

    @Override
    public boolean equals(Object object) {
        return object instanceof OpusDecoderOptions that
                && limits.equals(that.limits)
                && sampleRate == that.sampleRate
                && channels == that.channels
                && complexity == that.complexity
                && bandwidthExtension == that.bandwidthExtension
                && qualityExtension == that.qualityExtension
                && ignoreExtensions == that.ignoreExtensions
                && phaseInversionDisabled == that.phaseInversionDisabled;
    }

    @Override
    public int hashCode() {
        return Objects.hash(limits, sampleRate, channels, complexity, bandwidthExtension, qualityExtension,
                ignoreExtensions, phaseInversionDisabled);
    }

    @Override
    public String toString() {
        return "OpusDecoderOptions[limits=" + limits
                + ", sampleRate=" + sampleRate
                + ", channels=" + (channels == 0 ? "source" : String.valueOf(channels))
                + ", complexity=" + complexity
                + ", bandwidthExtension=" + bandwidthExtension
                + ", qualityExtension=" + qualityExtension
                + ", ignoreExtensions=" + ignoreExtensions
                + ", phaseInversionDisabled=" + phaseInversionDisabled + "]";
    }

    /**
     * A builder of {@link OpusDecoderOptions}.
     *
     * <p>Setters reject only {@code null}; {@link #build()} checks the ranges. Instances are not
     * thread-safe.
     */
    public static final class Builder {
        private MediaLimits limits;

        private int sampleRate;

        /**
         * The number of output channels, or {@code null} for the count the source declares.
         */
        private Integer channels;

        /**
         * The decoder complexity, from 0 to 10.
         */
        private int complexity;

        /**
         * Whether wideband SILK speech is extended to fullband.
         */
        private boolean bandwidthExtension;

        /**
         * Whether the quality extension is decoded.
         */
        private boolean qualityExtension;

        /**
         * Whether the padding extensions are ignored.
         */
        private boolean ignoreExtensions;

        /**
         * Whether the stereo phase inversion is disabled.
         */
        private boolean phaseInversionDisabled;

        private Builder() {
            this.limits = MediaLimits.DEFAULT;
            this.sampleRate = 48_000;
        }

        private Builder(OpusDecoderOptions options) {
            this.limits = options.limits;
            this.sampleRate = options.sampleRate;
            this.channels = options.channels == 0 ? null : options.channels;
            this.complexity = options.complexity;
            this.bandwidthExtension = options.bandwidthExtension;
            this.qualityExtension = options.qualityExtension;
            this.ignoreExtensions = options.ignoreExtensions;
            this.phaseInversionDisabled = options.phaseInversionDisabled;
        }

        /**
         * Sets the resource bounds; see {@link OpusDecoderOptions#limits()}.
         *
         * @param limits the value
         * @return this builder
         */
        public Builder limits(MediaLimits limits) {
            this.limits = Objects.requireNonNull(limits, "limits");
            return this;
        }

        /**
         * Sets the output sampling rate; see {@link OpusDecoderOptions#sampleRate()}.
         *
         * @param sampleRate the value
         * @return this builder
         */
        public Builder sampleRate(int sampleRate) {
            this.sampleRate = sampleRate;
            return this;
        }

        /**
         * Sets the number of output channels; see {@link OpusDecoderOptions#channels()}.
         *
         * @param channels the value
         * @return this builder
         */
        public Builder channels(int channels) {
            this.channels = channels;
            return this;
        }

        /**
         * Sets the decoder complexity; see {@link OpusDecoderOptions#complexity()}.
         *
         * @param complexity the value
         * @return this builder
         */
        public Builder complexity(int complexity) {
            this.complexity = complexity;
            return this;
        }

        /**
         * Sets whether wideband SILK speech is extended to fullband; see
         * {@link OpusDecoderOptions#bandwidthExtension()}.
         *
         * @param bandwidthExtension the value
         * @return this builder
         */
        public Builder bandwidthExtension(boolean bandwidthExtension) {
            this.bandwidthExtension = bandwidthExtension;
            return this;
        }

        /**
         * Sets whether the quality extension is decoded; see {@link OpusDecoderOptions#qualityExtension()}.
         *
         * @param qualityExtension the value
         * @return this builder
         */
        public Builder qualityExtension(boolean qualityExtension) {
            this.qualityExtension = qualityExtension;
            return this;
        }

        /**
         * Sets whether the padding extensions are ignored; see {@link OpusDecoderOptions#ignoreExtensions()}.
         *
         * @param ignoreExtensions the value
         * @return this builder
         */
        public Builder ignoreExtensions(boolean ignoreExtensions) {
            this.ignoreExtensions = ignoreExtensions;
            return this;
        }

        /**
         * Sets whether the stereo phase inversion is disabled; see
         * {@link OpusDecoderOptions#phaseInversionDisabled()}.
         *
         * @param phaseInversionDisabled the value
         * @return this builder
         */
        public Builder phaseInversionDisabled(boolean phaseInversionDisabled) {
            this.phaseInversionDisabled = phaseInversionDisabled;
            return this;
        }

        /**
         * Selects the channel count the source declares; see {@link OpusDecoderOptions#channels()}.
         *
         * @return this builder
         */
        public Builder sourceChannels() {
            this.channels = null;
            return this;
        }

        /**
         * Returns the options holding the settings of this builder.
         *
         * @return the options
         * @throws IllegalArgumentException if the sampling rate is not 8000, 12000, 16000, 24000, 48000 or
         * 96000 Hz, the channel count is set to a value other than 1 or 2, or the complexity is outside 0 to 10
         */
        public OpusDecoderOptions build() {
            checkSampleRate("output sample rate", sampleRate);
            if (channels != null) {
                Checks.inRange("channel count", channels, 1, 2);
            }
            Checks.inRange("complexity", complexity, 0, 10);
            return new OpusDecoderOptions(this);
        }
    }

    /**
     * Checks that a sampling rate is one of the five rates Opus codes natively or the 96 kHz of the quality
     * extension.
     *
     * @param name the setting, for the message
     * @param sampleRate the rate in hertz
     * @throws IllegalArgumentException if the rate is not 8000, 12000, 16000, 24000, 48000 or 96000 Hz
     */
    static void checkSampleRate(String name, int sampleRate) {
        switch (sampleRate) {
            case 8_000, 12_000, 16_000, 24_000, 48_000, 96_000 -> {
            }
            default -> throw new IllegalArgumentException(name + " " + sampleRate
                    + " is not one of 8000, 12000, 16000, 24000, 48000, 96000");
        }
    }
}

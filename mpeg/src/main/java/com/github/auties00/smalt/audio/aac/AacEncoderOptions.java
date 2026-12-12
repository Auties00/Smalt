package com.github.auties00.smalt.audio.aac;

import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.aac.internal.EncoderLayout;
import com.github.auties00.smalt.audio.aac.internal.sbr.SbrEncoder;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.check.Checks;
import com.github.auties00.smalt.internal.header.AacRates;

import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;

/**
 * Holds the settings of an {@link AacEncoder}. Instances are immutable and thread-safe; create them
 * with {@link #builder()} or a preset such as {@link #defaults()}.
 */
public final class AacEncoderOptions {
    /**
     * The smallest accepted bitrate per coded channel.
     */
    private static final int MIN_CHANNEL_BITRATE = 6000;

    /**
     * The bitrates per full-band channel, in bits per second, at which the automatic bandwidth takes
     * the values of {@link #BANDWIDTHS}; it is interpolated linearly between them.
     */
    private static final int[] BANDWIDTH_RATES = {8000, 12000, 16000, 24000, 32000, 48000, 64000, 80000, 96000,
            112000, 128000};

    /**
     * The automatic bandwidth in hertz at each rate of {@link #BANDWIDTH_RATES}.
     */
    private static final int[] BANDWIDTHS = {3000, 3800, 4500, 8500, 13000, 17500, 18000, 19000, 21500, 23000,
            24000};

    /**
     * The options of {@link #defaults()}.
     */
    private static final AacEncoderOptions DEFAULTS = new Builder().build();

    private final int sampleRate;

    private final ChannelLayout layout;

    private final int bitrate;

    private final AacBitrateMode bitrateMode;

    private final int bandwidth;

    private final int frameLength;

    private final AacProfile profile;

    private final AacSignaling signaling;

    private final EncoderLayout coding;

    private final double programLoudness;

    private final double samplePeak;

    private final AacDynamicRangeProfile dynamicRangeProfile;

    private final AacDynamicRangeProfile heavyCompressionProfile;

    private final AacMixLevel centerMixLevel;

    private final AacMixLevel surroundMixLevel;

    private final boolean noiseSubstitution;

    private final boolean intensityStereo;

    private AacEncoderOptions(Builder builder, EncoderLayout coding) {
        this.sampleRate = builder.sampleRate;
        this.layout = builder.layout;
        this.bitrate = builder.bitrate;
        this.bitrateMode = builder.bitrateMode;
        this.bandwidth = builder.bandwidth;
        this.frameLength = builder.frameLength;
        this.profile = builder.profile;
        this.signaling = builder.signaling;
        this.coding = coding;
        this.programLoudness = builder.programLoudness;
        this.samplePeak = builder.samplePeak;
        this.dynamicRangeProfile = builder.dynamicRangeProfile;
        this.heavyCompressionProfile = builder.heavyCompressionProfile;
        this.centerMixLevel = builder.centerMixLevel;
        this.surroundMixLevel = builder.surroundMixLevel;
        this.noiseSubstitution = builder.noiseSubstitution;
        this.intensityStereo = builder.intensityStereo;
    }

    /**
     * Returns the default options: 48 kHz stereo at 128 kb/s, constant bitrate, with the automatic
     * bandwidth.
     *
     * @return the default options
     */
    public static AacEncoderOptions defaults() {
        return DEFAULTS;
    }

    /**
     * Returns constant bitrate options for a format and a bitrate, with the automatic bandwidth.
     *
     * @param sampleRate the sampling rate in hertz; see {@link #sampleRate()}
     * @param layout the channel layout of the input; see {@link #layout()}
     * @param bitrate the bitrate in bits per second; see {@link #bitrate()}
     * @return the options
     * @throws IllegalArgumentException if the format is not supported or the bitrate does not fit it
     */
    public static AacEncoderOptions of(int sampleRate, ChannelLayout layout, int bitrate) {
        return new Builder().format(sampleRate, layout).bitrate(bitrate).build();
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
     * {@return the sampling rate in hertz of the input and of the decoded output; 48000 by default}
     *
     * <p>With the profiles other than {@link AacProfile#HE} and {@link AacProfile#HE_V2} it is a standard AAC rate
     * from 7350 to 96000. With {@link AacProfile#HE} and
     * {@link AacProfile#HE_V2} the core runs at half this rate, which must be 8000, 11025, 12000, 16000, 22050,
     * 24000, 32000, 44100 or 48000 Hz.
     */
    public int sampleRate() {
        return sampleRate;
    }

    /**
     * {@return the audio object type produced; {@link AacProfile#LC} by default}
     */
    public AacProfile profile() {
        return profile;
    }

    /**
     * {@return how the {@code AudioSpecificConfig} of {@link AacProfile#HE} and {@link AacProfile#HE_V2} signals
     * spectral band replication and parametric stereo; {@link AacSignaling#HIERARCHICAL} by default}
     *
     * <p>It applies to these two profiles only. ADTS headers always carry the implicit form.
     */
    public AacSignaling signaling() {
        return signaling;
    }

    /**
     * {@return whether perceptual noise substitution may code noise-like bands; {@code false} by default}
     *
     * <p>When enabled, the noise-like bands of long-window frames (a spectral flatness of -8 dB or more, at least 8
     * lines wide) from a start frequency that rises with the bitrate, 4 kHz at 16 kbit/s per full-band channel to
     * 12 kHz at 64 kbit/s, are coded as the energy of noise that the decoder generates (ISO/IEC 14496-3 subclause
     * 4.6.13) instead of their quantized spectrum. Above 80 kbit/s per channel the tool is not used. It applies to
     * every profile, to the core of {@link AacProfile#HE} and {@link AacProfile#HE_V2} alike; LFE channels never use
     * it. The noise matches the band energies, not the waveform.
     *
     * <p>{@link AacProfile#USAC}, which has no perceptual noise substitution, uses its noise filling instead
     * (ISO/IEC 23003-3 subclause 7.2): the configuration enables it, the lines quantized to zero from 3.75 kHz on
     * (at 48 kHz; line 160 of a long window, 20 of a short one) are filled with noise at the root mean square level
     * they had relative to their band's quantizer step, and the bands quantized to zero entirely with noise of the
     * band's energy.
     */
    public boolean noiseSubstitution() {
        return noiseSubstitution;
    }

    /**
     * {@return whether intensity stereo may code the bands of channel pairs; {@code false} by default}
     *
     * <p>When enabled, a band of a channel pair whose two channels correlate by 0.85 or more in magnitude, from a
     * start frequency that rises with the bitrate, 6 kHz at 16 kbit/s per full-band channel to 15 kHz at 64 kbit/s, is
     * coded once, in the first channel, as the energy-preserving sum or difference of the two, and the second channel
     * as its intensity position and phase (ISO/IEC 14496-3 subclause 4.6.8.2). Above 96 kbit/s per channel, and in
     * frames where the two channels' TNS filters differ, the tool is not used. It applies to every profile with
     * channel pairs except {@link AacProfile#USAC}, which has no intensity stereo.
     */
    public boolean intensityStereo() {
        return intensityStereo;
    }

    /**
     * {@return the channel layout of the input; stereo by default}
     *
     * <p>The channels may come in any order. The layout's loudspeakers must be either those of an
     * ISO/IEC 14496-3 channel configuration (see {@link #channelConfiguration()}), or a set that a
     * program config element positions: at most one each of front center, back center and LFE, and
     * the pairs front left and right, front left and right of center (with front left and right),
     * side left and right, and back left and right, each pair complete. Its height extension adds at
     * most one each of top front center, top center, top back center and bottom front center, and the
     * complete pairs top front, top side, top back and bottom front left and right.
     * {@link AacProfile#HE_V2} takes stereo only.
     */
    public ChannelLayout layout() {
        return layout;
    }

    /**
     * {@return the ISO/IEC 14496-3 channel configuration the layout is coded with, or 0 when a
     * program config element in the {@code AudioSpecificConfig} describes it}
     *
     * <p>With {@link AacProfile#HE_V2} it is 1, the mono core of the stereo output. {@link AacProfile#USAC} codes
     * configurations 1 to 7 only, the configuration also being the {@code channelConfigurationIndex} of the
     * {@code UsacConfig}.
     *
     * <table class="striped">
     * <caption>Channel configurations and their loudspeakers</caption>
     * <thead>
     * <tr><th scope="col">Configuration</th><th scope="col">Loudspeakers</th></tr>
     * </thead>
     * <tbody>
     * <tr><td>1</td><td>front center (mono)</td></tr>
     * <tr><td>2</td><td>front left and right (stereo)</td></tr>
     * <tr><td>3</td><td>3.0: front center, left and right</td></tr>
     * <tr><td>4</td><td>4.0: front center, left and right, back center</td></tr>
     * <tr><td>5</td><td>5.0: front center, left and right, back left and right</td></tr>
     * <tr><td>6</td><td>5.1: configuration 5 and LFE</td></tr>
     * <tr><td>7</td><td>7.1 wide: configuration 6 and front left and right of center</td></tr>
     * <tr><td>11</td><td>6.1: configuration 6 and back center</td></tr>
     * <tr><td>12</td><td>7.1: configuration 6 and side left and right</td></tr>
     * <tr><td>13</td><td>22.2 (ITU-R BS.2051 sound system H), with the second LFE, the top and the
     * bottom loudspeakers</td></tr>
     * <tr><td>14</td><td>7.1 top front: configuration 6 and top front left and right</td></tr>
     * </tbody>
     * </table>
     */
    public int channelConfiguration() {
        return profile == AacProfile.HE_V2 ? 1 : coding.channelConfiguration();
    }

    /**
     * Returns how the layout is coded: its channel elements and the input channel of each coded channel.
     *
     * @return the coding of {@link #layout()}
     */
    EncoderLayout coding() {
        return coding;
    }

    /**
     * {@return the number of core samples per channel and frame, 1024 or 960; 1024 by default}
     *
     * <p>960 sets the {@code frameLengthFlag} of the {@code AudioSpecificConfig}, the frame length
     * of DAB+ and DRM broadcasts. ADTS cannot signal it, so such a stream needs a container that
     * stores the configuration. With {@link AacProfile#HE} and {@link AacProfile#HE_V2} a frame
     * covers twice as many input samples. {@link AacProfile#USAC} codes 1024-sample frames only.
     */
    public int frameLength() {
        return frameLength;
    }

    /**
     * {@return the bitrate in bits per second, from 6000 per channel to 6144 bits per channel and
     * frame (6 times the sampling rate per channel with 1024-sample frames, 6.4 times with 960);
     * 128000 by default}
     *
     * <p>With {@link AacBitrateMode#CBR} this is the exact long-term average; with
     * {@link AacBitrateMode#VBR} the nominal long-term average. With {@link AacProfile#HE} and
     * {@link AacProfile#HE_V2} it includes the spectral band replication and parametric stereo data, and
     * each element's share (a channel pair counting as two channels, an LFE element as a fifth of one)
     * must lie in the range the encoder tunes for its core rate: for a 22050 or 24000 Hz core, 8000 to
     * about 132000 bits per second for a single channel element (and for HE-AAC v2) and 16000 to about
     * 264000 for a channel pair; for a 32000 to 48000 Hz core, from 24000 and 32000; for an 8000 to
     * 12000 Hz core, single channel elements from 8000 only.
     */
    public int bitrate() {
        return bitrate;
    }

    /**
     * {@return the bitrate control; {@link AacBitrateMode#CBR} by default}
     */
    public AacBitrateMode bitrateMode() {
        return bitrateMode;
    }

    /**
     * {@return the explicit audio bandwidth in hertz, from 1 to half the sampling rate, or empty to
     * derive it from the bitrate (see {@link #effectiveBandwidth()}); empty by default}
     *
     * <p>{@link AacProfile#HE} and {@link AacProfile#HE_V2} take no explicit bandwidth.
     */
    public OptionalInt bandwidth() {
        return bandwidth == 0 ? OptionalInt.empty() : OptionalInt.of(bandwidth);
    }

    /**
     * Returns the bandwidth the encoder uses: the configured one, or the automatic choice.
     *
     * <p>The automatic bandwidth of the profiles other than {@link AacProfile#HE} and {@link AacProfile#HE_V2}
     * grows with the bitrate per full-band channel
     * from 3 kHz at 8 kbps through 13 kHz at 32 kbps and 18 kHz at 64 kbps to 24 kHz from 128 kbps,
     * and never exceeds half the sampling rate. With {@link AacProfile#HE} and {@link AacProfile#HE_V2} it is the
     * highest frequency spectral band replication reconstructs, which also grows with the bitrate.
     *
     * @return the bandwidth in hertz
     */
    public int effectiveBandwidth() {
        if (bandwidth != 0) {
            return bandwidth;
        }
        if (profile == AacProfile.HE || profile == AacProfile.HE_V2) {
            return SbrEncoder.bandwidth(sampleRate, coding, bitrate, profile == AacProfile.HE_V2);
        }
        var fullBand = Math.max(1, layout.channels() - coding.lfeChannels());
        var perChannel = bitrate / (double) fullBand;
        var chosen = BANDWIDTHS[BANDWIDTHS.length - 1];
        if (perChannel <= BANDWIDTH_RATES[0]) {
            chosen = BANDWIDTHS[0];
        } else {
            for (var i = 1; i < BANDWIDTH_RATES.length; i++) {
                if (perChannel <= BANDWIDTH_RATES[i]) {
                    var t = (perChannel - BANDWIDTH_RATES[i - 1]) / (BANDWIDTH_RATES[i] - BANDWIDTH_RATES[i - 1]);
                    chosen = (int) (BANDWIDTHS[i - 1] + t * (BANDWIDTHS[i] - BANDWIDTHS[i - 1]));
                    break;
                }
            }
        }
        return Math.min(chosen, sampleRate / 2);
    }

    /**
     * {@return the integrated loudness of the program in LKFS (ITU-R BS.1770), from -57.75 to 0, or empty when
     * undeclared; empty by default}
     *
     * <p>When present, every raw data block carries a {@code dynamic_range_info} (ISO/IEC 14496-3 subclause
     * 4.5.2.7) whose program reference level is the loudness, limited to -31.75 dB, and the first block and then one
     * block a second a {@code uniDrc()} payload (ISO/IEC 23003-4, in the fill element of ISO/IEC 14496-3 as amended
     * for MPEG-D DRC) whose {@code loudnessInfoSet()} declares it as the program loudness, so that a decoder can
     * normalize the program to its target level. It is also the level the compression profiles work around.
     * The loudness of a program is known before it is encoded only when measured beforehand, for example with a
     * loudness meter over the whole program; this encoder does not measure it.
     *
     * <p>{@link AacProfile#USAC} declares it once, in the {@code loudnessInfoSet()} of an
     * {@code ID_CONFIG_EXT_LOUDNESS_INFO} extension of its {@code UsacConfig} (ISO/IEC 23003-3 subclause 5.2), the
     * loudness metadata of xHE-AAC.
     */
    public OptionalDouble programLoudness() {
        return Double.isNaN(programLoudness) ? OptionalDouble.empty() : OptionalDouble.of(programLoudness);
    }

    /**
     * {@return the sample peak of the program in dBFS, or empty when undeclared; empty by default}
     *
     * <p>When present, the {@code loudnessInfo()} of the program declares it, with a resolution of 1/32 dB, so that
     * a decoder can keep the normalized program below full scale.
     */
    public OptionalDouble samplePeak() {
        return Double.isNaN(samplePeak) ? OptionalDouble.empty() : OptionalDouble.of(samplePeak);
    }

    /**
     * {@return the profile of the light compression gains; {@link AacDynamicRangeProfile#NONE} by default}
     *
     * <p>Other than {@link AacDynamicRangeProfile#NONE}, every raw data block carries a {@code dynamic_range_info}
     * with one gain for all its channels, in steps of 0.25 dB, which decoders apply when asked to compress the
     * dynamic range ({@link AacCompression#LIGHT} for {@link AacDecoder}).
     */
    public AacDynamicRangeProfile dynamicRangeProfile() {
        return dynamicRangeProfile;
    }

    /**
     * {@return the profile of the heavy compression value; {@link AacDynamicRangeProfile#NONE} by default}
     *
     * <p>Other than {@link AacDynamicRangeProfile#NONE}, every raw data block carries the MPEG-4 ancillary data of
     * ETSI TS 101 154 (Annex C) in a data stream element, with the compression switched on and a
     * {@code compression_value} that keeps the frame's peak below full scale, which decoders apply in their heavy
     * compression mode ({@link AacCompression#HEAVY}).
     */
    public AacDynamicRangeProfile heavyCompressionProfile() {
        return heavyCompressionProfile;
    }

    /**
     * {@return the level at which a stereo downmix mixes the center channel, or empty to declare no downmixing
     * levels; empty by default}
     *
     * <p>When present, every raw data block carries the MPEG-4 ancillary data of ETSI TS 101 154 in a data stream
     * element, with this level and {@link #surroundMixLevel()} as its downmixing levels.
     */
    public Optional<AacMixLevel> centerMixLevel() {
        return Optional.ofNullable(centerMixLevel);
    }

    /**
     * {@return the level at which a stereo downmix mixes the surround channels, or empty to declare no downmixing
     * levels; empty by default}
     */
    public Optional<AacMixLevel> surroundMixLevel() {
        return Optional.ofNullable(surroundMixLevel);
    }

    @Override
    public boolean equals(Object object) {
        return object instanceof AacEncoderOptions that
                && sampleRate == that.sampleRate
                && layout.equals(that.layout)
                && bitrate == that.bitrate
                && bitrateMode == that.bitrateMode
                && bandwidth == that.bandwidth
                && frameLength == that.frameLength
                && profile == that.profile
                && signaling == that.signaling
                && Double.compare(programLoudness, that.programLoudness) == 0
                && Double.compare(samplePeak, that.samplePeak) == 0
                && dynamicRangeProfile == that.dynamicRangeProfile
                && heavyCompressionProfile == that.heavyCompressionProfile
                && noiseSubstitution == that.noiseSubstitution
                && intensityStereo == that.intensityStereo
                && centerMixLevel == that.centerMixLevel
                && surroundMixLevel == that.surroundMixLevel;
    }

    @Override
    public int hashCode() {
        return Objects.hash(sampleRate, layout, bitrate, bitrateMode, bandwidth, frameLength, profile, signaling,
                programLoudness, samplePeak, dynamicRangeProfile, heavyCompressionProfile, noiseSubstitution,
                intensityStereo, centerMixLevel, surroundMixLevel);
    }

    @Override
    public String toString() {
        return "AacEncoderOptions[sampleRate=" + sampleRate
                + ", layout=" + layout.speakers()
                + ", bitrate=" + bitrate
                + ", bitrateMode=" + bitrateMode
                + ", bandwidth=" + (bandwidth == 0 ? "auto" : String.valueOf(bandwidth))
                + ", frameLength=" + frameLength
                + ", profile=" + profile
                + ", signaling=" + signaling
                + ", programLoudness=" + programLoudness()
                + ", samplePeak=" + samplePeak()
                + ", dynamicRangeProfile=" + dynamicRangeProfile
                + ", heavyCompressionProfile=" + heavyCompressionProfile
                + ", centerMixLevel=" + centerMixLevel()
                + ", surroundMixLevel=" + surroundMixLevel()
                + ", noiseSubstitution=" + noiseSubstitution
                + ", intensityStereo=" + intensityStereo + "]";
    }

    /**
     * A builder of {@link AacEncoderOptions}, starting from {@link AacEncoderOptions#defaults()}.
     *
     * <p>Setters reject only {@code null}; {@link #build()} checks the values. A builder may build
     * repeatedly. Instances are not thread-safe.
     */
    public static final class Builder {
        private int sampleRate;

        private ChannelLayout layout;

        private int bitrate;

        private AacBitrateMode bitrateMode;

        private int bandwidth;

        private boolean explicitBandwidth;

        private int frameLength;

        private AacProfile profile;

        private AacSignaling signaling;

        private double programLoudness;

        private double samplePeak;

        private AacDynamicRangeProfile dynamicRangeProfile;

        private AacDynamicRangeProfile heavyCompressionProfile;

        private AacMixLevel centerMixLevel;

        private AacMixLevel surroundMixLevel;

        private boolean noiseSubstitution;

        private boolean intensityStereo;

        private Builder() {
            this.sampleRate = 48_000;
            this.layout = ChannelLayout.STEREO;
            this.bitrate = 128_000;
            this.bitrateMode = AacBitrateMode.CBR;
            this.bandwidth = 0;
            this.frameLength = 1024;
            this.profile = AacProfile.LC;
            this.signaling = AacSignaling.HIERARCHICAL;
            this.programLoudness = Double.NaN;
            this.samplePeak = Double.NaN;
            this.dynamicRangeProfile = AacDynamicRangeProfile.NONE;
            this.heavyCompressionProfile = AacDynamicRangeProfile.NONE;
        }

        private Builder(AacEncoderOptions options) {
            this.sampleRate = options.sampleRate;
            this.layout = options.layout;
            this.bitrate = options.bitrate;
            this.bitrateMode = options.bitrateMode;
            this.bandwidth = options.bandwidth;
            this.explicitBandwidth = options.bandwidth != 0;
            this.frameLength = options.frameLength;
            this.profile = options.profile;
            this.signaling = options.signaling;
            this.programLoudness = options.programLoudness;
            this.samplePeak = options.samplePeak;
            this.dynamicRangeProfile = options.dynamicRangeProfile;
            this.heavyCompressionProfile = options.heavyCompressionProfile;
            this.centerMixLevel = options.centerMixLevel;
            this.surroundMixLevel = options.surroundMixLevel;
            this.noiseSubstitution = options.noiseSubstitution;
            this.intensityStereo = options.intensityStereo;
        }

        /**
         * Sets the input format; see {@link AacEncoderOptions#sampleRate()} and
         * {@link AacEncoderOptions#layout()}.
         *
         * @param sampleRate the value of {@code sampleRate()}
         * @param layout the value of {@code layout()}
         * @return this builder
         */
        public Builder format(int sampleRate, ChannelLayout layout) {
            this.layout = Objects.requireNonNull(layout, "layout");
            this.sampleRate = sampleRate;
            return this;
        }

        /**
         * Sets the bitrate; see {@link AacEncoderOptions#bitrate()}.
         *
         * @param bitrate the value
         * @return this builder
         */
        public Builder bitrate(int bitrate) {
            this.bitrate = bitrate;
            return this;
        }

        /**
         * Sets the bitrate control; see {@link AacEncoderOptions#bitrateMode()}.
         *
         * @param bitrateMode the value
         * @return this builder
         */
        public Builder bitrateMode(AacBitrateMode bitrateMode) {
            this.bitrateMode = Objects.requireNonNull(bitrateMode, "bitrateMode");
            return this;
        }

        /**
         * Sets an explicit audio bandwidth; see {@link AacEncoderOptions#bandwidth()}.
         *
         * @param bandwidth the value
         * @return this builder
         */
        public Builder bandwidth(int bandwidth) {
            this.bandwidth = bandwidth;
            this.explicitBandwidth = true;
            return this;
        }

        /**
         * Selects the bandwidth derived from the bitrate; see
         * {@link AacEncoderOptions#effectiveBandwidth()}.
         *
         * @return this builder
         */
        public Builder automaticBandwidth() {
            this.bandwidth = 0;
            this.explicitBandwidth = false;
            return this;
        }

        /**
         * Sets the frame length; see {@link AacEncoderOptions#frameLength()}.
         *
         * @param frameLength the value
         * @return this builder
         */
        public Builder frameLength(int frameLength) {
            this.frameLength = frameLength;
            return this;
        }

        /**
         * Lets perceptual noise substitution code noise-like bands; see {@link AacEncoderOptions#noiseSubstitution()}.
         *
         * @param noiseSubstitution the value
         * @return this builder
         */
        public Builder noiseSubstitution(boolean noiseSubstitution) {
            this.noiseSubstitution = noiseSubstitution;
            return this;
        }

        /**
         * Lets intensity stereo code the bands of channel pairs; see {@link AacEncoderOptions#intensityStereo()}.
         *
         * @param intensityStereo the value
         * @return this builder
         */
        public Builder intensityStereo(boolean intensityStereo) {
            this.intensityStereo = intensityStereo;
            return this;
        }

        /**
         * Sets the audio object type; see {@link AacEncoderOptions#profile()}.
         *
         * @param profile the value
         * @return this builder
         */
        public Builder profile(AacProfile profile) {
            this.profile = Objects.requireNonNull(profile, "profile");
            return this;
        }

        /**
         * Sets the signaling of HE-AAC; see {@link AacEncoderOptions#signaling()}.
         *
         * @param signaling the value
         * @return this builder
         */
        public Builder signaling(AacSignaling signaling) {
            this.signaling = Objects.requireNonNull(signaling, "signaling");
            return this;
        }

        /**
         * Declares the loudness of the program; see {@link AacEncoderOptions#programLoudness()}.
         *
         * @param lkfs the integrated loudness in LKFS
         * @return this builder
         */
        public Builder programLoudness(double lkfs) {
            this.programLoudness = lkfs;
            return this;
        }

        /**
         * Declares no program loudness, the default; see {@link AacEncoderOptions#programLoudness()}.
         *
         * @return this builder
         */
        public Builder noProgramLoudness() {
            this.programLoudness = Double.NaN;
            return this;
        }

        /**
         * Declares the sample peak of the program; see {@link AacEncoderOptions#samplePeak()}.
         *
         * @param dbfs the sample peak in dBFS
         * @return this builder
         */
        public Builder samplePeak(double dbfs) {
            this.samplePeak = dbfs;
            return this;
        }

        /**
         * Declares no sample peak, the default; see {@link AacEncoderOptions#samplePeak()}.
         *
         * @return this builder
         */
        public Builder noSamplePeak() {
            this.samplePeak = Double.NaN;
            return this;
        }

        /**
         * Sets the profile of the light compression gains; see {@link AacEncoderOptions#dynamicRangeProfile()}.
         *
         * @param profile the value
         * @return this builder
         */
        public Builder dynamicRangeProfile(AacDynamicRangeProfile profile) {
            this.dynamicRangeProfile = Objects.requireNonNull(profile, "profile");
            return this;
        }

        /**
         * Sets the profile of the heavy compression value; see {@link AacEncoderOptions#heavyCompressionProfile()}.
         *
         * @param profile the value
         * @return this builder
         */
        public Builder heavyCompressionProfile(AacDynamicRangeProfile profile) {
            this.heavyCompressionProfile = Objects.requireNonNull(profile, "profile");
            return this;
        }

        /**
         * Declares the downmixing levels; see {@link AacEncoderOptions#centerMixLevel()} and
         * {@link AacEncoderOptions#surroundMixLevel()}.
         *
         * @param center the level of the center channel
         * @param surround the level of the surround channels
         * @return this builder
         */
        public Builder downmixLevels(AacMixLevel center, AacMixLevel surround) {
            this.centerMixLevel = Objects.requireNonNull(center, "center");
            this.surroundMixLevel = Objects.requireNonNull(surround, "surround");
            return this;
        }

        /**
         * Declares no downmixing levels, the default; see {@link AacEncoderOptions#centerMixLevel()}.
         *
         * @return this builder
         */
        public Builder noDownmixLevels() {
            this.centerMixLevel = null;
            this.surroundMixLevel = null;
            return this;
        }

        /**
         * Returns the options holding the settings of this builder.
         *
         * @return the options
         * @throws IllegalArgumentException if the sampling rate, the layout or the frame length is not
         * supported by the profile, the bitrate or the bandwidth does not fit the format, the program loudness is
         * outside [-57.75, 0] or the sample peak outside [-107.96875, 20] dBFS, a sample peak is declared without a
         * program loudness, dynamic range or downmix metadata is declared for USAC, or intensity stereo is enabled for
         * USAC
         */
        public AacEncoderOptions build() {
            if (!Double.isNaN(programLoudness)) {
                Checks.inRange("program loudness", programLoudness, -57.75, 0);
            }
            if (!Double.isNaN(samplePeak)) {
                if (Double.isNaN(programLoudness)) {
                    throw new IllegalArgumentException("a sample peak needs a program loudness");
                }
                Checks.inRange("sample peak", samplePeak, 20 - 4095 * 0.03125, 20);
            }
            if (profile == AacProfile.USAC && (dynamicRangeProfile != AacDynamicRangeProfile.NONE
                    || heavyCompressionProfile != AacDynamicRangeProfile.NONE || centerMixLevel != null)) {
                throw new IllegalArgumentException("the USAC encoder writes the program loudness only, no dynamic"
                        + " range or downmix metadata");
            }
            if (intensityStereo && profile == AacProfile.USAC) {
                throw new IllegalArgumentException("USAC has no intensity stereo");
            }
            if (profile == AacProfile.HE || profile == AacProfile.HE_V2) {
                return buildHighEfficiency();
            }
            if (AacRates.index(sampleRate) < 0) {
                throw new IllegalArgumentException("sampling rate " + sampleRate + " is not an AAC rate");
            }
            if (frameLength != 1024 && frameLength != 960) {
                throw new IllegalArgumentException("frame length " + frameLength + " is not 1024 or 960");
            }
            if (profile == AacProfile.USAC && frameLength != 1024) {
                throw new IllegalArgumentException("USAC codes frames of 1024 samples, not " + frameLength);
            }
            var coding = EncoderLayout.of(layout, sampleRate).orElseThrow(() -> new IllegalArgumentException(
                    "channel layout " + layout.speakers() + " is neither an AAC channel configuration nor"
                            + " expressible by a program config element"));
            if (profile == AacProfile.USAC && (coding.channelConfiguration() < 1 || coding.channelConfiguration() > 7)) {
                throw new IllegalArgumentException("USAC codes channel configurations 1 to 7, not " + layout.speakers());
            }
            var channels = layout.channels();
            var frameBits = 6144L * channels * sampleRate / frameLength;
            Checks.inRange("bitrate", (long) bitrate, (long) MIN_CHANNEL_BITRATE * channels, frameBits);
            if (explicitBandwidth) {
                Checks.inRange("bandwidth", bandwidth, 1, sampleRate / 2);
            }
            return new AacEncoderOptions(this, coding);
        }

        /**
         * Checks and returns HE-AAC options.
         *
         * @return the options
         * @throws IllegalArgumentException if the settings do not fit HE-AAC
         */
        private AacEncoderOptions buildHighEfficiency() throws MediaException.Malformed, MediaException.LimitExceeded {
            var coreRate = sampleRate / 2;
            if (sampleRate % 2 != 0 || AacRates.index(sampleRate) < 0 || AacRates.index(coreRate) < 0) {
                throw new IllegalArgumentException("sampling rate " + sampleRate + " is not twice an AAC rate");
            }
            if (frameLength != 1024 && frameLength != 960) {
                throw new IllegalArgumentException("frame length " + frameLength + " is not 1024 or 960");
            }
            if (explicitBandwidth) {
                throw new IllegalArgumentException(
                        "HE-AAC takes no explicit bandwidth: the spectral band replication tuning sets it");
            }
            var coding = EncoderLayout.of(layout, coreRate).orElseThrow(() -> new IllegalArgumentException(
                    "channel layout " + layout.speakers() + " is neither an AAC channel configuration nor"
                            + " expressible by a program config element"));
            if (profile == AacProfile.HE_V2 && coding.channelConfiguration() != 2) {
                throw new IllegalArgumentException("HE-AAC v2 codes stereo only, not " + layout.speakers());
            }
            var coreChannels = profile == AacProfile.HE_V2 ? 1 : layout.channels();
            var frameBits = 6144L * coreChannels * coreRate / frameLength;
            Checks.inRange("bitrate", (long) bitrate, 1, frameBits);
            var reason = SbrEncoder.unsupported(sampleRate, coding, bitrate, profile == AacProfile.HE_V2);
            if (reason.isPresent()) {
                throw new IllegalArgumentException(reason.get());
            }
            return new AacEncoderOptions(this, coding);
        }
    }
}

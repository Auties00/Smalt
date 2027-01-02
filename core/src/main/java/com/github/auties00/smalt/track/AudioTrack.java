package com.github.auties00.smalt.track;

import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.container.internal.Languages;

import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;

/**
 * Describes an audio elementary stream.
 *
 * <p>The {@link #skipSamples()} property carries the leading decoder output the container asks
 * players to discard, typically the encoder priming signaled by an MP4 edit list or an iTunes
 * gapless tag. Codecs that signal priming in band (Opus pre-skip) handle it themselves and leave
 * this at zero.
 *
 * <p>Instances are created with {@link #builder()} or derived from another track with
 * {@link #toBuilder()}. The codec configuration array is shared, not copied. Instances are
 * immutable and thread-safe, provided the configuration array is not modified.
 */
public final class AudioTrack implements Track {
    /**
     * The identifier carried by the track's packets.
     */
    private final int id;

    /**
     * The coding format.
     */
    private final Codec codec;

    /**
     * The unit of timestamps and durations.
     */
    private final Rational timeBase;

    /**
     * The duration in time-base units, or {@code -1}.
     */
    private final long duration;

    /**
     * Whether the duration is only what a header says.
     */
    private final boolean durationStated;

    /**
     * The out-of-band decoder configuration, or {@code null}.
     */
    private final byte[] codecConfig;

    /**
     * The ISO 639-2 language code, or {@code null}.
     */
    private final String language;

    /**
     * The BCP 47 language tag the track declares, or {@code null}.
     */
    private final String languageTag;

    /**
     * The declared sampling rate, or {@code 0}.
     */
    private final int sampleRate;

    /**
     * The declared channel layout, or {@code null}.
     */
    private final ChannelLayout layout;

    /**
     * The declared PCM sample or ADPCM code size, or {@code 0}.
     */
    private final int bitsPerSample;

    /**
     * The leading decoded samples per channel to discard.
     */
    private final long skipSamples;

    /**
     * The unit the container rounds timestamps to, or {@code null} for the time base.
     */
    private final Rational timestampPrecision;

    private AudioTrack(Builder builder) {
        this.id = builder.id;
        this.codec = builder.codec;
        this.timeBase = builder.timeBase;
        this.duration = builder.duration;
        this.durationStated = builder.durationStated;
        this.codecConfig = builder.codecConfig;
        this.language = builder.language != null ? builder.language : Languages.codeOfTag(builder.languageTag);
        this.languageTag = builder.languageTag;
        this.sampleRate = builder.sampleRate;
        this.layout = builder.layout;
        this.bitsPerSample = builder.bitsPerSample;
        this.skipSamples = builder.skipSamples;
        this.timestampPrecision = builder.timestampPrecision;
    }

    /**
     * Returns a builder of audio tracks.
     *
     * <p>The codec and the time base must be set; every other property starts at its "unknown"
     * value: identifier {@code 0}, duration {@code -1}, no configuration, language or layout,
     * sampling rate and sample size {@code 0}, and no samples to skip.
     *
     * @return the builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Returns a builder initialized with the properties of this track.
     *
     * @return the builder
     */
    public Builder toBuilder() {
        var builder = new Builder();
        builder.id = id;
        builder.codec = codec;
        builder.timeBase = timeBase;
        builder.duration = duration;
        builder.durationStated = durationStated;
        builder.codecConfig = codecConfig;
        builder.language = language;
        builder.languageTag = languageTag;
        builder.sampleRate = sampleRate;
        builder.layout = layout;
        builder.bitsPerSample = bitsPerSample;
        builder.skipSamples = skipSamples;
        builder.timestampPrecision = timestampPrecision;
        return builder;
    }

    @Override
    public int id() {
        return id;
    }

    /**
     * {@inheritDoc}
     *
     * @return the codec; its kind is {@link TrackKind#AUDIO}
     */
    @Override
    public Codec codec() {
        return codec;
    }

    @Override
    public Rational timeBase() {
        return timeBase;
    }

    @Override
    public long duration() {
        return duration;
    }

    @Override
    public boolean durationStated() {
        return durationStated;
    }

    @Override
    public Optional<byte[]> codecConfig() {
        return Optional.ofNullable(codecConfig);
    }

    @Override
    public Optional<String> language() {
        return Optional.ofNullable(language);
    }

    @Override
    public Optional<String> languageTag() {
        return languageTag != null ? Optional.of(languageTag) : Track.super.languageTag();
    }

    /**
     * Returns the sampling rate declared by the container.
     *
     * @return the rate in hertz, or {@code 0} when the decoder must take it from the bitstream
     */
    public int sampleRate() {
        return sampleRate;
    }

    /**
     * Returns the channel layout declared by the container.
     *
     * @return the layout, or empty when the decoder must take it from the bitstream
     */
    public Optional<ChannelLayout> layout() {
        return Optional.ofNullable(layout);
    }

    /**
     * Returns the declared sample size of a PCM codec, or the code size of an ADPCM codec: 2 to 5 for
     * {@link Codec#ADPCM_G726}, {@link Codec#ADPCM_G726LE} and {@link Codec#ADPCM_IMA_WAV} (whose 0 means 4), 4 for
     * {@link Codec#ADPCM_IMA_QT}, {@link Codec#ADPCM_MS} and {@link Codec#ADPCM_YAMAHA}, and for
     * {@link Codec#ADPCM_G722} the bits of each byte that carry audio, 8, 7 or 6
     * (the 64, 56 and 48 kbit/s modes; 0 also means 64 kbit/s).
     *
     * @return the size in bits, or {@code 0} when not applicable
     */
    public int bitsPerSample() {
        return bitsPerSample;
    }

    /**
     * Returns the number of leading decoded samples per channel to discard.
     *
     * @return the count, non-negative
     */
    public long skipSamples() {
        return skipSamples;
    }

    /**
     * Returns the precision of the timestamps of the track's packets: the unit the container rounds them to, which is
     * coarser than the {@link #timeBase()} they are given in when a demuxer turns stored times into samples, as that of
     * Matroska does. Two consecutive packets may then seem to be up to two such units apart, or to overlap by as much,
     * although their samples follow each other.
     *
     * @return the unit, {@link #timeBase()} unless the track was built with another
     */
    public Rational timestampPrecision() {
        return timestampPrecision == null ? timeBase : timestampPrecision;
    }

    /**
     * Compares two tracks property by property, the configuration by content.
     *
     * @param other the object to compare with
     * @return whether {@code other} is an audio track with equal properties
     */
    @Override
    public boolean equals(Object other) {
        return other == this || other instanceof AudioTrack that
                && id == that.id && codec == that.codec && timeBase.equals(that.timeBase) && duration == that.duration
                && durationStated == that.durationStated
                && Arrays.equals(codecConfig, that.codecConfig) && Objects.equals(language, that.language)
                && Objects.equals(languageTag, that.languageTag)
                && sampleRate == that.sampleRate && Objects.equals(layout, that.layout)
                && bitsPerSample == that.bitsPerSample && skipSamples == that.skipSamples
                && timestampPrecision().equals(that.timestampPrecision());
    }

    /**
     * Returns a hash code consistent with {@link #equals(Object)}.
     *
     * @return the hash code
     */
    @Override
    public int hashCode() {
        return Objects.hash(id, codec, timeBase, duration, durationStated,
                Arrays.hashCode(codecConfig), language, languageTag, sampleRate, layout,
                bitsPerSample, skipSamples, timestampPrecision());
    }

    /**
     * Returns a description of the properties, with the configuration size instead of its
     * contents.
     *
     * @return the description
     */
    @Override
    public String toString() {
        return "AudioTrack[id=" + id + ", codec=" + codec + ", timeBase=" + timeBase + ", duration=" + duration
                + (durationStated ? ", durationStated" : "")
                + ", codecConfig=" + (codecConfig == null ? "none" : codecConfig.length + " bytes")
                + ", language=" + language + ", languageTag=" + languageTag + ", sampleRate=" + sampleRate + ", layout=" + layout
                + ", bitsPerSample=" + bitsPerSample + ", skipSamples=" + skipSamples
                + (timestampPrecision == null ? "" : ", timestampPrecision=" + timestampPrecision) + "]";
    }

    /**
     * Builds {@link AudioTrack} instances.
     *
     * <p>Instances are not thread-safe; confine a builder to one thread.
     */
    public static final class Builder {
        /**
         * The identifier.
         */
        private int id;

        /**
         * The coding format, or {@code null} until set.
         */
        private Codec codec;

        /**
         * The time base, or {@code null} until set.
         */
        private Rational timeBase;

        /**
         * The duration, or {@code -1}.
         */
        private long duration = -1;

        /**
         * Whether the duration is only what a header says.
         */
        private boolean durationStated;

        /**
         * The configuration, or {@code null}.
         */
        private byte[] codecConfig;

        /**
         * The language, or {@code null}.
         */
        private String language;

        /**
         * The BCP 47 language tag, or {@code null}.
         */
        private String languageTag;

        /**
         * The sampling rate, or {@code 0}.
         */
        private int sampleRate;

        /**
         * The channel layout, or {@code null}.
         */
        private ChannelLayout layout;

        /**
         * The PCM sample or ADPCM code size, or {@code 0}.
         */
        private int bitsPerSample;

        /**
         * The samples to skip.
         */
        private long skipSamples;

        /**
         * The precision of the timestamps, or {@code null} for the time base.
         */
        private Rational timestampPrecision;

        /**
         * Constructs a builder with every property unknown.
         */
        private Builder() {
        }

        /**
         * Sets the identifier the track's packets carry.
         *
         * @param id the identifier, unique within the container
         * @return this builder
         */
        public Builder id(int id) {
            this.id = id;
            return this;
        }

        /**
         * Sets the coding format.
         *
         * @param codec the codec; its kind must be {@link TrackKind#AUDIO}
         * @return this builder
         */
        public Builder codec(Codec codec) {
            this.codec = Objects.requireNonNull(codec, "codec");
            return this;
        }

        /**
         * Sets the unit of timestamps and durations.
         *
         * @param timeBase the time base
         * @return this builder
         */
        public Builder timeBase(Rational timeBase) {
            this.timeBase = Objects.requireNonNull(timeBase, "timeBase");
            return this;
        }

        /**
         * Sets the stream duration.
         *
         * @param duration the duration in time-base units, or {@code -1} when unknown
         * @return this builder
         */
        public Builder duration(long duration) {
            this.duration = duration;
            return this;
        }

        /**
         * Sets whether the duration is only what a header says, which ends nothing; {@code false} unless set.
         *
         * @param durationStated whether nothing is left out behind the duration
         * @return this builder
         * @see Track#durationStated()
         */
        public Builder durationStated(boolean durationStated) {
            this.durationStated = durationStated;
            return this;
        }

        /**
         * Sets the out-of-band decoder configuration, in the form {@link Track} describes.
         *
         * @param codecConfig the configuration, shared and not copied, or {@code null} for none
         * @return this builder
         */
        public Builder codecConfig(byte[] codecConfig) {
            this.codecConfig = codecConfig;
            return this;
        }

        /**
         * Sets the declared language.
         *
         * @param language the ISO 639-2 language code, or {@code null} when undeclared
         * @return this builder
         */
        public Builder language(String language) {
            this.language = language;
            return this;
        }

        /**
         * Sets the declared BCP 47 language tag (RFC 5646), for a language the ISO 639-2 code of
         * {@link #language(String)} cannot express fully, such as {@code en-US} or {@code zh-Hant}. A track built
         * without a {@linkplain #language(String) language} takes the ISO 639-2 code of the tag's language.
         *
         * @param languageTag the tag, or {@code null} when undeclared
         * @return this builder
         * @throws IllegalArgumentException if the tag is not a well-formed BCP 47 language tag
         */
        public Builder languageTag(String languageTag) {
            this.languageTag = Languages.requireTag(languageTag);
            return this;
        }

        /**
         * Sets the sampling rate declared by the container.
         *
         * @param sampleRate the rate in hertz, or {@code 0} when the decoder must take it from the
         * bitstream; non-negative
         * @return this builder
         */
        public Builder sampleRate(int sampleRate) {
            this.sampleRate = sampleRate;
            return this;
        }

        /**
         * Sets the channel layout declared by the container.
         *
         * @param layout the layout, or {@code null} when the decoder must take it from the
         * bitstream
         * @return this builder
         */
        public Builder layout(ChannelLayout layout) {
            this.layout = layout;
            return this;
        }

        /**
         * Sets the declared sample size of a PCM codec, or the code size of an ADPCM codec.
         *
         * @param bitsPerSample the size in bits, or {@code 0} when not applicable; non-negative
         * @return this builder
         */
        public Builder bitsPerSample(int bitsPerSample) {
            this.bitsPerSample = bitsPerSample;
            return this;
        }

        /**
         * Sets the number of leading decoded samples per channel to discard.
         *
         * @param skipSamples the count; non-negative
         * @return this builder
         */
        public Builder skipSamples(long skipSamples) {
            this.skipSamples = skipSamples;
            return this;
        }

        /**
         * Sets the precision of the packets' timestamps; see {@link AudioTrack#timestampPrecision()}.
         *
         * @param timestampPrecision the unit the container rounds timestamps to, or {@code null} for the time base
         * @return this builder
         */
        public Builder timestampPrecision(Rational timestampPrecision) {
            this.timestampPrecision = timestampPrecision;
            return this;
        }

        /**
         * Builds the track.
         *
         * @return the track
         * @throws NullPointerException if the codec or the time base is not set
         * @throws IllegalArgumentException if the codec is not an audio codec or a numeric
         * property is negative
         */
        public AudioTrack build() {
            Objects.requireNonNull(codec, "codec");
            Objects.requireNonNull(timeBase, "timeBase");
            if (codec.kind() != TrackKind.AUDIO) {
                throw new IllegalArgumentException(codec + " is not an audio codec");
            }
            if (sampleRate < 0 || bitsPerSample < 0 || skipSamples < 0) {
                throw new IllegalArgumentException("negative audio track parameter");
            }
            return new AudioTrack(this);
        }
    }
}

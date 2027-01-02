package com.github.auties00.smalt.track;

import com.github.auties00.smalt.container.internal.Languages;

import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;

/**
 * Describes a stream this module does not decode: subtitles, timed metadata, chapters, or
 * anything else a container carries alongside audio and video.
 *
 * <p>Instances are created with {@link #builder()} or derived from another track with
 * {@link #toBuilder()}. The codec configuration array is shared, not copied. Instances are
 * immutable and thread-safe, provided the configuration array is not modified.
 */
public final class DataTrack implements Track {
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
     * The out-of-band configuration, or {@code null}.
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
     * The container's identifier for the stream type, or {@code null}.
     */
    private final String handler;

    /**
     * The container's identifier of the format of the samples, or {@code null}.
     */
    private final String format;

    /**
     * The width of the presentation region in pixels, or {@code 0}.
     */
    private final int width;

    /**
     * The height of the presentation region in pixels, or {@code 0}.
     */
    private final int height;

    private DataTrack(Builder builder) {
        this.id = builder.id;
        this.codec = builder.codec;
        this.timeBase = builder.timeBase;
        this.duration = builder.duration;
        this.durationStated = builder.durationStated;
        this.codecConfig = builder.codecConfig;
        this.language = builder.language != null ? builder.language : Languages.codeOfTag(builder.languageTag);
        this.languageTag = builder.languageTag;
        this.handler = builder.handler;
        this.format = builder.format;
        this.width = builder.width;
        this.height = builder.height;
    }

    /**
     * Returns a builder of data tracks.
     *
     * <p>The time base must be set; every other property starts at its default: codec
     * {@link Codec#DATA}, identifier {@code 0}, duration {@code -1}, and no configuration,
     * language, handler, format or size.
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
        builder.handler = handler;
        builder.format = format;
        builder.width = width;
        builder.height = height;
        return builder;
    }

    @Override
    public int id() {
        return id;
    }

    /**
     * {@inheritDoc}
     *
     * @return the codec; its kind is {@link TrackKind#DATA}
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
     * Returns the container's own identifier for the stream type, for example an MP4 handler
     * type or a Matroska codec id.
     *
     * @return the identifier, or empty when absent
     */
    public Optional<String> handler() {
        return Optional.ofNullable(handler);
    }

    /**
     * Returns the container's own identifier of the format of the samples, when the container names one apart
     * from the {@linkplain #handler() handler}: the sample entry type of an MP4 track, for example {@code gpmd}
     * (GoPro metadata), {@code camm} (camera motion metadata), {@code mebx} (QuickTime metadata), {@code mett},
     * {@code metx} or {@code urim} (ISO/IEC 14496-12 timed metadata), whose handler is usually {@code meta}.
     *
     * <p>{@link com.github.auties00.smalt.container.mp4.Mp4Muxer} writes a {@link Codec#DATA} track under the
     * sample entry this names, with the track's configuration as the entry's fields and boxes.
     *
     * @return the identifier, or empty when the container names no format apart from the handler
     */
    public Optional<String> format() {
        return Optional.ofNullable(format);
    }

    /**
     * Returns the width of the region the track is presented in, the size its positions are measured in.
     *
     * <p>An MP4 track keeps it in its track header: a 3GPP timed text box ({@code tbox}) of a track whose
     * sample entry declares no default text box is measured in this region, and a VobSub track is drawn in it.
     *
     * @return the width in pixels, or {@code 0} when the track declares no size
     */
    public int width() {
        return width;
    }

    /**
     * Returns the height of the region the track is presented in; see {@link #width()}.
     *
     * @return the height in pixels, or {@code 0} when the track declares no size
     */
    public int height() {
        return height;
    }

    /**
     * Compares two tracks property by property, the configuration by content.
     *
     * @param other the object to compare with
     * @return whether {@code other} is a data track with equal properties
     */
    @Override
    public boolean equals(Object other) {
        return other == this || other instanceof DataTrack that
                && id == that.id && codec == that.codec && timeBase.equals(that.timeBase) && duration == that.duration
                && durationStated == that.durationStated
                && Arrays.equals(codecConfig, that.codecConfig) && Objects.equals(language, that.language)
                && Objects.equals(languageTag, that.languageTag)
                && Objects.equals(handler, that.handler) && Objects.equals(format, that.format) && width == that.width && height == that.height;
    }

    /**
     * Returns a hash code consistent with {@link #equals(Object)}.
     *
     * @return the hash code
     */
    @Override
    public int hashCode() {
        return Objects.hash(id, codec, timeBase, duration, durationStated,
                Arrays.hashCode(codecConfig), language, languageTag, handler,
                format, width, height);
    }

    /**
     * Returns a description of the properties, with the configuration size instead of its
     * contents.
     *
     * @return the description
     */
    @Override
    public String toString() {
        return "DataTrack[id=" + id + ", codec=" + codec + ", timeBase=" + timeBase + ", duration=" + duration
                + (durationStated ? ", durationStated" : "")
                + ", codecConfig=" + (codecConfig == null ? "none" : codecConfig.length + " bytes")
                + ", language=" + language + ", languageTag=" + languageTag + ", handler=" + handler
                + (format != null ? ", format=" + format : "")
                + (width > 0 ? ", size=" + width + "x" + height : "") + "]";
    }

    /**
     * Builds {@link DataTrack} instances.
     *
     * <p>Instances are not thread-safe; confine a builder to one thread.
     */
    public static final class Builder {
        /**
         * The identifier.
         */
        private int id;

        /**
         * The coding format.
         */
        private Codec codec = Codec.DATA;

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
         * The container's identifier for the stream type, or {@code null}.
         */
        private String handler;

        /**
         * The format of the samples, or {@code null}.
         */
        private String format;

        /**
         * The width, or {@code 0}.
         */
        private int width;

        /**
         * The height, or {@code 0}.
         */
        private int height;

        /**
         * Constructs a builder with the default properties.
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
         * @param codec the codec; its kind must be {@link TrackKind#DATA}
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
         * Sets the out-of-band configuration.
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
         * Sets the container's own identifier for the stream type.
         *
         * @param handler the identifier, for example an MP4 handler type or a Matroska codec id,
         * or {@code null} when absent
         * @return this builder
         */
        public Builder handler(String handler) {
            this.handler = handler;
            return this;
        }

        /**
         * Sets the container's own identifier of the format of the samples; see {@link DataTrack#format()}.
         *
         * @param format the identifier, for example the sample entry type of an MP4 track, or {@code null} when
         * absent
         * @return this builder
         */
        public Builder format(String format) {
            this.format = format;
            return this;
        }

        /**
         * Sets the size of the region the track is presented in; see {@link DataTrack#width()}.
         *
         * @param width the width in pixels, from 1 to 65535
         * @param height the height in pixels, from 1 to 65535
         * @return this builder
         * @throws IllegalArgumentException if {@code width} or {@code height} is out of range
         */
        public Builder size(int width, int height) {
            if (width < 1 || width > 0xFFFF || height < 1 || height > 0xFFFF) {
                throw new IllegalArgumentException("size " + width + "x" + height + " is out of range");
            }
            this.width = width;
            this.height = height;
            return this;
        }

        /**
         * Removes the size, so that the track declares none.
         *
         * @return this builder
         */
        public Builder noSize() {
            this.width = 0;
            this.height = 0;
            return this;
        }

        /**
         * Builds the track.
         *
         * @return the track
         * @throws NullPointerException if the time base is not set
         * @throws IllegalArgumentException if the codec is not a data codec
         */
        public DataTrack build() {
            Objects.requireNonNull(timeBase, "timeBase");
            if (codec.kind() != TrackKind.DATA) {
                throw new IllegalArgumentException(codec + " is not a data codec");
            }
            return new DataTrack(this);
        }
    }
}

package com.github.auties00.smalt.subtitle;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.io.DataReferenceResolver;

import java.util.Objects;

/**
 * Holds the settings of a {@link BitmapSubtitleDecoder}: the limits of the pictures and the resolver of the images a
 * TTML document references. Instances
 * are immutable and thread-safe; create them with {@link #builder()} or take {@link #defaults()}.
 */
public final class BitmapSubtitleDecoderOptions {
    /**
     * The options of {@link #defaults()}.
     */
    private static final BitmapSubtitleDecoderOptions DEFAULTS = new Builder().build();

    private final MediaLimits limits;
    private final DataReferenceResolver images;

    private BitmapSubtitleDecoderOptions(MediaLimits limits, DataReferenceResolver images) {
        this.limits = limits;
        this.images = images;
    }

    /**
     * Returns the default options: {@link MediaLimits#defaults()} and no resolver of referenced images.
     *
     * @return the options
     */
    public static BitmapSubtitleDecoderOptions defaults() {
        return DEFAULTS;
    }

    /**
     * Returns a builder initialized with {@link #defaults()}.
     *
     * @return the builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Returns a builder initialized with these options.
     *
     * @return the builder
     */
    public Builder toBuilder() {
        return new Builder(this);
    }

    /**
     * {@return the bounds of the canvas and the pictures; {@link MediaLimits#defaults()} by default}
     */
    public MediaLimits limits() {
        return limits;
    }

    /**
     * {@return the resolver of the images a TTML document of the image profile references but neither embeds nor is
     * followed by in its packet; {@link DataReferenceResolver#none()} by default}
     *
     * <p>The other codecs do not use it.
     */
    public DataReferenceResolver images() {
        return images;
    }

    /**
     * Builds {@link BitmapSubtitleDecoderOptions}.
     *
     * <p>Setters reject {@code null}. Instances are not thread-safe.
     */
    public static final class Builder {
        private MediaLimits limits = MediaLimits.defaults();
        private DataReferenceResolver images = DataReferenceResolver.none();

        private Builder() {
        }

        private Builder(BitmapSubtitleDecoderOptions options) {
            this.limits = options.limits;
            this.images = options.images;
        }

        /**
         * Sets the limits; see {@link BitmapSubtitleDecoderOptions#limits()}.
         *
         * @param limits the value
         * @return this builder
         */
        public Builder limits(MediaLimits limits) {
            this.limits = Objects.requireNonNull(limits, "limits");
            return this;
        }

        /**
         * Sets the resolver of referenced images; see {@link BitmapSubtitleDecoderOptions#images()}.
         *
         * @param images the value
         * @return this builder
         */
        public Builder images(DataReferenceResolver images) {
            this.images = Objects.requireNonNull(images, "images");
            return this;
        }

        /**
         * Builds the options.
         *
         * @return the options
         */
        public BitmapSubtitleDecoderOptions build() {
            return new BitmapSubtitleDecoderOptions(limits, images);
        }
    }
}

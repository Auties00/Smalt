package com.github.auties00.smalt.video;

import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.internal.check.Checks;
import com.github.auties00.smalt.track.Rational;

import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * Holds the codec-independent settings of a video encoder created by {@link VideoEncoders}.
 * Instances are immutable and thread-safe; create them with {@link #builder()} or a preset such as
 * {@link #of(int, int, Rational, long)}.
 *
 * <p>Most settings are requests every codec honors as far as it can. Four name capabilities a codec may lack,
 * which {@link VideoEncoders} lists per codec and checks before it creates an encoder: the
 * {@linkplain #chromaFormat() chroma format}
 * ({@link VideoEncoders#chromaFormats(com.github.auties00.smalt.track.Codec)}), the
 * {@linkplain #quality() constant quality}
 * ({@link VideoEncoders#encodesQuality(com.github.auties00.smalt.track.Codec)}), the
 * {@linkplain #profile() profile} ({@link VideoEncoders#profiles(com.github.auties00.smalt.track.Codec)}) and
 * {@linkplain #alpha() alpha} ({@link VideoEncoders#encodesAlpha(com.github.auties00.smalt.track.Codec)}).
 *
 * @apiNote There is no {@code defaults()}, because a picture size has no sensible default. These
 * options carry what every video codec understands; a codec maps them onto its own configuration and reports the time
 * base its frames are stamped in through {@link VideoEncoder#timeBase()}, and a caller that needs a
 * codec's other parameters constructs that codec's encoder directly. The capability settings follow
 * ffmpeg's codec-independent ones: the chroma format its {@code -pix_fmt}, the quality its {@code -crf}
 * or {@code -q:v}, the profile its {@code -profile:v}.
 */
public final class VideoEncoderOptions {
    private final int width;
    private final int height;
    private final Rational frameRate;
    private final long bitrate;
    private final boolean realtime;
    private final int threads;
    private final OptionalInt keyframeInterval;
    private final boolean periodicKeyframes;

    /**
     * The color description signaled, or {@code null} for the codec's default.
     */
    private final ColorInfo color;

    private final int bitDepth;

    private final boolean alpha;

    /**
     * The sample aspect ratio signaled, or {@code null} for none.
     */
    private final Rational sampleAspectRatio;

    /**
     * The chroma format coded, or {@code null} for the codec's default.
     */
    private final ChromaFormat chromaFormat;

    private final OptionalInt quality;

    /**
     * The profile name, in lower case, or {@code null} for the codec's choice.
     */
    private final String profile;

    private VideoEncoderOptions(Builder builder) {
        this.width = builder.width;
        this.height = builder.height;
        this.frameRate = builder.frameRate;
        this.bitrate = builder.bitrate;
        this.realtime = builder.realtime;
        this.threads = builder.threads;
        this.keyframeInterval = builder.keyframeInterval;
        this.periodicKeyframes = builder.periodicKeyframes;
        this.color = builder.color;
        this.bitDepth = builder.bitDepth;
        this.alpha = builder.alpha;
        this.sampleAspectRatio = builder.sampleAspectRatio;
        this.chromaFormat = builder.chromaFormat;
        this.quality = builder.quality;
        this.profile = builder.profile;
    }

    /**
     * Returns options for a file or on-demand stream, on the default threads.
     *
     * @param width the picture width in pixels, positive
     * @param height the picture height in pixels, positive
     * @param frameRate the nominal frame rate in frames per second, positive
     * @param bitrate the target bitrate in bits per second, positive
     * @return the options
     * @throws IllegalArgumentException if a value is not positive
     */
    public static VideoEncoderOptions of(int width, int height, Rational frameRate, long bitrate) {
        return builder().size(width, height).frameRate(frameRate).bitrate(bitrate).build();
    }

    /**
     * Returns options for interactive transmission, such as a call: low delay, no reordering,
     * constant bitrate, on the default threads.
     *
     * @param width the picture width in pixels, positive
     * @param height the picture height in pixels, positive
     * @param frameRate the nominal frame rate in frames per second, positive
     * @param bitrate the target bitrate in bits per second, positive
     * @return the options
     * @throws IllegalArgumentException if a value is not positive
     */
    public static VideoEncoderOptions forRealtime(int width, int height, Rational frameRate, long bitrate) {
        return builder().size(width, height).frameRate(frameRate).bitrate(bitrate).realtime(true).build();
    }

    /**
     * Returns a builder with no picture size, frame rate or bitrate, for file use on the default
     * threads.
     *
     * @return the builder, whose {@link Builder#build()} requires the size, frame rate and bitrate
     * to be set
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
     * {@return the picture width in pixels, positive}
     */
    public int width() {
        return width;
    }

    /**
     * {@return the picture height in pixels, positive}
     */
    public int height() {
        return height;
    }

    /**
     * {@return the nominal frame rate in frames per second, positive}
     */
    public Rational frameRate() {
        return frameRate;
    }

    /**
     * {@return the target bitrate in bits per second, positive}
     *
     * <p>Each codec approximates the target, and a codec with a bounded range clamps it into that
     * range. A {@linkplain #quality() constant quality} takes its place.
     */
    public long bitrate() {
        return bitrate;
    }

    /**
     * {@return whether the encoder is tuned for interactive transmission; {@code false} by default}
     *
     * <p>Real-time tuning means low delay, no frame reordering and a constant bitrate.
     */
    public boolean realtime() {
        return realtime;
    }

    /**
     * {@return the thread count, at least 0; 0 by default}
     *
     * <p>The count follows the module's per-operation convention: 0 lets the encoder use its
     * default share of the module's helper threads, 1 keeps the work on the calling thread, and a
     * larger value allows up to that many threads.
     */
    public int threads() {
        return threads;
    }

    /**
     * {@return the most frames from one key frame to the next, positive, or empty when the codec
     * chooses the distance or {@link #periodicKeyframes()} is {@code false}; empty by default}
     *
     * <p>With an interval of {@code n} and no key frame the codec adds at a scene cut or on
     * {@link VideoEncoder#requestKeyframe()}, frame {@code k * n} is a key frame for every
     * {@code k}; an added key frame restarts the count. An intra-only codec makes every frame a key
     * frame whatever the setting.
     */
    public OptionalInt keyframeInterval() {
        return keyframeInterval;
    }

    /**
     * {@return whether the stream may have periodic key frames; {@code true} by default}
     *
     * <p>When {@code false}, key frames come only at the first frame, at scene cuts a codec
     * detects and on {@link VideoEncoder#requestKeyframe()}. When {@code true}, their distance is
     * {@link #keyframeInterval()}, or, when that is empty, the codec's default for its tuning
     * (which may be none for {@link #realtime()} tuning).
     */
    public boolean periodicKeyframes() {
        return periodicKeyframes;
    }

    /**
     * {@return the color description the stream signals and RGB input is converted with, or empty for
     * the codec's default; empty by default}
     *
     * <p>Y'CbCr input is coded as it is: the description labels it, so it should be the color of the
     * pictures given to the encoder. A codec whose bitstream signals no color description only uses it
     * to convert RGB input.
     */
    public Optional<ColorInfo> color() {
        return Optional.ofNullable(color);
    }

    /**
     * {@return the bit depth of the coded samples, from 8 to 16; 8 by default}
     *
     * <p>Input of another depth is scaled to the coded depth. A codec that cannot code this depth codes
     * the nearest depth it can, the next higher one when there is one: H.264 codes 8 to 14 bits
     * (High 10 up to 10 bits, High 4:4:4 Predictive above), so deeper samples at 14 bits, HEVC, VP9 and
     * AV1 8, 10 or 12 bits, so deeper samples at 12 bits, and VP8 and Motion-JPEG only 8 bits.
     */
    public int bitDepth() {
        return bitDepth;
    }

    /**
     * {@return whether the encoder codes the alpha planes of the pictures; {@code false} by default}
     *
     * <p>A picture without alpha is then coded opaque. A codec codes alpha in one of two ways:
     * <ul>
     *   <li>in its own bitstream
     *       ({@link VideoEncoders#encodesAlphaInBand(com.github.auties00.smalt.track.Codec)}), which every
     *       container of the codec keeps; no codec of the Smalt artifacts codes it this way;</li>
     *   <li>as a second stream of the same codec: each packet of a shown frame then carries the coded alpha
     *       frame in {@link com.github.auties00.smalt.track.PacketSideData#alphaFrame()}, a frame whose luma
     *       plane is the straight alpha plane of the picture, as WebM stores transparent VP8 and VP9 video, and
     *       the track the packets are written to declares
     *       {@link com.github.auties00.smalt.track.VideoTrack#hasAlpha()}; the Smalt artifacts code it this way
     *       for VP8 and VP9.</li>
     * </ul>
     * {@link VideoEncoders} rejects the setting for a codec that codes alpha neither way
     * ({@link VideoEncoders#encodesAlpha(com.github.auties00.smalt.track.Codec)}). Without it, a codec that
     * codes alpha in band codes the pictures opaque.
     */
    public boolean alpha() {
        return alpha;
    }

    /**
     * {@return the sample aspect ratio of the pictures, the ratio of the width of a sample to its height, or empty
     * when the samples are square or unknown; empty by default}
     *
     * <p>A codec that signals the shape of the samples in its bitstream signals this ratio, so that the stream keeps
     * it in a container that does not record one: H.264 and HEVC in the video usability information, in lowest
     * terms or, when the terms are larger than the field holds, as the closest ratio whose terms fit it. The other
     * codecs, AV1, VP8 and VP9 among them, have no such field and ignore the ratio; the container of the track
     * carries it.
     */
    public Optional<Rational> sampleAspectRatio() {
        return Optional.ofNullable(sampleAspectRatio);
    }

    /**
     * {@return the chroma format the pictures are coded in, or empty for the codec's default; empty by default}
     *
     * <p>Pictures in another format are resampled. The codec codes exactly this format: {@link VideoEncoders}
     * rejects a format the codec cannot code
     * ({@link VideoEncoders#chromaFormats(com.github.auties00.smalt.track.Codec)}).
     * With the Smalt artifacts, H.264 and HEVC code monochrome, 4:2:0, 4:2:2 and 4:4:4 (their profile following
     * from the format and the {@linkplain #bitDepth() bit depth} unless {@link #profile()} names one), VP9 4:2:0,
     * 4:2:2, 4:4:0 and 4:4:4 (its profile following from the format and the bit depth), and AV1 monochrome, 4:2:0,
     * 4:2:2 and 4:4:4 (likewise). The default is 4:2:0, and for HEVC 4:4:4 with the identity matrix, which needs
     * it.
     */
    public Optional<ChromaFormat> chromaFormat() {
        return Optional.ofNullable(chromaFormat);
    }

    /**
     * {@return the constant quality the pictures are coded at, from 0 (smallest) to 100 (finest), or empty to code
     * at the {@linkplain #bitrate() bitrate}; empty by default}
     *
     * <p>Every frame is then coded at the quality whatever its size, as ffmpeg's {@code -crf} or {@code -q:v}
     * code it, and the bitrate does not apply. Each codec maps the scale onto its own quantizer: VP9 its constant
     * quality level and AV1 its quantizer level, both {@code round((100 - quality) * 63 / 100)}, and H.264 and
     * HEVC their quantization parameter, {@code round((100 - quality) * 51 / 100)}. A quality excludes
     * {@linkplain #realtime() real-time} tuning, which codes at a constant bitrate. {@link VideoEncoders} rejects a
     * quality for a codec without such a mode
     * ({@link VideoEncoders#encodesQuality(com.github.auties00.smalt.track.Codec)}).
     */
    public OptionalInt quality() {
        return quality;
    }

    /**
     * {@return the name of the profile the codec codes, in lower case, or empty for the codec's choice; empty by
     * default}
     *
     * <p>The names are ffmpeg's {@code -profile:v} names of the codec: for H.264 libx264's {@code baseline},
     * {@code main}, {@code high}, {@code high10}, {@code high422} and {@code high444}, for HEVC libx265's
     * {@code main}, {@code main10}, {@code main12}, {@code main422-10}, {@code main422-12}, {@code main444-8},
     * {@code main444-10} and {@code main444-12}, and {@code monochrome}, {@code monochrome10} and
     * {@code monochrome12}, which libx265 does not name. A profile fixes what it codes: the encoder rejects with an
     * {@link IllegalArgumentException} a {@linkplain #chromaFormat() chroma format} or bit depth the profile
     * cannot code. The profiles of VP9 and AV1 follow from the chroma format and the bit depth instead.
     * {@link VideoEncoders} rejects a name the codec does not know
     * ({@link VideoEncoders#profiles(com.github.auties00.smalt.track.Codec)}).
     */
    public Optional<String> profile() {
        return Optional.ofNullable(profile);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof VideoEncoderOptions that
                && width == that.width
                && height == that.height
                && frameRate.equals(that.frameRate)
                && bitrate == that.bitrate
                && realtime == that.realtime
                && threads == that.threads
                && keyframeInterval.equals(that.keyframeInterval)
                && periodicKeyframes == that.periodicKeyframes
                && Objects.equals(color, that.color)
                && bitDepth == that.bitDepth
                && alpha == that.alpha
                && Objects.equals(sampleAspectRatio, that.sampleAspectRatio)
                && chromaFormat == that.chromaFormat
                && quality.equals(that.quality)
                && Objects.equals(profile, that.profile);
    }

    @Override
    public int hashCode() {
        return Objects.hash(width, height, frameRate, bitrate, realtime, threads, keyframeInterval, periodicKeyframes,
                color, bitDepth, alpha, sampleAspectRatio, chromaFormat, quality, profile);
    }

    @Override
    public String toString() {
        return "VideoEncoderOptions[width=" + width + ", height=" + height + ", frameRate=" + frameRate
                + ", bitrate=" + bitrate + ", realtime=" + realtime + ", threads=" + threads + ", keyframeInterval="
                + keyframeInterval + ", periodicKeyframes=" + periodicKeyframes + ", color=" + color() + ", bitDepth="
                + bitDepth + ", alpha=" + alpha + ", sampleAspectRatio=" + sampleAspectRatio()
                + ", chromaFormat=" + chromaFormat() + ", quality=" + quality + ", profile=" + profile()
                + "]";
    }

    /**
     * Builds {@link VideoEncoderOptions}.
     *
     * <p>A builder from {@link VideoEncoderOptions#builder()} starts without a picture size, frame
     * rate and bitrate, which must be set before {@link #build()}; one from
     * {@link VideoEncoderOptions#toBuilder()} starts with every setting. Setters store their value;
     * {@link #build()} checks the ranges. Instances are not thread-safe.
     */
    public static final class Builder {
        private int width;
        private int height;
        private Rational frameRate;
        private long bitrate;
        private boolean realtime;
        private int threads;
        private OptionalInt keyframeInterval = OptionalInt.empty();
        private boolean periodicKeyframes = true;
        private ColorInfo color;
        private int bitDepth = 8;
        private boolean alpha;
        private Rational sampleAspectRatio;
        private ChromaFormat chromaFormat;
        private OptionalInt quality = OptionalInt.empty();
        private String profile;
        private boolean sizeSet;
        private boolean bitrateSet;

        private Builder() {
        }

        private Builder(VideoEncoderOptions options) {
            this.width = options.width;
            this.height = options.height;
            this.frameRate = options.frameRate;
            this.bitrate = options.bitrate;
            this.realtime = options.realtime;
            this.threads = options.threads;
            this.keyframeInterval = options.keyframeInterval;
            this.periodicKeyframes = options.periodicKeyframes;
            this.color = options.color;
            this.bitDepth = options.bitDepth;
            this.alpha = options.alpha;
            this.sampleAspectRatio = options.sampleAspectRatio;
            this.chromaFormat = options.chromaFormat;
            this.quality = options.quality;
            this.profile = options.profile;
            this.sizeSet = true;
            this.bitrateSet = true;
        }

        /**
         * Sets the picture size; see {@link VideoEncoderOptions#width()} and
         * {@link VideoEncoderOptions#height()}.
         *
         * @param width the picture width
         * @param height the picture height
         * @return this builder
         */
        public Builder size(int width, int height) {
            this.width = width;
            this.height = height;
            this.sizeSet = true;
            return this;
        }

        /**
         * Sets the nominal frame rate; see {@link VideoEncoderOptions#frameRate()}.
         *
         * @param frameRate the value
         * @return this builder
         */
        public Builder frameRate(Rational frameRate) {
            this.frameRate = Objects.requireNonNull(frameRate, "frameRate");
            return this;
        }

        /**
         * Sets the target bitrate; see {@link VideoEncoderOptions#bitrate()}.
         *
         * @param bitrate the value
         * @return this builder
         */
        public Builder bitrate(long bitrate) {
            this.bitrate = bitrate;
            this.bitrateSet = true;
            return this;
        }

        /**
         * Sets whether the encoder is tuned for interactive transmission; see
         * {@link VideoEncoderOptions#realtime()}.
         *
         * @param realtime the value
         * @return this builder
         */
        public Builder realtime(boolean realtime) {
            this.realtime = realtime;
            return this;
        }

        /**
         * Sets the thread count; see {@link VideoEncoderOptions#threads()}.
         *
         * @param threads the value
         * @return this builder
         */
        public Builder threads(int threads) {
            this.threads = threads;
            return this;
        }

        /**
         * Sets the most frames from one key frame to the next, turning periodic key frames on; see
         * {@link VideoEncoderOptions#keyframeInterval()}.
         *
         * @param frames the distance in frames
         * @return this builder
         */
        public Builder keyframeInterval(int frames) {
            this.keyframeInterval = OptionalInt.of(frames);
            this.periodicKeyframes = true;
            return this;
        }

        /**
         * Codes key frames only at the first frame, at scene cuts and on request; see
         * {@link VideoEncoderOptions#periodicKeyframes()}.
         *
         * @return this builder
         */
        public Builder noPeriodicKeyframes() {
            this.keyframeInterval = OptionalInt.empty();
            this.periodicKeyframes = false;
            return this;
        }

        /**
         * Lets the codec choose the key frame distance for its tuning; see
         * {@link VideoEncoderOptions#keyframeInterval()}.
         *
         * @return this builder
         */
        public Builder automaticKeyframeInterval() {
            this.keyframeInterval = OptionalInt.empty();
            this.periodicKeyframes = true;
            return this;
        }

        /**
         * Sets the color description the stream signals; see {@link VideoEncoderOptions#color()}.
         *
         * @param color the value
         * @return this builder
         */
        public Builder color(ColorInfo color) {
            this.color = Objects.requireNonNull(color, "color");
            return this;
        }

        /**
         * Lets the codec signal its default color description; see {@link VideoEncoderOptions#color()}.
         *
         * @return this builder
         */
        public Builder automaticColor() {
            this.color = null;
            return this;
        }

        /**
         * Sets the bit depth of the coded samples; see {@link VideoEncoderOptions#bitDepth()}.
         *
         * @param bitDepth the value
         * @return this builder
         */
        public Builder bitDepth(int bitDepth) {
            this.bitDepth = bitDepth;
            return this;
        }

        /**
         * Sets whether the encoder codes the alpha planes; see {@link VideoEncoderOptions#alpha()}.
         *
         * @param alpha the value
         * @return this builder
         */
        public Builder alpha(boolean alpha) {
            this.alpha = alpha;
            return this;
        }

        /**
         * Sets the sample aspect ratio of the pictures; see {@link VideoEncoderOptions#sampleAspectRatio()}.
         *
         * @param sampleAspectRatio the value
         * @return this builder
         */
        public Builder sampleAspectRatio(Rational sampleAspectRatio) {
            this.sampleAspectRatio = Objects.requireNonNull(sampleAspectRatio, "sampleAspectRatio");
            return this;
        }

        /**
         * Declares square or unknown samples; see {@link VideoEncoderOptions#sampleAspectRatio()}.
         *
         * @return this builder
         */
        public Builder noSampleAspectRatio() {
            this.sampleAspectRatio = null;
            return this;
        }

        /**
         * Sets the chroma format the pictures are coded in; see {@link VideoEncoderOptions#chromaFormat()}.
         *
         * @param chromaFormat the value
         * @return this builder
         */
        public Builder chromaFormat(ChromaFormat chromaFormat) {
            this.chromaFormat = Objects.requireNonNull(chromaFormat, "chromaFormat");
            return this;
        }

        /**
         * Lets the codec code its default chroma format; see {@link VideoEncoderOptions#chromaFormat()}.
         *
         * @return this builder
         */
        public Builder automaticChromaFormat() {
            this.chromaFormat = null;
            return this;
        }

        /**
         * Codes every frame at a constant quality in place of the bitrate; see {@link VideoEncoderOptions#quality()}.
         *
         * @param quality the quality, from 0 (smallest) to 100 (finest)
         * @return this builder
         */
        public Builder quality(int quality) {
            this.quality = OptionalInt.of(quality);
            return this;
        }

        /**
         * Codes at the bitrate rather than at a constant quality; see {@link VideoEncoderOptions#quality()}.
         *
         * @return this builder
         */
        public Builder automaticQuality() {
            this.quality = OptionalInt.empty();
            return this;
        }

        /**
         * Sets the profile the codec codes; see {@link VideoEncoderOptions#profile()}.
         *
         * @param profile the profile's name, matched ignoring case
         * @return this builder
         */
        public Builder profile(String profile) {
            this.profile = Objects.requireNonNull(profile, "profile").toLowerCase(Locale.ROOT);
            return this;
        }

        /**
         * Lets the codec choose its profile; see {@link VideoEncoderOptions#profile()}.
         *
         * @return this builder
         */
        public Builder automaticProfile() {
            this.profile = null;
            return this;
        }

        /**
         * Returns options holding the settings of this builder.
         *
         * @return the options
         * @throws IllegalArgumentException if the width, the height, the frame rate, the bitrate,
         * the key frame interval or a term of the sample aspect ratio is not positive, the thread count
         * is negative, the bit depth is outside 8 to 16, the quality is outside 0 to 100 or comes with
         * real-time tuning, or the profile name is empty
         * @throws IllegalStateException if the picture size, the frame rate or the bitrate was never
         * set
         */
        public VideoEncoderOptions build() {
            if (!sizeSet || frameRate == null || !bitrateSet) {
                throw new IllegalStateException("picture size, frame rate and bitrate must be set");
            }
            Checks.positive("picture width", width);
            Checks.positive("picture height", height);
            Checks.positive("frame rate", frameRate.toDouble());
            Checks.positive("bitrate", bitrate);
            Checks.nonNegative("thread count", threads);
            Checks.inRange("bit depth", bitDepth, 8, 16);
            if (keyframeInterval.isPresent()) {
                Checks.positive("key frame interval", keyframeInterval.getAsInt());
            }
            if (sampleAspectRatio != null) {
                Checks.positive("sample aspect ratio numerator", sampleAspectRatio.numerator());
                Checks.positive("sample aspect ratio denominator", sampleAspectRatio.denominator());
            }
            if (quality.isPresent()) {
                Checks.inRange("quality", quality.getAsInt(), 0, 100);
                if (realtime) {
                    throw new IllegalArgumentException("a constant quality excludes real-time tuning, which codes at "
                            + "a constant bitrate");
                }
            }
            if (profile != null && profile.isEmpty()) {
                throw new IllegalArgumentException("the profile name is empty");
            }
            return new VideoEncoderOptions(this);
        }
    }
}

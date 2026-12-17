package com.github.auties00.smalt.video.h264;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.internal.check.Checks;

import java.util.Objects;

/**
 * Holds the settings of an {@link H264Decoder}. Instances are immutable and thread-safe; create them
 * with {@link #builder()} or a preset such as {@link #defaults()}.
 */
public final class H264DecoderOptions {
    /**
     * The settings of {@link #defaults()}.
     */
    private static final H264DecoderOptions DEFAULTS = new Builder().build();

    /**
     * The settings of {@link #forRealtime()}.
     */
    private static final H264DecoderOptions REALTIME = new Builder().threads(1).realtime(true).build();

    private final MediaLimits limits;

    private final int threads;

    private final boolean realtime;

    /**
     * The setting of {@link #tolerant()}.
     */
    private final boolean tolerant;

    private final boolean highBitDepth;

    private final boolean filmGrain;

    /**
     * Whether alpha auxiliary pictures are attached to the frames; see {@link #alpha()}.
     */
    private final boolean alpha;

    private H264DecoderOptions(Builder builder) {
        this.limits = builder.limits;
        this.threads = builder.threads;
        this.realtime = builder.realtime;
        this.tolerant = builder.tolerant;
        this.highBitDepth = builder.highBitDepth;
        this.filmGrain = builder.filmGrain;
        this.alpha = builder.alpha;
    }

    /**
     * Returns the settings for files: one picture at a time on the calling thread under
     * {@link MediaLimits#defaults()}, with the reordering the stream signals.
     *
     * @return the options
     */
    public static H264DecoderOptions defaults() {
        return DEFAULTS;
    }

    /**
     * Returns the settings for real-time streams, such as the video of a call: low-delay mode (see
     * {@link #realtime()}) on the calling thread under {@link MediaLimits#defaults()}.
     *
     * @return the options
     */
    public static H264DecoderOptions forRealtime() {
        return REALTIME;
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
     * {@return the resource bounds the decoder enforces; {@link MediaLimits#defaults()} by default}
     */
    public MediaLimits limits() {
        return limits;
    }

    /**
     * {@return the most pictures decoded at once: 0 or 1 to decode one picture at a time on the
     * calling thread, or a larger count to decode up to that many pictures concurrently on the shared
     * helper threads; 0 by default}
     *
     * <p>The output never depends on the thread count.
     */
    public int threads() {
        return threads;
    }

    /**
     * {@return whether the decoder works in low-delay mode; {@code false} by default}
     *
     * <p>In low-delay mode every packet must hold one whole access unit, whose picture is finished
     * and output before the decode call returns (at most one frame per packet, none when the
     * access unit carried no picture or only part of one that could not start). Baseline profile
     * sequences never reorder pictures, so their pictures are output at once even when the
     * sequence parameter set signals no reordering limit; other profiles keep the reordering the
     * sequence signals (none for a {@code bitstream_restriction} with
     * {@code max_num_reorder_frames} 0 or picture order count type 2). Without a configuration
     * record on the track, packets are Annex B access units carrying their parameter sets in
     * band. A low-delay decoder decodes on the calling thread, so {@link #threads()} is at most 1.
     */
    public boolean realtime() {
        return realtime;
    }

    /**
     * {@return whether corrupt data is reported only through
     * {@link com.github.auties00.smalt.video.VideoFrame#damaged()}, for streams that cross a lossy network;
     * {@code false} by default}
     *
     * <p>When clear, the poll after the frames a corrupt packet makes due throws
     * {@link com.github.auties00.smalt.exception.MediaException.Malformed}. When set, no call fails for corrupt or
     * missing data: it damages the frames it touched and makes {@link H264Decoder#keyframeNeeded()} {@code true}, and
     * a frame without the mark is exactly the picture the encoder reconstructed. The frames are the same either way.
     * A stream that uses an unsupported coding tool, or whose pictures exceed the limits, still fails.
     */
    public boolean tolerant() {
        return tolerant;
    }

    /**
     * {@return whether the pictures of streams deeper than 8 bits are handed out at their own depth
     * as {@link com.github.auties00.smalt.image.Yuv16Picture Yuv16Picture}s rather than rounded to
     * 8-bit {@link com.github.auties00.smalt.image.YuvPicture YuvPicture}s; {@code false} by default}
     *
     * <p>The pictures of 8-bit streams are always {@code YuvPicture}s.
     */
    public boolean highBitDepth() {
        return highBitDepth;
    }

    /**
     * {@return whether the decoder adds the film grain that film grain characteristics SEI
     * messages describe to the frames; {@code true} by default}
     *
     * <p>When set, the grain of the frequency filtering model with additive blending is rendered
     * as {@link H264Decoder} describes; when clear, frames hold the decoded samples as they are.
     */
    public boolean filmGrain() {
        return filmGrain;
    }

    /**
     * {@return whether the alpha of auxiliary coded pictures is attached to the frames; {@code true}
     * by default}
     *
     * <p>A stream whose sequence parameter set extension declares alpha auxiliary pictures
     * ({@code aux_format_idc} 1 or 2 with distinct opaque and transparent values, ITU-T H.264
     * 7.4.2.1.2) codes one monochrome auxiliary picture per access unit. When set, those pictures
     * are decoded and each becomes the straight alpha plane of the frame of its access unit, scaled
     * from the range between {@code alpha_transparent_value} and {@code alpha_opaque_value} to the
     * full range of the picture's depth after the {@code alpha_incr_flag} increment; the color of a
     * stream that codes it premultiplied by the alpha ({@code aux_format_idc} 2) is divided back.
     * A frame whose access unit carried no auxiliary picture is opaque, and so is a frame whose
     * auxiliary picture cannot be decoded, which is then reported damaged. When clear, or for
     * auxiliary pictures of other uses, auxiliary pictures are skipped.
     */
    public boolean alpha() {
        return alpha;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof H264DecoderOptions that && limits.equals(that.limits) && threads == that.threads
                && realtime == that.realtime && tolerant == that.tolerant
                && highBitDepth == that.highBitDepth && filmGrain == that.filmGrain
                && alpha == that.alpha;
    }

    @Override
    public int hashCode() {
        return Objects.hash(limits, threads, realtime, tolerant, highBitDepth, filmGrain, alpha);
    }

    @Override
    public String toString() {
        return "H264DecoderOptions[limits=" + limits + ", threads=" + threads + ", realtime=" + realtime
                + ", tolerant=" + tolerant
                + ", highBitDepth=" + highBitDepth + ", filmGrain=" + filmGrain + ", alpha=" + alpha + "]";
    }

    /**
     * A builder of {@link H264DecoderOptions}, starting from {@link H264DecoderOptions#defaults()}.
     *
     * <p>Setters reject only {@code null}; {@link #build()} checks the values and how they combine.
     * A builder may build repeatedly. Instances are not thread-safe.
     */
    public static final class Builder {
        private MediaLimits limits;

        private int threads;

        private boolean realtime;

        /**
         * The setting of {@link H264DecoderOptions#tolerant()}.
         */
        private boolean tolerant;

        private boolean highBitDepth;

        private boolean filmGrain;

        /**
         * The setting of {@link H264DecoderOptions#alpha()}.
         */
        private boolean alpha;

        private Builder() {
            this.limits = MediaLimits.DEFAULT;
            this.filmGrain = true;
            this.alpha = true;
        }

        private Builder(H264DecoderOptions options) {
            this.limits = options.limits;
            this.threads = options.threads;
            this.realtime = options.realtime;
            this.tolerant = options.tolerant;
            this.highBitDepth = options.highBitDepth;
            this.filmGrain = options.filmGrain;
            this.alpha = options.alpha;
        }

        /**
         * Sets the resource bounds; see {@link H264DecoderOptions#limits()}.
         *
         * @param limits the value
         * @return this builder
         */
        public Builder limits(MediaLimits limits) {
            this.limits = Objects.requireNonNull(limits, "limits");
            return this;
        }

        /**
         * Sets the most pictures decoded at once; see {@link H264DecoderOptions#threads()}.
         *
         * @param threads the value
         * @return this builder
         */
        public Builder threads(int threads) {
            this.threads = threads;
            return this;
        }

        /**
         * Sets whether the decoder works in low-delay mode; see {@link H264DecoderOptions#realtime()}.
         *
         * @param realtime the value
         * @return this builder
         */
        public Builder realtime(boolean realtime) {
            this.realtime = realtime;
            return this;
        }

        /**
         * Sets whether corrupt data is reported only through damaged frames; see
         * {@link H264DecoderOptions#tolerant()}.
         *
         * @param tolerant the value
         * @return this builder
         */
        public Builder tolerant(boolean tolerant) {
            this.tolerant = tolerant;
            return this;
        }

        /**
         * Sets whether pictures deeper than 8 bits keep their depth; see
         * {@link H264DecoderOptions#highBitDepth()}.
         *
         * @param highBitDepth the value
         * @return this builder
         */
        public Builder highBitDepth(boolean highBitDepth) {
            this.highBitDepth = highBitDepth;
            return this;
        }

        /**
         * Sets whether the decoder adds film grain to the frames; see
         * {@link H264DecoderOptions#filmGrain()}.
         *
         * @param filmGrain the value
         * @return this builder
         */
        public Builder filmGrain(boolean filmGrain) {
            this.filmGrain = filmGrain;
            return this;
        }

        /**
         * Sets whether the alpha of auxiliary coded pictures is attached to the frames; see
         * {@link H264DecoderOptions#alpha()}.
         *
         * @param alpha the value
         * @return this builder
         */
        public Builder alpha(boolean alpha) {
            this.alpha = alpha;
            return this;
        }

        /**
         * Returns the options holding the settings of this builder.
         *
         * @return the options
         * @throws IllegalArgumentException if the thread count is negative, or above one in low-delay
         * mode
         */
        public H264DecoderOptions build() {
            Checks.nonNegative("thread count", threads);
            if (realtime && threads > 1) {
                throw new IllegalArgumentException("thread count " + threads + " is above 1 in low-delay mode");
            }
            return new H264DecoderOptions(this);
        }
    }
}

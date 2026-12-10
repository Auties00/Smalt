package com.github.auties00.smalt;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.check.Checks;

/**
 * Holds the resource bounds a decoder or demuxer enforces on a single input.
 *
 * <p>Decoders compare every size a header declares against these bounds before allocating, and every count and
 * nesting level of a structure before building it, and raise {@link MediaException.LimitExceeded} when one is
 * exceeded. This protects callers that process untrusted input from decompression bombs: a few bytes of header
 * claiming a gigapixel image, millions of frames, thousands of channels, or a manifest that expands into billions of
 * segments.
 *
 * <p>Instances are immutable and thread-safe; create them with {@link #builder()} or a preset such
 * as {@link #defaults()}.
 */
public final class MediaLimits {
    /**
     * The limits applied when a caller supplies none, the instance {@link #defaults()} returns.
     */
    public static final MediaLimits DEFAULT = new MediaLimits(16_384, 128L * 1024 * 1024, 1_000_000, 64, 1L << 30,
            1 << 20, 64);

    private final int maxDimension;
    private final long maxPixels;
    private final int maxFrames;
    private final int maxChannels;
    private final long maxBytes;
    private final int maxEntries;
    private final int maxDepth;

    private MediaLimits(int maxDimension, long maxPixels, int maxFrames, int maxChannels, long maxBytes,
                        int maxEntries, int maxDepth) {
        this.maxDimension = maxDimension;
        this.maxPixels = maxPixels;
        this.maxFrames = maxFrames;
        this.maxChannels = maxChannels;
        this.maxBytes = maxBytes;
        this.maxEntries = maxEntries;
        this.maxDepth = maxDepth;
    }

    /**
     * Returns the limits applied when a caller supplies none, the same instance as {@link #DEFAULT}.
     *
     * @return the default limits
     */
    public static MediaLimits defaults() {
        return DEFAULT;
    }

    /**
     * Returns a builder initialized with {@link #defaults()}.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new Builder(DEFAULT);
    }

    /**
     * Returns a builder initialized with these limits.
     *
     * @return a new builder
     */
    public Builder toBuilder() {
        return new Builder(this);
    }

    /**
     * {@return the largest accepted width or height of a picture, in pixels; positive; 16384 by
     * default}
     */
    public int maxDimension() {
        return maxDimension;
    }

    /**
     * {@return the largest accepted {@code width * height} of a picture; positive; 128 Mi pixels
     * (134217728) by default}
     */
    public long maxPixels() {
        return maxPixels;
    }

    /**
     * {@return the largest accepted number of frames in an animation or video; positive; 1000000 by
     * default}
     */
    public int maxFrames() {
        return maxFrames;
    }

    /**
     * {@return the largest accepted number of audio channels or image components; positive; 64 by default}
     */
    public int maxChannels() {
        return maxChannels;
    }

    /**
     * {@return the largest single buffer a decoder may allocate for one input, in bytes; positive;
     * 1 GiB by default}
     */
    public long maxBytes() {
        return maxBytes;
    }

    /**
     * {@return the largest accepted number of entries of one structure of an input: the tracks of a file, the
     * segments or lines of a playlist, the links of a manifest, the elements of a header or the values of a tag;
     * positive; 1048576 by default}
     *
     * <p>Where the specification of a format fixes a maximum of its own, an input above that maximum is malformed
     * whatever this bound is.
     */
    public int maxEntries() {
        return maxEntries;
    }

    /**
     * {@return the largest accepted nesting depth of one structure of an input, such as nested boxes, elements,
     * links or references; positive; 64 by default}
     *
     * <p>Where the specification of a format bounds the nesting itself, an input nested deeper is malformed whatever
     * this bound is. Parsers of nested structures may recurse once per level, so a bound far above the default needs
     * a correspondingly larger thread stack.
     */
    public int maxDepth() {
        return maxDepth;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof MediaLimits that
                && maxDimension == that.maxDimension
                && maxPixels == that.maxPixels
                && maxFrames == that.maxFrames
                && maxChannels == that.maxChannels
                && maxBytes == that.maxBytes
                && maxEntries == that.maxEntries
                && maxDepth == that.maxDepth;
    }

    @Override
    public int hashCode() {
        var result = Integer.hashCode(maxDimension);
        result = 31 * result + Long.hashCode(maxPixels);
        result = 31 * result + Integer.hashCode(maxFrames);
        result = 31 * result + Integer.hashCode(maxChannels);
        result = 31 * result + Long.hashCode(maxBytes);
        result = 31 * result + Integer.hashCode(maxEntries);
        return 31 * result + Integer.hashCode(maxDepth);
    }

    @Override
    public String toString() {
        return "MediaLimits[maxDimension=" + maxDimension + ", maxPixels=" + maxPixels + ", maxFrames=" + maxFrames
                + ", maxChannels=" + maxChannels + ", maxBytes=" + maxBytes + ", maxEntries=" + maxEntries
                + ", maxDepth=" + maxDepth + "]";
    }

    /**
     * Assembles {@link MediaLimits} bound by bound.
     *
     * <p>Setters store their value unchecked; {@link #build()} checks that every bound is positive.
     * Instances are not thread-safe.
     */
    public static final class Builder {
        private int maxDimension;
        private long maxPixels;
        private int maxFrames;
        private int maxChannels;
        private long maxBytes;
        private int maxEntries;
        private int maxDepth;

        private Builder(MediaLimits limits) {
            this.maxDimension = limits.maxDimension;
            this.maxPixels = limits.maxPixels;
            this.maxFrames = limits.maxFrames;
            this.maxChannels = limits.maxChannels;
            this.maxBytes = limits.maxBytes;
            this.maxEntries = limits.maxEntries;
            this.maxDepth = limits.maxDepth;
        }

        /**
         * Sets the largest accepted width or height of a picture; see {@link MediaLimits#maxDimension()}.
         *
         * @param maxDimension the value
         * @return this builder
         */
        public Builder maxDimension(int maxDimension) {
            this.maxDimension = maxDimension;
            return this;
        }

        /**
         * Sets the largest accepted area of a picture; see {@link MediaLimits#maxPixels()}.
         *
         * @param maxPixels the value
         * @return this builder
         */
        public Builder maxPixels(long maxPixels) {
            this.maxPixels = maxPixels;
            return this;
        }

        /**
         * Sets the largest accepted number of frames; see {@link MediaLimits#maxFrames()}.
         *
         * @param maxFrames the value
         * @return this builder
         */
        public Builder maxFrames(int maxFrames) {
            this.maxFrames = maxFrames;
            return this;
        }

        /**
         * Sets the largest accepted number of audio channels or image components; see
         * {@link MediaLimits#maxChannels()}.
         *
         * @param maxChannels the value
         * @return this builder
         */
        public Builder maxChannels(int maxChannels) {
            this.maxChannels = maxChannels;
            return this;
        }

        /**
         * Sets the largest single buffer a decoder may allocate; see {@link MediaLimits#maxBytes()}.
         *
         * @param maxBytes the value
         * @return this builder
         */
        public Builder maxBytes(long maxBytes) {
            this.maxBytes = maxBytes;
            return this;
        }

        /**
         * Sets the largest accepted number of entries of one structure; see {@link MediaLimits#maxEntries()}.
         *
         * @param maxEntries the value
         * @return this builder
         */
        public Builder maxEntries(int maxEntries) {
            this.maxEntries = maxEntries;
            return this;
        }

        /**
         * Sets the largest accepted nesting depth of one structure; see {@link MediaLimits#maxDepth()}.
         *
         * @param maxDepth the value
         * @return this builder
         */
        public Builder maxDepth(int maxDepth) {
            this.maxDepth = maxDepth;
            return this;
        }

        /**
         * Builds the limits.
         *
         * @return the limits
         * @throws IllegalArgumentException if a bound is not positive
         */
        public MediaLimits build() {
            return new MediaLimits(
                    Checks.positive("maximum dimension", maxDimension),
                    Checks.positive("maximum pixel count", maxPixels),
                    Checks.positive("maximum frame count", maxFrames),
                    Checks.positive("maximum channel count", maxChannels),
                    Checks.positive("maximum buffer size", maxBytes),
                    Checks.positive("maximum entry count", maxEntries),
                    Checks.positive("maximum nesting depth", maxDepth));
        }
    }
}

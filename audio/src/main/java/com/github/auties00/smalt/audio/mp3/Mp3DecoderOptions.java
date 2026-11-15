package com.github.auties00.smalt.audio.mp3;

import com.github.auties00.smalt.MediaLimits;

import java.util.Objects;

/**
 * Holds the settings of an {@link Mp3Decoder}. Instances are immutable and thread-safe; create them
 * with {@link #builder()} or a preset such as {@link #defaults()}.
 */
public final class Mp3DecoderOptions {
    /**
     * The options of {@link #defaults()}.
     */
    private static final Mp3DecoderOptions DEFAULTS = new Builder().build();

    private final MediaLimits limits;

    private final boolean crcCheck;

    private final boolean deemphasis;

    private Mp3DecoderOptions(Builder builder) {
        this.limits = builder.limits;
        this.crcCheck = builder.crcCheck;
        this.deemphasis = builder.deemphasis;
    }

    /**
     * Returns the default options: {@link MediaLimits#DEFAULT}, frames failing their CRC concealed and no
     * de-emphasis.
     *
     * @return the default options
     */
    public static Mp3DecoderOptions defaults() {
        return DEFAULTS;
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
     * {@return the resource bounds the decoder enforces; {@link MediaLimits#DEFAULT} by default}
     */
    public MediaLimits limits() {
        return limits;
    }

    /**
     * {@return whether frames that fail their CRC-16 are concealed instead of decoded; {@code true} by
     * default}
     *
     * <p>A frame whose header sets the protection bit carries a CRC-16 word (ISO/IEC 11172-3 clause
     * 2.4.3.1) over the last 16 bits of its header and its side information. When the check is on, a frame
     * whose word does not match is concealed as {@link Mp3Decoder} describes; when it is off, the word
     * is skipped and every frame is decoded as it stands. Frames without a CRC word are always decoded.
     */
    public boolean crcCheck() {
        return crcCheck;
    }

    /**
     * {@return whether the output is de-emphasized as the frame headers' {@code emphasis} field asks; {@code false}
     * by default}
     *
     * <p>A frame whose header signals emphasis ({@code 01} for 50/15 microseconds, {@code 11} for ITU-T J.17,
     * ISO/IEC 11172-3 2.4.2.3) was pre-emphasized before coding, and the standard has the decoder de-emphasize it.
     * When this setting is on, every output channel goes through the de-emphasis filter of the characteristic the
     * last frame header read names, a first-order shelf with unity gain at 0 Hz that follows the analog
     * characteristic within 0.5 dB, keeping its state from buffer to buffer; frames without emphasis and the reserved
     * value {@code 10} are output as decoded. It is off by default because the common decoders (FFmpeg, mpg123) ignore
     * the field, so the default output stays sample for sample theirs.
     */
    public boolean deemphasis() {
        return deemphasis;
    }

    @Override
    public boolean equals(Object object) {
        return object instanceof Mp3DecoderOptions that && limits.equals(that.limits) && crcCheck == that.crcCheck
                && deemphasis == that.deemphasis;
    }

    @Override
    public int hashCode() {
        return Objects.hash(limits, crcCheck, deemphasis);
    }

    @Override
    public String toString() {
        return "Mp3DecoderOptions[limits=" + limits + ", crcCheck=" + crcCheck + ", deemphasis=" + deemphasis + "]";
    }

    /**
     * A builder of {@link Mp3DecoderOptions}, starting from {@link Mp3DecoderOptions#defaults()}.
     *
     * <p>Setters reject {@code null}. A builder may build repeatedly. Instances are not thread-safe.
     */
    public static final class Builder {
        private MediaLimits limits;

        private boolean crcCheck;

        private boolean deemphasis;

        private Builder() {
            this.limits = MediaLimits.DEFAULT;
            this.crcCheck = true;
        }

        private Builder(Mp3DecoderOptions options) {
            this.limits = options.limits;
            this.crcCheck = options.crcCheck;
            this.deemphasis = options.deemphasis;
        }

        /**
         * Sets the resource bounds; see {@link Mp3DecoderOptions#limits()}.
         *
         * @param limits the value
         * @return this builder
         */
        public Builder limits(MediaLimits limits) {
            this.limits = Objects.requireNonNull(limits, "limits");
            return this;
        }

        /**
         * Sets whether frames failing their CRC-16 are concealed; see {@link Mp3DecoderOptions#crcCheck()}.
         *
         * @param crcCheck the value
         * @return this builder
         */
        public Builder crcCheck(boolean crcCheck) {
            this.crcCheck = crcCheck;
            return this;
        }

        /**
         * Sets whether the output is de-emphasized as the frame headers ask; see
         * {@link Mp3DecoderOptions#deemphasis()}.
         *
         * @param deemphasis the value
         * @return this builder
         */
        public Builder deemphasis(boolean deemphasis) {
            this.deemphasis = deemphasis;
            return this;
        }

        /**
         * Returns the options holding the settings of this builder.
         *
         * @return the options
         */
        public Mp3DecoderOptions build() {
            return new Mp3DecoderOptions(this);
        }
    }
}

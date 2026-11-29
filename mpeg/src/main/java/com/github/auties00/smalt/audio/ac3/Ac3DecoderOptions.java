package com.github.auties00.smalt.audio.ac3;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.Speaker;
import com.github.auties00.smalt.audio.ac3.internal.ObjectRenderer;
import com.github.auties00.smalt.internal.check.Checks;

import java.util.List;
import java.util.Objects;

/**
 * Holds the settings of an {@link Ac3Decoder}. Instances are immutable and thread-safe; create them
 * with {@link #builder()} or a preset such as {@link #defaults()}.
 */
public final class Ac3DecoderOptions {
    /**
     * The 7.1.4 layout objects are rendered onto by default, in WAVE order.
     */
    private static final ChannelLayout SURROUND_7_1_4 = new ChannelLayout(List.of(Speaker.FRONT_LEFT,
            Speaker.FRONT_RIGHT, Speaker.FRONT_CENTER, Speaker.LOW_FREQUENCY, Speaker.BACK_LEFT, Speaker.BACK_RIGHT,
            Speaker.SIDE_LEFT, Speaker.SIDE_RIGHT, Speaker.TOP_FRONT_LEFT, Speaker.TOP_FRONT_RIGHT,
            Speaker.TOP_BACK_LEFT, Speaker.TOP_BACK_RIGHT));

    /**
     * The options of {@link #defaults()}.
     */
    private static final Ac3DecoderOptions DEFAULTS = new Builder().build();

    /**
     * The options of {@link #stereo()}.
     */
    private static final Ac3DecoderOptions STEREO = new Builder().downmix(Ac3Downmix.STEREO).build();

    /**
     * The options of {@link #fullRange()}.
     */
    private static final Ac3DecoderOptions FULL_RANGE = new Builder().compression(Ac3Compression.NONE).build();

    private final MediaLimits limits;

    private final Ac3Downmix downmix;

    private final Ac3Compression compression;

    private final float cutScale;

    private final float boostScale;

    private final boolean dialogueNormalization;

    private final int program;

    private final boolean channelExtensions;

    private final boolean crcCheck;

    private final boolean preNoiseHoldback;

    private final Ac3ObjectAudio objectAudio;

    private final ChannelLayout objectLayout;

    private final boolean programScale;

    private final Ac3Karaoke karaoke;

    private Ac3DecoderOptions(Builder builder) {
        this.limits = builder.limits;
        this.downmix = builder.downmix;
        this.compression = builder.compression;
        this.cutScale = builder.cutScale;
        this.boostScale = builder.boostScale;
        this.dialogueNormalization = builder.dialogueNormalization;
        this.program = builder.program;
        this.channelExtensions = builder.channelExtensions;
        this.crcCheck = builder.crcCheck;
        this.preNoiseHoldback = builder.preNoiseHoldback;
        this.objectAudio = builder.objectAudio;
        this.objectLayout = builder.objectLayout;
        this.programScale = builder.programScale;
        this.karaoke = builder.karaoke;
    }

    /**
     * Returns the default options, which reproduce the stream as ATSC A/52 asks a decoder to by
     * default: every coded channel, the light dynamic range compression applied in full, dialogue
     * normalization left to the playback chain, program 0, and frames failing their CRC concealed.
     *
     * @return the default options
     */
    public static Ac3DecoderOptions defaults() {
        return DEFAULTS;
    }

    /**
     * Returns options that decode a stereo (Lo/Ro) downmix, with the defaults otherwise.
     *
     * @return the options
     */
    public static Ac3DecoderOptions stereo() {
        return STEREO;
    }

    /**
     * Returns options that reproduce the full dynamic range, without compression, with the defaults
     * otherwise.
     *
     * @return the options
     */
    public static Ac3DecoderOptions fullRange() {
        return FULL_RANGE;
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
     * {@return the resource bounds the decoder enforces; {@link MediaLimits#defaults()} by default}
     */
    public MediaLimits limits() {
        return limits;
    }

    /**
     * {@return the output channel configuration; {@link Ac3Downmix#NONE}, every coded channel, by
     * default}
     */
    public Ac3Downmix downmix() {
        return downmix;
    }

    /**
     * {@return the dynamic range compression applied; {@link Ac3Compression#LIGHT} by default}
     */
    public Ac3Compression compression() {
        return compression;
    }

    /**
     * {@return the fraction, from 0 to 1, of the gain reductions of the dynamic range words that
     * {@link Ac3Compression#LIGHT} applies; 1 by default}
     */
    public float cutScale() {
        return cutScale;
    }

    /**
     * {@return the fraction, from 0 to 1, of the gain increases of the dynamic range words that
     * {@link Ac3Compression#LIGHT} applies; 1 by default}
     */
    public float boostScale() {
        return boostScale;
    }

    /**
     * {@return whether the decoder scales the output so that dialogue plays at -31 dBFS, using the
     * stream's dialogue normalization value; {@code false} by default}
     */
    public boolean dialogueNormalization() {
        return dialogueNormalization;
    }

    /**
     * {@return the independent substream decoded from a multi-program E-AC-3 stream, from 0 to 7;
     * 0 by default}
     */
    public int program() {
        return program;
    }

    /**
     * {@return whether the dependent substreams of an E-AC-3 program are decoded, giving the
     * channels beyond 5.1; {@code true} by default}
     *
     * <p>Channel extensions are decoded only when {@link #downmix()} is {@link Ac3Downmix#NONE}.
     */
    public boolean channelExtensions() {
        return channelExtensions;
    }

    /**
     * {@return whether frames that fail their CRC are concealed instead of decoded; {@code true} by
     * default}
     */
    public boolean crcCheck() {
        return crcCheck;
    }

    /**
     * {@return whether the decoder of an E-AC-3 track holds its output back so that the transient
     * pre-noise processing corrects every sample its data covers; {@code false} by default}
     *
     * <p>The data of an E-AC-3 frame may correct samples decoded before the frame that completes the
     * audio its correction copies, up to 511 samples before that frame. A decoder that holds its
     * output back emits every sample {@link Ac3Decoder#delay() 512 samples} later and corrects all of
     * them; one that does not emits each access unit as it decodes it and leaves the samples decoded
     * before that frame as they are. The samples output are otherwise the same. AC-3 tracks are never
     * held back.
     */
    public boolean preNoiseHoldback() {
        return preNoiseHoldback;
    }

    /**
     * {@return what the decoder outputs for a program with object audio (Dolby Atmos); {@link Ac3ObjectAudio#BED},
     * the channel bed, by default}
     *
     * <p>With {@link Ac3ObjectAudio#OBJECTS} or {@link Ac3ObjectAudio#RENDERED}, every access unit runs through the
     * object decoder's filter bank, a program without object audio included, and the output is held back by
     * {@link Ac3Decoder#delay() 577 samples}.
     */
    public Ac3ObjectAudio objectAudio() {
        return objectAudio;
    }

    /**
     * {@return the layout {@link Ac3ObjectAudio#RENDERED} renders objects onto; 7.1.4 (front, center, LFE, back and
     * side pairs, top front and top back pairs) by default}
     */
    public ChannelLayout objectLayout() {
        return objectLayout;
    }

    /**
     * {@return whether the decoder applies the program scale factors of an E-AC-3 program ({@code pgmscl}, and
     * {@code pgmscl2} to the second channel of a dual mono program); {@code false} by default}
     *
     * <p>ETSI TS 102 366 clause E.1.3.1.13 asks for the factor, from -50 to +12 dB or a mute, to be applied while
     * decoding, and clause E.2.10 describes it as the level of the program in the mix of a main and an associated
     * program; like {@link #dialogueNormalization()} it is left to the playback chain by default, which reads it
     * from {@link Ac3Decoder#metadata()}, as Dolby's decoders (Media Foundation's and the Dolby Reference Player's)
     * leave it when they decode a single program. AC-3 programs carry no program scale factor.
     */
    public boolean programScale() {
        return programScale;
    }

    /**
     * {@return how a karaoke program is reproduced; {@link Ac3Karaoke#OFF}, as any other program, by default}
     */
    public Ac3Karaoke karaoke() {
        return karaoke;
    }

    @Override
    public boolean equals(Object object) {
        return object instanceof Ac3DecoderOptions that
                && limits.equals(that.limits)
                && downmix == that.downmix
                && compression == that.compression
                && Float.compare(cutScale, that.cutScale) == 0
                && Float.compare(boostScale, that.boostScale) == 0
                && dialogueNormalization == that.dialogueNormalization
                && program == that.program
                && channelExtensions == that.channelExtensions
                && crcCheck == that.crcCheck
                && preNoiseHoldback == that.preNoiseHoldback
                && objectAudio == that.objectAudio
                && objectLayout.equals(that.objectLayout)
                && programScale == that.programScale
                && karaoke == that.karaoke;
    }

    @Override
    public int hashCode() {
        return Objects.hash(limits, downmix, compression, cutScale, boostScale, dialogueNormalization, program,
                channelExtensions, crcCheck, preNoiseHoldback, objectAudio, objectLayout, programScale, karaoke);
    }

    @Override
    public String toString() {
        return "Ac3DecoderOptions[limits=" + limits + ", downmix=" + downmix + ", compression=" + compression
                + ", cutScale=" + cutScale + ", boostScale=" + boostScale + ", dialogueNormalization="
                + dialogueNormalization + ", program=" + program + ", channelExtensions=" + channelExtensions
                + ", crcCheck=" + crcCheck + ", preNoiseHoldback=" + preNoiseHoldback + ", objectAudio=" + objectAudio
                + ", objectLayout=" + objectLayout + ", programScale=" + programScale + ", karaoke=" + karaoke + "]";
    }

    /**
     * A builder of {@link Ac3DecoderOptions}, starting from {@link Ac3DecoderOptions#defaults()}.
     *
     * <p>Setters reject only {@code null}; {@link #build()} checks the ranges. A builder may build
     * repeatedly. Instances are not thread-safe.
     */
    public static final class Builder {
        private MediaLimits limits;

        private Ac3Downmix downmix;

        private Ac3Compression compression;

        private float cutScale;

        private float boostScale;

        private boolean dialogueNormalization;

        private int program;

        private boolean channelExtensions;

        private boolean crcCheck;

        private boolean preNoiseHoldback;

        private Ac3ObjectAudio objectAudio;

        private ChannelLayout objectLayout;

        private boolean programScale;

        private Ac3Karaoke karaoke;

        private Builder() {
            this.limits = MediaLimits.DEFAULT;
            this.downmix = Ac3Downmix.NONE;
            this.compression = Ac3Compression.LIGHT;
            this.cutScale = 1;
            this.boostScale = 1;
            this.dialogueNormalization = false;
            this.program = 0;
            this.channelExtensions = true;
            this.crcCheck = true;
            this.preNoiseHoldback = false;
            this.objectAudio = Ac3ObjectAudio.BED;
            this.objectLayout = SURROUND_7_1_4;
            this.programScale = false;
            this.karaoke = Ac3Karaoke.OFF;
        }

        private Builder(Ac3DecoderOptions options) {
            this.limits = options.limits;
            this.downmix = options.downmix;
            this.compression = options.compression;
            this.cutScale = options.cutScale;
            this.boostScale = options.boostScale;
            this.dialogueNormalization = options.dialogueNormalization;
            this.program = options.program;
            this.channelExtensions = options.channelExtensions;
            this.crcCheck = options.crcCheck;
            this.preNoiseHoldback = options.preNoiseHoldback;
            this.objectAudio = options.objectAudio;
            this.objectLayout = options.objectLayout;
            this.programScale = options.programScale;
            this.karaoke = options.karaoke;
        }

        /**
         * Sets the resource bounds; see {@link Ac3DecoderOptions#limits()}.
         *
         * @param limits the value
         * @return this builder
         */
        public Builder limits(MediaLimits limits) {
            this.limits = Objects.requireNonNull(limits, "limits");
            return this;
        }

        /**
         * Sets the output channel configuration; see {@link Ac3DecoderOptions#downmix()}.
         *
         * @param downmix the value
         * @return this builder
         */
        public Builder downmix(Ac3Downmix downmix) {
            this.downmix = Objects.requireNonNull(downmix, "downmix");
            return this;
        }

        /**
         * Sets the dynamic range compression; see {@link Ac3DecoderOptions#compression()}.
         *
         * @param compression the value
         * @return this builder
         */
        public Builder compression(Ac3Compression compression) {
            this.compression = Objects.requireNonNull(compression, "compression");
            return this;
        }

        /**
         * Sets the fraction of the gain reductions of the dynamic range words applied; see
         * {@link Ac3DecoderOptions#cutScale()}.
         *
         * @param cutScale the value
         * @return this builder
         */
        public Builder cutScale(float cutScale) {
            this.cutScale = cutScale;
            return this;
        }

        /**
         * Sets the fraction of the gain increases of the dynamic range words applied; see
         * {@link Ac3DecoderOptions#boostScale()}.
         *
         * @param boostScale the value
         * @return this builder
         */
        public Builder boostScale(float boostScale) {
            this.boostScale = boostScale;
            return this;
        }

        /**
         * Sets whether dialogue normalization is applied; see
         * {@link Ac3DecoderOptions#dialogueNormalization()}.
         *
         * @param dialogueNormalization the value
         * @return this builder
         */
        public Builder dialogueNormalization(boolean dialogueNormalization) {
            this.dialogueNormalization = dialogueNormalization;
            return this;
        }

        /**
         * Sets the program decoded; see {@link Ac3DecoderOptions#program()}.
         *
         * @param program the value
         * @return this builder
         */
        public Builder program(int program) {
            this.program = program;
            return this;
        }

        /**
         * Sets whether E-AC-3 dependent substreams are decoded; see
         * {@link Ac3DecoderOptions#channelExtensions()}.
         *
         * @param channelExtensions the value
         * @return this builder
         */
        public Builder channelExtensions(boolean channelExtensions) {
            this.channelExtensions = channelExtensions;
            return this;
        }

        /**
         * Sets whether frames failing their CRC are concealed; see {@link Ac3DecoderOptions#crcCheck()}.
         *
         * @param crcCheck the value
         * @return this builder
         */
        public Builder crcCheck(boolean crcCheck) {
            this.crcCheck = crcCheck;
            return this;
        }

        /**
         * Sets whether an E-AC-3 decoder holds its output back for the transient pre-noise processing,
         * adding 512 samples of latency for corrections that reach every sample their data covers; see
         * {@link Ac3DecoderOptions#preNoiseHoldback()}.
         *
         * @param preNoiseHoldback the value
         * @return this builder
         */
        public Builder preNoiseHoldback(boolean preNoiseHoldback) {
            this.preNoiseHoldback = preNoiseHoldback;
            return this;
        }

        /**
         * Sets what the decoder outputs for a program with object audio; see
         * {@link Ac3DecoderOptions#objectAudio()}.
         *
         * @param objectAudio the value
         * @return this builder
         */
        public Builder objectAudio(Ac3ObjectAudio objectAudio) {
            this.objectAudio = Objects.requireNonNull(objectAudio, "objectAudio");
            return this;
        }

        /**
         * Sets the layout objects are rendered onto; see {@link Ac3DecoderOptions#objectLayout()}.
         *
         * @param objectLayout the value
         * @return this builder
         */
        public Builder objectLayout(ChannelLayout objectLayout) {
            this.objectLayout = Objects.requireNonNull(objectLayout, "objectLayout");
            return this;
        }

        /**
         * Sets whether the program scale factors are applied; see {@link Ac3DecoderOptions#programScale()}.
         *
         * @param programScale the value
         * @return this builder
         */
        public Builder programScale(boolean programScale) {
            this.programScale = programScale;
            return this;
        }

        /**
         * Sets how a karaoke program is reproduced; see {@link Ac3DecoderOptions#karaoke()}.
         *
         * @param karaoke the value
         * @return this builder
         */
        public Builder karaoke(Ac3Karaoke karaoke) {
            this.karaoke = Objects.requireNonNull(karaoke, "karaoke");
            return this;
        }

        /**
         * Returns the options holding the settings of this builder.
         *
         * @return the options
         * @throws IllegalArgumentException if the cut scale or the boost scale is not in [0, 1], the
         * program is not in [0, 7], the object layout has a channel that is not a loudspeaker of
         * Recommendation ITU-R BS.2051 or an LFE (or no other channel, or a repeated one), or object audio other
         * than {@link Ac3ObjectAudio#BED} is combined with a downmix, without channel extensions, with the
         * pre-noise holdback or with a karaoke reproduction other than {@link Ac3Karaoke#OFF}
         */
        public Ac3DecoderOptions build() {
            Checks.inRange("cut scale", cutScale, 0, 1);
            Checks.inRange("boost scale", boostScale, 0, 1);
            Checks.inRange("program", program, 0, 7);
            if (!ObjectRenderer.supports(objectLayout)) {
                throw new IllegalArgumentException("objects cannot be rendered onto " + objectLayout.speakers());
            }
            if (objectAudio != Ac3ObjectAudio.BED && (downmix != Ac3Downmix.NONE || !channelExtensions
                    || preNoiseHoldback)) {
                throw new IllegalArgumentException("object audio needs every coded channel, without downmix or"
                        + " pre-noise holdback");
            }
            if (objectAudio != Ac3ObjectAudio.BED && karaoke != Ac3Karaoke.OFF) {
                throw new IllegalArgumentException("object audio cannot be combined with a karaoke reproduction");
            }
            return new Ac3DecoderOptions(this);
        }
    }
}

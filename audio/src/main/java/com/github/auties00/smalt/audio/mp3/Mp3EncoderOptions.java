package com.github.auties00.smalt.audio.mp3;

import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.internal.check.Checks;

import java.util.Objects;
import java.util.OptionalInt;

/**
 * Holds the settings of an {@link Mp3Encoder}. Instances are immutable and thread-safe; create them
 * with {@link #builder()} or a preset such as {@link #defaults()}.
 */
public final class Mp3EncoderOptions {
    /**
     * The constant bitrate of {@link #defaults()}, in bits per second.
     */
    public static final int DEFAULT_BITRATE = 128_000;

    /**
     * The variable bitrate quality a {@link Builder} starts with.
     */
    public static final int DEFAULT_VBR_QUALITY = 2;

    /**
     * The algorithm complexity a {@link Builder} starts with.
     */
    public static final int DEFAULT_COMPLEXITY = 7;

    /**
     * The highest free-format bitrate of MPEG-1 (32 to 48 kHz), in bits per second.
     */
    public static final int MAX_FREE_FORMAT_BITRATE = 640_000;

    /**
     * The highest free-format bitrate of MPEG-2 and MPEG-2.5 (8 to 24 kHz), in bits per second.
     */
    public static final int MAX_FREE_FORMAT_BITRATE_LSF = 320_000;

    /**
     * The lowest free-format bitrate, in bits per second.
     */
    public static final int MIN_FREE_FORMAT_BITRATE = 8_000;

    /**
     * The automatic bandwidth by bitrate per channel: pairs of kilobits per second and hertz,
     * interpolated linearly.
     */
    private static final int[] BANDWIDTH_BY_BITRATE = {
            8, 3000, 12, 4500, 16, 5500, 20, 7000, 24, 8000, 32, 11000, 40, 13500, 48, 15100,
            56, 15600, 64, 17000, 80, 17500, 96, 18600, 112, 19400, 128, 19700, 160, 20500
    };

    /**
     * The automatic bandwidth of each variable bitrate quality, in hertz.
     */
    private static final int[] BANDWIDTH_BY_QUALITY = {
            19500, 19000, 18500, 18000, 17500, 16500, 15500, 14500, 13000, 11000
    };

    /**
     * The options of {@link #defaults()}.
     */
    private static final Mp3EncoderOptions DEFAULTS = new Builder().build();

    private final int sampleRate;

    private final ChannelLayout layout;

    private final Mp3BitrateMode bitrateMode;

    private final int bitrate;

    private final double vbrQuality;

    private final Mp3StereoMode stereoMode;

    private final boolean intensityStereo;

    private final boolean mixedBlocks;

    private final boolean freeFormat;

    private final int complexity;

    private final Mp3Emphasis emphasis;

    private final boolean copyright;

    private final boolean original;

    private final boolean privateBit;

    /**
     * The lowpass frequency in hertz, or {@code 0} for the automatic choice.
     */
    private final int bandwidth;

    private final boolean crc;

    private final boolean bitReservoir;

    private Mp3EncoderOptions(Builder builder) {
        this.sampleRate = builder.sampleRate;
        this.layout = builder.layout;
        this.bitrateMode = builder.bitrateMode;
        this.bitrate = builder.bitrate;
        this.vbrQuality = builder.vbrQuality;
        this.stereoMode = builder.stereoMode;
        this.intensityStereo = builder.intensityStereo;
        this.mixedBlocks = builder.mixedBlocks;
        this.freeFormat = builder.freeFormat;
        this.complexity = builder.complexity;
        this.emphasis = builder.emphasis;
        this.copyright = builder.copyright;
        this.original = builder.original;
        this.privateBit = builder.privateBit;
        this.bandwidth = builder.bandwidth == null ? 0 : builder.bandwidth;
        this.crc = builder.crc;
        this.bitReservoir = builder.bitReservoir;
    }

    /**
     * Returns 128 kbit/s constant bitrate joint stereo for 44.1 kHz stereo input.
     *
     * @return the default options
     */
    public static Mp3EncoderOptions defaults() {
        return DEFAULTS;
    }

    /**
     * Returns the defaults for an input format.
     *
     * @param sampleRate the sampling rate in hertz, one of the nine Layer III rates
     * @param layout the channel layout, mono or stereo
     * @return the options
     * @throws IllegalArgumentException if the rate or layout is not codable, or 128 kbit/s is not a
     * bitrate of the rate's MPEG version
     */
    public static Mp3EncoderOptions of(int sampleRate, ChannelLayout layout) {
        return new Builder().format(sampleRate, layout).build();
    }

    /**
     * Returns constant bitrate options at a bitrate for 44.1 kHz stereo input.
     *
     * @apiNote Set the bitrate mode with {@link Builder#cbr(int)} to keep another input format.
     *
     * @param bitrate the bitrate in bits per second, an MPEG-1 Layer III bitrate
     * @return the options
     * @throws IllegalArgumentException if the bitrate is not an MPEG-1 bitrate
     */
    public static Mp3EncoderOptions ofConstantBitrate(int bitrate) {
        return new Builder().cbr(bitrate).build();
    }

    /**
     * Returns variable bitrate options at a quality for 44.1 kHz stereo input.
     *
     * @apiNote Set the bitrate mode with {@link Builder#vbr(int)} to keep another input format.
     *
     * @param quality the quality, from 0 (best, largest) to 9 (smallest); a fraction such as 2.5 lies
     * between the integer qualities around it
     * @return the options
     * @throws IllegalArgumentException if {@code quality} is out of range
     */
    public static Mp3EncoderOptions ofVariableBitrate(double quality) {
        return new Builder().vbr(quality).build();
    }

    /**
     * Returns average bitrate options for 44.1 kHz stereo input.
     *
     * @apiNote Set the bitrate mode with {@link Builder#abr(int)} to keep another input format.
     *
     * @param bitrate the target average in bits per second, from 32 to 320 kbit/s
     * @return the options
     * @throws IllegalArgumentException if the bitrate is out of range
     */
    public static Mp3EncoderOptions ofAverageBitrate(int bitrate) {
        return new Builder().abr(bitrate).build();
    }

    /**
     * Returns options for interactive streaming: the defaults without the bit reservoir, so every
     * frame decodes on its own and a lost frame never damages the next.
     *
     * @return the options
     */
    public static Mp3EncoderOptions forRealtime() {
        return new Builder().bitReservoir(false).build();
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
     * {@return the input sampling rate in hertz, one of the nine Layer III rates; 44100 by default}
     *
     * <p>The rate selects the MPEG version: 32, 44.1 and 48 kHz are MPEG-1 (1152 samples per frame,
     * 32 to 320 kbit/s), 16, 22.05 and 24 kHz MPEG-2 and 8, 11.025 and 12 kHz MPEG-2.5 (576 samples
     * per frame, 8 to 160 kbit/s).
     */
    public int sampleRate() {
        return sampleRate;
    }

    /**
     * {@return the input channel layout, mono or stereo; {@link ChannelLayout#STEREO} by default}
     */
    public ChannelLayout layout() {
        return layout;
    }

    /**
     * {@return the bitrate control; {@link Mp3BitrateMode#CBR} by default}
     *
     * <table class="striped">
     * <caption>Bitrate modes</caption>
     * <thead><tr><th scope="col">Mode</th><th scope="col">Setting</th><th scope="col">Result</th></tr>
     * </thead>
     * <tbody>
     * <tr><th scope="row">{@link Mp3BitrateMode#CBR}</th><td>{@link #bitrate()}, one of the version's
     * bitrates</td><td>every frame at that bitrate</td></tr>
     * <tr><th scope="row">{@link Mp3BitrateMode#VBR}</th><td>{@link #vbrQuality()}, 0 (best) to 9</td>
     * <td>frames between the version's lowest and highest bitrate</td></tr>
     * <tr><th scope="row">{@link Mp3BitrateMode#ABR}</th><td>{@link #bitrate()}, any rate the version
     * spans</td><td>variable frames averaging about that bitrate</td></tr>
     * </tbody>
     * </table>
     */
    public Mp3BitrateMode bitrateMode() {
        return bitrateMode;
    }

    /**
     * {@return the constant or average bitrate in bits per second, which variable bitrate mode
     * ignores; {@value #DEFAULT_BITRATE} by default}
     *
     * <p>With {@link #freeFormat()} the constant bitrate may be any value from
     * {@value #MIN_FREE_FORMAT_BITRATE} bit/s up to {@value #MAX_FREE_FORMAT_BITRATE} bit/s (MPEG-1) or
     * {@value #MAX_FREE_FORMAT_BITRATE_LSF} bit/s (MPEG-2 and MPEG-2.5).
     */
    public int bitrate() {
        return bitrate;
    }

    /**
     * {@return the variable bitrate quality, from 0 (best) to 9, which the other modes ignore;
     * {@value #DEFAULT_VBR_QUALITY} by default}
     *
     * <p>The quality may be fractional, as LAME's {@code -V 2.5}: its noise level and automatic bandwidth
     * are interpolated linearly between those of the integer qualities around it.
     */
    public double vbrQuality() {
        return vbrQuality;
    }

    /**
     * {@return whether joint stereo frames may code their upper bands as intensity stereo;
     * {@code false} by default}
     *
     * <p>Intensity stereo (ISO/IEC 11172-3 2.4.3.4.9.3, ISO/IEC 13818-3 2.4.3.2) codes the bands from a
     * frequency upwards once, in the left (or mid) channel, with a left/right position per band in place of
     * the right channel's scalefactors; the decoder pans each band between the channels. It saves bits at
     * low bitrates at the price of the phase differences between the channels above that frequency. The
     * encoder starts it at a frequency that falls with the bitrate per channel (or with the variable
     * bitrate quality): 14 kHz from 96 kbit/s per channel down to 4 kHz at 24 kbit/s per channel and below,
     * and only below the lowpass frequency, so 8 kHz streams code none. A frame holding a mixed block codes
     * no intensity stereo, and neither does an MPEG-2 or MPEG-2.5 frame with short blocks (which FFmpeg 8.0
     * decodes unlike LAME and Smalt) or with a band whose channels differ by more than the 21 dB its
     * positions reach. Stereo modes other than {@link Mp3StereoMode#JOINT_STEREO} do not allow it; mono
     * streams ignore it.
     */
    public boolean intensityStereo() {
        return intensityStereo;
    }

    /**
     * {@return whether short block granules are coded as mixed blocks; {@code false} by default}
     *
     * <p>A mixed block ({@code mixed_block_flag}, ISO/IEC 11172-3 2.4.2.7) transforms the two lowest
     * subbands (up to 1.4 kHz at 44.1 kHz) with a long window and the other thirty with three short windows,
     * keeping the frequency resolution of the low frequencies through a transient. The standard windows the
     * two low subbands of the start block before a mixed block and of the stop block after one with the
     * start and stop windows, which do not overlap the long window of the mixed block without error; the
     * encoder therefore analyses those subbands at the switches with the windows that make the standard's
     * synthesis exact, looking one more granule ahead. MPEG-2.5 at 8 kHz, where decoders do not agree on the
     * switch point, refuses the setting.
     */
    public boolean mixedBlocks() {
        return mixedBlocks;
    }

    /**
     * {@return whether frames are coded in free format; {@code false} by default}
     *
     * <p>A free-format frame ({@code bitrate_index} 0, ISO/IEC 11172-3 2.4.2.3) has a fixed size that is
     * none of the bitrate table's; a decoder learns it from the distance between two frame headers. The
     * {@link #bitrate()} may then be any value of the free-format range, giving frames of
     * {@code 144 * bitrate / sampleRate} bytes ({@code 72 *} below 32 kHz), rounded down, with the padding
     * slot keeping the average exact. Free format needs {@link Mp3BitrateMode#CBR}. Not every player decodes
     * it.
     */
    public boolean freeFormat() {
        return freeFormat;
    }

    /**
     * {@return the algorithm complexity, from 0 (fastest) to 9 (slowest, best);
     * {@value #DEFAULT_COMPLEXITY} by default}
     *
     * <p>Like LAME's {@code -q}, whose scale runs the other way, the setting trades encoding speed for
     * quality at the same bitrate:
     *
     * <table class="striped">
     * <caption>Complexity levels</caption>
     * <thead><tr><th scope="col">Complexity</th><th scope="col">Noise refinement passes per band</th>
     * <th scope="col">Huffman region split</th><th scope="col">Rate control step</th></tr></thead>
     * <tbody>
     * <tr><th scope="row">0-1</th><td>none</td><td>fixed</td><td>1 dB</td></tr>
     * <tr><th scope="row">2-3</th><td>1</td><td>fixed</td><td>0.5 dB</td></tr>
     * <tr><th scope="row">4-6</th><td>2</td><td>fixed</td><td>0.5 dB</td></tr>
     * <tr><th scope="row">7</th><td>2</td><td>searched for the coded frame</td><td>0.5 dB</td></tr>
     * <tr><th scope="row">8</th><td>3</td><td>searched for every trial</td><td>0.5 dB</td></tr>
     * <tr><th scope="row">9</th><td>4</td><td>searched for every trial</td><td>0.5 dB</td></tr>
     * </tbody>
     * </table>
     */
    public int complexity() {
        return complexity;
    }

    /**
     * {@return the de-emphasis the frame headers ask for; {@link Mp3Emphasis#NONE} by default}
     *
     * <p>The field declares that the input was pre-emphasized: the encoder codes the samples as given and
     * filters nothing, as LAME's {@code -e} does.
     */
    public Mp3Emphasis emphasis() {
        return emphasis;
    }

    /**
     * {@return whether the frame headers set the {@code copyright} bit; {@code false} by default}
     */
    public boolean copyright() {
        return copyright;
    }

    /**
     * {@return whether the frame headers set the {@code original/copy} bit, which marks an original;
     * {@code true} by default}
     */
    public boolean original() {
        return original;
    }

    /**
     * {@return whether the frame headers set the {@code private_bit}, which decoders ignore;
     * {@code false} by default}
     */
    public boolean privateBit() {
        return privateBit;
    }

    /**
     * {@return how a stereo stream codes its channels; {@link Mp3StereoMode#JOINT_STEREO} by
     * default}
     */
    public Mp3StereoMode stereoMode() {
        return stereoMode;
    }

    /**
     * {@return the lowpass frequency in hertz, from 1000 to 24000, or empty (the default) for the
     * automatic choice}
     *
     * <p>The automatic frequency grows with the bitrate per channel (or with the quality), from
     * about 3 kHz at 8 kbit/s to 20.5 kHz at 160 kbit/s per channel; {@link #effectiveBandwidth()}
     * returns the frequency applied.
     */
    public OptionalInt bandwidth() {
        return bandwidth == 0 ? OptionalInt.empty() : OptionalInt.of(bandwidth);
    }

    /**
     * Returns the lowpass frequency the encoder applies: {@link #bandwidth()} when set,
     * otherwise the automatic choice for the bitrate or quality; never above 95% of the Nyquist
     * frequency.
     *
     * @return the frequency in hertz
     */
    public int effectiveBandwidth() {
        var nyquist = sampleRate / 2;
        var limit = (int) (nyquist * 0.95);
        if (bandwidth != 0) {
            return Math.min(bandwidth, limit);
        }
        if (bitrateMode == Mp3BitrateMode.VBR) {
            var low = (int) vbrQuality;
            var high = Math.min(low + 1, BANDWIDTH_BY_QUALITY.length - 1);
            var hertz = BANDWIDTH_BY_QUALITY[low]
                    + (vbrQuality - low) * (BANDWIDTH_BY_QUALITY[high] - BANDWIDTH_BY_QUALITY[low]);
            return Math.min((int) hertz, limit);
        }
        var perChannel = bitrate / 1000.0 / layout.channels();
        var table = BANDWIDTH_BY_BITRATE;
        double hertz = table[table.length - 1];
        if (perChannel <= table[0]) {
            hertz = table[1];
        } else {
            for (var i = 2; i < table.length; i += 2) {
                if (perChannel <= table[i]) {
                    var fraction = (perChannel - table[i - 2]) / (table[i] - table[i - 2]);
                    hertz = table[i - 1] + fraction * (table[i + 1] - table[i - 1]);
                    break;
                }
            }
        }
        return Math.min((int) hertz, limit);
    }

    /**
     * {@return whether every frame carries a CRC-16 over its header and side information;
     * {@code false} by default}
     */
    public boolean crc() {
        return crc;
    }

    /**
     * {@return whether frames may store main data in the unused bytes of earlier frames;
     * {@code true} by default}
     */
    public boolean bitReservoir() {
        return bitReservoir;
    }

    @Override
    public boolean equals(Object object) {
        return object instanceof Mp3EncoderOptions that && sampleRate == that.sampleRate && layout.equals(that.layout)
                && bitrateMode == that.bitrateMode && bitrate == that.bitrate
                && Double.compare(vbrQuality, that.vbrQuality) == 0 && stereoMode == that.stereoMode
                && intensityStereo == that.intensityStereo && mixedBlocks == that.mixedBlocks
                && freeFormat == that.freeFormat && complexity == that.complexity && emphasis == that.emphasis
                && copyright == that.copyright && original == that.original && privateBit == that.privateBit
                && bandwidth == that.bandwidth && crc == that.crc && bitReservoir == that.bitReservoir;
    }

    @Override
    public int hashCode() {
        return Objects.hash(sampleRate, layout, bitrateMode, bitrate, vbrQuality, stereoMode, intensityStereo,
                mixedBlocks, freeFormat, complexity, emphasis, copyright, original, privateBit, bandwidth, crc,
                bitReservoir);
    }

    @Override
    public String toString() {
        return "Mp3EncoderOptions[sampleRate=" + sampleRate + ", layout=" + layout + ", bitrateMode=" + bitrateMode
                + ", bitrate=" + bitrate + ", vbrQuality=" + vbrQuality + ", stereoMode=" + stereoMode
                + ", intensityStereo=" + intensityStereo + ", mixedBlocks=" + mixedBlocks + ", freeFormat="
                + freeFormat + ", complexity=" + complexity + ", emphasis=" + emphasis + ", copyright=" + copyright
                + ", original=" + original + ", privateBit=" + privateBit
                + ", bandwidth=" + (bandwidth == 0 ? "auto" : bandwidth) + ", crc=" + crc + ", bitReservoir=" + bitReservoir + "]";
    }

    /**
     * A builder of {@link Mp3EncoderOptions}.
     *
     * <p>Setters reject only {@code null}; {@link #build()} checks the ranges and that the bitrate
     * fits the bitrate mode and the sampling rate's MPEG version. Instances are not thread-safe.
     */
    public static final class Builder {
        private int sampleRate = 44_100;

        private ChannelLayout layout = ChannelLayout.STEREO;

        private Mp3BitrateMode bitrateMode = Mp3BitrateMode.CBR;

        private int bitrate = DEFAULT_BITRATE;

        private double vbrQuality = DEFAULT_VBR_QUALITY;

        private Mp3StereoMode stereoMode = Mp3StereoMode.JOINT_STEREO;

        private boolean intensityStereo;

        private boolean mixedBlocks;

        private boolean freeFormat;

        private int complexity = DEFAULT_COMPLEXITY;

        private Mp3Emphasis emphasis = Mp3Emphasis.NONE;

        private boolean copyright;

        private boolean original = true;

        private boolean privateBit;

        /**
         * The lowpass frequency, or {@code null} for the automatic choice.
         */
        private Integer bandwidth;

        private boolean crc;

        private boolean bitReservoir = true;

        private Builder() {
        }

        private Builder(Mp3EncoderOptions options) {
            this.sampleRate = options.sampleRate;
            this.layout = options.layout;
            this.bitrateMode = options.bitrateMode;
            this.bitrate = options.bitrate;
            this.vbrQuality = options.vbrQuality;
            this.stereoMode = options.stereoMode;
            this.intensityStereo = options.intensityStereo;
            this.mixedBlocks = options.mixedBlocks;
            this.freeFormat = options.freeFormat;
            this.complexity = options.complexity;
            this.emphasis = options.emphasis;
            this.copyright = options.copyright;
            this.original = options.original;
            this.privateBit = options.privateBit;
            this.bandwidth = options.bandwidth == 0 ? null : options.bandwidth;
            this.crc = options.crc;
            this.bitReservoir = options.bitReservoir;
        }

        /**
         * Sets the input format; see {@link Mp3EncoderOptions#sampleRate()} and
         * {@link Mp3EncoderOptions#layout()}.
         *
         * @param sampleRate the sampling rate
         * @param layout the channel layout
         * @return this builder
         */
        public Builder format(int sampleRate, ChannelLayout layout) {
            this.layout = Objects.requireNonNull(layout, "layout");
            this.sampleRate = sampleRate;
            return this;
        }

        /**
         * Sets the bitrate control; see {@link Mp3EncoderOptions#bitrateMode()}.
         *
         * @param bitrateMode the value
         * @return this builder
         */
        public Builder bitrateMode(Mp3BitrateMode bitrateMode) {
            this.bitrateMode = Objects.requireNonNull(bitrateMode, "bitrateMode");
            return this;
        }

        /**
         * Sets the constant or average bitrate; see {@link Mp3EncoderOptions#bitrate()}.
         *
         * @param bitrate the value
         * @return this builder
         */
        public Builder bitrate(int bitrate) {
            this.bitrate = bitrate;
            return this;
        }

        /**
         * Sets the variable bitrate quality; see {@link Mp3EncoderOptions#vbrQuality()}.
         *
         * @param quality the value
         * @return this builder
         */
        public Builder vbrQuality(double quality) {
            this.vbrQuality = quality;
            return this;
        }

        /**
         * Selects a constant bitrate; see {@link Mp3EncoderOptions#bitrateMode()} and
         * {@link Mp3EncoderOptions#bitrate()}.
         *
         * <p>Unlike the {@link Mp3EncoderOptions#ofConstantBitrate(int)} preset, this keeps the input format.
         *
         * @param bitrate the bitrate in bits per second
         * @return this builder
         */
        public Builder cbr(int bitrate) {
            this.bitrate = bitrate;
            this.bitrateMode = Mp3BitrateMode.CBR;
            return this;
        }

        /**
         * Selects a variable bitrate at a quality; see {@link Mp3EncoderOptions#bitrateMode()} and
         * {@link Mp3EncoderOptions#vbrQuality()}.
         *
         * <p>Unlike the {@link Mp3EncoderOptions#ofVariableBitrate(int)} preset, this keeps the input format.
         *
         * @param quality the quality, from 0 (best, largest) to 9 (smallest), fractions allowed
         * @return this builder
         */
        public Builder vbr(double quality) {
            this.vbrQuality = quality;
            this.bitrateMode = Mp3BitrateMode.VBR;
            return this;
        }

        /**
         * Selects an average bitrate; see {@link Mp3EncoderOptions#bitrateMode()} and
         * {@link Mp3EncoderOptions#bitrate()}.
         *
         * <p>Unlike the {@link Mp3EncoderOptions#ofAverageBitrate(int)} preset, this keeps the input format.
         *
         * @param bitrate the target average in bits per second
         * @return this builder
         */
        public Builder abr(int bitrate) {
            this.bitrate = bitrate;
            this.bitrateMode = Mp3BitrateMode.ABR;
            return this;
        }

        /**
         * Sets the stereo coding; see {@link Mp3EncoderOptions#stereoMode()}.
         *
         * @param stereoMode the value
         * @return this builder
         */
        public Builder stereoMode(Mp3StereoMode stereoMode) {
            this.stereoMode = Objects.requireNonNull(stereoMode, "stereoMode");
            return this;
        }

        /**
         * Sets whether joint stereo frames may use intensity stereo; see
         * {@link Mp3EncoderOptions#intensityStereo()}.
         *
         * @param intensityStereo the value
         * @return this builder
         */
        public Builder intensityStereo(boolean intensityStereo) {
            this.intensityStereo = intensityStereo;
            return this;
        }

        /**
         * Sets whether short block granules are coded as mixed blocks; see
         * {@link Mp3EncoderOptions#mixedBlocks()}.
         *
         * @param mixedBlocks the value
         * @return this builder
         */
        public Builder mixedBlocks(boolean mixedBlocks) {
            this.mixedBlocks = mixedBlocks;
            return this;
        }

        /**
         * Sets whether frames are coded in free format; see {@link Mp3EncoderOptions#freeFormat()}.
         *
         * @param freeFormat the value
         * @return this builder
         */
        public Builder freeFormat(boolean freeFormat) {
            this.freeFormat = freeFormat;
            return this;
        }

        /**
         * Sets the algorithm complexity; see {@link Mp3EncoderOptions#complexity()}.
         *
         * @param complexity the value
         * @return this builder
         */
        public Builder complexity(int complexity) {
            this.complexity = complexity;
            return this;
        }

        /**
         * Sets the de-emphasis the headers ask for; see {@link Mp3EncoderOptions#emphasis()}.
         *
         * @param emphasis the value
         * @return this builder
         */
        public Builder emphasis(Mp3Emphasis emphasis) {
            this.emphasis = Objects.requireNonNull(emphasis, "emphasis");
            return this;
        }

        /**
         * Sets the header's {@code copyright} bit; see {@link Mp3EncoderOptions#copyright()}.
         *
         * @param copyright the value
         * @return this builder
         */
        public Builder copyright(boolean copyright) {
            this.copyright = copyright;
            return this;
        }

        /**
         * Sets the header's {@code original/copy} bit; see {@link Mp3EncoderOptions#original()}.
         *
         * @param original the value
         * @return this builder
         */
        public Builder original(boolean original) {
            this.original = original;
            return this;
        }

        /**
         * Sets the header's {@code private_bit}; see {@link Mp3EncoderOptions#privateBit()}.
         *
         * @param privateBit the value
         * @return this builder
         */
        public Builder privateBit(boolean privateBit) {
            this.privateBit = privateBit;
            return this;
        }

        /**
         * Sets an explicit lowpass frequency; see {@link Mp3EncoderOptions#bandwidth()}.
         *
         * @param bandwidth the value
         * @return this builder
         */
        public Builder bandwidth(int bandwidth) {
            this.bandwidth = bandwidth;
            return this;
        }

        /**
         * Selects the automatic lowpass frequency; see {@link Mp3EncoderOptions#bandwidth()}.
         *
         * @return this builder
         */
        public Builder automaticBandwidth() {
            this.bandwidth = null;
            return this;
        }

        /**
         * Sets whether frames carry a CRC; see {@link Mp3EncoderOptions#crc()}.
         *
         * @param crc the value
         * @return this builder
         */
        public Builder crc(boolean crc) {
            this.crc = crc;
            return this;
        }

        /**
         * Sets whether frames may borrow bytes from earlier frames; see
         * {@link Mp3EncoderOptions#bitReservoir()}.
         *
         * @param bitReservoir the value
         * @return this builder
         */
        public Builder bitReservoir(boolean bitReservoir) {
            this.bitReservoir = bitReservoir;
            return this;
        }

        /**
         * Returns the options holding the settings of this builder.
         *
         * @return the options
         * @throws IllegalArgumentException if the sampling rate is not a Layer III rate, the layout is
         * not mono or stereo, the bitrate is not positive, the quality or the complexity is outside 0
         * to 9, an explicit lowpass frequency is outside 1000 to 24000 Hz, a constant bitrate is not a
         * bitrate of the sampling rate's MPEG version (in free format: is outside the free-format range,
         * or gives frames too small for their header and side information), an average bitrate is
         * outside its range, free format is combined with another bitrate mode than constant bitrate,
         * intensity stereo with a stereo mode other than joint stereo, or mixed blocks with 8 kHz
         */
        public Mp3EncoderOptions build() {
            var rateIndex = Mp3EncoderTables.sampleRateIndex(sampleRate);
            if (rateIndex < 0) {
                throw new IllegalArgumentException("sample rate " + sampleRate + " is not one of 8000, 11025, "
                        + "12000, 16000, 22050, 24000, 32000, 44100, 48000");
            }
            Checks.inRange("channel count", layout.channels(), 1, 2);
            Checks.positive("bitrate", bitrate);
            if (!(vbrQuality >= 0 && vbrQuality <= 9)) {
                throw new IllegalArgumentException("VBR quality " + vbrQuality + " is not in [0, 9]");
            }
            Checks.inRange("complexity", complexity, 0, 9);
            if (bandwidth != null) {
                Checks.inRange("bandwidth", bandwidth, 1000, 24000);
            }
            if (intensityStereo && layout.channels() == 2 && stereoMode != Mp3StereoMode.JOINT_STEREO) {
                throw new IllegalArgumentException("intensity stereo needs joint stereo, not " + stereoMode);
            }
            if (mixedBlocks && sampleRate == 8000) {
                throw new IllegalArgumentException("mixed blocks are not coded at 8 kHz, where decoders do not "
                        + "agree on the MPEG-2.5 switch point");
            }
            var mpeg1 = rateIndex < 3;
            var table = Mp3EncoderTables.BITRATES[mpeg1 ? 0 : 1];
            if (freeFormat) {
                if (bitrateMode != Mp3BitrateMode.CBR) {
                    throw new IllegalArgumentException("free format needs constant bitrate, not " + bitrateMode);
                }
                Checks.inRange("free-format bitrate", bitrate, MIN_FREE_FORMAT_BITRATE,
                        mpeg1 ? MAX_FREE_FORMAT_BITRATE : MAX_FREE_FORMAT_BITRATE_LSF);
                var frameBytes = (mpeg1 ? 144L : 72L) * bitrate / sampleRate;
                var overhead = 4 + (crc ? 2 : 0) + Mp3EncoderTables.sideInfoBytes(mpeg1, layout.channels());
                if (frameBytes <= overhead) {
                    throw new IllegalArgumentException(bitrate + " bit/s gives free-format frames of " + frameBytes
                            + " bytes at " + sampleRate + " Hz, too few for their " + overhead
                            + " bytes of header and side information");
                }
            } else if (bitrateMode == Mp3BitrateMode.CBR) {
                var valid = false;
                for (var i = 1; i < table.length; i++) {
                    valid |= table[i] * 1000 == bitrate;
                }
                if (!valid) {
                    throw new IllegalArgumentException(bitrate + " bit/s is not an MPEG-"
                            + (rateIndex < 3 ? "1" : rateIndex < 6 ? "2" : "2.5") + " Layer III bitrate at "
                            + sampleRate + " Hz");
                }
            } else if (bitrateMode == Mp3BitrateMode.ABR) {
                Checks.inRange("average bitrate", bitrate, table[1] * 1000, table[14] * 1000);
            }
            return new Mp3EncoderOptions(this);
        }
    }
}

package com.github.auties00.smalt.video.hevc.encoder;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.MatrixCoefficients;
import com.github.auties00.smalt.internal.check.Checks;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.video.FieldOrder;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;

/**
 * Holds the settings of an {@link HevcEncoder}. Instances are immutable and thread-safe; create them with
 * {@link #builder()} or a preset such as {@link #defaults()}.
 *
 * <p>The picture size is not an option: it is given to the {@link HevcEncoder} constructor.
 */
public final class HevcEncoderOptions {
    /**
     * The smallest HEVC quantizer, the finest quantization, which {@link #quality()} and
     * {@link #minQuantizer()} accept.
     */
    public static final int MIN_QUANTIZER = 0;

    /**
     * The largest HEVC quantizer, the coarsest quantization, which {@link #quality()} and
     * {@link #maxQuantizer()} accept.
     */
    public static final int MAX_QUANTIZER = 51;

    /**
     * The largest number of worker threads.
     */
    private static final int MAX_THREADS = 64;

    /**
     * The largest number of consecutive B pictures.
     */
    private static final int MAX_B_FRAMES = 7;

    /**
     * The largest number of tile columns, that of the highest level.
     */
    private static final int MAX_TILE_COLUMNS = 20;

    /**
     * The largest number of tile rows, that of the highest level.
     */
    private static final int MAX_TILE_ROWS = 22;

    /**
     * The largest number of slices per picture, the most slice segments of the highest level.
     */
    private static final int MAX_SLICES = 600;

    /**
     * The smallest intra refresh period in frames.
     */
    private static final int MIN_INTRA_REFRESH = 2;

    /**
     * The largest intra refresh period in frames.
     */
    private static final int MAX_INTRA_REFRESH = 4096;

    /**
     * The largest number of temporal layers.
     */
    private static final int MAX_TEMPORAL_LAYERS = 4;

    /**
     * The settings of {@link #forFile()}, which {@link #defaults()} also returns.
     */
    private static final HevcEncoderOptions FILE = new Builder().build();

    /**
     * The settings of {@link #forRealtime()}.
     */
    private static final HevcEncoderOptions REALTIME = new Builder()
            .rateControl(HevcRateControl.CONSTANT_BITRATE)
            .bufferSize(Duration.ofMillis(500))
            .quality(32)
            .noPeriodicKeyframes()
            .speed(HevcEncoderSpeed.FASTEST)
            .color(ColorInfo.BT601_LIMITED)
            .packetFormat(HevcPacketFormat.ANNEX_B)
            .quantizers(12, MAX_QUANTIZER)
            .realtime(true)
            .bFrames(0)
            .build();

    /**
     * The settings of {@link #forStillPicture()}.
     */
    private static final HevcEncoderOptions STILL = new Builder()
            .profile(HevcProfile.MAIN_STILL_PICTURE)
            .rateControl(HevcRateControl.CONSTANT_QUALITY)
            .quality(26)
            .color(ColorInfo.JPEG)
            .bFrames(0)
            .build();

    private final Rational frameRate;

    private final Rational timeBase;

    private final HevcProfile profile;

    /**
     * The signaled level, or {@code null} for the lowest level that fits.
     */
    private final HevcLevel level;

    private final int bitDepth;

    private final ChromaFormat chromaFormat;

    private final boolean lossless;

    private final HevcRateControl rateControl;

    private final long bitrate;

    /**
     * The rate at which the buffering verifier fills, or 0 for the default of the mode.
     */
    private final long maxBitrate;

    /**
     * The buffering verifier size, or {@code null} for the default of the mode.
     */
    private final Duration bufferSize;

    private final int quality;

    private final OptionalInt keyframeInterval;

    private final HevcEncoderSpeed speed;

    private final ColorInfo color;

    private final int threads;

    private final HevcPacketFormat packetFormat;

    private final int minQuantizer;

    private final int maxQuantizer;

    private final boolean realtime;

    private final int bFrames;

    private final MediaLimits limits;

    private final HevcPictureHash pictureHash;

    private final Rational sampleAspectRatio;

    private final FieldOrder fieldOrder;

    private final boolean asymmetricPartitions;

    /**
     * The scaling lists, or {@code null} for flat quantization.
     */
    private final HevcScalingLists scalingLists;

    private final boolean weightedPrediction;

    private final double adaptiveQuantizationStrength;

    private final int tileColumns;

    private final int tileRows;

    private final int slices;

    /**
     * The intra refresh period in frames, or 0 for none.
     */
    private final int intraRefresh;

    private final int temporalLayers;

    private final boolean hrd;

    /**
     * The first pass statistics, or {@code null} for a single pass.
     */
    private final HevcFirstPassStats firstPassStats;

    private HevcEncoderOptions(Builder builder) {
        this.frameRate = builder.frameRate;
        this.timeBase = builder.timeBase;
        this.profile = builder.profile;
        this.level = builder.level;
        this.bitDepth = builder.bitDepth;
        this.chromaFormat = builder.chromaFormat;
        this.lossless = builder.lossless;
        this.rateControl = builder.rateControl;
        this.bitrate = builder.bitrate;
        this.maxBitrate = builder.maxBitrate;
        this.bufferSize = builder.bufferSize;
        this.quality = builder.quality;
        this.keyframeInterval = builder.keyframeInterval;
        this.speed = builder.speed;
        this.color = builder.color;
        this.threads = builder.threads;
        this.packetFormat = builder.packetFormat;
        this.minQuantizer = builder.minQuantizer;
        this.maxQuantizer = builder.maxQuantizer;
        this.realtime = builder.realtime;
        this.bFrames = builder.bFrames;
        this.limits = builder.limits;
        this.pictureHash = builder.pictureHash;
        this.sampleAspectRatio = builder.sampleAspectRatio;
        this.fieldOrder = builder.fieldOrder;
        this.asymmetricPartitions = builder.asymmetricPartitions;
        this.scalingLists = builder.scalingLists;
        this.weightedPrediction = builder.weightedPrediction;
        this.adaptiveQuantizationStrength = builder.adaptiveQuantizationStrength;
        this.tileColumns = builder.tileColumns;
        this.tileRows = builder.tileRows;
        this.slices = builder.slices;
        this.intraRefresh = builder.intraRefresh;
        this.temporalLayers = builder.temporalLayers;
        this.hrd = builder.hrd;
        this.firstPassStats = builder.firstPassStats;
    }

    /**
     * Returns the general-purpose settings, which are those of {@link #forFile()}.
     *
     * @return the options
     */
    public static HevcEncoderOptions defaults() {
        return FILE;
    }

    /**
     * Returns the settings for a file or an on-demand stream that a player downloads progressively.
     *
     * <p>The stream is {@link HevcProfile#MAIN} at an {@link HevcRateControl#AVERAGE_BITRATE} of 1 Mbit/s
     * whose buffering verifier fills at twice the bitrate and holds one second at that rate, with an IDR
     * picture every 60 frames (two seconds at the nominal 30 frames per second), three B pictures between
     * anchor pictures ({@link #bFrames()}), {@link HevcEncoderSpeed#BALANCED}, limited-range BT.709 color, one
     * thread, the lowest fitting level, {@link HevcPacketFormat#LENGTH_PREFIXED} packets, no decoded picture
     * hash and the 90 kHz time base {@code 1/90000}. The encoder holds the frames of each group of B pictures
     * until the anchor picture that follows them arrives, and its packets leave in decoding order with
     * decoding timestamps before their presentation timestamps.
     *
     * @apiNote Set the frame rate and bitrate of the stream with {@link Builder#frameRate(Rational)} and
     * {@link Builder#bitrate(long)} on {@link #toBuilder()}, and scale the key frame interval with the frame
     * rate through {@link Builder#keyframeInterval(int)} when the frame rate is not 30.
     *
     * @return the options
     */
    public static HevcEncoderOptions forFile() {
        return FILE;
    }

    /**
     * Returns the settings for real-time transmission, such as a video call.
     *
     * <p>The stream is {@link HevcProfile#MAIN} with I and P pictures only, so decoders output every picture
     * as soon as it is decoded, at a {@link HevcRateControl#CONSTANT_BITRATE} of 1 Mbit/s with a half-second
     * buffer and {@link #realtime()} tuning, with no periodic IDR picture (callers use
     * {@link HevcEncoder#requestKeyframe()} when a receiver loses sync), {@link HevcEncoderSpeed#FASTEST},
     * the quantizer window from 12 to 51, {@link HevcPacketFormat#ANNEX_B} packets, limited-range BT.601
     * color, one thread, the lowest fitting level, the nominal 30 frames per second and the 90 kHz RTP time
     * base {@code 1/90000}.
     *
     * @return the options
     */
    public static HevcEncoderOptions forRealtime() {
        return REALTIME;
    }

    /**
     * Returns the settings for a still image, such as the primary image of a HEIF file.
     *
     * <p>The stream is {@link HevcProfile#MAIN_STILL_PICTURE}, one intra picture at the
     * {@link HevcRateControl#CONSTANT_QUALITY} quantizer 26, with full-range BT.601 color of BT.709 primaries
     * and the sRGB transfer ({@link ColorInfo#JPEG}), {@link HevcEncoderSpeed#BALANCED}, one thread and
     * {@link HevcPacketFormat#LENGTH_PREFIXED} packets.
     *
     * @return the options
     */
    public static HevcEncoderOptions forStillPicture() {
        return STILL;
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
     * {@return the nominal frame rate in frames per second, from 0.001 to 1000, written to the stream's
     * timing information and used by rate control when timestamps are missing; 30 by default}
     *
     * <p>The numerator is at most {@code Integer.MAX_VALUE / 2}, so that it fits the stream timing fields, which
     * hold twice the rate, the field rate, for {@linkplain #fieldOrder() interlaced} video.
     */
    public Rational frameRate() {
        return frameRate;
    }

    /**
     * {@return the unit of the timestamps of accepted frames and produced packets, positive; {@code 1/90000}
     * by default}
     */
    public Rational timeBase() {
        return timeBase;
    }

    /**
     * {@return the profile, which bounds the bit depth, the chroma format and the number of pictures;
     * {@link HevcProfile#MAIN} by default}
     *
     * <p>A still picture profile codes the first frame given to the encoder as the only picture of the
     * stream; {@link #bFrames()}, {@link #keyframeInterval()} and the bitrate settings do not apply.
     */
    public HevcProfile profile() {
        return profile;
    }

    /**
     * {@return the level signaled in the stream, or empty when the encoder chooses the lowest level that fits
     * the picture size, sample rate, bitrate and buffer; empty by default}
     */
    public Optional<HevcLevel> level() {
        return Optional.ofNullable(level);
    }

    /**
     * {@return the bit depth of the luma and chroma samples, from 8 to {@link HevcProfile#maxBitDepth()} of
     * the profile, so up to 12 bits with {@link HevcProfile#MAIN_12} and the other 12-bit profiles; 8 by default}
     */
    public int bitDepth() {
        return bitDepth;
    }

    /**
     * {@return the chroma format of the coded pictures, {@link ChromaFormat#MONOCHROME}, {@link ChromaFormat#YUV420},
     * {@link ChromaFormat#YUV422} or {@link ChromaFormat#YUV444}, one the
     * {@linkplain HevcProfile#supportsChromaFormat(ChromaFormat) profile supports}; {@link ChromaFormat#YUV420} by
     * default}
     *
     * <p>Input pictures of another chroma format are resampled to it; a monochrome stream
     * ({@code chroma_format_idc} 0) codes the luma of Y'CbCr input and drops its chroma, and codes RGB input as the
     * luma of the configured color matrix.
     */
    public ChromaFormat chromaFormat() {
        return chromaFormat;
    }

    /**
     * {@return whether every picture is coded losslessly; {@code false} by default}
     *
     * <p>A lossless stream codes every coding unit with {@code cu_transquant_bypass_flag}, so a decoder
     * reconstructs exactly the Y'CbCr samples the encoder coded: the input's own samples when it is Y'CbCr of the
     * stream's chroma format and bit depth, otherwise the result of converting it to them, which is lossless for
     * 8-bit RGB input with the {@link com.github.auties00.smalt.image.MatrixCoefficients#IDENTITY identity}
     * matrix, full range and 4:4:4 chroma. The loop filters are off, and {@link #rateControl()}, the bitrate
     * settings, {@link #quality()} and the quantizer window do not apply.
     */
    public boolean lossless() {
        return lossless;
    }

    /**
     * {@return the rate control mode; {@link HevcRateControl#AVERAGE_BITRATE} by default}
     *
     * <ul>
     *   <li>{@link HevcRateControl#CONSTANT_QUALITY}: every frame is coded around the quantizer
     *       {@link #quality()}, IDR pictures slightly finer and B pictures slightly coarser; the bitrate,
     *       maximum bitrate and buffer are ignored.</li>
     *   <li>{@link HevcRateControl#AVERAGE_BITRATE}: the long-term average approaches {@link #bitrate()}
     *       while a video buffering verifier of {@link #bufferSize()} filled at {@link #maxBitrate()} bounds
     *       every picture.</li>
     *   <li>{@link HevcRateControl#CONSTANT_BITRATE}: as above with the maximum bitrate equal to the bitrate
     *       by default and a tighter per-frame budget, for real-time transmission.</li>
     * </ul>
     * Every frame quantizer stays inside the window from {@link #minQuantizer()} to {@link #maxQuantizer()};
     * a window narrower than {@value #MIN_QUANTIZER} to {@value #MAX_QUANTIZER} can make a frame miss its
     * rate target. A picture that would underflow the buffering verifier is coded again at coarser quantizers,
     * up to four times; one that still does not fit, because the buffer is smaller than the picture at
     * {@link #maxQuantizer()}, is kept and underflows it.
     */
    public HevcRateControl rateControl() {
        return rateControl;
    }

    /**
     * {@return the target bitrate in bits per second, from 1 to {@code Integer.MAX_VALUE}; 1000000 by
     * default}
     *
     * <p>{@link HevcRateControl#CONSTANT_QUALITY} ignores it.
     */
    public long bitrate() {
        return bitrate;
    }

    /**
     * {@return the rate in bits per second at which the buffering verifier fills, from the bitrate to
     * {@code Integer.MAX_VALUE}, or empty for the default of the mode: the bitrate for
     * {@link HevcRateControl#CONSTANT_BITRATE} and twice the bitrate for
     * {@link HevcRateControl#AVERAGE_BITRATE}; empty by default}
     *
     * <p>{@link HevcRateControl#CONSTANT_QUALITY} ignores it, and does not require it to reach the bitrate.
     */
    public OptionalLong maxBitrate() {
        return maxBitrate == 0 ? OptionalLong.empty() : OptionalLong.of(maxBitrate);
    }

    /**
     * {@return the size of the buffering verifier, as positive playback time at the maximum bitrate of at
     * most {@code Integer.MAX_VALUE} milliseconds, or empty for the default of the mode: half a second for
     * {@link HevcRateControl#CONSTANT_BITRATE} and one second for {@link HevcRateControl#AVERAGE_BITRATE};
     * empty by default}
     */
    public Optional<Duration> bufferSize() {
        return Optional.ofNullable(bufferSize);
    }

    /**
     * {@return the quantizer of {@link HevcRateControl#CONSTANT_QUALITY}, from {@value #MIN_QUANTIZER} (best)
     * to {@value #MAX_QUANTIZER} (worst); 28 by default}
     *
     * <p>Other modes ignore it.
     */
    public int quality() {
        return quality;
    }

    /**
     * {@return the most frames between two IDR pictures, positive, or empty for no periodic IDR picture; 60
     * by default}
     *
     * <p>Without periodic IDR pictures the first frame and {@link HevcEncoder#requestKeyframe()} still
     * produce one, and {@link #intraRefresh()} replaces them. The interval counts frames, not the fields of
     * {@linkplain #fieldOrder() interlaced} video, whose IDR picture is always the first field of a frame.
     */
    public OptionalInt keyframeInterval() {
        return keyframeInterval;
    }

    /**
     * {@return the speed and compression trade-off; {@link HevcEncoderSpeed#BALANCED} by default}
     */
    public HevcEncoderSpeed speed() {
        return speed;
    }

    /**
     * {@return the color description written to the stream and used to convert RGB input;
     * {@link ColorInfo#BT709_LIMITED} by default}
     *
     * <p>RGB input converts as {@link com.github.auties00.smalt.image.ops.ImageOps#toYuv16
     * ImageOps.toYuv16} converts it with this description. The range, primaries, transfer and matrix are
     * written to the video usability information, the chroma siting, when specified, as its
     * {@code chroma_sample_loc_type}, and the mastering display and content light level, when present, as
     * SEI messages of every IDR access unit. The identity matrix, which codes G, B and R as Y, Cb and Cr, needs
     * {@link ChromaFormat#YUV444} pictures.
     */
    public ColorInfo color() {
        return color;
    }

    /**
     * {@return the most threads of the module's shared worker pool that analyze and code the substreams of a
     * picture (its rows of coding tree blocks, or its {@linkplain #tileRows() tiles}) at once, from 1 to 64; 1 by
     * default}
     *
     * <p>The output is the same for every thread count and scheduling.
     */
    public int threads() {
        return threads;
    }

    /**
     * {@return how the NAL units of a packet are delimited and where the parameter sets travel;
     * {@link HevcPacketFormat#LENGTH_PREFIXED} by default}
     */
    public HevcPacketFormat packetFormat() {
        return packetFormat;
    }

    /**
     * {@return the smallest quantizer any frame is coded with, from {@value #MIN_QUANTIZER} to
     * {@link #maxQuantizer()}; {@value #MIN_QUANTIZER} by default}
     */
    public int minQuantizer() {
        return minQuantizer;
    }

    /**
     * {@return the largest quantizer any frame is coded with, from {@link #minQuantizer()} to
     * {@value #MAX_QUANTIZER}; {@value #MAX_QUANTIZER} by default}
     */
    public int maxQuantizer() {
        return maxQuantizer;
    }

    /**
     * {@return whether the encoder is tuned for interactive transmission, where every frame must leave the
     * encoder promptly and at a bounded size; {@code false} by default}
     *
     * <p>Real-time tuning means:
     * <ul>
     *   <li>{@link #bFrames()} is ignored and treated as 0, so every frame produces its packet before
     *       {@link HevcEncoder#encode} returns;</li>
     *   <li>with a bitrate target, IDR pictures after the first are aimed at no more than seven frame
     *       budgets (the bits one frame of the nominal duration may use at the target bitrate), so an IDR
     *       picture does not drain the buffer the following pictures need;</li>
     *   <li>a frame whose timestamp does not increase is accepted rather than rejected (see
     *       {@link HevcEncoder#encode}).</li>
     * </ul>
     */
    public boolean realtime() {
        return realtime;
    }

    /**
     * {@return the number of consecutive B pictures the encoder codes between two anchor pictures, from 0 to
     * 7; 3 by default}
     *
     * <p>B pictures are predicted from the pictures on both sides in display order and cost fewer bits. With
     * two or more, the middle picture of each interval is coded first and referenced by the others (a B
     * pyramid), recursively. B pictures reorder the packets, so packets carry a decoding timestamp earlier
     * than the presentation timestamp, and the encoder holds that many frames before it codes the anchor
     * picture after them. {@link #realtime()} mode, the still picture profiles and streams with
     * {@link #intraRefresh()} or more than one {@linkplain #temporalLayers() temporal layer} code none.
     */
    public int bFrames() {
        return bFrames;
    }

    /**
     * {@return the allocation limits the picture size is checked against; {@link MediaLimits#defaults()} by
     * default}
     */
    public MediaLimits limits() {
        return limits;
    }

    /**
     * {@return the decoded picture hash SEI message attached to every picture; {@link HevcPictureHash#NONE} by
     * default}
     */
    public HevcPictureHash pictureHash() {
        return pictureHash;
    }

    /**
     * {@return the sample aspect ratio, the width of a sample over its height, written to the video
     * usability information; 1:1 by default}
     *
     * <p>Both terms are from 1 to 65535. A square ratio is written as no ratio, which a decoder reads as
     * unspecified; a ratio of ITU-T H.265 Table E.1 in lowest terms as its {@code aspect_ratio_idc}, any other in
     * lowest terms as {@code EXTENDED_SAR}.
     */
    public Rational sampleAspectRatio() {
        return sampleAspectRatio;
    }

    /**
     * {@return how the rows of the input frames are scanned in time; {@link FieldOrder#PROGRESSIVE} by default}
     *
     * <p>An interlaced input frame holds two interleaved fields: rows 0, 2, 4 and so on form the top field, the
     * other rows the bottom field, and {@link FieldOrder#TOP_FIRST} means the top field was sampled first. HEVC has
     * no field coding tools: the encoder codes each field as a picture of half the frame's height, in the field
     * order, and signals a field sequence ({@code field_seq_flag} and {@code general_interlaced_source_flag} 1,
     * ITU-T H.265 E.2.1) with a picture timing SEI message per picture whose {@code pic_struct} gives the field's
     * parity (1 for a top field, 2 for a bottom one), so that decoders weave the fields back into frames. The
     * chroma rows of a 4:2:0 frame alternate between the fields as its luma rows do. The frame height must be
     * even, the timing information holds the field rate, and still picture profiles code progressive frames only.
     */
    public FieldOrder fieldOrder() {
        return fieldOrder;
    }

    /**
     * {@return whether inter coding units of 16x16 samples and larger may be split into two prediction units of a
     * quarter and three quarters of their height or width, the asymmetric motion partitions
     * ({@code amp_enabled_flag}); {@code false} by default}
     *
     * <p>The encoder tries the four asymmetric partitionings wherever it tries the symmetric ones, from
     * {@link HevcEncoderSpeed#BALANCED} on, which fits the motion of objects that cover part of a block more
     * closely, at some cost in encoding time.
     */
    public boolean asymmetricPartitions() {
        return asymmetricPartitions;
    }

    /**
     * {@return the scaling lists that weigh the quantization of each transform coefficient by its frequency, or
     * empty for flat quantization; empty by default}
     *
     * <p>With lists the sequence parameter set sets {@code scaling_list_enabled_flag}, and carries the lists
     * unless they are the {@linkplain HevcScalingLists#defaults() defaults}, which decoders know. The encoder
     * quantizes each coefficient with the quantizer step its list's weight scales, so the frequencies a list
     * weighs up cost fewer bits and lose more detail. A {@linkplain #lossless() lossless} stream bypasses
     * quantization, so the lists have no effect on it.
     */
    public Optional<HevcScalingLists> scalingLists() {
        return Optional.ofNullable(scalingLists);
    }

    /**
     * {@return whether P and B pictures may weight and offset the samples of their reference pictures, explicit
     * weighted sample prediction ({@code weighted_pred_flag} and {@code weighted_bipred_flag}); {@code false} by
     * default}
     *
     * <p>For each reference picture of each picture the encoder estimates, from the mean and the spread of the
     * source samples of the two pictures, the weight and the offset of each component that make the reference look
     * like the picture, as a fade to or from black or a change of brightness needs, and codes them in the slice
     * header ({@code pred_weight_table()}) when they differ from the identity; the motion search then compares the
     * picture with the weighted reference. Without a change of brightness the weights stay the identity and cost a
     * few bits per slice.
     */
    public boolean weightedPrediction() {
        return weightedPrediction;
    }

    /**
     * {@return the strength of adaptive quantization, from 0, which codes every coding tree unit at the picture's
     * quantizer, to 2; 0 by default}
     *
     * <p>Above 0, each coding tree unit is coded at a quantizer offset from the picture's by the binary logarithm of
     * its luma texture energy relative to the picture's geometric mean, times three quarters of the strength,
     * rounded and kept within six steps either way and within the range of the quantizer: flat areas, where coding
     * noise shows, get finer quantizers and busy areas, which hide it, coarser ones. The picture parameter set then
     * enables {@code cu_qp_delta_enabled_flag} with one quantization group per coding tree unit, and the first
     * transform unit with coefficients of each coding tree unit codes the offset from the quantizer of the coding
     * tree unit before it. A {@linkplain #lossless() lossless} stream bypasses quantization and ignores it.
     */
    public double adaptiveQuantizationStrength() {
        return adaptiveQuantizationStrength;
    }

    /**
     * {@return the number of tile columns each picture is divided into, from 1 to 20; 1 by default}
     *
     * <p>See {@link #tileRows()}.
     */
    public int tileColumns() {
        return tileColumns;
    }

    /**
     * {@return the number of tile rows each picture is divided into, from 1 to 22; 1 by default}
     *
     * <p>With more than one tile the picture is divided into a grid of tiles of whole coding tree blocks of as
     * even a size as possible ({@code uniform_spacing_flag}), which are coded independently of one another: no
     * prediction and no entropy coding state crosses a tile boundary, though the loop filters do. Each tile is one
     * substream that decoders may decode in parallel and that the encoder decides and codes on a thread of its own,
     * instead of the wavefront substreams of the rows of coding tree blocks, which tiles replace. The profiles
     * require every tile column to be at least 256 samples (four coding tree blocks) wide, and the level bounds the
     * number of tile columns and rows, which the {@link HevcEncoder} constructor checks.
     */
    public int tileRows() {
        return tileRows;
    }

    /**
     * {@return the number of slices each picture is divided into, from 1 to 600; 1 by default}
     *
     * <p>Without tiles each slice covers whole rows of coding tree blocks, with tiles whole tiles, divided as
     * evenly as possible; a picture with fewer rows, or tiles, has one slice per row, or tile. Each slice is a NAL
     * unit of its own that decodes independently of the others: no prediction and no entropy coding state crosses
     * a slice boundary, so a lost slice does not damage the others, at some cost in compression, while the loop
     * filters still cross it. The level bounds the number of slices, which the {@link HevcEncoder} constructor
     * checks.
     */
    public int slices() {
        return slices;
    }

    /**
     * {@return the number of frames over which periodic intra refresh sweeps the picture, from 2 to 4096, or empty
     * for no intra refresh; empty by default}
     *
     * <p>With intra refresh the encoder codes an IDR picture first and on {@link HevcEncoder#requestKeyframe()},
     * and P pictures otherwise: neither {@link #keyframeInterval()} nor scene cuts produce IDR pictures. Each P
     * picture codes a band of {@code ceil(rows / frames)} rows of coding tree blocks as intra coding units, the
     * bands of a cycle covering the picture from top to bottom, so a cycle lasts {@code ceil(rows / band)}
     * pictures, at most the given number. The rows that a cycle refreshed predict only from rows it refreshed: a
     * slice whose loop filters do not cross its upper boundary ({@code slice_loop_filter_across_slices_enabled_flag}
     * 0) starts below the refreshed rows, and their motion vectors reach no sample of the reference picture below
     * its refreshed rows, interpolation taps included. The first picture of each cycle carries a recovery point SEI
     * message (and, in the {@link HevcPacketFormat#ANNEX_B} format, the parameter sets), so a decoder that starts
     * there, or recovers from a loss there, outputs exact pictures from the last picture of the cycle on. The size
     * of every picture stays close to the size of a P picture, which suits real-time transmission. The stream uses
     * one reference picture and no B pictures, and it cannot be combined with {@link #temporalLayers()} or tiles.
     */
    public OptionalInt intraRefresh() {
        return intraRefresh == 0 ? OptionalInt.empty() : OptionalInt.of(intraRefresh);
    }

    /**
     * {@return the number of temporal layers, from 1 to 4; 1 by default}
     *
     * <p>With {@code n} layers the frames repeat a pattern of {@code 2^(n - 1)} frames whose first frame is in
     * layer 0: with two layers 0, 1; with three 0, 2, 1, 2; with four 0, 3, 2, 3, 1, 3, 2, 3. A frame of layer
     * {@code t} above 0 is predicted from the latest frame of a lower layer, a frame of layer 0 from the latest
     * frame of layer 0, and the frames of the highest layer are not reference pictures, so the frames of any layer
     * and the layers below it form a stream that decodes on its own at a fraction of the frame rate: a decoder or a
     * middlebox keeps the NAL units whose {@code TemporalId} ({@code nuh_temporal_id_plus1 - 1}) is at most the
     * layer it wants. The parameter sets announce the sub-layers with {@code sps_temporal_id_nesting_flag} 1, so a
     * decoder may switch up to a higher layer at any picture. Frames of layer {@code t} are coded {@code 2 * t}
     * quantizer steps coarser. The stream uses no B pictures, and more than one layer cannot be combined with
     * {@link #intraRefresh()} or {@link #hrd()}.
     */
    public int temporalLayers() {
        return temporalLayers;
    }

    /**
     * {@return whether the stream signals a hypothetical reference decoder (ITU-T H.265 Annex C) that it conforms
     * to, as broadcast transport streams require; {@code false} by default}
     *
     * <p>The video usability information then carries NAL HRD parameters with one schedule: the
     * {@linkplain #maxBitrate() maximum bitrate} rounded down to a multiple of 64 bits per second as the delivery
     * rate, and the {@linkplain #bufferSize() buffer} in bits rounded down to a multiple of 16 as the coded picture
     * buffer. Every IRAP access unit carries a buffering period SEI message and every access unit a picture timing
     * SEI message with its removal and output delays, and rate control keeps every access unit inside that buffer,
     * so that each arrives before its removal time, as far as the {@linkplain #maxQuantizer() quantizer window}
     * allows. The first access unit is removed when nine tenths of the buffer has arrived, and access unit
     * {@code n} in decoding order {@code n} picture periods later (field periods for
     * {@linkplain #fieldOrder() interlaced} input), whatever the frame timestamps, which suits input at the nominal
     * {@linkplain #frameRate() frame rate}; the timing information declares that rate fixed. Every access unit
     * starts with an access unit delimiter and every IRAP access unit carries the parameter sets, also in the
     * {@link HevcPacketFormat#LENGTH_PREFIXED} format (whose configuration record then marks its arrays
     * incomplete), and the decoder counts every byte of a packet, a length prefix as the four-byte start code it
     * becomes: the stream it checks is the byte stream a transport stream multiplexer makes of the packets.
     * <ul>
     *   <li>With {@link HevcRateControl#CONSTANT_BITRATE} the decoder receives the stream at exactly the bitrate
     *       ({@code cbr_flag} 1): whenever the buffer would overflow, the access unit is padded with filler data
     *       NAL units, so the stream's rate is constant, as a transport stream multiplex needs.</li>
     *   <li>With {@link HevcRateControl#AVERAGE_BITRATE} the delivery is variable ({@code cbr_flag} 0) and no
     *       filler is added.</li>
     * </ul>
     * The signaling needs a bitrate mode and a lossy stream of moving pictures in one temporal layer (the
     * parameters of a lower sub-layer would describe a stream the encoder does not check); with
     * {@code CONSTANT_BITRATE} the maximum bitrate must be the bitrate. At the maximum bitrate the buffer must last at
     * least two picture periods and less than 2^24 periods of the 90 kHz clock (about 186 seconds), which the
     * {@link HevcEncoder} constructor checks. The decoder's parameters are fixed for the whole stream, so
     * {@link HevcEncoder#setTargetBitrate(long)} is refused.
     */
    public boolean hrd() {
        return hrd;
    }

    /**
     * {@return the first pass statistics of the video, which make the encode the second pass of a two-pass
     * encode, or empty for a single pass; empty by default}
     *
     * <p>An {@link HevcFirstPass} measures them. With them, an {@link HevcRateControl#AVERAGE_BITRATE} encode
     * spends its bits over the whole video instead of picture by picture: complex passages get the bits simple
     * ones save, and the total size of the packets of the measured pictures comes close to the
     * {@linkplain #bitrate() bitrate} times their duration ({@link HevcFirstPassStats#duration()}). The buffering
     * verifier still bounds every picture, which is coded again only when it would underflow it, never to correct
     * its size towards the plan. The second pass expects the frames of the first pass, in the same order and with
     * the same timestamps, and the same options apart from the speed, the thread count, the bitrate and these
     * statistics; frames beyond the measured ones are coded as in a single pass, and a
     * {@linkplain HevcEncoder#setTargetBitrate(long) new target bitrate} applies to the measured pictures not yet
     * coded. The statistics need lossy {@link HevcRateControl#AVERAGE_BITRATE} coding of moving pictures outside
     * {@link #realtime()} mode, and the picture size they were measured at.
     *
     * @apiNote For a stream of a target size, set the bitrate to the size in bits divided by
     * {@link HevcFirstPassStats#duration()} in seconds.
     */
    public Optional<HevcFirstPassStats> firstPassStats() {
        return Optional.ofNullable(firstPassStats);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof HevcEncoderOptions that
                && frameRate.equals(that.frameRate)
                && timeBase.equals(that.timeBase)
                && profile == that.profile
                && level == that.level
                && bitDepth == that.bitDepth
                && chromaFormat == that.chromaFormat
                && lossless == that.lossless
                && rateControl == that.rateControl
                && bitrate == that.bitrate
                && maxBitrate == that.maxBitrate
                && Objects.equals(bufferSize, that.bufferSize)
                && quality == that.quality
                && keyframeInterval.equals(that.keyframeInterval)
                && speed == that.speed
                && color.equals(that.color)
                && threads == that.threads
                && packetFormat == that.packetFormat
                && minQuantizer == that.minQuantizer
                && maxQuantizer == that.maxQuantizer
                && realtime == that.realtime
                && bFrames == that.bFrames
                && limits.equals(that.limits)
                && pictureHash == that.pictureHash
                && sampleAspectRatio.equals(that.sampleAspectRatio)
                && fieldOrder == that.fieldOrder
                && asymmetricPartitions == that.asymmetricPartitions
                && Objects.equals(scalingLists, that.scalingLists)
                && weightedPrediction == that.weightedPrediction
                && Double.compare(adaptiveQuantizationStrength, that.adaptiveQuantizationStrength) == 0
                && tileColumns == that.tileColumns
                && tileRows == that.tileRows
                && slices == that.slices
                && intraRefresh == that.intraRefresh
                && temporalLayers == that.temporalLayers
                && hrd == that.hrd
                && Objects.equals(firstPassStats, that.firstPassStats);
    }

    @Override
    public int hashCode() {
        return Objects.hash(frameRate, timeBase, profile, level, bitDepth, chromaFormat, lossless, rateControl, bitrate,
                maxBitrate, bufferSize, quality, keyframeInterval, speed, color, threads, packetFormat, minQuantizer,
                maxQuantizer, realtime, bFrames, limits, pictureHash, sampleAspectRatio, fieldOrder,
                asymmetricPartitions, scalingLists, weightedPrediction, adaptiveQuantizationStrength, tileColumns,
                tileRows, slices, intraRefresh, temporalLayers, hrd, firstPassStats);
    }

    @Override
    public String toString() {
        return "HevcEncoderOptions[frameRate=" + frameRate + ", timeBase=" + timeBase + ", profile=" + profile
                + ", level=" + (level == null ? "automatic" : level) + ", bitDepth=" + bitDepth + ", chromaFormat="
                + chromaFormat + ", lossless=" + lossless + ", rateControl=" + rateControl + ", bitrate=" + bitrate
                + ", maxBitrate=" + (maxBitrate == 0 ? "default" : maxBitrate)
                + ", bufferSize=" + (bufferSize == null ? "default" : bufferSize) + ", quality=" + quality
                + ", keyframeInterval=" + keyframeInterval + ", speed=" + speed + ", color=" + color + ", threads="
                + threads + ", packetFormat=" + packetFormat + ", quantizers=" + minQuantizer + ".." + maxQuantizer
                + ", realtime=" + realtime + ", bFrames=" + bFrames + ", limits=" + limits + ", pictureHash="
                + pictureHash + ", sampleAspectRatio=" + sampleAspectRatio + ", fieldOrder=" + fieldOrder
                + ", asymmetricPartitions=" + asymmetricPartitions + ", scalingLists="
                + (scalingLists == null ? "flat" : scalingLists) + ", weightedPrediction=" + weightedPrediction
                + ", adaptiveQuantizationStrength=" + adaptiveQuantizationStrength
                + ", tiles=" + tileColumns + "x" + tileRows + ", slices=" + slices + ", intraRefresh="
                + (intraRefresh == 0 ? "none" : intraRefresh) + ", temporalLayers=" + temporalLayers + ", hrd=" + hrd
                + ", firstPassStats=" + (firstPassStats == null ? "none" : firstPassStats) + "]";
    }

    /**
     * A builder of {@link HevcEncoderOptions}, starting from {@link HevcEncoderOptions#defaults()} or from
     * the options it was created from.
     *
     * <p>Setters reject only {@code null}; {@link #build()} checks the values and how they combine. A builder
     * may build repeatedly. Instances are not thread-safe.
     */
    public static final class Builder {
        private Rational frameRate;

        private Rational timeBase;

        private HevcProfile profile;

        private HevcLevel level;

        private int bitDepth;

        private ChromaFormat chromaFormat;

        private boolean lossless;

        private HevcRateControl rateControl;

        private long bitrate;

        private long maxBitrate;

        private boolean explicitMaxBitrate;

        private Duration bufferSize;

        private int quality;

        private OptionalInt keyframeInterval;

        private HevcEncoderSpeed speed;

        private ColorInfo color;

        private int threads;

        private HevcPacketFormat packetFormat;

        private int minQuantizer;

        private int maxQuantizer;

        private boolean realtime;

        private int bFrames;

        private MediaLimits limits;

        private HevcPictureHash pictureHash;

        private Rational sampleAspectRatio;

        private FieldOrder fieldOrder;

        private boolean asymmetricPartitions;

        private HevcScalingLists scalingLists;

        private boolean weightedPrediction;

        private double adaptiveQuantizationStrength;

        private int tileColumns;

        private int tileRows;

        private int slices;

        private int intraRefresh;

        private int temporalLayers;

        private boolean hrd;

        private HevcFirstPassStats firstPassStats;

        private Builder() {
            frameRate = new Rational(30, 1);
            timeBase = new Rational(1, 90_000);
            profile = HevcProfile.MAIN;
            bitDepth = 8;
            chromaFormat = ChromaFormat.YUV420;
            rateControl = HevcRateControl.AVERAGE_BITRATE;
            bitrate = 1_000_000;
            quality = 28;
            keyframeInterval = OptionalInt.of(60);
            speed = HevcEncoderSpeed.BALANCED;
            color = ColorInfo.BT709_LIMITED;
            threads = 1;
            packetFormat = HevcPacketFormat.LENGTH_PREFIXED;
            minQuantizer = MIN_QUANTIZER;
            maxQuantizer = MAX_QUANTIZER;
            bFrames = 3;
            limits = MediaLimits.DEFAULT;
            pictureHash = HevcPictureHash.NONE;
            sampleAspectRatio = new Rational(1, 1);
            fieldOrder = FieldOrder.PROGRESSIVE;
            tileColumns = 1;
            tileRows = 1;
            slices = 1;
            temporalLayers = 1;
        }

        private Builder(HevcEncoderOptions from) {
            frameRate = from.frameRate;
            timeBase = from.timeBase;
            profile = from.profile;
            level = from.level;
            bitDepth = from.bitDepth;
            chromaFormat = from.chromaFormat;
            lossless = from.lossless;
            rateControl = from.rateControl;
            bitrate = from.bitrate;
            maxBitrate = from.maxBitrate;
            explicitMaxBitrate = from.maxBitrate != 0;
            bufferSize = from.bufferSize;
            quality = from.quality;
            keyframeInterval = from.keyframeInterval;
            speed = from.speed;
            color = from.color;
            threads = from.threads;
            packetFormat = from.packetFormat;
            minQuantizer = from.minQuantizer;
            maxQuantizer = from.maxQuantizer;
            realtime = from.realtime;
            bFrames = from.bFrames;
            limits = from.limits;
            pictureHash = from.pictureHash;
            sampleAspectRatio = from.sampleAspectRatio;
            fieldOrder = from.fieldOrder;
            asymmetricPartitions = from.asymmetricPartitions;
            scalingLists = from.scalingLists;
            weightedPrediction = from.weightedPrediction;
            adaptiveQuantizationStrength = from.adaptiveQuantizationStrength;
            tileColumns = from.tileColumns;
            tileRows = from.tileRows;
            slices = from.slices;
            intraRefresh = from.intraRefresh;
            temporalLayers = from.temporalLayers;
            hrd = from.hrd;
            firstPassStats = from.firstPassStats;
        }

        /**
         * Sets the nominal frame rate; see {@link HevcEncoderOptions#frameRate()}.
         *
         * @param frameRate the value
         * @return this builder
         */
        public Builder frameRate(Rational frameRate) {
            this.frameRate = Objects.requireNonNull(frameRate, "frameRate");
            return this;
        }

        /**
         * Sets the time base of the timestamps; see {@link HevcEncoderOptions#timeBase()}.
         *
         * @param timeBase the value
         * @return this builder
         */
        public Builder timeBase(Rational timeBase) {
            this.timeBase = Objects.requireNonNull(timeBase, "timeBase");
            return this;
        }

        /**
         * Sets the profile; see {@link HevcEncoderOptions#profile()}.
         *
         * @param profile the value
         * @return this builder
         */
        public Builder profile(HevcProfile profile) {
            this.profile = Objects.requireNonNull(profile, "profile");
            return this;
        }

        /**
         * Sets the signaled level; see {@link HevcEncoderOptions#level()}.
         *
         * @param level the value
         * @return this builder
         */
        public Builder level(HevcLevel level) {
            this.level = Objects.requireNonNull(level, "level");
            return this;
        }

        /**
         * Lets the encoder choose the lowest level that fits the stream; see
         * {@link HevcEncoderOptions#level()}.
         *
         * @return this builder
         */
        public Builder automaticLevel() {
            this.level = null;
            return this;
        }

        /**
         * Sets the bit depth of the samples; see {@link HevcEncoderOptions#bitDepth()}.
         *
         * @param bitDepth the value
         * @return this builder
         */
        public Builder bitDepth(int bitDepth) {
            this.bitDepth = bitDepth;
            return this;
        }

        /**
         * Sets the chroma format of the coded pictures; see {@link HevcEncoderOptions#chromaFormat()}.
         *
         * @param chromaFormat the value
         * @return this builder
         */
        public Builder chromaFormat(ChromaFormat chromaFormat) {
            this.chromaFormat = Objects.requireNonNull(chromaFormat, "chromaFormat");
            return this;
        }

        /**
         * Sets whether the pictures are coded losslessly; see {@link HevcEncoderOptions#lossless()}.
         *
         * @param lossless the value
         * @return this builder
         */
        public Builder lossless(boolean lossless) {
            this.lossless = lossless;
            return this;
        }

        /**
         * Sets the rate control mode; see {@link HevcEncoderOptions#rateControl()}.
         *
         * @param rateControl the value
         * @return this builder
         */
        public Builder rateControl(HevcRateControl rateControl) {
            this.rateControl = Objects.requireNonNull(rateControl, "rateControl");
            return this;
        }

        /**
         * Sets the target bitrate; see {@link HevcEncoderOptions#bitrate()}.
         *
         * @param bitrate the value
         * @return this builder
         */
        public Builder bitrate(long bitrate) {
            this.bitrate = bitrate;
            return this;
        }

        /**
         * Sets the rate at which the buffering verifier fills; see {@link HevcEncoderOptions#maxBitrate()}.
         *
         * @param maxBitrate the value
         * @return this builder
         */
        public Builder maxBitrate(long maxBitrate) {
            this.maxBitrate = maxBitrate;
            this.explicitMaxBitrate = true;
            return this;
        }

        /**
         * Restores the default maximum bitrate of the rate control mode; see
         * {@link HevcEncoderOptions#maxBitrate()}.
         *
         * @return this builder
         */
        public Builder automaticMaxBitrate() {
            this.maxBitrate = 0;
            this.explicitMaxBitrate = false;
            return this;
        }

        /**
         * Sets the size of the buffering verifier; see {@link HevcEncoderOptions#bufferSize()}.
         *
         * @param bufferSize the value
         * @return this builder
         */
        public Builder bufferSize(Duration bufferSize) {
            this.bufferSize = Objects.requireNonNull(bufferSize, "bufferSize");
            return this;
        }

        /**
         * Restores the default buffer size of the rate control mode; see
         * {@link HevcEncoderOptions#bufferSize()}.
         *
         * @return this builder
         */
        public Builder automaticBufferSize() {
            this.bufferSize = null;
            return this;
        }

        /**
         * Sets the quantizer of constant quality coding; see {@link HevcEncoderOptions#quality()}.
         *
         * @param quality the value
         * @return this builder
         */
        public Builder quality(int quality) {
            this.quality = quality;
            return this;
        }

        /**
         * Sets the most frames between two IDR pictures; see {@link HevcEncoderOptions#keyframeInterval()}.
         *
         * @param frames the value
         * @return this builder
         */
        public Builder keyframeInterval(int frames) {
            this.keyframeInterval = OptionalInt.of(frames);
            return this;
        }

        /**
         * Removes the periodic IDR pictures; see {@link HevcEncoderOptions#keyframeInterval()}.
         *
         * @return this builder
         */
        public Builder noPeriodicKeyframes() {
            this.keyframeInterval = OptionalInt.empty();
            return this;
        }

        /**
         * Sets the speed and compression trade-off; see {@link HevcEncoderOptions#speed()}.
         *
         * @param speed the value
         * @return this builder
         */
        public Builder speed(HevcEncoderSpeed speed) {
            this.speed = Objects.requireNonNull(speed, "speed");
            return this;
        }

        /**
         * Sets the color description; see {@link HevcEncoderOptions#color()}.
         *
         * @param color the value
         * @return this builder
         */
        public Builder color(ColorInfo color) {
            this.color = Objects.requireNonNull(color, "color");
            return this;
        }

        /**
         * Sets the most worker threads; see {@link HevcEncoderOptions#threads()}.
         *
         * @param threads the value
         * @return this builder
         */
        public Builder threads(int threads) {
            this.threads = threads;
            return this;
        }

        /**
         * Sets how NAL units are delimited; see {@link HevcEncoderOptions#packetFormat()}.
         *
         * @param packetFormat the value
         * @return this builder
         */
        public Builder packetFormat(HevcPacketFormat packetFormat) {
            this.packetFormat = Objects.requireNonNull(packetFormat, "packetFormat");
            return this;
        }

        /**
         * Sets the window of frame quantizers; see {@link HevcEncoderOptions#minQuantizer()} and
         * {@link HevcEncoderOptions#maxQuantizer()}.
         *
         * @param minQuantizer the smallest quantizer
         * @param maxQuantizer the largest quantizer
         * @return this builder
         */
        public Builder quantizers(int minQuantizer, int maxQuantizer) {
            this.minQuantizer = minQuantizer;
            this.maxQuantizer = maxQuantizer;
            return this;
        }

        /**
         * Sets the real-time tuning; see {@link HevcEncoderOptions#realtime()}.
         *
         * @param realtime the value
         * @return this builder
         */
        public Builder realtime(boolean realtime) {
            this.realtime = realtime;
            return this;
        }

        /**
         * Sets the number of consecutive B pictures; see {@link HevcEncoderOptions#bFrames()}.
         *
         * @param bFrames the value
         * @return this builder
         */
        public Builder bFrames(int bFrames) {
            this.bFrames = bFrames;
            return this;
        }

        /**
         * Sets the allocation limits; see {@link HevcEncoderOptions#limits()}.
         *
         * @param limits the value
         * @return this builder
         */
        public Builder limits(MediaLimits limits) {
            this.limits = Objects.requireNonNull(limits, "limits");
            return this;
        }

        /**
         * Sets the decoded picture hash; see {@link HevcEncoderOptions#pictureHash()}.
         *
         * @param pictureHash the value
         * @return this builder
         */
        public Builder pictureHash(HevcPictureHash pictureHash) {
            this.pictureHash = Objects.requireNonNull(pictureHash, "pictureHash");
            return this;
        }

        /**
         * Sets the sample aspect ratio; see {@link HevcEncoderOptions#sampleAspectRatio()}.
         *
         * @param sampleAspectRatio the value
         * @return this builder
         */
        public Builder sampleAspectRatio(Rational sampleAspectRatio) {
            this.sampleAspectRatio = Objects.requireNonNull(sampleAspectRatio, "sampleAspectRatio");
            return this;
        }

        /**
         * Sets the field order of the input; see {@link HevcEncoderOptions#fieldOrder()}.
         *
         * @param fieldOrder the value
         * @return this builder
         */
        public Builder fieldOrder(FieldOrder fieldOrder) {
            this.fieldOrder = Objects.requireNonNull(fieldOrder, "fieldOrder");
            return this;
        }

        /**
         * Sets whether asymmetric motion partitions are used; see {@link HevcEncoderOptions#asymmetricPartitions()}.
         *
         * @param asymmetricPartitions the value
         * @return this builder
         */
        public Builder asymmetricPartitions(boolean asymmetricPartitions) {
            this.asymmetricPartitions = asymmetricPartitions;
            return this;
        }

        /**
         * Sets the scaling lists; see {@link HevcEncoderOptions#scalingLists()}.
         *
         * @param scalingLists the value
         * @return this builder
         */
        public Builder scalingLists(HevcScalingLists scalingLists) {
            this.scalingLists = Objects.requireNonNull(scalingLists, "scalingLists");
            return this;
        }

        /**
         * Restores flat quantization, without scaling lists; see {@link HevcEncoderOptions#scalingLists()}.
         *
         * @return this builder
         */
        public Builder flatQuantization() {
            this.scalingLists = null;
            return this;
        }

        /**
         * Sets whether weighted sample prediction is used; see {@link HevcEncoderOptions#weightedPrediction()}.
         *
         * @param weightedPrediction the value
         * @return this builder
         */
        public Builder weightedPrediction(boolean weightedPrediction) {
            this.weightedPrediction = weightedPrediction;
            return this;
        }

        /**
         * Sets the strength of adaptive quantization; see {@link HevcEncoderOptions#adaptiveQuantizationStrength()}.
         *
         * @param strength the value
         * @return this builder
         */
        public Builder adaptiveQuantizationStrength(double strength) {
            this.adaptiveQuantizationStrength = strength;
            return this;
        }

        /**
         * Sets the tile grid; see {@link HevcEncoderOptions#tileColumns()} and {@link HevcEncoderOptions#tileRows()}.
         *
         * @param columns the number of tile columns
         * @param rows the number of tile rows
         * @return this builder
         */
        public Builder tiles(int columns, int rows) {
            this.tileColumns = columns;
            this.tileRows = rows;
            return this;
        }

        /**
         * Sets the number of slices per picture; see {@link HevcEncoderOptions#slices()}.
         *
         * @param slices the value
         * @return this builder
         */
        public Builder slices(int slices) {
            this.slices = slices;
            return this;
        }

        /**
         * Sets the intra refresh period; see {@link HevcEncoderOptions#intraRefresh()}.
         *
         * @param frames the value
         * @return this builder
         */
        public Builder intraRefresh(int frames) {
            this.intraRefresh = frames;
            return this;
        }

        /**
         * Removes intra refresh; see {@link HevcEncoderOptions#intraRefresh()}.
         *
         * @return this builder
         */
        public Builder noIntraRefresh() {
            this.intraRefresh = 0;
            return this;
        }

        /**
         * Sets the number of temporal layers; see {@link HevcEncoderOptions#temporalLayers()}.
         *
         * @param layers the value
         * @return this builder
         */
        public Builder temporalLayers(int layers) {
            this.temporalLayers = layers;
            return this;
        }

        /**
         * Sets whether the stream signals a hypothetical reference decoder; see {@link HevcEncoderOptions#hrd()}.
         *
         * @param hrd the value
         * @return this builder
         */
        public Builder hrd(boolean hrd) {
            this.hrd = hrd;
            return this;
        }

        /**
         * Makes the encode the second pass of a two-pass encode; see {@link HevcEncoderOptions#firstPassStats()}.
         *
         * @param stats the statistics of the first pass
         * @return this builder
         */
        public Builder firstPassStats(HevcFirstPassStats stats) {
            this.firstPassStats = Objects.requireNonNull(stats, "stats");
            return this;
        }

        /**
         * Makes the encode a single pass; see {@link HevcEncoderOptions#firstPassStats()}.
         *
         * @return this builder
         */
        public Builder singlePass() {
            this.firstPassStats = null;
            return this;
        }

        /**
         * Builds the options.
         *
         * @return the options
         * @throws IllegalArgumentException if the frame rate is not in [0.001, 1000] or does not fit the stream
         * timing fields, the time base is not positive, the bitrate is not in [1, {@code Integer.MAX_VALUE}],
         * the maximum bitrate is not in [1, {@code Integer.MAX_VALUE}] or is below the bitrate in a bitrate
         * mode, the buffer size is not positive or exceeds {@code Integer.MAX_VALUE} milliseconds, the quality
         * is not in [0, 51], the key frame interval is not positive, the thread count is not in [1, 64], the B
         * picture count is not in [0, 7], the adaptive quantization strength is not in [0, 2], the quantizer window
         * is not inside [0, 51] or is empty, the bit depth is not in [8, {@link HevcProfile#maxBitDepth()}] of the
         * profile, the sample aspect ratio is not
         * positive or a term exceeds 65535, the profile does not support the chroma format, the color matrix is
         * {@link MatrixCoefficients#IDENTITY} and the chroma format is not {@link ChromaFormat#YUV444}, or the
         * input is interlaced and the profile is a still picture profile, the tile grid is not within 1 to 20
         * columns and 1 to 22 rows, the slice count is not in [1, 600], the intra refresh period is not in
         * [2, 4096] or is combined with more than one temporal layer or tile, the temporal layer count is not in
         * [1, 4], the hypothetical reference decoder is signaled for a constant quality, lossless or still picture
         * stream, with more than one temporal layer or with a {@link HevcRateControl#CONSTANT_BITRATE} maximum bitrate
         * other than the bitrate, or first pass statistics are given to a stream that is not lossy
         * {@link HevcRateControl#AVERAGE_BITRATE} coding of moving pictures outside real-time mode
         */
        public HevcEncoderOptions build() {
            var rate = frameRate.toDouble();
            if (!(rate >= 0.001 && rate <= 1000)) {
                throw new IllegalArgumentException("frame rate " + frameRate + " is not in [0.001, 1000]");
            }
            if (frameRate.numerator() > Integer.MAX_VALUE / 2 || frameRate.denominator() > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("frame rate " + frameRate
                        + " does not fit the stream timing fields");
            }
            if (timeBase.numerator() <= 0 || timeBase.denominator() <= 0) {
                throw new IllegalArgumentException("time base " + timeBase + " is not positive");
            }
            Checks.inRange("bitrate", bitrate, 1, Integer.MAX_VALUE);
            if (explicitMaxBitrate) {
                Checks.inRange("maximum bitrate", maxBitrate, 1, Integer.MAX_VALUE);
                if (rateControl != HevcRateControl.CONSTANT_QUALITY && maxBitrate < bitrate) {
                    throw new IllegalArgumentException("maximum bitrate " + maxBitrate + " is below the bitrate "
                            + bitrate);
                }
            }
            if (bufferSize != null) {
                Checks.positive("buffer size", bufferSize);
                Checks.inRange("buffer size", bufferSize, Duration.ZERO, Duration.ofMillis(Integer.MAX_VALUE));
            }
            Checks.inRange("quality", quality, MIN_QUANTIZER, MAX_QUANTIZER);
            if (keyframeInterval.isPresent()) {
                Checks.positive("keyframe interval", keyframeInterval.getAsInt());
            }
            Checks.inRange("thread count", threads, 1, MAX_THREADS);
            Checks.inRange("B picture count", bFrames, 0, MAX_B_FRAMES);
            if (!(adaptiveQuantizationStrength >= 0 && adaptiveQuantizationStrength <= 2)) {
                throw new IllegalArgumentException("adaptive quantization strength " + adaptiveQuantizationStrength
                        + " is not in [0, 2]");
            }
            Checks.inRange("minimum quantizer", minQuantizer, MIN_QUANTIZER, MAX_QUANTIZER);
            Checks.inRange("maximum quantizer", maxQuantizer, minQuantizer, MAX_QUANTIZER);
            if (bitDepth < 8 || bitDepth > profile.maxBitDepth()) {
                throw new IllegalArgumentException("the " + profile + " profile does not code " + bitDepth
                        + "-bit samples");
            }
            if (sampleAspectRatio.numerator() <= 0 || sampleAspectRatio.denominator() <= 0
                    || sampleAspectRatio.numerator() > 65535 || sampleAspectRatio.denominator() > 65535) {
                throw new IllegalArgumentException("sample aspect ratio " + sampleAspectRatio
                        + " is not positive with terms of at most 65535");
            }
            if (!profile.supportsChromaFormat(chromaFormat)) {
                throw new IllegalArgumentException("the " + profile + " profile does not code " + chromaFormat
                        + " pictures");
            }
            if (color.matrix() == MatrixCoefficients.IDENTITY && chromaFormat != ChromaFormat.YUV444) {
                throw new IllegalArgumentException("the identity color matrix needs 4:4:4 pictures");
            }
            if (fieldOrder.isInterlaced() && profile.stillPicture()) {
                throw new IllegalArgumentException("the " + profile + " profile codes a single progressive picture");
            }
            Checks.inRange("tile column count", tileColumns, 1, MAX_TILE_COLUMNS);
            Checks.inRange("tile row count", tileRows, 1, MAX_TILE_ROWS);
            Checks.inRange("slice count", slices, 1, MAX_SLICES);
            Checks.inRange("temporal layer count", temporalLayers, 1, MAX_TEMPORAL_LAYERS);
            if (intraRefresh != 0) {
                Checks.inRange("intra refresh period", intraRefresh, MIN_INTRA_REFRESH, MAX_INTRA_REFRESH);
                if (temporalLayers > 1) {
                    throw new IllegalArgumentException("intra refresh cannot be combined with temporal layers");
                }
                if (tileColumns * tileRows > 1) {
                    throw new IllegalArgumentException("intra refresh cannot be combined with tiles");
                }
            }
            if (hrd) {
                if (rateControl == HevcRateControl.CONSTANT_QUALITY || lossless || profile.stillPicture()) {
                    throw new IllegalArgumentException("a hypothetical reference decoder needs a lossy bitrate mode "
                            + "stream of moving pictures");
                }
                if (temporalLayers > 1) {
                    throw new IllegalArgumentException("a hypothetical reference decoder cannot be combined with "
                            + "temporal layers");
                }
                if (rateControl == HevcRateControl.CONSTANT_BITRATE && explicitMaxBitrate && maxBitrate != bitrate) {
                    throw new IllegalArgumentException("a constant bitrate hypothetical reference decoder needs the "
                            + "maximum bitrate " + maxBitrate + " to be the bitrate " + bitrate);
                }
            }
            if (firstPassStats != null && (rateControl != HevcRateControl.AVERAGE_BITRATE || realtime || lossless
                    || profile.stillPicture())) {
                throw new IllegalArgumentException("a two-pass encode needs lossy AVERAGE_BITRATE rate control of "
                        + "moving pictures outside real-time mode");
            }
            return new HevcEncoderOptions(this);
        }
    }
}

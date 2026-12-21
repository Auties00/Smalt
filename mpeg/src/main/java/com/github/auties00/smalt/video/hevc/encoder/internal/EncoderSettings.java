package com.github.auties00.smalt.video.hevc.encoder.internal;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.video.h264.encoder.internal.PassRecords;
import com.github.auties00.smalt.video.hevc.encoder.HevcEncoderOptions;
import com.github.auties00.smalt.video.hevc.encoder.HevcEncoderSpeed;
import com.github.auties00.smalt.video.hevc.encoder.HevcLevel;
import com.github.auties00.smalt.video.hevc.encoder.HevcPacketFormat;
import com.github.auties00.smalt.video.hevc.encoder.HevcPictureHash;
import com.github.auties00.smalt.video.hevc.encoder.HevcProfile;
import com.github.auties00.smalt.video.hevc.encoder.HevcRateControl;
import com.github.auties00.smalt.video.hevc.encoder.HevcScalingLists;
import com.github.auties00.smalt.video.hevc.internal.HevcSei;

import java.math.BigInteger;
import java.time.Duration;

/**
 * The resolved settings of one encoder: the picture size with its {@link HevcEncoderOptions}, reduced to the
 * values the engine works with, and the coding structure the parameter sets announce.
 *
 * <p>The pictures the engine codes are the input frames or, for interlaced input, their fields: every size,
 * rate and interval here is that of the coded pictures, except {@link #frameHeight}.
 *
 * <p>The coding tree blocks of a picture are coded in substreams: the rows of coding tree blocks as wavefront
 * substreams ({@code entropy_coding_sync_enabled_flag}) without tiles, the tiles otherwise. The slices of a picture
 * hold whole substreams.
 *
 * <p>Instances come only from {@link #of(int, int, HevcEncoderOptions)}, which validates them, and are
 * immutable.
 */
public final class EncoderSettings {
    /**
     * The largest accepted picture side in pixels.
     */
    private static final int MAX_DIMENSION = 16_888;

    /**
     * The narrowest tile column the profiles allow, in coding tree blocks of 64 samples: 256 luma samples.
     */
    private static final int MIN_TILE_COLUMN_CTBS = 4;

    private static final BigInteger NANOS_PER_SECOND = BigInteger.valueOf(1_000_000_000L);

    /**
     * The options the settings were resolved from.
     */
    final HevcEncoderOptions options;

    /**
     * The picture width the decoder outputs, the input width rounded up to a multiple of {@code SubWidthC}.
     */
    final int width;

    /**
     * The picture height the decoder outputs, the input height rounded up to a multiple of {@code SubHeightC}.
     */
    final int height;

    /**
     * The input width in pixels.
     */
    final int inputWidth;

    /**
     * The height of the pictures the engine accepts in pixels: the input height, or half of it for interlaced
     * input.
     */
    final int inputHeight;

    /**
     * The height of the input frames in pixels.
     */
    final int frameHeight;

    /**
     * Whether each input frame is coded as two field pictures.
     */
    final boolean interlaced;

    /**
     * Whether the bottom field of an interlaced frame is coded first.
     */
    final boolean bottomFirst;

    /**
     * {@code pic_width_in_luma_samples}, a multiple of 8.
     */
    final int codedWidth;

    /**
     * {@code pic_height_in_luma_samples}, a multiple of 8.
     */
    final int codedHeight;

    /**
     * {@code chroma_format_idc}, 0 to 3.
     */
    final int chromaFormatIdc;

    /**
     * The binary logarithm of {@code SubWidthC}.
     */
    final int chromaShiftX;

    /**
     * The binary logarithm of {@code SubHeightC}.
     */
    final int chromaShiftY;

    /**
     * Whether every coding unit is coded with {@code cu_transquant_bypass_flag}.
     */
    final boolean lossless;

    /**
     * The width of the chroma planes of a coded picture, 0 for monochrome.
     */
    final int chromaWidth;

    /**
     * The height of the chroma planes of a coded picture, 0 for monochrome.
     */
    final int chromaHeight;

    /**
     * The luma and chroma bit depth, 8 to 12.
     */
    final int bitDepth;

    /**
     * {@code CtbLog2SizeY}.
     */
    final int log2CtbSize;

    /**
     * {@code PicWidthInCtbsY}.
     */
    final int widthInCtbs;

    /**
     * {@code PicHeightInCtbsY}.
     */
    final int heightInCtbs;

    /**
     * {@code max_transform_hierarchy_depth_intra}.
     */
    final int maxTransformDepthIntra;

    /**
     * {@code max_transform_hierarchy_depth_inter}.
     */
    final int maxTransformDepthInter;

    /**
     * Whether the stream holds exactly one intra picture.
     */
    final boolean stillPicture;

    /**
     * {@code general_level_idc}.
     */
    final int levelIdc;

    /**
     * {@code general_tier_flag}.
     */
    final boolean highTier;

    /**
     * The rate control mode.
     */
    final HevcRateControl rateControl;

    /**
     * The target bitrate in bits per second, 0 for constant quality.
     */
    final int bitrate;

    /**
     * The rate at which the buffering verifier fills in bits per second, 0 for constant quality.
     */
    final int maxBitrate;

    /**
     * The size of the buffering verifier in bits, 0 for constant quality.
     */
    final int bufferBits;

    /**
     * The number of consecutive B pictures between anchor pictures.
     */
    final int bFrames;

    /**
     * The number of reference pictures of a P picture.
     */
    final int references;

    /**
     * The most pictures between two IDR pictures, 0 for no periodic IDR picture.
     */
    final int keyframeInterval;

    /**
     * {@code sps_max_dec_pic_buffering_minus1 + 1}.
     */
    final int maxDecPicBuffering;

    /**
     * {@code sps_max_num_reorder_pics}.
     */
    final int maxNumReorder;

    /**
     * The {@code hash_type} of the decoded picture hash SEI messages, or -1 for none.
     */
    final int hashType;

    /**
     * Whether packets are Annex B access units rather than length-prefixed NAL units.
     */
    final boolean annexB;

    /**
     * The color description.
     */
    final ColorInfo color;

    /**
     * The speed and compression trade-off.
     */
    final HevcEncoderSpeed speed;

    /**
     * {@code amp_enabled_flag}.
     */
    final boolean amp;

    /**
     * The scaling lists, or {@code null} for flat quantization.
     */
    final HevcScalingLists scalingLists;

    /**
     * {@code weighted_pred_flag} and {@code weighted_bipred_flag}.
     */
    final boolean weighted;

    /**
     * The strength of adaptive quantization, 0 when every coding tree unit takes the picture's quantizer (always for
     * a lossless stream).
     */
    final double aqStrength;

    /**
     * Whether the coding tree units take quantizers of their own, {@code cu_qp_delta_enabled_flag}.
     */
    final boolean aq;

    /**
     * {@code tiles_enabled_flag}.
     */
    final boolean tiles;

    /**
     * The first coding tree block column of each tile column and, last, {@link #widthInCtbs}.
     */
    final int[] columnBoundaries;

    /**
     * The first coding tree block row of each tile row and, last, {@link #heightInCtbs}.
     */
    final int[] rowBoundaries;

    /**
     * The raster addresses of the coding tree blocks of each substream, in decoding order: the rows of coding tree
     * blocks without tiles, the tiles in tile scan order otherwise.
     */
    final int[][] substreams;

    /**
     * The first substream of each slice and, last, the number of substreams.
     */
    final int[] sliceStarts;

    /**
     * The number of rows of coding tree blocks an intra refresh band holds, 0 without intra refresh.
     */
    final int refreshRows;

    /**
     * The number of pictures of an intra refresh cycle, 0 without intra refresh.
     */
    final int refreshPictures;

    /**
     * The number of temporal layers, 1 to 4.
     */
    final int temporalLayers;

    /**
     * Whether the stream signals a hypothetical reference decoder.
     */
    final boolean hrd;

    /**
     * The records of the first pass of a two-pass encode this encode is the second pass of, or {@code null}.
     */
    final PassRecords passRecords;

    /**
     * The recorder of a first pass, or {@code null}.
     */
    final PassRecords.Recorder passRecorder;

    private EncoderSettings(int inputWidth, int frameHeight, int inputHeight, HevcEncoderOptions options,
                            int levelIdc,
                            boolean highTier, int bitrate, int maxBitrate, int bufferBits, int bFrames,
                            int references, int maxDecPicBuffering, int maxNumReorder, PassRecords passRecords,
                            PassRecords.Recorder passRecorder) {
        this.options = options;
        this.inputWidth = inputWidth;
        this.inputHeight = inputHeight;
        this.frameHeight = frameHeight;
        this.interlaced = options.fieldOrder().isInterlaced();
        this.bottomFirst = options.fieldOrder() == com.github.auties00.smalt.video.FieldOrder.BOTTOM_FIRST;
        var format = options.chromaFormat();
        this.chromaShiftX = format.shiftX();
        this.chromaShiftY = format.shiftY();
        this.chromaFormatIdc = switch (format) {
            case MONOCHROME -> 0;
            case YUV422 -> 2;
            case YUV444 -> 3;
            default -> 1;
        };
        this.lossless = options.lossless();
        this.width = (inputWidth + (1 << chromaShiftX) - 1) & -(1 << chromaShiftX);
        this.height = (inputHeight + (1 << chromaShiftY) - 1) & -(1 << chromaShiftY);
        this.codedWidth = (inputWidth + 7) & ~7;
        this.codedHeight = (inputHeight + 7) & ~7;
        var chroma = format != ChromaFormat.MONOCHROME;
        this.chromaWidth = chroma ? codedWidth >> chromaShiftX : 0;
        this.chromaHeight = chroma ? codedHeight >> chromaShiftY : 0;
        this.bitDepth = options.bitDepth();
        this.log2CtbSize = 6;
        this.widthInCtbs = (codedWidth + 63) >> 6;
        this.heightInCtbs = (codedHeight + 63) >> 6;
        this.maxTransformDepthIntra = 1;
        this.maxTransformDepthInter = 1;
        this.stillPicture = options.profile().stillPicture();
        this.levelIdc = levelIdc;
        this.highTier = highTier;
        this.rateControl = stillPicture || lossless ? HevcRateControl.CONSTANT_QUALITY : options.rateControl();
        this.bitrate = bitrate;
        this.maxBitrate = maxBitrate;
        this.bufferBits = bufferBits;
        this.bFrames = bFrames;
        this.references = references;
        // intra refresh replaces the periodic IDR pictures
        this.keyframeInterval = options.intraRefresh().isPresent() ? 0
                : options.keyframeInterval().orElse(0) * (interlaced ? 2 : 1);
        this.maxDecPicBuffering = maxDecPicBuffering;
        this.maxNumReorder = maxNumReorder;
        this.hashType = switch (options.pictureHash()) {
            case NONE -> -1;
            case MD5 -> HevcSei.HASH_MD5;
            case CRC -> HevcSei.HASH_CRC;
            case CHECKSUM -> HevcSei.HASH_CHECKSUM;
        };
        this.annexB = options.packetFormat() == HevcPacketFormat.ANNEX_B;
        this.color = options.color();
        this.speed = options.speed();
        this.amp = options.asymmetricPartitions();
        this.scalingLists = options.scalingLists().orElse(null);
        this.weighted = options.weightedPrediction() && !stillPicture;
        this.aqStrength = options.lossless() ? 0 : options.adaptiveQuantizationStrength();
        this.aq = aqStrength > 0;
        this.tiles = options.tileColumns() * options.tileRows() > 1;
        this.columnBoundaries = boundaries(widthInCtbs, options.tileColumns());
        this.rowBoundaries = boundaries(heightInCtbs, options.tileRows());
        this.substreams = substreams(widthInCtbs, heightInCtbs, columnBoundaries, rowBoundaries);
        var count = substreams.length;
        var slices = Math.min(options.slices(), count);
        this.sliceStarts = new int[slices + 1];
        for (var i = 0; i <= slices; i++) {
            sliceStarts[i] = (int) ((long) i * count / slices);
        }
        var refresh = options.intraRefresh().orElse(0) * (interlaced ? 2 : 1);
        this.refreshRows = refresh == 0 ? 0 : (heightInCtbs + refresh - 1) / refresh;
        this.refreshPictures = refresh == 0 ? 0 : (heightInCtbs + refreshRows - 1) / refreshRows;
        this.temporalLayers = options.temporalLayers();
        this.hrd = options.hrd();
        this.passRecords = passRecords;
        this.passRecorder = passRecorder;
    }

    /**
     * Returns the boundaries of uniformly spaced tile columns or rows (equations 6-3 and 6-4).
     *
     * @param ctbs the picture width or height in coding tree blocks
     * @param tiles the number of tile columns or rows
     * @return the first coding tree block of each and, last, {@code ctbs}
     */
    private static int[] boundaries(int ctbs, int tiles) {
        var bounds = new int[tiles + 1];
        for (var i = 0; i <= tiles; i++) {
            bounds[i] = (int) ((long) i * ctbs / tiles);
        }
        return bounds;
    }

    /**
     * Returns the coding tree blocks of each substream in decoding order (6.5.1).
     *
     * @param width the picture width in coding tree blocks
     * @param height the picture height in coding tree blocks
     * @param columns the tile column boundaries
     * @param rows the tile row boundaries
     * @return the raster addresses of each substream
     */
    private static int[][] substreams(int width, int height, int[] columns, int[] rows) {
        if (columns.length == 2 && rows.length == 2) {
            var units = new int[height][width];
            for (var y = 0; y < height; y++) {
                for (var x = 0; x < width; x++) {
                    units[y][x] = y * width + x;
                }
            }
            return units;
        }
        var units = new int[(columns.length - 1) * (rows.length - 1)][];
        var index = 0;
        for (var j = 0; j + 1 < rows.length; j++) {
            for (var i = 0; i + 1 < columns.length; i++) {
                var tile = new int[(columns[i + 1] - columns[i]) * (rows[j + 1] - rows[j])];
                var k = 0;
                for (var y = rows[j]; y < rows[j + 1]; y++) {
                    for (var x = columns[i]; x < columns[i + 1]; x++) {
                        tile[k++] = y * width + x;
                    }
                }
                units[index++] = tile;
            }
        }
        return units;
    }

    /**
     * Resolves the settings of an encoder of a picture size.
     *
     * @param width the picture width in pixels
     * @param height the picture height in pixels, the frame height of interlaced input
     * @param options the encoder options
     * @return the settings
     * @throws IllegalArgumentException if the size is not positive or exceeds every HEVC level, the level
     * of the options is too small for the stream, or the input is interlaced and the height is odd
     * @throws com.github.auties00.smalt.exception.MediaException.LimitExceeded if the picture exceeds the options'
     * limits
     */
    public static EncoderSettings of(int width, int height, HevcEncoderOptions options)
            throws MediaException.LimitExceeded {
        return of(width, height, options, null, null);
    }

    /**
     * Resolves the settings of an encoder of a picture size that takes part in a two-pass encode.
     *
     * @param width the picture width in pixels
     * @param height the picture height in pixels, the frame height of interlaced input
     * @param options the encoder options
     * @param passRecords the first pass records of a second pass, or {@code null}
     * @param passRecorder the recorder of a first pass, or {@code null}
     * @return the settings
     * @throws IllegalArgumentException as {@link #of(int, int, HevcEncoderOptions)}, or if the tiles, slices or
     * hypothetical reference decoder of the options do not fit the picture or its level
     * @throws com.github.auties00.smalt.exception.MediaException.LimitExceeded if the picture exceeds the options'
     * limits
     */
    public static EncoderSettings of(int width, int height, HevcEncoderOptions options, PassRecords passRecords,
                                     PassRecords.Recorder passRecorder) throws MediaException.LimitExceeded {
        if (width <= 0 || height <= 0 || width > MAX_DIMENSION || height > MAX_DIMENSION) {
            throw new IllegalArgumentException("invalid picture size " + width + "x" + height);
        }
        LimitChecks.checkPictureLimits(options.limits(), width, height);
        var frameHeight = height;
        var interlaced = options.fieldOrder().isInterlaced();
        if (interlaced) {
            if ((height & 1) != 0) {
                throw new IllegalArgumentException("an interlaced frame has an even height, got " + height);
            }
            height >>= 1;
        }
        var pictureRate = interlaced ? new Rational(2 * options.frameRate().numerator(),
                options.frameRate().denominator()) : options.frameRate();
        var codedWidth = (width + 7) & ~7;
        var codedHeight = (height + 7) & ~7;
        var still = options.profile().stillPicture();
        var quality = still || options.lossless() || options.rateControl() == HevcRateControl.CONSTANT_QUALITY;
        var bitrate = quality ? 0 : (int) options.bitrate();
        var maxBitrate = quality ? 0 : (int) options.maxBitrate().orElse(
                options.rateControl() == HevcRateControl.CONSTANT_BITRATE ? bitrate
                        : (int) Math.min(Integer.MAX_VALUE, 2L * bitrate));
        var bufferTime = options.bufferSize().orElse(options.rateControl() == HevcRateControl.CONSTANT_BITRATE
                ? Duration.ofMillis(500) : Duration.ofSeconds(1));
        var bufferBits = quality ? 0 : bufferBits(bufferTime, maxBitrate);
        if (options.hrd()) {
            // the decoder's rate and size are signaled in units of 64 and 16 bits
            maxBitrate &= -64;
            bufferBits &= -16;
            if (maxBitrate == 0 || bufferBits == 0) {
                throw new IllegalArgumentException("a hypothetical reference decoder needs a rate of at least 64 bits "
                        + "per second and a buffer of at least 16 bits");
            }
        }
        var simple = options.intraRefresh().isPresent() || options.temporalLayers() > 1;
        var bFrames = still || options.realtime() || simple ? 0 : options.bFrames();
        var references = still ? 0 : simple ? 1 : switch (options.speed()) {
            case FASTEST, FAST -> 1;
            case BALANCED -> 2;
            case SLOW -> 3;
        };
        var pyramid = 0;
        for (var span = bFrames + 1; span > 1; span = (span + 1) >> 1) {
            pyramid++;
        }
        var reorder = bFrames == 0 ? 0 : pyramid;
        // the anchors kept for P pictures (the latest picture of each lower temporal layer), the pyramid's
        // references and the current picture
        var anchorsKept = Math.max(Math.max(references, 1), options.temporalLayers() - 1);
        var dpb = still ? 1 : anchorsKept + Math.max(0, pyramid - 1) + reorder + 1;
        var needed = dpb;
        var widthInCtbs = (codedWidth + 63) >> 6;
        var heightInCtbs = (codedHeight + 63) >> 6;
        checkTiles(options, widthInCtbs, heightInCtbs);
        var substreams = options.tileColumns() * options.tileRows() > 1 ? options.tileColumns() * options.tileRows()
                : heightInCtbs;
        var sliceSegments = Math.min(options.slices(), substreams) + (options.intraRefresh().isPresent() ? 1 : 0);
        var lumaPs = (long) codedWidth * codedHeight;
        var sampleRate = still ? 0 : (long) Math.ceil(lumaPs * pictureRate.toDouble());
        var peak = Math.max(bitrate, maxBitrate);
        int levelIdc;
        boolean highTier;
        var level = options.level().orElse(null);
        if (level != null) {
            if (!fits(level, codedWidth, codedHeight, lumaPs, sampleRate)) {
                throw new IllegalArgumentException("picture size " + width + "x" + height + " at "
                        + options.frameRate() + " frames per second exceeds " + level);
            }
            if (!fitsStructure(level, options, sliceSegments)) {
                throw new IllegalArgumentException(options.tileColumns() + "x" + options.tileRows() + " tiles and "
                        + sliceSegments + " slices per picture exceed " + level);
            }
            highTier = peak > level.maxBitrate(false) && level.maxBitrate(true) > 0;
            levelIdc = level.levelIdc();
            dpb = Math.min(dpb, maxDpb(level, lumaPs));
        } else {
            HevcLevel chosen = null;
            var tier = false;
            for (var candidate : HevcLevel.values()) {
                if (!fits(candidate, codedWidth, codedHeight, lumaPs, sampleRate)
                        || !fitsStructure(candidate, options, sliceSegments)) {
                    continue;
                }
                if (peak <= candidate.maxBitrate(false) && bufferBits <= candidate.maxBuffer(false)) {
                    chosen = candidate;
                    break;
                }
                if (peak <= candidate.maxBitrate(true) && bufferBits <= candidate.maxBuffer(true)) {
                    chosen = candidate;
                    tier = true;
                    break;
                }
            }
            if (chosen == null) {
                chosen = HevcLevel.LEVEL_6_2;
                if (!fits(chosen, codedWidth, codedHeight, lumaPs, 0)) {
                    throw new IllegalArgumentException("picture size " + width + "x" + height
                            + " exceeds every HEVC level");
                }
                tier = peak > chosen.maxBitrate(false);
            }
            levelIdc = chosen.levelIdc();
            highTier = tier;
            dpb = Math.min(dpb, maxDpb(chosen, lumaPs));
        }
        while (dpb < Math.max(references, 1) + Math.max(0, pyramid - 1) + reorder + 1 && references > 1) {
            references--;
        }
        if (dpb < needed && options.temporalLayers() > 1) {
            throw new IllegalArgumentException(options.temporalLayers() + " temporal layers need " + needed
                    + " decoded pictures, more than the level allows at " + width + "x" + height);
        }
        return new EncoderSettings(width, frameHeight, height, options, levelIdc, highTier, bitrate, maxBitrate,
                bufferBits, bFrames, references, Math.max(1, dpb), reorder, passRecords, passRecorder);
    }

    /**
     * Checks that the tile grid of the options fits a picture: at most one tile column per four coding tree blocks
     * of width, so that every column is at least 256 luma samples wide (A.3.2), and at most one tile row per row of
     * coding tree blocks.
     *
     * @param options the encoder options whose tile grid to check
     * @param widthInCtbs the picture width in coding tree blocks
     * @param heightInCtbs the picture height in coding tree blocks
     * @throws IllegalArgumentException if the grid does not fit
     */
    private static void checkTiles(HevcEncoderOptions options, int widthInCtbs, int heightInCtbs) {
        var columns = options.tileColumns();
        var rows = options.tileRows();
        if (columns * rows == 1) {
            return;
        }
        if (widthInCtbs / columns < MIN_TILE_COLUMN_CTBS) {
            throw new IllegalArgumentException(columns + " tile columns of a picture " + widthInCtbs
                    + " coding tree blocks wide are narrower than 256 samples");
        }
        if (rows > heightInCtbs) {
            throw new IllegalArgumentException(rows + " tile rows exceed the " + heightInCtbs
                    + " rows of coding tree blocks of the picture");
        }
    }

    /**
     * Returns whether the tiles and slices of the options fit a level.
     *
     * @param level the level whose limits apply
     * @param options the encoder options whose tiles to check
     * @param sliceSegments the most slice segments of a picture
     * @return {@code true} when the level allows them
     */
    private static boolean fitsStructure(HevcLevel level, HevcEncoderOptions options, int sliceSegments) {
        return options.tileColumns() <= level.maxTileColumns() && options.tileRows() <= level.maxTileRows()
                && sliceSegments <= level.maxSliceSegments();
    }

    /**
     * Returns whether a picture size and sample rate fit a level.
     *
     * @param level the level whose limits apply
     * @param codedWidth the coded width
     * @param codedHeight the coded height
     * @param lumaPs the coded picture size in luma samples
     * @param sampleRate the luma samples per second, 0 when there is no rate
     * @return {@code true} when the level allows them
     */
    private static boolean fits(HevcLevel level, int codedWidth, int codedHeight, long lumaPs, long sampleRate) {
        var maxSide = Math.sqrt(8.0 * level.maxLumaPictureSize());
        return lumaPs <= level.maxLumaPictureSize() && codedWidth <= maxSide && codedHeight <= maxSide
                && sampleRate <= level.maxLumaSampleRate();
    }

    /**
     * Returns {@code maxDpbSize} of A.4.2 for a picture size.
     *
     * @param level the level whose limits apply
     * @param lumaPs the coded picture size in luma samples
     * @return the largest decoded picture buffer, in pictures
     */
    private static int maxDpb(HevcLevel level, long lumaPs) {
        long max = level.maxLumaPictureSize();
        if (lumaPs <= max >> 2) {
            return 16;
        }
        if (lumaPs <= max >> 1) {
            return 12;
        }
        if (lumaPs <= (3 * max) >> 2) {
            return 8;
        }
        return 6;
    }

    /**
     * Returns the bits a buffer of a playback time holds at a rate.
     *
     * @param size the playback time
     * @param rate the rate in bits per second
     * @return the bits, at least one, or 0 when the rate is 0
     */
    private static int bufferBits(Duration size, int rate) {
        if (rate == 0) {
            return 0;
        }
        var bits = BigInteger.valueOf(rate).multiply(BigInteger.valueOf(size.toNanos())).divide(NANOS_PER_SECOND);
        return (int) Math.clamp(bits.min(BigInteger.valueOf(Integer.MAX_VALUE)).longValue(), 1, Integer.MAX_VALUE);
    }

    /**
     * {@return the nominal rate of the coded pictures: the frame rate, or the field rate of interlaced input}
     */
    Rational frameRate() {
        var rate = options.frameRate();
        return interlaced ? new Rational(2 * rate.numerator(), rate.denominator()) : rate;
    }

    /**
     * {@return the time base of timestamps}
     */
    Rational timeBase() {
        return options.timeBase();
    }

    /**
     * {@return the profile}
     */
    HevcProfile profile() {
        return options.profile();
    }

    /**
     * {@return the width the encoder accepts}
     */
    public int inputWidth() {
        return inputWidth;
    }

    /**
     * {@return the height of the frames the encoder accepts}
     */
    public int frameHeight() {
        return frameHeight;
    }
}

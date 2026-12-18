/* Ports libvpx 1.17.0 (vp9/encoder/vp9_encoder.c, vp9_encodeframe.c, vp9_rd.c, vp9_picklpf.c). Copyright (c) 2010,
   The WebM Project authors; BSD 3-Clause License. Modified for Smalt. */
package com.github.auties00.smalt.video.vp9.internal;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.internal.plane.Planes;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.video.vp9.Vp9EncoderOptions;
import com.github.auties00.smalt.video.vp9.Vp9EncoderUsage;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static com.github.auties00.smalt.video.vp9.internal.Vp9Constants.ALTREF_FRAME;
import static com.github.auties00.smalt.video.vp9.internal.Vp9Constants.GOLDEN_FRAME;
import static com.github.auties00.smalt.video.vp9.internal.Vp9Constants.LAST_FRAME;

/**
 * Codes the frames of a real-time VP9 stream: profile 0, 8-bit 4:2:0, one-pass constant
 * bitrate, with the decisions of libvpx's real-time speeds 5 to 9.
 *
 * <p>Each frame runs the rate control, which picks the frame type, target and quantizer; the
 * cyclic refresh, which marks the blocks to refresh at a lower quantizer; the superblock coding
 * of every tile, row by row and possibly on several threads; the loop filter; and the bitstream
 * writer. The reconstruction becomes the last frame and, periodically, the golden frame, the two
 * references of later frames. The output is the same for every thread count.
 *
 * <p>The same frame loop codes the good-quality usage at the constant bitrate, with the
 * rate-distortion search of {@link Vp9RdCoder} instead of the real-time mode decision, and one
 * spatial layer of a {@link Vp9SvcEncoder} stream, whose golden reference is the layer below.
 *
 * @implNote This implementation follows libvpx's one-pass real-time flow
 * ({@code vp9/encoder/vp9_encoder.c}: {@code vp9_get_compressed_data},
 * {@code encode_frame_to_data_rate}, {@code encode_without_recode_loop},
 * {@code setup_frame}, {@code loopfilter_frame}, {@code vp9_update_reference_frames};
 * {@code vp9_encodeframe.c}: {@code encode_frame_internal};
 * {@code vp9_rd.c}: {@code vp9_initialize_rd_consts}; {@code vp9_picklpf.c}:
 * {@code LPF_PICK_FROM_Q}). Rows are coded with per-row adaptive thresholds, as
 * libvpx does with row multithreading, whatever the thread count.
 */
public final class Vp9RtEncoder {
    /**
     * The timestamp ticks per second, 10 MHz as libvpx's.
     */
    public static final long TICKS_PER_SECOND = 10_000_000L;

    /**
     * The sum-of-differences weight of the motion search per quantizer index
     * ({@code sad_per_bit16lut_8}).
     */
    static final int[] SAD_PER_BIT16 = new int[256];

    /**
     * The sum-of-differences weight of the motion search of sub-8x8 blocks per quantizer index
     * ({@code sad_per_bit4lut_8}).
     */
    static final int[] SAD_PER_BIT4 = new int[256];

    /**
     * The adaptive threshold base factor of each block size ({@code rd_thresh_block_size_factor}).
     */
    private static final int[] RD_THRESH_BLOCK_SIZE_FACTOR = {2, 3, 3, 4, 6, 6, 8, 12, 12, 16, 24, 24, 32};

    static {
        for (var i = 0; i < 256; i++) {
            var q = Vp9EncTables.qindexToQ(i);
            SAD_PER_BIT16[i] = (int) (0.0418 * q + 2.4107);
            SAD_PER_BIT4[i] = (int) (0.063 * q + 2.742);
        }
    }

    /**
     * The frame width in samples.
     */
    final int width;

    /**
     * The frame height in samples.
     */
    final int height;

    /**
     * The horizontal chroma subsampling shift.
     */
    final int ssX;

    /**
     * The vertical chroma subsampling shift.
     */
    final int ssY;

    /**
     * The bit depth of the samples: 8, 10 or 12.
     */
    final int bitDepth;

    /**
     * The {@code color_space} code of the key frame headers ({@code CS_UNKNOWN} to
     * {@code CS_SRGB}).
     */
    int colorSpace;

    /**
     * Whether the key frame headers signal full-range samples.
     */
    boolean fullRange;

    /**
     * The number of 8x8 block columns.
     */
    final int miCols;

    /**
     * The number of 8x8 block rows.
     */
    final int miRows;

    /**
     * The number of superblock columns.
     */
    final int sbCols;

    /**
     * The number of superblock rows.
     */
    final int sbRows;

    /**
     * The number of 16x16 macroblocks, the unit of the rate model.
     */
    final int mbs;

    /**
     * The number of temporal layers, 1 to 3.
     */
    final int temporalLayers;

    /**
     * The number of threads coding superblock rows.
     */
    final int threads;

    /**
     * The log2 of the number of tile columns.
     */
    int log2TileCols;

    /**
     * The smallest log2 tile column count the frame width allows.
     */
    final int minLog2TileCols;

    /**
     * The largest log2 tile column count the frame width allows.
     */
    final int maxLog2TileCols;

    /**
     * The first 8x8 column of each tile column, followed by the column count.
     */
    private final int[] tileStarts;

    /**
     * The log2 of the number of tile rows.
     */
    final int log2TileRows;

    /**
     * The first superblock row of each tile row, followed by the superblock row count.
     */
    final int[] tileRowStarts;

    /**
     * The speed features of the current frame.
     */
    final Vp9RtSpeed sf = new Vp9RtSpeed();

    /**
     * The rate control of the current frame's layer.
     */
    final Vp9RtRateControl rc = new Vp9RtRateControl();

    /**
     * The cyclic refresh.
     */
    final Vp9RtCyclicRefresh cr;

    /**
     * The source noise estimate.
     */
    final Vp9RtNoiseEstimate noise;

    /**
     * The skin detector.
     */
    final Vp9RtContent content;

    /**
     * The quantizer parameters of every quantizer index of 8-bit content, with which the mode
     * decisions model the 8-bit proxies of high bit depth content too.
     */
    final Vp9Quantizer quant = new Vp9Quantizer();

    /**
     * The quantizer parameters of every quantizer index at the stream's bit depth, with which the
     * blocks are coded.
     */
    final Vp9Quantizer codingQuant;

    /**
     * The probabilities the current frame is coded with.
     */
    final Vp9FrameContext fc = new Vp9FrameContext();

    /**
     * The four saved probability contexts frames can load and refresh.
     */
    private final Vp9FrameContext[] frameContexts = {new Vp9FrameContext(), new Vp9FrameContext(),
            new Vp9FrameContext(), new Vp9FrameContext()};

    /**
     * The symbol counts of the current frame, merged from every thread's counts.
     */
    final Vp9EncCounts frameCounts = new Vp9EncCounts();

    /**
     * The bordered copy of the frame being coded.
     */
    Vp9EncPicture source;

    /**
     * The bordered copy of the previous source frame, or {@code null} before the second frame.
     */
    Vp9EncPicture lastSource;

    /**
     * The reconstruction of the frame being coded, in the decoder's layout so that its loop filter
     * applies.
     */
    final Vp9Frame recon = new Vp9Frame();

    /**
     * The eight reference slots of the bitstream.
     */
    private final Vp9EncPicture[] slots = new Vp9EncPicture[8];

    /**
     * The reference pictures, reused once no slot holds them.
     */
    private final Vp9EncPicture[] pool = new Vp9EncPicture[10];

    /**
     * The slot of the last, golden and altref references.
     */
    final int[] refSlot = {0, 1, 2};

    /**
     * The mode information of every 8x8 block, one object per block.
     */
    final ModeInfo[] miPool;

    /**
     * The mode information covering each 8x8 block, shared by all the blocks of a coded block.
     */
    final ModeInfo[] miGrid;

    /**
     * The references and motion vectors of the current frame, four ints per 8x8 block.
     */
    int[] curFrameMvs;

    /**
     * The references and motion vectors of the previous frame, four ints per 8x8 block.
     */
    int[] prevFrameMvs;

    /**
     * The buffers {@link #curFrameMvs} and {@link #prevFrameMvs} take turns in; the third, made when needed, is for the
     * second frame of a call, which must not write over the vectors the call started with.
     */
    private final int[][] frameMvs = new int[3][];

    /**
     * The partition context above the current superblock row.
     */
    final byte[] abovePartition;

    /**
     * The nonzero contexts above the current superblock row, per plane.
     */
    final byte[][] aboveEntropy = new byte[3][];

    /**
     * The segment of each 8x8 block chosen by the cyclic refresh.
     */
    final byte[] segmentationMap;

    /**
     * The segment of each 8x8 block in the last frame that coded the map.
     */
    final byte[] lastSegMap;

    /**
     * Whether each segment has a quantizer delta.
     */
    final boolean[] segAltQEnabled = new boolean[8];

    /**
     * The quantizer delta of each segment.
     */
    final int[] segAltQ = new int[8];

    /**
     * Whether the current frame uses segmentation.
     */
    boolean segEnabled;

    /**
     * Whether the current frame codes the segment map.
     */
    boolean segUpdateMap;

    /**
     * Whether the current frame codes the segment features.
     */
    boolean segUpdateData;

    /**
     * The inter mode context of each coded block, by its top-left 8x8 block, for the bitstream
     * writer.
     */
    final int[] blockModeContext;

    /**
     * The best reference motion vector of each coded block, by its top-left 8x8 block, against
     * which the bitstream writer codes new motion vectors.
     */
    final int[] blockRefMv;

    /**
     * The reference motion vector of each coded compound block's second reference, by 8x8 index,
     * against which a second new vector is coded.
     */
    final int[] blockRefMv1;

    /**
     * The sign bias of each reference, {@code [reference]}: 1 for a reference that lies after the
     * current frame in display order, as an alternate reference does.
     */
    final int[] signBias = new int[4];

    /**
     * The reference mode of the current frame: {@link #SINGLE_REFERENCE} or
     * {@link #REFERENCE_MODE_SELECT}.
     */
    int referenceMode;

    /**
     * The single reference mode ({@code SINGLE_REFERENCE}).
     */
    static final int SINGLE_REFERENCE = 0;

    /**
     * The reference mode choosing per block between single and compound prediction
     * ({@code REFERENCE_MODE_SELECT}).
     */
    static final int REFERENCE_MODE_SELECT = 2;

    /**
     * The fixed reference of compound prediction, the alternate reference ({@code comp_fixed_ref}).
     */
    final int compFixedRef = ALTREF_FRAME;

    /**
     * The first variable reference of compound prediction ({@code comp_var_ref[0]}).
     */
    final int compVarRef0 = LAST_FRAME;

    /**
     * The second variable reference of compound prediction ({@code comp_var_ref[1]}).
     */
    final int compVarRef1 = GOLDEN_FRAME;

    /**
     * The block size of each 8x8 block in the previous frame, for partition copying.
     */
    final byte[] prevPartition;

    /**
     * The segment of each superblock in the previous frame, for partition copying.
     */
    final byte[] prevSegmentId;

    /**
     * The low temporal variance flags of each superblock in the previous frame, 25 per superblock.
     */
    final boolean[] prevVarianceLow;

    /**
     * The number of consecutive frames each superblock copied its partition.
     */
    final int[] copiedFrameCnt;

    /**
     * The number of consecutive frames each superblock had a low source difference.
     */
    final int[] contentStateSbFd;

    /**
     * The number of consecutive frames each 8x8 block kept a zero motion vector on the last frame,
     * saturating at 255.
     */
    final byte[] consecZeroMv;

    /**
     * The variance thresholds of the partition choice, for 64x64, 32x32, 16x16 and 8x8 blocks.
     */
    final long[] vbpThresholds = new long[4];

    /**
     * The sum-of-differences threshold below which a superblock keeps 64x64.
     */
    int vbpThresholdSad;

    /**
     * The sum-of-differences threshold below which a superblock copies its previous partition.
     */
    int vbpThresholdCopy;

    /**
     * The smallest block size of the variance partitioning.
     */
    int vbpBsizeMin;

    /**
     * The threshold of the 8x8 min-max split of 16x16 blocks.
     */
    int vbpThresholdMinmax;

    /**
     * The mode thresholds by segment, block size and mode.
     */
    final int[] rdThreshes = new int[8 * 13 * Vp9RtPickMode.MAX_MODES];

    /**
     * The threshold multiplier of each mode.
     */
    private final int[] threshMult = new int[Vp9RtPickMode.MAX_MODES];

    /**
     * The adaptive threshold factors of each tile superblock row, by block size and mode.
     */
    private final int[][] rowThreshFact;

    /**
     * The cost of each key frame luma mode, by above and left mode.
     */
    final int[] kfYModeCosts = new int[10 * 10 * 10];

    /**
     * The cost of each inter frame luma intra mode.
     */
    final int[] mbmodeCost = new int[10];

    /**
     * The cost of each interpolation filter, by context.
     */
    final int[] switchableInterpCosts = new int[4 * 3];

    /**
     * The cost of each inter mode, by mode context.
     */
    final int[] interModeCost = new int[7 * 4];

    /**
     * The cost of each motion vector joint.
     */
    final int[] mvJointCost = new int[4];

    /**
     * The cost of each row motion vector component at the current precision.
     */
    int[] mvCostRow;

    /**
     * The cost of each column motion vector component at the current precision.
     */
    int[] mvCostCol;

    /**
     * The row component costs with eighth-sample precision.
     */
    private final int[] mvCostRowHp = new int[Vp9EncMv.MV_VALS];

    /**
     * The column component costs with eighth-sample precision.
     */
    private final int[] mvCostColHp = new int[Vp9EncMv.MV_VALS];

    /**
     * The row component costs with quarter-sample precision.
     */
    private final int[] mvCostRowLp = new int[Vp9EncMv.MV_VALS];

    /**
     * The column component costs with quarter-sample precision.
     */
    private final int[] mvCostColLp = new int[Vp9EncMv.MV_VALS];

    /**
     * The superblock coder of each thread.
     */
    private final Vp9RtCoder[] coders;

    /**
     * The tokens of each tile superblock row.
     */
    private final Vp9RtTokens[] tokens;

    /**
     * The bitstream writer.
     */
    private final Vp9RtBitstream bitstream;

    /**
     * The levels, thresholds and blocks the loop filters read.
     */
    private final Vp9LoopFilterParams lfParams = new Vp9LoopFilterParams();

    /**
     * The loop filters, one for each coder, so that the threads coding a frame can also filter
     * its rows.
     */
    private final Vp9LoopFilter[] loopFilters;

    /**
     * The progress of the rows the loop filter has finished, which orders the filtering of
     * consecutive rows on different threads.
     */
    private final Vp9Wavefront filterFront;

    /**
     * Whether the threads coding the current frame also filtered it.
     */
    private boolean filteredInLoop;

    /**
     * The scheduler of superblock rows over threads.
     */
    private final Vp9RtWavefront wavefront;

    /**
     * The scene detection of each superblock row: the sum of the sampled superblocks' sums of
     * absolute differences, the number of samples and the number of samples without difference,
     * three entries per row.
     */
    private long[] sceneRows = new long[0];

    /**
     * The number of bands {@link #sceneDetection()} splits the superblock rows into.
     */
    private int sceneBands;

    /**
     * Runs one band of {@link #sceneDetection()}, created once so that a frame allocates no band.
     */
    private final ParallelBands.Band<RuntimeException> sceneBand = this::sceneBandRows;

    /**
     * The picture {@link #copyReference} copies the reconstruction into.
     */
    private Vp9EncPicture copyTarget;

    /**
     * Copies the reconstruction into {@link #copyTarget} while the bitstream is packed, created
     * once so that a frame allocates no task body.
     */
    private final Runnable copyReference = this::copyReference;

    /**
     * The speed setting, 5 to 9.
     */
    int speed;

    /**
     * Whether frames are coded error resilient, without dependence on previous probabilities and
     * motion vectors.
     */
    boolean errorResilient;

    /**
     * Whether the cyclic refresh is enabled.
     */
    boolean cyclicRefreshEnabled;

    /**
     * The frames between automatic key frames, or zero for none.
     */
    int keyframeInterval;

    /**
     * Whether frames are dropped when the buffer underflows.
     */
    boolean dropFrames;

    /**
     * The undershoot percentage of the frame target.
     */
    int underShootPct = 50;

    /**
     * The overshoot percentage of the frame target.
     */
    int overShootPct = 50;

    /**
     * The target bitrate in bits per second.
     */
    long targetBandwidth;

    /**
     * The frame rate measured from the timestamps.
     */
    double framerate;

    /**
     * The start timestamp of the first frame, or {@link Long#MIN_VALUE} before it.
     */
    private long firstTimeStamp = Long.MIN_VALUE;

    /**
     * The start timestamp of the previous frame.
     */
    private long lastTimeStampSeen;

    /**
     * The end timestamp of the previous frame.
     */
    private long lastEndTimeStampSeen;

    /**
     * The number of frames received, coded or dropped.
     */
    long currentFrame;

    /**
     * Whether the current frame is a key frame.
     */
    boolean keyFrame;

    /**
     * Whether the previous coded frame was a key frame.
     */
    boolean lastKeyFrame;

    /**
     * The quantizer index of the current frame.
     */
    int baseQindex;

    /**
     * The transform mode of the current frame.
     */
    int txMode;

    /**
     * Whether the current frame is lossless: its quantizer index is 0, which with the zero delta
     * quantizers this encoder signals makes every block use the 4x4 Walsh-Hadamard transform.
     */
    boolean lossless;

    /**
     * The interpolation filter of the current frame.
     */
    int interpFilter;

    /**
     * Whether the current frame codes motion vectors with eighth-sample precision.
     */
    boolean allowHp;

    /**
     * Whether the current frame refreshes the last reference.
     */
    boolean refreshLast;

    /**
     * Whether the current frame refreshes the golden reference.
     */
    boolean refreshGolden;

    /**
     * Whether the current frame refreshes the altref reference.
     */
    boolean refreshAlt;

    /**
     * The slots the current frame refreshes.
     */
    int refreshMask;

    /**
     * The references the current frame may use, bit 0 for last, 1 for golden and 2 for altref.
     */
    int refFrameFlags = 7;

    /**
     * The probability context the current frame loads and refreshes.
     */
    int frameContextIdx;

    /**
     * Whether the current frame saves its adapted probabilities.
     */
    boolean refreshFrameContext;

    /**
     * The loop filter level of the current frame.
     */
    int filterLevel;

    /**
     * The loop filter level deltas by reference.
     */
    final int[] lfRefDeltas = {1, 0, -1, -1};

    /**
     * The loop filter level deltas by mode.
     */
    final int[] lfModeDeltas = {0, 0};

    /**
     * The reference deltas last written to the bitstream.
     */
    final int[] lfLastRefDeltas = new int[4];

    /**
     * The mode deltas last written to the bitstream.
     */
    final int[] lfLastModeDeltas = new int[2];

    /**
     * Whether the current frame writes the loop filter deltas.
     */
    boolean lfDeltaUpdate;

    /**
     * Whether the current frame predicts motion vectors from the previous frame's.
     */
    boolean usePrevFrameMvs;

    /**
     * Whether the superblock source differences are computed for the current frame.
     */
    boolean computeSourceSad;

    /**
     * Whether the current frame detects skin.
     */
    boolean useSkinDetection;

    /**
     * Whether the coefficient probabilities of 16x16 and 32x32 transforms are left unchanged.
     */
    boolean txSizeSearchTx8x8;

    /**
     * The rate-distortion multiplier of the current frame.
     */
    int rdMult;

    /**
     * The temporal layer of the current frame.
     */
    int temporalLayerId;

    /**
     * Whether the current frame refreshes no reference.
     */
    boolean nonReferenceFrame;

    /**
     * Whether frames are coded by the good-quality rate-distortion search, which
     * {@link #codeGoodFrame} drives, rather than by {@link #encode(YuvPicture, long, long, boolean)}.
     */
    boolean good;

    /**
     * Whether the frames {@link #beginGoodFrame} starts are error resilient.
     */
    boolean goodErrorResilient;

    /**
     * The number of spatial layers of the stream the frames belong to, 1 without spatial layers.
     */
    private int spatialLayers = 1;

    /**
     * The spatial layer of the frames.
     */
    private int spatialLayerId;

    /**
     * Whether the frames predict from the frame of the spatial layer below through the golden
     * reference.
     */
    boolean interLayer;

    /**
     * The interpolation filter of the current frame's blocks that predict from the layer below:
     * the filter the decoder scales that layer with, and {@link #interLayerRef} was built with.
     */
    int interLayerFilter;

    /**
     * The reconstruction of the layer below in the current superframe.
     */
    private Vp9EncPicture interLayerSource;

    /**
     * The prediction the decoder makes from the layer below at a zero motion vector, as a
     * picture of this layer's 8-aligned size, which the golden reference points to.
     */
    private Vp9EncPicture interLayerRef;

    /**
     * Whether the current frame belongs to a superframe whose base layer is a key frame.
     */
    private boolean superframeKey;

    /**
     * The width of the picture the decoder holds in each reference slot, 0 for an empty slot;
     * shared by the layers of a spatially scalable stream.
     */
    private int[] slotWidths = new int[8];

    /**
     * The height of the picture the decoder holds in each reference slot.
     */
    private int[] slotHeights = new int[8];

    /**
     * Whether the frames of the real-time frame loop that the rate-distortion search codes
     * ({@link #good}, at the constant bitrate) use the best-quality search.
     */
    private boolean goodBest;

    /**
     * Whether the coding of the good-quality blocks optimizes their quantized coefficients, as
     * libvpx does in its second pass only.
     */
    boolean optimizeCoefficients;

    /**
     * Whether the good-quality alternate references are coded from their unfiltered source, which
     * restricts the search of a frame showing the alternate reference's source to the zero vector
     * of the alternate reference ({@code arnr_max_frames == 0}).
     */
    boolean unfilteredAltRef;

    /**
     * Whether {@link #codeGoodFrame} measures {@link #unfilteredLumaError}.
     */
    boolean measureLumaError;

    /**
     * The luma squared error of the reconstruction of the last {@link #codeGoodFrame} before the
     * loop filter, over the visible picture, when {@link #measureLumaError} asks for it, libvpx's
     * {@code vpx_get_y_sse} and {@code vpx_highbd_get_y_sse}.
     */
    long unfilteredLumaError;

    /**
     * Returns the luma squared error of the reconstruction against the source over the visible
     * picture, on the samples of the bit depth.
     *
     * @return the error
     */
    private long lumaError() {
        long sum = 0;
        var stride = recon.strides[0];
        for (var y = 0; y < height; y++) {
            var s = source.offset(0, 0, y);
            var r = y * stride;
            if (bitDepth > 8) {
                var a = source.planes16[0];
                var b = recon.planes16[0];
                for (var x = 0; x < width; x++) {
                    long d = a[s + x] - b[r + x];
                    sum += d * d;
                }
            } else {
                var a = source.planes[0];
                var b = recon.planes8[0];
                for (var x = 0; x < width; x++) {
                    var d = (a[s + x] & 0xFF) - (b[r + x] & 0xFF);
                    sum += d * d;
                }
            }
        }
        return sum;
    }

    /**
     * The speed features of the good-quality frame being coded.
     */
    final Vp9GoodSpeed goodSpeed = new Vp9GoodSpeed();

    /**
     * The symbol costs of the good-quality frame being coded, at 8 bits as its decisions are.
     */
    final Vp9RdCosts rdCosts = new Vp9RdCosts(8);

    /**
     * Whether the current frame is shown, or only refreshes references.
     */
    boolean showFrame = true;

    /**
     * Whether the previous coded frame was shown, which allows the current frame to predict
     * motion vectors from it.
     */
    private boolean lastShowFrame = true;

    /**
     * Whether the current frame codes the source an alternate reference was made from, so that
     * it mostly copies the reference ({@code is_src_frame_alt_ref}).
     */
    boolean srcFrameAltRef;

    /**
     * The number of shown frames since the golden reference was refreshed.
     */
    int framesSinceGolden;

    /**
     * The first scale of the motion searches of the current good-quality frame
     * ({@code mv_step_param}).
     */
    int mvStepParam;

    /**
     * The largest motion vector component of the previous shown frame, in full samples, or -1
     * after a key frame ({@code max_mv_magnitude}).
     */
    private int maxMvMagnitude = -1;

    /**
     * The share of the rate-distortion multiplier the current frame's update type keeps, in
     * 1/128 ({@code rd_frame_type_factor}).
     */
    private int rdFrameTypeFactor = 128;

    /**
     * The share of the rate-distortion multiplier added for the boost of the current frame's
     * group, in 1/128 ({@code rd_boost_factor}).
     */
    private int rdBoostFactor;

    /**
     * The loop filter reference deltas the decoder held before the current good-quality frame,
     * restored before each of its codings.
     */
    private final int[] goodRefDeltas = new int[4];

    /**
     * The loop filter mode deltas the decoder held before the current good-quality frame.
     */
    private final int[] goodModeDeltas = new int[2];

    /**
     * Whether the previous frame was dropped.
     */
    private boolean lastFrameDropped;

    /**
     * What the cost tables of the real-time modes were built from, some frames ago.
     */
    private final CostSources costs = new CostSources();

    /**
     * What the running call goes back to when it fails or is interrupted.
     */
    private final Checkpoint checkpoint;

    /**
     * The quantizer index of the previous coded frame.
     */
    private int lastQuantizer;

    /**
     * Whether the previous coded frame was a key frame, as reported to the caller.
     */
    private boolean lastFrameKey;

    /**
     * Whether any frame was coded.
     */
    private boolean anyFrameCoded;

    /**
     * The references the next frame may use, from the slots after the current frame.
     */
    private int nextRefFrameFlags = 7;

    /**
     * The number of coded frames.
     */
    private long codedFrames;

    /**
     * Whether each inverse transform size and type, {@code [tx size * 4 + tx type]}, runs on the
     * decoder's vector kernels rather than its scalar ones; set for good once the inter frames of
     * a window have called it {@link Vp9RtCoder#VECTOR_TRANSFORM_CALLS} times per frame on
     * average, and read by the coders only while frames are coded.
     */
    final boolean[] vectorTransforms = new boolean[16];

    /**
     * The inverse transform calls of each size and type in the inter frames of the current
     * window.
     */
    private final int[] transformWindow = new int[16];

    /**
     * The number of inter frames in the current window.
     */
    private int transformWindowFrames;

    /**
     * The bits per macroblock of each quantizer index with the cyclic refresh applied, rebuilt
     * every frame.
     */
    private final int[] crModel = new int[256];

    /**
     * {@return the number of frames coded so far, dropped frames excluded}
     */
    long codedFrames() {
        return codedFrames;
    }

    /**
     * The rate control of each temporal layer.
     */
    private final Vp9RtRateControl[] layerRc = {new Vp9RtRateControl(), new Vp9RtRateControl(),
            new Vp9RtRateControl()};

    /**
     * The cumulative target bitrate of each temporal layer.
     */
    private final long[] layerTarget = new long[3];

    /**
     * The cumulative frame rate of each temporal layer.
     */
    private final double[] layerFramerate = new double[3];

    /**
     * The average frame size of each temporal layer alone.
     */
    private final int[] layerAvgFrameSize = new int[3];

    /**
     * The position of the current frame in the layer pattern, restarted by key frames.
     */
    private long frameInLayer;

    /**
     * The number of frames coded with temporal layers.
     */
    private long currentSuperframe;

    /**
     * Creates an encoder for a frame size.
     *
     * <p>The tile column count is clamped to the range the width allows.
     *
     * @param width the frame width
     * @param height the frame height
     * @param temporalLayers the number of temporal layers, 1 to 3
     * @param tileColumnsLog2 the requested log2 of the tile column count
     * @param threads the number of threads
     * @param limits the limits of the frame allocations
     * @throws MediaException.LimitExceeded if the frame size exceeds {@code limits}
     */
    public Vp9RtEncoder(int width, int height, int temporalLayers, int tileColumnsLog2, int threads,
                        MediaLimits limits) throws MediaException.LimitExceeded {
        this(width, height, 1, 1, 8, temporalLayers, tileColumnsLog2, threads, limits);
    }

    /**
     * Creates an encoder for a frame size and picture format.
     *
     * <p>The tile column count is clamped to the range the width allows. A 10 or 12-bit stream
     * takes its decisions on the 8-bit proxies of its pictures and codes its blocks at full
     * precision.
     *
     * @param width the frame width
     * @param height the frame height
     * @param ssX the horizontal chroma subsampling shift, 0 or 1
     * @param ssY the vertical chroma subsampling shift, 0 or 1
     * @param bitDepth the bit depth, 8, 10 or 12
     * @param temporalLayers the number of temporal layers, 1 to 3
     * @param tileColumnsLog2 the requested log2 of the tile column count
     * @param threads the number of threads
     * @param limits the limits of the frame allocations
     * @throws MediaException.LimitExceeded if the frame size exceeds {@code limits}
     */
    public Vp9RtEncoder(int width, int height, int ssX, int ssY, int bitDepth, int temporalLayers,
                        int tileColumnsLog2, int threads, MediaLimits limits) throws MediaException.LimitExceeded {
        this(width, height, ssX, ssY, bitDepth, temporalLayers, tileColumnsLog2, 0, threads, limits);
    }

    /**
     * Creates an encoder for a frame size, picture format and tiling.
     *
     * <p>The tile column count is clamped to the range the width allows, and the tile row count
     * lowered until every tile row holds at least one superblock row. A 10 or 12-bit stream takes
     * its decisions on the 8-bit proxies of its pictures and codes its blocks at full precision.
     *
     * @param width the frame width
     * @param height the frame height
     * @param ssX the horizontal chroma subsampling shift, 0 or 1
     * @param ssY the vertical chroma subsampling shift, 0 or 1
     * @param bitDepth the bit depth, 8, 10 or 12
     * @param temporalLayers the number of temporal layers, 1 to 3
     * @param tileColumnsLog2 the requested log2 of the tile column count
     * @param tileRowsLog2 the requested log2 of the tile row count, 0 to 2
     * @param threads the number of threads
     * @param limits the limits of the frame allocations
     * @throws MediaException.LimitExceeded if the frame size exceeds {@code limits}
     */
    public Vp9RtEncoder(int width, int height, int ssX, int ssY, int bitDepth, int temporalLayers,
                        int tileColumnsLog2, int tileRowsLog2, int threads, MediaLimits limits)
            throws MediaException.LimitExceeded {
        LimitChecks.checkPictureLimits(limits, width, height);
        this.width = width;
        this.height = height;
        this.ssX = ssX;
        this.ssY = ssY;
        this.bitDepth = bitDepth;
        this.codingQuant = bitDepth == 8 ? quant : new Vp9Quantizer(bitDepth);
        this.temporalLayers = temporalLayers;
        this.threads = threads;
        this.miCols = (width + 7) >> 3;
        this.miRows = (height + 7) >> 3;
        this.sbCols = (miCols + 7) >> 3;
        this.sbRows = (miRows + 7) >> 3;
        this.mbs = ((miRows + 1) >> 1) * ((miCols + 1) >> 1);
        var minLog2 = 0;
        while ((64 << minLog2) < sbCols) {
            minLog2++;
        }
        var maxLog2 = 1;
        while ((sbCols >> maxLog2) >= 4) {
            maxLog2++;
        }
        maxLog2--;
        this.minLog2TileCols = minLog2;
        this.maxLog2TileCols = Math.max(maxLog2, minLog2);
        this.log2TileCols = Math.clamp(tileColumnsLog2, minLog2TileCols, maxLog2TileCols);
        var rowsLog2 = Math.clamp(tileRowsLog2, 0, 2);
        while ((1 << rowsLog2) > sbRows) {
            rowsLog2--;
        }
        this.log2TileRows = rowsLog2;
        this.tileRowStarts = new int[(1 << rowsLog2) + 1];
        for (var i = 0; i < tileRowStarts.length; i++) {
            tileRowStarts[i] = (i * sbRows) >> rowsLog2;
        }
        var maxTiles = 1 << maxLog2TileCols;
        this.tileStarts = new int[maxTiles + 1];
        var units = miRows * miCols;
        miPool = new ModeInfo[units];
        miGrid = new ModeInfo[units];
        for (var i = 0; i < units; i++) {
            miPool[i] = new ModeInfo();
            miGrid[i] = miPool[i];
        }
        curFrameMvs = new int[units * 4];
        prevFrameMvs = new int[units * 4];
        frameMvs[0] = curFrameMvs;
        frameMvs[1] = prevFrameMvs;
        var alignedCols = (miCols + 7) & ~7;
        abovePartition = new byte[alignedCols + 8];
        for (var plane = 0; plane < 3; plane++) {
            aboveEntropy[plane] = new byte[2 * alignedCols + 16];
        }
        segmentationMap = new byte[units];
        lastSegMap = new byte[units];
        blockModeContext = new int[units];
        blockRefMv = new int[units];
        blockRefMv1 = new int[units];
        prevPartition = new byte[units];
        var sbs = sbCols * sbRows;
        prevSegmentId = new byte[sbs];
        prevVarianceLow = new boolean[sbs * 25];
        copiedFrameCnt = new int[sbs];
        contentStateSbFd = new int[sbs];
        consecZeroMv = new byte[units];
        cr = new Vp9RtCyclicRefresh(miRows, miCols);
        noise = new Vp9RtNoiseEstimate(width, height);
        content = new Vp9RtContent(this);
        content.resize(miRows, miCols);
        rowThreshFact = new int[maxTiles * sbRows][];
        for (var i = 0; i < rowThreshFact.length; i++) {
            rowThreshFact[i] = new int[13 * Vp9RtPickMode.MAX_MODES];
            Arrays.fill(rowThreshFact[i], Vp9RtPickMode.RD_THRESH_INIT_FACT);
        }
        coders = new Vp9RtCoder[Math.max(1, threads)];
        for (var i = 0; i < coders.length; i++) {
            coders[i] = new Vp9RtCoder(this);
        }
        tokens = new Vp9RtTokens[maxTiles * sbRows];
        for (var i = 0; i < tokens.length; i++) {
            tokens[i] = new Vp9RtTokens(1024);
        }
        bitstream = new Vp9RtBitstream(this);
        recon.allocate(sbCols * 64, sbRows * 64, ssX, ssY, bitDepth, limits);
        if (bitDepth > 8) {
            for (var plane = 0; plane < 3; plane++) {
                recon.planes8[plane] = new byte[recon.planes16[plane].length];
            }
        }
        recon.width = width;
        recon.height = height;
        recon.alignedWidth = miCols * 8;
        recon.alignedHeight = miRows * 8;
        for (var plane = 0; plane < 3; plane++) {
            var sx = plane == 0 ? 0 : ssX;
            var sy = plane == 0 ? 0 : ssY;
            recon.planeWidths[plane] = (miCols * 8) >> sx;
            recon.planeHeights[plane] = (miRows * 8) >> sy;
            recon.cropWidths[plane] = (width + sx) >> sx;
            recon.cropHeights[plane] = (height + sy) >> sy;
        }
        lfParams.setGrid(miGrid, miRows, miCols);
        loopFilters = new Vp9LoopFilter[coders.length];
        for (var i = 0; i < loopFilters.length; i++) {
            loopFilters[i] = new Vp9LoopFilter(lfParams);
        }
        filterFront = new Vp9Wavefront(sbRows);
        wavefront = new Vp9RtWavefront(this, maxTiles * sbRows);
        mvCostRow = mvCostRowLp;
        mvCostCol = mvCostColLp;
        computeTiles();
        checkpoint = new Checkpoint();
    }

    /**
     * Keeps the state before a call that codes a frame, or hidden frames and the shown one after them, for
     * {@link #restore()}.
     */
    public void save() {
        checkpoint.save();
    }

    /**
     * Goes back to the state {@link #save()} kept, when the call fails or is interrupted.
     */
    public void restore() {
        checkpoint.restore();
    }

    /**
     * Records the whole state for a writer that takes a finish back, apart from the slot of {@link #save()}: the state
     * {@link Checkpoint} holds, the samples of the reference pictures and of the current and last source, and the
     * motion vectors of the previous frame. The frames coded after this may code into those buffers once they stop
     * being references, since a buffer is kept from them only while the slot of {@link #save()} holds it. The restore
     * may run more than once.
     *
     * @return puts the state back
     */
    public Runnable checkpoint() {
        var state = new Checkpoint();
        state.save();
        var kept = new ArrayList<Vp9EncPicture>(slots.length + 2);
        for (var slot : slots) {
            keep(kept, slot);
        }
        keep(kept, source);
        keep(kept, lastSource);
        var samples = new Object[kept.size()][];
        for (var i = 0; i < samples.length; i++) {
            samples[i] = kept.get(i).saveSamples();
        }
        var motion = prevFrameMvs == null ? null : prevFrameMvs.clone();
        return () -> {
            state.restore();
            for (var i = 0; i < samples.length; i++) {
                kept.get(i).restoreSamples(samples[i]);
            }
            if (motion != null) {
                System.arraycopy(motion, 0, prevFrameMvs, 0, motion.length);
            }
        };
    }

    private static void keep(List<Vp9EncPicture> kept, Vp9EncPicture picture) {
        if (picture == null) {
            return;
        }
        for (var other : kept) {
            if (other == picture) {
                return;
            }
        }
        kept.add(picture);
    }

    /**
     * Computes the first column of each tile column.
     */
    private void computeTiles() {
        var tiles = 1 << log2TileCols;
        for (var i = 0; i <= tiles; i++) {
            tileStarts[i] = Math.min(((i * sbCols) >> log2TileCols) << 3, miCols);
        }
    }

    /**
     * Applies a configuration, before the first frame or between frames.
     *
     * <p>Before the first frame the rate control starts from the configured frame rate; later the
     * measured frame rate stays and the buffer levels are clamped to the new buffer size. Error
     * resilience is forced when temporal layers are used. The temporal layers, tile columns,
     * threads and limits of {@code options} are ignored: the constructor fixed them.
     *
     * @param options the bitrate, frame rate, quantizer window, key frame interval, speed, error
     * resilience, cyclic refresh, frame dropping and buffer model to apply
     */
    public void configure(Vp9EncoderOptions options) {
        var bitrate = (int) options.bitrate();
        var frameRate = options.frameRate().toDouble();
        var running = anyFrameCoded;
        this.speed = options.speed().level();
        this.good = options.usage() != Vp9EncoderUsage.REALTIME;
        this.goodBest = options.usage() == Vp9EncoderUsage.BEST_QUALITY;
        this.errorResilient = options.errorResilient() || temporalLayers > 1 || spatialLayers > 1;
        this.cyclicRefreshEnabled = options.adaptiveQuantization();
        this.keyframeInterval = options.keyframeInterval().orElse(0);
        this.dropFrames = options.dropFrames();
        this.targetBandwidth = bitrate;
        rc.bestQuality = Vp9EncTables.quantizerToQindex(options.minQuantizer());
        rc.worstQuality = Vp9EncTables.quantizerToQindex(options.maxQuantizer());
        rc.startingBufferLevel = options.initialBufferLevel().toMillis() * bitrate / 1000;
        rc.optimalBufferLevel = options.optimalBufferLevel().toMillis() * bitrate / 1000;
        rc.maximumBufferSize = options.bufferSize().toMillis() * bitrate / 1000;
        rc.bitsOffTarget = Math.min(rc.bitsOffTarget, rc.maximumBufferSize);
        rc.bufferLevel = Math.min(rc.bufferLevel, rc.maximumBufferSize);
        if (!running) {
            framerate = frameRate;
            rc.updateFramerate(bitrate, frameRate, mbs);
            rc.init(rc.bestQuality, rc.worstQuality, frameRate, width, height);
        } else {
            rc.baselineGfInterval = (Vp9RtRateControl.MIN_GF_INTERVAL + Vp9RtRateControl.MAX_GF_INTERVAL) / 2;
            rc.updateFramerate(bitrate, framerate, mbs);
            rc.setGfIntervalRange(framerate, width, height);
        }
        if (temporalLayers > 1) {
            configureLayers(running);
        }
        checkResetRcFlag();
    }

    /**
     * Resets the buffers to their optimal level after a large change of the frame budget, a rise
     * by more than half or a fall by more than half ({@code vp9_check_reset_rc_flag} and
     * {@code vp9_svc_check_reset_layer_rc_flag}).
     *
     * <p>Without the reset, the buffer level in bits carried over from the old bitrate would lie
     * far from the new optimal level, and the rate control would spend seconds draining or
     * refilling it instead of following the new target.
     */
    private void checkResetRcFlag() {
        if (currentFrame <= 1) {
            return;
        }
        var check = temporalLayers > 1 ? layerRc[temporalLayers - 1] : rc;
        if (check.avgFrameBandwidth / 3 <= (check.lastAvgFrameBandwidth >> 1)
                && check.avgFrameBandwidth >= (check.lastAvgFrameBandwidth >> 1)) {
            return;
        }
        if (temporalLayers > 1) {
            for (var tl = 0; tl < temporalLayers; tl++) {
                resetBuffer(layerRc[tl]);
            }
        } else {
            resetBuffer(rc);
        }
    }

    /**
     * Sets a rate control's buffer to its optimal level and forgets its last quantizer
     * adjustments.
     *
     * @param state the rate control
     */
    private static void resetBuffer(Vp9RtRateControl state) {
        state.rc1Frame = 0;
        state.rc2Frame = 0;
        state.bitsOffTarget = state.optimalBufferLevel;
        state.bufferLevel = state.optimalBufferLevel;
    }

    /**
     * Distributes the bitrate and buffers over the temporal layers ({@code
     * vp9_update_layer_context_change_config}).
     *
     * @param running whether frames were already coded, in which case the layer buffers are kept
     */
    private void configureLayers(boolean running) {
        var fractions = temporalLayers == 2 ? new double[]{0.6, 1.0} : new double[]{0.4, 0.6, 1.0};
        for (var tl = 0; tl < temporalLayers; tl++) {
            layerTarget[tl] = Math.round(targetBandwidth * fractions[tl]);
            var lrc = layerRc[tl];
            if (!running) {
                lrc.copyFrom(rc);
                lrc.lastQInter = rc.worstQuality;
                lrc.avgFrameQindexInter = rc.worstQuality;
                lrc.avgFrameQindexKey = rc.worstQuality;
                lrc.bufferLevel = rc.startingBufferLevel * layerTarget[tl] / Math.max(1, targetBandwidth);
                lrc.bitsOffTarget = lrc.bufferLevel;
            }
            var alloc = (double) layerTarget[tl] / targetBandwidth;
            lrc.startingBufferLevel = (long) (rc.startingBufferLevel * alloc + 0.5);
            lrc.optimalBufferLevel = (long) (rc.optimalBufferLevel * alloc + 0.5);
            lrc.maximumBufferSize = (long) (rc.maximumBufferSize * alloc + 0.5);
            lrc.bitsOffTarget = Math.min(lrc.bitsOffTarget, lrc.maximumBufferSize);
            lrc.bufferLevel = Math.min(lrc.bufferLevel, lrc.maximumBufferSize);
            layerFramerate[tl] = framerate / (1 << (temporalLayers - 1 - tl));
            lrc.avgFrameBandwidth = (int) Math.round(layerTarget[tl] / layerFramerate[tl]);
            lrc.maxFrameBandwidth = rc.maxFrameBandwidth;
            lrc.worstQuality = rc.worstQuality;
            lrc.bestQuality = rc.bestQuality;
        }
    }

    /**
     * Updates the frame rate and frame budgets of a temporal layer ({@code
     * vp9_update_temporal_layer_framerate}).
     *
     * @param tl the layer
     */
    private void updateTemporalLayerFramerate(int tl) {
        var lrc = layerRc[tl];
        layerFramerate[tl] = framerate / (1 << (temporalLayers - 1 - tl));
        lrc.avgFrameBandwidth = (int) Math.round(layerTarget[tl] / layerFramerate[tl]);
        lrc.maxFrameBandwidth = rc.maxFrameBandwidth;
        if (tl == 0) {
            layerAvgFrameSize[tl] = lrc.avgFrameBandwidth;
        } else {
            var prevFramerate = framerate / (1 << (temporalLayers - tl));
            layerAvgFrameSize[tl] = (int) Math.round((layerTarget[tl] - layerTarget[tl - 1])
                    / (layerFramerate[tl] - prevFramerate));
        }
    }

    /**
     * Loads the rate control of a temporal layer, keeping the key frame counters ({@code
     * vp9_restore_layer_context}).
     *
     * @param tl the layer
     */
    private void restoreLayer(int tl) {
        var sinceKey = rc.framesSinceKey;
        var toKey = rc.framesToKey;
        rc.copyFrom(layerRc[tl]);
        rc.framesSinceKey = sinceKey;
        rc.framesToKey = toKey;
    }

    /**
     * Selects the layer, references and refreshes of the next frame in the layer pattern ({@code
     * vp9_one_pass_svc_start_layer} with the 0101 and 0212 patterns of {@code
     * set_flags_and_fb_idx_for_temporal_mode2} and {@code 3}).
     *
     * @param key whether the frame is a key frame, which restarts the pattern
     */
    private void startLayer(boolean key) {
        if (key) {
            frameInLayer = 0;
        }
        if (temporalLayers == 2) {
            temporalLayerId = (int) (frameInLayer & 1);
            refreshLast = temporalLayerId == 0;
            refreshAlt = temporalLayerId == 1;
            refSlot[0] = 0;
            refSlot[1] = 0;
            refSlot[2] = temporalLayerId == 0 ? 0 : 1;
        } else {
            var f = (int) (frameInLayer % 4);
            temporalLayerId = (f & 1) != 0 ? 2 : f >> 1;
            refreshLast = temporalLayerId == 0;
            refreshAlt = temporalLayerId == 1;
            refSlot[0] = f == 3 ? 1 : 0;
            refSlot[1] = f == 3 ? 1 : 0;
            refSlot[2] = temporalLayerId == 0 ? 0 : 1;
        }
        refreshGolden = false;
        refFrameFlags = 1;
        nonReferenceFrame = !key && !refreshLast && !refreshAlt;
        updateTemporalLayerFramerate(temporalLayerId);
        restoreLayer(temporalLayerId);
    }

    /**
     * Computes the frame type and target of a temporal layer frame and charges the buffers of the
     * layers it belongs to ({@code vp9_rc_get_svc_params} and {@code
     * update_layer_buffer_level_preencode}).
     *
     * @param key whether the frame is a key frame
     */
    private void getSvcParams(boolean key) {
        keyFrame = key;
        int target;
        if (key) {
            rc.kfBoost = Vp9RtRateControl.DEFAULT_KF_BOOST;
            rc.framesToKey = keyframeInterval > 0 ? keyframeInterval : Integer.MAX_VALUE / 2;
            refFrameFlags = 0;
            target = rc.iframeTarget(currentFrame == 0, layerFramerate[temporalLayerId], 0);
        } else {
            target = rc.pframeTarget(underShootPct, overShootPct, 0, layerAvgFrameSize[temporalLayerId]);
        }
        if (cyclicRefreshEnabled) {
            cr.updateParameters(this);
        }
        rc.setFrameTarget(target, width, height);
        for (var i = temporalLayerId; i < temporalLayers; i++) {
            var lrc = layerRc[i];
            lrc.bitsOffTarget += Math.round(layerTarget[i] / layerFramerate[i]);
            lrc.bitsOffTarget = Math.min(lrc.bitsOffTarget, lrc.maximumBufferSize);
            lrc.bufferLevel = lrc.bitsOffTarget;
            if (i == temporalLayerId) {
                rc.bitsOffTarget = lrc.bitsOffTarget;
                rc.bufferLevel = lrc.bufferLevel;
            }
        }
    }

    /**
     * Stores the rate control of the current layer and advances the layer pattern.
     */
    private void saveLayer() {
        layerRc[temporalLayerId].copyFrom(rc);
        frameInLayer++;
        currentSuperframe++;
    }

    /**
     * {@return whether the last coded frame was a key frame}
     */
    public boolean lastKeyFrame() {
        return lastFrameKey;
    }

    /**
     * Returns the quantizer index of the last coded frame.
     *
     * @return the quantizer index, 0 to 255
     */
    public int lastQuantizer() {
        return lastQuantizer;
    }

    /**
     * Returns the temporal layer of the last frame.
     *
     * @return the layer, 0 for the base
     */
    public int lastLayer() {
        return temporalLayerId;
    }

    /**
     * Returns the rate control buffer level.
     *
     * @return the buffer level in bits, negative when underflowing
     */
    public long bufferLevel() {
        return rc.bufferLevel;
    }

    /**
     * Copies the reconstruction of the last coded frame, the picture a decoder outputs.
     *
     * @param out receives the reconstruction; its size must be the encoder's
     */
    public void copyReconstruction(YuvPicture out) {
        for (var plane = 0; plane < 3; plane++) {
            var dst = plane == 0 ? out.y() : plane == 1 ? out.u() : out.v();
            var dstStride = plane == 0 ? out.yStride() : out.uvStride();
            Planes.copy(recon.planes8[plane], 0, recon.strides[plane], dst, 0, dstStride, recon.cropWidths[plane],
                    recon.cropHeights[plane]);
        }
    }

    /**
     * Returns the profile of the stream: 0 for 8-bit 4:2:0, 1 for 8-bit 4:2:2, 4:4:0 and
     * 4:4:4, 2 and 3 for the same subsamplings at 10 and 12 bits.
     *
     * @return the profile, from 0 to 3
     */
    int profile() {
        return (bitDepth > 8 ? 2 : 0) + (ssX == 1 && ssY == 1 ? 0 : 1);
    }

    /**
     * Sets the color description of the key frame headers.
     *
     * @param colorSpace the {@code color_space} code, from 0 to 7; {@code CS_SRGB} only for
     * 4:4:4
     * @param fullRange whether the samples use the full range; ignored for {@code CS_SRGB}, which
     * is always full range
     */
    public void setColor(int colorSpace, boolean fullRange) {
        this.colorSpace = colorSpace;
        this.fullRange = fullRange || colorSpace == Vp9Constants.CS_SRGB;
    }

    /**
     * Returns the chroma block size of a block size ({@code ss_size_lookup}).
     *
     * @param bsize the luma block size
     * @return the chroma block size, or {@link Vp9Constants#BLOCK_INVALID} when the subsampling
     * splits the block
     */
    int uvBsize(int bsize) {
        return Vp9Constants.SS_SIZE[bsize * 4 + ssX * 2 + ssY];
    }

    /**
     * Returns the chroma transform size of a block ({@code get_uv_tx_size}).
     *
     * @param m the block's mode information
     * @return the transform size
     */
    int uvTxSize(ModeInfo m) {
        if (m.sbType < Vp9Constants.BLOCK_8X8) {
            return Vp9Constants.TX_4X4;
        }
        return Vp9Constants.UV_TX_SIZE[((m.sbType * 4 + m.txSize) * 2 + ssX) * 2 + ssY];
    }

    /**
     * Returns the first 8x8 column of a tile column.
     *
     * @param tile the tile column, or the tile count for the end
     * @return the column
     */
    int tileMiColStart(int tile) {
        return tileStarts[tile];
    }

    /**
     * Returns the adaptive threshold factors of a tile superblock row.
     *
     * @param tile the tile column
     * @param sbRow the superblock row
     * @return the factors by block size and mode
     */
    int[] rowThreshFact(int tile, int sbRow) {
        return rowThreshFact[tile * sbRows + sbRow];
    }

    /**
     * Returns the token buffer of a tile superblock row.
     *
     * @param tile the tile column
     * @param sbRow the superblock row
     * @return the token buffer
     */
    Vp9RtTokens rowTokens(int tile, int sbRow) {
        return tokens[tile * sbRows + sbRow];
    }

    /**
     * Returns the index of the superblock holding an 8x8 block.
     *
     * @param row the 8x8 row
     * @param col the 8x8 column
     * @return the superblock index
     */
    int sbOffset(int row, int col) {
        return sbCols * (row >> 3) + (col >> 3);
    }

    /**
     * Returns the picture of a reference.
     *
     * @param ref the reference, {@link Vp9Constants#LAST_FRAME} to {@link
     * Vp9Constants#ALTREF_FRAME}
     * @return the picture, or {@code null} before the first frame
     */
    Vp9EncPicture activeRef(int ref) {
        return slots[refSlot[ref - 1]];
    }

    /**
     * Returns whether the decoder holds a picture of the current frame's size in a reference
     * slot.
     *
     * @param slot the reference slot, from 0 to 7
     * @return whether the slot's picture has the frame's size
     */
    boolean slotHasFrameSize(int slot) {
        return slotWidths[slot] == width && slotHeights[slot] == height;
    }

    /**
     * Returns whether the current frame may use a reference.
     *
     * @param ref the reference
     * @return whether the reference is usable
     */
    boolean refFrameFlag(int ref) {
        return (refFrameFlags & (1 << (ref - 1))) != 0;
    }

    /**
     * Returns whether the current frame may use the golden reference.
     *
     * @return whether the golden reference is usable
     */
    boolean refFrameFlagGolden() {
        return refFrameFlag(GOLDEN_FRAME);
    }

    /**
     * Returns whether the current frame is a key frame of a layered stream.
     *
     * @return whether it is a layered key frame
     */
    boolean layerKeyFrame() {
        return temporalLayers > 1 && keyFrame;
    }

    /**
     * Returns whether the cyclic refresh segments the current frame.
     *
     * @return whether it is active
     */
    boolean cyclicRefreshActive() {
        return cyclicRefreshEnabled && segEnabled;
    }

    /**
     * Returns the smallest segment a block covers in a segment map ({@code get_segment_id}).
     *
     * @param map the segment map
     * @param bsize the block size
     * @param row the block's 8x8 row
     * @param col the block's 8x8 column
     * @return the segment
     */
    int segmentIdOf(byte[] map, int bsize, int row, int col) {
        var xmis = Math.min(miCols - col, Vp9RtCoder.NUM_8X8_WIDE[bsize]);
        var ymis = Math.min(miRows - row, Vp9RtCoder.NUM_8X8_HIGH[bsize]);
        var id = Integer.MAX_VALUE;
        var base = row * miCols + col;
        for (var y = 0; y < ymis; y++) {
            for (var x = 0; x < xmis; x++) {
                id = Math.min(id, map[base + y * miCols + x]);
            }
        }
        return id;
    }

    /**
     * Returns the quantizer index of a segment ({@code vp9_get_qindex}).
     *
     * @param segmentId the segment
     * @return the quantizer index
     */
    int segQindex(int segmentId) {
        if (segEnabled && segAltQEnabled[segmentId]) {
            return Math.clamp(baseQindex + segAltQ[segmentId], 0, 255);
        }
        return baseQindex;
    }

    /**
     * Enables segmentation with map and data updates and clears every segment feature.
     */
    void enableSegmentation() {
        segEnabled = true;
        segUpdateMap = true;
        segUpdateData = true;
        Arrays.fill(segAltQEnabled, false);
        Arrays.fill(segAltQ, 0);
    }

    /**
     * Disables segmentation.
     */
    void disableSegmentation() {
        segEnabled = false;
        segUpdateMap = false;
        segUpdateData = false;
    }

    /**
     * Sets the quantizer delta of a segment.
     *
     * @param segment the segment, from 0 to 7
     * @param delta the quantizer index delta
     */
    void setSegmentAltQ(int segment, int delta) {
        segAltQEnabled[segment] = true;
        segAltQ[segment] = delta;
    }

    /**
     * Returns the rate-distortion multiplier of a quantizer index for the current frame type
     * ({@code vp9_compute_rd_mult_based_on_qindex} with the one-pass real-time factors).
     *
     * @param qindex the quantizer index
     * @return the multiplier, at least one
     */
    int computeRdMult(int qindex) {
        var q = Vp9EncTables.dcQuant(qindex, 0);
        var rdmult = q * q;
        double mult;
        if (keyFrame) {
            mult = 4.35 + 0.001 * qindex;
        } else if (!srcFrameAltRef && (refreshGolden || refreshAlt)) {
            mult = 4.25 + 0.001 * qindex;
        } else {
            mult = 4.15 + 0.001 * qindex;
        }
        rdmult = (int) ((double) rdmult * mult);
        if (good && !keyFrame) {
            var scaled = ((long) rdmult * rdFrameTypeFactor) >> 7;
            scaled += (scaled * rdBoostFactor) >> 7;
            rdmult = (int) Math.min(scaled, Integer.MAX_VALUE);
        }
        return rdmult > 0 ? rdmult : 1;
    }

    /**
     * Records the references and motion vectors of a coded block for the next frame's predictions,
     * unless frames are error resilient.
     *
     * @param m the block's mode information
     * @param row the block's 8x8 row
     * @param col the block's 8x8 column
     * @param bsize the block size
     */
    void storeFrameMvs(ModeInfo m, int row, int col, int bsize) {
        if (errorResilient) {
            return;
        }
        var xmis = Math.min(miCols - col, Vp9RtCoder.NUM_8X8_WIDE[bsize]);
        var ymis = Math.min(miRows - row, Vp9RtCoder.NUM_8X8_HIGH[bsize]);
        var mvs = curFrameMvs;
        for (var y = 0; y < ymis; y++) {
            for (var x = 0; x < xmis; x++) {
                var i = ((row + y) * miCols + col + x) * 4;
                mvs[i] = m.ref0;
                mvs[i + 1] = m.ref1;
                mvs[i + 2] = m.mv0;
                mvs[i + 3] = m.mv1;
            }
        }
    }

    /**
     * Updates the zero motion counters of the 8x8 blocks a coded block covers ({@code
     * update_zeromv_cnt}).
     *
     * @param m the block's mode information
     * @param row the block's 8x8 row
     * @param col the block's 8x8 column
     * @param bsize the block size
     */
    void updateZeroMvCount(ModeInfo m, int row, int col, int bsize) {
        var xmis = Math.min(miCols - col, Vp9RtCoder.NUM_8X8_WIDE[bsize]);
        var ymis = Math.min(miRows - row, Vp9RtCoder.NUM_8X8_HIGH[bsize]);
        var mvRow = m.mv0 >> 16;
        var mvCol = (short) m.mv0;
        var zero = m.ref0 == LAST_FRAME && Math.abs(mvRow) < 8 && Math.abs(mvCol) < 8;
        for (var y = 0; y < ymis; y++) {
            for (var x = 0; x < xmis; x++) {
                var i = (row + y) * miCols + col + x;
                if (zero) {
                    if ((consecZeroMv[i] & 0xFF) < 255) {
                        consecZeroMv[i]++;
                    }
                } else {
                    consecZeroMv[i] = 0;
                }
            }
        }
    }

    /**
     * Codes a frame.
     *
     * <p>The frame is a key frame when it is the first, when forced or when the key frame interval
     * elapses. It is dropped, returning {@code null}, only when dropping is enabled and the buffer
     * underflows.
     *
     * @param picture the frame, of the encoder's size
     * @param start the start timestamp in {@link #TICKS_PER_SECOND} ticks
     * @param end the end timestamp in ticks
     * @param forceKey whether to code a key frame
     * @return the coded frame, or {@code null} if it was dropped
     * @throws MediaException.CapacityExceeded if the coded frame exceeds a size the format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    public byte[] encode(YuvPicture picture, long start, long end, boolean forceKey)
            throws MediaException.CapacityExceeded, InterruptedException {
        nextSource().copyFrom(picture, coders.length);
        return encodeSource(start, end, forceKey);
    }

    /**
     * Codes a high bit depth frame, as {@link #encode(YuvPicture, long, long, boolean)} codes an
     * 8-bit one.
     *
     * @param picture the frame, of the encoder's size and bit depth, in its subsampling or in 4:4:4
     * for 4:4:0
     * @param start the start timestamp in {@link #TICKS_PER_SECOND} ticks
     * @param end the end timestamp in ticks
     * @param forceKey whether to code a key frame
     * @return the coded frame, or {@code null} if it was dropped
     * @throws MediaException.CapacityExceeded if the coded frame exceeds a size the format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    public byte[] encode(Yuv16Picture picture, long start, long end, boolean forceKey)
            throws MediaException.CapacityExceeded, InterruptedException {
        nextSource().copyFrom(picture, coders.length);
        return encodeSource(start, end, forceKey);
    }

    /**
     * Makes this encoder code one spatial layer of a spatially scalable stream, before the first
     * frame.
     *
     * <p>Layer {@code k} predicts from slot {@code k}, which it refreshes, as its last reference,
     * and from slot {@code k - 1}, where the layer below stored its frame of the same superframe,
     * as its golden reference; its frames are error resilient. The layers share the record of the
     * sizes of the slots, which the frame headers need.
     *
     * @param layerId the layer, from 0
     * @param layers the number of layers, from 2 to 3
     * @param widths the shared widths of the pictures of the slots
     * @param heights the shared heights of the pictures of the slots
     */
    public void joinSpatialLayers(int layerId, int layers, int[] widths, int[] heights) {
        this.spatialLayerId = layerId;
        this.spatialLayers = layers;
        this.interLayer = layerId > 0;
        this.slotWidths = widths;
        this.slotHeights = heights;
        this.errorResilient = true;
        refSlot[0] = layerId;
        refSlot[1] = Math.max(0, layerId - 1);
        refSlot[2] = layerId;
    }

    /**
     * Starts the frame of a spatial layer: takes its picture and timestamps, and sets its type,
     * references and rate control target ({@code vp9_rc_get_svc_params}).
     *
     * <p>Only the base layer codes key frames; in a superframe whose base layer is one, the upper
     * layers predict from the layer below alone, with the budget of a key frame.
     *
     * @param picture the layer's picture, of the encoder's size
     * @param start the start timestamp in {@link #TICKS_PER_SECOND} ticks
     * @param end the end timestamp in ticks
     * @param key whether the superframe starts with a key frame
     * @return whether frame dropping is enabled and the layer's buffer is empty after the
     * channel filled it for this frame, so that the superframe should be dropped
     */
    public boolean beginLayer(YuvPicture picture, long start, long end, boolean key) {
        nextSource().copyFrom(picture, coders.length);
        adjustFrameRate(start, end);
        refreshLast = true;
        refreshGolden = false;
        refreshAlt = false;
        refreshFrameContext = false;
        nonReferenceFrame = false;
        temporalLayerId = 0;
        superframeKey = key;
        keyFrame = key && !interLayer;
        refFrameFlags = !interLayer ? 1 : key ? 2 : 3;
        if (key) {
            rc.framesToKey = keyframeInterval > 0 ? keyframeInterval : Integer.MAX_VALUE / 2;
            rc.kfBoost = Vp9RtRateControl.DEFAULT_KF_BOOST;
        }
        if (cyclicRefreshEnabled) {
            cr.updateParameters(this);
        }
        var target = key ? rc.iframeTarget(currentFrame == 0, framerate, 0)
                : rc.pframeTarget(underShootPct, overShootPct, 0, 0);
        rc.setFrameTarget(target, width, height);
        rc.updateBufferPreencode();
        return dropFrames && !key && rc.bufferLevel < 0;
    }

    /**
     * Drops the frame {@link #beginLayer} started, with the rest of its superframe.
     */
    public void dropLayer() {
        postencodeUpdateDropFrame();
        lastFrameDropped = true;
    }

    /**
     * Codes the frame {@link #beginLayer} started.
     *
     * @param below the reconstruction of the layer below in the same superframe, exactly half
     * this layer's size in each direction, or {@code null} for the base layer
     * @return the coded frame
     * @throws MediaException.CapacityExceeded if the coded frame exceeds a size the format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    public byte[] codeLayer(Vp9EncPicture below) throws MediaException.CapacityExceeded, InterruptedException {
        interLayerSource = below;
        var size = encodeFrameToDataRate();
        lastFrameDropped = false;
        anyFrameCoded = true;
        codedFrames++;
        return Arrays.copyOf(bitstream.buffer(), Math.max(1, size));
    }

    /**
     * Points the golden reference, and in a key superframe the last reference too, to the
     * prediction the decoder makes from the layer below at a zero motion vector.
     *
     * <p>The layer below is exactly half this layer's size, so the decoder scales it with a step
     * of half a sample and a phase that depends only on the predicted sample's position: the
     * prediction of every block at a zero motion vector is the same picture, which this method
     * builds with the frame's filter; the mode decision predicts from the layer below only at a
     * zero motion vector and with that filter.
     */
    private void prepareInterLayerReference() {
        interLayerFilter = interpFilter == Vp9Constants.SWITCHABLE ? Vp9Constants.EIGHTTAP : interpFilter;
        if (interLayerRef == null) {
            interLayerRef = new Vp9EncPicture(miCols * 8, miRows * 8, ssX, ssY, 8);
        }
        Vp9InterLayer.upscale(interLayerSource, interLayerRef, interLayerFilter);
        slots[refSlot[1]] = interLayerRef;
        if (superframeKey) {
            slots[refSlot[0]] = interLayerRef;
        }
    }

    /**
     * Returns the reconstruction a spatial layer stored in its slot, for the layer above.
     *
     * @return the reconstruction of the frame coded last
     */
    public Vp9EncPicture layerReconstruction() {
        return slots[refSlot[0]];
    }

    /**
     * Makes the current source the last source and returns the picture that receives the next
     * source.
     *
     * @return the picture
     */
    private Vp9EncPicture nextSource() {
        var previous = lastSource;
        lastSource = source;
        source = previous != null ? previous : new Vp9EncPicture(width, height, ssX, ssY, bitDepth);
        return source;
    }

    /**
     * Codes the frame whose samples are in {@link #source}.
     *
     * @param start the start timestamp in ticks
     * @param end the end timestamp in ticks
     * @param forceKey whether to code a key frame
     * @return the coded frame, or {@code null} if it was dropped
     * @throws MediaException.CapacityExceeded if the coded frame exceeds a size the format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    private byte[] encodeSource(long start, long end, boolean forceKey)
            throws MediaException.CapacityExceeded, InterruptedException {
        adjustFrameRate(start, end);
        refreshLast = true;
        refreshGolden = false;
        refreshAlt = false;
        refreshFrameContext = !errorResilient;
        nonReferenceFrame = false;
        temporalLayerId = 0;
        if (temporalLayers > 1) {
            var key = currentFrame == 0 || forceKey
                    || (keyframeInterval > 0 && currentSuperframe % keyframeInterval == 0);
            startLayer(key);
            getSvcParams(key);
        } else {
            refFrameFlags = nextRefFrameFlags;
            getOnePassCbrParams(forceKey);
        }
        var size = encodeFrameToDataRate();
        if (temporalLayers > 1) {
            saveLayer();
        }
        if (size < 0) {
            lastFrameDropped = true;
            return null;
        }
        lastFrameDropped = false;
        anyFrameCoded = true;
        codedFrames++;
        return Arrays.copyOf(bitstream.buffer(), Math.max(1, size));
    }

    /**
     * Updates the frame rate from a frame's timestamps ({@code adjust_frame_rate}).
     *
     * @param start the start timestamp
     * @param end the end timestamp
     */
    private void adjustFrameRate(long start, long end) {
        long thisDuration;
        var step = 0;
        if (firstTimeStamp == Long.MIN_VALUE) {
            firstTimeStamp = start;
        }
        if (start == firstTimeStamp) {
            thisDuration = end - start;
            step = 1;
        } else {
            var lastDuration = lastEndTimeStampSeen - lastTimeStampSeen;
            thisDuration = end - lastEndTimeStampSeen;
            if (lastDuration != 0) {
                step = (int) ((thisDuration - lastDuration) * 10 / lastDuration);
            }
        }
        if (thisDuration > 0) {
            if (step != 0) {
                newFramerate((double) TICKS_PER_SECOND / thisDuration);
            } else {
                var interval = Math.min((double) (end - firstTimeStamp), (double) TICKS_PER_SECOND);
                var avgDuration = TICKS_PER_SECOND / framerate;
                avgDuration *= (interval - avgDuration + thisDuration);
                avgDuration /= interval;
                newFramerate(TICKS_PER_SECOND / avgDuration);
            }
        }
        lastTimeStampSeen = start;
        lastEndTimeStampSeen = end;
    }

    /**
     * Applies a measured frame rate to the rate control ({@code vp9_new_framerate}).
     *
     * @param rate the frame rate
     */
    private void newFramerate(double rate) {
        framerate = rate < 0.1 ? 30 : rate;
        rc.updateFramerate(targetBandwidth, framerate, mbs);
        rc.setGfIntervalRange(framerate, width, height);
    }

    /**
     * Computes the frame type, golden refresh and target of a single layer frame ({@code
     * vp9_rc_get_one_pass_cbr_params}).
     *
     * @param forceKey whether a key frame is forced
     */
    private void getOnePassCbrParams(boolean forceKey) {
        var autoKey = keyframeInterval > 0;
        if (currentFrame == 0 || forceKey || (autoKey && rc.framesToKey == 0)) {
            keyFrame = true;
            rc.framesToKey = autoKey ? keyframeInterval : Integer.MAX_VALUE / 2;
            rc.kfBoost = Vp9RtRateControl.DEFAULT_KF_BOOST;
        } else {
            keyFrame = false;
        }
        if (rc.framesTillGfUpdateDue == 0) {
            if (cyclicRefreshEnabled) {
                cr.setGoldenUpdate(rc);
            } else {
                rc.baselineGfInterval = (rc.minGfInterval + rc.maxGfInterval) / 2;
            }
            rc.framesTillGfUpdateDue = rc.baselineGfInterval;
            if (rc.framesTillGfUpdateDue > rc.framesToKey) {
                rc.framesTillGfUpdateDue = rc.framesToKey;
            }
            refreshGolden = true;
            rc.gfuBoost = Vp9RtRateControl.DEFAULT_GF_BOOST;
        }
        if (cyclicRefreshEnabled) {
            cr.updateParameters(this);
        }
        int target;
        if (keyFrame) {
            target = rc.iframeTarget(currentFrame == 0, framerate, 0);
        } else {
            target = rc.pframeTarget(underShootPct, overShootPct, 0, 0);
        }
        rc.setFrameTarget(target, width, height);
        rc.updateBufferPreencode();
    }

    /**
     * Codes, filters and writes the current frame and updates the references and rate control
     * ({@code encode_frame_to_data_rate}).
     *
     * @return the frame size in bytes, or -1 if the frame was dropped
     * @throws MediaException.CapacityExceeded if the coded frame exceeds a size the format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    private int encodeFrameToDataRate() throws MediaException.CapacityExceeded, InterruptedException {
        lfDeltaUpdate = false;
        if (keyFrame) {
            disableSegmentation();
            Arrays.fill(segAltQEnabled, false);
            Arrays.fill(segAltQ, 0);
        }
        if (!encodeWithoutRecodeLoop()) {
            return -1;
        }
        if (keyFrame) {
            refreshLast = true;
        }
        if (!filteredInLoop) {
            if (good) {
                searchFilterLevel();
                lastFilterLevel = filterLevel;
            } else {
                pickFilterLevel();
            }
            applyLoopFilter();
        }
        refreshMask = keyFrame ? 0xFF : (refreshLast ? 1 << refSlot[0] : 0) | (refreshGolden ? 1 << refSlot[1] : 0)
                | (refreshAlt ? 1 << refSlot[2] : 0);
        var reference = refreshMask == 0 ? null : freePicture();
        copyTarget = reference;
        var copy = reference != null && coders.length > 1 ? ParallelBands.start(copyReference::run) : null;
        int size;
        try {
            size = bitstream.pack();
        } finally {
            if (copy != null) {
                copy.join();
            }
        }
        if (segUpdateMap) {
            for (var i = 0; i < miRows * miCols; i++) {
                lastSegMap[i] = (byte) miGrid[i].segmentId;
            }
        }
        updateReferenceFrames(reference, copy == null);
        if (refreshFrameContext) {
            frameContexts[frameContextIdx].copyFrom(fc);
        }
        nextRefFrameFlags = refFrameFlagsAfter();
        lastKeyFrame = keyFrame;
        lastFrameKey = keyFrame;
        lastQuantizer = baseQindex;
        if (good && !keyFrame) {
            maxMvMagnitude = frameMaxMvMagnitude;
        }
        postencodeUpdate(size);
        if (!keyFrame) {
            computeFrameLowMotion();
        }
        if (!errorResilient) {
            prevFrameMvs = curFrameMvs;
        }
        currentFrame++;
        return size;
    }

    /**
     * Returns the references the next frame may use: those in distinct slots, without golden when
     * it is never refreshed.
     *
     * @return the reference flags
     */
    private int refFrameFlagsAfter() {
        var lst = slots[refSlot[0]];
        var gld = slots[refSlot[1]];
        var alt = slots[refSlot[2]];
        var flags = 7;
        if (gld == lst) {
            flags &= ~2;
        }
        if (rc.framesTillGfUpdateDue == Integer.MAX_VALUE && temporalLayers == 1) {
            flags &= ~2;
        }
        if (alt == lst) {
            flags &= ~4;
        }
        if (gld == alt) {
            flags &= ~4;
        }
        return flags;
    }

    /**
     * Picks the quantizer and codes the superblocks of the current frame, coding it again at a
     * higher quantizer after an overshoot on a scene change ({@code encode_without_recode_loop}).
     *
     * @return whether the frame was coded, {@code false} if it was dropped
     * @throws MediaException.CapacityExceeded if the coded frame exceeds a size the format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    private boolean encodeWithoutRecodeLoop() throws MediaException.CapacityExceeded, InterruptedException {
        filteredInLoop = false;
        computeSourceSad = lastSource != null;
        if (temporalLayers > 1 && (temporalLayerId < temporalLayers - 1 || currentSuperframe < 1)) {
            computeSourceSad = false;
            Arrays.fill(contentStateSbFd, 0);
        }
        if (keyFrame) {
            Arrays.fill(consecZeroMv, (byte) 0);
        }
        rc.highSourceSad = false;
        if (speed >= 5) {
            sceneDetection();
        }
        noise.update(this);
        if (!keyFrame && !rc.highSourceSad && dropFrames && rc.bufferLevel < 0 && spatialLayers == 1) {
            postencodeUpdateDropFrame();
            return false;
        }
        if (good) {
            showFrame = true;
            srcFrameAltRef = false;
            Arrays.fill(signBias, 0);
            referenceMode = SINGLE_REFERENCE;
            setGoodFeatures(speed, goodBest);
            interpFilter = keyFrame ? Vp9Constants.EIGHTTAP : Vp9Constants.SWITCHABLE;
        } else {
            var noiseHigh = noise.enabled && width >= 1280 && height >= 720
                    && noise.extractLevel() >= Vp9RtNoiseEstimate.MEDIUM;
            sf.set(speed, keyFrame, width, height, temporalLayers > 1, temporalLayerId, temporalLayers,
                    nonReferenceFrame, noiseHigh, lastFrameDropped, rc.avgFrameLowMotion, rc.avgFrameQindexInter,
                    currentFrame);
            setRdSpeedThresholds();
            interpFilter = sf.defaultInterpFilter;
        }
        if (interLayer) {
            prepareInterLayerReference();
        }
        txSizeSearchTx8x8 = !keyFrame;
        var cbrMbs = cyclicRefreshEnabled && cr.apply ? crBitsPerMb() : null;
        var q = rc.pickQ(keyFrame, currentFrame, temporalLayers, width, height, cbrMbs, mbs);
        if (rc.forceMaxQ) {
            q = rc.worstQuality;
            rc.forceMaxQ = false;
        }
        if (!keyFrame) {
            allowHp = q < 200;
            mvCostRow = allowHp ? mvCostRowHp : mvCostRowLp;
            mvCostCol = allowHp ? mvCostColHp : mvCostColLp;
        }
        useSkinDetection = cyclicRefreshEnabled && speed >= 5 && ssX == 1 && ssY == 1 && bitDepth == 8;
        baseQindex = q;
        Vp9RtPartition.setFrameThresholds(this, q);
        setupFrame();
        if (sf.overshootDetectionCbrRt == Vp9RtSpeed.FAST_DETECTION_MAXQ && rc.highSourceSad) {
            var newQ = encodedFrameOvershoot(-1, q);
            if (newQ >= 0) {
                baseQindex = newQ;
                Vp9RtPartition.setFrameThresholds(this, newQ);
            }
        }
        if (cyclicRefreshEnabled) {
            cr.setup(this);
        }
        encodeFrame(!good && !(sf.overshootDetectionCbrRt == Vp9RtSpeed.RE_ENCODE_MAXQ && rc.highSourceSad));
        if (sf.overshootDetectionCbrRt == Vp9RtSpeed.RE_ENCODE_MAXQ && rc.highSourceSad) {
            var savedProbs = fc.probs.clone();
            var savedRefDeltas = lfLastRefDeltas.clone();
            var savedModeDeltas = lfLastModeDeltas.clone();
            var savedFilter = interpFilter;
            refreshMask = (refreshLast ? 1 << refSlot[0] : 0) | (refreshGolden ? 1 << refSlot[1] : 0)
                    | (refreshAlt ? 1 << refSlot[2] : 0);
            var frameSize = bitstream.pack() << 3;
            System.arraycopy(savedProbs, 0, fc.probs, 0, savedProbs.length);
            System.arraycopy(savedRefDeltas, 0, lfLastRefDeltas, 0, 4);
            System.arraycopy(savedModeDeltas, 0, lfLastModeDeltas, 0, 2);
            interpFilter = savedFilter;
            var newQ = encodedFrameOvershoot(frameSize, baseQindex);
            if (newQ >= 0) {
                baseQindex = newQ;
                Vp9RtPartition.setFrameThresholds(this, newQ);
                if (cyclicRefreshEnabled) {
                    Arrays.fill(segmentationMap, (byte) 0);
                    Arrays.fill(cr.lastCodedQMap, (byte) 255);
                    cr.sbIndex = 0;
                    disableSegmentation();
                }
                encodeFrame(true);
            }
        }
        if (cyclicRefreshEnabled && segEnabled && !keyFrame) {
            cr.postencode(this);
        }
        return true;
    }

    /**
     * Returns the bits per macroblock the rate model predicts at each quantizer index with the
     * cyclic refresh applied.
     *
     * @return the bits per macroblock by quantizer index
     */
    private int[] crBitsPerMb() {
        var model = crModel;
        Arrays.fill(model, 0);
        var cf = rc.correctionFactor(keyFrame);
        for (var i = rc.bestQuality; i <= rc.worstQuality; i++) {
            model[i] = cr.bitsPerMb(this, i, cf);
        }
        return model;
    }

    /**
     * Resets the past state of key and error resilient frames and loads the probabilities ({@code
     * setup_frame}).
     */
    private void setupFrame() {
        if (keyFrame || errorResilient) {
            setupPastIndependence();
        } else {
            frameContextIdx = good && refreshAlt ? 1 : 0;
        }
        if (keyFrame) {
            refreshGolden = true;
            refreshAlt = true;
        } else {
            fc.copyFrom(frameContexts[frameContextIdx]);
        }
    }

    /**
     * Resets the segmentation, loop filter deltas and probabilities to their defaults ({@code
     * vp9_setup_past_independence}).
     */
    private void setupPastIndependence() {
        Arrays.fill(segAltQEnabled, false);
        Arrays.fill(segAltQ, 0);
        Arrays.fill(lastSegMap, (byte) 0);
        Arrays.fill(lfLastRefDeltas, 0);
        Arrays.fill(lfLastModeDeltas, 0);
        lfRefDeltas[0] = 1;
        lfRefDeltas[1] = 0;
        lfRefDeltas[2] = -1;
        lfRefDeltas[3] = -1;
        lfModeDeltas[0] = 0;
        lfModeDeltas[1] = 0;
        lfDeltaUpdate = true;
        fc.setDefaults();
        for (var context : frameContexts) {
            context.copyFrom(fc);
        }
        frameContextIdx = 0;
    }

    /**
     * Sets the threshold multiplier of each mode ({@code vp9_set_rd_speed_thresholds}).
     */
    private void setRdSpeedThresholds() {
        Arrays.fill(threshMult, good && goodSpeed.best ? -500 : 0);
        if ((good ? goodSpeed.adaptiveRdThresh : sf.adaptiveRdThresh) != 0) {
            threshMult[0] = 300;
            threshMult[2] = 300;
            threshMult[1] = 300;
        } else {
            threshMult[0] = 0;
            threshMult[2] = 0;
            threshMult[1] = 0;
        }
        threshMult[3] += 1000;
        threshMult[4] += 1000;
        threshMult[5] += 1000;
        threshMult[6] += 1000;
        threshMult[7] += 1000;
        threshMult[8] += 1000;
        threshMult[13] += 1000;
        threshMult[14] += 1000;
        threshMult[15] += 1000;
        threshMult[16] += 1500;
        threshMult[17] += 2000;
        threshMult[9] += 1000;
        threshMult[18] += 1500;
        threshMult[19] += 2000;
        threshMult[10] += 2000;
        threshMult[11] += 2000;
        threshMult[12] += 2000;
        threshMult[20] += 2500;
        threshMult[21] += 2500;
        threshMult[22] += 2000;
        threshMult[23] += 2000;
        for (var i = 24; i < 30; i++) {
            threshMult[i] += 2500;
        }
    }

    /**
     * The threshold multiplier of each reference combination of the sub-8x8 mode search, in the
     * order of {@code vp9_ref_order} ({@code vp9_set_rd_speed_thresholds_sub8x8}).
     */
    private static final int[] SUB8X8_THRESH_MULT = {2500, 2500, 2500, 4500, 4500, 2500};

    /**
     * The threshold multipliers of {@link #SUB8X8_THRESH_MULT} at the best quality.
     */
    private static final int[] SUB8X8_THRESH_MULT_BEST = {2000, 2000, 2000, 4000, 4000, 2000};

    /**
     * Computes the mode thresholds of every segment and block size ({@code set_block_thresholds}).
     */
    private void setBlockThresholds() {
        for (var seg = 0; seg < 8; seg++) {
            var qindex = Math.clamp(segQindex(seg), 0, 255);
            var q = Math.max((int) (StrictMath.pow(Vp9EncTables.dcQuant(qindex, 0) / 4.0, 1.25) * 5.12), 8);
            for (var bsize = 0; bsize < 13; bsize++) {
                var t = q * RD_THRESH_BLOCK_SIZE_FACTOR[bsize];
                var threshMax = Integer.MAX_VALUE / t;
                var base = (seg * 13 + bsize) * Vp9RtPickMode.MAX_MODES;
                if (bsize < Vp9Constants.BLOCK_8X8) {
                    var sub8x8 = good && goodSpeed.best ? SUB8X8_THRESH_MULT_BEST : SUB8X8_THRESH_MULT;
                    for (var i = 0; i < sub8x8.length; i++) {
                        rdThreshes[base + i] = sub8x8[i] < threshMax ? sub8x8[i] * t / 4
                                : Integer.MAX_VALUE;
                    }
                    continue;
                }
                for (var i = 0; i < Vp9RtPickMode.MAX_MODES; i++) {
                    rdThreshes[base + i] = threshMult[i] < threshMax ? threshMult[i] * t / 4 : Integer.MAX_VALUE;
                }
            }
        }
    }

    /**
     * Computes the rate-distortion multiplier, thresholds and, every eighth frame and on key
     * frames, the mode and motion vector costs ({@code vp9_initialize_rd_consts}).
     */
    private void initializeRdConsts() {
        rdMult = computeRdMult(baseQindex);
        setBlockThresholds();
        if (good) {
            rdCosts.build(fc.probs, keyFrame);
        }
        if (good) {
            fillModeCosts(fc.probs);
            if (!keyFrame) {
                fillMotionCosts(fc.probs, allowHp);
            }
        } else if ((currentFrame & 7) == 1 || keyFrame) {
            // the tables serve the frames after this one too
            costs.setModes(fc.probs);
            fillModeCosts(fc.probs);
            if (!keyFrame) {
                costs.setMotion(fc.probs, allowHp);
                fillMotionCosts(fc.probs, allowHp);
            }
        }
    }

    /**
     * Builds the cost tables {@link #costs} describes again, those never built as they were at first.
     */
    private void rebuildCosts() {
        if (costs.modes() != null) {
            fillModeCosts(costs.modes());
        }
        Arrays.fill(mvJointCost, 0);
        Arrays.fill(interModeCost, 0);
        for (var high : new boolean[]{!costs.lastHighPrecision, costs.lastHighPrecision}) {
            if (costs.motion(high) != null) {
                fillMotionCosts(costs.motion(high), high);
            } else {
                Arrays.fill(high ? mvCostRowHp : mvCostRowLp, 0);
                Arrays.fill(high ? mvCostColHp : mvCostColLp, 0);
            }
        }
    }

    private void fillMotionCosts(int[] probs, boolean highPrecision) {
        Vp9EncMv.buildCostTable(probs, highPrecision, mvJointCost, highPrecision ? mvCostRowHp : mvCostRowLp,
                highPrecision ? mvCostColHp : mvCostColLp);
        for (var i = 0; i < 7; i++) {
            Vp9EncTables.costTokens(interModeCost, i * 4, probs, Vp9FrameContext.INTER_MODE + i * 3,
                    Vp9Trees.INTER_MODE);
        }
    }

    /**
     * Computes the costs of the intra modes and interpolation filters ({@code
     * vp9_fill_mode_costs}).
     */
    private void fillModeCosts(int[] probs) {
        for (var i = 0; i < 10; i++) {
            for (var j = 0; j < 10; j++) {
                Vp9EncTables.costTokens(kfYModeCosts, (i * 10 + j) * 10, Vp9ProbTables.KF_Y_MODE_PROBS,
                        (i * 10 + j) * 9, Vp9Trees.INTRA_MODE);
            }
        }
        Vp9EncTables.costTokens(mbmodeCost, 0, probs, Vp9FrameContext.Y_MODE + 9, Vp9Trees.INTRA_MODE);
        for (var i = 0; i < 4; i++) {
            Vp9EncTables.costTokens(switchableInterpCosts, i * 3, probs, Vp9FrameContext.SWITCHABLE_INTERP + i * 2,
                    Vp9Trees.SWITCHABLE_INTERP);
        }
    }

    /**
     * Codes every superblock of the current frame and merges the threads' symbol counts ({@code
     * encode_frame_internal}).
     *
     * <p>When the frame is coded on several threads and this is its final coding pass, the same
     * threads also apply the loop filter, each row once the rows it reads are coded, and
     * {@link #filteredInLoop} records it.
     *
     * @param finalPass whether the frame will not be coded again, so its reconstruction can be
     * filtered as soon as it is coded
     */
    private void encodeFrame(boolean finalPass) throws InterruptedException {
        curFrameMvs = freeFrameMvs();
        frameCounts.clear();
        lossless = baseQindex == 0;
        if (lossless) {
            txMode = 0;
        } else if (good) {
            txMode = goodSpeed.txSizeSearch == Vp9GoodSpeed.TX_LARGEST ? 3 : Vp9Constants.TX_MODE_SELECT;
        } else {
            txMode = keyFrame ? 2 : Vp9Constants.TX_MODE_SELECT;
        }
        initializeRdConsts();
        var alignedCols = (miCols + 7) & ~7;
        for (var plane = 0; plane < 3; plane++) {
            Arrays.fill(aboveEntropy[plane], (byte) 0);
        }
        Arrays.fill(abovePartition, (byte) 0);
        usePrevFrameMvs = !errorResilient && anyFrameCoded && !lastKeyFrame && lastShowFrame;
        if (!good && !keyFrame && rc.framesSinceGolden == 0 && temporalLayers == 1 && spatialLayers == 1) {
            refFrameFlags &= ~2;
        }
        for (var i = 0; i < miGrid.length; i++) {
            miGrid[i] = miPool[i];
        }
        for (var coder : coders) {
            coder.startFrame();
        }
        var filter = finalPass && coders.length > 1 && prepareLoopFilter();
        filteredInLoop = wavefront.run(coders, 1 << log2TileCols, filter);
        for (var coder : coders) {
            frameCounts.add(coder.counts);
        }
        if (good) {
            var magnitude = 0;
            for (var coder : coders) {
                magnitude = Math.max(magnitude, coder.maxMvMagnitude);
            }
            frameMaxMvMagnitude = magnitude;
        }
        updateVectorTransforms();
        if (sf.skipEncodeSb) {
            var intra = 0L;
            var inter = 0L;
            var c = frameCounts.counts;
            for (var j = 0; j < 4; j++) {
                intra += c[Vp9EncCounts.INTRA_INTER + j * 2];
                inter += c[Vp9EncCounts.INTRA_INTER + j * 2 + 1];
            }
            sf.skipEncodeFrame = (intra << 2) < inter && !keyFrame;
        } else {
            sf.skipEncodeFrame = false;
        }
    }

    /**
     * Adds the inverse transform calls of an inter frame to the window, clears the coders' counts,
     * and at the end of a window moves the transforms called often enough to the decoder's vector
     * kernels.
     */
    private void updateVectorTransforms() {
        for (var kind = 0; kind < 16; kind++) {
            for (var coder : coders) {
                if (!keyFrame) {
                    transformWindow[kind] += coder.transformCalls[kind];
                }
                coder.transformCalls[kind] = 0;
            }
        }
        if (keyFrame || ++transformWindowFrames < Vp9RtCoder.VECTOR_TRANSFORM_FRAMES) {
            return;
        }
        for (var kind = 0; kind < 16; kind++) {
            if (transformWindow[kind] >= Vp9RtCoder.VECTOR_TRANSFORM_CALLS * Vp9RtCoder.VECTOR_TRANSFORM_FRAMES) {
                vectorTransforms[kind] = true;
            }
            transformWindow[kind] = 0;
        }
        transformWindowFrames = 0;
    }

    /**
     * Codes a tile superblock row.
     *
     * @param coder the coder of the calling thread
     * @param tile the tile column
     * @param sbRow the superblock row
     * @param wait the scheduler, which orders the row after the one above
     */
    void codeRow(Vp9RtCoder coder, int tile, int sbRow, Vp9RtWavefront wait) throws Vp9Wavefront.Aborted {
        coder.codeRow(tile, sbRow, rowTokens(tile, sbRow), wait);
    }

    /**
     * The amount an inter frame's loop filter level is lowered below the level libvpx derives
     * from the quantizer.
     *
     * @implNote This implementation filters inter frames one level less than libvpx: with the
     * rounding of {@link Vp9Quantizer} it lowered the bitrate at equal SSIM-Y by 0.8%
     * and at equal PSNR-Y by 0.3% on two clips.
     */
    private static final int INTER_FILTER_LEVEL_REDUCTION = 1;

    /**
     * Picks the loop filter level from the quantizer ({@code vp9_pick_filter_level} with {@code
     * LPF_PICK_FROM_Q}); a lossless frame is not filtered.
     */
    private void pickFilterLevel() {
        if (lossless) {
            filterLevel = 0;
            return;
        }
        var q = Vp9EncTables.acQuant(baseQindex, 0, bitDepth);
        var guess = switch (bitDepth) {
            case 10 -> (int) ((q * 20723L + 4060632 + (1 << 19)) >> 20);
            case 12 -> (int) ((q * 20723L + 16242526 + (1 << 21)) >> 22);
            default -> (q * 20723 + 1015158 + (1 << 17)) >> 18;
        };
        if (cyclicRefreshEnabled && segEnabled && (baseQindex < 200 || width * height > 320 * 240) && !keyFrame) {
            guess = (5 * guess) >> 3;
        }
        if (keyFrame) {
            guess -= 4;
        } else {
            guess -= INTER_FILTER_LEVEL_REDUCTION;
        }
        filterLevel = Math.clamp(guess, 0, 63);
    }

    /**
     * Picks the loop filter level and sets the levels of every segment, reference and mode, so
     * that the rows can be filtered while the frame is coded.
     *
     * @return whether the frame is filtered at all
     */
    private boolean prepareLoopFilter() {
        pickFilterLevel();
        if (filterLevel == 0) {
            return false;
        }
        setFilterLevels();
        filterFront.reset(sbRows);
        return true;
    }

    /**
     * Filters one superblock row of the reconstruction as one row of the filter wavefront.
     *
     * @param participant the index of the calling thread's coder
     * @param sbRow the superblock row
     * @throws Vp9Wavefront.Aborted if another thread failed
     */
    void filterRow(int participant, int sbRow) throws Vp9Wavefront.Aborted {
        loopFilters[participant].filterRow(recon, sbRow << 3, filterFront);
    }

    /**
     * Wakes the threads waiting on the filter wavefront after a failure.
     */
    void abortFilter() {
        filterFront.abort();
    }

    /**
     * Filters the reconstruction with the current level and deltas.
     */
    private void applyLoopFilter() throws InterruptedException {
        if (filterLevel == 0) {
            return;
        }
        setFilterLevels();
        for (var sbRow = 0; sbRow < sbRows; sbRow++) {
            ParallelBands.checkStop();
            loopFilters[0].filterRow(recon, sbRow << 3);
        }
    }

    /**
     * Sets the loop filter levels of every segment, reference and mode from the current level and
     * deltas.
     */
    private void setFilterLevels() {
        var scale = 1 << (filterLevel >> 5);
        var levels = lfParams.levels;
        for (var seg = 0; seg < 8; seg++) {
            var intraLevel = filterLevel + lfRefDeltas[0] * scale;
            levels[seg * 8] = Math.clamp(intraLevel, 0, 63);
            for (var ref = 1; ref < 4; ref++) {
                for (var mode = 0; mode < 2; mode++) {
                    var interLevel = filterLevel + lfRefDeltas[ref] * scale + lfModeDeltas[mode] * scale;
                    levels[(seg * 4 + ref) * 2 + mode] = Math.clamp(interLevel, 0, 63);
                }
            }
        }
    }

    /**
     * Stores the reconstruction in the slots the current frame refreshes.
     *
     * <p>With several threads, {@link #encodeFrameToDataRate()} copies the reconstruction into the
     * free picture while the calling thread writes the bitstream, which reads neither of them, so
     * the copy is already done here.
     *
     * @param picture the free picture that receives the reconstruction, or {@code null} when the
     * frame refreshes no slot
     * @param copy whether the reconstruction still has to be copied into {@code picture}
     */
    private void updateReferenceFrames(Vp9EncPicture picture, boolean copy) {
        if (picture == null) {
            return;
        }
        if (copy) {
            picture.copyFrom(recon, coders.length);
        }
        for (var i = 0; i < 8; i++) {
            if ((refreshMask & (1 << i)) != 0) {
                slots[i] = picture;
                slotWidths[i] = width;
                slotHeights[i] = height;
            }
        }
    }

    /**
     * Returns the buffer for the motion vectors of the frame being coded: neither the previous frame's nor that of the
     * frame before the running call.
     *
     * @return the buffer, the same one for every coding of a frame
     */
    private int[] freeFrameMvs() {
        for (var i = 0; i < frameMvs.length; i++) {
            if (frameMvs[i] == null) {
                frameMvs[i] = new int[prevFrameMvs.length];
            }
            if (frameMvs[i] != prevFrameMvs && frameMvs[i] != checkpoint.prevFrameMvs) {
                return frameMvs[i];
            }
        }
        throw new AssertionError("no free motion vector buffer");
    }

    /**
     * Returns a reference picture no slot holds, allocating one when needed.
     *
     * @return the free picture
     * @throws IllegalStateException if every picture is in use, which the pool size rules out
     */
    private Vp9EncPicture freePicture() {
        for (var i = 0; i < pool.length; i++) {
            var candidate = pool[i];
            if (candidate == null) {
                candidate = new Vp9EncPicture(width, height, ssX, ssY, bitDepth);
                pool[i] = candidate;
                return candidate;
            }
            var used = false;
            for (var slot : slots) {
                if (slot == candidate) {
                    used = true;
                    break;
                }
            }
            if (!used && candidate != lastSource && candidate != source && !checkpoint.holds(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("no free reference picture");
    }

    /**
     * Updates the rate control after a coded frame ({@code vp9_rc_postencode_update}).
     *
     * @param bytes the frame size in bytes
     */
    private void postencodeUpdate(int bytes) {
        rc.projectedFrameSize = bytes << 3;
        var cf = rc.correctionFactor(keyFrame);
        int projected;
        if (cyclicRefreshEnabled && segEnabled) {
            projected = cr.estimateBitsAtQ(this, cf);
        } else {
            projected = Vp9RtRateControl.estimateBitsAtQ(keyFrame, baseQindex, mbs, cf);
        }
        rc.updateRateCorrectionFactors(keyFrame, projected, baseQindex);
        if (keyFrame) {
            rc.lastQKey = baseQindex;
            rc.avgFrameQindexKey = (3 * rc.avgFrameQindexKey + baseQindex + 2) >> 2;
        } else if (!(refreshGolden || refreshAlt) || temporalLayers > 1) {
            rc.lastQInter = baseQindex;
            rc.avgFrameQindexInter = (3 * rc.avgFrameQindexInter + baseQindex + 2) >> 2;
        }
        if (baseQindex < rc.lastBoostedQindex || keyFrame || refreshGolden) {
            rc.lastBoostedQindex = baseQindex;
        }
        if (keyFrame) {
            rc.lastKfQindex = baseQindex;
        }
        rc.updateBufferPostencode(rc.projectedFrameSize);
        if (temporalLayers > 1) {
            for (var i = temporalLayerId + 1; i < temporalLayers; i++) {
                var lrc = layerRc[i];
                lrc.bitsOffTarget -= rc.projectedFrameSize;
                lrc.bitsOffTarget = Math.min(lrc.bitsOffTarget, lrc.maximumBufferSize);
                lrc.bufferLevel = lrc.bitsOffTarget;
            }
            if (keyFrame) {
                for (var i = 0; i < temporalLayers; i++) {
                    layerRc[i].lastQKey = rc.lastQKey;
                    layerRc[i].avgFrameQindexKey = rc.avgFrameQindexKey;
                }
                if (rc.projectedFrameSize / 3 > rc.avgFrameBandwidth) {
                    rc.avgFrameQindexInter = Math.max(rc.avgFrameQindexInter, (baseQindex + rc.worstQuality) >> 1);
                    for (var i = 0; i < temporalLayers; i++) {
                        layerRc[i].avgFrameQindexInter = rc.avgFrameQindexInter;
                    }
                }
            }
        }
        if (!keyFrame) {
            rc.rollingTargetBits = (int) ((rc.rollingTargetBits * 3L + rc.thisFrameTarget + 2) >> 2);
            rc.rollingActualBits = (int) ((rc.rollingActualBits * 3L + rc.projectedFrameSize + 2) >> 2);
        }
        rc.totalActualBits += rc.projectedFrameSize;
        rc.totalTargetBits += rc.avgFrameBandwidth;
        if (temporalLayers > 1) {
            rc.framesSinceGolden++;
        } else if (refreshGolden) {
            rc.framesSinceGolden = 0;
            if (rc.framesTillGfUpdateDue > 0) {
                rc.framesTillGfUpdateDue--;
            }
        } else if (!refreshAlt) {
            if (rc.framesTillGfUpdateDue > 0) {
                rc.framesTillGfUpdateDue--;
            }
            rc.framesSinceGolden++;
        }
        if (keyFrame) {
            rc.framesSinceKey = 0;
        }
        rc.framesSinceKey++;
        rc.framesToKey--;
        if (!keyFrame) {
            rc.resetHighSourceSad = false;
        }
        rc.lastAvgFrameBandwidth = rc.avgFrameBandwidth;
    }

    /**
     * Updates the rate control after a dropped frame ({@code vp9_rc_postencode_update_drop_frame}).
     */
    private void postencodeUpdateDropFrame() {
        currentFrame++;
        rc.framesSinceKey++;
        rc.framesToKey--;
        rc.rc2Frame = 0;
        rc.rc1Frame = 0;
        rc.lastAvgFrameBandwidth = rc.avgFrameBandwidth;
        rc.lastQInter = baseQindex;
    }

    /**
     * Updates the average share of blocks with little motion ({@code
     * vp9_compute_frame_low_motion}).
     */
    private void computeFrameLowMotion() {
        var count = 0;
        var units = miRows * miCols;
        for (var i = 0; i < units; i++) {
            var mi = miGrid[i];
            if (mi.ref0 == LAST_FRAME && Math.abs(mi.mv0 >> 16) < 16 && Math.abs((short) mi.mv0) < 16) {
                count++;
            }
        }
        count = 100 * count / units;
        rc.avgFrameLowMotion = (3 * rc.avgFrameLowMotion + count) >> 2;
    }

    /**
     * Detects a scene change from the sums of differences of sampled superblocks against the
     * previous source ({@code vp9_scene_detection_onepass}).
     */
    private void sceneDetection() {
        if (lastSource == null || (temporalLayers > 1 && currentSuperframe == 0)) {
            return;
        }
        rc.highSourceSad = false;
        rc.highNumBlocksWithMotion = false;
        var minThresh = 65000L;
        var thresh = 8.0f;
        if (sceneRows.length < 3 * sbRows) {
            sceneRows = new long[3 * sbRows];
        }
        var bands = Math.min(coders.length, sbRows);
        if (bands > 1) {
            sceneBands = bands;
            ParallelBands.run(bands, sceneBand);
        } else {
            for (var r = 0; r < sbRows; r++) {
                sceneRow(r);
            }
        }
        var numSamples = 0;
        var numZero = 0;
        long avgSad = 0;
        for (var r = 0; r < sbRows; r++) {
            avgSad += sceneRows[3 * r];
            numSamples += (int) sceneRows[3 * r + 1];
            numZero += (int) sceneRows[3 * r + 2];
        }
        if (numSamples > 0) {
            avgSad /= numSamples;
        }
        var threshold = Math.max(minThresh, (long) (rc.avgSourceSad * thresh) & 0xFFFFFFFFL);
        rc.highSourceSad = avgSad > threshold && rc.framesSinceKey > 2 && numZero < 3 * (numSamples >> 2);
        rc.avgSourceSad = (3 * rc.avgSourceSad + avgSad) >> 2;
        if (numZero < (3 * numSamples >> 2)) {
            rc.highNumBlocksWithMotion = true;
        }
        if (rc.highSourceSad && rc.lastQInter == rc.bestQuality && rc.avgFrameQindexInter < (rc.bestQuality << 1)
                && rc.rateCorrectionFactors[Vp9RtRateControl.INTER_NORMAL] == Vp9RtRateControl.MIN_BPB_FACTOR) {
            rc.rateCorrectionFactors[Vp9RtRateControl.INTER_NORMAL] = 0.5;
            rc.avgFrameQindexInter = rc.worstQuality;
            rc.bufferLevel = rc.optimalBufferLevel;
            rc.bitsOffTarget = rc.optimalBufferLevel;
            rc.resetHighSourceSad = true;
        }
        if (!keyFrame && rc.resetHighSourceSad) {
            rc.thisFrameTarget = rc.avgFrameBandwidth;
        }
    }

    /**
     * Runs {@link #sceneRow} over the superblock rows of one band of {@link #sceneDetection()}.
     *
     * @param band the band, from zero to {@link #sceneBands} minus one
     */
    private void sceneBandRows(int band) {
        var bands = sceneBands;
        for (var r = ParallelBands.start(band, bands, sbRows); r < ParallelBands.start(band + 1, bands, sbRows); r++) {
            sceneRow(r);
        }
    }

    /**
     * Copies the reconstruction into {@link #copyTarget}, in one band fewer than there are coders.
     */
    private void copyReference() {
        copyTarget.copyFrom(recon, coders.length - 1);
    }

    /**
     * Samples the sums of absolute differences between the source and the last source of the
     * interior superblocks of one superblock row in a checkerboard pattern, for
     * {@link #sceneDetection()}, and stores their sum, count and number of zero sums in
     * {@link #sceneRows}.
     *
     * @param r the superblock row
     */
    private void sceneRow(int r) {
        var edsp = Vp9EncDsp.INSTANCE;
        long sum = 0;
        var samples = 0;
        var zeros = 0;
        for (var c = 0; c < sbCols; c++) {
            if (r > 0 && c > 0 && r < sbRows - 1 && c < sbCols - 1 && ((r % 2 == 0 && c % 2 == 0)
                    || (r % 2 != 0 && c % 2 != 0))) {
                var off = source.offset(0, c << 6, r << 6);
                var sad = edsp.sad(source.planes[0], off, source.strides[0], lastSource.planes[0], off,
                        lastSource.strides[0], 64, 64);
                sum += sad;
                samples++;
                if (sad == 0) {
                    zeros++;
                }
            }
        }
        sceneRows[3 * r] = sum;
        sceneRows[3 * r + 1] = samples;
        sceneRows[3 * r + 2] = zeros;
    }

    /**
     * Returns the quantizer index of a frame to code again after a large overshoot, resetting the
     * rate control for it ({@code vp9_encodedframe_overshoot}).
     *
     * @param frameSize the frame size in bits, or -1 to decide before coding
     * @param q the current quantizer index
     * @return the new quantizer index, or -1 to keep the frame
     */
    private int encodedFrameOvershoot(int frameSize, int q) {
        var threshQp = 3 * (rc.worstQuality >> 2);
        var threshRate = (long) rc.avgFrameBandwidth << 3;
        if ((sf.overshootDetectionCbrRt == Vp9RtSpeed.FAST_DETECTION_MAXQ || frameSize > threshRate)
                && baseQindex < threshQp) {
            var rcf = rc.rateCorrectionFactors[Vp9RtRateControl.INTER_NORMAL];
            var targetSize = rc.avgFrameBandwidth;
            var sadThr = 64L * 64 * 32;
            if (rc.bufferLevel > (3 * rc.optimalBufferLevel) >> 2 && rc.avgSourceSad < sadThr) {
                q = (q + rc.worstQuality) >> 1;
            } else {
                q = rc.worstQuality;
            }
            cr.counterEncodeMaxqSceneChange = 0;
            rc.reEncodeMaxqSceneChange = true;
            rc.avgFrameQindexInter = q;
            rc.bufferLevel = rc.optimalBufferLevel;
            rc.bitsOffTarget = rc.optimalBufferLevel;
            rc.rc1Frame = 0;
            rc.rc2Frame = 0;
            var targetBitsPerMb = (int) (((long) targetSize << Vp9RtRateControl.BPER_MB_NORMBITS) / mbs);
            var q2 = Vp9EncTables.qindexToQ(q);
            var enumerator = 1800000;
            enumerator += (int) (enumerator * q2) >> 12;
            var newFactor = (double) targetBitsPerMb * q2 / enumerator;
            if (newFactor > rcf) {
                rcf = Math.min(2.0 * rcf, newFactor);
                if (rcf > Vp9RtRateControl.MAX_BPB_FACTOR) {
                    rcf = Vp9RtRateControl.MAX_BPB_FACTOR;
                }
                rc.rateCorrectionFactors[Vp9RtRateControl.INTER_NORMAL] = rcf;
            }
            return q;
        }
        return -1;
    }

    /**
     * The largest motion vector component the blocks of the frame coded last chose, in full
     * samples.
     */
    private int frameMaxMvMagnitude;

    /**
     * Starts a good-quality frame: sets its picture, type, visibility, references and speed
     * features, for one or more {@link #codeGoodFrame} calls and one {@link #commitGoodFrame}.
     *
     * <p>The frame predicts from every reference slot holding a distinct picture. Its
     * rate-distortion multiplier is scaled by its update type and its group's boost, as libvpx's
     * two-pass encoder does ({@code modulate_rdmult}).
     *
     * @param picture the picture to code, of the encoder's size and format; read until the
     * frame is committed
     * @param key whether the frame is a key frame
     * @param show whether the frame is shown
     * @param refreshLast whether the frame refreshes the last reference
     * @param refreshGolden whether the frame refreshes the golden reference
     * @param refreshAlt whether the frame refreshes the alternate reference
     * @param srcAltRef whether the frame codes the source of the current alternate reference
     * @param speedLevel the good-quality speed, from 0 to 4
     * @param best whether the frame is coded at the best quality, whose search ignores
     * {@code speedLevel}
     * @param frameTypeFactor the rate-distortion multiplier share of the update type, in 1/128
     * @param boost the boost of the frame's group, which raises the multiplier of its frames
     * @param futureAltRef whether the alternate reference lies after the frame in display order,
     * which signals its sign bias and lets blocks average it with the last or golden reference,
     * unless the frame is error resilient: the decoder then clears the sign biases
     * ({@code vp9_setup_past_independence}), which rules compound prediction out
     */
    void beginGoodFrame(Vp9EncPicture picture, boolean key, boolean show, boolean refreshLast, boolean refreshGolden,
                        boolean refreshAlt, boolean srcAltRef, int speedLevel, boolean best, int frameTypeFactor,
                        int boost, boolean futureAltRef) {
        lastSource = source;
        source = picture;
        keyFrame = key;
        showFrame = show;
        this.refreshLast = refreshLast || key;
        this.refreshGolden = refreshGolden || key;
        this.refreshAlt = refreshAlt || key;
        srcFrameAltRef = srcAltRef && !key;
        errorResilient = goodErrorResilient;
        refreshFrameContext = !errorResilient;
        nonReferenceFrame = false;
        temporalLayerId = 0;
        speed = speedLevel;
        refFrameFlags = key ? 7 : refFrameFlagsAfter();
        Arrays.fill(signBias, 0);
        signBias[ALTREF_FRAME] = !key && futureAltRef && !errorResilient ? 1 : 0;
        referenceMode = signBias[ALTREF_FRAME] != 0 && !refreshAlt && refFrameFlag(ALTREF_FRAME)
                && (refFrameFlag(LAST_FRAME) || refFrameFlag(GOLDEN_FRAME)) ? REFERENCE_MODE_SELECT : SINGLE_REFERENCE;
        rdFrameTypeFactor = frameTypeFactor;
        rdBoostFactor = RD_BOOST_FACTOR[Math.min(15, boost / 100)];
        if (key) {
            disableSegmentation();
            Arrays.fill(segAltQEnabled, false);
            Arrays.fill(segAltQ, 0);
        }
        setGoodFeatures(speedLevel, best);
        System.arraycopy(lfLastRefDeltas, 0, goodRefDeltas, 0, 4);
        System.arraycopy(lfLastModeDeltas, 0, goodModeDeltas, 0, 2);
    }

    /**
     * Sets the speed features, mode thresholds and motion search range of a frame coded by the
     * rate-distortion search, once its type and refreshes are known.
     *
     * @param speedLevel the good-quality speed, from 0 to 4
     * @param best whether the frame is coded at the best quality
     */
    private void setGoodFeatures(int speedLevel, boolean best) {
        goodSpeed.set(speedLevel, best, keyFrame, (keyFrame || refreshGolden || refreshAlt) && !srcFrameAltRef, width,
                height);
        sf.useQuantFp = false;
        sf.reuseInterPredSby = false;
        sf.skipEncodeSb = false;
        sf.skipEncodeFrame = false;
        sf.useSourceSad = false;
        sf.coeffProbApproxStep = 1;
        sf.oneLoopReducedCoefUpdates = speedLevel >= 4;
        sf.overshootDetectionCbrRt = Vp9RtSpeed.NO_DETECTION;
        setRdSpeedThresholds();
        if (keyFrame) {
            maxMvMagnitude = -1;
        }
        var maxMvDef = Math.min(Math.min(width, height), Vp9RtMotion.MAX_FULL_PEL_VAL);
        mvStepParam = Vp9RdCoder.initSearchRange(goodSpeed.autoMvStepSize && showFrame && maxMvMagnitude >= 0
                ? Math.min(maxMvDef, 2 * maxMvMagnitude) : maxMvDef);
    }

    /**
     * Returns whether the references' sign biases differ, so that the frame header signals a
     * reference mode ({@code vp9_compound_reference_allowed}).
     *
     * @return whether compound prediction may be signaled
     */
    boolean compoundReferenceAllowed() {
        return signBias[GOLDEN_FRAME] != signBias[LAST_FRAME] || signBias[ALTREF_FRAME] != signBias[LAST_FRAME];
    }

    /**
     * The extra rate-distortion multiplier share of each hundred of a group's boost, in 1/128
     * ({@code rd_boost_factor}).
     */
    private static final int[] RD_BOOST_FACTOR = {64, 32, 32, 32, 24, 16, 12, 12, 8, 8, 4, 4, 2, 2, 1, 0};

    /**
     * Codes the frame {@link #beginGoodFrame} started at a quantizer: searches and codes its
     * superblocks, filters the reconstruction and writes the bitstream into {@link #buffer()}.
     *
     * <p>The references and the stored probabilities are left as they were, so the frame can be
     * coded again at another quantizer before {@link #commitGoodFrame} keeps the last coding.
     *
     * @param qindex the quantizer index, from 0 to 255
     * @return the frame size in bytes
     * @throws MediaException.CapacityExceeded if the coded frame exceeds a size the format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    int codeGoodFrame(int qindex) throws MediaException.CapacityExceeded, InterruptedException {
        System.arraycopy(goodRefDeltas, 0, lfLastRefDeltas, 0, 4);
        System.arraycopy(goodModeDeltas, 0, lfLastModeDeltas, 0, 2);
        lfDeltaUpdate = false;
        baseQindex = qindex;
        if (!keyFrame) {
            allowHp = qindex < 200;
            mvCostRow = allowHp ? mvCostRowHp : mvCostRowLp;
            mvCostCol = allowHp ? mvCostColHp : mvCostColLp;
        }
        interpFilter = keyFrame ? Vp9Constants.EIGHTTAP : Vp9Constants.SWITCHABLE;
        setupFrame();
        encodeFrame(false);
        unfilteredLumaError = measureLumaError ? lumaError() : 0;
        searchFilterLevel();
        applyLoopFilter();
        var goldenSlot = srcFrameAltRef ? refSlot[2] : refSlot[1];
        refreshMask = keyFrame ? 0xFF : (refreshLast ? 1 << refSlot[0] : 0) | (refreshGolden ? 1 << goldenSlot : 0)
                | (refreshAlt ? 1 << refSlot[2] : 0);
        return bitstream.pack();
    }

    /**
     * Keeps the last coding of the current good-quality frame: stores its reconstruction in the
     * slots it refreshes and its probabilities in its frame context.
     *
     * <p>A frame that codes the source of the alternate reference and refreshes the golden
     * reference stores its reconstruction in the alternate reference's slot, which then becomes
     * the golden reference, and keeps the previous golden reference as the alternate reference
     * ({@code vp9_preserve_existing_gf}).
     */
    void commitGoodFrame() {
        var swapGoldenAlt = srcFrameAltRef && refreshGolden && !keyFrame;
        var reference = refreshMask == 0 ? null : freePicture();
        updateReferenceFrames(reference, true);
        if (refreshFrameContext) {
            frameContexts[frameContextIdx].copyFrom(fc);
        }
        if (swapGoldenAlt) {
            var slot = refSlot[1];
            refSlot[1] = refSlot[2];
            refSlot[2] = slot;
        }
        if (!keyFrame) {
            maxMvMagnitude = frameMaxMvMagnitude;
        }
        lastFilterLevel = filterLevel;
        lastKeyFrame = keyFrame;
        lastFrameKey = keyFrame;
        lastShowFrame = showFrame;
        lastQuantizer = baseQindex;
        prevFrameMvs = curFrameMvs;
        if (refreshGolden && !keyFrame) {
            framesSinceGolden = 0;
        } else if (showFrame) {
            framesSinceGolden++;
        }
        if (keyFrame) {
            framesSinceGolden = 0;
        }
        currentFrame++;
        anyFrameCoded = true;
        codedFrames++;
    }

    /**
     * The filter level of the previous good-quality frame, where the search of the next starts
     * ({@code last_filt_level}).
     */
    private int lastFilterLevel;

    /**
     * The unfiltered luma of the reconstruction during the filter level search, 8-bit.
     */
    private byte[] unfiltered8;

    /**
     * The unfiltered luma of the reconstruction during the filter level search, 10 or 12-bit.
     */
    private short[] unfiltered16;

    /**
     * The luma error of each filter level tried by the search, -1 when not tried.
     */
    private final long[] levelErrors = new long[64];

    /**
     * Picks the loop filter level that leaves the luma of the reconstruction closest to the
     * source, by a search that halves its step around the previous frame's level and favors lower
     * levels ({@code search_filter_level} with {@code LPF_PICK_FROM_FULL_IMAGE}); a lossless frame
     * is not filtered.
     */
    private void searchFilterLevel() throws InterruptedException {
        if (lossless) {
            filterLevel = 0;
            return;
        }
        var high = bitDepth > 8;
        if (high) {
            if (unfiltered16 == null) {
                unfiltered16 = new short[recon.planes16[0].length];
            }
            System.arraycopy(recon.planes16[0], 0, unfiltered16, 0, unfiltered16.length);
        } else {
            if (unfiltered8 == null) {
                unfiltered8 = new byte[recon.planes8[0].length];
            }
            System.arraycopy(recon.planes8[0], 0, unfiltered8, 0, unfiltered8.length);
        }
        Arrays.fill(levelErrors, -1);
        var maxLevel = 63;
        var mid = Math.clamp(lastFilterLevel, 0, maxLevel);
        var step = mid < 16 ? 4 : mid / 4;
        var bestErr = tryFilterLevel(mid);
        var best = mid;
        levelErrors[mid] = bestErr;
        var direction = 0;
        while (step > 0) {
            var highLevel = Math.min(mid + step, maxLevel);
            var lowLevel = Math.max(mid - step, 0);
            var bias = (bestErr >> (15 - (mid / 8))) * step;
            if (txMode != 0) {
                bias >>= 1;
            }
            if (direction <= 0 && lowLevel != mid) {
                if (levelErrors[lowLevel] < 0) {
                    levelErrors[lowLevel] = tryFilterLevel(lowLevel);
                }
                if (levelErrors[lowLevel] - bias < bestErr) {
                    if (levelErrors[lowLevel] < bestErr) {
                        bestErr = levelErrors[lowLevel];
                    }
                    best = lowLevel;
                }
            }
            if (direction >= 0 && highLevel != mid) {
                if (levelErrors[highLevel] < 0) {
                    levelErrors[highLevel] = tryFilterLevel(highLevel);
                }
                if (levelErrors[highLevel] < bestErr - bias) {
                    bestErr = levelErrors[highLevel];
                    best = highLevel;
                }
            }
            if (best == mid) {
                step /= 2;
                direction = 0;
            } else {
                direction = best < mid ? -1 : 1;
                mid = best;
            }
        }
        filterLevel = best;
    }

    /**
     * Filters the luma of the reconstruction at a level, measures its error against the source
     * and restores the unfiltered luma ({@code try_filter_frame}).
     *
     * @param level the filter level
     * @return the sum of squared luma differences, at the stream's bit depth
     */
    private long tryFilterLevel(int level) throws InterruptedException {
        ParallelBands.checkStop();
        filterLevel = level;
        if (level > 0) {
            setFilterLevels();
            var filter = loopFilters[0];
            filter.lumaOnly = true;
            try {
                for (var sbRow = 0; sbRow < sbRows; sbRow++) {
                    filter.filterRow(recon, sbRow << 3);
                }
            } finally {
                filter.lumaOnly = false;
            }
        }
        long sum = 0;
        var src = source;
        var stride = recon.strides[0];
        if (bitDepth > 8) {
            var r = recon.planes16[0];
            var s = src.planes16[0];
            for (var y = 0; y < height; y++) {
                var ro = y * stride;
                var so = src.offset(0, 0, y);
                for (var x = 0; x < width; x++) {
                    var d = s[so + x] - r[ro + x];
                    sum += (long) d * d;
                }
            }
            System.arraycopy(unfiltered16, 0, recon.planes16[0], 0, unfiltered16.length);
        } else {
            var edsp = Vp9EncDsp.INSTANCE;
            for (var y = 0; y < height; y += 16) {
                var h = Math.min(16, height - y);
                for (var x = 0; x < width; x += 16) {
                    var w = Math.min(16, width - x);
                    sum += Vp9EncDsp.sse(edsp.variance(src.planes[0], src.offset(0, x, y), src.strides[0],
                            recon.planes8[0], y * stride + x, stride, w, h));
                }
            }
            System.arraycopy(unfiltered8, 0, recon.planes8[0], 0, unfiltered8.length);
        }
        return sum;
    }

    /**
     * Returns the bitstream of the last coded frame, valid up to the size the coding returned and
     * until the next coding.
     *
     * @return the buffer
     */
    byte[] buffer() {
        return bitstream.buffer();
    }

    /**
     * The probabilities the cost tables of the real-time modes were built from.
     */
    static final class CostSources {
        private final int[] modes = new int[Vp9FrameContext.SIZE];

        private final int[] highPrecision = new int[Vp9FrameContext.SIZE];

        private final int[] lowPrecision = new int[Vp9FrameContext.SIZE];

        private boolean modesBuilt;

        private boolean highPrecisionBuilt;

        private boolean lowPrecisionBuilt;

        /**
         * Whether the costs of high precision motion vectors are the later ones, which the inter mode and joint costs
         * go with.
         */
        private boolean lastHighPrecision;

        /**
         * The number of changes since the stream started, which tells apart the states one encoder goes through.
         */
        private long version;

        private void setModes(int[] probs) {
            System.arraycopy(probs, 0, modes, 0, modes.length);
            modesBuilt = true;
            version++;
        }

        private void setMotion(int[] probs, boolean high) {
            System.arraycopy(probs, 0, high ? highPrecision : lowPrecision, 0, probs.length);
            if (high) {
                highPrecisionBuilt = true;
            } else {
                lowPrecisionBuilt = true;
            }
            lastHighPrecision = high;
            version++;
        }

        /**
         * {@return the probabilities of the mode costs, or {@code null} before they were built}
         */
        private int[] modes() {
            return modesBuilt ? modes : null;
        }

        /**
         * {@return the probabilities of the motion vector costs of a precision, or {@code null} before they were built}
         */
        private int[] motion(boolean high) {
            return high ? highPrecisionBuilt ? highPrecision : null : lowPrecisionBuilt ? lowPrecision : null;
        }

        /**
         * Copies another state into this one, without allocating.
         *
         * @param other the state to copy
         */
        void copyFrom(CostSources other) {
            System.arraycopy(other.modes, 0, modes, 0, modes.length);
            System.arraycopy(other.highPrecision, 0, highPrecision, 0, highPrecision.length);
            System.arraycopy(other.lowPrecision, 0, lowPrecision, 0, lowPrecision.length);
            modesBuilt = other.modesBuilt;
            highPrecisionBuilt = other.highPrecisionBuilt;
            lowPrecisionBuilt = other.lowPrecisionBuilt;
            lastHighPrecision = other.lastHighPrecision;
            version = other.version;
        }
    }

    /**
     * The state a call changes that later frames depend on. The reference pictures and the motion vectors of the
     * previous frame need no copy: the frames of a call are coded into buffers of their own.
     */
    private final class Checkpoint {
        private final Vp9EncPicture[] slots = new Vp9EncPicture[8];

        private final int[] refSlot = new int[3];

        private final byte[] segmentationMap = new byte[miRows * miCols];

        private final byte[] lastSegMap = new byte[miRows * miCols];

        private final boolean[] segAltQEnabled = new boolean[8];

        private final int[] segAltQ = new int[8];

        private final int[] signBias = new int[4];

        private final byte[] prevPartition = new byte[miRows * miCols];

        private final byte[] prevSegmentId = new byte[sbRows * sbCols];

        private final boolean[] prevVarianceLow = new boolean[sbRows * sbCols * 25];

        private final int[] copiedFrameCnt = new int[sbRows * sbCols];

        private final int[] contentStateSbFd = new int[sbRows * sbCols];

        private final byte[] consecZeroMv = new byte[miRows * miCols];

        private final int[] lfRefDeltas = new int[4];

        private final int[] lfModeDeltas = new int[2];

        private final int[] lfLastRefDeltas = new int[4];

        private final int[] lfLastModeDeltas = new int[2];

        private final long[] layerTarget = new long[3];

        private final double[] layerFramerate = new double[3];

        private final int[] layerAvgFrameSize = new int[3];

        private final int[] slotWidths = new int[8];

        private final int[] slotHeights = new int[8];

        private final int[][] rowThreshFact = new int[Vp9RtEncoder.this.rowThreshFact.length][13 * Vp9RtPickMode.MAX_MODES];

        private final Vp9FrameContext[] frameContexts = {new Vp9FrameContext(), new Vp9FrameContext(),
                new Vp9FrameContext(), new Vp9FrameContext()};

        private final Vp9RtRateControl[] layerRc = {new Vp9RtRateControl(), new Vp9RtRateControl(),
                new Vp9RtRateControl()};

        private final Vp9RtRateControl rc = new Vp9RtRateControl();

        private final Vp9RtCyclicRefresh cr = new Vp9RtCyclicRefresh(miRows, miCols);

        private final Vp9RtNoiseEstimate noise = new Vp9RtNoiseEstimate(width, height);

        private final CostSources costs = new CostSources();

        private boolean skipEncodeFrame;

        private Vp9EncPicture source;

        private Vp9EncPicture lastSource;

        private int[] prevFrameMvs;

        private int[] mvCostRow;

        private int[] mvCostCol;

        private boolean segEnabled;

        private boolean segUpdateMap;

        private boolean segUpdateData;

        private int referenceMode;

        private boolean errorResilient;

        private double framerate;

        private long firstTimeStamp;

        private long lastTimeStampSeen;

        private long lastEndTimeStampSeen;

        private long currentFrame;

        private boolean keyFrame;

        private boolean lastKeyFrame;

        private int baseQindex;

        private int txMode;

        private boolean lossless;

        private int interpFilter;

        private boolean allowHp;

        private boolean refreshLast;

        private boolean refreshGolden;

        private boolean refreshAlt;

        private int refreshMask;

        private int refFrameFlags;

        private int frameContextIdx;

        private boolean refreshFrameContext;

        private int filterLevel;

        private boolean lfDeltaUpdate;

        private boolean useSkinDetection;

        private int temporalLayerId;

        private boolean nonReferenceFrame;

        private boolean showFrame;

        private boolean lastShowFrame;

        private boolean srcFrameAltRef;

        private int framesSinceGolden;

        private int maxMvMagnitude;

        private boolean lastFrameDropped;

        private int lastQuantizer;

        private boolean lastFrameKey;

        private boolean anyFrameCoded;

        private int nextRefFrameFlags;

        private long codedFrames;

        private long frameInLayer;

        private long currentSuperframe;

        private int lastFilterLevel;

        /**
         * {@return whether a picture is a reference of the state this holds}
         */
        private boolean holds(Vp9EncPicture picture) {
            for (var slot : slots) {
                if (slot == picture) {
                    return true;
                }
            }
            return false;
        }

        private void save() {
            System.arraycopy(Vp9RtEncoder.this.slots, 0, slots, 0, slots.length);
            System.arraycopy(Vp9RtEncoder.this.refSlot, 0, refSlot, 0, refSlot.length);
            System.arraycopy(Vp9RtEncoder.this.segmentationMap, 0, segmentationMap, 0, segmentationMap.length);
            System.arraycopy(Vp9RtEncoder.this.lastSegMap, 0, lastSegMap, 0, lastSegMap.length);
            System.arraycopy(Vp9RtEncoder.this.segAltQEnabled, 0, segAltQEnabled, 0, segAltQEnabled.length);
            System.arraycopy(Vp9RtEncoder.this.segAltQ, 0, segAltQ, 0, segAltQ.length);
            System.arraycopy(Vp9RtEncoder.this.signBias, 0, signBias, 0, signBias.length);
            System.arraycopy(Vp9RtEncoder.this.prevPartition, 0, prevPartition, 0, prevPartition.length);
            System.arraycopy(Vp9RtEncoder.this.prevSegmentId, 0, prevSegmentId, 0, prevSegmentId.length);
            System.arraycopy(Vp9RtEncoder.this.prevVarianceLow, 0, prevVarianceLow, 0, prevVarianceLow.length);
            System.arraycopy(Vp9RtEncoder.this.copiedFrameCnt, 0, copiedFrameCnt, 0, copiedFrameCnt.length);
            System.arraycopy(Vp9RtEncoder.this.contentStateSbFd, 0, contentStateSbFd, 0, contentStateSbFd.length);
            System.arraycopy(Vp9RtEncoder.this.consecZeroMv, 0, consecZeroMv, 0, consecZeroMv.length);
            System.arraycopy(Vp9RtEncoder.this.lfRefDeltas, 0, lfRefDeltas, 0, lfRefDeltas.length);
            System.arraycopy(Vp9RtEncoder.this.lfModeDeltas, 0, lfModeDeltas, 0, lfModeDeltas.length);
            System.arraycopy(Vp9RtEncoder.this.lfLastRefDeltas, 0, lfLastRefDeltas, 0, lfLastRefDeltas.length);
            System.arraycopy(Vp9RtEncoder.this.lfLastModeDeltas, 0, lfLastModeDeltas, 0, lfLastModeDeltas.length);
            System.arraycopy(Vp9RtEncoder.this.layerTarget, 0, layerTarget, 0, layerTarget.length);
            System.arraycopy(Vp9RtEncoder.this.layerFramerate, 0, layerFramerate, 0, layerFramerate.length);
            System.arraycopy(Vp9RtEncoder.this.layerAvgFrameSize, 0, layerAvgFrameSize, 0, layerAvgFrameSize.length);
            System.arraycopy(Vp9RtEncoder.this.slotWidths, 0, slotWidths, 0, slotWidths.length);
            System.arraycopy(Vp9RtEncoder.this.slotHeights, 0, slotHeights, 0, slotHeights.length);
            for (var i = 0; i < rowThreshFact.length; i++) {
                System.arraycopy(Vp9RtEncoder.this.rowThreshFact[i], 0, rowThreshFact[i], 0, rowThreshFact[i].length);
            }
            for (var i = 0; i < frameContexts.length; i++) {
                frameContexts[i].copyFrom(Vp9RtEncoder.this.frameContexts[i]);
            }
            for (var i = 0; i < layerRc.length && temporalLayers > 1; i++) {
                layerRc[i].copyFrom(Vp9RtEncoder.this.layerRc[i]);
            }
            rc.copyFrom(Vp9RtEncoder.this.rc);
            cr.copyFrom(Vp9RtEncoder.this.cr);
            noise.copyFrom(Vp9RtEncoder.this.noise);
            if (costs.version != Vp9RtEncoder.this.costs.version) {
                costs.copyFrom(Vp9RtEncoder.this.costs);
            }
            skipEncodeFrame = sf.skipEncodeFrame;
            source = Vp9RtEncoder.this.source;
            lastSource = Vp9RtEncoder.this.lastSource;
            prevFrameMvs = Vp9RtEncoder.this.prevFrameMvs;
            mvCostRow = Vp9RtEncoder.this.mvCostRow;
            mvCostCol = Vp9RtEncoder.this.mvCostCol;
            segEnabled = Vp9RtEncoder.this.segEnabled;
            segUpdateMap = Vp9RtEncoder.this.segUpdateMap;
            segUpdateData = Vp9RtEncoder.this.segUpdateData;
            referenceMode = Vp9RtEncoder.this.referenceMode;
            errorResilient = Vp9RtEncoder.this.errorResilient;
            framerate = Vp9RtEncoder.this.framerate;
            firstTimeStamp = Vp9RtEncoder.this.firstTimeStamp;
            lastTimeStampSeen = Vp9RtEncoder.this.lastTimeStampSeen;
            lastEndTimeStampSeen = Vp9RtEncoder.this.lastEndTimeStampSeen;
            currentFrame = Vp9RtEncoder.this.currentFrame;
            keyFrame = Vp9RtEncoder.this.keyFrame;
            lastKeyFrame = Vp9RtEncoder.this.lastKeyFrame;
            baseQindex = Vp9RtEncoder.this.baseQindex;
            txMode = Vp9RtEncoder.this.txMode;
            lossless = Vp9RtEncoder.this.lossless;
            interpFilter = Vp9RtEncoder.this.interpFilter;
            allowHp = Vp9RtEncoder.this.allowHp;
            refreshLast = Vp9RtEncoder.this.refreshLast;
            refreshGolden = Vp9RtEncoder.this.refreshGolden;
            refreshAlt = Vp9RtEncoder.this.refreshAlt;
            refreshMask = Vp9RtEncoder.this.refreshMask;
            refFrameFlags = Vp9RtEncoder.this.refFrameFlags;
            frameContextIdx = Vp9RtEncoder.this.frameContextIdx;
            refreshFrameContext = Vp9RtEncoder.this.refreshFrameContext;
            filterLevel = Vp9RtEncoder.this.filterLevel;
            lfDeltaUpdate = Vp9RtEncoder.this.lfDeltaUpdate;
            useSkinDetection = Vp9RtEncoder.this.useSkinDetection;
            temporalLayerId = Vp9RtEncoder.this.temporalLayerId;
            nonReferenceFrame = Vp9RtEncoder.this.nonReferenceFrame;
            showFrame = Vp9RtEncoder.this.showFrame;
            lastShowFrame = Vp9RtEncoder.this.lastShowFrame;
            srcFrameAltRef = Vp9RtEncoder.this.srcFrameAltRef;
            framesSinceGolden = Vp9RtEncoder.this.framesSinceGolden;
            maxMvMagnitude = Vp9RtEncoder.this.maxMvMagnitude;
            lastFrameDropped = Vp9RtEncoder.this.lastFrameDropped;
            lastQuantizer = Vp9RtEncoder.this.lastQuantizer;
            lastFrameKey = Vp9RtEncoder.this.lastFrameKey;
            anyFrameCoded = Vp9RtEncoder.this.anyFrameCoded;
            nextRefFrameFlags = Vp9RtEncoder.this.nextRefFrameFlags;
            codedFrames = Vp9RtEncoder.this.codedFrames;
            frameInLayer = Vp9RtEncoder.this.frameInLayer;
            currentSuperframe = Vp9RtEncoder.this.currentSuperframe;
            lastFilterLevel = Vp9RtEncoder.this.lastFilterLevel;
        }

        private void restore() {
            System.arraycopy(slots, 0, Vp9RtEncoder.this.slots, 0, slots.length);
            System.arraycopy(refSlot, 0, Vp9RtEncoder.this.refSlot, 0, refSlot.length);
            System.arraycopy(segmentationMap, 0, Vp9RtEncoder.this.segmentationMap, 0, segmentationMap.length);
            System.arraycopy(lastSegMap, 0, Vp9RtEncoder.this.lastSegMap, 0, lastSegMap.length);
            System.arraycopy(segAltQEnabled, 0, Vp9RtEncoder.this.segAltQEnabled, 0, segAltQEnabled.length);
            System.arraycopy(segAltQ, 0, Vp9RtEncoder.this.segAltQ, 0, segAltQ.length);
            System.arraycopy(signBias, 0, Vp9RtEncoder.this.signBias, 0, signBias.length);
            System.arraycopy(prevPartition, 0, Vp9RtEncoder.this.prevPartition, 0, prevPartition.length);
            System.arraycopy(prevSegmentId, 0, Vp9RtEncoder.this.prevSegmentId, 0, prevSegmentId.length);
            System.arraycopy(prevVarianceLow, 0, Vp9RtEncoder.this.prevVarianceLow, 0, prevVarianceLow.length);
            System.arraycopy(copiedFrameCnt, 0, Vp9RtEncoder.this.copiedFrameCnt, 0, copiedFrameCnt.length);
            System.arraycopy(contentStateSbFd, 0, Vp9RtEncoder.this.contentStateSbFd, 0, contentStateSbFd.length);
            System.arraycopy(consecZeroMv, 0, Vp9RtEncoder.this.consecZeroMv, 0, consecZeroMv.length);
            System.arraycopy(lfRefDeltas, 0, Vp9RtEncoder.this.lfRefDeltas, 0, lfRefDeltas.length);
            System.arraycopy(lfModeDeltas, 0, Vp9RtEncoder.this.lfModeDeltas, 0, lfModeDeltas.length);
            System.arraycopy(lfLastRefDeltas, 0, Vp9RtEncoder.this.lfLastRefDeltas, 0, lfLastRefDeltas.length);
            System.arraycopy(lfLastModeDeltas, 0, Vp9RtEncoder.this.lfLastModeDeltas, 0, lfLastModeDeltas.length);
            System.arraycopy(layerTarget, 0, Vp9RtEncoder.this.layerTarget, 0, layerTarget.length);
            System.arraycopy(layerFramerate, 0, Vp9RtEncoder.this.layerFramerate, 0, layerFramerate.length);
            System.arraycopy(layerAvgFrameSize, 0, Vp9RtEncoder.this.layerAvgFrameSize, 0, layerAvgFrameSize.length);
            System.arraycopy(slotWidths, 0, Vp9RtEncoder.this.slotWidths, 0, slotWidths.length);
            System.arraycopy(slotHeights, 0, Vp9RtEncoder.this.slotHeights, 0, slotHeights.length);
            for (var i = 0; i < rowThreshFact.length; i++) {
                System.arraycopy(rowThreshFact[i], 0, Vp9RtEncoder.this.rowThreshFact[i], 0, rowThreshFact[i].length);
            }
            for (var i = 0; i < frameContexts.length; i++) {
                Vp9RtEncoder.this.frameContexts[i].copyFrom(frameContexts[i]);
            }
            for (var i = 0; i < layerRc.length && temporalLayers > 1; i++) {
                Vp9RtEncoder.this.layerRc[i].copyFrom(layerRc[i]);
            }
            Vp9RtEncoder.this.rc.copyFrom(rc);
            Vp9RtEncoder.this.cr.copyFrom(cr);
            Vp9RtEncoder.this.noise.copyFrom(noise);
            if (costs.version != Vp9RtEncoder.this.costs.version) {
                Vp9RtEncoder.this.costs.copyFrom(costs);
                rebuildCosts();
            }
            sf.skipEncodeFrame = skipEncodeFrame;
            Vp9RtEncoder.this.source = source;
            Vp9RtEncoder.this.lastSource = lastSource;
            Vp9RtEncoder.this.prevFrameMvs = prevFrameMvs;
            Vp9RtEncoder.this.mvCostRow = mvCostRow;
            Vp9RtEncoder.this.mvCostCol = mvCostCol;
            Vp9RtEncoder.this.segEnabled = segEnabled;
            Vp9RtEncoder.this.segUpdateMap = segUpdateMap;
            Vp9RtEncoder.this.segUpdateData = segUpdateData;
            Vp9RtEncoder.this.referenceMode = referenceMode;
            Vp9RtEncoder.this.errorResilient = errorResilient;
            Vp9RtEncoder.this.framerate = framerate;
            Vp9RtEncoder.this.firstTimeStamp = firstTimeStamp;
            Vp9RtEncoder.this.lastTimeStampSeen = lastTimeStampSeen;
            Vp9RtEncoder.this.lastEndTimeStampSeen = lastEndTimeStampSeen;
            Vp9RtEncoder.this.currentFrame = currentFrame;
            Vp9RtEncoder.this.keyFrame = keyFrame;
            Vp9RtEncoder.this.lastKeyFrame = lastKeyFrame;
            Vp9RtEncoder.this.baseQindex = baseQindex;
            Vp9RtEncoder.this.txMode = txMode;
            Vp9RtEncoder.this.lossless = lossless;
            Vp9RtEncoder.this.interpFilter = interpFilter;
            Vp9RtEncoder.this.allowHp = allowHp;
            Vp9RtEncoder.this.refreshLast = refreshLast;
            Vp9RtEncoder.this.refreshGolden = refreshGolden;
            Vp9RtEncoder.this.refreshAlt = refreshAlt;
            Vp9RtEncoder.this.refreshMask = refreshMask;
            Vp9RtEncoder.this.refFrameFlags = refFrameFlags;
            Vp9RtEncoder.this.frameContextIdx = frameContextIdx;
            Vp9RtEncoder.this.refreshFrameContext = refreshFrameContext;
            Vp9RtEncoder.this.filterLevel = filterLevel;
            Vp9RtEncoder.this.lfDeltaUpdate = lfDeltaUpdate;
            Vp9RtEncoder.this.useSkinDetection = useSkinDetection;
            Vp9RtEncoder.this.temporalLayerId = temporalLayerId;
            Vp9RtEncoder.this.nonReferenceFrame = nonReferenceFrame;
            Vp9RtEncoder.this.showFrame = showFrame;
            Vp9RtEncoder.this.lastShowFrame = lastShowFrame;
            Vp9RtEncoder.this.srcFrameAltRef = srcFrameAltRef;
            Vp9RtEncoder.this.framesSinceGolden = framesSinceGolden;
            Vp9RtEncoder.this.maxMvMagnitude = maxMvMagnitude;
            Vp9RtEncoder.this.lastFrameDropped = lastFrameDropped;
            Vp9RtEncoder.this.lastQuantizer = lastQuantizer;
            Vp9RtEncoder.this.lastFrameKey = lastFrameKey;
            Vp9RtEncoder.this.anyFrameCoded = anyFrameCoded;
            Vp9RtEncoder.this.nextRefFrameFlags = nextRefFrameFlags;
            Vp9RtEncoder.this.codedFrames = codedFrames;
            Vp9RtEncoder.this.frameInLayer = frameInLayer;
            Vp9RtEncoder.this.currentSuperframe = currentSuperframe;
            Vp9RtEncoder.this.lastFilterLevel = lastFilterLevel;
        }
    }
}

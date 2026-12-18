package com.github.auties00.smalt.video.av1.internal.encoder;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.internal.codec.EncoderCheckpoints;
import com.github.auties00.smalt.internal.codec.SavedElements;
import com.github.auties00.smalt.video.av1.internal.Av1PicturePool;
import com.github.auties00.smalt.video.av1.internal.SequenceHeader;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.internal.task.Uninterruptible;
import com.github.auties00.smalt.video.av1.Av1FilmGrain;
import com.github.auties00.smalt.video.av1.Av1ScreenContent;
import com.github.auties00.smalt.video.av1.internal.FilmGrainData;
import com.github.auties00.smalt.video.av1.internal.FrameHeader;
import com.github.auties00.smalt.video.av1.internal.Obu;

import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.function.Consumer;

import static com.github.auties00.smalt.video.av1.internal.encoder.FrameUpdateType.ARF;
import static com.github.auties00.smalt.video.av1.internal.encoder.FrameUpdateType.INTERNAL_ARF;
import static com.github.auties00.smalt.video.av1.internal.encoder.FrameUpdateType.INTERNAL_OVERLAY;
import static com.github.auties00.smalt.video.av1.internal.encoder.FrameUpdateType.KEY;
import static com.github.auties00.smalt.video.av1.internal.encoder.FrameUpdateType.LEAF;
import static com.github.auties00.smalt.video.av1.internal.encoder.FrameUpdateType.OVERLAY;

/**
 * Runs the good-quality encoding loop: a lookahead of source pictures, golden frame groups coded
 * as a pyramid of hidden alternate references, and a constant-quality or variable-bitrate rate
 * control that sets each frame's quantizer from its place in the pyramid.
 *
 * <p>Pictures are copied into the lookahead as they arrive; once it holds a full group (or at
 * {@link #finishNext(Consumer)}), the group is coded. A group of {@code n} frames starting after the previous
 * group's last frame codes its last frame first as a hidden alternate reference, then the frames
 * before it recursively: the middle frame of each range as a hidden internal alternate reference,
 * the frames before it, the middle frame shown again through {@code show_existing_frame}, and the
 * frames after it; ranges of fewer than three frames are coded in display order. Every coded frame
 * predicts from up to seven of the eight reference slots, mapped by display order around it: the
 * nearest past frames as {@code LAST} to {@code LAST3}, the nearest future frames as
 * {@code BWDREF} and {@code ALTREF2}, the most recent lowest-level past frame as {@code GOLDEN}
 * and the farthest lowest-level future frame as {@code ALTREF}. Key frames are placed at the
 * first picture, on request, at the key frame interval and at scene cuts the first-pass statistics
 * detect.
 *
 * <p>Each call produces the temporal units of the shown frames it completes, in display order: a
 * temporal unit holds the hidden frames coded since the previous shown frame, then the shown frame
 * or the header that shows an earlier hidden one. The stream does not depend on the thread count.
 * An instance is used by one thread at a time.
 *
 * <p>A {@link #resize} applies to the pictures passed after it. A frame group never spans a
 * change: the group before it ends early, and the first group of the new size predicts from the
 * references of the old size with scaled motion compensation, or starts with a key frame.
 *
 * <p>Inter frames are coded with the real-time encoder's mode decision at the relaxed
 * {@link SpeedFeatures#good} levels, adding compound and skip modes, a rate-distortion partition
 * search, transform type and size searches, the coding of the few best single-reference modes,
 * local warps and the projection of the references' motion vectors.
 *
 * @implNote This implementation ports libaom's good-quality frame structure without frame-parallel
 * reordering ({@code gop_structure.c}, {@code encode_strategy.c}), its key frame test and boosts
 * ({@code pass2_strategy.c}) and its pyramid Lagrangian multipliers ({@code rd_layer_depth_factor}).
 */
public final class Av1GoodEncoder implements Av1Engine {
    /**
     * The longest golden frame group.
     */
    static final int MAX_GF_INTERVAL = 16;

    /**
     * The shortest group coded with an alternate reference.
     */
    private static final int MIN_ARF_INTERVAL = 4;

    /**
     * The most frames the loop decodes per shown frame over a stretch of groups: the shortest group
     * with an alternate reference decodes the hidden alternate reference and a coded overlay
     * besides its frames, five decodes for four shown frames.
     */
    public static final double DECODES_PER_SHOWN_FRAME = (MIN_ARF_INTERVAL + 1.0) / MIN_ARF_INTERVAL;

    /**
     * The deepest pyramid level of an internal alternate reference ({@code gf_max_pyr_height}).
     */
    private static final int MAX_PYRAMID_DEPTH = 5;

    /**
     * The pyramid depth of leaves and coded overlays ({@code MAX_ARF_LAYERS}).
     */
    private static final int LEAF_DEPTH = 6;

    /**
     * The number of frames after an alternate reference the lookahead keeps for the boost and the
     * temporal filter.
     */
    static final int FRAMES_AFTER_ARF = 7;

    /**
     * The temporal filter strength ({@code arnr_strength}).
     */
    private static final int FILTER_STRENGTH = 5;

    /**
     * The base number of pictures the temporal filter averages ({@code arnr_max_frames}).
     */
    private static final int FILTER_FRAMES = 7;

    /**
     * The Lagrangian multiplier scale of each pyramid depth, in 1/128 ({@code rd_layer_depth_factor}).
     */
    private static final int[] LAYER_RD_FACTOR = {160, 160, 160, 160, 192, 208, 224};

    /**
     * The extra Lagrangian multiplier share of each boost hundred, in 1/128 ({@code rd_boost_factor}).
     */
    private static final int[] BOOST_RD_FACTOR = {64, 32, 32, 32, 24, 16, 12, 12, 8, 8, 4, 4, 2, 2, 1, 0};

    /**
     * Holds the rate control and coding settings of a {@link Av1GoodEncoder}.
     *
     * @param speed the good-quality speed level, from 2 (slowest) to 6
     * @param cqQindex the leaf quantizer index of constant quality, or -1 for a variable bitrate
     * @param bitrate the target bitrate of a variable bitrate, in bits per second
     * @param frameRate the frame rate, in frames per second
     * @param minQindex the smallest quantizer index
     * @param maxQindex the largest quantizer index
     * @param keyInterval the key frame interval, 0 for key frames only on request and at scene cuts
     * @param lookahead the lookahead depth, in frames; below {@value #MIN_ARF_INTERVAL} no alternate
     * references are coded
     * @param tileColsLog2 the base-2 logarithm of the tile columns
     * @param threads the number of worker threads, 0 for the pool's size
     * @param tileRowsLog2 the base-2 logarithm of the tile rows
     */
    public record Settings(int speed, int cqQindex, long bitrate, double frameRate, int minQindex, int maxQindex,
                           int keyInterval, int lookahead, int tileColsLog2, int threads, int tileRowsLog2) {
        /**
         * Creates settings with a single tile row.
         *
         * @param speed the good-quality speed level, from 2 (slowest) to 6
         * @param cqQindex the leaf quantizer index of constant quality, or -1 for a variable bitrate
         * @param bitrate the target bitrate of a variable bitrate, in bits per second
         * @param frameRate the frame rate, in frames per second
         * @param minQindex the smallest quantizer index
         * @param maxQindex the largest quantizer index
         * @param keyInterval the key frame interval, 0 for key frames only on request and at scene cuts
         * @param lookahead the lookahead depth, in frames
         * @param tileColsLog2 the base-2 logarithm of the tile columns
         * @param threads the number of worker threads, 0 for the pool's size
         */
        public Settings(int speed, int cqQindex, long bitrate, double frameRate, int minQindex, int maxQindex,
                        int keyInterval, int lookahead, int tileColsLog2, int threads) {
            this(speed, cqQindex, bitrate, frameRate, minQindex, maxQindex, keyInterval, lookahead, tileColsLog2,
                    threads, 0);
        }
    }

    /**
     * Holds one coded temporal unit.
     *
     * @param data the temporal unit
     * @param pts the shown frame's timestamp
     * @param duration the shown frame's duration
     * @param key whether the shown frame is a key frame
     * @param qindex the quantizer index of the shown frame, or of the hidden frame it shows
     */
    public record Unit(byte[] data, long pts, long duration, boolean key, int qindex) {
    }

    /**
     * One source picture of the lookahead.
     */
    private static final class Source {
        /**
         * The picture, owned by the lookahead.
         */
        final Picture picture;

        /**
         * The timestamp.
         */
        final long pts;

        /**
         * The duration.
         */
        final long duration;

        /**
         * Whether the caller requested a key frame.
         */
        final boolean forceKey;

        /**
         * The display index.
         */
        final int display;

        /**
         * The picture width, the size the frame is coded at.
         */
        final int width;

        /**
         * The picture height.
         */
        final int height;

        /**
         * The sequence header the frame is coded under.
         */
        SequenceHeader seq;

        /**
         * The widened luma plane, kept while later frames' statistics need it.
         */
        short[] luma;

        /**
         * The first-pass statistics.
         */
        FirstPass.Stats stats;

        /**
         * The quantizer index the frame was coded with, for the overlay that shows it.
         */
        int qindex;

        /**
         * The film grain the frame signals, in the decoder's model, or {@code null} for none.
         */
        FilmGrainData grain;

        /**
         * Creates a lookahead entry.
         *
         * @param picture the picture, owned by the lookahead
         * @param pts the timestamp
         * @param duration the duration, in the time base
         * @param forceKey whether a key frame is requested
         * @param display the display index
         */
        Source(Picture picture, long pts, long duration, boolean forceKey, int display) {
            this.picture = picture;
            this.pts = pts;
            this.duration = duration;
            this.forceKey = forceKey;
            this.display = display;
            this.width = picture.width();
            this.height = picture.height();
        }

        /**
         * Returns whether the picture has a size.
         *
         * @param width the width to compare with
         * @param height the height to compare with
         * @return {@code true} when the picture is {@code width} by {@code height}
         */
        boolean sized(int width, int height) {
            return this.width == width && this.height == height;
        }
    }

    /**
     * A frame, or new settings, waiting for the group being coded to end; the other component is {@code null}.
     */
    private record Arrival(Source source, Settings settings) {
    }

    /**
     * One step of a group's coding plan.
     *
     * @param type the step type
     * @param display the display index of the frame coded or shown
     * @param depth the pyramid depth
     */
    private record Step(FrameUpdateType type, int display, int depth) {
    }

    /**
     * The width of the frames being coded, the size of the lookahead's head.
     */
    private int width;

    /**
     * The height of the frames being coded.
     */
    private int height;

    /**
     * The frame encoder of the frames being coded.
     */
    private FrameEncoder frame;

    /**
     * The format of the coded pictures and the sequence-level tools.
     */
    private final StreamFormat format;

    /**
     * The sequence header of the pictures last passed to {@link #encode}: the header of
     * {@link #frame} until a {@link #resize} beyond its largest size.
     */
    private SequenceHeader latestSeq;

    /**
     * The display index of the first frame a size change makes a key frame, or -1 for none.
     */
    private int sizeKeyDisplay = -1;

    /**
     * The allocation limits.
     */
    private final MediaLimits limits;

    /**
     * When the frames use the screen content tools.
     */
    private final Av1ScreenContent screenContent;

    /**
     * Whether the frames since the last key frame use the screen content tools, as the key frame
     * decided.
     */
    private boolean screenFrames;

    /**
     * The whole-sample motion decision of screen content frames, or {@code null} when no frame
     * uses the screen content tools.
     */
    private IntegerMvDecision integerMv;

    /**
     * The rate control.
     */
    private final GoodRateControl rc = new GoodRateControl();

    /**
     * The parameters of the frame being coded.
     */
    private final FrameParams params = new FrameParams();

    /**
     * The lookahead, in display order, from the first frame not yet shown.
     */
    private final ArrayDeque<Source> queue = new ArrayDeque<>();

    /**
     * The frames given while a group is coded, and the settings set in between, in order: they join {@link #queue} once
     * the group is complete, so that the groups do not depend on how the work is spread over the calls.
     */
    private final ArrayDeque<Arrival> arriving = new ArrayDeque<>();

    /**
     * The steps of the group being coded, empty between groups.
     */
    private List<Step> steps = List.of();

    private int nextStep;

    /**
     * The number of frames at the head of {@link #queue} the group being coded takes.
     */
    private int groupFrames;

    /**
     * Whether a frame joined {@link #queue} or a group ended last, not a change of the settings: the next group may be
     * planned.
     */
    private boolean due;

    /**
     * What the running call goes back to when it fails or is interrupted.
     */
    private final Checkpoint checkpoint = new Checkpoint();

    /**
     * The last frames pushed, newest last, whose luma the next statistics need.
     */
    private final ArrayDeque<Source> recent = new ArrayDeque<>();

    /**
     * The display index of the frame in each reference slot, -1 when empty.
     */
    private final int[] slotDisplay = new int[FrameEncoder.SLOTS];

    /**
     * The pyramid level of the frame in each reference slot.
     */
    private final int[] slotLevel = new int[FrameEncoder.SLOTS];

    /**
     * The coding order of the frame in each reference slot.
     */
    private final long[] slotCoded = new long[FrameEncoder.SLOTS];

    /**
     * The picture each reference slot's frame was coded from.
     */
    private final Picture[] slotPicture = new Picture[FrameEncoder.SLOTS];

    /**
     * The quantizer index of the frame in each reference slot.
     */
    private final int[] slotQindex = new int[FrameEncoder.SLOTS];

    /**
     * The temporal unit being assembled.
     */
    private final ByteArrayOutputStream unit = new ByteArrayOutputStream(1 << 16);

    /**
     * The percentage of libaom's frame-layer Lagrangian multiplier the mode decision uses: the
     * decision's rate estimates run high against the distortion they are weighed with, and a
     * smaller multiplier compensates.
     */
    private static final int LAMBDA_PERCENT = 70;

    /**
     * The good-quality speed level, 2 to 6.
     */
    private int speed = 4;

    /**
     * The key frame interval, 0 for key frames only on request and at scene cuts.
     */
    private int keyInterval;

    /**
     * The lookahead depth in frames.
     */
    private int lookahead = 35;

    /**
     * The base-2 logarithm of the tile columns.
     */
    private int tileColsLog2;

    /**
     * The base-2 logarithm of the tile rows.
     */
    private int tileRowsLog2;

    /**
     * The number of worker threads, 0 for the pool's size.
     */
    private int threads;

    /**
     * The display index of the next pushed picture.
     */
    private int nextDisplay;

    /**
     * The number of frames coded, the coding order of the next one.
     */
    private long coded;

    /**
     * The display index of the last key frame, or -1 before the first.
     */
    private int lastKeyDisplay = -1;

    /**
     * The display index of the next key frame a group found past its end, or -1 for none.
     */
    private int cutDisplay = -1;

    /**
     * The boost of the group being coded.
     */
    private int gfuBoost = 100;

    /**
     * The boost of the last key frame.
     */
    private int kfBoost = 600;

    /**
     * The temporally filtered picture of the frame being coded, or {@code null} to code its
     * source.
     */
    private Picture filtered;

    /**
     * Whether the current group's alternate reference is shown through
     * {@code show_existing_frame}, rather than by a coded overlay of its source.
     */
    private boolean showArf = true;

    /**
     * The lookahead position of the first frame of the group being coded after its key frame.
     */
    private int groupStart;

    /**
     * The lookahead position of the next key frame after the group's first frame, or the
     * lookahead size when none is known.
     */
    private int nextKey;

    /**
     * The lookahead position of the first picture of another size or sequence header than the
     * group's, or the lookahead size when every picture has the group's.
     */
    private int sizeEnd;

    /**
     * Whether the temporal dependency model sets the quantizers of key frames and alternate
     * references.
     */
    private boolean tpl = true;

    /**
     * The importance the dependency model gives the current group's key frame, or 0 when none.
     */
    private double keyImportance;

    /**
     * The importance the dependency model gives the current group's alternate reference, or 0
     * when none.
     */
    private double arfImportance;

    /**
     * The quantizer index of the last shown frame.
     */
    private int lastQindex;

    /**
     * Whether the last shown frame was a key frame.
     */
    private boolean lastKey;

    /**
     * Creates the loop of a picture size.
     *
     * @param width the picture width
     * @param height the picture height
     * @param color the color description signaled in the sequence header
     * @param limits the allocation limits
     */
    public Av1GoodEncoder(int width, int height, ColorInfo color, MediaLimits limits)
            throws MediaException.LimitExceeded {
        this(width, height, StreamFormat.of(color), limits);
    }

    /**
     * Creates the loop of a picture size and stream format.
     *
     * @param width the picture width
     * @param height the picture height
     * @param format the format of the coded pictures and the sequence-level tools
     * @param limits the allocation limits
     */
    public Av1GoodEncoder(int width, int height, StreamFormat format, MediaLimits limits)
            throws MediaException.LimitExceeded {
        this.width = width;
        this.height = height;
        this.format = format;
        this.screenContent = format.screenContent();
        this.integerMv = screenContent != Av1ScreenContent.NEVER ? new IntegerMvDecision(width, height) : null;
        var seq = sequenceHeader(width, height, format);
        this.latestSeq = seq;
        this.frame = new FrameEncoder(width, height, format.superresDenominator(), seq, limits);
        if (screenContent != Av1ScreenContent.NEVER) {
            // the key frames may search intra block copy, which indexes the whole picture
            IntraBcHash.checkLimits(width, height, limits);
        }
        frame.timing(format.timing());
        this.limits = limits;
        Arrays.fill(slotDisplay, -1);
    }

    /**
     * Builds the sequence header of a stream whose largest picture size is the given one.
     *
     * @param width the largest picture width
     * @param height the largest picture height
     * @param format the format of the coded pictures and the sequence-level tools
     * @return the sequence header
     */
    private static SequenceHeader sequenceHeader(int width, int height, StreamFormat format) {
        var seq = FrameEncoder.sequenceHeader(width, height, format.color(), ObuWriter.level(width, height), true,
                true, SequenceHeader.layoutOf(format.format()), format.bitDepth());
        seq.filmGrainPresent = format.filmGrain();
        if (format.screenContent() != Av1ScreenContent.NEVER) {
            seq.screenContentTools = SequenceHeader.ADAPTIVE;
        }
        format.timing().apply(seq);
        // TODO: choose the super-resolution denominator per frame (libaom's qthresh and auto modes) and
        // code the key frames with it; the inter frames take the fixed denominator, the key frames none
        seq.superRes = format.superresDenominator() > 8;
        return seq;
    }

    /**
     * Changes the size of the pictures passed to {@link #encode} from the next one on. The
     * pictures already in the lookahead keep their size: the frame groups end before the first
     * picture of the new size, whose frames are coded at it and signal it in their headers
     * ({@code frame_size_override_flag}), predicting from the references of the previous size
     * with scaled motion compensation. The first frame of the new size is a key frame when a
     * reference is more than twice its size or less than a sixteenth of it, and a key frame with
     * a new sequence header when the size exceeds the sequence's largest size, which then
     * becomes the new size.
     *
     * @param width the new width, positive
     * @param height the new height, positive
     * @throws MediaException.LimitExceeded if pictures of the new size exceed the limits
     */
    public void resize(int width, int height) throws MediaException.LimitExceeded {
        Av1PicturePool.checkLimits(limits, width, height, latestSeq.layout);
        if (screenContent != Av1ScreenContent.NEVER) {
            IntraBcHash.checkLimits(width, height, limits);
        }
        if (width > latestSeq.maxWidth || height > latestSeq.maxHeight) {
            latestSeq = sequenceHeader(Math.max(width, latestSeq.maxWidth), Math.max(height, latestSeq.maxHeight),
                    format);
        }
    }

    /**
     * Configures the loop; the settings apply from the next group.
     *
     * @param settings the rate control and coding settings
     */
    public void configure(Settings settings) {
        if (nextStep < steps.size() || !arriving.isEmpty()) {
            arriving.add(new Arrival(null, settings));
        } else {
            apply(settings);
        }
    }

    private void apply(Settings settings) {
        due = false;
        this.speed = Math.clamp(settings.speed(), 2, 6);
        this.keyInterval = Math.max(0, settings.keyInterval());
        this.lookahead = Math.max(1, settings.lookahead());
        this.tileColsLog2 = settings.tileColsLog2();
        this.tileRowsLog2 = settings.tileRowsLog2();
        this.threads = settings.threads();
        rc.configure(settings.cqQindex(), settings.bitrate(), settings.frameRate(), Math.max(1, settings.minQindex()),
                settings.maxQindex());
    }

    /**
     * {@inheritDoc}
     * <p>The record holds the sequence header of the pictures last passed to {@link #encode}, which
     * a {@link #resize} beyond the sequence's largest size replaces before the frames coded under
     * the previous one have left the lookahead.
     */
    @Override
    public byte[] codecConfigurationRecord() {
        if (latestSeq == frame.sequenceHeader()) {
            return ObuWriter.av1Config(latestSeq, frame.sequenceHeaderObu());
        }
        return ObuWriter.av1Config(latestSeq, new ObuWriter().sequenceHeader(latestSeq));
    }

    /**
     * Returns the quantizer index of the last shown frame.
     *
     * @return the index
     */
    public int lastQindex() {
        return lastQindex;
    }

    /**
     * Returns whether the last shown frame was a key frame.
     *
     * @return {@code true} for a key frame
     */
    public boolean lastKeyFrame() {
        return lastKey;
    }

    /**
     * Adds a picture to the lookahead and codes every group the lookahead completes.
     *
     * @param picture the picture of the configured size, chroma format and bit depth, a
     * {@code YuvPicture} at 8 bits and a {@code Yuv16Picture} above; it is copied
     * @param pts the timestamp
     * @param duration the duration, in the time base
     * @param forceKey whether the frame must be a key frame
     * @param output the receiver of the coded temporal units
     * @throws MediaException.CapacityExceeded if the coded frame exceeds a size the format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    public void encode(Picture picture, long pts, long duration, boolean forceKey, Consumer<Unit> output)
            throws MediaException.CapacityExceeded, InterruptedException {
        encode(picture, pts, duration, forceKey, null, output);
    }

    /**
     * Adds a picture and the film grain it signals to the lookahead and codes every group the
     * lookahead completes.
     *
     * @param picture the picture of the configured size, chroma format and bit depth, a
     * {@code YuvPicture} at 8 bits and a {@code Yuv16Picture} above; it is copied
     * @param pts the timestamp
     * @param duration the duration, in the time base
     * @param forceKey whether the frame must be a key frame
     * @param grain the film grain of the frame, or {@code null} for none; ignored unless the stream
     * signals film grain
     * @param output the receiver of the coded temporal units
     * @throws IllegalArgumentException if the grain cannot be coded in the stream's chroma format
     * @throws MediaException.CapacityExceeded if the coded frame exceeds a size the format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    public void encode(Picture picture, long pts, long duration, boolean forceKey, Av1FilmGrain grain,
                       Consumer<Unit> output) throws MediaException.CapacityExceeded, InterruptedException {
        perform(() -> {
            take(picture, pts, duration, forceKey, grain);
            codeNext(false, output);
        });
        // a group that codes its last frame twice takes a call more than it has frames: the calls catch up when an
        // interrupt does not ask them to return
        var ahead = true;
        while (ahead && held() > lookahead + MAX_GF_INTERVAL) {
            try {
                ahead = Uninterruptible.attempt(() -> perform(() -> codeNext(false, output)));
            } catch (MediaException.CapacityExceeded _) {
                // the picture of this call is taken: the next call codes this step again and reports the failure
                ahead = false;
            }
        }
    }

    /**
     * {@return the number of frames given and not coded yet, or in the group being coded}
     */
    private int held() {
        var count = queue.size();
        for (var arrival : arriving) {
            if (arrival.source != null) {
                count++;
            }
        }
        return count;
    }

    /**
     * Runs a part of a call that has no effect when it fails or is interrupted.
     *
     * @param part the part to run
     * @throws MediaException.CapacityExceeded if a coded frame exceeds the largest array
     * @throws InterruptedException if the thread is interrupted
     */
    private void perform(ParallelBands.InterruptibleAction<MediaException.CapacityExceeded> part)
            throws MediaException.CapacityExceeded, InterruptedException {
        checkpoint.save();
        var completed = false;
        try {
            part.run();
            completed = true;
        } finally {
            if (!completed) {
                checkpoint.restore();
            }
        }
        checkpoint.complete();
    }

    private void take(Picture picture, long pts, long duration, boolean forceKey, Av1FilmGrain grain)
            throws InterruptedException {
        var source = new Source(SourcePlanes.copy(picture), pts, duration, forceKey, nextDisplay++);
        var seq = latestSeq;
        source.seq = seq;
        source.grain = grain == null || !seq.filmGrainPresent ? null : FilmGrains.toData(grain, seq);
        measure(source);
        arriving.add(new Arrival(source, null));
    }

    /**
     * Codes the next picture still held at the end of the stream.
     *
     * @param output receives the units the picture completes, none when it is hidden
     * @return whether a picture was coded, {@code false} when no frame is left
     * @throws MediaException.CapacityExceeded if the coded frame exceeds a size the format can hold
     * @throws InterruptedException if the thread is interrupted; the call then had no effect
     */
    public boolean finishNext(Consumer<Unit> output) throws MediaException.CapacityExceeded, InterruptedException {
        if (queue.isEmpty() && arriving.isEmpty()) {
            return false;
        }
        perform(() -> codeNext(true, output));
        return true;
    }

    /**
     * Computes a new lookahead picture's first-pass statistics against the two pictures before it.
     *
     * @param source the new picture
     */
    private void measure(Source source) throws InterruptedException {
        if (source.display < firstPassFrames) {
            source.stats = FirstPassAnalyzer.read(firstPass, source.display * FirstPassAnalyzer.VALUES);
            // the frames right before the end of the measurements give their luma to those after
            if (source.display + 2 >= firstPassFrames) {
                source.luma = FirstPass.luma(source.picture);
                recent.add(source);
                while (recent.size() > 2) {
                    recent.removeFirst().luma = null;
                }
            }
            return;
        }
        source.luma = FirstPass.luma(source.picture);
        var last = recent.peekLast();
        Source second = null;
        if (recent.size() >= 2) {
            var it = recent.descendingIterator();
            it.next();
            second = it.next();
        }
        var bands = threads > 0 ? Math.min(threads, ParallelBands.THREADS) : ParallelBands.THREADS;
        source.stats = FirstPass.measure(source.luma, last == null || source.forceKey ? null : lumaAt(last, source),
                second == null ? null : lumaAt(second, source), source.width, source.height, bands);
        recent.add(source);
        while (recent.size() > 2) {
            recent.removeFirst().luma = null;
        }
    }

    /**
     * Returns the luma of an earlier lookahead picture at the size of a later one, resampled when
     * a size change lies between them, so the statistics measure the motion across the change.
     *
     * @param earlier the earlier picture, with its luma
     * @param later the later picture
     * @return the luma, of stride {@code later.width}
     */
    private static short[] lumaAt(Source earlier, Source later) {
        if (earlier.sized(later.width, later.height)) {
            return earlier.luma;
        }
        return FirstPass.resample(earlier.luma, earlier.width, earlier.height, later.width, later.height);
    }

    /**
     * Returns whether a lookahead frame starts a new key frame group: the first frame, a requested
     * key frame, the key frame interval, a size change the references cannot predict or a scene cut
     * ({@code test_candidate_kf}).
     *
     * @param index the frame's position in the lookahead
     * @param sinceKey the number of frames since the last key frame
     * @return {@code true} for a key frame
     */
    private boolean keyAt(int index, int sinceKey) {
        var s = get(index);
        if (lastKeyDisplay < 0 && index == 0 || s.forceKey || s.display == cutDisplay
                || s.display == sizeKeyDisplay) {
            return true;
        }
        if (keyInterval > 0 && sinceKey >= keyInterval) {
            return true;
        }
        if (index == 0 || !available(index + 1) || sinceKey < 3) {
            return false;
        }
        var last = get(index - 1).stats;
        var cur = s.stats;
        var next = stats(index + 1);
        var thresh = 0.085 + Math.min(sinceKey, 31) / 31.0 * 0.035;
        var pcntIntra = 1.0 - cur.pcntInter;
        var modifiedInter = cur.pcntInter - cur.pcntNeutral;
        var slide = cur.intraError < cur.codedError * 1.5 && cur.codedError > last.codedError * 5.0
                && cur.codedError > next.codedError * 5.0;
        if (!(cur.pcntSecondRef < thresh && next.pcntSecondRef < thresh
                && (cur.pcntInter < 0.05 || slide || (pcntIntra > 0.5 && pcntIntra > 1.9 * modifiedInter
                && cur.intraError / Math.max(cur.codedError, 1e-6) < 6.0
                && (Math.abs(last.codedError - cur.codedError) / Math.max(cur.codedError, 1e-6) > 0.4
                || Math.abs(last.intraError - cur.intraError) / Math.max(cur.intraError, 1e-6) > 0.4
                || next.intraError / Math.max(next.codedError, 1e-6) > 3.5))))) {
            return false;
        }
        var decay = 1.0;
        var boost = 0.0;
        var oldBoost = 0.0;
        var tested = 0;
        for (var i = 1; i <= 16 && available(index + i); i++) {
            var f = stats(index + i);
            var ii = Math.min(12.5 * f.intraError / Math.max(f.codedError, 1e-6), 128.0);
            decay *= f.pcntInter > 0.85 ? f.pcntInter : (0.85 + f.pcntInter) / 2.0;
            boost += decay * ii;
            tested = i;
            if (f.pcntInter < 0.05 || ii < 1.5 || (boost - oldBoost < 3.0) || f.intraError < 200) {
                break;
            }
            oldBoost = boost;
        }
        return boost > 30.0 && tested > 3;
    }

    /**
     * Returns a lookahead entry.
     *
     * @param index the position in the lookahead
     * @return the entry
     */
    private Source get(int index) {
        var i = 0;
        for (var s : queue) {
            if (i++ == index) {
                return s;
            }
        }
        throw new IndexOutOfBoundsException(index);
    }

    /**
     * Codes the next picture, if one is due, and shows the pictures coded before it that come right after it.
     *
     * @param flushing whether no frame follows those given
     * @param output receives the units completed
     * @return whether a picture was coded
     * @throws MediaException.CapacityExceeded if the coded frame exceeds a size the format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    private boolean codeNext(boolean flushing, Consumer<Unit> output)
            throws MediaException.CapacityExceeded, InterruptedException {
        while (nextStep == steps.size()) {
            if (due && queue.size() >= lookahead) {
                planGroup(false);
            } else if (!arriving.isEmpty()) {
                admit(arriving.removeFirst());
            } else if (flushing && !queue.isEmpty()) {
                planGroup(true);
            } else {
                return false;
            }
        }
        codeStep(steps.get(nextStep++), output);
        while (nextStep < steps.size() && showsExisting(steps.get(nextStep))) {
            codeStep(steps.get(nextStep++), output);
        }
        if (nextStep == steps.size()) {
            for (var i = 0; i < groupFrames; i++) {
                queue.removeFirst();
            }
            steps = List.of();
            nextStep = 0;
            due = true;
        }
        return true;
    }

    private void admit(Arrival arrival) {
        if (arrival.source == null) {
            apply(arrival.settings);
            return;
        }
        rc.observe(arrival.source.stats.codedError);
        queue.add(arrival.source);
        due = true;
    }

    /**
     * {@return whether a step shows a picture coded before instead of coding one}
     */
    private boolean showsExisting(Step step) {
        return step.type == INTERNAL_OVERLAY || step.type == OVERLAY && showArf;
    }

    /**
     * Plans the next group of pictures from the frames at the head of the queue.
     *
     * @param flushing whether no frame follows those of the queue
     * @throws InterruptedException if the thread is interrupted
     */
    private void planGroup(boolean flushing) throws InterruptedException {
        var head = queue.peekFirst();
        if (head.seq != frame.sequenceHeader() || !head.sized(width, height)) {
            switchSize(head);
        }
        sizeEnd = queue.size();
        var index = 0;
        for (var s : queue) {
            if (s.seq != head.seq || !s.sized(width, height)) {
                sizeEnd = index;
                break;
            }
            index++;
        }
        var sinceKey = lastKeyDisplay < 0 ? 0 : head.display - lastKeyDisplay;
        var steps = new ArrayList<Step>();
        var start = 0;
        if (keyAt(0, sinceKey)) {
            steps.add(new Step(KEY, head.display, 0));
            start = 1;
            sinceKey = 0;
            kfBoost = keyBoost();
        }
        var available = sizeEnd - start;
        var n = Math.min(MAX_GF_INTERVAL, available);
        if (!flushing && sizeEnd == queue.size()) {
            n = Math.min(n, Math.max(1, available - FRAMES_AFTER_ARF));
        }
        nextKey = queue.size();
        for (var i = start + 1; i < queue.size(); i++) {
            if (keyAt(i, sinceKey + i)) {
                nextKey = i;
                // the group ends before the key frame, which heads a later group
                cutDisplay = head.display + i;
                break;
            }
        }
        n = Math.min(n, nextKey - start);
        rc.lastGroup(start + n == nextKey && (nextKey < queue.size() || flushing));
        var first = head.display + start;
        groupStart = start;
        if (n > 0) {
            var arf = n >= MIN_ARF_INTERVAL && lookahead >= MIN_ARF_INTERVAL;
            if (arf) {
                gfuBoost = arfBoost(start + n - 1, n - 1);
                steps.add(new Step(ARF, first + n - 1, 1));
                pyramid(steps, first, first + n - 1, 2);
                steps.add(new Step(OVERLAY, first + n - 1, LEAF_DEPTH));
            } else {
                gfuBoost = 100;
                for (var i = 0; i < n; i++) {
                    steps.add(new Step(LEAF, first + i, LEAF_DEPTH));
                }
            }
        }
        runTpl(steps, start + n);
        rc.importance(keyImportance, arfImportance);
        planRate(steps, start + n);
        this.steps = steps;
        nextStep = 0;
        groupFrames = start + n;
    }

    /**
     * Makes the lookahead's head the size of the frames coded next: a frame encoder of its size
     * takes over the references, which the next frames predict from with scaled motion
     * compensation, or, when the head's sequence header is new or a reference cannot be scaled to
     * its size, the head becomes a key frame.
     *
     * @param head the lookahead's head
     */
    private void switchSize(Source head) {
        var newSequence = head.seq != frame.sequenceHeader();
        FrameEncoder next;
        try {
            next = new FrameEncoder(head.width, head.height, format.superresDenominator(), head.seq, limits);
        } catch (MediaException.LimitExceeded exception) {
            throw new AssertionError("the constructor or resize checked this size against the same limits", exception);
        }
        if (newSequence) {
            next.timing(format.timing());
            Arrays.fill(slotDisplay, -1);
            Arrays.fill(slotPicture, null);
        } else {
            next.inherit(frame);
        }
        // closed once the picture that comes first in the new size is coded
        checkpoint.replaced = frame;
        frame = next;
        width = head.width;
        height = head.height;
        if (screenContent != Av1ScreenContent.NEVER) {
            integerMv = new IntegerMvDecision(width, height);
        }
        if (newSequence || lastKeyDisplay >= 0 && !next.referencesPredictable()) {
            sizeKeyDisplay = head.display;
        }
    }

    /**
     * Runs the temporal dependency model over a group's coded frames, the reference frames they
     * predict from and up to a group of the frames that follow it, and keeps the importance of the
     * group's key frame and alternate reference for their quantizers.
     *
     * @param steps the group's steps
     * @param frames the number of lookahead frames the group shows
     */
    private void runTpl(List<Step> steps, int frames) throws InterruptedException {
        keyImportance = 0;
        arfImportance = 0;
        if (!tpl) {
            return;
        }
        var display = Arrays.copyOf(slotDisplay, FrameEncoder.SLOTS);
        var level = Arrays.copyOf(slotLevel, FrameEncoder.SLOTS);
        var slotFrame = new int[FrameEncoder.SLOTS];
        var list = new ArrayList<TplModel.Frame>();
        for (var s = 0; s < FrameEncoder.SLOTS; s++) {
            slotFrame[s] = -1;
            if (display[s] < 0 || !sized(slotPicture[s])) {
                continue;
            }
            for (var t = 0; t < s; t++) {
                if (display[t] == display[s]) {
                    slotFrame[s] = slotFrame[t];
                }
            }
            if (slotFrame[s] < 0) {
                slotFrame[s] = list.size();
                list.add(new TplModel.Frame(slotPicture[s], new int[0], false));
            }
        }
        var refIdx = new int[7];
        var keyIndex = -1;
        var arfIndex = -1;
        var arfDisplay = -1;
        var byDisplay = new HashMap<Integer, Integer>();
        for (var step : steps) {
            if (step.type == OVERLAY || step.type == INTERNAL_OVERLAY) {
                continue;
            }
            var picture = sourceOf(step.display).picture;
            int[] refs;
            if (step.type == KEY) {
                refs = new int[0];
            } else {
                mapReferences(display, level, step.display, refIdx);
                refs = distinctFrames(refIdx, slotFrame);
            }
            var index = list.size();
            list.add(new TplModel.Frame(picture, refs, true));
            byDisplay.put(step.display, index);
            var frameLevel = step.type == KEY ? 0 : step.type == ARF ? 1 : step.type == INTERNAL_ARF ? step.depth
                    : LEAF_DEPTH;
            if (step.type == KEY) {
                keyIndex = index;
                Arrays.fill(display, step.display);
                Arrays.fill(level, 0);
                Arrays.fill(slotFrame, index);
            } else {
                var slot = refreshSlot(display, level, step.type == ARF, step.display);
                display[slot] = step.display;
                level[slot] = frameLevel;
                slotFrame[slot] = index;
                if (step.type == ARF) {
                    arfIndex = index;
                    arfDisplay = step.display;
                }
            }
        }
        if (arfIndex >= 0) {
            var previous = arfIndex;
            for (var i = frames; i < sizeEnd && i < frames + MAX_GF_INTERVAL; i++) {
                var s = get(i);
                if (s.forceKey) {
                    break;
                }
                var refs = previous == arfIndex ? new int[]{arfIndex} : new int[]{previous, arfIndex};
                list.add(new TplModel.Frame(s.picture, refs, true));
                previous = list.size() - 1;
            }
        }
        if (keyIndex < 0 && arfIndex < 0) {
            return;
        }
        var model = list.toArray(TplModel.Frame[]::new);
        var bands = threads > 0 ? Math.min(threads, ParallelBands.THREADS) : ParallelBands.THREADS;
        TplModel.run(model, width, height, bands);
        if (keyIndex >= 0) {
            keyImportance = model[keyIndex].importance;
        }
        if (arfIndex >= 0) {
            arfImportance = model[arfIndex].importance;
        }
    }

    /**
     * Returns whether a picture has the size of the frames being coded.
     *
     * @param picture the picture, or {@code null}
     * @return {@code true} for a picture of that size
     */
    private boolean sized(Picture picture) {
        return picture != null && picture.width() == width && picture.height() == height;
    }

    /**
     * Returns the model positions of the distinct frames a frame's references point to.
     *
     * @param refIdx the slot of each reference
     * @param slotFrame the model position of each slot's frame
     * @return the positions, duplicates removed
     */
    private static int[] distinctFrames(int[] refIdx, int[] slotFrame) {
        var out = new int[7];
        var n = 0;
        for (var slot : refIdx) {
            var frame = slotFrame[slot];
            if (frame < 0) {
                continue;
            }
            var dup = false;
            for (var i = 0; i < n; i++) {
                if (out[i] == frame) {
                    dup = true;
                    break;
                }
            }
            if (!dup) {
                out[n++] = frame;
            }
        }
        return Arrays.copyOf(out, n);
    }

    /**
     * Appends the coding steps of the frames of a display range below an alternate reference
     * ({@code set_multi_layer_params}).
     *
     * @param steps the group's coding steps, appended to
     * @param start the first display index
     * @param end the display index after the last
     * @param depth the pyramid depth of an internal alternate reference of the range
     */
    private static void pyramid(List<Step> steps, int start, int end, int depth) {
        if (depth > MAX_PYRAMID_DEPTH || end - start < 3) {
            for (var d = start; d < end; d++) {
                steps.add(new Step(LEAF, d, LEAF_DEPTH));
            }
            return;
        }
        var m = (start + end - 1) / 2;
        steps.add(new Step(INTERNAL_ARF, m, depth));
        pyramid(steps, start, m, depth + 1);
        steps.add(new Step(INTERNAL_OVERLAY, m, depth));
        pyramid(steps, m + 1, end, depth + 1);
    }

    /**
     * Chooses the group's leaf quantizer.
     *
     * @param steps the group's steps
     * @param frames the number of lookahead frames the group shows
     */
    private void planRate(List<Step> steps, int frames) {
        var count = 0;
        for (var step : steps) {
            if (step.type != INTERNAL_OVERLAY && step.type != OVERLAY) {
                count++;
            }
        }
        var types = new FrameUpdateType[count];
        var depths = new int[count];
        var i = 0;
        for (var step : steps) {
            if (step.type != INTERNAL_OVERLAY && step.type != OVERLAY) {
                types[i] = step.type;
                depths[i++] = step.depth;
            }
        }
        var err = 0.0;
        for (var k = 0; k < frames; k++) {
            err += get(k).stats.codedError;
        }
        rc.planGroup(types, depths, frames, err / Math.max(1, frames), gfuBoost, kfBoost, blocks(),
                (long) width * height, lastStreamFrame(), queue.peekFirst().display);
    }

    /**
     * The first-pass values of the frames of the stream, {@link FirstPassAnalyzer#VALUES} per frame,
     * or {@code null} in a single pass.
     */
    private double[] firstPass;

    /**
     * The number of frames {@link #firstPass} measures.
     */
    private int firstPassFrames;

    /**
     * Makes the encode the second pass over first-pass measurements of the stream: the statistics
     * of the measured frames are taken from them, key frames are placed and boosts computed with
     * the frames beyond the lookahead, and a variable bitrate is spent over the whole stream. Call
     * it before the first picture.
     *
     * @param values the measurements of every frame in display order, {@link FirstPassAnalyzer#VALUES}
     * per frame
     * @param frames the number of measured frames
     * @param totalBits the bits the measured frames may take
     */
    public void twoPass(double[] values, int frames, long totalBits) {
        this.firstPass = values;
        this.firstPassFrames = frames;
        var errors = new double[frames];
        for (var i = 0; i < frames; i++) {
            errors[i] = values[i * FirstPassAnalyzer.VALUES + 1];
        }
        rc.twoPass(errors, totalBits);
    }

    /**
     * Returns whether the statistics of a lookahead position are known: it is in the lookahead,
     * or measured by the first pass.
     *
     * @param index the position, from the head of the lookahead
     * @return {@code true} when known
     */
    private boolean available(int index) {
        return index < queue.size() || queue.peekFirst().display + index < firstPassFrames;
    }

    /**
     * Returns the statistics of a lookahead position, from the lookahead or the first pass.
     *
     * @param index the position, {@link #available} for it
     * @return the statistics
     */
    private FirstPass.Stats stats(int index) {
        if (index < queue.size()) {
            return get(index).stats;
        }
        return FirstPassAnalyzer.read(firstPass, (queue.peekFirst().display + index) * FirstPassAnalyzer.VALUES);
    }

    /**
     * Returns whether the lookahead's head is the only frame left of a drained stream.
     *
     * @return {@code true} when one frame is left
     */
    private boolean lastStreamFrame() {
        return queue.size() == 1;
    }

    /**
     * Returns the number of 16x16 blocks of a picture.
     *
     * @return the count
     */
    private long blocks() {
        return (long) ((width + 15) >> 4) * ((height + 15) >> 4);
    }

    /**
     * Returns the boost of an alternate reference: how much the frames around it predict from it
     * ({@code av1_calc_arf_boost}).
     *
     * @param offset the alternate reference's position in the lookahead
     * @param backward the number of frames before it in its group
     * @return the boost
     */
    private int arfBoost(int offset, int backward) {
        var leafQ = RateControl.qindexToQ(rc.leafQindex());
        var correction = Math.min(0.5 + leafQ * 0.015, 1.5);
        var boost = 100.0;
        var decay = 1.0;
        for (var i = 0; i < MAX_GF_INTERVAL && available(offset + i); i++) {
            var s = stats(offset + i);
            decay = Math.max(decay * decayRate(s), 0.01);
            boost += decay * frameBoost(s, correction);
        }
        decay = 1.0;
        for (var i = 1; i <= backward && offset - i >= 0; i++) {
            var s = get(offset - i).stats;
            decay = Math.max(decay * decayRate(s), 0.01);
            boost += decay * frameBoost(s, correction);
        }
        return (int) boost;
    }

    /**
     * Returns the boost one frame contributes to an alternate reference ({@code calc_frame_boost}).
     *
     * @param s the frame's statistics
     * @param correction the quantizer correction
     * @return the boost
     */
    private double frameBoost(FirstPass.Stats s, double correction) {
        var baseline = (long) width * height <= 640L * 360 ? 500.0 : 1000.0;
        var boost = Math.max(baseline, s.intraError) / Math.max(s.codedError, 1e-6) * 12.5 * correction;
        if (s.mvInOutCount * s.pcntMotion > 0) {
            boost += boost * (s.mvInOutCount * s.pcntMotion * 2.0);
        } else {
            boost += boost * (s.mvInOutCount * s.pcntMotion / 2.0);
        }
        return Math.min(boost, 90.0 * correction);
    }

    /**
     * Returns how much the prediction quality decays over one frame ({@code get_prediction_decay_rate}).
     *
     * @param s the frame's statistics
     * @return the decay, 0 to 1
     */
    private static double decayRate(FirstPass.Stats s) {
        var srDecay = srDecayRate(s);
        var zeroMotion = Math.clamp(0.5 * (s.pcntInter - s.pcntMotion), 0.0, 1.0);
        return Math.max(zeroMotion, srDecay + (1.0 - srDecay) * zeroMotion);
    }

    /**
     * Returns the decay of the second reference's prediction ({@code get_sr_decay_rate}).
     *
     * @param s the frame's statistics
     * @return the decay
     */
    private static double srDecayRate(FirstPass.Stats s) {
        var srDiff = s.srCodedError - s.codedError;
        var modifiedInter = s.pcntInter;
        if (s.codedError > 0.01 && s.intraError / Math.max(s.codedError, 1e-6) < 5.0) {
            modifiedInter = s.pcntInter - s.pcntNeutral;
        }
        var modifiedIntra = 100 * (1.0 - modifiedInter);
        var decay = 1.0;
        if (srDiff > 0.01) {
            decay = 1.0 - srDiff * 0.25 / s.intraError - 0.005 * modifiedIntra;
        }
        return Math.max(decay, 0.75);
    }

    /**
     * Returns the boost of the key frame at the head of the lookahead ({@code get_kf_boost_score}).
     *
     * @return the boost
     */
    private int keyBoost() {
        var leafQ = RateControl.qindexToQ(rc.leafQindex());
        var correction = Math.min(0.5 + leafQ * 0.015, 2.0);
        var baseline = (long) width * height <= 640L * 360 ? 500.0 : 1000.0;
        var rawErr = get(0).stats.intraError;
        var sr = 0.0;
        var zeroMotion = 1.0;
        var boost = 0.0;
        var frames = 0;
        for (var i = 1; available(i); i++) {
            var s = stats(i);
            if (s.pcntInter < 0.05 && i > 1) {
                break;
            }
            zeroMotion = i > 1 ? Math.min(zeroMotion, Math.min(srDecayRate(s), s.pcntInter - s.pcntMotion))
                    : s.pcntInter - s.pcntMotion;
            if (sr < rawErr * 1.5 && i <= MAX_GF_INTERVAL * 2) {
                if (i < 2) {
                    sr = 0;
                }
                var frameBoost = Math.max(baseline, s.intraError) / Math.max(s.codedError + sr, 1e-6);
                sr = Math.max(0.0, sr + s.srCodedError - s.codedError);
                frameBoost = (frameBoost + 40.0) * correction;
                boost += Math.min(frameBoost, 128.0 * correction) * (0.75 + zeroMotion / 2.0);
            }
            frames++;
        }
        var projected = frames > 0 ? boost * Math.sqrt(Math.max(1.0, 150.0 / frames)) : 600;
        return (int) Math.max(600, projected);
    }

    /**
     * Codes one step: a hidden or shown frame, or the header that shows a hidden one, and outputs
     * the temporal unit a shown frame completes.
     *
     * @param step the coding step
     * @param output the receiver of the coded temporal units
     * @throws MediaException.CapacityExceeded if the coded frame exceeds a size the format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    private void codeStep(Step step, Consumer<Unit> output)
            throws MediaException.CapacityExceeded, InterruptedException {
        var source = sourceOf(step.display);
        var startUnit = unit.size() == 0;
        var codedOverlay = step.type == OVERLAY && !showArf;
        if (showsExisting(step)) {
            var slot = slotOf(step.display);
            unit.writeBytes(frame.showExisting(slot, startUnit, source.pts));
            emit(source, false, slotQindex[slot], output);
            return;
        }
        var key = step.type == KEY;
        var p = params;
        p.pts = source.pts;
        // TODO: search every inter mode and interpolation filter by the coded residual's real cost
        // (libaom's rdopt.c; only the few best single-reference modes and the motion mode are measured
        // now), add AB and four-way partitions, wedge and difference compound masks, inter-intra,
        // OBMC and global motion parameters, and refine the vector of a local warp.
        // TODO: per-superblock quantizer offsets from the dependency model (deltaq-mode) and loop
        // restoration searches on inter frames.
        rc.replan();
        var q = rc.qindex(step.type, step.depth, rc.leafQindex(), gfuBoost, kfBoost, (long) width * height,
                lastStreamFrame());
        p.key = key;
        p.errorResilient = false;
        p.orderHint = step.display;
        p.qindex = q;
        p.speed = 7;
        p.goodSpeed = speed;
        p.threads = threads;
        p.tileColsLog2 = tileColsLog2;
        p.tileRowsLog2 = tileRowsLog2;
        p.txSwitchable = true;
        p.allowHighPrecisionMv = !key && q < 128;
        p.interpFilter = key ? 0 : FrameHeader.FILTER_SWITCHABLE;
        p.goldenUpdate = step.type == ARF;
        p.temporalId = 0;
        p.temporalLayers = 1;
        p.segmentation = false;
        Arrays.fill(p.segDeltaQ, 0);
        p.showFrame = step.type == KEY || step.type == LEAF || codedOverlay;
        p.temporalDelimiter = startUnit;
        p.referenceSelect = false;
        p.warpedMotion = !key;
        p.refFrameMvs = !key;
        p.loopFilterSearch = !key;
        p.cdefSearch = key ? 0 : speed <= 3 ? 4 : speed <= 5 ? 3 : 2;
        p.grain = source.grain;
        p.screenContent = !key && screenFrames;
        p.integerMv = false;
        if (p.screenContent) {
            integerMv.advance(source.picture);
            p.integerMv = integerMv.decide();
        }
        var boostIndex = Math.min(15, gfuBoost / 100);
        var rdScale = key ? 128 : LAYER_RD_FACTOR[Math.min(step.depth, LEAF_DEPTH)];
        if (!key) {
            rdScale += (rdScale * BOOST_RD_FACTOR[boostIndex]) >> 7;
        }
        p.rdmultScale = rdScale * LAMBDA_PERCENT / 100;
        Av1RtEncoder.filterModel(p, key, q, frame.bitDepth);
        if (p.loopFilterSearch && p.lfLevelY[0] == 0) {
            p.lfLevelY[0] = 1;
            p.lfLevelY[1] = 1;
            p.lfLevelU = 1;
            p.lfLevelV = 1;
        }
        var level = switch (step.type) {
            case KEY -> 0;
            case ARF -> 1;
            case INTERNAL_ARF -> step.depth;
            case LEAF, OVERLAY, INTERNAL_OVERLAY -> LEAF_DEPTH;
        };
        Picture previous = null;
        if (key) {
            p.refreshFlags = 0xFF;
            p.refSearch = 0;
            p.primaryRefFrame = 0;
            Arrays.fill(p.refIdx, 0);
        } else {
            mapReferences(slotDisplay, slotLevel, step.display, p.refIdx);
            p.refSearch = searchMask(p.refIdx);
            p.primaryRefFrame = primaryRef(p.refIdx, level);
            p.refreshFlags = codedOverlay ? 0 : 1 << refreshSlot(slotDisplay, slotLevel, step.type == ARF, step.display);
            previous = sized(slotPicture[p.refIdx[0]]) ? slotPicture[p.refIdx[0]] : null;
            p.referenceSelect = bidirectional(p.refIdx, step.display);
            p.skipMode = p.referenceSelect;
        }
        if (key || step.type == ARF || (step.type == INTERNAL_ARF && step.depth == 2)) {
            filter(step, q);
        }
        var picture = filtered != null ? filtered : source.picture;
        filtered = null;
        byte[] data;
        if (key) {
            data = codeKey(picture, step.display, q, startUnit, source.grain, source.pts);
            if (screenFrames) {
                integerMv.advance(source.picture);
            }
        } else {
            frame.load(picture, previous);
            data = frame.encode(p);
        }
        unit.writeBytes(data);
        rc.update(step.type, q, (long) data.length * 8, blocks());
        for (var s = 0; s < FrameEncoder.SLOTS; s++) {
            if ((p.refreshFlags & (1 << s)) != 0) {
                slotDisplay[s] = step.display;
                slotLevel[s] = level;
                slotCoded[s] = coded;
                slotPicture[s] = picture;
                slotQindex[s] = q;
            }
        }
        coded++;
        source.qindex = q;
        if (key) {
            lastKeyDisplay = step.display;
        }
        if (p.showFrame) {
            emit(source, key, q, output);
        }
    }

    /**
     * Codes a key frame with the still picture search and makes it the content of every reference
     * slot.
     *
     * @param picture the picture to code
     * @param display the display index
     * @param q the quantizer index
     * @param startUnit whether the frame starts a temporal unit
     * @param grain the film grain of the frame, or {@code null} for none
     * @param pts the timestamp of the frame, in time base units
     * @return the temporal delimiter when starting a unit, the sequence header OBU and the frame
     * OBU
     * @throws MediaException.CapacityExceeded if the coded frame exceeds a size the format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    private byte[] codeKey(Picture picture, int display, int q, boolean startUnit, FilmGrainData grain, long pts)
            throws MediaException.CapacityExceeded, InterruptedException {
        var settings = StillSettings.of(q, keyStillSpeed()).tiles(tileColsLog2, tileRowsLog2).threads(threads).forGoodKey()
                .screenContent(screenContent == Av1ScreenContent.ALWAYS);
        StillFrameEncoder encoder;
        try {
            encoder = new StillFrameEncoder(width, height, frame.sequenceHeader(), settings, limits);
        } catch (MediaException.LimitExceeded exception) {
            throw new AssertionError("the constructor or resize checked this size, and its intra block copy index"
                    + " when the stream may use it, against the same limits", exception);
        }
        try (var still = encoder) {
            var seq = frame.sequenceHeader();
            if (seq.filmGrainPresent) {
                var seed = frame.grainSeed(grain);
                if (grain != null) {
                    var signaled = new FilmGrainData();
                    signaled.copyFrom(grain);
                    signaled.seed = seed;
                    still.filmGrain(signaled);
                }
                frame.advanceGrainSeed(seed);
            }
            var timing = frame.timing();
            if (timing != null) {
                still.timing(timing, pts, (startUnit ? 2 : 0) + ObuWriter.obuSize(frame.sequenceHeaderObu().length));
            }
            byte[] obu;
            if (picture instanceof YuvPicture yuv) {
                obu = still.encodeKeyFrame(new byte[][]{yuv.y(), yuv.u(), yuv.v()},
                        new int[]{yuv.yStride(), yuv.uvStride(), yuv.uvStride()}, display);
            } else {
                var yuv = (Yuv16Picture) picture;
                obu = still.encodeKeyFrame(new short[][]{yuv.y(), yuv.u(), yuv.v()},
                        new int[]{yuv.yStride(), yuv.uvStride(), yuv.uvStride()}, display);
            }
            frame.installKeyFrame(still.reconstruction(), still.header());
            if (timing != null) {
                timing.advance(still.header(), pts);
            }
            screenFrames = still.header().allowScreenContentTools;
            var seqObu = frame.sequenceHeaderObu();
            var out = new ByteArrayOutputStream(obu.length + seqObu.length + 8);
            if (startUnit) {
                ObuWriter.writeTemporalDelimiter(out);
            }
            ObuWriter.writeObu(out, Obu.OBU_SEQ_HDR, seqObu, 0, seqObu.length);
            out.writeBytes(obu);
            return out.toByteArray();
        }
    }

    /**
     * Returns the still picture speed key frames are searched at: one level slower than the
     * good-quality level from level 4 down, the default still speed 6 above it.
     *
     * @return the still speed
     */
    private int keyStillSpeed() {
        return speed <= 4 ? speed + 1 : 6;
    }

    /**
     * Filters the source of a key frame or alternate reference with its neighbors in the
     * lookahead, leaving the result in {@link #filtered}, and decides whether the group's
     * alternate reference is shown as filtered ({@code tf_setup_filtering_buffer},
     * {@code av1_check_show_filtered_frame}).
     *
     * <p>A key frame averages up to the following pictures before the next key frame; an
     * alternate reference up to as many on each side, within its group and before the next key
     * frame, their number limited by its boost; a key frame without measurable noise is not
     * filtered. The base number of pictures grows by six for a key frame and, for an alternate
     * reference, by an amount that falls with the frame's noise and, from level 5, is four, two
     * or none. The first internal alternate reference of a group, the one in the middle, averages
     * at most three pictures and is coded from the filtered picture only when that stays close to
     * its source; the other internal alternate references are coded from their sources.
     *
     * @param step the step of the frame
     * @param q the frame's quantizer index
     */
    private void filter(Step step, int q) throws InterruptedException {
        if (step.type != INTERNAL_ARF) {
            showArf = true;
        }
        var index = 0;
        for (var s : queue) {
            if (s.display == step.display) {
                break;
            }
            index++;
        }
        var key = step.type == KEY;
        var center = sourceOf(step.display).picture;
        var noise = TemporalFilter.noiseLevel(center, 0);
        if (key && noise <= 0) {
            return;
        }
        var adjust = 6;
        if (!key) {
            adjust = speed >= 5 ? (noise < 0.5 ? 4 : noise < 1.0 ? 2 : 0) : (noise < 0.5 ? 6 : noise < 1.0 ? 4 : 2);
        }
        var frames = Math.min(FILTER_FRAMES + adjust, queue.size());
        var maxAfter = Math.max(0, Math.min(nextKey, sizeEnd) - index - 1);
        var maxBefore = key ? 0 : index - groupStart;
        int before;
        int after;
        if (key) {
            before = 0;
            after = Math.min(frames - 1, maxAfter);
        } else {
            frames = Math.min(frames, gfuBoost / 150);
            frames += (frames & 1) == 0 ? 1 : 0;
            if (step.type == INTERNAL_ARF) {
                frames = Math.min(frames, 3);
            }
            if (Math.min(maxAfter, maxBefore) >= frames / 2) {
                before = frames / 2;
                after = frames / 2;
            } else if (maxAfter < frames / 2) {
                after = maxAfter;
                before = Math.min(frames - 1 - after, maxBefore);
            } else {
                before = maxBefore;
                after = Math.min(frames - 1 - before, maxAfter);
            }
        }
        if (before + after == 0) {
            return;
        }
        var pictures = new ArrayList<Picture>(before + after + 1);
        for (var i = index - before; i <= index + after; i++) {
            pictures.add(get(i).picture);
        }
        var bands = threads > 0 ? Math.min(threads, ParallelBands.THREADS) : ParallelBands.THREADS;
        var result = TemporalFilter.filter(pictures, before, rc.leafQindex(), FILTER_STRENGTH, key, bands);
        filtered = result.picture();
        if (step.type == INTERNAL_ARF) {
            if (!TemporalFilter.showFiltered(result, q)) {
                filtered = null;
            }
        } else if (!key) {
            showArf = TemporalFilter.showFiltered(result, q);
        }
    }

    /**
     * Outputs the assembled temporal unit of a shown frame.
     *
     * @param source the shown frame
     * @param key whether it is a key frame
     * @param qindex its quantizer index
     * @param output the receiver
     */
    private void emit(Source source, boolean key, int qindex, Consumer<Unit> output) {
        var data = unit.toByteArray();
        unit.reset();
        lastQindex = qindex;
        lastKey = key;
        output.accept(new Unit(data, source.pts, source.duration, key, qindex));
    }

    /**
     * Returns the lookahead entry of a display index.
     *
     * @param display the display index
     * @return the entry
     */
    private Source sourceOf(int display) {
        for (var s : queue) {
            if (s.display == display) {
                return s;
            }
        }
        throw new IllegalStateException("frame " + display + " left the lookahead");
    }

    /**
     * Returns the reference slot holding a display index.
     *
     * @param display the display index
     * @return the slot
     */
    private int slotOf(int display) {
        for (var s = 0; s < FrameEncoder.SLOTS; s++) {
            if (slotDisplay[s] == display) {
                return s;
            }
        }
        throw new IllegalStateException("frame " + display + " is not held by a reference slot");
    }

    /**
     * Maps the seven references of a frame to reference slots by display order
     * ({@code av1_get_ref_frames}).
     *
     * @param slotDisplay the display index of each slot's frame, -1 when empty
     * @param slotLevel the pyramid level of each slot's frame
     * @param cur the frame's display index
     * @param refIdx receives the slot of each reference, {@code LAST} first
     */
    private static void mapReferences(int[] slotDisplay, int[] slotLevel, int cur, int[] refIdx) {
        Arrays.fill(refIdx, -1);
        var slots = new int[FrameEncoder.SLOTS];
        var disp = new int[FrameEncoder.SLOTS];
        var lvl = new int[FrameEncoder.SLOTS];
        var used = new boolean[FrameEncoder.SLOTS];
        var n = 0;
        var minLevel = Integer.MAX_VALUE;
        for (var s = 0; s < FrameEncoder.SLOTS; s++) {
            var d = slotDisplay[s];
            if (d < 0) {
                continue;
            }
            var dup = false;
            for (var i = 0; i < n; i++) {
                if (disp[i] == d) {
                    dup = true;
                    break;
                }
            }
            if (dup) {
                continue;
            }
            slots[n] = s;
            disp[n] = d;
            lvl[n] = slotLevel[s];
            minLevel = Math.min(minLevel, slotLevel[s]);
            n++;
        }
        for (var i = 1; i < n; i++) {
            for (var j = i; j > 0 && disp[j - 1] > disp[j]; j--) {
                swap(slots, j);
                swap(disp, j);
                swap(lvl, j);
            }
        }
        var minCount = 0;
        var closestPast = -1;
        var golden = -1;
        var altref = -1;
        for (var i = n - 1; i >= 0; i--) {
            if (lvl[i] == minLevel) {
                minCount++;
                if (disp[i] < cur && golden == -1) {
                    golden = i;
                } else if (disp[i] > cur && altref == -1) {
                    altref = i;
                }
            } else if (disp[i] == cur) {
                refIdx[4] = slots[i];
                used[i] = true;
            }
            if (disp[i] < cur && closestPast < 0) {
                closestPast = i;
            }
        }
        if (golden > -1) {
            refIdx[3] = slots[golden];
            used[golden] = true;
        }
        if (altref > -1) {
            refIdx[6] = slots[altref];
            used[altref] = true;
        }
        if (n > 7) {
            var maxDist = 0;
            var unmapped = -1;
            for (var i = 0; i < n; i++) {
                if (used[i]) {
                    continue;
                }
                if (lvl[i] != minLevel || minCount >= 5) {
                    var dist = Math.abs(cur - disp[i]);
                    if (dist > maxDist) {
                        maxDist = dist;
                        unmapped = i;
                    }
                }
            }
            if (unmapped >= 0) {
                used[unmapped] = true;
            }
        }
        for (var ref = 0; ref < 3; ref++) {
            if (refIdx[ref] != -1) {
                continue;
            }
            var best = -1;
            for (var i = n - 1; i >= 0; i--) {
                if (!used[i] && disp[i] < cur && (best < 0 || disp[i] > disp[best])) {
                    best = i;
                }
            }
            if (best < 0) {
                break;
            }
            refIdx[ref] = slots[best];
            used[best] = true;
        }
        for (var ref = 4; ref < 7; ref++) {
            if (refIdx[ref] != -1) {
                continue;
            }
            var best = -1;
            for (var i = n - 1; i >= 0; i--) {
                if (!used[i] && disp[i] > cur && (best < 0 || disp[i] < disp[best])) {
                    best = i;
                }
            }
            if (best < 0) {
                break;
            }
            refIdx[ref] = slots[best];
            used[best] = true;
        }
        var idx = closestPast;
        for (var ref = 0; ref < 7; ref++) {
            if (refIdx[ref] != -1) {
                continue;
            }
            while (idx >= 0 && used[idx]) {
                idx--;
            }
            if (idx < 0) {
                break;
            }
            refIdx[ref] = slots[idx];
            used[idx] = true;
        }
        idx = n - 1;
        for (var ref = 6; ref >= 0; ref--) {
            if (refIdx[ref] != -1) {
                continue;
            }
            while (idx > closestPast && used[idx]) {
                idx--;
            }
            if (idx <= closestPast || idx < 0) {
                break;
            }
            refIdx[ref] = slots[idx];
            used[idx] = true;
        }
        var fallback = refIdx[0] != -1 ? refIdx[0] : slots[0];
        for (var ref = 0; ref < 7; ref++) {
            if (refIdx[ref] == -1) {
                refIdx[ref] = fallback;
            }
        }
    }

    /**
     * Returns whether a frame has both a past and a future reference, so its blocks may average
     * the two.
     *
     * @param refIdx the slot of each reference
     * @param cur the frame's display index
     * @return {@code true} when bidirectional compound prediction is possible
     */
    private boolean bidirectional(int[] refIdx, int cur) {
        var past = false;
        var future = false;
        for (var slot : refIdx) {
            past |= slotDisplay[slot] < cur;
            future |= slotDisplay[slot] > cur;
        }
        return past && future;
    }

    /**
     * Swaps two adjacent entries of an array.
     *
     * @param a the array
     * @param j the index of the second entry
     */
    private static void swap(int[] a, int j) {
        var t = a[j];
        a[j] = a[j - 1];
        a[j - 1] = t;
    }

    /**
     * Returns the references the mode decision may predict from: one per distinct slot, the first
     * that maps it.
     *
     * @param refIdx the slot of each reference
     * @return the mask, one bit per reference
     */
    private static int searchMask(int[] refIdx) {
        var mask = 0;
        for (var ref = 0; ref < 7; ref++) {
            var dup = false;
            for (var r = 0; r < ref; r++) {
                if (refIdx[r] == refIdx[ref]) {
                    dup = true;
                    break;
                }
            }
            if (!dup) {
                mask |= 1 << ref;
            }
        }
        return mask;
    }

    /**
     * Returns the reference whose adapted CDFs a frame starts from: the most recently coded
     * reference frame of the same pyramid level, else {@code LAST} ({@code choose_primary_ref_frame}).
     *
     * @param refIdx the slot of each reference
     * @param level the frame's pyramid level
     * @return the reference index
     */
    private int primaryRef(int[] refIdx, int level) {
        var best = 0;
        var bestCoded = -1L;
        for (var ref = 0; ref < 7; ref++) {
            var slot = refIdx[ref];
            if (slotLevel[slot] == level && slotCoded[slot] > bestCoded) {
                bestCoded = slotCoded[slot];
                best = ref;
            }
        }
        return best;
    }

    /**
     * Returns the reference slot a coded frame replaces: an empty slot or one repeating the frame
     * of a lower slot (as after a key frame), else the oldest past frame beyond the three nearest
     * that is not a first-level alternate reference, unless more than two of those are held and
     * the frame is one ({@code init_ref_map_pair}, {@code get_refresh_idx}).
     *
     * @param slotDisplay the display index of each slot's frame, -1 when empty
     * @param slotLevel the pyramid level of each slot's frame
     * @param arf the frame is a group's alternate reference
     * @param cur the frame's display index
     * @return the slot
     */
    private static int refreshSlot(int[] slotDisplay, int[] slotLevel, boolean arf, int cur) {
        for (var s = 0; s < FrameEncoder.SLOTS; s++) {
            if (slotDisplay[s] < 0) {
                return s;
            }
            for (var t = 0; t < s; t++) {
                if (slotDisplay[t] == slotDisplay[s]) {
                    return s;
                }
            }
        }
        var arfCount = 0;
        var oldestArfOrder = Integer.MAX_VALUE;
        var oldestArf = -1;
        var oldestOrder = Integer.MAX_VALUE;
        var oldest = -1;
        for (var s = 0; s < FrameEncoder.SLOTS; s++) {
            var order = slotDisplay[s];
            if (order > cur - 3) {
                continue;
            }
            if (slotLevel[s] == 1) {
                if (order < oldestArfOrder) {
                    oldestArfOrder = order;
                    oldestArf = s;
                }
                arfCount++;
                continue;
            }
            if (order < oldestOrder) {
                oldestOrder = order;
                oldest = s;
            }
        }
        if (arf && arfCount > 2) {
            return oldestArf;
        }
        if (oldest >= 0) {
            return oldest;
        }
        if (oldestArf >= 0) {
            return oldestArf;
        }
        throw new IllegalStateException("no reference slot to refresh at frame " + cur);
    }

    @Override
    public void close() {
        frame.close();
    }

    /**
     * Records the whole state of the loop between two calls, for a writer that takes a finish and the calls after it
     * back: the fields a call saves, what a coded picture changes once complete (the slots' levels, the counters, the
     * unit being assembled, the fields of the pictures held) and the frame encoder's whole state. A frame encoder that
     * a finish puts in place for another picture size is closed when the record is restored.
     *
     * @return the checkpoint, whose restore may run more than once
     */
    public EncoderCheckpoints.Checkpoint checkpoint() {
        var fields = new Checkpoint();
        fields.saveFields();
        var coder = frame;
        var coderState = coder.hold();
        var seq = latestSeq;
        var levels = slotLevel.clone();
        var codedAt = slotCoded.clone();
        var qindices = slotQindex.clone();
        var codedCount = coded;
        var keyDisplay = lastKeyDisplay;
        var quantizer = lastQindex;
        var key = lastKey;
        var temporalModel = tpl;
        var passValues = firstPass;
        var passFrames = firstPassFrames;
        var assembled = unit.toByteArray();
        var sources = new ArrayList<SourceState>();
        for (var source : queue) {
            sources.add(new SourceState(source));
        }
        for (var arrival : arriving) {
            if (arrival.source != null) {
                sources.add(new SourceState(arrival.source));
            }
        }
        for (var source : recent) {
            sources.add(new SourceState(source));
        }
        return new EncoderCheckpoints.Checkpoint() {
            @Override
            public void restore() {
                if (frame != coder) {
                    frame.close();
                }
                fields.restoreFields();
                coderState.restore();
                latestSeq = seq;
                System.arraycopy(levels, 0, slotLevel, 0, levels.length);
                System.arraycopy(codedAt, 0, slotCoded, 0, codedAt.length);
                System.arraycopy(qindices, 0, slotQindex, 0, qindices.length);
                coded = codedCount;
                lastKeyDisplay = keyDisplay;
                lastQindex = quantizer;
                lastKey = key;
                tpl = temporalModel;
                firstPass = passValues;
                firstPassFrames = passFrames;
                unit.reset();
                unit.writeBytes(assembled);
                for (var source : sources) {
                    source.restore();
                }
            }

            @Override
            public void release() {
                coderState.release();
            }
        };
    }

    /**
     * The fields of a picture held that coding changes.
     */
    private static final class SourceState {
        private final Source source;

        private final SequenceHeader seq;

        private final short[] luma;

        private final FirstPass.Stats stats;

        private final int qindex;

        private final FilmGrainData grain;

        private SourceState(Source source) {
            this.source = source;
            this.seq = source.seq;
            this.luma = source.luma;
            this.stats = source.stats;
            this.qindex = source.qindex;
            this.grain = source.grain;
        }

        private void restore() {
            source.seq = seq;
            source.luma = luma;
            source.stats = stats;
            source.qindex = qindex;
            source.grain = grain;
        }
    }

    /**
     * The state of the encoder before a part of a call that codes one picture. What the picture changes once it is
     * complete is not here, since nothing stops the part after that.
     */
    private final class Checkpoint {
        private int speed;

        private int keyInterval;

        private int lookahead;

        private int tileColsLog2;

        private int tileRowsLog2;

        private int threads;

        private int width;

        private int height;

        private FrameEncoder frame;

        private int sizeKeyDisplay;

        private boolean screenFrames;

        private int nextDisplay;

        private int cutDisplay;

        private int gfuBoost;

        private int kfBoost;

        private boolean showArf;

        private int groupStart;

        private int nextKey;

        private int sizeEnd;

        private double keyImportance;

        private double arfImportance;

        private List<Step> steps;

        private int nextStep;

        private int groupFrames;

        private boolean due;

        private final SavedElements<Source> queue = new SavedElements<>();

        private final SavedElements<Arrival> arriving = new SavedElements<>();

        private final SavedElements<Source> recent = new SavedElements<>();

        /**
         * The luma planes of {@link #recent}, which a frame that leaves it gives up.
         */
        private final ArrayList<short[]> lumas = new ArrayList<>();

        private final int[] slotDisplay = new int[FrameEncoder.SLOTS];

        private final Picture[] slotPicture = new Picture[FrameEncoder.SLOTS];

        private final GoodRateControl rc = new GoodRateControl();

        private IntegerMvDecision integerMv;

        /**
         * The state of {@link #integerMv}, when there is one.
         */
        private IntegerMvDecision integerMvState;

        /**
         * The frame encoder the part replaced by one of another picture size, or {@code null}.
         */
        private FrameEncoder replaced;

        private void save() {
            saveFields();
            replaced = null;
            frame.save(false);
            frame.saveSamples();
        }

        /**
         * Keeps the fields of the loop, without the frame encoder's state.
         */
        private void saveFields() {
            speed = Av1GoodEncoder.this.speed;
            keyInterval = Av1GoodEncoder.this.keyInterval;
            lookahead = Av1GoodEncoder.this.lookahead;
            tileColsLog2 = Av1GoodEncoder.this.tileColsLog2;
            tileRowsLog2 = Av1GoodEncoder.this.tileRowsLog2;
            threads = Av1GoodEncoder.this.threads;
            width = Av1GoodEncoder.this.width;
            height = Av1GoodEncoder.this.height;
            frame = Av1GoodEncoder.this.frame;
            sizeKeyDisplay = Av1GoodEncoder.this.sizeKeyDisplay;
            screenFrames = Av1GoodEncoder.this.screenFrames;
            nextDisplay = Av1GoodEncoder.this.nextDisplay;
            cutDisplay = Av1GoodEncoder.this.cutDisplay;
            gfuBoost = Av1GoodEncoder.this.gfuBoost;
            kfBoost = Av1GoodEncoder.this.kfBoost;
            showArf = Av1GoodEncoder.this.showArf;
            groupStart = Av1GoodEncoder.this.groupStart;
            nextKey = Av1GoodEncoder.this.nextKey;
            sizeEnd = Av1GoodEncoder.this.sizeEnd;
            keyImportance = Av1GoodEncoder.this.keyImportance;
            arfImportance = Av1GoodEncoder.this.arfImportance;
            steps = Av1GoodEncoder.this.steps;
            nextStep = Av1GoodEncoder.this.nextStep;
            groupFrames = Av1GoodEncoder.this.groupFrames;
            due = Av1GoodEncoder.this.due;
            queue.save(Av1GoodEncoder.this.queue);
            arriving.save(Av1GoodEncoder.this.arriving);
            recent.save(Av1GoodEncoder.this.recent);
            lumas.clear();
            for (var i = 0; i < recent.size(); i++) {
                lumas.add(recent.get(i).luma);
            }
            System.arraycopy(Av1GoodEncoder.this.slotDisplay, 0, slotDisplay, 0, slotDisplay.length);
            System.arraycopy(Av1GoodEncoder.this.slotPicture, 0, slotPicture, 0, slotPicture.length);
            rc.copyFrom(Av1GoodEncoder.this.rc);
            integerMv = Av1GoodEncoder.this.integerMv;
            if (integerMv != null) {
                integerMvState = integerMv.saveTo(integerMvState);
            }
        }

        private void restore() {
            if (replaced != null) {
                Av1GoodEncoder.this.frame.close();
                replaced = null;
            }
            restoreFields();
            frame.restore();
            frame.restoreSamples();
        }

        /**
         * Puts back the fields {@link #saveFields()} kept. It may run more than once.
         */
        private void restoreFields() {
            Av1GoodEncoder.this.speed = speed;
            Av1GoodEncoder.this.keyInterval = keyInterval;
            Av1GoodEncoder.this.lookahead = lookahead;
            Av1GoodEncoder.this.tileColsLog2 = tileColsLog2;
            Av1GoodEncoder.this.tileRowsLog2 = tileRowsLog2;
            Av1GoodEncoder.this.threads = threads;
            Av1GoodEncoder.this.width = width;
            Av1GoodEncoder.this.height = height;
            Av1GoodEncoder.this.frame = frame;
            Av1GoodEncoder.this.sizeKeyDisplay = sizeKeyDisplay;
            Av1GoodEncoder.this.screenFrames = screenFrames;
            Av1GoodEncoder.this.nextDisplay = nextDisplay;
            Av1GoodEncoder.this.cutDisplay = cutDisplay;
            Av1GoodEncoder.this.gfuBoost = gfuBoost;
            Av1GoodEncoder.this.kfBoost = kfBoost;
            Av1GoodEncoder.this.showArf = showArf;
            Av1GoodEncoder.this.groupStart = groupStart;
            Av1GoodEncoder.this.nextKey = nextKey;
            Av1GoodEncoder.this.sizeEnd = sizeEnd;
            Av1GoodEncoder.this.keyImportance = keyImportance;
            Av1GoodEncoder.this.arfImportance = arfImportance;
            Av1GoodEncoder.this.steps = steps;
            Av1GoodEncoder.this.nextStep = nextStep;
            Av1GoodEncoder.this.groupFrames = groupFrames;
            Av1GoodEncoder.this.due = due;
            queue.restore(Av1GoodEncoder.this.queue);
            arriving.restore(Av1GoodEncoder.this.arriving);
            recent.restore(Av1GoodEncoder.this.recent);
            for (var i = 0; i < recent.size(); i++) {
                recent.get(i).luma = lumas.get(i);
            }
            System.arraycopy(slotDisplay, 0, Av1GoodEncoder.this.slotDisplay, 0, slotDisplay.length);
            System.arraycopy(slotPicture, 0, Av1GoodEncoder.this.slotPicture, 0, slotPicture.length);
            Av1GoodEncoder.this.rc.copyFrom(rc);
            if (integerMv != null) {
                integerMv.copyFrom(integerMvState);
            }
            Av1GoodEncoder.this.integerMv = integerMv;
            filtered = null;
        }

        private void complete() {
            if (replaced != null) {
                replaced.close();
                replaced = null;
            }
        }
    }
}

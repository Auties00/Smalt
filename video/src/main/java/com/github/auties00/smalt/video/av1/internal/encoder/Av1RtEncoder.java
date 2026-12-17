package com.github.auties00.smalt.video.av1.internal.encoder;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.video.av1.Av1FilmGrain;
import com.github.auties00.smalt.video.av1.Av1ScreenContent;
import com.github.auties00.smalt.video.av1.internal.SequenceHeader;
import com.github.auties00.smalt.video.av1.internal.FrameHeader;

import java.util.Arrays;

/**
 * Runs the real-time encoding loop around a {@link FrameEncoder}: key frame placement, frame
 * dropping, the reference structure, the rate control and the loop filter and CDEF strengths.
 *
 * <p>Every call to {@link #encode} codes one picture into one temporal unit, or drops it, with no
 * lookahead and no frame reordering. With temporal layers the frames follow the {@code 0-1-0-1}
 * (two layers) or {@code 0-2-1-2} (three layers) pattern: each layer predicts only from lower or
 * equal layers, the top layer's frames are never referenced, and each layer has its own rate
 * control with a share of the bitrate. An instance is used by one thread at a time.
 *
 * <p>With a key frame limit, a key frame that overshoots its target by more than half is coded
 * again at a coarser quantizer, at most {@value #MAX_KEY_RECODES} times; a scene change is coded
 * near the worst quantizer; and with frame dropping on, a coded inter frame that would empty the
 * buffer is dropped after all. A new loop can take over the rate control of the loop it replaces
 * after a change of picture size ({@link #inheritRateControl}). {@code LAST} cycles through slots
 * 0 to 5, {@code GOLDEN} lives in slot 6 and {@code ALTREF} is the {@code LAST} of a few frames
 * earlier.
 *
 * @implNote This implementation ports libaom's one-layer real-time loop: the frame parameters, golden
 * refresh and reference structure of {@code av1/encoder/ratectrl.c}, the {@code LPF_PICK_FROM_Q}
 * level model ({@code picklpf.c}), {@code av1_pick_cdef_from_qp} ({@code pickcdef.c}) and the scene
 * change step and post-encode drop of {@code av1/encoder/encoder.c}.
 */
public final class Av1RtEncoder implements Av1Engine {
    /**
     * Holds the rate control and coding settings of a {@link Av1RtEncoder}.
     *
     * @param bitrate the target bitrate, in bits per second
     * @param frameRate the frame rate, in frames per second
     * @param minQindex the smallest quantizer index
     * @param maxQindex the largest quantizer index
     * @param keyInterval the key frame interval, 0 for key frames only on request
     * @param speed the speed level, 7 to 10
     * @param errorResilient whether every frame is coded error resilient
     * @param dropWaterMark the buffer level, in percent of the optimal level, below which frames are
     * dropped, or 0 to never drop
     * @param bufferMs the buffer size, in milliseconds
     * @param initialMs the initial buffer level, in milliseconds
     * @param optimalMs the optimal buffer level, in milliseconds
     * @param tileColsLog2 the base-2 logarithm of the tile columns
     * @param threads the number of worker threads, 0 for the pool's size
     * @param adaptiveQuantization whether the cyclic refresh adaptive quantization is on
     * @param maxIntraPct the largest key frame target, in percent of the average frame size, or 0
     * for no limit; with a limit, a later key frame's quantizer may reach the worst one and a scene
     * change at speed 10 follows its spatial activity
     * @param tileRowsLog2 the base-2 logarithm of the tile rows
     * @param switchInterval the distance between switch frames in pictures, or 0 for none
     */
    public record Settings(long bitrate, double frameRate, int minQindex, int maxQindex, int keyInterval, int speed,
                           boolean errorResilient, int dropWaterMark, int bufferMs, int initialMs, int optimalMs,
                           int tileColsLog2, int threads, boolean adaptiveQuantization, int maxIntraPct,
                           int tileRowsLog2, int switchInterval) {
        /**
         * Creates settings with a single tile row and no switch frames.
         *
         * @param bitrate the target bitrate, in bits per second
         * @param frameRate the frame rate, in frames per second
         * @param minQindex the smallest quantizer index
         * @param maxQindex the largest quantizer index
         * @param keyInterval the key frame interval, 0 for key frames only on request
         * @param speed the speed level, 7 to 10
         * @param errorResilient whether every frame is coded error resilient
         * @param dropWaterMark the drop threshold in percent of the optimal level, or 0 to never drop
         * @param bufferMs the buffer size, in milliseconds
         * @param initialMs the initial buffer level, in milliseconds
         * @param optimalMs the optimal buffer level, in milliseconds
         * @param tileColsLog2 the base-2 logarithm of the tile columns
         * @param threads the number of worker threads, 0 for the pool's size
         * @param adaptiveQuantization whether the cyclic refresh adaptive quantization is on
         * @param maxIntraPct the largest key frame target in percent of the average frame size, or 0
         */
        public Settings(long bitrate, double frameRate, int minQindex, int maxQindex, int keyInterval, int speed,
                        boolean errorResilient, int dropWaterMark, int bufferMs, int initialMs, int optimalMs,
                        int tileColsLog2, int threads, boolean adaptiveQuantization, int maxIntraPct) {
            this(bitrate, frameRate, minQindex, maxQindex, keyInterval, speed, errorResilient, dropWaterMark,
                    bufferMs, initialMs, optimalMs, tileColsLog2, threads, adaptiveQuantization, maxIntraPct, 0, 0);
        }

        /**
         * Returns these settings with another target bitrate.
         *
         * @param bitrate the target bitrate, in bits per second
         * @return the settings
         */
        Settings withBitrate(long bitrate) {
            return new Settings(bitrate, frameRate, minQindex, maxQindex, keyInterval, speed, errorResilient,
                    dropWaterMark, bufferMs, initialMs, optimalMs, tileColsLog2, threads, adaptiveQuantization,
                    maxIntraPct, tileRowsLog2, switchInterval);
        }
    }

    /**
     * The number of rotating {@code LAST} slots.
     */
    private static final int LAST_SLOTS = 6;

    /**
     * Returns the initial display delay of a real-time stream: the frame buffers its references
     * fill after a key frame, so that the decoder model's presentation starts, since the buffer pool
     * holds only the frames the reference slots keep until the first frame is shown.
     *
     * @param temporalLayers the number of temporal layers, 1 to 3
     * @return the delay in frames: the key frame and the rotating {@code LAST} slots without
     * temporal layers, the key frame and the slots the lower layers refresh with them
     */
    public static int displayDelay(int temporalLayers) {
        return temporalLayers == 1 ? LAST_SLOTS + 1 : temporalLayers;
    }

    /**
     * The largest number of times a key frame is coded again after overshooting its target.
     */
    static final int MAX_KEY_RECODES = 2;

    /**
     * The golden slot.
     */
    private static final int GOLDEN_SLOT = 6;

    /**
     * The slot that the top temporal layer's frames of a spatial layer below the top one refresh,
     * so that the spatial layer above in the same temporal unit can predict from them.
     */
    private static final int INTER_LAYER_SLOT = 7;

    /**
     * The default distance of the {@code ALTREF} frame behind the current one.
     */
    private static final int ALT_LAG = 4;

    /**
     * The longest golden refresh interval ({@code MAX_GF_INTERVAL_RT}).
     */
    private static final int MAX_GF_INTERVAL = 160;

    /**
     * The golden refresh interval below which a refresh is not postponed
     * ({@code FIXED_GF_INTERVAL_RT}).
     */
    private static final int FIXED_GF_INTERVAL = 80;

    /**
     * The cumulative bitrate share of each of two temporal layers.
     */
    private static final double[] LAYER_SHARES_2 = {0.6, 1.0};

    /**
     * The cumulative bitrate share of each of three temporal layers.
     */
    private static final double[] LAYER_SHARES_3 = {0.4, 0.6, 1.0};

    /**
     * The source SAD thresholds of the adaptive {@code ALTREF} distance, by level
     * ({@code th_frame_sad}).
     */
    private static final long[][] ALT_LAG_SAD = {{18000, 18000, 18000}, {25000, 25000, 25000},
            {40000, 30000, 20000}, {30000, 25000, 20000}};

    /**
     * The picture width.
     */
    private int width;

    /**
     * The picture height.
     */
    private int height;

    /**
     * The frame encoder.
     */
    private FrameEncoder frame;

    /**
     * The allocation limits.
     */
    private final MediaLimits limits;

    /**
     * Whether the next frame must be a key frame because a change of picture size left a
     * reference the new size cannot predict from.
     */
    private boolean resizeKey;

    /**
     * Whether every frame uses the screen content tools.
     */
    private final boolean screenContent;

    /**
     * The number of temporal layers, 1 to 3.
     */
    private final int temporalLayers;

    /**
     * The spatial layer this loop codes, 0 without spatial layers.
     */
    private final int spatialId;

    /**
     * The number of spatial layers of the stream, 1 without spatial layers.
     */
    private final int spatialLayers;

    /**
     * The rate control of each temporal layer.
     */
    private final RateControl[] layerRc;

    /**
     * The rate control of the current frame's layer.
     */
    private RateControl rc;

    /**
     * The position in the temporal layer pattern of the next frame, restarted by key frames.
     */
    private long frameInPattern;

    /**
     * The temporal layer of the last coded frame.
     */
    private int lastTemporalId;

    /**
     * The parameters of the frame being coded.
     */
    private final FrameParams params = new FrameParams();

    /**
     * The speed level, 7 to 10.
     */
    private int speed = 9;

    /**
     * The key frame interval, 0 for key frames only on request.
     */
    private int keyInterval;

    /**
     * Whether every frame is coded error resilient.
     */
    private boolean errorResilient;

    /**
     * The base-2 logarithm of the tile columns.
     */
    private int tileColsLog2;

    /**
     * The base-2 logarithm of the tile rows.
     */
    private int tileRowsLog2;

    /**
     * The distance between switch frames in pictures, 0 for none.
     */
    private int switchInterval;

    /**
     * The number of pictures passed to {@link #encode}, coded or dropped.
     */
    private long pictures;

    /**
     * Whether the last coded frame was a switch frame.
     */
    private boolean lastSwitch;

    /**
     * The slot the last frame of this spatial layer refreshed for the spatial layer above in the
     * same temporal unit, or -1 when the frame was dropped.
     */
    private int lastInterLayerSlot = -1;

    /**
     * The number of worker threads, 0 for the pool's size.
     */
    private int threads;

    /**
     * The number of frames until the next periodic key frame.
     */
    private int framesToKey;

    /**
     * The number of coded frames since the last key frame, the position in the reference
     * structure.
     */
    private int frameInKey;

    /**
     * The number of frames until the golden reference is refreshed.
     */
    private int framesTillGfUpdate;

    /**
     * The current golden refresh interval ({@code baseline_gf_interval}).
     */
    private int baselineGfInterval;

    /**
     * The number of coded frames since the golden reference was refreshed.
     */
    private int framesSinceGolden;

    /**
     * The cyclic refresh, or {@code null} when adaptive quantization is off.
     */
    private CyclicRefresh refresh;

    /**
     * The smallest quantizer index.
     */
    private int minQindex = 1;

    /**
     * The speed features of the configured speed, created on first use.
     */
    private SpeedFeatures features;

    /**
     * The order hint of the next frame.
     */
    private int orderHint;

    /**
     * Whether a frame was coded yet.
     */
    private boolean started;

    /**
     * Whether the rate control carries state from coded frames, its own or those of the loop it
     * took over.
     */
    private boolean rateControlLive;

    /**
     * The number of luma samples of the loop whose rate control this one took over, 0 when none
     * is pending.
     */
    private long inheritedPixels;

    /**
     * Whether the last coded frame was a key frame.
     */
    private boolean lastKey;

    /**
     * The quantizer index of the last coded frame.
     */
    private int lastQindex;

    private final Checkpoint checkpoint = new Checkpoint();

    /**
     * Creates the loop of a picture size.
     *
     * @param width the picture width
     * @param height the picture height
     * @param color the color description signaled in the sequence header
     * @param limits the allocation limits
     */
    public Av1RtEncoder(int width, int height, ColorInfo color, MediaLimits limits)
            throws MediaException.LimitExceeded {
        this(width, height, color, 1, limits);
    }

    /**
     * Creates the loop of a picture size with temporal layers.
     *
     * @param width the picture width
     * @param height the picture height
     * @param color the color description signaled in the sequence header
     * @param temporalLayers the number of temporal layers, 1 to 3
     * @param limits the allocation limits
     */
    public Av1RtEncoder(int width, int height, ColorInfo color, int temporalLayers, MediaLimits limits)
            throws MediaException.LimitExceeded {
        this(width, height, StreamFormat.of(color), temporalLayers, limits);
    }

    /**
     * Creates the loop of a picture size and stream format with temporal layers.
     *
     * @param width the picture width
     * @param height the picture height
     * @param format the format of the coded pictures and the sequence-level tools
     * @param temporalLayers the number of temporal layers, 1 to 3
     * @param limits the allocation limits
     */
    public Av1RtEncoder(int width, int height, StreamFormat format, int temporalLayers, MediaLimits limits)
            throws MediaException.LimitExceeded {
        this(width, height, sequenceHeader(width, height, format, Math.clamp(temporalLayers, 1, 3)), format,
                temporalLayers, 0, 1, limits);
    }

    /**
     * Creates the loop of one spatial layer of a stream, or of a stream without spatial layers.
     *
     * @param width the width of the layer's pictures
     * @param height the height of the layer's pictures
     * @param seq the stream's sequence header, shared by the loops of every spatial layer
     * @param format the format of the coded pictures and the sequence-level tools
     * @param temporalLayers the number of temporal layers, 1 to 3
     * @param spatialId the spatial layer, from 0
     * @param spatialLayers the number of spatial layers, 1 to 3
     * @param limits the allocation limits
     */
    Av1RtEncoder(int width, int height, SequenceHeader seq, StreamFormat format, int temporalLayers, int spatialId,
                 int spatialLayers, MediaLimits limits) throws MediaException.LimitExceeded {
        this.width = width;
        this.height = height;
        this.limits = limits;
        this.temporalLayers = Math.clamp(temporalLayers, 1, 3);
        this.spatialId = spatialId;
        this.spatialLayers = spatialLayers;
        this.layerRc = new RateControl[this.temporalLayers];
        for (var i = 0; i < layerRc.length; i++) {
            layerRc[i] = new RateControl();
        }
        this.rc = layerRc[0];
        this.screenContent = format.screenContent() == Av1ScreenContent.ALWAYS;
        this.frame = new FrameEncoder(width, height, format.superresDenominator(), seq, limits);
        frame.timing(format.timing());
    }

    /**
     * Builds the sequence header of a stream of a format with temporal layers and no spatial
     * layers.
     *
     * @param width the picture width
     * @param height the picture height
     * @param format the format of the coded pictures and the sequence-level tools
     * @param temporalLayers the number of temporal layers, 1 to 3
     * @return the sequence header
     */
    static SequenceHeader sequenceHeader(int width, int height, StreamFormat format, int temporalLayers) {
        var seq = FrameEncoder.sequenceHeader(width, height, format.color(), ObuWriter.level(width, height),
                temporalLayers, SequenceHeader.layoutOf(format.format()), format.bitDepth());
        seq.filmGrainPresent = format.filmGrain();
        if (format.screenContent() == Av1ScreenContent.ALWAYS) {
            seq.screenContentTools = SequenceHeader.ADAPTIVE;
        }
        format.timing().apply(seq);
        seq.superRes = format.superresDenominator() > 8;
        return seq;
    }

    /**
     * Configures the rate control and the coding tools; a running stream keeps its state.
     *
     * @param settings the rate control and coding settings
     */
    public void configure(Settings settings) {
        var bitrate = settings.bitrate();
        var framerate = settings.frameRate();
        var minQindex = settings.minQindex();
        var keyInterval = settings.keyInterval();
        var fractions = temporalLayers == 3 ? LAYER_SHARES_3 : LAYER_SHARES_2;
        var prevTarget = 0L;
        var prevRate = 0.0;
        for (var tl = 0; tl < temporalLayers; tl++) {
            var share = temporalLayers == 1 ? 1.0 : fractions[tl];
            var layerBitrate = Math.max(1, Math.round(bitrate * share));
            var layerRate = framerate / (1 << (temporalLayers - 1 - tl));
            var lrc = layerRc[tl];
            lrc.temporalLayers = temporalLayers;
            lrc.configure(layerBitrate, layerRate, Math.max(1, minQindex), Math.max(1, settings.maxQindex()),
                    settings.bufferMs(), settings.initialMs(), settings.optimalMs(), settings.dropWaterMark(), 0,
                    settings.maxIntraPct(), width, height, !rateControlLive);
            lrc.layerFrameSize = temporalLayers == 1 ? 0
                    : (int) Math.round((layerBitrate - prevTarget) / (layerRate - prevRate));
            prevTarget = layerBitrate;
            prevRate = layerRate;
        }
        if (this.keyInterval != keyInterval) {
            framesToKey = keyInterval;
        }
        this.keyInterval = keyInterval;
        this.speed = Math.clamp(settings.speed(), 7, 10);
        this.errorResilient = settings.errorResilient();
        this.tileColsLog2 = settings.tileColsLog2();
        this.tileRowsLog2 = settings.tileRowsLog2();
        this.switchInterval = settings.switchInterval();
        this.threads = settings.threads();
        this.minQindex = Math.max(1, minQindex);
        var aq = settings.adaptiveQuantization();
        if (aq && refresh == null) {
            refresh = new CyclicRefresh(((frame.width + 7) & ~7) >> 2, ((height + 7) & ~7) >> 2);
        } else if (!aq) {
            refresh = null;
        }
        frame.cyclicRefresh = refresh;
        for (var lrc : layerRc) {
            lrc.cyclicRefresh = refresh;
        }
        if (inheritedPixels > 0) {
            for (var lrc : layerRc) {
                lrc.resize(inheritedPixels);
            }
            inheritedPixels = 0;
        }
    }

    /**
     * Takes over the rate control of the loop this one replaces after a change of picture size:
     * the buffer, the rate correction factors and the quantizer history carry over, rescaled for
     * the new size by the next {@link #configure}, instead of starting over. Call it before the
     * first {@link #configure} of this loop; the next frame is still a key frame.
     *
     * @param previous the loop being replaced, with the same number of temporal layers
     * @throws IllegalArgumentException if the loops have different numbers of temporal layers
     */
    public void inheritRateControl(Av1RtEncoder previous) {
        if (previous.temporalLayers != temporalLayers) {
            throw new IllegalArgumentException("temporal layers differ");
        }
        if (!previous.rateControlLive) {
            return;
        }
        System.arraycopy(previous.layerRc, 0, layerRc, 0, temporalLayers);
        rc = layerRc[0];
        rateControlLive = true;
        inheritedPixels = (long) previous.width * previous.height;
    }

    /**
     * Changes the picture size without a new sequence header, when the new size fits the
     * sequence's largest size: the frames are coded at the new size and signal it in their headers
     * ({@code frame_size_override_flag}), and the next frame predicts from the references of the
     * previous size with scaled motion compensation, or is a key frame when a reference is more
     * than twice the new size or less than a sixteenth of it. The rate control keeps what it
     * learned, rescaled by the next {@link #configure}, which must follow.
     *
     * @param width the new width, positive
     * @param height the new height, positive
     * @return {@code true} when the size changed; {@code false}, with nothing changed, when it
     * exceeds the sequence's largest size and the stream needs a new sequence header
     */
    public boolean resize(int width, int height) throws MediaException.LimitExceeded {
        var seq = frame.seq;
        if (width > seq.maxWidth || height > seq.maxHeight) {
            return false;
        }
        if (width == this.width && height == this.height) {
            return true;
        }
        var next = new FrameEncoder(width, height, frame.superresDenominator, seq, limits);
        next.inherit(frame);
        frame.close();
        frame = next;
        if (rateControlLive) {
            inheritedPixels = (long) this.width * this.height;
        }
        this.width = width;
        this.height = height;
        refresh = null;
        resizeKey = started && !next.referencesPredictable();
        return true;
    }

    /**
     * Returns the sequence header OBU payload of the stream.
     *
     * @return the payload
     */
    public byte[] sequenceHeaderObu() {
        return frame.sequenceHeaderObu();
    }

    @Override
    public byte[] codecConfigurationRecord() {
        return ObuWriter.av1Config(frame.sequenceHeader(), frame.sequenceHeaderObu());
    }

    /**
     * Returns whether the last coded frame was a key frame.
     *
     * @return {@code true} for a key frame
     */
    public boolean lastKeyFrame() {
        return lastKey;
    }

    /**
     * Returns the quantizer index of the last coded frame.
     *
     * @return the index
     */
    public int lastQindex() {
        return lastQindex;
    }

    /**
     * Returns the buffer level of the rate control.
     *
     * @return the level in bits
     */
    public long bufferLevel() {
        return layerRc[temporalLayers - 1].bufferLevel();
    }

    /**
     * Returns the temporal layer of the last coded frame.
     *
     * @return the layer, 0 for the base layer
     */
    public int lastTemporalId() {
        return lastTemporalId;
    }

    /**
     * Keeps the state before a call that codes one picture, for {@link #restore()}.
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
     * Lets go of what {@link #save()} kept of the references, once the call is complete.
     */
    void release() {
        frame.release();
    }

    /**
     * Encodes one picture.
     *
     * @param picture the picture of the configured size, chroma format and bit depth, a
     * {@code YuvPicture} at 8 bits and a {@code Yuv16Picture} above
     * @param forceKey whether the frame must be a key frame
     * @return the temporal unit, or {@code null} when the rate control dropped the frame
     * @throws MediaException.CapacityExceeded if the coded frame exceeds a size the format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    public byte[] encode(Picture picture, boolean forceKey)
            throws MediaException.CapacityExceeded, InterruptedException {
        return encode(picture, forceKey, null, 0);
    }

    /**
     * Encodes one picture with the film grain it signals and its timestamp.
     *
     * @param picture the picture of the configured size, chroma format and bit depth, a
     * {@code YuvPicture} at 8 bits and a {@code Yuv16Picture} above
     * @param forceKey whether the frame must be a key frame
     * @param grain the film grain of the frame, or {@code null} for none; ignored unless the stream
     * signals film grain
     * @param pts the timestamp of the frame in time base units, for the decoder model times of its
     * header
     * @return the temporal unit, or {@code null} when the rate control dropped the frame
     * @throws IllegalArgumentException if the grain cannot be coded in the stream's chroma format
     * @throws MediaException.CapacityExceeded if the coded frame exceeds a size the format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    public byte[] encode(Picture picture, boolean forceKey, Av1FilmGrain grain, long pts)
            throws MediaException.CapacityExceeded, InterruptedException {
        var key = !started || forceKey || resizeKey || (keyInterval > 0 && framesToKey <= 0);
        var position = pictures++;
        var switchFrame = !key && switchInterval > 0 && position > 0 && position % switchInterval == 0;
        return code(picture, key, switchFrame, key || switchFrame, -1, true, grain, pts);
    }

    /**
     * Codes one picture of this loop's spatial layer, as one frame of a temporal unit.
     *
     * @param picture the picture of the layer's size
     * @param key whether the frame is a key frame, which only the base spatial layer codes
     * @param switchFrame whether the frame is a switch frame, which only the base spatial layer codes
     * @param restart whether the temporal unit restarts the reference structure: its base layer
     * frame is a key or switch frame, which refreshes every slot
     * @param interLayerSlot the slot holding the frame of the spatial layer below in this temporal
     * unit, or -1 when there is none
     * @param temporalDelimiter whether the frame starts the temporal unit
     * @param grain the film grain of the frame, or {@code null} for none
     * @param pts the timestamp of the frame, in time base units
     * @return the frame's OBUs, or {@code null} when the rate control dropped the frame
     * @throws MediaException.CapacityExceeded if the coded frame exceeds a size the format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    byte[] code(Picture picture, boolean key, boolean switchFrame, boolean restart, int interLayerSlot,
                boolean temporalDelimiter, Av1FilmGrain grain, long pts)
            throws MediaException.CapacityExceeded, InterruptedException {
        params.grain = grain == null || !frame.seq.filmGrainPresent ? null : FilmGrains.toData(grain, frame.seq);
        params.pts = pts;
        params.temporalDelimiter = temporalDelimiter;
        lastInterLayerSlot = -1;
        if (restart) {
            frameInPattern = 0;
        }
        var tl = temporalId(frameInPattern);
        rc = layerRc[tl];
        frame.load(picture);
        var prevAvgSourceSad = frame.avgSourceSad;
        var sceneCut = frame.analyze(rc.framesSinceKey) && !key;
        var sceneVariance = sceneCut && speed >= 10 && rc.limitsKeyFrames();
        if (sceneVariance) {
            rc.spatialActivity(frame.spatialActivity());
        }
        var gfUpdate = false;
        if (spatialLayers == 1 && tl == 0 && (restart || sceneCut || framesTillGfUpdate <= 0)) {
            setGfInterval();
            gfUpdate = !key;
        }
        rc.frameTarget(key);
        // a switch frame is the point a decoder joins at, so it is never dropped
        if (!switchFrame && rc.dropFrame(key)) {
            frame.skip();
            rc.postDrop();
            for (var l = tl + 1; l < temporalLayers; l++) {
                layerRc[l].updateBuffer(0);
            }
            frameInPattern++;
            return null;
        }
        var pixels = (long) width * height;
        var cr = refresh;
        if (cr != null) {
            cr.updateParameters(key, sceneCut, rc.framesSinceKey, rc.avgQindexInter(), minQindex,
                    frame.avgFrameLowMotion, speed, pixels, rc.avgFrameBandwidth(), tl, temporalLayers);
        }
        var q = rc.pickQindex(key, frame.frameSourceSad, frame.avgSourceSad, prevAvgSourceSad);
        if (sceneCut) {
            if (cr != null) {
                cr.restartSceneChangeCount();
            }
            q = rc.sceneChangeQindex(q, sceneVariance, frame.frameSourceSad);
            for (var lrc : layerRc) {
                if (lrc != rc) {
                    lrc.followSceneChange(rc, q);
                }
            }
        }
        if (cr != null) {
            cr.setup(rc, key, sceneCut, q, rc.thisFrameTarget(), pixels, speed, frame, rc.framesSinceKey);
            if (cr.qindexDelta[CyclicRefresh.BOOST1] == 0 && cr.qindexDelta[CyclicRefresh.BOOST2] == 0) {
                cr.apply = false;
            }
        }
        if (!key && !switchFrame && !sceneCut && temporalLayers == 1 && spatialLayers == 1) {
            var avgQp = rc.avgQindexInter();
            var lowMotion = frame.avgFrameLowMotion;
            if (framesSinceGolden < FIXED_GF_INTERVAL && framesTillGfUpdate == 1 && q > avgQp) {
                gfUpdate = false;
                setGfInterval();
            } else if (framesTillGfUpdate <= baselineGfInterval - 10
                    && (q < 87 * avgQp / 100 || (lowMotion > 0 && lowMotion < 20))) {
                gfUpdate = true;
                setGfInterval();
            }
        }
        setup(key, switchFrame, gfUpdate, q, tl, interLayerSlot);
        var data = frame.code(params);
        for (var recode = 0; key && recode < MAX_KEY_RECODES; recode++) {
            var next = rc.recodeKeyQindex(q, data.length);
            if (next == q) {
                break;
            }
            q = next;
            setup(key, switchFrame, gfUpdate, q, tl, interLayerSlot);
            data = frame.code(params);
        }
        if (!key && !switchFrame && rc.dropCoded(q, data.length, sceneCut)) {
            frame.discard();
            frame.skip();
            for (var lrc : layerRc) {
                if (lrc != rc) {
                    lrc.followCodedDrop();
                }
            }
            frameInPattern++;
            return null;
        }
        frame.commit();
        rateControlLive = true;
        rc.postEncode(key, q, data.length);
        for (var l = tl + 1; l < temporalLayers; l++) {
            layerRc[l].updateBuffer(data.length * 8);
        }
        lastTemporalId = tl;
        frameInPattern++;
        started = true;
        resizeKey = false;
        lastKey = key;
        lastSwitch = switchFrame;
        lastQindex = q;
        lastInterLayerSlot = spatialLayers == 1 ? -1 : interLayerRefresh(tl);
        frameInKey = restart ? 1 : frameInKey + 1;
        if (spatialLayers == 1) {
            orderHint++;
        }
        if (tl == 0) {
            framesTillGfUpdate--;
        }
        framesSinceGolden = key || gfUpdate ? 0 : framesSinceGolden + 1;
        framesToKey = key ? keyInterval - 1 : framesToKey - 1;
        return data;
    }

    /**
     * Returns the temporal layer of a position in the layer pattern.
     *
     * @param position the position since the last key frame
     * @return the layer
     */
    private int temporalId(long position) {
        return switch (temporalLayers) {
            case 2 -> (int) (position & 1);
            case 3 -> {
                var phase = (int) (position & 3);
                yield phase == 0 ? 0 : phase == 2 ? 1 : 2;
            }
            default -> 0;
        };
    }

    /**
     * Returns the speed features of the configured speed and picture size.
     *
     * @return the features
     */
    private SpeedFeatures features() {
        if (features == null || features.speed != speed) {
            features = SpeedFeatures.realtime(speed, width, height);
        }
        return features;
    }

    /**
     * Restarts the golden refresh countdown ({@code set_golden_update} and
     * {@code set_baseline_gf_interval}).
     */
    private void setGfInterval() {
        var mult = speed >= 9 && Math.min(width, height) >= 360 ? 4 : 8;
        var divisor = refresh != null ? refresh.percentRefresh : 10;
        var interval = divisor > 0 ? Math.min(mult * (100 / divisor), MAX_GF_INTERVAL) : FIXED_GF_INTERVAL;
        var lowMotion = frame.avgFrameLowMotion;
        if (lowMotion > 0 && lowMotion < 40) {
            interval = 16;
        }
        if (keyInterval > 0) {
            interval = Math.min(interval, Math.max(1, framesToKey));
        }
        baselineGfInterval = interval;
        framesTillGfUpdate = interval;
    }

    /**
     * Returns the distance of the {@code ALTREF} frame behind the current one, longer for static
     * content ({@code sad_based_adp_altref_lag}).
     *
     * @return the distance in frames
     */
    private int altLag() {
        var minDim = Math.min(width, height);
        var level = 0;
        if (minDim >= 360) {
            if (speed >= 10) {
                level = minDim >= 720 ? 3 : 4;
            } else if (speed >= 9) {
                level = minDim >= 720 ? 1 : 2;
            }
        }
        if (level == 0) {
            return ALT_LAG;
        }
        var th = ALT_LAG_SAD[level - 1];
        var sad = frame.avgSourceSad;
        return sad > th[0] ? 3 : sad > th[1] ? 4 : sad > th[2] ? 5 : 6;
    }

    /**
     * Fills the frame parameters of the next frame.
     *
     * @param key whether the frame is a key frame
     * @param switchFrame whether the frame is a switch frame
     * @param gfUpdate whether the frame refreshes the golden reference
     * @param q the quantizer index
     * @param tl the frame's temporal layer
     * @param interLayerSlot the slot holding the frame of the spatial layer below in this temporal
     * unit, or -1
     */
    private void setup(boolean key, boolean switchFrame, boolean gfUpdate, int q, int tl, int interLayerSlot) {
        var p = params;
        p.key = key;
        p.switchFrame = switchFrame;
        p.spatialId = spatialId;
        p.spatialLayers = spatialLayers;
        p.tileRowsLog2 = tileRowsLog2;
        p.errorResilient = errorResilient;
        p.orderHint = orderHint;
        p.primaryRefFrame = 0;
        p.qindex = q;
        p.speed = speed;
        p.threads = threads;
        p.tileColsLog2 = tileColsLog2;
        p.txSwitchable = !key;
        // TODO: search and code 1/8-sample motion vectors at low quantizers (allow_high_precision_mv)
        p.allowHighPrecisionMv = false;
        p.screenContent = screenContent;
        p.integerMv = false;
        p.interpFilter = !key && features().useNonrdFilterSearch ? FrameHeader.FILTER_SWITCHABLE : 0;
        p.goldenUpdate = gfUpdate;
        p.temporalId = tl;
        p.temporalLayers = temporalLayers;
        var cr = refresh;
        p.segmentation = !key && cr != null && cr.apply;
        Arrays.fill(p.segDeltaQ, 0);
        if (p.segmentation) {
            p.segDeltaQ[CyclicRefresh.BOOST1] = cr.qindexDelta[CyclicRefresh.BOOST1];
            p.segDeltaQ[CyclicRefresh.BOOST2] = cr.qindexDelta[CyclicRefresh.BOOST2];
        }
        if (key) {
            p.refreshFlags = 0xFF;
            p.refSearch = 0;
            for (var i = 0; i < 7; i++) {
                p.refIdx[i] = 0;
            }
        } else if (spatialLayers > 1) {
            spatialReferences(p, tl, interLayerSlot);
        } else if (temporalLayers > 1) {
            for (var i = 0; i < 7; i++) {
                p.refIdx[i] = 7;
            }
            var phase = (int) (frameInPattern & (temporalLayers == 3 ? 3 : 1));
            // the 0-2-1-2 pattern's second top-layer frame predicts from the middle layer's slot 1
            var last = temporalLayers == 3 && phase == 3 ? 1 : 0;
            p.refIdx[0] = last;
            p.refIdx[3] = GOLDEN_SLOT;
            p.refIdx[6] = last;
            p.refreshFlags = tl == 0 ? 1 | (gfUpdate ? 1 << GOLDEN_SLOT : 0) : tl == 1 && temporalLayers == 3 ? 1 << 1 : 0;
            p.refSearch = 1 | 1 << 3;
        } else {
            var n = frameInKey;
            var last = n > 1 ? (n - 1) % LAST_SLOTS : 0;
            var lastRefresh = n % LAST_SLOTS;
            var lag = altLag();
            var alt = n > lag ? (n - lag) % LAST_SLOTS : 0;
            for (var i = 0; i < 7; i++) {
                p.refIdx[i] = 7;
            }
            p.refIdx[0] = last;
            p.refIdx[1] = lastRefresh;
            p.refIdx[3] = GOLDEN_SLOT;
            p.refIdx[6] = alt;
            p.refreshFlags = 1 << lastRefresh | (gfUpdate ? 1 << GOLDEN_SLOT : 0);
            p.refSearch = 1 | 1 << 3 | 1 << 6;
        }
        filterModel(p, key, q, frame.bitDepth);
    }

    /**
     * Sets the references of an inter frame of a spatial layer: {@code LAST} is the layer's own
     * frame of the temporal layer pattern (as without spatial layers), {@code GOLDEN} the frame of
     * the layer below in the same temporal unit, which the frame predicts from with scaled motion
     * compensation. Each spatial layer keeps its own slots, {@code 2 * spatialId} and
     * {@code 2 * spatialId + 1} with three temporal layers and {@code spatialId} otherwise, and the
     * top temporal layer's frames of the layers below the top one refresh {@value #INTER_LAYER_SLOT}
     * for the layer above; a layer never predicts from a higher spatial or temporal layer, so
     * every operating point decodes.
     *
     * @param p the frame parameters
     * @param tl the frame's temporal layer
     * @param interLayerSlot the slot of the frame of the layer below in this temporal unit, or -1
     */
    private void spatialReferences(FrameParams p, int tl, int interLayerSlot) {
        var base = spatialId * (temporalLayers == 3 ? 2 : 1);
        var phase = (int) (frameInPattern & 3);
        var last = temporalLayers == 3 && phase == 3 ? base + 1 : base;
        Arrays.fill(p.refIdx, last);
        p.refIdx[3] = interLayerSlot >= 0 ? interLayerSlot : last;
        p.refSearch = 1 | (interLayerSlot >= 0 ? 1 << 3 : 0);
        var slot = interLayerRefresh(tl);
        p.refreshFlags = slot < 0 ? 0 : 1 << slot;
    }

    /**
     * Returns the slot a frame of this spatial layer refreshes, which the layer above predicts
     * from in the same temporal unit.
     *
     * @param tl the frame's temporal layer
     * @return the slot, or -1 when the frame refreshes none (the top temporal layer of the top
     * spatial layer)
     */
    private int interLayerRefresh(int tl) {
        var base = spatialId * (temporalLayers == 3 ? 2 : 1);
        if (temporalLayers == 1 || tl == 0) {
            return base;
        }
        if (temporalLayers == 3 && tl == 1) {
            return base + 1;
        }
        return spatialId == spatialLayers - 1 ? -1 : INTER_LAYER_SLOT;
    }

    /**
     * Returns the slot the last frame of this spatial layer refreshed for the layer above.
     *
     * @return the slot, or -1 when the frame was dropped
     */
    int lastInterLayerSlot() {
        return lastInterLayerSlot;
    }

    /**
     * Returns whether the last coded frame was a switch frame.
     *
     * @return {@code true} for a switch frame
     */
    public boolean lastSwitchFrame() {
        return lastSwitch;
    }

    /**
     * Returns the frame encoder of this loop, whose reference slots the loops of the other spatial
     * layers take over.
     *
     * @return the frame encoder
     */
    FrameEncoder frameEncoder() {
        return frame;
    }

    /**
     * Sets the order hint of the next frame, which every frame of a temporal unit shares.
     *
     * @param orderHint the order hint
     */
    void orderHint(int orderHint) {
        this.orderHint = orderHint;
    }

    /**
     * Skips a picture of this spatial layer when the temporal unit is dropped: the picture becomes
     * the previous source, the rate control counts a dropped frame and the temporal layer pattern
     * advances.
     *
     * @param picture the picture of the layer's size
     * @param restart whether the temporal unit would have restarted the reference structure
     */
    void skip(Picture picture, boolean restart) {
        lastInterLayerSlot = -1;
        if (restart) {
            frameInPattern = 0;
        }
        var tl = temporalId(frameInPattern);
        rc = layerRc[tl];
        frame.load(picture);
        frame.skip();
        rc.frameTarget(false);
        rc.postDrop();
        for (var l = tl + 1; l < temporalLayers; l++) {
            layerRc[l].updateBuffer(0);
        }
        frameInPattern++;
    }

    /**
     * Returns whether the loop has coded a frame.
     *
     * @return {@code true} once a frame was coded
     */
    boolean started() {
        return started;
    }

    /**
     * Sets a frame's deblocking levels and CDEF strengths from its quantizer, with the models of
     * libaom's real-time mode ({@code LPF_PICK_FROM_Q}, {@code av1_pick_cdef_from_qp}).
     *
     * @param p the frame parameters
     * @param key whether the frame is a key frame
     * @param q the quantizer index
     * @param bitDepth the bit depth of the coded pictures, 8, 10 or 12
     */
    static void filterModel(FrameParams p, boolean key, int q, int bitDepth) {
        var hbdAcq = Quantizer.acQuant(q, 0, (bitDepth - 8) >> 1);
        int lf;
        if (bitDepth == 10) {
            lf = (int) (((long) hbdAcq * 20723 + 4060632 + (1 << 19)) >> 20) - (key ? 4 : 0);
        } else if (bitDepth == 12) {
            lf = (int) (((long) hbdAcq * 20723 + 16242526 + (1 << 21)) >> 22) - (key ? 4 : 0);
        } else if (key) {
            lf = (hbdAcq * 17563 - 421574 + (1 << 17)) >> 18;
        } else {
            lf = (hbdAcq * 12034 + 650707 + (1 << 17)) >> 18;
        }
        var acq = hbdAcq >> (bitDepth - 8);
        lf = Math.clamp(lf, 0, 63);
        p.lfLevelY[0] = lf;
        p.lfLevelY[1] = lf;
        p.lfLevelU = lf;
        p.lfLevelV = lf;
        p.cdefDamping = 3 + (q >> 6);
        float fq = acq;
        int yf1;
        int yf2;
        int uvf1;
        int uvf2;
        if (!key) {
            yf1 = Math.clamp(Math.round(fq * fq * -0.0000023593946f + fq * 0.0068615186f + 0.02709886f), 0, 15);
            yf2 = Math.clamp(Math.round(fq * fq * -0.00000057629734f + fq * 0.0013993345f + 0.03831067f), 0, 3);
            uvf1 = Math.clamp(Math.round(fq * fq * -0.0000007095069f + fq * 0.0034628846f + 0.00887099f), 0, 15);
            uvf2 = Math.clamp(Math.round(fq * fq * 0.00000023874085f + fq * 0.00028223585f + 0.05576307f), 0, 3);
        } else {
            yf1 = Math.clamp(Math.round(fq * fq * 0.0000033731974f + fq * 0.008070594f + 0.0187634f), 0, 15);
            yf2 = Math.clamp(Math.round(fq * fq * 0.0000029167343f + fq * 0.0027798624f + 0.0079405f), 0, 3);
            uvf1 = Math.clamp(Math.round(fq * fq * -0.0000130790995f + fq * 0.012892405f - 0.00748388f), 0, 15);
            uvf2 = Math.clamp(Math.round(fq * fq * 0.0000032651783f + fq * 0.00035520183f + 0.00228092f), 0, 3);
        }
        p.cdefYStrength = yf1 * 4 + yf2;
        p.cdefUvStrength = uvf1 * 4 + uvf2;
    }

    @Override
    public void close() {
        frame.close();
    }

    /**
     * The state of the encoder before a call.
     */
    private final class Checkpoint {
        private int lastTemporalId;

        private long frameInPattern;

        private long pictures;

        private boolean lastSwitch;

        private int lastInterLayerSlot;

        private int framesToKey;

        private int frameInKey;

        private int framesTillGfUpdate;

        private int baselineGfInterval;

        private int framesSinceGolden;

        private int orderHint;

        private boolean started;

        private boolean rateControlLive;

        private boolean lastKey;

        private int lastQindex;

        private boolean resizeKey;

        private final RateControl[] layerRc = {new RateControl(), new RateControl(), new RateControl()};

        /**
         * The rate control of the last temporal layer coded.
         */
        private RateControl rc;

        private CyclicRefresh refresh;

        /**
         * The state of {@link #refresh}, when there is one.
         */
        private CyclicRefresh refreshState;

        private void save() {
            lastTemporalId = Av1RtEncoder.this.lastTemporalId;
            frameInPattern = Av1RtEncoder.this.frameInPattern;
            pictures = Av1RtEncoder.this.pictures;
            lastSwitch = Av1RtEncoder.this.lastSwitch;
            lastInterLayerSlot = Av1RtEncoder.this.lastInterLayerSlot;
            framesToKey = Av1RtEncoder.this.framesToKey;
            frameInKey = Av1RtEncoder.this.frameInKey;
            framesTillGfUpdate = Av1RtEncoder.this.framesTillGfUpdate;
            baselineGfInterval = Av1RtEncoder.this.baselineGfInterval;
            framesSinceGolden = Av1RtEncoder.this.framesSinceGolden;
            orderHint = Av1RtEncoder.this.orderHint;
            started = Av1RtEncoder.this.started;
            rateControlLive = Av1RtEncoder.this.rateControlLive;
            lastKey = Av1RtEncoder.this.lastKey;
            lastQindex = Av1RtEncoder.this.lastQindex;
            resizeKey = Av1RtEncoder.this.resizeKey;
            for (var i = 0; i < temporalLayers; i++) {
                layerRc[i].copyFrom(Av1RtEncoder.this.layerRc[i]);
            }
            rc = Av1RtEncoder.this.rc;
            refresh = Av1RtEncoder.this.refresh;
            if (refresh != null) {
                refreshState = refresh.saveTo(refreshState);
            }
            // the layers of a picture are committed one by one, and given up together
            frame.save(spatialLayers > 1);
        }

        private void restore() {
            Av1RtEncoder.this.lastTemporalId = lastTemporalId;
            Av1RtEncoder.this.frameInPattern = frameInPattern;
            Av1RtEncoder.this.pictures = pictures;
            Av1RtEncoder.this.lastSwitch = lastSwitch;
            Av1RtEncoder.this.lastInterLayerSlot = lastInterLayerSlot;
            Av1RtEncoder.this.framesToKey = framesToKey;
            Av1RtEncoder.this.frameInKey = frameInKey;
            Av1RtEncoder.this.framesTillGfUpdate = framesTillGfUpdate;
            Av1RtEncoder.this.baselineGfInterval = baselineGfInterval;
            Av1RtEncoder.this.framesSinceGolden = framesSinceGolden;
            Av1RtEncoder.this.orderHint = orderHint;
            Av1RtEncoder.this.started = started;
            Av1RtEncoder.this.rateControlLive = rateControlLive;
            Av1RtEncoder.this.lastKey = lastKey;
            Av1RtEncoder.this.lastQindex = lastQindex;
            Av1RtEncoder.this.resizeKey = resizeKey;
            for (var i = 0; i < temporalLayers; i++) {
                Av1RtEncoder.this.layerRc[i].copyFrom(layerRc[i]);
            }
            Av1RtEncoder.this.rc = rc;
            if (refresh != null) {
                refresh.copyFrom(refreshState);
            }
            Av1RtEncoder.this.refresh = refresh;
            frame.restore();
        }
    }
}

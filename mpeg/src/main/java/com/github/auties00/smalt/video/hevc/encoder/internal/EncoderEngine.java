package com.github.auties00.smalt.video.hevc.encoder.internal;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.internal.bits.MsbBitWriter;
import com.github.auties00.smalt.internal.codec.SavedElements;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.internal.task.RowProgress;
import com.github.auties00.smalt.internal.task.Wavefronts;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.PacketFlag;
import com.github.auties00.smalt.track.PacketSideData;
import com.github.auties00.smalt.video.FramePacking;
import com.github.auties00.smalt.video.FrameSideData;
import com.github.auties00.smalt.video.h264.internal.H264BitReader;
import com.github.auties00.smalt.video.hevc.encoder.HevcEncoderOptions;
import com.github.auties00.smalt.video.hevc.internal.CabacTables;
import com.github.auties00.smalt.video.hevc.internal.Deblocker;
import com.github.auties00.smalt.video.hevc.internal.HevcFrame;
import com.github.auties00.smalt.video.hevc.internal.HevcNal;
import com.github.auties00.smalt.video.hevc.internal.HevcPps;
import com.github.auties00.smalt.video.hevc.internal.HevcSliceHeader;
import com.github.auties00.smalt.video.hevc.internal.HevcSps;
import com.github.auties00.smalt.video.hevc.internal.HevcVps;
import com.github.auties00.smalt.video.hevc.internal.PictureHash;
import com.github.auties00.smalt.video.hevc.internal.SaoFilter;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Codes the pictures of one HEVC stream: it orders the frames into groups of B pictures between anchor
 * pictures, chooses every picture's type, reference picture set, reference lists, weights and quantizer, decides
 * and reconstructs its coding tree units, applies the loop filters as a decoder would, writes the slices with one
 * substream per row of coding tree blocks (wavefront parallel processing) or per tile, and assembles the access
 * units.
 *
 * <p>With temporal layers the frames follow the layer pattern of {@link HevcEncoderOptions#temporalLayers()}, each
 * predicted from the latest picture of a lower layer and its NAL units carrying its layer as {@code TemporalId}.
 * With intra refresh each P picture codes a band of rows intra, starting a slice below the rows the cycle has
 * refreshed, and the first picture of each cycle carries a recovery point SEI message. A stream that signals a
 * hypothetical reference decoder starts each access unit with a delimiter and its {@link HrdModel} timing.
 *
 * <p>The pictures are the frames or, for interlaced input, their fields: each frame is split into its two
 * fields, which are coded as consecutive pictures in the field order, the first of them carrying the frame's
 * timestamp and the second the timestamp half the frame's duration later; only a first field becomes an IDR
 * picture.
 *
 * <p>The substreams are decided and coded on the module's shared pool, by up to the configured number of threads:
 * the rows of coding tree blocks as a wavefront, a row starting from the context states its substream starts with
 * and deciding a block once the row above in its slice has decided the block above and to the right of it; the
 * tiles independently. The stream does not depend on the thread count or the scheduling.
 *
 * <p>The reconstruction of every picture equals what a conforming decoder produces from the stream. Instances
 * are not thread-safe except {@link #requestKeyframe()}, {@link #setTargetBitrate(double)} and the
 * counters, which may be called from any thread.
 */
public final class EncoderEngine {
    /**
     * The settings.
     */
    private final EncoderSettings s;

    /**
     * The raw byte sequence payload of the video parameter set.
     */
    private final byte[] vps;

    /**
     * The raw byte sequence payload of the sequence parameter set.
     */
    private final byte[] sps;

    /**
     * The raw byte sequence payload of the picture parameter set.
     */
    private final byte[] pps;

    /**
     * The payload of the prefix SEI message of every IDR access unit, or {@code null}.
     */
    private final byte[] staticSei;

    /**
     * The parsed sequence parameter sets by identifier.
     */
    private final HevcSps[] spsTable = new HevcSps[16];

    /**
     * The parsed picture parameter sets by identifier.
     */
    private final HevcPps[] ppsTable = new HevcPps[64];

    /**
     * The parsed sequence parameter set.
     */
    private final HevcSps parsedSps;

    /**
     * The input converter.
     */
    private final InputConverter input;

    /**
     * The rate controller.
     */
    private final RateController rate;

    /**
     * The pictures not in use.
     */
    private final ArrayDeque<PictureData> pool = new ArrayDeque<>();

    /**
     * The reference pictures kept for later pictures, in coding order.
     */
    private final ArrayList<PictureData> dpb = new ArrayList<>();

    /**
     * The anchor pictures, most recent first, that later anchors may reference.
     */
    private final ArrayList<PictureData> anchors = new ArrayList<>();

    /**
     * The frames waiting for the anchor picture that ends their group, in display order.
     */
    private final ArrayList<Pending> queue = new ArrayList<>();

    /**
     * The complete groups that wait to be coded, in order.
     */
    private final ArrayDeque<Group> groups = new ArrayDeque<>();

    /**
     * The group being coded, one picture per call, or {@code null} between groups.
     */
    private Group group;

    /**
     * The pictures of {@link #group} in coding order, unless it is an IDR picture or has temporal layers.
     */
    private List<Planned> plan;

    /**
     * The pictures that the groups after {@link #group} may reference, its anchor first.
     */
    private List<PictureData> window;

    /**
     * The number of pictures of {@link #group} coded.
     */
    private int groupCoded;

    /**
     * The target bitrates the calls took since the last complete group, as {@link #pendingBitrate} holds them: they
     * apply from the next group on.
     */
    private final ArrayList<Long> takenBitrates = new ArrayList<>();

    /**
     * The pictures the running call no longer needs, which join {@link #pool} when it ends: until then, giving the
     * call up needs them as they are.
     */
    private final ArrayList<PictureData> freed = new ArrayList<>();

    /**
     * The packets of the pictures the running call coded.
     */
    private final ArrayList<Packet> completed = new ArrayList<>();

    /**
     * What the first pass of a two-pass encode records of the pictures the running call coded.
     */
    private final ArrayList<Recorded> recorded = new ArrayList<>();

    /**
     * The row workers not in use; the wavefront participants take one each.
     */
    private final ConcurrentLinkedQueue<RowWorker> workers = new ConcurrentLinkedQueue<>();

    /**
     * The progress of the rows of the wavefront running, in coding tree blocks.
     */
    private final RowProgress progress = new RowProgress();

    /**
     * The next row of the running wavefront that no participant has claimed.
     */
    private final AtomicInteger nextRow = new AtomicInteger();

    /**
     * The part of every participant of a wavefront that analyzes the rows.
     */
    private final Wavefronts.Participant<Aborted> analyzer = index -> participate(true);

    /**
     * The part of every participant of a wavefront that writes the substreams of the rows.
     */
    private final Wavefronts.Participant<Aborted> writer = index -> participate(false);

    /**
     * The participants of the wavefronts.
     */
    private final Wavefronts.Team<Aborted> team = new Wavefronts.Team<>(() -> progress.fail(), Aborted.class);

    /**
     * The operation the calls of this engine form on the module's shared pool.
     */
    private final ParallelBands.Operation operation = new ParallelBands.Operation();

    /**
     * The number of the picture being analyzed or written, which tells a row worker whether it is set up for
     * it.
     */
    private int generation;

    /**
     * The picture being analyzed or written.
     */
    private PictureData current;

    /**
     * The slice index of {@link #current} in its frame's slice tables.
     */
    private int currentSlice;

    /**
     * The padded luma planes of the references of {@link #current}, or {@code null}.
     */
    private short[][][] currentRefPlanes;

    /**
     * The factor of the Lagrange multiplier of {@link #current}.
     */
    private double currentLambdaFactor;

    /**
     * The context initialization type of {@link #current}.
     */
    private int currentInitType;

    /**
     * The escaped substream sizes of the picture being written.
     */
    private final int[] writtenSizes;

    /**
     * The first substream of each slice of the picture being coded and, after the last, the number of
     * substreams; {@link #sliceCount} entries and one more.
     */
    private final int[] sliceFirst;

    /**
     * The number of slices of the picture being coded.
     */
    private int sliceCount;

    /**
     * Whether the loop filters cross the upper boundary of each slice of the picture being coded.
     */
    private final boolean[] sliceLoopFilter;

    /**
     * The slice of each substream of the picture being coded.
     */
    private final int[] substreamSlice;

    /**
     * Whether each substream of the picture being coded continues the wavefront of the row above in its slice,
     * starting from the context states saved after that row's second coding tree block.
     */
    private final boolean[] substreamSyncs;

    /**
     * The parsed slice segment header of each slice of the picture being coded.
     */
    private final HevcSliceHeader[] sliceHeaders;

    /**
     * The hypothetical reference decoder the stream signals, or {@code null}.
     */
    private final HrdModel hrd;

    /**
     * The latest picture of each temporal layer that later pictures may reference, with temporal layers.
     */
    private final PictureData[] layerLatest;

    /**
     * The coding order of the pictures of {@link #layerLatest}.
     */
    private final long[] layerOrder;

    /**
     * The position in the intra refresh cycle of the next P picture.
     */
    private int refreshIndex;

    /**
     * The weighted padded luma planes of the references of the picture being coded, indexed
     * {@code list * 16 + refIdx}, reused from picture to picture.
     */
    private final short[][] weightedPlanes = new short[32][];

    /**
     * The assembler of the access units, reused from picture to picture.
     */
    private final NalWriter nal;

    /**
     * The context states saved after the second coding tree block of each row, {@link CabacTables#COUNT}
     * per row.
     */
    private final byte[] wppStates;

    /**
     * The substream of each row of coding tree blocks.
     */
    private final MsbBitWriter[] substreams;

    /**
     * The deblocking filter.
     */
    private final Deblocker deblocker = new Deblocker();

    /**
     * The sample adaptive offset filter.
     */
    private final SaoFilter saoFilter = new SaoFilter();

    /**
     * The sample adaptive offset decision.
     */
    private final SaoEncoder saoEncoder = new SaoEncoder();

    /**
     * The source luma of the last picture of the previous call, for the complexity of inter pictures; empty for a still
     * picture.
     */
    private final short[] previousSource;

    /**
     * The source luma of the previous picture: {@link #previousSource}, or the plane of a picture of the running call.
     */
    private short[] lastSource;

    /**
     * The SATD scratch.
     */
    private final int[] satdScratch = new int[64];

    /**
     * A flat 8x8 block of the complexity estimate.
     */
    private final short[] flat = new short[64];

    /**
     * {@code QpC} of Table 8-10 for {@code qPi} 30 to 43.
     */
    private static final int[] QPC_TABLE = {29, 30, 31, 32, 33, 33, 34, 34, 35, 35, 36, 36, 37, 37};

    /**
     * The most times a picture that would underflow the buffering verifier is coded again at a coarser
     * quantizer.
     */
    private static final int MAX_RECODES = 4;

    /**
     * The binary logarithm of the denominator of the weights of explicit weighted prediction.
     */
    private static final int WEIGHT_DENOMINATOR = 6;

    /**
     * The presentation timestamps of the submitted frames, by submission index modulo the length.
     */
    private final long[] ptsRing = new long[16];

    /**
     * The number of frames submitted.
     */
    private long submitted;

    /**
     * The recent average of the inter complexities, against which a scene cut stands out.
     */
    private double recentInter;

    /**
     * The number of pictures coded.
     */
    private long coded;

    /**
     * The submission index of the last IDR picture submitted.
     */
    private long idrIndex;

    /**
     * The timestamp of the last submitted frame, or {@link Packet#NO_TIMESTAMP}.
     */
    private long lastPts = Packet.NO_TIMESTAMP;

    /**
     * The decoding timestamp of the last packet, or {@link Packet#NO_TIMESTAMP}.
     */
    private long lastDts = Packet.NO_TIMESTAMP;

    /**
     * The nominal frame duration in time base units, at least 1.
     */
    private final long nominalDuration;

    /**
     * A number unique to every coded picture.
     */
    private int nextId;

    /**
     * The number of keyframe requests received.
     */
    private final AtomicLong keyframeRequests = new AtomicLong();

    /**
     * The number of keyframe requests already honored.
     */
    private long keyframeRequestsSeen;

    /**
     * The raw bits of the target bitrate set for the next frame, or of {@link Double#NaN} when it is unchanged.
     */
    private final AtomicLong pendingBitrate = new AtomicLong(NO_BITRATE);

    /**
     * The raw bits of {@link Double#NaN}, the value of {@link #pendingBitrate} without a change.
     */
    private static final long NO_BITRATE = Double.doubleToRawLongBits(Double.NaN);

    /**
     * The number of pictures coded, for {@link #frameCount()}.
     */
    private volatile long framesEncoded;

    /**
     * The number of IDR pictures coded, for {@link #keyframeCount()}.
     */
    private volatile long keyframesEncoded;

    /**
     * The number of bytes of the packets emitted, for {@link #byteCount()}.
     */
    private volatile long bytesEncoded;

    /**
     * The slice quantizer of the last picture, for {@link #lastQp()}.
     */
    private volatile int lastQp;

    /**
     * The bitrate of the last frame submitted, for {@link #targetBitrate()}.
     */
    private volatile long targetBitrate;

    /**
     * What the running call goes back to when it fails or is interrupted.
     */
    private final Checkpoint checkpoint;

    /**
     * Whether the encoder is closed.
     */
    private boolean closed;

    /**
     * A frame waiting to be coded.
     */
    private static final class Pending {
        PictureData pic;

        /**
         * The submission index of the last IDR picture up to this one.
         */
        long idrIndex;

        long pts;
        long duration;
        double seconds;
        long index;
        long intraComplexity;
        long interComplexity;

        /**
         * The {@code pic_struct} of a field, -1 for a frame.
         */
        int picStruct;

        /**
         * The closed captions of the picture, or {@code null}.
         */
        byte[] captions;

        /**
         * The frame packing arrangement of the picture, or {@code null}.
         */
        FramePacking packing;

        /**
         * The display orientation of the picture, or {@code null}.
         */
        Orientation orientation;

        /**
         * The side data whose distribution metadata the picture carries.
         */
        FrameSideData metadata;

        /**
         * The payload of the picture's own prefix SEI NAL unit, or {@code null}; set when the picture is coded.
         */
        byte[] sei;

        /**
         * Whether the access unit carries the parameter sets; set when the picture is coded.
         */
        boolean parameterSets;

        /**
         * The {@code pic_dpb_output_delay} of a stream that signals a hypothetical reference decoder: the picture
         * periods from the removal of the access unit to the output of its picture; set when the picture is coded.
         */
        int outputDelay;

        /**
         * Records the fields of this entry, for a whole-state checkpoint of the engine.
         *
         * @return puts the entry back to this time; it may be run more than once
         */
        Runnable undo() {
            var pic = this.pic;
            var idrIndex = this.idrIndex;
            var pts = this.pts;
            var duration = this.duration;
            var seconds = this.seconds;
            var index = this.index;
            var intraComplexity = this.intraComplexity;
            var interComplexity = this.interComplexity;
            var picStruct = this.picStruct;
            var captions = this.captions;
            var packing = this.packing;
            var orientation = this.orientation;
            var metadata = this.metadata;
            var sei = this.sei;
            var parameterSets = this.parameterSets;
            var outputDelay = this.outputDelay;
            return () -> {
                this.pic = pic;
                this.idrIndex = idrIndex;
                this.pts = pts;
                this.duration = duration;
                this.seconds = seconds;
                this.index = index;
                this.intraComplexity = intraComplexity;
                this.interComplexity = interComplexity;
                this.picStruct = picStruct;
                this.captions = captions;
                this.packing = packing;
                this.orientation = orientation;
                this.metadata = metadata;
                this.sei = sei;
                this.parameterSets = parameterSets;
                this.outputDelay = outputDelay;
            };
        }
    }

    /**
     * The {@code nal_unit_type} of a Dolby Vision reference processing unit (UNSPEC62).
     */
    private static final int DOLBY_VISION_RPU = 62;

    /**
     * Whether a picture coded so far carried a frame packing arrangement, after which every picture without one
     * carries a cancel message.
     */
    private boolean packingSent;

    /**
     * Whether a picture coded so far carried a display orientation, as {@link #packingSent}.
     */
    private boolean orientationSent;

    /**
     * The field pictures an interlaced frame is split into, or {@code null} for progressive input.
     */
    private final FieldSplitter fields;

    /**
     * Constructs an engine.
     *
     * @param s the settings
     */
    public EncoderEngine(EncoderSettings s) {
        this.s = s;
        this.vps = ParameterSets.vps(s);
        this.sps = ParameterSets.sps(s, !s.lossless);
        this.pps = ParameterSets.pps(s, !s.lossless, s.aq);
        this.staticSei = ParameterSets.staticSei(s.color);
        HevcPps parsedPps;
        try {
            HevcVps.parse(reader(vps, HevcNal.VPS));
            this.parsedSps = HevcSps.parse(reader(sps, HevcNal.SPS));
            parsedPps = HevcPps.parse(reader(pps, HevcNal.PPS));
        } catch (MediaException exception) {
            throw new AssertionError("the encoder wrote parameter sets it cannot parse", exception);
        }
        spsTable[parsedSps.id] = parsedSps;
        ppsTable[parsedPps.id] = parsedPps;
        this.input = new InputConverter(s);
        this.fields = s.interlaced ? new FieldSplitter() : null;
        this.rate = new RateController(s);
        this.hrd = s.hrd ? new HrdModel(s) : null;
        var count = s.substreams.length;
        this.wppStates = new byte[count * CabacTables.COUNT];
        this.writtenSizes = new int[count];
        this.sliceFirst = new int[count + 1];
        this.sliceLoopFilter = new boolean[count];
        this.substreamSlice = new int[count];
        this.substreamSyncs = new boolean[count];
        this.sliceHeaders = new HevcSliceHeader[count];
        this.layerLatest = new PictureData[s.temporalLayers];
        this.layerOrder = new long[s.temporalLayers];
        this.nal = new NalWriter(Math.max(4096, s.codedWidth * s.codedHeight / 16), s.annexB);
        this.substreams = new MsbBitWriter[count];
        for (var i = 0; i < substreams.length; i++) {
            substreams[i] = new MsbBitWriter(1024);
        }
        this.previousSource = new short[s.stillPicture ? 0 : s.codedWidth * s.codedHeight];
        this.lastSource = previousSource;
        this.targetBitrate = Math.round(rate.bitrate());
        this.checkpoint = new Checkpoint();
        var tb = s.timeBase();
        var fr = s.frameRate();
        this.nominalDuration = Math.max(1, Math.round(tb.denominator() * (double) fr.denominator()
                / (tb.numerator() * (double) fr.numerator())));
    }

    /**
     * Returns a reader of a payload the encoder wrote, as a decoder reads it from the NAL unit: escaped, then
     * unescaped.
     *
     * @param payload the raw byte sequence payload
     * @param type the NAL unit type
     * @return the reader, positioned after the NAL unit header
     */
    private static H264BitReader reader(byte[] payload, int type) {
        var unit = NalWriter.unit(type, payload);
        var rbsp = com.github.auties00.smalt.internal.nal.NalUnits.unescape(unit, 2, unit.length - 2);
        var padded = Arrays.copyOf(rbsp, rbsp.length + H264BitReader.PADDING);
        var reader = new H264BitReader();
        reader.init(padded, 0, rbsp.length);
        return reader;
    }

    /**
     * {@return the {@code HEVCDecoderConfigurationRecord} of the stream, a fresh copy}
     */
    public byte[] configurationRecord() {
        return ParameterSets.configurationRecord(s, vps, sps, pps, staticSei);
    }

    /**
     * Requests that the next frame be coded as an IDR picture; may be called from any thread.
     */
    public void requestKeyframe() {
        keyframeRequests.incrementAndGet();
    }

    /**
     * {@return the number of keyframe requests received}
     */
    public long keyframeRequestCount() {
        return keyframeRequests.get();
    }

    /**
     * Changes the target bitrate; may be called from any thread.
     *
     * @param bitsPerSecond the new target
     */
    public void setTargetBitrate(double bitsPerSecond) {
        pendingBitrate.set(Double.doubleToRawLongBits(bitsPerSecond));
    }

    /**
     * {@return the number of frames coded}
     */
    public long frameCount() {
        return framesEncoded;
    }

    /**
     * {@return the number of IDR pictures coded}
     */
    public long keyframeCount() {
        return keyframesEncoded;
    }

    /**
     * {@return the number of bytes produced}
     */
    public long byteCount() {
        return bytesEncoded;
    }

    /**
     * {@return the slice quantizer of the last picture}
     */
    public int lastQp() {
        return lastQp;
    }

    /**
     * {@return the bitrate rate control aims at, 0 for constant quality}
     */
    public long targetBitrate() {
        return targetBitrate;
    }

    /**
     * Takes one frame and codes the next picture due, if any, or the next two when the frame is two field pictures.
     *
     * <p>A group of B pictures is so coded over as many calls as it has pictures, while the frames of the next one
     * arrive, and the engine never holds more than a group. An interrupted call has no effect.
     *
     * <p>The frame's closed captions, frame packing arrangement, display orientation, HDR10+ metadata, active
     * format, bar data and time codes are written as SEI messages of its picture, of both fields for the arrangement
     * and the orientation and of the first field for the others, and its Dolby Vision reference processing unit as
     * the last NAL unit of the first field's access unit. Once a picture carried an arrangement or an orientation,
     * every later picture in decoding order without one carries a message that cancels it.
     *
     * @param picture the picture, exactly the encoder's size
     * @param pts the presentation timestamp, or {@link Packet#NO_TIMESTAMP}
     * @param duration the duration in time base units, or 0 when unknown
     * @param side the frame's side data
     * @param output receives the packets
     * @throws IllegalArgumentException if the picture size differs from the encoder's or, outside real-time
     * mode, the timestamp does not increase
     * @throws IllegalStateException if the encoder is closed or a still picture stream already holds its
     * picture
     * @throws MediaException.Unsupported if the picture has no form the encoder codes
     * @throws InterruptedException if the thread is interrupted
     */
    public void encode(Picture picture, long pts, long duration, FrameSideData side, Consumer<Packet> output)
            throws MediaException.Unsupported, InterruptedException {
        if (closed) {
            throw new IllegalStateException("encoder is closed");
        }
        if (picture.width() != s.inputWidth || picture.height() != s.frameHeight) {
            throw new IllegalArgumentException("picture is " + picture.width() + "x" + picture.height()
                    + ", encoder expects " + s.inputWidth + "x" + s.frameHeight);
        }
        var captions = side.closedCaptions().orElse(null);
        var packing = side.framePacking().orElse(null);
        var orientation = side.orientation().orElse(null);
        perform(() -> {
            if (!s.interlaced) {
                submit(picture, pts, duration, -1, captions, packing, orientation, side, true);
                codeNext();
                return;
            }
            var split = fields.split(picture);
            var first = s.bottomFirst ? 1 : 0;
            // the first field takes half of the frame's duration, rounded down, and the second field the rest
            var firstDuration = duration / 2;
            var secondDuration = duration - firstDuration;
            var secondPts = pts == Packet.NO_TIMESTAMP ? Packet.NO_TIMESTAMP
                    : pts + Math.max(1, duration > 0 ? firstDuration : nominalDuration);
            submit(split[first], pts, firstDuration, first == 0 ? ParameterSets.PIC_STRUCT_TOP
                    : ParameterSets.PIC_STRUCT_BOTTOM, captions, packing, orientation, side, true);
            codeNext();
            submit(split[1 - first], secondPts, secondDuration, first == 0 ? ParameterSets.PIC_STRUCT_BOTTOM
                    : ParameterSets.PIC_STRUCT_TOP, null, packing, orientation, FrameSideData.NONE, false);
            codeNext();
        }, output);
    }

    /**
     * Runs a call of the engine inside its operation: completes what it coded, or goes back to the state before it when
     * it fails or is interrupted.
     *
     * @param <X> the checked exceptions the call throws besides
     * @param call what the call does
     * @param output receives the packets of the pictures it coded
     * @throws X if the call fails
     * @throws InterruptedException if the thread is interrupted
     */
    private <X extends Exception> void perform(ParallelBands.InterruptibleAction<? extends X> call,
                                               Consumer<Packet> output) throws X, InterruptedException {
        try (var _ = ParallelBands.operation(operation)) {
            checkpoint.save();
            var done = false;
            try {
                call.run();
                done = true;
            } finally {
                if (!done) {
                    checkpoint.restore();
                }
            }
            if (lastSource != previousSource) {
                System.arraycopy(lastSource, 0, previousSource, 0, previousSource.length);
                lastSource = previousSource;
            }
            pool.addAll(freed);
            freed.clear();
            for (var picture : recorded) {
                s.passRecorder.record(picture.index(), picture.type(), picture.qp(), picture.bits(), picture.seconds());
            }
            recorded.clear();
            completed.forEach(output);
            completed.clear();
        }
    }

    /**
     * Takes one picture, a frame or a field, and forms the groups it completes.
     *
     * @param picture the picture, exactly the size of the coded pictures
     * @param pts the presentation timestamp, or {@link Packet#NO_TIMESTAMP}
     * @param duration the duration in time base units, or 0 when unknown
     * @param picStruct the {@code pic_struct} of a field, -1 for a frame
     * @param captions the closed captions of the picture, or {@code null}
     * @param packing the frame packing arrangement of the picture, or {@code null}
     * @param orientation the display orientation of the picture, or {@code null}
     * @param metadata the side data whose distribution metadata the picture carries: HDR10+, active format, bar data,
     * time codes and Dolby Vision reference processing unit
     * @param mayBeIdr whether the picture may be an IDR picture: a frame or the first field of a frame
     * @throws MediaException.Unsupported if the picture has no form the encoder codes
     * @throws InterruptedException if the thread is interrupted
     */
    private void submit(Picture picture, long pts, long duration, int picStruct, byte[] captions,
                        FramePacking packing, Orientation orientation, FrameSideData metadata, boolean mayBeIdr)
            throws MediaException.Unsupported, InterruptedException {
        var bitrate = pendingBitrate.getAndSet(NO_BITRATE);
        if (bitrate != NO_BITRATE) {
            takenBitrates.add(bitrate);
            checkpoint.takenBitrate = bitrate;
            targetBitrate = Math.round(Double.longBitsToDouble(bitrate));
        }
        if (s.stillPicture && submitted > 0) {
            throw new IllegalStateException("a " + s.profile() + " stream holds a single picture");
        }
        var previous = lastPts;
        var nominal = false;
        if (pts == Packet.NO_TIMESTAMP) {
            pts = previous == Packet.NO_TIMESTAMP ? 0 : previous + nominalDuration;
        } else if (previous != Packet.NO_TIMESTAMP && pts <= previous) {
            if (!s.options.realtime()) {
                throw new IllegalArgumentException("timestamp " + pts + " does not follow " + previous);
            }
            pts = previous + 1;
            nominal = true;
        }
        lastPts = pts;
        var frame = new Pending();
        frame.pic = take();
        input.convert(picture, frame.pic);
        if (s.weighted) {
            frame.pic.measure();
        }
        frame.pts = pts;
        frame.duration = duration;
        frame.picStruct = picStruct;
        frame.captions = captions;
        frame.packing = packing;
        frame.orientation = orientation;
        frame.metadata = metadata;
        frame.seconds = seconds(pts, duration, previous, nominal);
        frame.index = submitted;
        ptsRing[(int) (submitted % ptsRing.length)] = pts;
        frame.intraComplexity = complexity(frame.pic.sourceY, null);
        frame.interComplexity = submitted == 0 ? frame.intraComplexity
                : complexity(frame.pic.sourceY, lastSource);
        if (!s.stillPicture) {
            lastSource = frame.pic.sourceY;
        }
        var requested = false;
        if (mayBeIdr) {
            var requests = keyframeRequests.get();
            requested = requests != keyframeRequestsSeen;
            keyframeRequestsSeen = requests;
        }
        var sinceIdr = submitted - idrIndex;
        // intra refresh replaces the IDR pictures of scene cuts
        var cut = !s.stillPicture && s.refreshPictures == 0 && sinceIdr >= 8
                && frame.interComplexity > 0.9 * frame.intraComplexity && recentInter > 0
                && frame.interComplexity > 2.5 * recentInter;
        var idr = mayBeIdr && (submitted == 0 || requested || (s.keyframeInterval > 0
                && sinceIdr >= s.keyframeInterval) || cut);
        recentInter = submitted == 0 || idr ? frame.interComplexity
                : 0.7 * recentInter + 0.3 * frame.interComplexity;
        submitted++;
        if (idr) {
            closeGroup(false);
            idrIndex = frame.index;
        }
        frame.idrIndex = idrIndex;
        queue.add(frame);
        if (idr || queue.size() > s.bFrames) {
            closeGroup(idr);
        }
    }

    /**
     * Makes a group of the held frames, if any, which is coded after the groups before it.
     *
     * @param idr whether the group is an IDR picture
     */
    private void closeGroup(boolean idr) {
        if (!queue.isEmpty()) {
            groups.add(new Group(List.copyOf(queue), idr, List.copyOf(takenBitrates)));
            queue.clear();
            takenBitrates.clear();
        }
    }

    /**
     * Codes the next picture still held, the frames of an incomplete group as a group of their own. An interrupted call
     * has no effect.
     *
     * @param output receives the packet
     * @return whether a picture was coded, {@code false} when none is left
     * @throws InterruptedException if the thread is interrupted
     */
    public boolean finish(Consumer<Packet> output) throws InterruptedException {
        if (closed || queue.isEmpty() && groups.isEmpty() && group == null) {
            return false;
        }
        perform(() -> {
            closeGroup(false);
            codeNext();
        }, output);
        return true;
    }

    /**
     * Records the whole state for a writer that takes a finish back, apart from the slot of the per-call checkpoint:
     * the restore may run more than once. Besides what that slot holds it covers the counters, the planned groups and
     * the entries of the pictures held.
     *
     * <p>No picture needs a copy: a finish loads no picture from the pool, so the references keep their samples, and
     * the held pictures it codes are coded afresh from their source after the restore, as after an interrupted call.
     * A finish takes no key frame request and no target bitrate, so those are not here.
     *
     * @return puts the state back
     */
    public Runnable checkpoint() {
        // the wavefront generation and the picture identifiers only grow: the workers and the slices tell pictures
        // apart by them, so they are not taken back
        var group = this.group;
        var groupCoded = this.groupCoded;
        var current = this.current;
        var currentSlice = this.currentSlice;
        var currentRefPlanes = this.currentRefPlanes;
        var currentLambdaFactor = this.currentLambdaFactor;
        var currentInitType = this.currentInitType;
        var sliceCount = this.sliceCount;
        var refreshIndex = this.refreshIndex;
        var lastSource = this.lastSource;
        var submitted = this.submitted;
        var recentInter = this.recentInter;
        var coded = this.coded;
        var idrIndex = this.idrIndex;
        var lastPts = this.lastPts;
        var lastDts = this.lastDts;
        var keyframeRequestsSeen = this.keyframeRequestsSeen;
        var framesEncoded = this.framesEncoded;
        var keyframesEncoded = this.keyframesEncoded;
        var bytesEncoded = this.bytesEncoded;
        var lastQp = this.lastQp;
        var targetBitrate = this.targetBitrate;
        var packingSent = this.packingSent;
        var orientationSent = this.orientationSent;
        var pool = new ArrayDeque<>(this.pool);
        var dpb = new ArrayList<>(this.dpb);
        var anchors = new ArrayList<>(this.anchors);
        var queue = new ArrayList<>(this.queue);
        var groups = new ArrayDeque<>(this.groups);
        var takenBitrates = new ArrayList<>(this.takenBitrates);
        var plan = this.plan == null ? null : new ArrayList<>(this.plan);
        var window = this.window == null ? null : new ArrayList<>(this.window);
        var layerLatest = this.layerLatest.clone();
        var layerOrder = this.layerOrder.clone();
        var previousSource = this.previousSource.clone();
        var ptsRing = this.ptsRing.clone();
        var rateState = new RateController(this.s);
        rateState.copyFrom(this.rate);
        var hrdState = this.hrd == null ? null : new HrdModel(this.s);
        if (hrdState != null) {
            hrdState.copyFrom(this.hrd);
        }
        var held = new ArrayList<Pending>();
        for (var frame : this.queue) {
            keep(frame, held);
        }
        for (var waiting : this.groups) {
            for (var frame : waiting.frames()) {
                keep(frame, held);
            }
        }
        if (this.group != null) {
            for (var frame : this.group.frames()) {
                keep(frame, held);
            }
        }
        if (this.plan != null) {
            for (var planned : this.plan) {
                keep(planned.frame(), held);
            }
        }
        var entries = new Runnable[held.size()];
        for (var i = 0; i < entries.length; i++) {
            entries[i] = held.get(i).undo();
        }
        return () -> {
            this.group = group;
            this.groupCoded = groupCoded;
            this.current = current;
            this.currentSlice = currentSlice;
            this.currentRefPlanes = currentRefPlanes;
            this.currentLambdaFactor = currentLambdaFactor;
            this.currentInitType = currentInitType;
            this.sliceCount = sliceCount;
            this.refreshIndex = refreshIndex;
            this.lastSource = lastSource;
            this.submitted = submitted;
            this.recentInter = recentInter;
            this.coded = coded;
            this.idrIndex = idrIndex;
            this.lastPts = lastPts;
            this.lastDts = lastDts;
            this.keyframeRequestsSeen = keyframeRequestsSeen;
            this.framesEncoded = framesEncoded;
            this.keyframesEncoded = keyframesEncoded;
            this.bytesEncoded = bytesEncoded;
            this.lastQp = lastQp;
            this.targetBitrate = targetBitrate;
            this.packingSent = packingSent;
            this.orientationSent = orientationSent;
            this.pool.clear();
            this.pool.addAll(pool);
            this.dpb.clear();
            this.dpb.addAll(dpb);
            this.anchors.clear();
            this.anchors.addAll(anchors);
            this.queue.clear();
            this.queue.addAll(queue);
            this.groups.clear();
            this.groups.addAll(groups);
            this.takenBitrates.clear();
            this.takenBitrates.addAll(takenBitrates);
            this.plan = plan == null ? null : new ArrayList<>(plan);
            this.window = window == null ? null : new ArrayList<>(window);
            System.arraycopy(layerLatest, 0, this.layerLatest, 0, layerLatest.length);
            System.arraycopy(layerOrder, 0, this.layerOrder, 0, layerOrder.length);
            System.arraycopy(previousSource, 0, this.previousSource, 0, previousSource.length);
            System.arraycopy(ptsRing, 0, this.ptsRing, 0, ptsRing.length);
            this.rate.copyFrom(rateState);
            if (hrdState != null) {
                this.hrd.copyFrom(hrdState);
            }
            for (var entry : entries) {
                entry.run();
            }
            freed.clear();
            completed.clear();
            recorded.clear();
            nal.discard();
        };
    }

    /**
     * Adds a held picture to the entries of a checkpoint, once.
     *
     * @param frame the entry of the picture
     * @param held the entries so far
     */
    private static void keep(Pending frame, List<Pending> held) {
        for (var entry : held) {
            if (entry == frame) {
                return;
            }
        }
        held.add(frame);
    }

    /**
     * Releases the pictures; the engine cannot be used afterwards.
     */
    public void close() {
        closed = true;
        queue.clear();
        groups.clear();
        group = null;
        plan = null;
        window = null;
        dpb.clear();
        anchors.clear();
        pool.clear();
        checkpoint.clear();
        workers.clear();
        current = null;
    }

    /**
     * Returns a picture from the pool, allocating one when it is empty.
     *
     * @return the picture
     */
    private PictureData take() {
        var picture = pool.poll();
        return picture != null ? picture : new PictureData(s, parsedSps);
    }

    /**
     * Returns the duration of a frame in seconds.
     *
     * @param pts the frame's timestamp
     * @param duration the frame's duration in time base units, or 0
     * @param previous the previous frame's timestamp, or {@link Packet#NO_TIMESTAMP}
     * @param nominal whether the timestamp was replaced
     * @return the duration, from one thousandth of a second to ten seconds
     */
    private double seconds(long pts, long duration, long previous, boolean nominal) {
        var tb = s.timeBase().toDouble();
        double seconds;
        if (duration > 0) {
            seconds = duration * tb;
        } else if (!nominal && previous != Packet.NO_TIMESTAMP) {
            seconds = (pts - previous) * tb;
        } else {
            seconds = 1 / s.frameRate().toDouble();
        }
        return Math.clamp(seconds, 0.001, 10);
    }

    /**
     * Returns the complexity of a source luma plane: the sum over its 8x8 blocks of the Hadamard differences
     * against the block's mean or, for an inter estimate, the smaller of that and the differences against
     * the previous frame.
     *
     * @param plane the luma plane
     * @param previous the previous frame's luma plane, or {@code null} for the intra complexity
     * @return the complexity
     * @throws InterruptedException if the thread is interrupted
     */
    private long complexity(short[] plane, short[] previous) throws InterruptedException {
        var w = s.codedWidth;
        long total = 0;
        var flat = this.flat;
        for (var y = 0; y + 8 <= s.codedHeight; y += 8) {
            if ((y & 63) == 0) {
                ParallelBands.checkStop();
            }
            for (var x = 0; x + 8 <= w; x += 8) {
                var sum = 0;
                for (var j = 0; j < 8; j++) {
                    for (var i = 0; i < 8; i++) {
                        sum += plane[(y + j) * w + x + i];
                    }
                }
                Arrays.fill(flat, (short) ((sum + 32) >> 6));
                var intra = Distortion.satd(plane, y * w + x, w, flat, 0, 8, 8, 8, satdScratch);
                if (previous != null) {
                    var inter = Distortion.satd(plane, y * w + x, w, previous, y * w + x, w, 8, 8, satdScratch);
                    total += Math.min(intra, inter);
                } else {
                    total += intra;
                }
            }
        }
        return Math.max(1, total);
    }

    /**
     * The frames coded together: an IDR picture, or the frames after an anchor picture up to the next one.
     *
     * @param frames the frames in display order, the anchor last
     * @param idr whether the group is an IDR picture
     * @param bitrates the target bitrates to apply, in order, before the group is coded
     */
    private record Group(List<Pending> frames, boolean idr, List<Long> bitrates) {
    }

    /**
     * What the first pass of a two-pass encode records of a coded picture.
     */
    private record Recorded(long index, int type, int qp, long bits, double seconds) {
    }

    /**
     * Codes the next picture of the group being coded, or the first of the next complete group, if any: the last frame
     * of the group as a P picture, then the others as B pictures between the previous anchor picture and it.
     *
     * @throws InterruptedException if the thread is interrupted
     */
    private void codeNext() throws InterruptedException {
        if (group == null) {
            group = groups.poll();
            if (group == null) {
                return;
            }
            for (var bitrate : group.bitrates()) {
                rate.setBitrate(Double.longBitsToDouble(bitrate));
            }
            groupCoded = 0;
            if (!group.idr() && s.temporalLayers == 1) {
                planGroup(group.frames());
            }
        }
        var frames = group.frames();
        if (group.idr()) {
            codeIntra(frames.getFirst());
        } else if (s.temporalLayers > 1) {
            codeLayered(frames.get(groupCoded));
        } else {
            codePlanned(groupCoded);
        }
        groupCoded++;
        if (groupCoded == frames.size()) {
            group = null;
            plan = null;
            window = null;
        }
    }

    /**
     * Plans the pictures of a group in coding order.
     *
     * @param frames the frames of the group in display order
     */
    private void planGroup(List<Pending> frames) {
        var anchor = frames.getLast();
        var l0 = List.copyOf(anchors.subList(0, Math.min(s.references, anchors.size())));
        plan = new ArrayList<>();
        plan.add(new Planned(anchor, RateController.PREDICTED, 0, l0, List.of(), true));
        pyramid(frames, -1, frames.size() - 1, anchors.getFirst(), anchor.pic, 1, plan);
        window = new ArrayList<>();
        window.add(anchor.pic);
        window.addAll(anchors.subList(0, Math.min(s.references - 1, anchors.size())));
    }

    /**
     * Codes a picture of the planned group.
     *
     * @param k its place in coding order
     * @throws InterruptedException if the thread is interrupted
     */
    private void codePlanned(int k) throws InterruptedException {
        var entry = plan.get(k);
        var needed = new ArrayList<>(k == 0 ? entry.l0() : window);
        for (var j = k; j < plan.size(); j++) {
            for (var ref : plan.get(j).refs()) {
                if (!needed.contains(ref)) {
                    needed.add(ref);
                }
            }
        }
        if (k == 0) {
            // the previous anchor and the window of later anchors stay for the B pictures and later groups
            var previousAnchor = anchors.getFirst();
            if (!needed.contains(previousAnchor)) {
                needed.add(previousAnchor);
            }
        }
        needed.remove(entry.frame().pic);
        needed.removeIf(ref -> !dpb.contains(ref));
        codeInter(entry, needed);
        if (k == 0) {
            anchors.addFirst(entry.frame().pic);
            while (anchors.size() > Math.max(1, s.references)) {
                anchors.removeLast();
            }
        }
        if (k == plan.size() - 1) {
            dpb.removeIf(p -> {
                var keep = anchors.contains(p);
                if (!keep) {
                    freed.add(p);
                }
                return !keep;
            });
        }
    }

    /**
     * Codes a P picture of a stream of temporal layers (one frame per group): a picture of layer {@code t} above 0
     * is predicted from the latest picture of a lower layer, one of layer 0 from the latest picture of layer 0, and
     * the reference picture set keeps the latest picture of each layer below {@code t}, or of layer 0, which are the
     * only pictures later pictures reference.
     *
     * @param frame the frame to code, with its metadata
     * @throws InterruptedException if the thread is interrupted
     */
    private void codeLayered(Pending frame) throws InterruptedException {
        var layers = s.temporalLayers;
        var period = 1 << (layers - 1);
        var position = (int) ((frame.index - frame.idrIndex) % period);
        var layer = position == 0 ? 0 : layers - 1 - Integer.numberOfTrailingZeros(position);
        PictureData reference = null;
        var order = -1L;
        for (var l = 0; l < Math.max(1, layer); l++) {
            if (layerLatest[l] != null && layerOrder[l] > order) {
                reference = layerLatest[l];
                order = layerOrder[l];
            }
        }
        var keep = new ArrayList<PictureData>();
        for (var l = 0; l < Math.max(1, layer); l++) {
            if (layerLatest[l] != null && layerLatest[l] != reference) {
                keep.add(layerLatest[l]);
            }
        }
        var referenced = layer < layers - 1;
        var qp = rate.pictureQp(RateController.PREDICTED, 0, frame.interComplexity, frame.seconds, frame.index);
        var offset = 2 * layer;
        qp = Math.min(s.options.maxQuantizer(), qp + offset);
        codePicture(frame, HevcSliceHeader.P, referenced ? HevcNal.TRAIL_R : HevcNal.TRAIL_N, List.of(reference),
                List.of(), keep, referenced, qp, offset, 0.578, RateController.PREDICTED, layer);
        for (var l = layer + 1; l < layers; l++) {
            layerLatest[l] = null;
        }
        if (referenced) {
            layerLatest[layer] = frame.pic;
            layerOrder[layer] = coded - 1;
        } else {
            freed.add(frame.pic);
        }
        dpb.removeIf(p -> {
            var kept = false;
            for (var latest : layerLatest) {
                kept |= latest == p;
            }
            if (!kept) {
                freed.add(p);
            }
            return !kept;
        });
    }

    /**
     * A picture of a group with its coding parameters.
     *
     * @param frame the frame and its timing
     * @param type the picture type of the rate control
     * @param depth the pyramid depth of a B picture
     * @param l0 the list 0 references, closest first
     * @param l1 the list 1 references, closest first
     * @param reference whether later pictures reference it
     */
    private record Planned(Pending frame, int type, int depth, List<PictureData> l0, List<PictureData> l1,
                           boolean reference) {
        /**
         * {@return the references of both lists}
         */
        List<PictureData> refs() {
            var all = new ArrayList<>(l0);
            for (var ref : l1) {
                if (!all.contains(ref)) {
                    all.add(ref);
                }
            }
            return all;
        }
    }

    /**
     * Plans the B pictures between two coded pictures of a group, the middle one first.
     *
     * @param group the group's frames in display order
     * @param lo the index in {@code group} of the lower reference, -1 for the previous anchor
     * @param hi the index in {@code group} of the upper reference
     * @param low the lower reference picture
     * @param high the upper reference picture
     * @param depth the pyramid depth of the pictures planned
     * @param plan receives the pictures in coding order
     */
    private void pyramid(List<Pending> group, int lo, int hi, PictureData low, PictureData high, int depth,
                         List<Planned> plan) {
        if (hi - lo < 2) {
            return;
        }
        var mid = (lo + hi) >>> 1;
        if (lo < 0) {
            mid = (hi - 1) / 2;
        }
        var frame = group.get(mid);
        var reference = mid - lo >= 2 || hi - mid >= 2;
        plan.add(new Planned(frame, RateController.BIPREDICTED, depth, List.of(low), List.of(high), reference));
        pyramid(group, lo, mid, low, frame.pic, depth + 1, plan);
        pyramid(group, mid, hi, frame.pic, high, depth + 1, plan);
    }

    /**
     * Codes an IDR picture, which empties the decoded picture buffer.
     *
     * @param frame the frame and its timing
     * @throws InterruptedException if the thread is interrupted
     */
    private void codeIntra(Pending frame) throws InterruptedException {
        freed.addAll(dpb);
        dpb.clear();
        anchors.clear();
        Arrays.fill(layerLatest, null);
        refreshIndex = 0;
        var qp = rate.pictureQp(RateController.INTRA, 0, frame.intraComplexity, frame.seconds, frame.index);
        // the intra Lagrange multiplier factor of HM's TEncSlice::initEncSlice
        var factor = 0.57 * (1.0 - Math.clamp(0.05 * s.bFrames, 0.0, 0.5));
        codePicture(frame, HevcSliceHeader.I, HevcNal.IDR_W_RADL, List.of(), List.of(), List.of(), true, qp, 0, factor,
                RateController.INTRA, 0);
        anchors.addFirst(frame.pic);
        layerLatest[0] = frame.pic;
        layerOrder[0] = coded - 1;
    }

    /**
     * Codes a P or B picture of a group.
     *
     * @param entry the planned picture
     * @param keep the pictures its reference picture set keeps
     * @throws InterruptedException if the thread is interrupted
     */
    private void codeInter(Planned entry, List<PictureData> keep) throws InterruptedException {
        var frame = entry.frame();
        var complexity = frame.interComplexity;
        var qp = rate.pictureQp(entry.type(), entry.depth(), complexity, frame.seconds, frame.index);
        // the QPFactor values of the HM configurations: 0.578 for P pictures, 0.4624 and 0.68 for the inner and
        // the deepest B pictures of the hierarchy
        var factor = entry.type() == RateController.PREDICTED ? 0.578 : entry.reference() ? 0.4624 : 0.68;
        var sliceType = entry.type() == RateController.PREDICTED ? HevcSliceHeader.P : HevcSliceHeader.B;
        var nalType = entry.reference() ? HevcNal.TRAIL_R : HevcNal.TRAIL_N;
        codePicture(frame, sliceType, nalType, entry.l0(), entry.l1(), keep, entry.reference(), qp, 0, factor,
                entry.type(), 0);
        if (!entry.reference()) {
            freed.add(frame.pic);
        }
    }

    /**
     * Codes one picture and adds its packet to those of the call.
     *
     * <p>A picture that would underflow the buffering verifier is coded again at a coarser quantizer, up to
     * {@link #MAX_RECODES} times or until the quantizer reaches the largest of the window; one that would arrive
     * after its removal time at the hypothetical reference decoder the stream signals, until it arrives in time or
     * the quantizer reaches the largest of the window.
     *
     * @param frame the frame and its timing
     * @param sliceType the slice type
     * @param nalType the NAL unit type
     * @param l0 the list 0 references, closest first
     * @param l1 the list 1 references, closest first
     * @param keep the pictures the reference picture set keeps, besides the references
     * @param reference whether later pictures reference this one
     * @param qp the slice quantizer rate control chose, with the offset of the temporal layer
     * @param offset the quantizer offset of the picture's temporal layer
     * @param lambdaFactor the factor of the Lagrange multiplier
     * @param type the picture type of the rate control
     * @param temporalId the picture's {@code TemporalId}
     * @throws InterruptedException if the thread is interrupted
     */
    private void codePicture(Pending frame, int sliceType, int nalType, List<PictureData> l0, List<PictureData> l1,
                             List<PictureData> keep, boolean reference, int qp, int offset, double lambdaFactor,
                             int type, int temporalId) throws InterruptedException {
        var d = frame.pic;
        var f = d.frame;
        var irap = HevcNal.isIrap(nalType);
        var recovery = -1;
        d.refreshStart = -1;
        if (s.refreshPictures > 0 && !irap) {
            // the band of this picture, and the rows of the previous picture its cycle refreshed
            var k = refreshIndex;
            d.refreshStart = k * s.refreshRows;
            d.refreshEnd = Math.min(s.heightInCtbs, (k + 1) * s.refreshRows);
            d.referenceClean = Math.min(s.codedHeight, d.refreshStart << s.log2CtbSize);
            recovery = k == 0 ? s.refreshPictures - 1 : -1;
            refreshIndex = (k + 1) % s.refreshPictures;
        }
        frame.sei = ParameterSets.pictureSei(hrd != null ? -1 : frame.picStruct, recovery, frame.captions,
                frame.packing, packingSent, frame.orientation, orientationSent, frame.metadata);
        packingSent |= frame.packing != null;
        orientationSent |= frame.orientation != null;
        // the parameter sets travel with IRAP access units in the byte stream format, and with recovery points
        frame.parameterSets = s.annexB && (irap || recovery >= 0) || hrd != null && irap;
        var limit = Long.MAX_VALUE;
        if (hrd != null) {
            limit = hrd.begin(irap);
            frame.outputDelay = (int) (frame.index + s.maxNumReorder - coded);
        }
        var max = s.options.maxQuantizer();
        for (var attempt = 0; ; attempt++) {
            assemble(frame, sliceType, nalType, l0, l1, keep, qp, lambdaFactor, temporalId);
            var bits = 8L * nal.size();
            var late = bits > limit;
            // the hypothetical reference decoder's removal time binds up to the largest quantizer of the window
            if (qp >= max || !late && (attempt >= MAX_RECODES || !rate.overflows(bits))) {
                break;
            }
            var next = rate.overflows(bits) ? rate.recodeQp(qp, bits) : qp + 1;
            if (late) {
                next = Math.max(next, qp + (int) Math.max(1,
                        Math.ceil(6 * StrictMath.log(bits / (0.95 * limit)) / StrictMath.log(2))));
            }
            qp = Math.min(max, next);
            nal.discard();
        }
        if (hrd != null) {
            hrd.end(hrd.appendFiller(nal));
        }
        var data = nal.take();
        if (reference) {
            d.paddedY = MotionSearch.pad(f.y, s.codedWidth, s.codedHeight, d.paddedY);
            dpb.add(d);
        }
        rate.update(type, qp, offset, 8L * data.length, type == RateController.INTRA ? frame.intraComplexity
                : frame.interComplexity, frame.seconds, frame.index);
        if (s.passRecorder != null) {
            recorded.add(new Recorded(frame.index, type, qp - offset, 8L * data.length, frame.seconds));
        }
        var dts = frame.pts;
        if (s.maxNumReorder > 0) {
            // the timestamp of the frame maxNumReorder places earlier in display order, which no picture coded
            // this far follows by more than maxNumReorder places, so it never exceeds this picture's timestamp
            var lead = coded - s.maxNumReorder;
            var leadPts = lead >= 0 ? ptsRing[(int) (lead % ptsRing.length)] : ptsRing[0] + lead * nominalDuration;
            dts = Math.min(frame.pts, leadPts);
        }
        if (lastDts != Packet.NO_TIMESTAMP && dts <= lastDts) {
            dts = lastDts + 1;
        }
        lastDts = dts;
        coded++;
        framesEncoded++;
        bytesEncoded += data.length;
        lastQp = qp;
        if (irap) {
            keyframesEncoded++;
        }
        var flags = irap ? EnumSet.of(PacketFlag.KEY)
                : reference ? EnumSet.noneOf(PacketFlag.class) : EnumSet.of(PacketFlag.DISCARDABLE);
        var packetDuration = frame.duration > 0 ? frame.duration : nominalDuration;
        completed.add(new Packet(0, data, frame.pts, dts, packetDuration, flags, PacketSideData.NONE));
    }

    /**
     * Codes one picture at a quantizer, reconstructs and filters it, and writes its access unit into
     * {@link #nal}.
     *
     * @param frame the frame and its timing
     * @param sliceType the slice type
     * @param nalType the NAL unit type
     * @param l0 the list 0 references, closest first
     * @param l1 the list 1 references, closest first
     * @param keep the pictures the reference picture set keeps, besides the references
     * @param qp the slice quantizer
     * @param lambdaFactor the factor of the Lagrange multiplier
     * @param temporalId the picture's {@code TemporalId}
     */
    private void assemble(Pending frame, int sliceType, int nalType, List<PictureData> l0, List<PictureData> l1,
                          List<PictureData> keep, int qp, double lambdaFactor, int temporalId)
                                  throws InterruptedException {
        var d = frame.pic;
        d.reset();
        var poc = (int) (frame.index - frame.idrIndex);
        var f = d.frame;
        f.poc = poc;
        f.outputPoc = poc;
        f.id = nextId++;
        var p = d.params;
        p.nalType = nalType;
        p.sliceType = sliceType;
        p.poc = poc;
        p.negativeCount = 0;
        p.positiveCount = 0;
        var negatives = new ArrayList<PictureData>();
        var positives = new ArrayList<PictureData>();
        var all = new ArrayList<PictureData>(keep);
        for (var ref : l0) {
            if (!all.contains(ref)) {
                all.add(ref);
            }
        }
        for (var ref : l1) {
            if (!all.contains(ref)) {
                all.add(ref);
            }
        }
        for (var ref : all) {
            (ref.frame.poc < poc ? negatives : positives).add(ref);
        }
        negatives.sort((a, b) -> Integer.compare(b.frame.poc, a.frame.poc));
        positives.sort((a, b) -> Integer.compare(a.frame.poc, b.frame.poc));
        for (var ref : negatives) {
            p.negativeDelta[p.negativeCount] = poc - ref.frame.poc;
            p.negativeUsed[p.negativeCount] = l0.contains(ref) || l1.contains(ref);
            p.negativeCount++;
        }
        for (var ref : positives) {
            p.positiveDelta[p.positiveCount] = ref.frame.poc - poc;
            p.positiveUsed[p.positiveCount] = l0.contains(ref) || l1.contains(ref);
            p.positiveCount++;
        }
        p.temporalMvp = !s.stillPicture;
        p.saoEnabled = !s.lossless;
        p.saoLuma = p.saoEnabled;
        p.saoChroma = p.saoEnabled;
        p.numRefIdx[0] = l0.size();
        p.numRefIdx[1] = sliceType == HevcSliceHeader.B ? l1.size() : 0;
        p.collocatedFromL0 = sliceType != HevcSliceHeader.B;
        p.collocatedRefIdx = 0;
        p.maxNumMergeCand = 5;
        p.sliceQp = qp;
        if (s.weighted && sliceType != HevcSliceHeader.I) {
            estimateWeights(d, l0, 0);
            if (sliceType == HevcSliceHeader.B) {
                estimateWeights(d, l1, 1);
            }
        }
        layoutSlices(d);
        for (var i = 0; i < sliceCount; i++) {
            p.address = s.substreams[sliceFirst[i]][0];
            p.loopFilterAcrossSlices = sliceLoopFilter[i];
            var slice = parseHeader(SliceHeaderWriter.write(s, p, null), nalType, temporalId);
            try {
                slice.pps.activate(slice.sps);
            } catch (MediaException.Malformed exception) {
                throw new AssertionError("the encoder's parameter sets activate together", exception);
            }
            sliceHeaders[i] = slice;
            for (var unit = sliceFirst[i]; unit < sliceFirst[i + 1]; unit++) {
                for (var ctb : s.substreams[unit]) {
                    d.pic.ctbHeader[ctb] = slice;
                    d.pic.ctbSliceAddr[ctb] = p.address;
                }
            }
        }
        var header = sliceHeaders[0];
        d.header = header;
        HevcFrame[][] refList = null;
        short[][][] refPlanes = null;
        if (sliceType != HevcSliceHeader.I) {
            refList = new HevcFrame[2][16];
            refPlanes = new short[2][16][];
            for (var list = 0; list < 2; list++) {
                var refs = list == 0 ? l0 : l1;
                for (var i = 0; i < header.numRefIdx[list]; i++) {
                    refList[list][i] = refs.get(i).frame;
                    refPlanes[list][i] = weightedPlane(refs.get(i), header, list, i);
                }
            }
        }
        d.refList = refList;
        var pocs = new int[32];
        var longTerm = new boolean[32];
        var ids = new int[32];
        Arrays.fill(ids, -1);
        if (refList != null) {
            for (var list = 0; list < 2; list++) {
                for (var i = 0; i < header.numRefIdx[list]; i++) {
                    pocs[list * 16 + i] = refList[list][i].poc;
                    ids[list * 16 + i] = refList[list][i].id;
                }
            }
        }
        var sliceIndex = f.addSlice(pocs, longTerm, ids);
        if (s.aq) {
            quantizers(d, qp);
        }
        analyze(d, sliceIndex, refPlanes, lambdaFactor);
        if (!s.lossless) {
            for (var row = 0; row < s.heightInCtbs; row++) {
                ParallelBands.checkStop();
                deblocker.filterRows(f, d.pic, row, row + 1);
            }
            var lambda = lambdaFactor * StrictMath.pow(2.0, (qp + 6 * (s.bitDepth - 8) - 12) / 3.0);
            var chromaLambda = lambda / chromaWeight(qp);
            var used = saoEncoder.decide(d, lambda, chromaLambda);
            for (var i = 0; i < sliceCount; i++) {
                sliceHeaders[i].saoLuma = (used & 1) != 0;
                sliceHeaders[i].saoChroma = (used & 2) != 0;
            }
            p.saoLuma = header.saoLuma;
            p.saoChroma = header.saoChroma;
            if (used != 0) {
                for (var line = 0; line < f.height; line += 1 << s.log2CtbSize) {
                    ParallelBands.checkStop();
                    saoFilter.filterLines(f, d.pic, line, Math.min(f.height, line + (1 << s.log2CtbSize)), false);
                }
            }
        }
        var sizes = writeSlice(d);
        var irap = HevcNal.isIrap(nalType);
        if (hrd != null) {
            hrd.appendDelimiter(nal);
        }
        if (frame.parameterSets) {
            nal.append(HevcNal.VPS, 0, vps);
            nal.append(HevcNal.SPS, 0, sps);
            nal.append(HevcNal.PPS, 0, pps);
        }
        if (hrd != null) {
            hrd.appendTiming(nal, frame.outputDelay, frame.picStruct);
        }
        if (irap && staticSei != null) {
            nal.append(HevcNal.PREFIX_SEI, temporalId, staticSei);
        }
        if (frame.sei != null) {
            nal.append(HevcNal.PREFIX_SEI, temporalId, frame.sei);
        }
        for (var i = 0; i < sliceCount; i++) {
            p.address = s.substreams[sliceFirst[i]][0];
            p.loopFilterAcrossSlices = sliceLoopFilter[i];
            var headerBytes = SliceHeaderWriter.write(s, p, Arrays.copyOfRange(sizes, sliceFirst[i],
                    sliceFirst[i + 1]));
            nal.begin(nalType, temporalId);
            nal.write(headerBytes, 0, headerBytes.length);
            for (var unit = sliceFirst[i]; unit < sliceFirst[i + 1]; unit++) {
                nal.write(substreams[unit].array(), 0, substreams[unit].size());
            }
            nal.end();
        }
        if (s.hashType >= 0) {
            nal.append(HevcNal.SUFFIX_SEI, temporalId, ParameterSets.pictureHashSei(s.hashType,
                    PictureHash.compute(f, parsedSps, s.hashType)));
        }
        var rpu = frame.metadata.dolbyVisionRpu().orElse(null);
        if (rpu != null) {
            // ETSI GS CCM 001: the unit of type 62 with nuh_layer_id 0 and TemporalId 0 ends the access unit
            nal.append(DOLBY_VISION_RPU, 0, rpu);
        }
    }

    /**
     * Divides the picture into slices: the slices of the settings and, in a picture of an intra refresh cycle, a
     * slice that starts below the rows the cycle has refreshed and whose loop filters do not cross its upper
     * boundary; then decides which substreams continue the wavefront of the row above.
     *
     * @param d the picture, whose intra refresh band is set
     */
    private void layoutSlices(PictureData d) {
        var count = s.substreams.length;
        var boundary = d.refreshStart >= 0 && d.refreshEnd < s.heightInCtbs ? d.refreshEnd : -1;
        sliceCount = 0;
        // the first slice starts at substream 0, before any boundary
        var placed = boundary < 0;
        for (var i = 0; i + 1 < s.sliceStarts.length; i++) {
            var start = s.sliceStarts[i];
            if (!placed && boundary <= start) {
                if (boundary < start) {
                    sliceLoopFilter[sliceCount] = false;
                    sliceFirst[sliceCount++] = boundary;
                }
                placed = true;
            }
            sliceLoopFilter[sliceCount] = start != boundary;
            sliceFirst[sliceCount++] = start;
        }
        if (!placed) {
            sliceLoopFilter[sliceCount] = false;
            sliceFirst[sliceCount++] = boundary;
        }
        sliceFirst[sliceCount] = count;
        for (var i = 0; i < sliceCount; i++) {
            for (var unit = sliceFirst[i]; unit < sliceFirst[i + 1]; unit++) {
                substreamSlice[unit] = i;
                // a row continues the wavefront of the row above when both are in the slice and the picture is
                // at least two coding tree blocks wide, so that the block above and to the right exists
                substreamSyncs[unit] = !s.tiles && unit > sliceFirst[i] && s.widthInCtbs >= 2;
            }
        }
    }

    /**
     * Estimates the weights and offsets of explicit weighted prediction of the references of a list, with
     * denominators of 6 bits: for each component the ratio of the standard deviations of the source samples of the
     * picture and the reference, and the difference of their means. A change of brightness changes the statistics
     * of every part of a picture alike, while motion changes them here and there, so a component keeps the default
     * weight unless the weights bring the mean and the deviation of the reference closer to the picture's in at least
     * three quarters of the regions of a grid, and by more than a half over all of them.
     *
     * @param d the picture, measured
     * @param refs the references of the list, measured
     * @param list the reference picture list, 0 or 1
     */
    private void estimateWeights(PictureData d, List<PictureData> refs, int list) {
        var p = d.params;
        p.lumaLog2WeightDenom = WEIGHT_DENOMINATOR;
        p.chromaLog2WeightDenom = WEIGHT_DENOMINATOR;
        var one = 1 << WEIGHT_DENOMINATOR;
        var unit = 1 << (s.bitDepth - 8);
        var regions = PictureData.REGIONS * PictureData.REGIONS;
        for (var i = 0; i < refs.size(); i++) {
            var ref = refs.get(i);
            for (var c = 0; c < 3; c++) {
                p.weights[list][i][c] = one;
                p.offsets[list][i][c] = 0;
                if (c > 0 && s.chromaFormatIdc == 0) {
                    continue;
                }
                var mean = d.regionMean[c];
                var deviation = d.regionDeviation[c];
                var refMean = ref.regionMean[c];
                var refDeviation = ref.regionDeviation[c];
                var weight = one;
                if (refDeviation[regions] > 0.5 * unit && deviation[regions] > 0.5 * unit) {
                    weight = (int) Math.clamp(Math.round(one * deviation[regions] / refDeviation[regions]), 1,
                            one + 127);
                }
                var scale = (double) weight / one;
                var offset = (int) Math.clamp(Math.round((mean[regions] - scale * refMean[regions]) / unit), -128,
                        127);
                if (weight == one && offset == 0) {
                    continue;
                }
                var shift = (double) offset * unit;
                var better = 0;
                double plain = 0;
                double weighted = 0;
                for (var r = 0; r < regions; r++) {
                    var before = Math.abs(mean[r] - refMean[r]) + Math.abs(deviation[r] - refDeviation[r]);
                    var after = Math.abs(mean[r] - (scale * refMean[r] + shift))
                            + Math.abs(deviation[r] - scale * refDeviation[r]);
                    if (after < before) {
                        better++;
                    }
                    plain += before;
                    weighted += after;
                }
                if (4 * better >= 3 * regions && weighted < 0.5 * plain) {
                    p.weights[list][i][c] = weight;
                    p.offsets[list][i][c] = offset;
                }
            }
        }
    }

    /**
     * Returns the padded luma plane the motion search of the picture being coded compares with for a reference:
     * its padded reconstruction, weighted as the slice header weights it when it has a luma weight.
     *
     * @param ref the reference
     * @param header the slice segment header
     * @param list the reference list
     * @param refIdx the reference index
     * @return the plane
     */
    private short[] weightedPlane(PictureData ref, HevcSliceHeader header, int list, int refIdx) {
        if (!header.weighted) {
            return ref.paddedY;
        }
        var weight = header.weights[list][refIdx][0];
        var offset = header.offsets[list][refIdx][0];
        var denominator = header.lumaLog2WeightDenom;
        if (weight == 1 << denominator && offset == 0) {
            return ref.paddedY;
        }
        var source = ref.paddedY;
        var slot = list * 16 + refIdx;
        var plane = weightedPlanes[slot];
        if (plane == null || plane.length != source.length) {
            plane = new short[source.length];
            weightedPlanes[slot] = plane;
        }
        // the weighted sample prediction of a full-sample position (8.5.3.3.4.3)
        var round = denominator > 0 ? 1 << (denominator - 1) : 0;
        var scaled = offset << (s.bitDepth - 8);
        var max = (1 << s.bitDepth) - 1;
        for (var i = 0; i < source.length; i++) {
            plane[i] = (short) Math.clamp(((source[i] * weight + round) >> denominator) + scaled, 0, max);
        }
        return plane;
    }

    /**
     * Returns the weight of chroma squared errors at a quantizer.
     *
     * @param qp the slice quantizer
     * @return the weight
     */
    private double chromaWeight(int qp) {
        return StrictMath.pow(2.0, (qp - chromaQp(qp, s)) / 3.0);
    }

    /**
     * Returns {@code QpC} of a chroma component without offsets (8.6.1): Table 8-10 for 4:2:0 and
     * {@code Min(qPi, 51)} for the other formats.
     *
     * @param qp {@code QpY}
     * @param s the settings
     * @return {@code QpC}, without the bit depth offset
     */
    static int chromaQp(int qp, EncoderSettings s) {
        var bdOffset = 6 * (s.bitDepth - 8);
        var qPi = Math.clamp(qp, -bdOffset, 57);
        if (s.chromaFormatIdc != 1) {
            return Math.min(qPi, 51);
        }
        return qPi < 30 ? qPi : qPi > 43 ? qPi - 6 : QPC_TABLE[qPi - 30];
    }

    /**
     * Sets the quantizer of every coding tree unit of a picture for adaptive quantization: the picture's quantizer
     * offset by the binary logarithm of the coding tree unit's luma texture energy relative to the picture's
     * geometric mean, times three quarters of the strength, rounded and limited to six steps either way and to the
     * quantizer window, which the picture's quantizer widens when it lies outside it. The texture energy is the mean
     * variance of the 8x8 blocks of the coding tree unit.
     *
     * @param d the picture, whose source is set
     * @param qp the picture's quantizer, {@code SliceQpY}
     */
    private void quantizers(PictureData d, int qp) {
        var size = 1 << s.log2CtbSize;
        var count = s.widthInCtbs * s.heightInCtbs;
        var logs = new double[count];
        var mean = 0.0;
        var source = d.sourceY;
        var stride = s.codedWidth;
        for (var ctb = 0; ctb < count; ctb++) {
            var x0 = (ctb % s.widthInCtbs) * size;
            var y0 = (ctb / s.widthInCtbs) * size;
            var x1 = Math.min(x0 + size, s.codedWidth);
            var y1 = Math.min(y0 + size, s.codedHeight);
            var energy = 0.0;
            var blocks = 0;
            for (var by = y0; by < y1; by += 8) {
                for (var bx = x0; bx < x1; bx += 8) {
                    var sum = 0L;
                    var squares = 0L;
                    var n = 0;
                    for (var y = by; y < Math.min(by + 8, y1); y++) {
                        for (var x = bx; x < Math.min(bx + 8, x1); x++) {
                            long v = source[y * stride + x];
                            sum += v;
                            squares += v * v;
                            n++;
                        }
                    }
                    energy += (squares - (double) sum * sum / n) / n;
                    blocks++;
                }
            }
            // the energy at 8 bits, so that the offsets do not depend on the bit depth
            var scale = 1 << (2 * (s.bitDepth - 8));
            logs[ctb] = StrictMath.log(energy / blocks / scale + 1) / StrictMath.log(2);
            mean += logs[ctb];
        }
        mean /= count;
        // the quantizer window bounds the coding tree units unless the picture's quantizer lies outside it
        var min = Math.min(qp, s.options.minQuantizer());
        var max = Math.max(qp, s.options.maxQuantizer());
        for (var ctb = 0; ctb < count; ctb++) {
            var offset = (int) StrictMath.rint(0.75 * s.aqStrength * (logs[ctb] - mean));
            d.ctuQp[ctb] = (byte) Math.clamp(qp + Math.clamp(offset, -6, 6), min, max);
        }
    }

    /**
     * Parses a slice segment header the encoder wrote.
     *
     * @param bytes the header bytes
     * @param nalType the NAL unit type
     * @param temporalId the {@code TemporalId} of the slice's NAL unit
     * @return the header
     */
    private HevcSliceHeader parseHeader(byte[] bytes, int nalType, int temporalId) {
        try {
            return HevcSliceHeader.parse(reader(bytes, nalType), nalType, temporalId, ppsTable, spsTable, null);
        } catch (MediaException exception) {
            throw new AssertionError("the encoder wrote a slice header it cannot parse", exception);
        }
    }

    /**
     * Decides and reconstructs the coding tree units of a picture, substream by substream, with the context states
     * of wavefront parallel processing.
     *
     * @param d the picture
     * @param sliceIndex the index of the slice in the frame's slice tables
     * @param refPlanes the padded luma planes of the references, or {@code null}
     * @param lambdaFactor the factor of the Lagrange multiplier
     */
    private void analyze(PictureData d, int sliceIndex, short[][][] refPlanes, double lambdaFactor)
            throws InterruptedException {
        current = d;
        currentSlice = sliceIndex;
        currentRefPlanes = refPlanes;
        currentLambdaFactor = lambdaFactor;
        currentInitType = initType(d.header);
        generation++;
        wavefront(true);
    }

    /**
     * Decides the coding tree units of one substream of the current picture: a row of coding tree blocks, which
     * waits for the row above in its slice whatever the picture's width, or a tile.
     *
     * @param w the substream worker
     * @param unit the substream
     * @throws Aborted if another substream failed
     * @throws InterruptedException if the thread is interrupted, or the work around it stops
     */
    private void analyzeRow(RowWorker w, int unit) throws Aborted, InterruptedException {
        var d = current;
        if (w.analysisGeneration != generation) {
            w.ctu.setPicture(d, currentSlice, currentRefPlanes, currentLambdaFactor);
            w.analysisGeneration = generation;
        }
        var ctbs = s.substreams[unit];
        var syncs = substreamSyncs[unit];
        // the reconstruction of the row above in the slice is the reference of this row's prediction and mode
        // decision even when its context states are not continued, as in a picture one coding tree block wide
        var follows = !s.tiles && unit > sliceFirst[substreamSlice[unit]];
        if (!syncs) {
            w.counter.initContexts(currentInitType, d.header.sliceQp);
        }
        var width = ctbs.length;
        for (var x = 0; x < width; x++) {
            ParallelBands.checkStop();
            if (follows) {
                await(unit - 1, Math.min(x + 2, width));
            }
            if (syncs && x == 0) {
                w.counter.loadStates(wppStates, (unit - 1) * CabacTables.COUNT);
            }
            if (x == 0) {
                w.ctu.startSubstream();
            }
            w.ctu.encode(ctbs[x], w.counter);
            if (x == 1 && !s.tiles) {
                w.counter.storeStates(wppStates, unit * CabacTables.COUNT);
            }
            progress.advance(unit, x + 1);
        }
    }

    /**
     * Waits until a row of the running wavefront has reached a progress.
     *
     * @param row the row of coding tree blocks
     * @param needed the number of its coding tree blocks that must be done
     * @throws Aborted if another row failed
     */
    private void await(int row, int needed) throws Aborted {
        if (!progress.await(row, needed)) {
            throw Aborted.INSTANCE;
        }
    }

    /**
     * Signals to a waiting row of a wavefront that another row failed; one preallocated instance, without a
     * stack trace, caught by {@link #wavefront(boolean)}.
     */
    private static final class Aborted extends Exception {
        /**
         * The only instance.
         */
        private static final Aborted INSTANCE = new Aborted();

        /**
         * Constructs the instance.
         */
        private Aborted() {
            super("another row of the picture failed", null, false, false);
        }
    }

    /**
     * Runs the analysis or the writing of the rows of the current picture as a wavefront: the calling thread
     * and up to {@code threads - 1} helpers of the module's shared pool claim the rows in order.
     *
     * <p>A row only waits for the row before it, which a running participant claimed earlier, so the
     * wavefront completes even when no helper is free. A failing row fails the wavefront, so no participant
     * waits forever, and its failure is rethrown once every participant has finished.
     *
     * @param analysis whether to analyze the rows, otherwise to write their substreams
     * @throws InterruptedException if the picture was stopped
     */
    private void wavefront(boolean analysis) throws InterruptedException {
        var rows = s.substreams.length;
        progress.begin(rows);
        nextRow.set(0);
        var helpers = rows < 2 || !ParallelBands.enabled() ? 0
                : Math.min(Math.min(Math.max(1, s.options.threads()), rows) - 1, ParallelBands.available());
        var part = analysis ? analyzer : writer;
        team.run(helpers, part, part);
    }

    /**
     * Claims rows of the running wavefront in order and processes them until none is left.
     *
     * @param analysis whether to analyze the rows, otherwise to write their substreams
     * @throws Aborted if another row failed
     * @throws InterruptedException if the picture was stopped
     */
    private void participate(boolean analysis) throws Aborted, InterruptedException {
        var w = workers.poll();
        if (w == null) {
            w = new RowWorker(s);
        }
        try {
            for (var row = nextRow.getAndIncrement(); row < s.substreams.length; row = nextRow.getAndIncrement()) {
                if (analysis) {
                    analyzeRow(w, row);
                } else {
                    ParallelBands.checkStop();
                    writeRow(w, row);
                }
            }
        } finally {
            workers.add(w);
        }
    }

    /**
     * The state of one participant of a wavefront: the mode decision and the coders of a row.
     */
    private static final class RowWorker {
        /**
         * The mode decision of the coding tree units.
         */
        final CtuEncoder ctu;

        /**
         * The counter that follows the context states of the analysis of a row.
         */
        final CabacCounter counter = new CabacCounter();

        /**
         * The syntax coder of the slice data.
         */
        final SyntaxCoder syntax = new SyntaxCoder();

        /**
         * The arithmetic coder of the slice data.
         */
        final CabacWriter writer = new CabacWriter();

        /**
         * The picture {@link #ctu} is set up for.
         */
        int analysisGeneration = -1;

        /**
         * The picture {@link #syntax} is set up for.
         */
        int writeGeneration = -1;

        /**
         * Constructs a worker.
         *
         * @param s the settings
         */
        RowWorker(EncoderSettings s) {
            this.ctu = new CtuEncoder(s);
            syntax.setCoder(writer);
        }
    }

    /**
     * Returns the context initialization type of a slice (equation 9-7).
     *
     * @param header the slice segment header
     * @return the type, 0 to 2
     */
    private static int initType(HevcSliceHeader header) {
        return header.sliceType == HevcSliceHeader.I ? 0
                : header.sliceType == HevcSliceHeader.P ? (header.cabacInit ? 2 : 1) : (header.cabacInit ? 1 : 2);
    }

    /**
     * Writes the slice data of the slices of a picture, one substream per row of coding tree blocks or tile, and
     * returns the escaped size of each substream.
     *
     * @param d the picture
     * @return the substream sizes after emulation prevention
     */
    private int[] writeSlice(PictureData d) throws InterruptedException {
        current = d;
        currentInitType = initType(d.header);
        generation++;
        wavefront(false);
        return writtenSizes;
    }

    /**
     * Writes one substream of the current picture: {@code end_of_slice_segment_flag} after each coding tree unit,
     * then {@code end_of_subset_one_bit} when the slice continues in another substream, and the alignment.
     *
     * @param w the substream worker
     * @param unit the substream
     * @throws Aborted if another substream failed
     */
    private void writeRow(RowWorker w, int unit) throws Aborted {
        var d = current;
        var syntax = w.syntax;
        var writer = w.writer;
        if (w.writeGeneration != generation) {
            syntax.setPicture(d);
            w.writeGeneration = generation;
        }
        var ctbs = s.substreams[unit];
        var width = ctbs.length;
        var endsSlice = unit + 1 == sliceFirst[substreamSlice[unit] + 1];
        var out = substreams[unit];
        out.reset();
        writer.start(out);
        if (!substreamSyncs[unit]) {
            writer.initContexts(currentInitType, d.header.sliceQp);
        } else {
            await(unit - 1, 2);
            writer.loadStates(wppStates, (unit - 1) * CabacTables.COUNT);
        }
        syntax.startSubstream();
        for (var x = 0; x < width; x++) {
            syntax.codingTreeUnit(ctbs[x], true);
            if (x == 1 && !s.tiles) {
                writer.storeStates(wppStates, unit * CabacTables.COUNT);
                progress.advance(unit, 2);
            }
            var last = endsSlice && x == width - 1;
            writer.terminate(last ? 1 : 0);
            if (x == width - 1 && !last) {
                writer.terminate(1);
            }
        }
        writer.finish();
        out.writeBit(1);
        out.alignWithZeros();
        writtenSizes[unit] = NalWriter.escapedLength(out.array(), 0, out.size());
        progress.advance(unit, width);
    }

    /**
     * The state of the engine before a call, which goes back to it when it fails or is interrupted.
     *
     * <p>The reference pictures need no copy: a call writes only into pictures of the pool, and the pictures it frees
     * join the pool when it ends.
     */
    private final class Checkpoint {
        private final SavedElements<PictureData> pool = new SavedElements<>();

        private final SavedElements<PictureData> dpb = new SavedElements<>();

        private final SavedElements<PictureData> anchors = new SavedElements<>();

        private final SavedElements<Pending> queue = new SavedElements<>();

        private final SavedElements<Group> groups = new SavedElements<>();

        private final SavedElements<Long> takenBitrates = new SavedElements<>();

        private final PictureData[] layerLatest = new PictureData[s.temporalLayers];

        private final long[] layerOrder = new long[s.temporalLayers];

        private final RateController rate = new RateController(s);

        private final HrdModel hrd = s.hrd ? new HrdModel(s) : null;

        /**
         * The target bitrate the call took last from {@link #pendingBitrate}, or {@link #NO_BITRATE}.
         */
        private long takenBitrate;

        private Group group;

        private List<Planned> plan;

        private List<PictureData> window;

        private int groupCoded;

        private long targetBitrate;

        private long keyframeRequestsSeen;

        private int refreshIndex;

        private long submitted;

        private double recentInter;

        private long coded;

        private long idrIndex;

        private long lastPts;

        private long lastDts;

        private boolean packingSent;

        private boolean orientationSent;

        private long framesEncoded;

        private long keyframesEncoded;

        private long bytesEncoded;

        private int lastQp;

        private void save() {
            pool.save(EncoderEngine.this.pool);
            dpb.save(EncoderEngine.this.dpb);
            anchors.save(EncoderEngine.this.anchors);
            queue.save(EncoderEngine.this.queue);
            groups.save(EncoderEngine.this.groups);
            takenBitrates.save(EncoderEngine.this.takenBitrates);
            System.arraycopy(EncoderEngine.this.layerLatest, 0, layerLatest, 0, layerLatest.length);
            System.arraycopy(EncoderEngine.this.layerOrder, 0, layerOrder, 0, layerOrder.length);
            rate.copyFrom(EncoderEngine.this.rate);
            if (hrd != null) {
                hrd.copyFrom(EncoderEngine.this.hrd);
            }
            takenBitrate = NO_BITRATE;
            group = EncoderEngine.this.group;
            plan = EncoderEngine.this.plan;
            window = EncoderEngine.this.window;
            groupCoded = EncoderEngine.this.groupCoded;
            targetBitrate = EncoderEngine.this.targetBitrate;
            keyframeRequestsSeen = EncoderEngine.this.keyframeRequestsSeen;
            refreshIndex = EncoderEngine.this.refreshIndex;
            submitted = EncoderEngine.this.submitted;
            recentInter = EncoderEngine.this.recentInter;
            coded = EncoderEngine.this.coded;
            idrIndex = EncoderEngine.this.idrIndex;
            lastPts = EncoderEngine.this.lastPts;
            lastDts = EncoderEngine.this.lastDts;
            packingSent = EncoderEngine.this.packingSent;
            orientationSent = EncoderEngine.this.orientationSent;
            framesEncoded = EncoderEngine.this.framesEncoded;
            keyframesEncoded = EncoderEngine.this.keyframesEncoded;
            bytesEncoded = EncoderEngine.this.bytesEncoded;
            lastQp = EncoderEngine.this.lastQp;
        }

        private void restore() {
            pool.restore(EncoderEngine.this.pool);
            dpb.restore(EncoderEngine.this.dpb);
            anchors.restore(EncoderEngine.this.anchors);
            queue.restore(EncoderEngine.this.queue);
            groups.restore(EncoderEngine.this.groups);
            takenBitrates.restore(EncoderEngine.this.takenBitrates);
            System.arraycopy(layerLatest, 0, EncoderEngine.this.layerLatest, 0, layerLatest.length);
            System.arraycopy(layerOrder, 0, EncoderEngine.this.layerOrder, 0, layerOrder.length);
            EncoderEngine.this.rate.copyFrom(rate);
            if (hrd != null) {
                EncoderEngine.this.hrd.copyFrom(hrd);
            }
            if (takenBitrate != NO_BITRATE) {
                // a target set since then replaces it
                pendingBitrate.compareAndSet(NO_BITRATE, takenBitrate);
            }
            EncoderEngine.this.group = group;
            EncoderEngine.this.plan = plan;
            EncoderEngine.this.window = window;
            EncoderEngine.this.groupCoded = groupCoded;
            EncoderEngine.this.targetBitrate = targetBitrate;
            EncoderEngine.this.keyframeRequestsSeen = keyframeRequestsSeen;
            EncoderEngine.this.refreshIndex = refreshIndex;
            EncoderEngine.this.submitted = submitted;
            EncoderEngine.this.recentInter = recentInter;
            EncoderEngine.this.coded = coded;
            EncoderEngine.this.idrIndex = idrIndex;
            EncoderEngine.this.lastPts = lastPts;
            EncoderEngine.this.lastDts = lastDts;
            EncoderEngine.this.packingSent = packingSent;
            EncoderEngine.this.orientationSent = orientationSent;
            EncoderEngine.this.framesEncoded = framesEncoded;
            EncoderEngine.this.keyframesEncoded = keyframesEncoded;
            EncoderEngine.this.bytesEncoded = bytesEncoded;
            EncoderEngine.this.lastQp = lastQp;
            lastSource = previousSource;
            freed.clear();
            completed.clear();
            recorded.clear();
            nal.discard();
        }

        /**
         * Releases the pictures.
         */
        private void clear() {
            pool.clear();
            dpb.clear();
            anchors.clear();
            queue.clear();
            groups.clear();
            Arrays.fill(layerLatest, null);
            group = null;
            plan = null;
            window = null;
        }
    }
}

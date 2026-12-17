package com.github.auties00.smalt.video.hevc;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.internal.codec.PendingOutput;
import com.github.auties00.smalt.internal.heif.HeifPictures;
import com.github.auties00.smalt.internal.nal.NalRecords;
import com.github.auties00.smalt.internal.nal.NalUnits;
import com.github.auties00.smalt.internal.plane.Narrow;
import com.github.auties00.smalt.internal.plane.Planes;
import com.github.auties00.smalt.internal.sei.DisplaySei;
import com.github.auties00.smalt.internal.sei.FilmGrainParameters;
import com.github.auties00.smalt.internal.sei.FilmGrainSynthesizer;
import com.github.auties00.smalt.internal.sei.MetadataSei;
import com.github.auties00.smalt.internal.sei.SeiPersistence;
import com.github.auties00.smalt.internal.sei.ViewingSei;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.internal.task.Uninterruptible;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.FieldOrder;
import com.github.auties00.smalt.video.FrameSideData;
import com.github.auties00.smalt.video.VideoDecoder;
import com.github.auties00.smalt.video.VideoFrame;
import com.github.auties00.smalt.video.VideoLayer;
import com.github.auties00.smalt.video.hevc.internal.HevcDecoderEngine;
import com.github.auties00.smalt.video.hevc.internal.HevcFrame;
import com.github.auties00.smalt.video.hevc.internal.HevcNal;
import com.github.auties00.smalt.video.hevc.internal.HevcSei;
import com.github.auties00.smalt.video.hevc.internal.HevcSps;
import com.github.auties00.smalt.video.hevc.internal.HevcVps;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * A decoder of ITU-T H.265 / MPEG-H HEVC video tracks.
 *
 * <p>The decoder implements the Main, Main 10 and Main Still Picture profiles with every coding tool
 * of version 1 of the specification: intra prediction in the 35 modes with neighbor filtering,
 * inter prediction with merge and advanced motion vector prediction including temporal candidates,
 * asymmetric partitions, weighted prediction, the 4x4 to 32x32 transforms with the 4x4 DST,
 * transform skip, scaling lists, sign data hiding, PCM, transquant bypass, the deblocking filter
 * and sample adaptive offset, tiles, wavefront parallel processing entry points, dependent slice
 * segments, long-term reference pictures and the output order decoded picture buffer. It also
 * implements the range extensions: the 4:0:0, 4:2:2 and 4:4:4 chroma formats, bit depths up to 16,
 * and the range extension coding tools (cross-component prediction, implicit and explicit residual
 * DPCM, transform skip rotation, contexts and blocks up to 32x32, extended precision processing,
 * persistent Rice adaptation, CABAC bypass alignment, chroma QP offset lists, SAO offset scaling,
 * disabled intra smoothing and high precision weighted prediction offsets), and 4:4:4 pictures coded as
 * three separate color planes ({@code separate_colour_plane_flag}, each plane decoded as a monochrome
 * picture at the luma bit depth). Output is bit-exact with the normative decoding process. A stream whose
 * parameter sets enable a coding tool of the screen content coding extensions (palette mode, current picture
 * referencing, the adaptive colour transform, integer motion vector resolution or disabled intra boundary
 * filtering) is refused, since its pictures cannot be decoded without them: each packet holding a slice of such a
 * stream raises {@link MediaException.Unsupported} naming the feature {@code "hevc screen content coding"}. A screen
 * content coding extension that enables none of those tools is ignored.
 *
 * <p>Streams of several layers (ITU-T H.265 Annexes F and G) are decoded too: the multiview
 * extension (MV-HEVC, the Multiview Main profile, such as stereoscopic video and Apple spatial video), and
 * auxiliary alpha and depth layers. Which layers are output
 * follows {@link HevcDecoderOptions#outputLayerSet()}, by default the base layer alone; the pictures
 * of an access unit are output one after the other in increasing layer order, all with the same
 * timestamp, each frame naming its layer in {@link FrameSideData#layer()} when more than the base
 * layer is output. With {@link HevcDecoderOptions#alpha()}, the alpha auxiliary layer of an output
 * layer is attached to the layer's frames as their alpha plane; an auxiliary depth layer ({@code AuxId} 2) is output
 * as a {@link VideoLayer.Type#DEPTH} layer.
 *
 * <p>The scalable extension (SHVC, Annex H: spatial, quality, bit depth and color gamut scalability) and the 3D
 * extension (3D-HEVC, Annex I: depth views and the 3D coding tools) are not implemented, but such a stream decodes
 * its base layer, a conforming single-layer stream: by default only the base layer is decoded anyway, and an output
 * layer set that needs a scalable enhancement layer (a layer of a scalable profile, or with a {@code DependencyId}
 * other than 0) or a 3D layer (a depth layer, or a layer of the 3D Main profile) falls back to output layer set 0,
 * the base layer with its alpha layers. The fallback raises {@link MediaException.Unsupported} once, naming the
 * feature {@code "hevc scalable layers"} or {@code "hevc 3D layers"}, after the frames of the packet in which it was
 * found, and the base layer keeps decoding through the next packets. A picture whose inter-layer reference would need
 * the resampling or colour mapping of the scalable extension (a reference layer picture of another size, chroma
 * format or bit depth, reference layer offsets, or a colour mapping table) is found while decoding and refused the
 * same way, naming {@code "hevc scalable layers"}. A stream whose base layer is coded outside it, with another codec
 * (hybrid codec scalability), cannot be separated from its base: each access unit of its layers raises
 * {@link MediaException.Unsupported} naming {@code "hevc external base layer"}.
 *
 * <p>Packet format follows the track: when {@link VideoTrack#codecConfig()} holds an
 * {@code HEVCDecoderConfigurationRecord} ({@code hvcC}), packets are NAL units prefixed by their
 * big-endian length and the record's parameter sets are loaded at construction; otherwise packets
 * are Annex B byte streams with start codes, which may split access units arbitrarily. Parameter
 * sets carried in packets are honored in both cases. NAL units of reserved types and of layers that
 * are not decoded are ignored.
 *
 * <p>A Dolby Vision stream is decoded as its base layer: its reference processing units (NAL unit type 62) and
 * its enhancement layer (type 63) are ignored. A track whose {@link VideoTrack#dolbyVision() Dolby Vision
 * configuration} is not backward compatible, or, for a track that declares none, a single-layer stream whose first
 * valid reference processing unit is of profile 5, raises {@link MediaException.Unsupported} naming the feature
 * {@code "dolby vision reconstruction"}, because the base layer of such a stream is coded in a Dolby Vision
 * specific color space; {@link HevcDecoderOptions#dolbyVisionBaseLayer()} decodes it anyway.
 *
 * <p>Frames come in output order as {@link YuvPicture}s cropped by the sequence's
 * conformance window (and by the VUI's default display window inside it when
 * {@link HevcDecoderOptions#defaultDisplayWindow()} is set), in the stream's chroma format:
 * {@link ChromaFormat#YUV420}, {@link ChromaFormat#YUV422}, {@link ChromaFormat#YUV444} or
 * {@link ChromaFormat#MONOCHROME}.
 * Samples of streams deeper than 8 bits (up to 16 bits, the range extension profiles) are rounded
 * to 8 bits, {@code min((v + (1 << (d - 9))) >> (d - 8), 255)} for bit depth {@code d}, unless
 * {@link HevcDecoderOptions#highBitDepth()} is set, in which case they are handed out as
 * {@link Yuv16Picture}s of the stream's bit depth: the luma depth for monochrome streams, the
 * larger of the luma and chroma depths otherwise. When luma and chroma have different depths, the
 * samples of the shallower component are scaled to that depth by a left shift.
 * Each frame carries the timestamp of the packet in which its picture's first slice arrived. When
 * that packet had no timestamp and a frame duration is known (from the packet, the track's frame
 * rate or the stream's VUI timing), the timestamp continues from the end of the previous frame of
 * its layer. A duration taken from the track or the VUI is scaled by the picture timing SEI
 * message's {@code pic_struct}: one and a half times for the three-field structures (5 and 6),
 * twice for frame doubling (7) and three times for frame tripling (8). The color
 * description comes from the VUI; components the VUI leaves unspecified default to BT.709 for
 * pictures wider than 1024 or taller than 576 samples and to BT.601 otherwise. The chroma siting
 * is the VUI's {@code chroma_sample_loc_type_top_field} when signaled, the transfer function the
 * one an alternative transfer characteristics SEI message prefers when present, and the mastering
 * display and content light level come from the last SEI messages that carried them. A frame is a
 * keyframe when its picture is an IRAP picture or an I picture carrying a recovery point SEI message.
 *
 * <p>An attached alpha plane has the frame's size and straight semantics: the alpha picture is
 * cropped by its conformance window and, when its size differs from the frame's, resized to it; its
 * samples are interpreted as the alpha channel information SEI message of the alpha layer says
 * (its transparent and opaque values, increment and clipping), scaled to the full range of the
 * frame's bit depth, or, without such a message, taken at full scale unless the alpha layer's VUI
 * says its range is limited. An access unit without an alpha picture keeps the alpha of the last one
 * of the coded video sequence. When the message says the frame's color is premultiplied by the
 * alpha, the frame is an {@link com.github.auties00.smalt.image.RgbaPicture RgbaPicture} (or an
 * {@link com.github.auties00.smalt.image.Rgba16Picture Rgba16Picture} with
 * {@link HevcDecoderOptions#highBitDepth()}) with the color divided back by the alpha.
 *
 * <p>With {@link HevcDecoderOptions#filmGrain()} set, the film grain a film grain characteristics
 * SEI message describes (the frequency filtering model with additive blending) is added to the
 * pictures it applies to, before cropping, seeded by their picture order count; the samples follow
 * SMPTE RDD 5 for 8-bit 4:2:0 pictures, and other formats get the same grain extended to them.
 * Decoded picture hashes are checked on the samples without grain. The display information of the
 * picture timing ({@code pic_struct}), frame packing arrangement and display orientation SEI
 * messages is reported in {@link VideoFrame#sideData()}, with the HDR10+ metadata, active format
 * description and bar data of registered user data SEI messages, the pan-scan rectangles, the time
 * codes of the time code SEI message and the Dolby Vision reference processing unit (the NAL unit of
 * type 62) of the picture's access unit; a frame woven from two fields carries the messages of its
 * first field, completed by those of its second, and reports the first field's parity. Messages with
 * the persistence flag set apply to the pictures of their layer output after them until a cancel, a
 * later message of the same type or the start of a coded video sequence.
 *
 * <p>The fields of a field coded sequence ({@code field_seq_flag}), and the pictures that their
 * picture timing SEI message's {@code pic_struct} marks as fields (1, 2 and 9 to 12), are woven into
 * frames twice as tall as a field: in output order, two consecutive fields of opposite parity form a frame, the top
 * field in its even rows, unless the picture timing {@code pic_struct} of the first asks to pair it
 * with its previous field (9 or 10) or that of the second with its next field (11 or 12). The parity
 * is the {@code pic_struct}'s (top for 1, 9 and 11, bottom for 2, 10 and 12); without one, fields
 * alternate, the first field of each frame taken as the top field. A field left without a pair is
 * output as a frame whose other field is mid-gray ({@code 1 << (d - 1)} at bit depth {@code d}).
 * A woven frame carries the timestamp of its first field and, when both durations are known, the
 * sum of the durations of its fields; the conformance and display windows crop each field. The
 * fields of each layer are woven apart.
 *
 * <p>Decoding starts at the first IRAP picture or at the first picture carrying a recovery point SEI
 * message, whichever comes first; the RASL pictures of a CRA picture that starts the stream are
 * skipped. After a start at a recovery point, the references the stream lacks are mid-gray
 * stand-ins, and the pictures before the recovery point in output order are decoded but not output
 * (nor their picture hashes checked), until an IRAP picture starts a new coded video sequence;
 * the hashes of the later pictures are checked only when the message promises an exact match. A
 * recovery point message that is truncated, or whose {@code recovery_poc_cnt} lies outside
 * {@code -MaxPicOrderCntLsb / 2} to {@code MaxPicOrderCntLsb / 2 - 1}, is ignored. The layers
 * above the base layer start at their own IRAP pictures once their reference layers have started.
 * Every profile of version 1 and of the range extensions is decoded: Main, Main 10, Main Still Picture,
 * Main 12, Main 4:2:2 10 and 12, Main 4:4:4 (8, 10, 12 and 16 Intra, with their Intra and Still Picture
 * variants), Monochrome (8, 12 and 16) and High Throughput 4:4:4 16 Intra, with every coding tool of those
 * extensions. A picture coded with separate color planes that lacks the slices of a plane raises
 * {@link MediaException.Malformed}, its missing plane mid-gray. A corrupt slice raises
 * {@link MediaException.Malformed} once its picture is finished; the rest of the picture is still
 * decoded and decoding continues with the next picture. The frame of a picture whose decoding
 * failed, or whose attached alpha picture's did, is still returned, with {@link VideoFrame#damaged()}
 * set; the frames that predict from it are not marked. With several threads
 * ({@link HevcDecoderOptions#threads()}), a picture is decoded while later ones are parsed, so the
 * failure of a corrupt picture is raised by the polls after the packet that makes it due or after
 * {@link #finish()}.
 *
 * <p>With several threads, pictures, the wavefront rows of a slice segment and the color planes of
 * a picture coded with separate color planes are decoded
 * concurrently on the shared pool that {@link com.github.auties00.smalt.MediaRuntime MediaRuntime}
 * describes. The output never depends on the thread count.
 *
 * <p>Instances are not thread-safe.
 */
public final class HevcDecoder implements VideoDecoder {
    /**
     * The decoding engine.
     */
    private final HevcDecoderEngine engine;

    /**
     * The decoder options.
     */
    private final HevcDecoderOptions options;

    /**
     * The NAL unit length prefix size of packets, or 0 for Annex B packets.
     */
    private final int lengthSize;

    /**
     * The track time base.
     */
    private final Rational timeBase;

    /**
     * The frame duration derived from the track frame rate, in time base units, or 0.
     */
    private final long trackFrameDuration;

    private final PendingOutput output = new PendingOutput();

    /**
     * The frames converted from one picture of the engine and not polled yet, whose pictures are all distinct; a
     * picture may be a view of the engine's. The engine's next picture is taken only once they are polled.
     */
    private final ArrayDeque<VideoFrame> ready = new ArrayDeque<>();

    /**
     * The failure of the last call, raised once the frames it made due are polled, or {@code null}.
     */
    private MediaException failure;

    /**
     * The packet the engine is still to take, or {@code null}: a packet is fed to the engine at the first poll after
     * it, so that an interrupt between two of its NAL units leaves it due for the next poll.
     */
    private Packet submitted;

    /**
     * Whether the engine began {@link #submitted}.
     */
    private boolean begun;

    /**
     * The number of NAL units of {@link #submitted} the engine has taken.
     */
    private int fed;

    /**
     * The number of NAL units of the packet being fed reached so far.
     */
    private int reached;

    /**
     * Whether the engine ended the access unit of {@link #submitted}.
     */
    private boolean ended;

    /**
     * Whether the stream ended and the engine is still to complete it: the end is processed at the first poll after
     * {@link #finish()}, so that an interrupt while it waits for the pictures in flight leaves it due.
     */
    private boolean endDue;

    /**
     * Whether the engine finished the picture the end of the stream completes.
     */
    private boolean endBegun;

    /**
     * Whether the stream ended and the fields waiting for their pair are due after the engine's pictures.
     */
    private boolean finishing;

    /**
     * The parity of a top field, whose rows are the even rows of its frame.
     */
    private static final int TOP = 0;

    /**
     * The parity of a bottom field, whose rows are the odd rows of its frame.
     */
    private static final int BOTTOM = 1;

    /**
     * The output state of each layer, by layer identifier, created with the layer's first frame.
     */
    private final LayerOutput[] layerOutputs = new LayerOutput[64];

    /**
     * The decoded samples of the picture being output.
     */
    private final Source decoded = new Source();

    /**
     * The samples of the picture being output with its film grain.
     */
    private final Source grained = new Source();

    /**
     * The film grain renderer, created with the first picture that carries grain.
     */
    private FilmGrainSynthesizer grainSynthesizer;

    /**
     * The left edge of the window {@link #window(HevcSps)} computed last, in luma samples.
     */
    private int windowLeft;

    /**
     * The top edge of the window {@link #window(HevcSps)} computed last, in luma samples.
     */
    private int windowTop;

    /**
     * The width of the window {@link #window(HevcSps)} computed last.
     */
    private int windowWidth;

    /**
     * The height of the window {@link #window(HevcSps)} computed last.
     */
    private int windowHeight;

    /**
     * The operation the calls of this decoder form, whose computing time decides how long a call
     * keeps its carrier thread.
     */
    private final ParallelBands.Operation operation = new ParallelBands.Operation();

    /**
     * Whether the decoder was closed.
     */
    private boolean closed;

    /**
     * The state of the frames of one layer between outputs: its timestamps, the field waiting
     * for its pair, the persistence of its SEI messages and its recycled pictures.
     */
    private static final class LayerOutput {
        /**
         * The timestamp of the last frame or field output, or {@link Packet#NO_TIMESTAMP}.
         */
        long lastPts = Packet.NO_TIMESTAMP;

        /**
         * The duration of the last frame or field output, or 0 when unknown.
         */
        long lastDuration;

        /**
         * The woven frame holding the field that waits for its pair, or {@code null} when no field
         * waits.
         */
        Picture held;

        /**
         * The parity of the waiting field, {@link #TOP} or {@link #BOTTOM}.
         */
        int heldParity;

        /**
         * The timestamp of the waiting field.
         */
        long heldPts;

        /**
         * The duration of the waiting field, or 0 when unknown.
         */
        long heldDuration;

        /**
         * Whether the waiting field is a keyframe.
         */
        boolean heldKeyframe;

        /**
         * The display information of the frame of the waiting field.
         */
        FrameSideData heldSideData = FrameSideData.NONE;

        /**
         * Whether the waiting field is damaged.
         */
        boolean heldDamaged;

        /**
         * Which film grain characteristics message applies to each picture, in output order.
         */
        final SeiPersistence<FilmGrainParameters> grainPersistence = new SeiPersistence<>();

        /**
         * Which frame packing arrangement message applies to each picture, in output order.
         */
        final SeiPersistence<DisplaySei.FramePackingMessage> packingPersistence = new SeiPersistence<>();

        /**
         * Which display orientation message applies to each picture, in output order.
         */
        final SeiPersistence<DisplaySei.OrientationMessage> orientationPersistence = new SeiPersistence<>();

        /**
         * Which viewing SEI messages apply to each picture, in output order.
         */
        final ViewingSei.Output viewingOutput = new ViewingSei.Output();

        /**
         * Which distribution metadata SEI messages apply to each picture, in output order.
         */
        final MetadataSei.Output metadataOutput = new MetadataSei.Output();

        /**
         * The recycled 8-bit output picture.
         */
        YuvPicture picture;

        /**
         * The recycled high bit depth output picture.
         */
        Yuv16Picture widePicture;

        /**
         * The recycled 8-bit woven frame.
         */
        YuvPicture wovenPicture;

        /**
         * The recycled high bit depth woven frame.
         */
        Yuv16Picture wovenWidePicture;

        /**
         * The 8-bit woven frame released last without its second field, which may still be lent.
         */
        YuvPicture releasedPicture;

        /**
         * The high bit depth woven frame released last without its second field, which may still be lent.
         */
        Yuv16Picture releasedWidePicture;

        /**
         * The 8-bit alpha plane of the last frame with alpha, its window size, or {@code null}.
         */
        byte[] alpha8;

        /**
         * The high bit depth alpha plane of the last frame with alpha, or {@code null}.
         */
        short[] alpha16;

        /**
         * The width of the alpha planes, or 0 when no alpha persists.
         */
        int alphaWidth;

        /**
         * The height of the alpha planes.
         */
        int alphaHeight;

        /**
         * Whether the last alpha planes are of a premultiplied picture.
         */
        boolean alphaPremultiplied;

        /**
         * The alpha value of every decoded alpha sample under the last interpretation, or {@code null}.
         */
        int[] alphaLut;

        /**
         * The values and depths the table of alpha values was computed for.
         */
        long alphaLutKey;

        /**
         * The alpha channel information message the table of alpha values was computed for, or {@code null}.
         */
        HevcSei.AlphaChannel alphaLutInfo;

        /**
         * Forgets the persistence of the SEI messages.
         */
        void resetPersistence() {
            grainPersistence.reset();
            packingPersistence.reset();
            orientationPersistence.reset();
            viewingOutput.reset();
            metadataOutput.reset();
        }
    }

    /**
     * The NAL units of the configuration from its first coded picture on, which are decoded with the first packet, or
     * {@code null} when there are none or they were decoded.
     */
    private ArrayDeque<byte[]> configuration;

    /**
     * Constructs a decoder for a track with the {@linkplain HevcDecoderOptions#defaults() default}
     * options.
     *
     * @param track the track to decode
     * @throws IllegalArgumentException if the track is not an HEVC track
     * @throws MediaException.Malformed if the track's configuration record is corrupt
     * @throws MediaException.Unsupported if the track is a Dolby Vision track without a backward compatible base
     * layer
     * @throws MediaException if the content cannot be handled for another reason
     */
    public HevcDecoder(VideoTrack track) throws MediaException {
        this(track, HevcDecoderOptions.defaults());
    }

    /**
     * Constructs a decoder for a track.
     *
     * <p>The parameter sets of the track's configuration are read here. A configuration that holds coded pictures,
     * as an Annex B one may, is read up to the first of them; the rest is decoded with the first packet, which a
     * corrupt picture of it fails.
     *
     * @param track the track to decode
     * @param options the decoder settings
     * @throws IllegalArgumentException if the track is not an HEVC track
     * @throws MediaException.Malformed if the track's configuration record is corrupt
     * @throws MediaException.Unsupported if the track is a Dolby Vision track without a backward compatible base
     * layer and {@link HevcDecoderOptions#dolbyVisionBaseLayer()} is clear
     * @throws MediaException if the content cannot be handled for another reason
     */
    public HevcDecoder(VideoTrack track, HevcDecoderOptions options) throws MediaException {
        Objects.requireNonNull(track, "track");
        Objects.requireNonNull(options, "options");
        if (track.codec() != Codec.HEVC) {
            throw new IllegalArgumentException(track.codec() + " is not an HEVC track");
        }
        var dolbyVision = track.dolbyVision().orElse(null);
        if (dolbyVision != null && !dolbyVision.isBackwardCompatible() && !options.dolbyVisionBaseLayer()) {
            throw new MediaException.Unsupported.Feature("dolby vision reconstruction", "Dolby Vision profile "
                    + dolbyVision.profile() + " has no backward compatible base layer; decode it through VideoDecoders,"
                    + " which reconstructs its pictures, or set dolbyVisionBaseLayer to decode its base layer as plain"
                    + " video");
        }
        this.options = options;
        // TODO: decode the tiles of a picture concurrently too; pictures and wavefront rows already
        // overlap when options.threads() allows it
        this.engine = new HevcDecoderEngine(options.limits(), options.hashVerification(),
                options.threads() == 0 ? ParallelBands.THREADS : options.threads(),
                options.outputLayerSet().orElse(-1), options.alpha());
        engine.rejectDolbyVisionProfile5(!options.dolbyVisionBaseLayer() && dolbyVision == null);
        this.timeBase = track.timeBase();
        this.trackFrameDuration = track.frameRate()
                .map(rate -> Math.max(0, rate.invert().rescale(1, timeBase)))
                .orElse(0L);
        this.lengthSize = loadConfiguration(track.codecConfig().orElse(null));
    }

    /**
     * {@return the options this decoder was constructed with}
     */
    public HevcDecoderOptions options() {
        return options;
    }

    /**
     * Loads the parameter sets of a codec configuration, whose units from its first coded picture on are kept for
     * {@link #decodeConfiguration()}.
     *
     * @param config the codec configuration, or {@code null}
     * @return the NAL unit length prefix size of the packets, or 0 for Annex B packets
     * @throws MediaException.Malformed if the configuration record is corrupt
     * @throws MediaException if the content cannot be handled for another reason
     */
    private int loadConfiguration(byte[] config) throws MediaException {
        if (config == null || config.length == 0) {
            return 0;
        }
        if (NalRecords.looksLikeHevc(config)) {
            var record = NalRecords.parseHevcStrict(config);
            loadConfiguration(record.parameterSets());
            return record.lengthSize();
        }
        if (NalUnits.looksLikeAnnexB(config)) {
            loadConfiguration(NalUnits.splitAnnexB(config));
        }
        return 0;
    }

    /**
     * Takes the NAL units of the configuration up to the first coded picture, which only set state, and keeps the
     * others.
     *
     * @param units the NAL units of the configuration
     * @throws MediaException if a unit taken is corrupt or cannot be handled for another reason
     */
    private void loadConfiguration(List<byte[]> units) throws MediaException {
        engine.beginPacket(Packet.NO_TIMESTAMP, 0);
        for (var i = 0; i < units.size(); i++) {
            var unit = units.get(i);
            if (unit.length > 0 && HevcNal.isSlice(unit[0] >> 1 & 0x3F)) {
                configuration = new ArrayDeque<>(units.subList(i, units.size()));
                return;
            }
            Uninterruptible.<MediaException>run(() -> engine.decodeNal(unit, 0, unit.length));
        }
    }

    /**
     * Decodes the rest of a configuration that holds coded pictures, as a packet without a timestamp that comes
     * before the first one.
     *
     * @throws MediaException if the configuration is corrupt or cannot be handled for another reason; none of it stays
     * due
     * @throws InterruptedException if the thread is interrupted; the units the engine did not take stay due
     */
    private void decodeConfiguration() throws MediaException, InterruptedException {
        var interrupted = false;
        try {
            while (!configuration.isEmpty()) {
                ParallelBands.checkStop();
                var unit = configuration.peek();
                engine.decodeNal(unit, 0, unit.length);
                configuration.remove();
            }
        } catch (InterruptedException exception) {
            interrupted = true;
            throw exception;
        } finally {
            if (!interrupted) {
                configuration = null;
            }
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>Packets may follow {@link #finish()}.
     *
     * @throws IllegalStateException if the output of the previous call is not drained, or the decoder is closed
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public void decode(Packet packet) throws MediaException, InterruptedException {
        Objects.requireNonNull(packet, "packet");
        ensureOpen();
        output.requireDrained();
        ParallelBands.checkStop();
        submitted = packet;
        begun = false;
        ended = false;
        fed = 0;
        output.open();
    }

    /**
     * Decodes the packet that is due, keeping the failure for the poll after the frames it makes due.
     *
     * <p>Each NAL unit is a unit of work, and so is each row of coding tree blocks of a picture the calling thread
     * decodes and each picture in flight waited for: the interrupt status is checked before each NAL unit and before
     * the end of the access unit, and an interrupt leaves the units not taken due, with the engine as it was after
     * the last unit it took, except for the progress of the pictures it decodes, which the next poll continues.
     *
     * @throws InterruptedException if the thread is interrupted; the rest of the packet stays due
     */
    private void decodeSubmitted() throws InterruptedException {
        var packet = submitted;
        var taken = false;
        var interrupted = false;
        try (var _ = ParallelBands.operation(operation)) {
            if (configuration != null) {
                decodeConfiguration();
            }
            if (!begun) {
                engine.beginPacket(packet.pts(), packet.duration());
                begun = true;
            }
            var data = packet.data();
            reached = 0;
            if (lengthSize > 0
                    && !(NalUnits.looksLikeAnnexB(data) && !NalUnits.isLengthPrefixed(data, lengthSize))) {
                feedLengthPrefixed(data);
                if (!ended) {
                    ParallelBands.checkStop();
                    engine.endAccessUnit();
                    ended = true;
                }
            } else {
                NalUnits.forEachAnnexB(data, this::feedNal);
            }
            engine.settleOutput();
            taken = true;
            // the layers refused while the packet was decoded, the base layer of the packet being decoded
            refused();
        } catch (MediaException exception) {
            taken = true;
            failure = exception;
        } catch (InterruptedException exception) {
            interrupted = true;
            throw exception;
        } finally {
            if (!taken && !interrupted) {
                // an unchecked exception or an error ends the packet
                discardDue();
                submitted = null;
                begun = false;
                ended = false;
                fed = 0;
            }
        }
        submitted = null;
        begun = false;
        ended = false;
        fed = 0;
    }

    /**
     * Feeds one NAL unit of the packet being decoded to the engine, unless the engine took it before an interrupt.
     *
     * @param data the packet payload
     * @param offset the index of the unit's header byte
     * @param length the unit length in bytes
     * @throws MediaException if the unit is corrupt or cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted before the unit
     */
    private void feedNal(byte[] data, int offset, int length) throws MediaException, InterruptedException {
        if (reached++ < fed) {
            return;
        }
        ParallelBands.checkStop();
        engine.decodeNal(data, offset, length);
        fed = reached;
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalStateException if the decoder is closed
     * @throws MediaException.Malformed if the packet is corrupt
     * @throws MediaException.Unsupported if the packet uses a coding tool this decoder lacks
     * @throws MediaException.LimitExceeded if the coded picture exceeds the decoder's limits
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public VideoFrame poll() throws MediaException, InterruptedException {
        ensureOpen();
        ParallelBands.checkStop();
        if (!output.take()) {
            return null;
        }
        if (submitted != null || endDue) {
            try {
                if (submitted != null) {
                    decodeSubmitted();
                } else {
                    endStream();
                }
            } catch (InterruptedException exception) {
                output.open();
                throw exception;
            }
        }
        var converted = false;
        try (var _ = ParallelBands.operation(operation)) {
            while (ready.isEmpty() && convertNext()) {
                // some pictures complete no frame, some several
            }
            converted = true;
        } finally {
            if (!converted) {
                discardDue();
            }
        }
        var frame = ready.poll();
        if (frame != null) {
            output.open();
            return frame;
        }
        var raised = failure;
        if (raised != null) {
            failure = null;
            throw raised;
        }
        return null;
    }

    /**
     * Converts the next picture of the engine, then at the end of the stream the fields still waiting for their pair,
     * into {@link #ready}.
     *
     * @return whether there was anything to convert
     */
    private boolean convertNext() throws MediaException.Malformed, MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded {
        var picture = engine.next();
        if (picture != null) {
            convert(picture);
            return true;
        }
        if (!finishing) {
            return false;
        }
        finishing = false;
        for (var layer : layerOutputs) {
            if (layer != null) {
                releaseHeldField(layer);
                layer.resetPersistence();
                layer.alphaWidth = 0;
            }
        }
        return true;
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalStateException if the output of the previous call is not drained, or the decoder is closed
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public void finish() throws MediaException, InterruptedException {
        ensureOpen();
        output.requireDrained();
        ParallelBands.checkStop();
        endDue = true;
        endBegun = false;
        output.open();
    }

    /**
     * Completes the end of the stream that is due: finishes the last picture, waits for every picture in flight and
     * outputs the pictures still buffered, keeping the failure for the poll after the frames it makes due.
     *
     * @throws InterruptedException if the thread is interrupted while it decodes or waits for a picture; the end
     * stays due and the next poll continues it
     */
    private void endStream() throws InterruptedException {
        var flushed = false;
        var interrupted = false;
        try (var _ = ParallelBands.operation(operation)) {
            if (configuration != null) {
                decodeConfiguration();
            }
            if (!endBegun) {
                engine.finishStream();
                endBegun = true;
            }
            engine.settleAll();
            engine.flush();
            flushed = true;
            refused();
        } catch (MediaException exception) {
            flushed = true;
            failure = exception;
        } catch (InterruptedException exception) {
            interrupted = true;
            throw exception;
        } finally {
            if (!interrupted) {
                if (!flushed) {
                    // an unchecked exception or an error ends the stream
                    discardDue();
                }
                endDue = false;
            }
        }
        finishing = true;
    }

    /**
     * Keeps the oldest refusal of the layers of an output layer set the engine recorded, if any, as the failure the
     * poll after the frames due raises; the base layer of the stream keeps decoding.
     */
    private void refused() {
        var refusal = engine.takeLayerRefusal();
        if (refusal != null) {
            failure = refusal;
        }
    }

    /**
     * Gives up the frames due after a call that ends with an exception it does not keep for a poll, so that the
     * output is drained and the polls after the next packet return only frames of that packet or later.
     */
    private void discardDue() {
        while (engine.next() != null) {
            // returns the pictures still due to the engine
        }
        ready.clear();
        finishing = false;
        failure = null;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        configuration = null;
        ready.clear();
        Arrays.fill(layerOutputs, null);
        try (var _ = ParallelBands.operation(operation)) {
            engine.close();
        }
    }

    /**
     * Rejects calls after {@link #close()}.
     *
     * @throws IllegalStateException if the decoder is closed
     */
    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("decoder is closed");
        }
    }

    /**
     * Feeds the NAL units of a length-prefixed packet to the engine.
     *
     * @param data the packet payload
     * @throws MediaException.Malformed if a length prefix runs past the end of the packet
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    private void feedLengthPrefixed(byte[] data) throws MediaException, InterruptedException {
        var broken = NalUnits.forEachLengthPrefixed(data, lengthSize, this::feedNal);
        if (broken < data.length) {
            if (broken + lengthSize > data.length) {
                throw new MediaException.Malformed("truncated NAL unit length prefix");
            }
            throw new MediaException.Malformed("NAL unit length " + NalUnits.readLength(data, broken, lengthSize)
                    + " exceeds the packet");
        }
    }

    /**
     * Returns the output state of a layer, creating it with the layer's first frame.
     *
     * @param layerId the layer identifier
     * @return the state
     */
    private LayerOutput layerOutput(int layerId) {
        var layer = layerOutputs[layerId];
        if (layer == null) {
            layer = new LayerOutput();
            layerOutputs[layerId] = layer;
        }
        return layer;
    }

    /**
     * Converts a decoded picture into a {@link VideoFrame} and makes it ready, or, for a
     * field of a sequence of fields, weaves it into the frame of its pair.
     *
     * <p>When the conformance window crops nothing on the left or top, a frame picture whose
     * samples are already in the requested sample size and depth (8-bit planes, or 16-bit planes of
     * one bit depth with {@link HevcDecoderOptions#highBitDepth()}) is handed out as a view of the
     * engine's planes, with the coded width as its row stride; the engine writes those planes again
     * only once its next picture is taken. Other pictures are copied into a recycled picture, narrowed
     * when deeper than 8 bits or with the shallower component shifted up when the depths differ.
     *
     * @param frame the engine's picture
     */
    private void convert(HevcFrame frame) throws MediaException.Malformed, MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded {
        var layer = layerOutput(frame.layerId);
        var sps = frame.sps;
        window(sps);
        var keyframe = frame.irap || frame.recoveryPoint && frame.intraOnly;
        var grain = layer.grainPersistence.resolve(frame.newSequence, frame.filmGrain);
        var packing = layer.packingPersistence.resolve(frame.newSequence, frame.framePacking);
        var orientation = layer.orientationPersistence.resolve(frame.newSequence, frame.orientation);
        var viewing = layer.viewingOutput.resolve(frame.newSequence, frame.viewing, packing);
        var metadata = layer.metadataOutput.resolve(frame.newSequence, frame.metadata, frame.dolbyVisionRpu);
        var source = grain != null && options.filmGrain() ? withFilmGrain(frame, grain) : decoded.of(frame);
        var view = frame.layered ? layerOf(frame) : null;
        var depthOut = options.highBitDepth() && sps.pictureBitDepth() > 8 ? sps.pictureBitDepth() : 8;
        var hasAlpha = prepareAlpha(layer, frame, windowWidth, windowHeight, depthOut);
        var damaged = frame.damaged || hasAlpha && frame.alpha != null && frame.alpha.damaged;
        if (sps.fieldSeq || isField(frame.picStruct)) {
            convertField(layer, frame, source, keyframe, packing, orientation, viewing, metadata, view, hasAlpha,
                    damaged);
            return;
        }
        releaseHeldField(layer);
        var sideData = withCaptions(MetadataSei.merge(sideData(ViewingSei.merge(DisplaySei.sideData(
                DisplaySei.fieldOrder(frame.picStruct), DisplaySei.repeatedFields(frame.picStruct), packing,
                orientation), viewing), view), metadata), frame.closedCaptions);
        var left = windowLeft;
        var top = windowTop;
        var width = windowWidth;
        var height = windowHeight;
        var format = chromaFormat(sps);
        var color = frame.color;
        var depth = sps.pictureBitDepth();
        Picture result;
        var uncropped = left == 0 && top == 0;
        if (uncropped && source.eightBit()) {
            var builder = YuvPicture.builder().size(width, height).chromaFormat(format).color(color)
                    .luma(source.y8, source.width);
            if (source.cb8 != null) {
                builder.chroma(source.cb8, source.cr8, source.chromaWidth);
            }
            if (hasAlpha) {
                builder.alpha(layer.alpha8, width);
            }
            result = builder.build();
        } else if (uncropped && depth > 8 && options.highBitDepth() && !sps.mixedBitDepth()) {
            var builder = Yuv16Picture.builder().size(width, height).chromaFormat(format).bitDepth(depth).color(color)
                    .luma(source.y, source.width);
            if (source.cb != null) {
                builder.chroma(source.cb, source.cr, source.chromaWidth);
            }
            if (hasAlpha) {
                builder.alpha(layer.alpha16, width);
            }
            result = builder.build();
        } else if (depth > 8 && options.highBitDepth()) {
            var target = layer.widePicture;
            if (!matches(target, width, height, format, depth, color, hasAlpha)) {
                target = Yuv16Picture.allocate(width, height, format, depth, hasAlpha, color);
                layer.widePicture = target;
            }
            copyWide(source, sps, target, left, top, width, height, 0, 1);
            if (hasAlpha) {
                Planes.copy(layer.alpha16, 0, width, target.alpha(), 0, target.alphaStride(), width, height);
            }
            result = target;
        } else {
            var target = layer.picture;
            if (!matches(target, width, height, format, 0, color, hasAlpha)) {
                target = YuvPicture.allocate(width, height, format, hasAlpha, color);
                layer.picture = target;
            }
            copyNarrow(source, sps, target, left, top, width, height, 0, 1);
            if (hasAlpha) {
                Planes.copy(layer.alpha8, 0, width, target.alpha(), 0, target.alphaStride(), width, height);
            }
            result = target;
        }
        if (hasAlpha && layer.alphaPremultiplied) {
            result = HeifPictures.unpremultiply(result);
        }
        var duration = frame.duration > 0 ? frame.duration : repeated(frameDuration(sps), frame.picStruct);
        var pts = resolvePts(layer, frame.pts, duration);
        ready.add(new VideoFrame(result, pts, duration > 0 ? duration : Track.UNKNOWN_DURATION, keyframe,
                sideData, damaged));
    }

    /**
     * Returns the layer a frame names in its side data.
     *
     * @param frame the engine's picture
     * @return the layer
     */
    private static VideoLayer layerOf(HevcFrame frame) {
        var type = switch (frame.auxId) {
            case 0 -> VideoLayer.Type.PRIMARY;
            case HevcVps.AUX_ALPHA -> VideoLayer.Type.ALPHA;
            case HevcVps.AUX_DEPTH -> VideoLayer.Type.DEPTH;
            default -> VideoLayer.Type.AUXILIARY;
        };
        return new VideoLayer(frame.layerId, Math.max(0, frame.viewId), type);
    }

    /**
     * Adds the layer of a frame to its display information.
     *
     * @param sideData the display information of the SEI messages
     * @param view the layer, or {@code null} when the frame does not name one
     * @return the display information
     */
    private static FrameSideData sideData(FrameSideData sideData, VideoLayer view) {
        return view == null ? sideData : sideData.toBuilder().layer(view).build();
    }

    /**
     * Adds the caption data of a picture to display information, after the caption data it already holds (that of
     * the first field of a woven frame).
     *
     * @param sideData the display information
     * @param captions the {@code cc_data} constructs of the picture, or {@code null}
     * @return the display information
     */
    private static FrameSideData withCaptions(FrameSideData sideData, byte[] captions) {
        if (captions == null || captions.length < 3) {
            return sideData;
        }
        var whole = Arrays.copyOf(captions, captions.length - captions.length % 3);
        var held = sideData.closedCaptions().orElse(null);
        if (held != null) {
            var joined = Arrays.copyOf(held, held.length + whole.length);
            System.arraycopy(whole, 0, joined, held.length, whole.length);
            whole = joined;
        }
        return sideData.toBuilder().closedCaptions(whole).build();
    }

    /**
     * Computes the alpha plane of a frame from the alpha picture attached to it, into the layer's
     * recycled alpha planes, or keeps the alpha of the last frame of its coded video sequence when
     * the access unit has no alpha picture.
     *
     * @param layer the output state of the frame's layer
     * @param frame the engine's picture
     * @param width the width of the frame's window
     * @param height the height of the frame's window
     * @param depth the bit depth of the output picture: 8, or the depth of a {@link Yuv16Picture}
     * @return whether the frame has an alpha plane
     */
    private boolean prepareAlpha(LayerOutput layer, HevcFrame frame, int width, int height, int depth)
            throws MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                   MediaException.CapacityExceeded {
        var alpha = frame.alpha;
        if (alpha == null) {
            if (frame.newSequence) {
                layer.alphaWidth = 0;
            }
            return layer.alphaWidth == width && layer.alphaHeight == height && (depth > 8) == (layer.alpha16 != null);
        }
        var sps = alpha.sps;
        var left = sps.cropLeft;
        var top = sps.cropTop;
        var alphaWidth = sps.width - sps.cropLeft - sps.cropRight;
        var alphaHeight = sps.height - sps.cropTop - sps.cropBottom;
        var sourceDepth = sps.bitDepthLuma;
        // the alpha picture is read in place when it has the size of the frame's window, the usual case
        byte[] samples8 = alpha.eightBit() ? alpha.y8 : null;
        short[] samples16 = alpha.eightBit() ? null : alpha.y;
        var origin = top * alpha.width + left;
        var stride = alpha.width;
        if (alphaWidth != width || alphaHeight != height) {
            Picture luma;
            if (alpha.eightBit()) {
                luma = HeifPictures.lumaPicture(alpha.y8, origin, alpha.width, alphaWidth, alphaHeight);
            } else {
                luma = HeifPictures.lumaPicture(alpha.y, origin, alpha.width, alphaWidth, alphaHeight, sourceDepth);
            }
            switch (HeifPictures.resampleAlpha(luma, width, height)) {
                case YuvPicture yuv -> {
                    samples8 = yuv.y();
                    samples16 = null;
                    stride = yuv.yStride();
                }
                case Yuv16Picture yuv -> {
                    samples8 = null;
                    samples16 = yuv.y();
                    stride = yuv.yStride();
                }
                default -> throw new IllegalStateException("resampled alpha is not a luma picture");
            }
            origin = 0;
        }
        var info = alpha.alphaChannel;
        var maxIn = (1 << sourceDepth) - 1;
        int transparent;
        int opaque;
        if (info != null) {
            transparent = info.transparent();
            opaque = info.opaque();
        } else if (sps.videoSignalTypePresent && !sps.fullRange) {
            transparent = 16 << (sourceDepth - 8);
            opaque = 235 << (sourceDepth - 8);
        } else {
            transparent = 0;
            opaque = maxIn;
        }
        var size = width * height;
        if (depth > 8) {
            if (layer.alpha16 == null || layer.alpha16.length < size) {
                layer.alpha16 = new short[size];
            }
            layer.alpha8 = null;
        } else {
            if (layer.alpha8 == null || layer.alpha8.length < size) {
                layer.alpha8 = new byte[size];
            }
            layer.alpha16 = null;
        }
        var lut = alphaLut(layer, info, transparent, opaque, sourceDepth, depth);
        var last = lut.length - 1;
        for (var y = 0; y < height; y++) {
            var row = origin + y * stride;
            var target = y * width;
            if (depth > 8) {
                var plane = layer.alpha16;
                for (var x = 0; x < width; x++) {
                    var sample = samples8 != null ? samples8[row + x] & 0xFF : samples16[row + x] & 0xFFFF;
                    plane[target + x] = (short) lut[Math.min(sample, last)];
                }
            } else {
                var plane = layer.alpha8;
                for (var x = 0; x < width; x++) {
                    var sample = samples8 != null ? samples8[row + x] & 0xFF : samples16[row + x] & 0xFFFF;
                    plane[target + x] = (byte) lut[Math.min(sample, last)];
                }
            }
        }
        layer.alphaWidth = width;
        layer.alphaHeight = height;
        layer.alphaPremultiplied = info != null && info.useIdc() == 1;
        return true;
    }

    /**
     * Returns the alpha value of every decoded alpha sample, kept by the layer while the
     * interpretation stays the same: the interpretation value of the alpha channel information
     * message, mapped from the transparent value (0) to the opaque value (full scale) with rounding
     * and clamped, every sample full scale when the two values are equal.
     *
     * @param layer the output state of the frame's layer, which keeps the table
     * @param info the alpha channel information message, or {@code null}
     * @param transparent the sample value that is transparent
     * @param opaque the sample value that is opaque
     * @param sourceDepth the bit depth of the alpha samples
     * @param depth the bit depth of the alpha plane
     * @return the table, indexed by decoded sample
     */
    private static int[] alphaLut(LayerOutput layer, HevcSei.AlphaChannel info, int transparent, int opaque,
                                  int sourceDepth, int depth) {
        var key = ((long) transparent << 34) | ((long) opaque << 16) | (sourceDepth << 8) | depth;
        if (layer.alphaLut != null && layer.alphaLutKey == key && Objects.equals(layer.alphaLutInfo, info)) {
            return layer.alphaLut;
        }
        var maxOut = (1 << depth) - 1;
        var range = opaque - transparent;
        var lut = new int[1 << sourceDepth];
        for (var sample = 0; sample < lut.length; sample++) {
            var interpreted = info != null ? info.interpret(sample) : sample;
            if (range == 0) {
                lut[sample] = maxOut;
            } else {
                var numerator = (long) (interpreted - transparent) * maxOut;
                lut[sample] = (int) Math.clamp(Math.floorDiv(2 * numerator + range, 2L * range), 0, maxOut);
            }
        }
        layer.alphaLut = lut;
        layer.alphaLutKey = key;
        layer.alphaLutInfo = info;
        return lut;
    }

    /**
     * Returns the samples of a picture with the film grain a film grain characteristics message
     * describes, rendered on the whole decoded picture before any cropping, or its decoded samples
     * when the message is not one the renderer supports.
     *
     * @param frame the engine's picture
     * @param grain the film grain characteristics message that applies to the picture
     * @return the samples, recycled for the next picture
     */
    private Source withFilmGrain(HevcFrame frame, FilmGrainParameters grain) {
        var sps = frame.sps;
        var described = sps.colorPrimaries != 2 || sps.transferCharacteristics != 2 || sps.matrixCoefficients != 2;
        if (!grain.renderable(sps.bitDepthLuma, sps.bitDepthChroma, sps.fullRange, described, sps.colorPrimaries,
                sps.transferCharacteristics, sps.matrixCoefficients)) {
            return decoded.of(frame);
        }
        if (grainSynthesizer == null) {
            grainSynthesizer = new FilmGrainSynthesizer();
        }
        var target = grained.fit(frame);
        var threads = options.threads() == 0 ? ParallelBands.THREADS : options.threads();
        var poc = frame.outputPoc;
        var format = sps.chromaFormatIdc;
        var components = frame.chromaWidth > 0 ? 3 : 1;
        for (var c = 0; c < components; c++) {
            var w = c == 0 ? frame.width : frame.chromaWidth;
            var h = c == 0 ? frame.height : frame.chromaHeight;
            if (frame.eightBit()) {
                var src = c == 0 ? frame.y8 : c == 1 ? frame.cb8 : frame.cr8;
                var dst = c == 0 ? target.y8 : c == 1 ? target.cb8 : target.cr8;
                grainSynthesizer.apply(grain, poc, c, format, src, 0, w, dst, 0, w, w, h, threads);
            } else {
                var src = c == 0 ? frame.y : c == 1 ? frame.cb : frame.cr;
                var dst = c == 0 ? target.y : c == 1 ? target.cb : target.cr;
                var depth = c == 0 ? sps.bitDepthLuma : sps.bitDepthChroma;
                grainSynthesizer.apply(grain, poc, c, format, depth, src, 0, w, dst, 0, w, w, h, threads);
            }
        }
        return target;
    }

    /**
     * The sample planes of a picture being output: the engine's or a copy with film grain, laid
     * out as the engine lays them out.
     */
    private static final class Source {
        byte[] y8;

        byte[] cb8;

        byte[] cr8;

        short[] y;

        short[] cb;

        short[] cr;

        /**
         * The luma row stride, the coded width.
         */
        int width;

        /**
         * The chroma row stride, or 0 without chroma.
         */
        int chromaWidth;

        /**
         * Points these planes at a picture's.
         *
         * @param frame the picture
         * @return these planes
         */
        Source of(HevcFrame frame) {
            y8 = frame.y8;
            cb8 = frame.cb8;
            cr8 = frame.cr8;
            y = frame.y;
            cb = frame.cb;
            cr = frame.cr;
            width = frame.width;
            chromaWidth = frame.chromaWidth;
            return this;
        }

        /**
         * Makes these planes the size and sample size of a picture's, keeping the arrays that fit.
         *
         * @param frame the picture
         * @return these planes
         */
        Source fit(HevcFrame frame) {
            var lumaSize = frame.width * frame.height;
            var chromaSize = frame.chromaWidth * frame.chromaHeight;
            var chroma = frame.chromaWidth > 0;
            if (frame.eightBit()) {
                y8 = sized(y8, lumaSize);
                cb8 = chroma ? sized(cb8, chromaSize) : null;
                cr8 = chroma ? sized(cr8, chromaSize) : null;
                y = null;
                cb = null;
                cr = null;
            } else {
                y = sized(y, lumaSize);
                cb = chroma ? sized(cb, chromaSize) : null;
                cr = chroma ? sized(cr, chromaSize) : null;
                y8 = null;
                cb8 = null;
                cr8 = null;
            }
            width = frame.width;
            chromaWidth = frame.chromaWidth;
            return this;
        }

        /**
         * {@return whether the samples are in the 8-bit planes}
         */
        boolean eightBit() {
            return y8 != null;
        }

        /**
         * Returns an 8-bit plane of at least a size, reusing a recycled one.
         *
         * @param plane the recycled plane, or {@code null}
         * @param size the samples needed
         * @return the plane
         */
        private static byte[] sized(byte[] plane, int size) {
            return plane != null && plane.length >= size ? plane : new byte[size];
        }

        /**
         * Returns a 16-bit plane of at least a size, reusing a recycled one.
         *
         * @param plane the recycled plane, or {@code null}
         * @param size the samples needed
         * @return the plane
         */
        private static short[] sized(short[] plane, int size) {
            return plane != null && plane.length >= size ? plane : new short[size];
        }
    }

    /**
     * Weaves a field into a frame: the field waits for the next field of its layer in output order
     * when the two pair up, and a field without a pair is output alone, its missing field mid-gray.
     *
     * <p>The parity of a field is the {@code pic_struct} of its picture timing SEI message: top for
     * 1, 9 and 11, bottom for 2, 10 and 12. Without one, the field takes the parity opposite to
     * the waiting field, or top when no field waits. Two consecutive fields pair up when their
     * parities differ, their sequences describe frames of the same size, format and color, and
     * neither the waiting field is to pair with its previous field ({@code pic_struct} 9 or 10) nor
     * the new one with its next field (11 or 12).
     *
     * <p>The woven frame carries the frame packing, display orientation and viewing entries of its first field, its
     * distribution metadata completed by that of its second field, and the parity of the first field as its scan.
     *
     * @param layer the output state of the field's layer
     * @param frame the engine's picture of the field
     * @param source the samples of the field
     * @param keyframe whether the field is a keyframe, which makes its frame one when it comes
     * first
     * @param packing the frame packing arrangement message that applies to the field, or
     * {@code null}
     * @param orientation the display orientation message that applies to the field, or
     * {@code null}
     * @param viewing the viewing entries that apply to the field
     * @param metadata the distribution metadata entries that apply to the field
     * @param view the layer the frame names, or {@code null}
     * @param hasAlpha whether the field has an alpha plane in the layer's alpha planes
     * @param damaged whether the field is damaged, which damages its frame
     */
    private void convertField(LayerOutput layer, HevcFrame frame, Source source, boolean keyframe,
                              DisplaySei.FramePackingMessage packing, DisplaySei.OrientationMessage orientation,
                              FrameSideData viewing, FrameSideData metadata, VideoLayer view, boolean hasAlpha,
                              boolean damaged)
            throws MediaException.Unsupported, MediaException.CapacityExceeded {
        var sps = frame.sps;
        var picStruct = frame.picStruct;
        var parity = switch (picStruct) {
            case 1, 9, 11 -> TOP;
            case 2, 10, 12 -> BOTTOM;
            default -> layer.held != null ? 1 - layer.heldParity : TOP;
        };
        var pairedWithPrevious = picStruct == 9 || picStruct == 10;
        var pairedWithNext = picStruct == 11 || picStruct == 12;
        var duration = frame.duration > 0 ? frame.duration : frameDuration(sps);
        var pts = resolvePts(layer, frame.pts, duration);
        var width = windowWidth;
        var height = windowHeight * 2;
        var format = chromaFormat(sps);
        var depth = options.highBitDepth() && sps.pictureBitDepth() > 8 ? sps.pictureBitDepth() : 0;
        var color = frame.color;
        if (layer.held != null) {
            if (!pairedWithNext && parity != layer.heldParity
                    && matches(layer.held, width, height, format, depth, color, hasAlpha)) {
                writeField(layer, frame, source, layer.held, parity, hasAlpha);
                var frameDuration = layer.heldDuration > 0 && duration > 0 ? layer.heldDuration + duration
                        : Track.UNKNOWN_DURATION;
                var result = layer.held;
                layer.held = null;
                ready.add(new VideoFrame(finish(layer, result), layer.heldPts, frameDuration, layer.heldKeyframe,
                        withCaptions(MetadataSei.merge(layer.heldSideData, metadata), frame.closedCaptions),
                        layer.heldDamaged || damaged));
                return;
            }
            releaseHeldField(layer);
        }
        Picture target;
        if (depth > 0) {
            if (!matches(layer.wovenWidePicture, width, height, format, depth, color, hasAlpha)) {
                layer.wovenWidePicture = Yuv16Picture.allocate(width, height, format, depth, hasAlpha, color);
            }
            target = layer.wovenWidePicture;
        } else {
            if (!matches(layer.wovenPicture, width, height, format, 0, color, hasAlpha)) {
                layer.wovenPicture = YuvPicture.allocate(width, height, format, hasAlpha, color);
            }
            target = layer.wovenPicture;
        }
        writeField(layer, frame, source, target, parity, hasAlpha);
        var sideData = withCaptions(MetadataSei.merge(sideData(ViewingSei.merge(DisplaySei.sideData(parity == TOP
                ? FieldOrder.TOP_FIRST : FieldOrder.BOTTOM_FIRST, 0, packing, orientation), viewing), view),
                metadata), frame.closedCaptions);
        if (pairedWithPrevious) {
            fillField(target, 1 - parity);
            ready.add(new VideoFrame(finish(layer, target), pts, duration > 0 ? duration : Track.UNKNOWN_DURATION,
                    keyframe, sideData, damaged));
            return;
        }
        layer.held = target;
        layer.heldParity = parity;
        layer.heldPts = pts;
        layer.heldDuration = duration;
        layer.heldKeyframe = keyframe;
        layer.heldSideData = sideData;
        layer.heldDamaged = damaged;
    }

    /**
     * Returns a woven frame as it is output: divided back into straight-alpha RGBA when its color
     * is premultiplied by its alpha, as it is otherwise.
     *
     * @param layer the output state of the frame's layer
     * @param picture the woven frame
     * @return the picture to output
     */
    private static Picture finish(LayerOutput layer, Picture picture) throws MediaException.Unsupported,
            MediaException.CapacityExceeded {
        var alpha = switch (picture) {
            case YuvPicture yuv -> yuv.hasAlpha();
            case Yuv16Picture yuv -> yuv.alpha() != null;
            default -> false;
        };
        return alpha && layer.alphaPremultiplied ? HeifPictures.unpremultiply(picture) : picture;
    }

    /**
     * Returns whether a {@code pic_struct} marks its picture as a field: 1, 2 and 9 to 12.
     *
     * @param picStruct the {@code pic_struct}, or -1
     * @return {@code true} for a field
     */
    private static boolean isField(int picStruct) {
        return picStruct == 1 || picStruct == 2 || picStruct >= 9 && picStruct <= 12;
    }

    /**
     * Outputs the field of a layer waiting for its pair, if any, as a frame whose other field is
     * mid-gray; the next woven frame takes another picture.
     *
     * @param layer the output state of the layer
     */
    private void releaseHeldField(LayerOutput layer) throws MediaException.Unsupported,
            MediaException.CapacityExceeded {
        var frame = layer.held;
        if (frame == null) {
            return;
        }
        layer.held = null;
        if (frame == layer.wovenPicture) {
            layer.wovenPicture = layer.releasedPicture;
            layer.releasedPicture = (YuvPicture) frame;
        } else if (frame == layer.wovenWidePicture) {
            layer.wovenWidePicture = layer.releasedWidePicture;
            layer.releasedWidePicture = (Yuv16Picture) frame;
        }
        fillField(frame, 1 - layer.heldParity);
        ready.add(new VideoFrame(finish(layer, frame), layer.heldPts,
                layer.heldDuration > 0 ? layer.heldDuration : Track.UNKNOWN_DURATION, layer.heldKeyframe,
                layer.heldSideData, layer.heldDamaged));
    }

    /**
     * Copies the cropped samples of a field, and its alpha, into the rows of one parity of a woven
     * frame.
     *
     * @param layer the output state of the field's layer, holding its alpha planes
     * @param frame the decoded field
     * @param source the samples of the field
     * @param target the woven frame, a {@link YuvPicture} or a {@link Yuv16Picture}
     * @param parity {@link #TOP} for the even rows, {@link #BOTTOM} for the odd rows
     * @param hasAlpha whether the field has an alpha plane
     */
    private void writeField(LayerOutput layer, HevcFrame frame, Source source, Picture target, int parity,
                            boolean hasAlpha) {
        var sps = frame.sps;
        window(sps);
        if (target instanceof Yuv16Picture wide) {
            copyWide(source, sps, wide, windowLeft, windowTop, windowWidth, windowHeight, parity, 2);
            if (hasAlpha && wide.alpha() != null) {
                Planes.copy(layer.alpha16, 0, windowWidth, wide.alpha(), parity * wide.alphaStride(),
                        2 * wide.alphaStride(), windowWidth, windowHeight);
            }
        } else {
            var narrow = (YuvPicture) target;
            copyNarrow(source, sps, narrow, windowLeft, windowTop, windowWidth, windowHeight, parity, 2);
            if (hasAlpha && narrow.hasAlpha()) {
                Planes.copy(layer.alpha8, 0, windowWidth, narrow.alpha(), parity * narrow.alphaStride(),
                        2 * narrow.alphaStride(), windowWidth, windowHeight);
            }
        }
    }

    /**
     * Fills the rows of one parity of a woven frame with mid-gray: {@code 1 << (d - 1)} at bit
     * depth {@code d}; its alpha rows become opaque.
     *
     * @param target the woven frame, a {@link YuvPicture} or a {@link Yuv16Picture}
     * @param parity {@link #TOP} for the even rows, {@link #BOTTOM} for the odd rows
     */
    private static void fillField(Picture target, int parity) {
        if (target instanceof Yuv16Picture wide) {
            var gray = (short) (1 << (wide.bitDepth() - 1));
            fillRows(wide.y(), wide.yStride(), wide.width(), wide.height(), parity, gray);
            if (wide.u() != null) {
                fillRows(wide.u(), wide.uvStride(), wide.chromaWidth(), wide.chromaHeight(), parity, gray);
                fillRows(wide.v(), wide.uvStride(), wide.chromaWidth(), wide.chromaHeight(), parity, gray);
            }
            if (wide.alpha() != null) {
                fillRows(wide.alpha(), wide.alphaStride(), wide.width(), wide.height(), parity,
                        (short) ((1 << wide.bitDepth()) - 1));
            }
            return;
        }
        var narrow = (YuvPicture) target;
        fillRows(narrow.y(), narrow.yStride(), narrow.width(), narrow.height(), parity, (byte) 128);
        if (narrow.u() != null) {
            fillRows(narrow.u(), narrow.uvStride(), narrow.chromaWidth(), narrow.chromaHeight(), parity, (byte) 128);
            fillRows(narrow.v(), narrow.uvStride(), narrow.chromaWidth(), narrow.chromaHeight(), parity, (byte) 128);
        }
        if (narrow.hasAlpha()) {
            fillRows(narrow.alpha(), narrow.alphaStride(), narrow.width(), narrow.height(), parity, (byte) 255);
        }
    }

    /**
     * Fills every second row of an 8-bit plane, starting at a given row.
     *
     * @param plane the samples to fill
     * @param stride the row stride
     * @param width the row width
     * @param height the number of rows
     * @param first the first row to fill, 0 or 1
     * @param value the sample value
     */
    private static void fillRows(byte[] plane, int stride, int width, int height, int first, byte value) {
        for (var row = first; row < height; row += 2) {
            Arrays.fill(plane, row * stride, row * stride + width, value);
        }
    }

    /**
     * Fills every second row of a 16-bit plane, starting at a given row.
     *
     * @param plane the samples to fill
     * @param stride the row stride
     * @param width the row width
     * @param height the number of rows
     * @param first the first row to fill, 0 or 1
     * @param value the sample value
     */
    private static void fillRows(short[] plane, int stride, int width, int height, int first, short value) {
        for (var row = first; row < height; row += 2) {
            Arrays.fill(plane, row * stride, row * stride + width, value);
        }
    }

    /**
     * Returns whether a recycled picture has the given size, format, sample depth, color and
     * alpha.
     *
     * @param picture the recycled picture, or {@code null}
     * @param width the required width
     * @param height the required height
     * @param format the chroma format
     * @param depth the bit depth of a {@link Yuv16Picture}, or 0 for a {@link YuvPicture}
     * @param color the color description
     * @param alpha whether the picture needs an alpha plane
     * @return {@code true} when the picture can be reused
     */
    private static boolean matches(Picture picture, int width, int height, ChromaFormat format, int depth,
                                   ColorInfo color, boolean alpha) {
        if (picture == null || picture.width() != width || picture.height() != height) {
            return false;
        }
        return switch (picture) {
            case Yuv16Picture wide -> depth > 0 && wide.bitDepth() == depth && wide.chromaFormat() == format
                    && wide.color().equals(color) && (wide.alpha() != null) == alpha;
            case YuvPicture narrow -> depth == 0 && narrow.chromaFormat() == format && narrow.color().equals(color)
                    && narrow.hasAlpha() == alpha;
            default -> false;
        };
    }

    /**
     * Computes the window of a picture that frames show: the conformance window, narrowed to the
     * VUI's default display window when {@link HevcDecoderOptions#defaultDisplayWindow()} is set and
     * the display window fits inside it.
     *
     * @param sps the sequence parameter set of the picture
     */
    private void window(HevcSps sps) {
        var left = sps.cropLeft;
        var top = sps.cropTop;
        var width = sps.width - sps.cropLeft - sps.cropRight;
        var height = sps.height - sps.cropTop - sps.cropBottom;
        if (options.defaultDisplayWindow() && sps.displayLeft + sps.displayRight < width
                && sps.displayTop + sps.displayBottom < height) {
            left += sps.displayLeft;
            top += sps.displayTop;
            width -= sps.displayLeft + sps.displayRight;
            height -= sps.displayTop + sps.displayBottom;
        }
        windowLeft = left;
        windowTop = top;
        windowWidth = width;
        windowHeight = height;
    }

    /**
     * Returns the chroma format of the pictures of a sequence.
     *
     * @param sps the sequence parameter set
     * @return the chroma format
     */
    private static ChromaFormat chromaFormat(HevcSps sps) {
        return switch (sps.chromaFormatIdc) {
            case 0 -> ChromaFormat.MONOCHROME;
            case 2 -> ChromaFormat.YUV422;
            case 3 -> ChromaFormat.YUV444;
            default -> ChromaFormat.YUV420;
        };
    }

    /**
     * Returns the timestamp of the next frame or field of a layer: its packet's, or, when the
     * packet had none and the duration is known, the end of the previous frame or field of the
     * layer (0 for the first), where a previous one of unknown duration lasts as long as this one.
     *
     * @param layer the output state of the layer
     * @param pts the timestamp of the picture's packet, or {@link Packet#NO_TIMESTAMP}
     * @param duration the duration of the picture, or 0 when unknown
     * @return the timestamp, or {@link Packet#NO_TIMESTAMP}
     */
    private static long resolvePts(LayerOutput layer, long pts, long duration) {
        if (pts == Packet.NO_TIMESTAMP && duration > 0) {
            pts = layer.lastPts == Packet.NO_TIMESTAMP ? 0
                    : layer.lastPts + (layer.lastDuration > 0 ? layer.lastDuration : duration);
        }
        if (pts != Packet.NO_TIMESTAMP) {
            layer.lastPts = pts;
            layer.lastDuration = duration;
        }
        return pts;
    }

    /**
     * Returns the display duration of a frame picture from the nominal picture duration and its
     * {@code pic_struct} (ITU-T H.265 Table D.2): one and a half periods for the three-field
     * structures 5 and 6, two for frame doubling (7), three for frame tripling (8), one otherwise.
     *
     * @param duration the nominal duration, or 0 when unknown
     * @param picStruct the {@code pic_struct}, or -1
     * @return the duration, or 0 when unknown
     */
    private static long repeated(long duration, int picStruct) {
        return switch (picStruct) {
            case 5, 6 -> duration * 3 / 2;
            case 7 -> duration * 2;
            case 8 -> duration * 3;
            default -> duration;
        };
    }

    /**
     * Copies the cropped samples of a picture into rows of an 8-bit picture, rounding deeper
     * samples to nearest.
     *
     * @param frame the samples of the picture
     * @param sps its sequence parameter set
     * @param target the output picture
     * @param left the first kept column, in luma samples, a multiple of the chroma subsampling
     * @param top the first kept row, in luma samples, a multiple of the chroma subsampling
     * @param width the cropped width
     * @param height the cropped height
     * @param firstRow the output row receiving the first kept row, 0 or 1
     * @param rowStep the output rows per picture row: 1, or 2 to write the rows of a field
     */
    private static void copyNarrow(Source frame, HevcSps sps, YuvPicture target, int left, int top, int width,
                                   int height, int firstRow, int rowStep) {
        var yOffset = firstRow * target.yStride();
        var yStride = target.yStride() * rowStep;
        var uvOffset = firstRow * target.uvStride();
        var uvStride = target.uvStride() * rowStep;
        var cw = target.chromaWidth();
        var ch = (height + (1 << sps.chromaShiftY) - 1) >> sps.chromaShiftY;
        var chromaOffset = (top >> sps.chromaShiftY) * frame.chromaWidth + (left >> sps.chromaShiftX);
        if (frame.eightBit()) {
            Planes.copy(frame.y8, top * frame.width + left, frame.width, target.y(), yOffset, yStride, width, height);
            if (frame.cb8 != null) {
                Planes.copy(frame.cb8, chromaOffset, frame.chromaWidth, target.u(), uvOffset, uvStride, cw, ch);
                Planes.copy(frame.cr8, chromaOffset, frame.chromaWidth, target.v(), uvOffset, uvStride, cw, ch);
            }
            return;
        }
        var narrow = Narrow.select();
        narrow.narrow(frame.y, top * frame.width + left, frame.width, target.y(), yOffset, yStride, width,
                height, sps.bitDepthLuma - 8);
        if (frame.cb != null) {
            narrow.narrow(frame.cb, chromaOffset, frame.chromaWidth, target.u(), uvOffset, uvStride, cw, ch,
                    sps.bitDepthChroma - 8);
            narrow.narrow(frame.cr, chromaOffset, frame.chromaWidth, target.v(), uvOffset, uvStride, cw, ch,
                    sps.bitDepthChroma - 8);
        }
    }

    /**
     * Copies the cropped samples of a picture into rows of a high bit depth picture of the
     * picture's bit depth, shifting the samples of a shallower component up to it.
     *
     * @param frame the samples of the picture
     * @param sps its sequence parameter set
     * @param target the output picture
     * @param left the first kept column, in luma samples, a multiple of the chroma subsampling
     * @param top the first kept row, in luma samples, a multiple of the chroma subsampling
     * @param width the cropped width
     * @param height the cropped height
     * @param firstRow the output row receiving the first kept row, 0 or 1
     * @param rowStep the output rows per picture row: 1, or 2 to write the rows of a field
     */
    private static void copyWide(Source frame, HevcSps sps, Yuv16Picture target, int left, int top, int width,
                                 int height, int firstRow, int rowStep) {
        var depth = target.bitDepth();
        copyShifted(frame.y, top * frame.width + left, frame.width, target.y(), firstRow * target.yStride(),
                target.yStride() * rowStep, width, height, depth - sps.bitDepthLuma);
        if (frame.cb != null) {
            var offset = (top >> sps.chromaShiftY) * frame.chromaWidth + (left >> sps.chromaShiftX);
            var cw = target.chromaWidth();
            var ch = (height + (1 << sps.chromaShiftY) - 1) >> sps.chromaShiftY;
            var shift = depth - sps.bitDepthChroma;
            var uvOffset = firstRow * target.uvStride();
            var uvStride = target.uvStride() * rowStep;
            copyShifted(frame.cb, offset, frame.chromaWidth, target.u(), uvOffset, uvStride, cw, ch, shift);
            copyShifted(frame.cr, offset, frame.chromaWidth, target.v(), uvOffset, uvStride, cw, ch, shift);
        }
    }

    /**
     * Copies a region of a 16-bit plane into an output plane, shifting every sample left.
     *
     * @param src the source plane
     * @param srcOffset the index of the region's top-left sample
     * @param srcStride the source row stride
     * @param dst the output plane
     * @param dstOffset the index of the first output sample
     * @param dstStride the output row stride
     * @param width the region width
     * @param height the region height
     * @param shift the left shift, from 0 to 8
     */
    private static void copyShifted(short[] src, int srcOffset, int srcStride, short[] dst, int dstOffset,
                                    int dstStride, int width, int height, int shift) {
        if (shift == 0) {
            Planes.copy(src, srcOffset, srcStride, dst, dstOffset, dstStride, width, height);
            return;
        }
        for (var y = 0; y < height; y++) {
            var from = srcOffset + y * srcStride;
            var to = dstOffset + y * dstStride;
            for (var x = 0; x < width; x++) {
                dst[to + x] = (short) (src[from + x] << shift);
            }
        }
    }

    /**
     * Returns the nominal frame duration in track time base units: from the track's frame rate,
     * or from the stream's VUI timing information, or 0 when neither is known.
     *
     * @param sps the sequence parameter set of the frame
     * @return the duration, or 0
     */
    private long frameDuration(HevcSps sps) {
        if (trackFrameDuration > 0) {
            return trackFrameDuration;
        }
        if (sps.timingInfoPresent && sps.numUnitsInTick > 0 && sps.timeScale > 0) {
            try {
                return Math.max(0, new Rational(sps.numUnitsInTick, sps.timeScale).rescale(1, timeBase));
            } catch (ArithmeticException | IllegalArgumentException ignored) {
                return 0;
            }
        }
        return 0;
    }
}

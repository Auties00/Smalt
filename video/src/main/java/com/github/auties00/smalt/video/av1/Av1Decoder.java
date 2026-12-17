/* Ports dav1d (src/obu.c, src/decode.c, src/recon_tmpl.c, src/refmvs.c, src/lib.c, src/thread_task.c and the
   *_tmpl.c DSP templates). Copyright (c) 2018-2025, VideoLAN and dav1d authors; BSD 2-Clause License.
   Modified for Smalt. */
package com.github.auties00.smalt.video.av1;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ChromaSiting;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ColorPrimaries;
import com.github.auties00.smalt.image.ColorRange;
import com.github.auties00.smalt.image.MatrixCoefficients;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.TransferCharacteristics;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.internal.codec.PendingOutput;
import com.github.auties00.smalt.internal.color.YcgcoR;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.internal.plane.Narrow;
import com.github.auties00.smalt.internal.plane.Planes;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.FrameSideData;
import com.github.auties00.smalt.video.VideoDecoder;
import com.github.auties00.smalt.video.VideoFrame;
import com.github.auties00.smalt.video.VideoLayer;
import com.github.auties00.smalt.video.av1.internal.Av1Context;
import com.github.auties00.smalt.video.av1.internal.Av1Picture;
import com.github.auties00.smalt.video.av1.internal.FilmGrainData;
import com.github.auties00.smalt.video.av1.internal.FrameHeader;
import com.github.auties00.smalt.video.av1.internal.SequenceHeader;
import com.github.auties00.smalt.video.av1.internal.YcgcoRgba;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Decodes an AV1 video track (AOMedia AV1 Bitstream and Decoding Process Specification) into
 * pictures.
 *
 * <p>The decoder implements the Main, High and Professional profiles: 8-bit, 10-bit and 12-bit
 * 4:2:0, 4:2:2, 4:4:4 and monochrome video with every coding tool of the specification, including
 * intra block copy, palette, chroma-from-luma, every compound and motion mode, warped and global
 * motion, switchable and dual interpolation filters, every transform, the deblocking filter, CDEF,
 * loop restoration, super-resolution, scaled references, segmentation, quantizer and loop filter
 * deltas, skip mode, frame size from references, error resilient and switch frames, multiple tiles
 * and tile groups, and film grain synthesis, as well as the large scale tile decoding process of
 * tile list OBUs ({@link #setAnchorFrames(List)}). Output is bit-exact with the normative decoding
 * process.
 *
 * <p>Every packet holds one temporal unit: a sequence of OBUs (low-overhead bitstream format, as
 * stored in MP4, Matroska, WebM and IVF), with or without a temporal delimiter, or, with
 * {@link Av1DecoderOptions#annexB()}, one length-delimited temporal unit of the specification's
 * Annex B. When {@link VideoTrack#codecConfig()} holds an {@code av1C} record, its configuration
 * OBUs are decoded at construction. The decoder follows the operating point of
 * {@link Av1DecoderOptions#operatingPoint()}, 0 by default; for a scalable stream each temporal
 * unit yields only its highest spatial layer unless {@link Av1DecoderOptions#allLayers()} asks for
 * every layer. Frames are never reordered: with the default
 * {@link Av1DecoderOptions#maxFrameDelay()} of 1, a packet yields its shown frame (its shown frames
 * with every layer output), carrying the packet's timestamps, or none when it only holds hidden
 * frames; with a larger frame delay, a packet yields the frames of earlier packets whose decoding
 * completed, each carrying the timestamps of the packet that showed it, and
 * {@link #finish()} yields the rest. Which call
 * yields a frame depends only on the frame delay, never on the threads. A frame is a keyframe when
 * it is a shown key frame or the display of an existing key frame.
 *
 * <p>Pictures are 8-bit {@link YuvPicture}s in the stream's chroma format
 * ({@link ChromaFormat#YUV420}, {@link ChromaFormat#YUV422}, {@link ChromaFormat#YUV444} or
 * {@link ChromaFormat#MONOCHROME}) at the frame size (the upscaled width when super-resolution is
 * used). High bit depth samples are reduced to 8 bits as
 * {@link com.github.auties00.smalt.image.ops.ImageOps#toEightBit(Yuv16Picture) ImageOps.toEightBit}
 * defines, except in the YCgCo-Re and YCgCo-Ro matrices ({@link MatrixCoefficients#YCGCO_RE},
 * {@link MatrixCoefficients#YCGCO_RO}), whose R'G'B' samples are two or one bits shallower than the
 * Y'CbCr samples, so that 8-bit samples would keep only 6 or 7 bits of R'G'B': frames of 10 and
 * 12-bit streams in those matrices are opaque 8-bit {@link RgbaPicture}s, converted as
 * {@link com.github.auties00.smalt.image.ops.ImageOps#toRgba(Picture) ImageOps.toRgba} converts
 * the frame's samples (the R'G'B' of a lossless 10-bit YCgCo-Re stream exactly), as the AVIF decoder
 * does. A decoder created with {@link Av1DecoderOptions#highBitDepth()} set hands out the frames
 * of 10 and 12-bit streams as {@link Yuv16Picture}s of the stream's bit depth instead, with the
 * samples of the normative decoding process; 8-bit streams always produce {@link YuvPicture}s. Packets may follow
 * {@link #finish()}.
 *
 * <p>The color description of a picture comes from the sequence header: its matrix, primaries,
 * transfer and range, with unspecified components defaulting to BT.709 for frames wider than 1024
 * or taller than 576 samples and to BT.601 otherwise, its chroma siting
 * ({@code chroma_sample_position}), and the high-dynamic-range metadata of the last
 * {@code METADATA_TYPE_HDR_MDCV} and {@code METADATA_TYPE_HDR_CLL} metadata OBUs. When the track
 * declares a color description ({@link VideoTrack#color()}), its matrix, primaries, transfer and range
 * win; the chroma siting, mastering display and content light level it leaves unspecified come
 * from the stream.
 *
 * <p>Frames carry, in {@link VideoFrame#sideData()}, the closed captions of the ITU-T T.35 metadata
 * OBUs of the temporal unit that shows them which hold ATSC A/53 caption data (country code
 * {@code 0xB5}, provider code {@code 0x0031}, user identifier {@code GA94}; the constructs of
 * every such OBU in stream order), and, when {@link Av1DecoderOptions#allLayers()} outputs the
 * layers of an operating point with several spatial layers, their layer: the
 * {@code spatial_id} as the {@linkplain VideoLayer#id() identifier}, view 0,
 * {@link VideoLayer.Type#PRIMARY}. What else the stream signals about a frame (the
 * {@code temporal_id} and {@code spatial_id}, the render size, every T.35 message, the timecode
 * and the film grain parameters) is available from {@link #frameInfo()} once the frame is polled.
 * T.35 and timecode metadata OBUs belong to the frames their temporal unit shows, only to those of
 * the OBU's layer when the OBU has an extension header. Film grain is synthesized unless
 * {@link Av1DecoderOptions#applyFilmGrain()} is cleared.
 *
 * <p>Each call decodes on the calling thread, which the module's shared helper threads join for
 * large frames unless {@link Av1DecoderOptions#threads()} is {@code 1}; with a frame delay above 1
 * the decoding of consecutive frames overlaps as well. The pictures do not depend on the number of
 * threads; see {@link com.github.auties00.smalt.MediaRuntime} for the threading model.
 *
 * <p>A corrupt packet raises {@link MediaException.Malformed}, from the poll that follows the
 * frames that are due with it; the reference slots the frame refreshed are emptied, so frames predicting from them fail
 * until a key frame restores them. Instances are not thread-safe.
 *
 * @implNote This implementation keeps samples in 16-bit planes at every bit depth and reproduces
 * dav1d's 8-bit template for 8-bit streams and its high bit depth template otherwise. Large frames
 * are decoded in two passes, entropy decoding then reconstruction and filtering, with superblock
 * rows reconstructed in a wavefront and the tile rows and columns of a row entropy decoded in
 * parallel.
 */
public final class Av1Decoder implements VideoDecoder {
    /**
     * The decoding state.
     */
    private final Av1Context context;

    /**
     * The track being decoded.
     */
    private final VideoTrack track;

    private final PendingOutput output = new PendingOutput();

    /**
     * The recycled 8-bit output picture.
     */
    private YuvPicture picture;

    /**
     * The recycled output picture of high bit depth frames, when {@link #highBitDepth} is set.
     */
    private Yuv16Picture widePicture;

    /**
     * The recycled output picture of the YCgCo-Re and YCgCo-Ro frames of high bit depth streams in the 8-bit mode.
     */
    private RgbaPicture rgbaPicture;

    /**
     * The converter of the YCgCo-Re and YCgCo-Ro frames of high bit depth streams in the 8-bit mode, created on
     * first use.
     */
    private YcgcoRgba ycgcoRgba;

    /**
     * The options.
     */
    private final Av1DecoderOptions options;

    /**
     * Whether frames of more than 8 bits are handed out at their own bit depth.
     */
    private final boolean highBitDepth;

    /**
     * The pool scope of this decoder's calls.
     */
    private final ParallelBands.Operation operation = new ParallelBands.Operation();

    /**
     * Whether the decoder was closed.
     */
    private boolean closed;

    /**
     * The packet the decoding context is still to take, or {@code null}.
     */
    private Packet submitted;

    /**
     * Whether the end of the stream is still to be passed on to the decoding context.
     */
    private boolean ending;

    /**
     * The information of the frame polled last, or {@code null} before the first.
     */
    private Av1FrameInfo frameInfo;

    /**
     * Constructs a decoder for an AV1 track with {@link Av1DecoderOptions#defaults()}.
     *
     * @param track the track description, whose codec must be {@link Codec#AV1}
     * @throws IllegalArgumentException if the track is not an AV1 track
     * @throws MediaException.Malformed if the track's {@code av1C} configuration OBUs are corrupt
     * @throws MediaException if the content cannot be handled for another reason
     */
    public Av1Decoder(VideoTrack track) throws MediaException {
        this(track, Av1DecoderOptions.defaults());
    }

    /**
     * Constructs a decoder for an AV1 track.
     *
     * <p>The sequence header and metadata of the track's configuration are read here. A configuration that holds coded
     * frames, which the AV1 ISOBMFF binding does not allow but files have, is read up to the first of them; the rest
     * is decoded with the first packet, which a corrupt frame of it fails.
     *
     * @param track the track description, whose codec must be {@link Codec#AV1}
     * @param options the options, whose limits are checked against every frame's size before
     * allocating
     * @throws IllegalArgumentException if the track is not an AV1 track
     * @throws MediaException.Malformed if the track's {@code av1C} configuration OBUs are corrupt
     * @throws MediaException if the content cannot be handled for another reason
     */
    public Av1Decoder(VideoTrack track, Av1DecoderOptions options) throws MediaException {
        Objects.requireNonNull(track, "track");
        this.options = Objects.requireNonNull(options, "options");
        if (track.codec() != Codec.AV1) {
            throw new IllegalArgumentException("not an av1 track: " + track.codec());
        }
        this.track = track;
        this.highBitDepth = options.highBitDepth();
        this.context = new Av1Context(options.limits());
        if (options.threads() == 1) {
            context.threading(Av1Context.Threading.OFF);
        }
        context.frameDelay(options.maxFrameDelay());
        context.operatingPoint(options.operatingPoint());
        context.allLayers(options.allLayers());
        context.annexB(options.annexB());
        context.filmGrain(options.applyFilmGrain());
        var config = track.codecConfig().orElse(null);
        if (config != null && config.length > 4) {
            context.decodeConfig(config);
        }
    }

    /**
     * {@return the track being decoded}
     */
    public VideoTrack track() {
        return track;
    }

    /**
     * {@return the options this decoder was created with}
     */
    public Av1DecoderOptions options() {
        return options;
    }

    /**
     * {@inheritDoc}
     *
     * <p>The packet holds one temporal unit. The frames it shows are due, or with a frame delay above 1 the frames of
     * earlier units whose decoding completed.
     *
     * @throws IllegalStateException if the output of the previous call is not drained, or the decoder is closed
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public void decode(Packet packet) throws MediaException, InterruptedException {
        Objects.requireNonNull(packet, "packet");
        checkOpen();
        output.requireDrained();
        ParallelBands.checkStop();
        submitted = packet;
        output.open();
    }

    /**
     * Passes the packet or the end of the stream that is due on to the decoding context: the first poll after
     * {@link #decode(Packet)} or {@link #finish()} does it, so that an interrupt of the work leaves it due for the
     * next poll, which resumes it where it stopped.
     *
     * @throws InterruptedException if the thread is interrupted; what is not passed on stays due
     */
    private void feed() throws InterruptedException {
        if (submitted != null) {
            var data = submitted.data();
            context.submit(data, 0, data.length, submitted.pts(), submitted.duration());
            submitted = null;
        }
        if (ending) {
            context.finish();
            ending = false;
        }
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalStateException if the decoder is closed
     * @throws MediaException.Malformed if the unit is corrupt or references a missing frame, or a
     * frame of an earlier unit that became due is corrupt, or a tile list of the unit uses an anchor
     * frame whose size, chroma format or bit depth differs from the camera frame's
     * @throws MediaException.LimitExceeded if a frame exceeds the decoder's limits
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public VideoFrame poll() throws MediaException, InterruptedException {
        checkOpen();
        ParallelBands.checkStop();
        if (!output.take()) {
            return null;
        }
        try (var _ = ParallelBands.operation(operation)) {
            try {
                feed();
            } catch (InterruptedException exception) {
                output.open();
                throw exception;
            }
            var decoded = context.next();
            if (decoded == null) {
                return null;
            }
            try {
                var frame = frame(decoded);
                output.open();
                return frame;
            } finally {
                decoded.release();
            }
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>With a frame delay above 1 the frames of the last units become due, which this call finishes decoding.
     *
     * @throws IllegalStateException if the output of the previous call is not drained, or the decoder is closed
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public void finish() throws MediaException, InterruptedException {
        checkOpen();
        output.requireDrained();
        ParallelBands.checkStop();
        ending = true;
        output.open();
    }

    private void checkOpen() {
        if (closed) {
            throw new IllegalStateException("decoder is closed");
        }
    }

    /**
     * Returns what the stream signals about the frame polled last beyond its picture.
     *
     * @return the information, or empty before the first frame
     */
    public Optional<Av1FrameInfo> frameInfo() {
        return Optional.ofNullable(frameInfo);
    }

    /**
     * Converts a shown picture into the recycled output picture.
     *
     * @param p the picture, not read once this method returns
     * @return the frame
     */
    private VideoFrame frame(Av1Picture p) {
        Picture converted = p.bpc <= 8 ? convert(p, colorInfo(p.seqHdr, p.w, p.h))
                : highBitDepth ? convertWide(p) : convertEightBit(p);
        var keyframe = p.frameHdr != null && p.frameHdr.frameType == FrameHeader.KEY;
        frameInfo = frameInfo(p);
        return new VideoFrame(converted, p.pts, p.duration > 0 ? p.duration : Track.UNKNOWN_DURATION,
                keyframe, sideData(p));
    }

    /**
     * Returns the information of a shown picture.
     *
     * @param p the picture
     * @return the information
     */
    private static Av1FrameInfo frameInfo(Av1Picture p) {
        var hdr = p.frameHdr;
        var renderWidth = hdr != null && hdr.renderWidth > 0 ? hdr.renderWidth : p.w;
        var renderHeight = hdr != null && hdr.renderHeight > 0 ? hdr.renderHeight : p.h;
        var grain = hdr != null && hdr.filmGrainPresent ? Optional.of(filmGrain(hdr.filmGrain))
                : Optional.<Av1FilmGrain>empty();
        return new Av1FrameInfo(p.temporalId, p.spatialId, renderWidth, renderHeight, p.itutT35,
                Optional.ofNullable(p.timecode), grain);
    }

    /**
     * Returns the side data of a shown picture: its closed captions and, when every spatial layer
     * of a scalable operating point is output, its layer.
     *
     * @param p the picture
     * @return the side data
     */
    private FrameSideData sideData(Av1Picture p) {
        var captions = closedCaptions(p.itutT35);
        var layered = options.allLayers() && context.maxSpatialId() != 0;
        if (captions == null && !layered) {
            return FrameSideData.NONE;
        }
        var builder = FrameSideData.builder();
        if (captions != null) {
            builder.closedCaptions(captions);
        }
        if (layered) {
            builder.layer(new VideoLayer(p.spatialId, 0, VideoLayer.Type.PRIMARY));
        }
        return builder.build();
    }

    /**
     * Returns the {@code cc_data} constructs of the ATSC A/53 caption messages among T.35 messages
     * ({@code itu_t_t35_country_code} {@code 0xB5}, terminal provider code {@code 0x0031}, user
     * identifier {@code GA94}, {@code user_data_type_code} 3 and {@code process_cc_data_flag} set),
     * in order; a message whose constructs are truncated contributes none.
     *
     * @param messages the T.35 metadata messages of a frame
     * @return the constructs, or {@code null} when there are none
     */
    private static byte[] closedCaptions(List<Av1ItutT35> messages) {
        ByteArrayOutputStream out = null;
        for (var message : messages) {
            if (message.countryCode() != 0xB5) {
                continue;
            }
            var payload = message.payload();
            if (payload.length < 9 || payload[0] != 0x00 || payload[1] != 0x31 || payload[2] != 'G'
                    || payload[3] != 'A' || payload[4] != '9' || payload[5] != '4' || payload[6] != 0x03
                    || (payload[7] & 0x40) == 0) {
                continue;
            }
            var count = payload[7] & 0x1F;
            if (count == 0 || 9 + 3 * count > payload.length) {
                continue;
            }
            if (out == null) {
                out = new ByteArrayOutputStream();
            }
            out.write(payload, 9, 3 * count);
        }
        return out == null ? null : out.toByteArray();
    }

    /**
     * Returns the public form of the film grain parameters of a frame.
     *
     * @param data the parameters, as the frame header holds them
     * @return the parameters, with the default multipliers and offset for a chroma plane without
     * scaling points
     */
    private static Av1FilmGrain filmGrain(FilmGrainData data) {
        var lag = data.arCoeffLag;
        var lumaCoefficients = 2 * lag * (lag + 1);
        var builder = Av1FilmGrain.builder()
                .randomSeed(data.seed)
                .lumaPoints(points(data.yPoints, data.numYPoints))
                .chromaPoints(points(data.uvPoints[0], data.numUvPoints[0]),
                        points(data.uvPoints[1], data.numUvPoints[1]))
                .chromaScalingFromLuma(data.chromaScalingFromLuma)
                .scalingShift(data.scalingShift)
                .arCoefficients(lag, data.arCoeffShift, Arrays.copyOf(data.arCoeffsY, lumaCoefficients),
                        Arrays.copyOf(data.arCoeffsUv[0], lumaCoefficients + 1),
                        Arrays.copyOf(data.arCoeffsUv[1], lumaCoefficients + 1))
                .grainScaleShift(data.grainScaleShift)
                .overlap(data.overlapFlag)
                .clipToRestrictedRange(data.clipToRestrictedRange);
        if (data.numUvPoints[0] != 0) {
            builder.cbCombination(data.uvMult[0] + 128, data.uvLumaMult[0] + 128, data.uvOffset[0] + 256);
        }
        if (data.numUvPoints[1] != 0) {
            builder.crCombination(data.uvMult[1] + 128, data.uvLumaMult[1] + 128, data.uvOffset[1] + 256);
        }
        return builder.build();
    }

    /**
     * Returns the scaling points of a plane.
     *
     * @param points the coded {@code (value, scaling)} pairs
     * @param count the number of points
     * @return the points
     */
    private static List<Av1FilmGrain.ScalingPoint> points(int[][] points, int count) {
        var out = new ArrayList<Av1FilmGrain.ScalingPoint>(count);
        for (var i = 0; i < count; i++) {
            out.add(new Av1FilmGrain.ScalingPoint(points[i][0], points[i][1]));
        }
        return out;
    }

    /**
     * Sets the anchor frames of large scale tile decoding, which the tiles of tile list OBUs predict
     * from, or returns to the general decoding process when {@code frames} is empty.
     *
     * <p>The frames are copied, so the caller may reuse them once this method returns; frame
     * {@code i} answers {@code anchor_frame_idx} {@code i}. Each must be a {@link YuvPicture} for an
     * 8-bit stream, or a {@link Yuv16Picture} of the stream's bit depth, in the stream's chroma
     * format and at the frame size of the camera frame header; a tile list that uses a frame that
     * does not match raises {@link MediaException.Malformed}. Frames the decoder output from the
     * same stream qualify when they are 8-bit or decoded with
     * {@link Av1DecoderOptions#highBitDepth()}.
     *
     * <p>While anchor frames are set, the decoder runs the large scale tile decoding process of the
     * AV1 specification (section 7.3) on the packets that follow: a frame header OBU or frame OBU
     * sets the camera frame header and yields no frame (the frame's tile data is not decoded), tile
     * group OBUs are skipped, the reference frames are not updated, and every tile list OBU yields
     * one frame. That frame is {@code output_frame_width_in_tiles} tiles wide and
     * {@code output_frame_height_in_tiles} tiles tall, holds the listed tiles in raster order, each
     * decoded from its anchor frame in place of the frame its camera frame header names first
     * ({@code ref_frame_idx[0]}), and holds 0 in every sample no listed tile covers; it carries the
     * timestamps of its packet, is not a keyframe and has no film grain. Without anchor frames, tile
     * list OBUs are ignored. The camera frame header must code an inter frame without
     * super-resolution or reference frame motion vectors, whose tiles all have one size; it stays in
     * effect until the next one, a new sequence, or a call with no frames. A camera frame header that
     * breaks these requirements, a tile list before any camera frame header, and a tile list entry
     * that names an anchor frame or a tile that does not exist raise
     * {@link MediaException.Malformed}.
     *
     * @apiNote This is the decoding side of the light field use case of the AV1 specification's
     * Annex D: an application decodes the anchor frames of a stream as ordinary frames, sets them
     * here, then decodes the camera frame header and the tile lists it built from the camera
     * frames' tiles.
     * @implNote This implementation decodes the tiles of tile lists without CDF adaptation whatever
     * {@code disable_cdf_update} says, as libaom does, so that the camera frames libaom's light field
     * encoder writes, which leave it 0, decode; on streams that set it to 1, as the specification
     * requires, the output is the normative one.
     * @param frames the anchor frames, at most 128
     * @throws NullPointerException if a frame is {@code null}
     * @throws IllegalArgumentException if there are more than 128 frames, or a frame is not a
     * {@link YuvPicture} or {@link Yuv16Picture}, is 4:4:0 or has a bit depth other than 8, 10 or 12
     * @throws IllegalStateException if the decoder is closed
     * @throws MediaException.LimitExceeded if a frame exceeds the decoder's limits
     */
    public void setAnchorFrames(List<? extends Picture> frames) throws MediaException.LimitExceeded {
        Objects.requireNonNull(frames, "frames");
        if (closed) {
            throw new IllegalStateException("decoder is closed");
        }
        if (frames.size() > Av1Context.MAX_ANCHOR_FRAMES) {
            throw new IllegalArgumentException(frames.size() + " anchor frames exceed "
                    + Av1Context.MAX_ANCHOR_FRAMES);
        }
        var copies = new Av1Picture[frames.size()];
        for (var i = 0; i < copies.length; i++) {
            var frame = Objects.requireNonNull(frames.get(i), "frames");
            copies[i] = switch (frame) {
                case YuvPicture yuv -> anchor(yuv.width(), yuv.height(), yuv.chromaFormat(), 8, i);
                case Yuv16Picture yuv -> anchor(yuv.width(), yuv.height(), yuv.chromaFormat(), yuv.bitDepth(), i);
                default -> throw new IllegalArgumentException("anchor frame " + i + " is not a YUV picture");
            };
            var copy = copies[i];
            if (frame instanceof YuvPicture yuv) {
                widen(yuv.y(), yuv.yStride(), copy.data[0], copy.stride[0], yuv.width(), yuv.height());
                if (yuv.chromaFormat().hasChroma()) {
                    widen(yuv.u(), yuv.uvStride(), copy.data[1], copy.stride[1], yuv.chromaWidth(),
                            yuv.chromaHeight());
                    widen(yuv.v(), yuv.uvStride(), copy.data[2], copy.stride[1], yuv.chromaWidth(),
                            yuv.chromaHeight());
                }
            } else if (frame instanceof Yuv16Picture yuv) {
                Planes.copy(yuv.y(), 0, yuv.yStride(), copy.data[0], 0, copy.stride[0], yuv.width(), yuv.height());
                if (yuv.chromaFormat().hasChroma()) {
                    Planes.copy(yuv.u(), 0, yuv.uvStride(), copy.data[1], 0, copy.stride[1], yuv.chromaWidth(),
                            yuv.chromaHeight());
                    Planes.copy(yuv.v(), 0, yuv.uvStride(), copy.data[2], 0, copy.stride[1], yuv.chromaWidth(),
                            yuv.chromaHeight());
                }
            }
        }
        context.anchorFrames(copies);
    }

    /**
     * {@return the number of anchor frames set with {@link #setAnchorFrames}, 0 while the decoder
     * runs the general decoding process}
     */
    public int anchorFrameCount() {
        return context.anchorFrameCount();
    }

    /**
     * Copies a plane of 8-bit samples into a plane of 16-bit samples.
     *
     * @param src the source samples
     * @param srcStride the source stride
     * @param dst the destination samples
     * @param dstStride the destination stride
     * @param width the samples per row
     * @param height the rows
     */
    private static void widen(byte[] src, int srcStride, short[] dst, int dstStride, int width, int height) {
        for (var y = 0; y < height; y++) {
            var in = y * srcStride;
            var out = y * dstStride;
            for (var x = 0; x < width; x++) {
                dst[out + x] = (short) (src[in + x] & 0xFF);
            }
        }
    }

    /**
     * Allocates the internal copy of an anchor frame, after checking its format and size.
     *
     * @param width the frame width
     * @param height the frame height
     * @param format the chroma format
     * @param bitDepth the bits per sample
     * @param index the anchor frame index, for the messages
     * @return the copy, with unspecified samples
     */
    private Av1Picture anchor(int width, int height, ChromaFormat format, int bitDepth, int index)
            throws MediaException.LimitExceeded {
        if (format == ChromaFormat.YUV440) {
            throw new IllegalArgumentException("anchor frame " + index + " is 4:4:0, which AV1 cannot code");
        }
        if (bitDepth != 8 && bitDepth != 10 && bitDepth != 12) {
            throw new IllegalArgumentException("anchor frame " + index + " has " + bitDepth + " bits per sample");
        }
        var layout = SequenceHeader.layoutOf(format);
        LimitChecks.checkPictureLimits(options.limits(), width, height);
        LimitChecks.checkAllocationLimits(options.limits(), Av1Picture.samples(width, height, layout) * 2);
        return Av1Picture.allocate(width, height, layout, bitDepth);
    }

    /**
     * Stops the frames still being decoded and releases them, the reference frames and the anchor
     * frames; closing twice has no effect.
     */
    @Override
    public void close() {
        if (!closed) {
            closed = true;
            context.reset();
        }
    }

    /**
     * Returns the color description of a frame.
     *
     * @param seq the sequence header of the frame
     * @param w the frame width
     * @param h the frame height
     * @return the description, as the class documentation describes
     */
    private ColorInfo colorInfo(SequenceHeader seq, int w, int h) {
        var color = track.color().orElseGet(() -> signaledColor(seq, w, h));
        if (color.chromaSiting() == ChromaSiting.UNSPECIFIED) {
            color = color.withChromaSiting(seq.chromaSiting());
        }
        if (color.masteringDisplay().isEmpty()) {
            color = color.withMasteringDisplay(context.masteringDisplay());
        }
        if (color.contentLightLevel().isEmpty()) {
            color = color.withContentLightLevel(context.contentLightLevel());
        }
        return color;
    }

    /**
     * Returns the matrix, range, primaries and transfer a sequence header signals, with the
     * defaults of the frame size for the unspecified ones.
     *
     * @param seq the sequence header
     * @param w the frame width
     * @param h the frame height
     * @return the description, without chroma siting or high-dynamic-range metadata
     */
    private static ColorInfo signaledColor(SequenceHeader seq, int w, int h) {
        var fallback = w > 1024 || h > 576 ? ColorInfo.BT709_LIMITED : ColorInfo.BT601_LIMITED;
        var matrix = fallback.matrix();
        var primaries = fallback.primaries();
        var transfer = fallback.transfer();
        if (seq.colorDescriptionPresent) {
            var signaledMatrix = MatrixCoefficients.of(seq.mtrx);
            if (signaledMatrix != MatrixCoefficients.UNSPECIFIED) {
                matrix = signaledMatrix;
            }
            var signaledPrimaries = ColorPrimaries.of(seq.pri);
            if (signaledPrimaries != ColorPrimaries.UNSPECIFIED) {
                primaries = signaledPrimaries;
            }
            var signaledTransfer = TransferCharacteristics.of(seq.trc);
            if (signaledTransfer != TransferCharacteristics.UNSPECIFIED) {
                transfer = signaledTransfer;
            }
        }
        return new ColorInfo(matrix, seq.colorRange ? ColorRange.FULL : ColorRange.LIMITED, primaries, transfer);
    }

    /**
     * Copies a high bit depth decoded picture to the recycled {@link Yuv16Picture}.
     *
     * @param p the decoded picture, of more than 8 bits per sample
     * @return the output picture
     */
    private Yuv16Picture convertWide(Av1Picture p) {
        var format = SequenceHeader.chromaFormat(p.layout);
        var color = colorInfo(p.seqHdr, p.w, p.h);
        var target = widePicture;
        if (target == null || target.width() != p.w || target.height() != p.h || target.chromaFormat() != format
                || target.bitDepth() != p.bpc || !target.color().equals(color)) {
            target = Yuv16Picture.allocate(p.w, p.h, format, p.bpc, false, color);
            widePicture = target;
        }
        Planes.copy(p.data[0], 0, p.stride[0], target.y(), 0, target.yStride(), p.w, p.h);
        if (format.hasChroma()) {
            var cw = target.chromaWidth();
            var ch = target.chromaHeight();
            Planes.copy(p.data[1], 0, p.stride[1], target.u(), 0, target.uvStride(), cw, ch);
            Planes.copy(p.data[2], 0, p.stride[1], target.v(), 0, target.uvStride(), cw, ch);
        }
        return target;
    }

    /**
     * Converts a decoded picture of more than 8 bits per sample to an 8-bit output picture: an RGBA picture when
     * its matrix is YCgCo-Re or YCgCo-Ro, whose R'G'B' depth follows the sample depth, the recycled
     * {@link YuvPicture} otherwise.
     *
     * @param p the decoded picture
     * @return the output picture
     */
    private Picture convertEightBit(Av1Picture p) {
        var color = colorInfo(p.seqHdr, p.w, p.h);
        if (!YcgcoR.applies(color.matrix())) {
            return convert(p, color);
        }
        var target = rgbaPicture;
        if (target == null || target.width() != p.w || target.height() != p.h) {
            target = RgbaPicture.allocate(p.w, p.h, false);
            rgbaPicture = target;
        }
        if (ycgcoRgba == null) {
            ycgcoRgba = new YcgcoRgba();
        }
        ycgcoRgba.convert(p, SequenceHeader.chromaFormat(p.layout), color.matrix(), color.range(), target);
        return target;
    }

    /**
     * Converts a decoded picture to the recycled 8-bit output picture.
     *
     * @param p the decoded picture
     * @param color the color description of the picture
     * @return the output picture
     */
    private YuvPicture convert(Av1Picture p, ColorInfo color) {
        var format = SequenceHeader.chromaFormat(p.layout);
        var target = picture;
        if (target == null || target.width() != p.w || target.height() != p.h || target.chromaFormat() != format
                || !target.color().equals(color)) {
            target = YuvPicture.allocate(p.w, p.h, format, false, color);
            picture = target;
        }
        var shift = p.bpc - 8;
        Narrow.plane(p.data[0], 0, p.stride[0], target.y(), 0, target.yStride(), p.w, p.h, shift, true);
        if (format.hasChroma()) {
            var cw = target.chromaWidth();
            var ch = target.chromaHeight();
            Narrow.plane(p.data[1], 0, p.stride[1], target.u(), 0, target.uvStride(), cw, ch, shift, true);
            Narrow.plane(p.data[2], 0, p.stride[1], target.v(), 0, target.uvStride(), cw, ch, shift, true);
        }
        return target;
    }
}

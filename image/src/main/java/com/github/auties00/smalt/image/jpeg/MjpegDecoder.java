package com.github.auties00.smalt.image.jpeg;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.image.jpeg.internal.JpegColorSpace;
import com.github.auties00.smalt.image.jpeg.internal.JpegOutput;
import com.github.auties00.smalt.image.jpeg.internal.JpegReader;
import com.github.auties00.smalt.image.jpeg.internal.LosslessOutput;
import com.github.auties00.smalt.image.jpeg.internal.MotionJpegFields;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.internal.codec.PendingOutput;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Interlacing;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.PacketSideData;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.VideoDecoder;
import com.github.auties00.smalt.video.VideoDecoderOptions;
import com.github.auties00.smalt.video.VideoFrame;

import java.util.Objects;

/**
 * Decodes Motion-JPEG video, as found in AVI, MOV and Matroska files and in UVC camera streams,
 * where every frame is an independent JPEG image or a pair of field images.
 *
 * <p>Each image is decoded like {@link JpegDecoder#decode}, at full size, coded with a DCT process or
 * with a lossless process (SOF3, SOF11). Frames that omit their
 * Huffman tables, as Motion-JPEG allows, use the tables of T.81 Annex K. A frame decodes to a
 * {@link YuvPicture} with {@link ColorInfo#JPEG} in its stored subsampling
 * ({@link ChromaFormat#MONOCHROME}, {@link ChromaFormat#YUV420}, {@link ChromaFormat#YUV422},
 * {@link ChromaFormat#YUV444} or {@link ChromaFormat#YUV440}); other layouts are upsampled to
 * {@link ChromaFormat#YUV444}. The
 * planes of a frame that is not woven from fields may be padded, so their strides may exceed the
 * width. A frame of a precision {@code P} other than 8 (12-bit DCT, or a lossless precision from 2
 * to 16) decodes to the same layout with every sample {@code v} rescaled to 8 bits as
 * {@code round(v * 255 / (2^P - 1))}, or, when {@link VideoDecoderOptions#highBitDepth()} is set
 * and {@code P} exceeds 8, to a {@link Yuv16Picture} of bit depth {@code P} holding the samples as
 * decoded. A lossless frame of 8 bits decodes to exactly the samples it codes, and a lossless
 * frame holding RGB samples through the reversible transform {@link JpegDecoder} describes (the
 * frames of ffmpeg's lossless JPEG encoder from RGB input) to an
 * {@link com.github.auties00.smalt.image.RgbaPicture RgbaPicture}. A frame coded as RGB (an Adobe
 * transform of 0, or component identifiers {@code R}, {@code G}, {@code B}), CMYK or YCCK decodes, as
 * {@link JpegDecoder#decode} decodes such an image without a color profile, to an opaque
 * {@link com.github.auties00.smalt.image.RgbaPicture RgbaPicture}: RGB samples rescaled to 8 bits as above (or,
 * with {@code highBitDepth} and a precision above 8, an
 * {@link com.github.auties00.smalt.image.Rgba16Picture Rgba16Picture} of the samples rescaled to 16 bits), CMYK
 * samples in the inverted Adobe convention converted without color management as
 * {@code R = round(C * K / 255)}, likewise for G and B, YCCK converted to CMYK first.
 *
 * <p>Interlaced frames are woven into one picture whose top field holds rows 0, 2, 4 and so on:
 * <ul>
 *   <li>A frame holding two field images one after the other, as the OpenDML convention (fields
 *   marked by an {@code APP0 AVI1} segment) and QuickTime Motion-JPEG format A (fields marked by an
 *   {@code APP1 mjpg} segment) store them, decodes both fields. The field an {@code AVI1} segment
 *   marks as the first in time is taken as the first field even when stored second. The first
 *   field is the bottom field when the track's {@linkplain VideoTrack#interlacing() scan} is
 *   {@link Interlacing#BOTTOM_FIELD_FIRST} or {@link Interlacing#BOTTOM_FIELD_FIRST_SEPARATED}, the top field when
 *   it is one of the top-first orders. When the track declares no field order, the first field is the bottom field
 *   if the two fields carry {@code AVI1} segments of polarities 1 and 2 (the OpenDML odd field is the bottom one),
 *   and the top field otherwise; a decoder built without a track keeps it on top. The
 *   picture is as high as the two fields together, or as the track when the track is lower and
 *   higher than one field (keeping the top rows, or the bottom rows of an Avid frame). The second
 *   image is ignored, and the frame decoded as one holding a single field image, when the first
 *   image is already as high as the track, when the second image cannot be decoded, or when the
 *   fields differ in kind (Y'CbCr or RGB), width, chroma format, depth or alpha, or in height other
 *   than by the top field having one more row.</li>
 *   <li>A frame holding a single field image, marked by an {@code AVI1} segment as one field or
 *   belonging to an interlaced track, whose track is higher than the image but at most twice as
 *   high, decodes to the track height with the field supplying both fields.</li>
 *   <li>A QuickTime Motion-JPEG format B frame (sample entry {@code mjpb}), recognized by its
 *   marker-less {@code mjpg} header in place of SOI, has each field rebuilt into an interchange
 *   JPEG stream from the header's offsets and is then decoded the same way.</li>
 * </ul>
 *
 * <p>A frame written by Avid's codecs ({@code AVRn}, {@code AVDJ}, recognized by the {@code AVID}
 * comment segment of its first image) whose picture is higher than its track is cropped to the track
 * height from the top: Avid codes rows of padding above the picture, which ffmpeg crops likewise.
 *
 * <p>A field of any of these forms without a DQT or DHT segment before its scan (without the
 * corresponding offset, in format B) takes those tables from the sample description's {@code mjqt}
 * or {@code mjht} box, which the track's {@linkplain Track#codecConfig() configuration} carries
 * and a packet's {@linkplain PacketSideData#newCodecConfig() new configuration} replaces from that
 * packet on. A field with such a segment ignores the box. Without either, Huffman tables are those of Annex K
 * and missing quantization tables make the frame {@link MediaException.Malformed}.
 *
 * <p>A decoder reads either the packets of a {@link Codec#MJPEG} track through
 * {@link #decode(Packet)} and {@link #poll()}, where every packet yields one key frame with the packet's
 * timestamps, or frames that come with no
 * track (a camera's buffers) through {@link #decodeFrame(byte[], int, int)}, which treats a frame
 * as if its track declared no size and no scan. A corrupt frame raises
 * {@link MediaException.Malformed} and does not affect the next one, since frames share no state.
 *
 * <p>Instances are not thread-safe; they hold no state between frames, so one decoder per thread
 * costs nothing. Large frames may be decoded partly on the shared pool that
 * {@link com.github.auties00.smalt.MediaRuntime} describes; the pictures do not depend on the
 * threading.
 *
 * @implNote This implementation decodes with the same reader as {@link JpegDecoder}, so every
 * plane of a DCT frame is bit-exact with libjpeg-turbo's accurate integer IDCT.
 */
public final class MjpegDecoder implements VideoDecoder {
    /**
     * The track being decoded, or {@code null} for frames without a track.
     */
    private final VideoTrack track;

    /**
     * The decoding options.
     */
    private final VideoDecoderOptions options;

    /**
     * The operation the calls of this decoder form, whose computing time decides how long a call
     * keeps its carrier thread.
     */
    private final ParallelBands.Operation operation = new ParallelBands.Operation();

    /**
     * The bounds of the fields of the frame being decoded.
     */
    private final int[] bounds = new int[4];

    private final PendingOutput output = new PendingOutput();

    /**
     * The packet whose frame is due, or {@code null}.
     */
    private Packet coded;

    /**
     * The tables the current sample description declares, or {@code null} for none.
     */
    private MotionJpegFields.DefaultTables defaultTables;

    /**
     * Creates a decoder for frames that come with no track, under the
     * {@link VideoDecoderOptions#defaults()}.
     */
    public MjpegDecoder() {
        this(VideoDecoderOptions.defaults());
    }

    /**
     * Creates a decoder for frames that come with no track.
     *
     * @param options the limits checked against every frame's size before allocating, and whether
     * frames of more than 8 bits keep their depth; the thread count is ignored
     */
    public MjpegDecoder(VideoDecoderOptions options) {
        this.track = null;
        this.options = Objects.requireNonNull(options, "options");
        this.defaultTables = null;
    }

    /**
     * Creates a decoder for a Motion-JPEG track under the
     * {@link VideoDecoderOptions#defaults()}.
     *
     * @param track the track description; its codec must be {@link Codec#MJPEG}
     * @throws IllegalArgumentException if the track is not a Motion-JPEG track
     */
    public MjpegDecoder(VideoTrack track) {
        this(track, VideoDecoderOptions.defaults());
    }

    /**
     * Creates a decoder for a Motion-JPEG track.
     *
     * @param track the track description; its codec must be {@link Codec#MJPEG}
     * @param options the limits checked against every frame's size before allocating, and whether
     * frames of more than 8 bits keep their depth; the thread count is ignored
     * @throws IllegalArgumentException if the track is not a Motion-JPEG track
     */
    public MjpegDecoder(VideoTrack track, VideoDecoderOptions options) {
        Objects.requireNonNull(track, "track");
        Objects.requireNonNull(options, "options");
        if (track.codec() != Codec.MJPEG) {
            throw new IllegalArgumentException("not a mjpeg track: " + track.codec());
        }
        this.track = track;
        this.options = options;
        this.defaultTables = track.codecConfig().map(MotionJpegFields::defaultTables).orElse(null);
    }

    /**
     * Returns the track being decoded.
     *
     * @return the track description, or {@code null} for a decoder of frames without a track
     */
    public VideoTrack track() {
        return track;
    }

    @Override
    public void decode(Packet packet) throws MediaException, InterruptedException {
        Objects.requireNonNull(packet, "packet");
        output.requireDrained();
        ParallelBands.checkStop();
        var config = packet.sideData().newCodecConfig();
        if (config.isPresent()) {
            defaultTables = MotionJpegFields.defaultTables(config.get());
        }
        coded = packet;
        output.open();
    }

    /**
     * {@inheritDoc}
     *
     * <p>Every packet yields one frame, a key frame carrying the packet's timestamps.
     *
     * @throws MediaException.Malformed if the frame is invalid or holds no decodable data
     * @throws MediaException.Unsupported if the frame uses a coding feature {@link JpegDecoder}
     * lacks, or has two or more than four components ({@code "jpeg with N components"})
     * @throws MediaException.LimitExceeded if the frame exceeds the limits
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public VideoFrame poll() throws MediaException, InterruptedException {
        ParallelBands.checkStop();
        if (!output.take() || coded == null) {
            return null;
        }
        var packet = coded;
        coded = null;
        var data = packet.data();
        Picture picture;
        try {
            picture = decodeFrame(data, 0, data.length);
        } catch (InterruptedException exception) {
            // each field decodes into pictures of its own: the packet stays due for the next poll
            coded = packet;
            output.open();
            throw exception;
        }
        output.open();
        return new VideoFrame(picture, packet.pts(),
                packet.duration() > 0 ? packet.duration() : Track.UNKNOWN_DURATION, true);
    }

    /**
     * Decodes one Motion-JPEG frame held in part of an array.
     *
     * @param data the array holding the frame
     * @param offset the index of the frame's SOI marker, or of its header for a format B frame
     * @param length the number of bytes of the frame
     * @return the decoded picture, a {@link YuvPicture}, a {@link Yuv16Picture} for a frame of more
     * than 8 bits under {@link VideoDecoderOptions#highBitDepth()}, or an
     * {@link com.github.auties00.smalt.image.RgbaPicture RgbaPicture} for a reversible RGB frame; it
     * shares no state with the input or the decoder
     * @throws IndexOutOfBoundsException if the range is invalid
     * @throws MediaException.Malformed if the frame is invalid or holds no decodable data
     * @throws MediaException.Unsupported if the frame uses a coding feature {@link JpegDecoder}
     * lacks, or has two or more than four components ({@code "jpeg with N components"})
     * @throws MediaException.LimitExceeded if the frame exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public Picture decodeFrame(byte[] data, int offset, int length) throws MediaException, InterruptedException {
        Objects.requireNonNull(data, "data");
        Objects.checkFromIndexSize(offset, length, data.length);
        try (var _ = ParallelBands.operation(operation)) {
            var limits = options.limits();
            var bytes = data;
            var start = offset;
            var size = length;
            if (MotionJpegFields.isFormatB(data, offset, length)) {
                bytes = MotionJpegFields.toInterchange(data, offset, length, limits);
                start = 0;
                size = bytes.length;
            }
            var fields = MotionJpegFields.split(bytes, start, size, bounds);
            var first = decodeField(bytes, bounds[0], bounds[1]);
            var frameHeight = track == null ? 0 : track.height();
            var second = fields == 2 && (frameHeight == 0 || frameHeight > first.height())
                    ? decodeSecondField(bytes, bounds[2], bounds[3]) : null;
            Picture top = null;
            Picture bottom = null;
            if (second != null) {
                var earlier = first;
                var later = second;
                if (MotionJpegFields.polarity(bytes, bounds[0], bounds[1]) == 2
                        && MotionJpegFields.polarity(bytes, bounds[2], bounds[3]) == 1) {
                    earlier = second;
                    later = first;
                }
                var bottomFirst = bottomFirst(bytes, bounds);
                top = bottomFirst ? later : earlier;
                bottom = bottomFirst ? earlier : later;
            }
            if (top == null || !MotionJpegFields.pairs(top, bottom)) {
                var polarity = MotionJpegFields.polarity(bytes, bounds[0], bounds[1]);
                var interlaced = polarity == 1 || polarity == 2
                        || (track != null && track.interlacing().filter(Interlacing::isInterlaced).isPresent());
                if (interlaced && frameHeight > first.height() && frameHeight <= 2 * first.height()
                        && MotionJpegFields.pairs(first, first)) {
                    return MotionJpegFields.weave(first, first, frameHeight, limits);
                }
                return avidCrop(first, frameHeight, bytes);
            }
            var height = top.height() + bottom.height();
            if (avid(bytes)) {
                return avidCrop(MotionJpegFields.weave(top, bottom, height, limits), frameHeight, bytes);
            }
            if (frameHeight > top.height() && frameHeight < height) {
                height = frameHeight;
            }
            return MotionJpegFields.weave(top, bottom, height, limits);
        }
    }

    /**
     * Returns whether the first field in time of a two-field frame is the bottom field.
     *
     * <p>A track that declares a field order decides it: {@link Interlacing#BOTTOM_FIELD_FIRST} and
     * {@link Interlacing#BOTTOM_FIELD_FIRST_SEPARATED} put the first field at the bottom, the top-first orders put
     * it on top. A track that declares none (no scan, or {@link Interlacing#INTERLACED}), as Motion-JPEG copied out
     * of AVI into Matroska or QuickTime has, leaves it to the frame: when both fields carry an OpenDML
     * {@code APP0 AVI1} segment, one with polarity 1 and the other with polarity 2 (OpenDML AVI File Format
     * Extensions 1.02, "AVI1" marker: 1 the odd field, 2 the even field), the odd field is the one on rows 1, 3, 5
     * and so on, so the field of polarity 1, which comes first in time, is the bottom field. This is the picture
     * ffmpeg 8 gives for such frames in their original AVI file (observed on FATE {@code mjpeg_field_order.avi},
     * whose frames store a polarity 1 field followed by a polarity 2 field and which it weaves bottom field first).
     * Any other frame, and a decoder built without a track, keeps the first field on top.
     *
     * @param data the array holding the frame
     * @param bounds the first field's start and end, then the second field's start and end
     * @return {@code true} if the first field in time is the bottom field
     */
    private boolean bottomFirst(byte[] data, int[] bounds) {
        if (track == null) {
            return false;
        }
        var scan = track.interlacing().orElse(Interlacing.INTERLACED);
        return switch (scan) {
            case BOTTOM_FIELD_FIRST, BOTTOM_FIELD_FIRST_SEPARATED -> true;
            case INTERLACED -> {
                var first = MotionJpegFields.polarity(data, bounds[0], bounds[1]);
                var second = MotionJpegFields.polarity(data, bounds[2], bounds[3]);
                yield (first == 1 && second == 2) || (first == 2 && second == 1);
            }
            default -> false;
        };
    }

    /**
     * Returns whether the first image of the frame being decoded was written by an Avid codec.
     *
     * @param data the array holding the frame
     * @return {@code true} for an Avid frame
     */
    private boolean avid(byte[] data) {
        return MotionJpegFields.isAvid(data, bounds[0], bounds[1]);
    }

    /**
     * Crops the picture of an Avid frame that is higher than its track to the track height, keeping
     * the bottom rows: Avid's codecs code the picture below rows of padding, as ffmpeg's crop of
     * {@code AVRn} and {@code AVDJ} frames assumes.
     *
     * @param picture the decoded picture
     * @param frameHeight the track height, or 0 when unknown
     * @param data the array holding the frame
     * @return the cropped picture, or {@code picture} when the frame is not an Avid frame higher
     * than its track
     */
    private Picture avidCrop(Picture picture, int frameHeight, byte[] data) throws MediaException.CapacityExceeded {
        if (frameHeight <= 0 || picture.height() <= frameHeight || !avid(data)) {
            return picture;
        }
        return ImageOps.crop(picture, 0, picture.height() - frameHeight, picture.width(), frameHeight);
    }

    /**
     * Decodes the second image of a frame, or gives {@code null} when it is damaged or uses a
     * feature the decoder lacks, so that the frame decodes from its first field alone.
     *
     * @param data the array holding the frame
     * @param start the index of the image's SOI marker
     * @param end the index after the image
     * @return the picture, or {@code null}
     */
    private Picture decodeSecondField(byte[] data, int start, int end) throws MediaException, InterruptedException {
        try {
            return decodeField(data, start, end);
        } catch (MediaException.Malformed | MediaException.Unsupported ignored) {
            return null;
        }
    }

    /**
     * Decodes one field or progressive image of a frame.
     *
     * @param data the array holding the frame
     * @param start the index of the image's SOI marker
     * @param end the index after the image
     * @return the picture
     */
    private Picture decodeField(byte[] data, int start, int end)
            throws MediaException, InterruptedException {
        var limits = options.limits();
        var complete = defaultTables == null ? null
                : MotionJpegFields.withDefaultTables(data, start, end, defaultTables, limits);
        var reader = complete != null ? new JpegReader(complete, 0, complete.length, limits)
                : new JpegReader(data, start, end - start, limits);
        var frame = reader.readHeaders();
        reader.checkSupported();
        if (LosslessOutput.reversibleRgb(reader)) {
            return LosslessOutput.decodeReversibleRgb(reader, limits);
        }
        var colorSpace = reader.colorSpace();
        if (colorSpace == JpegColorSpace.UNKNOWN) {
            var count = frame.components().size();
            throw new MediaException.Unsupported.Feature("jpeg with " + count + " components",
                    "a Motion-JPEG frame of " + count + " components has no planar Y'CbCr form");
        }
        if (colorSpace != JpegColorSpace.GRAY && colorSpace != JpegColorSpace.YCBCR) {
            var wide = options.highBitDepth() && frame.precision() > 8 && colorSpace == JpegColorSpace.RGB;
            if (reader.lossless()) {
                return wide ? LosslessOutput.decodePicture(reader, colorSpace, limits)
                        : JpegOutput.toPicture(LosslessOutput.decodePlanes(reader, limits), colorSpace, limits);
            }
            return wide ? JpegOutput.toWidePicture(reader.decodeWidePlanes(0), colorSpace, limits)
                    : JpegOutput.toPicture(reader.decodePlanes(0), colorSpace, limits);
        }
        if (reader.lossless()) {
            if (options.highBitDepth() && frame.precision() > 8) {
                return LosslessOutput.decodePicture(reader, colorSpace, limits);
            }
            return JpegOutput.toYuv(LosslessOutput.decodePlanes(reader, limits), colorSpace, limits);
        }
        if (options.highBitDepth() && frame.precision() == 12) {
            return JpegOutput.toWidePicture(reader.decodeWidePlanes(0), colorSpace, limits);
        }
        return JpegOutput.toYuv(reader.decodePlanes(0), colorSpace, limits);
    }

    /**
     * {@inheritDoc}
     *
     * <p>No frame is ever held back, so this makes none due; packets may follow.
     *
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public void finish() throws MediaException, InterruptedException {
        output.requireDrained();
        ParallelBands.checkStop();
        output.open();
    }
}

package com.github.auties00.smalt.image.heic.internal;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.check.Checks;
import com.github.auties00.smalt.image.AnimationWriter;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ColorRange;
import com.github.auties00.smalt.image.MatrixCoefficients;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.heic.HeicEncoderOptions;
import com.github.auties00.smalt.internal.codec.EncoderCheckpoints;
import com.github.auties00.smalt.internal.heif.HeifProperty;
import com.github.auties00.smalt.internal.heif.HeifTrackWriter;
import com.github.auties00.smalt.internal.heif.HeifWriter;
import com.github.auties00.smalt.internal.io.ByteWriter;
import com.github.auties00.smalt.internal.task.Uninterruptible;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.video.VideoEncoder;
import com.github.auties00.smalt.video.VideoFrame;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Writes an animated HEIC file: an HEVC or AVC image sequence ({@code msf1}) with an alpha sequence for transparent
 * animations, and the first frame as the primary image item for readers of still images.
 *
 * <p>The color and alpha sequences are coded with the {@linkplain HeicEncoderOptions#codec() codec} of the options at
 * constant quality, in the {@linkplain HeicEncoderOptions#chromaFormat() chroma format} of the options or else 4:2:0,
 * or with {@link HeicEncoderOptions#lossless()} losslessly, by default the color frames as 4:4:4 with the identity
 * matrix, and the alpha frames in the chroma format of the color frames with neutral chroma. With
 * {@link HeicEncoderOptions#interFrames()} they hold P and B pictures between IDR pictures, so their samples are
 * stored in decoding order with composition offsets ({@code ctts}), only the IDR pictures are sync samples, and an
 * edit starts the presentation at the first frame; otherwise every frame is an IDR picture. Every
 * sample lasts its frame's duration, also when the samples are reordered.
 * Frames are coded as they arrive and their samples kept in memory; {@link #finish()} lays out the file and writes
 * it to the sink. Frame durations are kept to the microsecond: the sequence's timescale is one million. Frames
 * that report alpha but are opaque, and the frames before the first transparent one, have an opaque alpha
 * picture. A canvas of odd width or height is coded one sample larger where the chroma format halves that
 * dimension, and
 * a clean aperture ({@code clap}) in the sample entry and on the primary item crops it back. Instances are not
 * thread-safe.
 */
public final class HeicAnimationWriter implements AnimationWriter {
    /**
     * The movie timescale, microseconds.
     */
    private static final long TIMESCALE = 1_000_000L;

    /**
     * The longest frame, in microseconds: the duration of a sample is a 32-bit field of the timescale.
     */
    private static final long MAX_FRAME_DURATION = 0xFFFFFFFFL;

    private final int width;

    private final int height;

    private final HeicEncoderOptions options;

    private final MediaSink sink;

    /**
     * The coded bit depth.
     */
    private final int depth;

    /**
     * The encoder settings with the coded bit depth, which prepare each frame.
     */
    private final HeicEncoderOptions frameOptions;

    /**
     * The chroma format of the color and alpha sequences.
     */
    private final ChromaFormat format;

    /**
     * The encoder of the color sequence, {@code null} once finished or closed.
     */
    private VideoEncoder color;

    /**
     * The encoder of the alpha sequence, created at the first transparent frame, {@code null} before.
     */
    private VideoEncoder alpha;

    /**
     * The color samples, in decoding order.
     */
    private final List<Packet> colorPackets = new ArrayList<>();

    /**
     * The alpha samples, in decoding order.
     */
    private final List<Packet> alphaPackets = new ArrayList<>();

    /**
     * The presentation time of each frame, in microseconds.
     */
    private final List<Long> times = new ArrayList<>();

    /**
     * The duration of each frame, in microseconds.
     */
    private final List<Long> durations = new ArrayList<>();

    /**
     * The opaque alpha picture, created on first use.
     */
    private Yuv16Picture opaque;

    /**
     * The alpha planes whose frames the color sequence took and the alpha sequence did not yet.
     */
    private final ArrayDeque<VideoFrame> alphaFrames = new ArrayDeque<>();

    /**
     * The color description of the frames.
     */
    private ColorInfo frameColor;

    /**
     * The presentation time of the next frame, in microseconds.
     */
    private long pts;

    /**
     * Whether {@link #finish()} or {@link #close()} was called.
     */
    private boolean done;

    /**
     * Constructs a writer.
     *
     * @param width the canvas width
     * @param height the canvas height
     * @param options the encoder settings, including the loop count
     * @param sink the output
     * @throws IllegalArgumentException if the canvas exceeds the HEVC or AVC picture size
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     */
    public HeicAnimationWriter(int width, int height, HeicEncoderOptions options, MediaSink sink)
            throws MediaException.LimitExceeded {
        this.width = width;
        this.height = height;
        this.options = options;
        this.sink = sink;
        this.depth = options.bitDepth().orElse(8);
        this.frameOptions = options.toBuilder().bitDepth(depth).build();
        var lossless = options.lossless();
        var automatic = options.chromaFormat().isEmpty();
        this.format = options.chromaFormat().orElse(lossless ? ChromaFormat.YUV444 : ChromaFormat.YUV420);
        var colorDescription = lossless && automatic ? new ColorInfo(MatrixCoefficients.IDENTITY, ColorRange.FULL,
                options.color().primaries(), options.color().transfer()) : options.color();
        this.color = HeicCoding.sequence(width, height, depth, format, options.quality(), colorDescription, options);
    }

    @Override
    public int width() {
        return width;
    }

    @Override
    public int height() {
        return height;
    }

    @Override
    public void write(RgbaPicture picture, long durationMicros) throws MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(picture, "picture");
        if (done) {
            throw new IllegalStateException("the writer is finished");
        }
        if (picture.width() != width || picture.height() != height) {
            throw new IllegalArgumentException("frame is " + picture.width() + "x" + picture.height()
                    + ", canvas is " + width + "x" + height);
        }
        if (durationMicros <= 0) {
            throw new IllegalArgumentException("duration " + durationMicros + " is not positive");
        }
        if (durationMicros > MAX_FRAME_DURATION) {
            throw Checks.invalidArgument("a frame of " + durationMicros + " us lasts longer than "
                    + MAX_FRAME_DURATION + " us, the longest the 32-bit sample durations store");
        }
        var image = HeicStillEncoder.prepare(picture, frameOptions);
        encodeAlpha();
        var sequence = alpha;
        if (image.alpha() != null && alpha == null) {
            sequence = HeicCoding.sequence(width, height, depth, format, options.alphaQuality(),
                    HeicStillEncoder.alphaColor(), options);
        }
        var taken = false;
        try {
            color.encode(new VideoFrame(HeicStillEncoder.picture(image, false), pts, durationMicros, false));
            taken = true;
        } finally {
            if (!taken && alpha == null && sequence != null) {
                sequence.close();
            }
        }
        if (alpha == null && sequence != null) {
            alpha = sequence;
            for (var i = 0; i < times.size(); i++) {
                alphaFrames.add(new VideoFrame(opaque(), times.get(i), durations.get(i), false));
            }
        }
        if (alpha != null) {
            var plane = image.alpha() != null ? HeicStillEncoder.picture(image, true) : opaque();
            alphaFrames.add(new VideoFrame(plane, pts, durationMicros, false));
        }
        if (frameColor == null) {
            frameColor = image.color();
        }
        times.add(pts);
        durations.add(durationMicros);
        pts += durationMicros;
        // the color sequence took the frame, so an interrupt from here on leaves the rest to the next call
        Uninterruptible.attempt(() -> {
            takePackets(color, colorPackets);
            encodeAlpha();
        });
    }

    /**
     * Codes the alpha planes that wait; an interrupt leaves the ones not coded for the next call.
     *
     * @throws MediaException.CapacityExceeded if the coded frame exceeds a size the format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    private void encodeAlpha() throws MediaException.CapacityExceeded, InterruptedException {
        while (!alphaFrames.isEmpty()) {
            try {
                alpha.encode(alphaFrames.getFirst());
            } catch (MediaException.Unsupported exception) {
                throw new AssertionError("the alpha planes have the sequence's own format", exception);
            }
            alphaFrames.removeFirst();
            takePackets(alpha, alphaPackets);
        }
    }

    /**
     * Moves the complete packets of an encoder to a list.
     *
     * @param encoder the encoder of a track
     * @param packets the packets of the track
     * @throws MediaException.CapacityExceeded if the coded frame exceeds a size the format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    private static void takePackets(VideoEncoder encoder, List<Packet> packets)
            throws MediaException.CapacityExceeded, InterruptedException {
        for (var packet = encoder.poll(); packet != null; packet = encoder.poll()) {
            packets.add(packet);
        }
    }

    /**
     * Returns the opaque alpha picture.
     *
     * @return the picture
     */
    private Yuv16Picture opaque() {
        if (opaque == null) {
            var picture = Yuv16Picture.allocate(width, height, format, depth, false, HeicStillEncoder.alphaColor());
            Arrays.fill(picture.y(), (short) ((1 << depth) - 1));
            opaque = picture;
        }
        return opaque;
    }

    @Override
    public void finish() throws IOException, MediaException.CapacityExceeded, InterruptedException {
        if (done) {
            throw new IllegalStateException("the writer is finished");
        }
        if (times.isEmpty()) {
            throw new IllegalStateException("an animation needs at least one frame");
        }
        var failing = true;
        try {
            // the alpha planes earlier calls owe: an interrupt leaves the ones not coded for the next call
            encodeAlpha();
            var colorSaved = EncoderCheckpoints.checkpoint(color);
            EncoderCheckpoints.Checkpoint alphaSaved;
            var aborted = true;
            try {
                alphaSaved = alpha == null ? null : EncoderCheckpoints.checkpoint(alpha);
                aborted = false;
            } finally {
                if (aborted) {
                    if (colorSaved != null) {
                        colorSaved.release();
                    }
                }
            }
            if (colorSaved == null || alpha != null && alphaSaved == null) {
                // an encoder without a checkpoint finishes in steps: its finish goes on when the call is made again
                finishWhole(null, null);
            } else {
                finishWhole(colorSaved, alphaSaved);
            }
            failing = false;
        } catch (InterruptedException exception) {
            failing = false;
            throw exception;
        } finally {
            if (failing) {
                close();
            }
        }
        close();
    }

    /**
     * Finishes the sequences, lays out the file and writes it in one call of the sink. An interrupt before the sink
     * took the file takes the finish of the sequences back through their checkpoints, so that the call had no effect.
     *
     * @param colorSaved the state of the color sequence, or {@code null} to finish the sequences in steps
     * @param alphaSaved the state of the alpha sequence, or {@code null} without one or in steps
     */
    private void finishWhole(EncoderCheckpoints.Checkpoint colorSaved, EncoderCheckpoints.Checkpoint alphaSaved)
            throws IOException, MediaException.CapacityExceeded, InterruptedException {
        var colorCount = colorPackets.size();
        var alphaCount = alphaPackets.size();
        var failing = true;
        try {
            color.finish();
            takePackets(color, colorPackets);
            var colorConfig = color.codecConfig().orElseThrow();
            byte[] alphaConfig = null;
            if (alpha != null) {
                alpha.finish();
                takePackets(alpha, alphaPackets);
                alphaConfig = alpha.codecConfig().orElseThrow();
            }
            sink.write(build(colorConfig, alphaConfig));
            failing = false;
        } catch (InterruptedException exception) {
            failing = false;
            if (colorSaved != null) {
                colorPackets.subList(colorCount, colorPackets.size()).clear();
                alphaPackets.subList(alphaCount, alphaPackets.size()).clear();
                colorSaved.restore();
                if (alphaSaved != null) {
                    alphaSaved.restore();
                }
                release(colorSaved, alphaSaved);
            }
            throw exception;
        } finally {
            if (failing) {
                release(colorSaved, alphaSaved);
            }
        }
        release(colorSaved, alphaSaved);
    }

    private static void release(EncoderCheckpoints.Checkpoint colorSaved, EncoderCheckpoints.Checkpoint alphaSaved) {
        if (colorSaved != null) {
            colorSaved.release();
        }
        if (alphaSaved != null) {
            alphaSaved.release();
        }
    }

    /**
     * Lays out the file.
     *
     * @param colorConfig the {@code hvcC} or {@code avcC} record of the color sequence
     * @param alphaConfig the {@code hvcC} or {@code avcC} record of the alpha sequence, or {@code null} without
     * alpha
     * @return the file
     */
    private byte[] build(byte[] colorConfig, byte[] alphaConfig) throws MediaException.CapacityExceeded {
        var samples = new ByteWriter(4096);
        for (var packet : colorPackets) {
            samples.bytes(packet.data());
        }
        var colorEnd = samples.size();
        for (var packet : alphaPackets) {
            samples.bytes(packet.data());
        }
        var data = samples.toByteArray();
        var codec = options.codec();
        var extended = HeicCoding.extended(depth, format);
        var writer = new HeifWriter("heic", HeicCoding.imageBrand(codec, extended),
                HeicCoding.sequenceBrands(codec, extended));
        var codedWidth = HeicStillEncoder.codedSize(width, format.shiftX());
        var codedHeight = HeicStillEncoder.codedSize(height, format.shiftY());
        var channels = format == ChromaFormat.MONOCHROME ? 1 : 3;
        var props = new ArrayList<HeifWriter.Property>();
        props.addAll(HeifWriter.colorProperties(frameColor, options.colorProfile().orElse(null)));
        props.addAll(HeifWriter.orientation(options.orientation()));
        var colorId = writer.addSampleItem(HeicCoding.itemType(codec), 0, colorPackets.getFirst().data().length,
                HeicStillEncoder.imageProperties(codec, colorConfig, depth, channels, codedWidth, codedHeight, props,
                        width, height));
        writer.primary(colorId);
        if (alphaConfig != null) {
            var alphaId = writer.addSampleItem(HeicCoding.itemType(codec), colorEnd,
                    alphaPackets.getFirst().data().length, HeicStillEncoder.imageProperties(codec, alphaConfig, depth,
                            channels, codedWidth, codedHeight,
                            List.of(HeifWriter.auxC(HeifProperty.AuxiliaryType.HEVC_ALPHA_URN)), width, height));
            writer.reference("auxl", alphaId, colorId);
            if (options.premultipliedAlpha()) {
                writer.reference("prem", colorId, alphaId);
            }
        }
        writer.addMetadata(colorId, options.exif().orElse(null), options.xmp().orElse(null));
        long duration = 0;
        for (var d : durations) {
            duration += d;
        }
        var total = duration;
        var premultipliedBy = alphaConfig != null && options.premultipliedAlpha() ? 2 : 0;
        var colorTrack = track(1, 0, premultipliedBy, "pict", 0, colorPackets,
                out -> sampleEntry(out, colorConfig, false, codedWidth, codedHeight));
        var tracks = new ArrayList<HeifTrackWriter.Track>();
        tracks.add(colorTrack);
        if (alphaConfig != null) {
            var config = alphaConfig;
            tracks.add(track(2, 1, 0, "auxv", colorEnd, alphaPackets,
                    out -> sampleEntry(out, config, true, codedWidth, codedHeight)));
        }
        writer.movie(data, base -> HeifTrackWriter.moov(base, width, height, TIMESCALE, total, options.loopCount(),
                tracks));
        return writer.write();
    }

    /**
     * Returns the description of a track from its samples.
     *
     * <p>Each sample lasts its frame's duration, so the decoding time of a sample is the sum of the durations of
     * the samples decoded before it, and a sample's duration is also its presentation duration. The composition
     * offsets are the presentation times minus those decoding times, shifted by the one constant that makes them
     * all non-negative, and the edit starts the presentation at the first frame's composition time.
     *
     * @param id the track identifier
     * @param reference the track an auxiliary track describes, 0 for none
     * @param premultipliedBy the alpha track the color of this track is premultiplied by, 0 for none
     * @param handler the handler type
     * @param chunkOffset the offset of the track's samples within the samples
     * @param packets the samples, in decoding order
     * @param sampleEntry writes the sample entry
     * @return the track
     * @throws MediaException.CapacityExceeded if a composition offset does not fit 31 bits
     */
    private static HeifTrackWriter.Track track(int id, int reference, int premultipliedBy, String handler,
                                               long chunkOffset, List<Packet> packets,
                                               Consumer<ByteWriter> sampleEntry)
            throws MediaException.CapacityExceeded {
        var count = packets.size();
        var sizes = new int[count];
        var deltas = new long[count];
        var offsets = new int[count];
        var sync = new boolean[count];
        var allSync = true;
        var reordered = false;
        long decode = 0;
        long shift = 0;
        long earliest = Long.MAX_VALUE;
        for (var i = 0; i < count; i++) {
            var packet = packets.get(i);
            sizes[i] = packet.data().length;
            deltas[i] = packet.duration();
            sync[i] = packet.keyframe();
            allSync &= sync[i];
            shift = Math.max(shift, decode - packet.pts());
            earliest = Math.min(earliest, packet.pts());
            decode += packet.duration();
        }
        decode = 0;
        for (var i = 0; i < count; i++) {
            var packet = packets.get(i);
            var offset = packet.pts() + shift - decode;
            // readers take the 32-bit offsets as signed
            if (offset > Integer.MAX_VALUE) {
                throw new MediaException.CapacityExceeded("a composition offset of " + offset
                        + " us exceeds the 31 bits readers take of a sample's offset");
            }
            offsets[i] = (int) offset;
            reordered |= offsets[i] != 0;
            decode += packet.duration();
        }
        return new HeifTrackWriter.Track(id, reference, premultipliedBy, handler, chunkOffset, sizes, deltas,
                reordered ? offsets : null, allSync ? null : sync, earliest + shift, sampleEntry);
    }

    /**
     * Writes the {@code hvc1} or {@code avc1} sample entry of a track: the {@code hvcC} or {@code avcC} and
     * {@code ccst} boxes, then the
     * {@code auxi} box of the alpha track or the color boxes of the color track (the {@code nclx} and ICC
     * {@code colr} boxes and, for high dynamic range content, {@code clli} and {@code mdcv}), then the clean
     * aperture of an odd canvas.
     *
     * @param out the output
     * @param config the codec configuration record
     * @param alphaTrack whether the track is the alpha track
     * @param codedWidth the coded width
     * @param codedHeight the coded height
     */
    private void sampleEntry(ByteWriter out, byte[] config, boolean alphaTrack, int codedWidth, int codedHeight) {
        var codec = options.codec();
        HeifTrackWriter.visualSampleEntry(out, HeicCoding.itemType(codec), codedWidth, codedHeight, entry -> {
            HeifWriter.box(entry, HeicCoding.configurationType(codec), config);
            if (options.interFrames()) {
                HeifTrackWriter.ccst(entry, false, true, 15);
            } else {
                HeifTrackWriter.ccst(entry, true, true, 0);
            }
            if (alphaTrack) {
                HeifTrackWriter.auxi(entry, HeifProperty.AuxiliaryType.HEVC_ALPHA_URN);
            } else {
                for (var property : HeifWriter.colorProperties(frameColor, options.colorProfile().orElse(null))) {
                    entry.bytes(property.box());
                }
            }
            if (codedWidth != width || codedHeight != height) {
                entry.bytes(HeifWriter.clap(width, height, codedWidth, codedHeight).box());
            }
        });
    }

    @Override
    public void close() {
        done = true;
        alphaFrames.clear();
        if (color != null) {
            color.close();
            color = null;
        }
        if (alpha != null) {
            alpha.close();
            alpha = null;
        }
    }
}

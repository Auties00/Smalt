package com.github.auties00.smalt.image.avif.internal;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.container.mp4.Mp4Demuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.AnimationFrame;
import com.github.auties00.smalt.image.AnimationReader;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.Rgba16Picture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.internal.heif.HeifFile;
import com.github.auties00.smalt.internal.heif.HeifMovie;
import com.github.auties00.smalt.internal.heif.HeifPictures;
import com.github.auties00.smalt.internal.heif.HeifProperty;
import com.github.auties00.smalt.internal.heif.HeifSequence;
import com.github.auties00.smalt.internal.io.ReaderCalls;
import com.github.auties00.smalt.internal.io.ReaderState;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.av1.internal.Av1Picture;
import com.github.auties00.smalt.video.av1.internal.SequenceHeader;
import java.io.IOException;

/**
 * Plays the image sequence of an AVIF file ({@code avis}): the color track, and the alpha track
 * that references it with {@code auxl} when there is one, decoded sample by sample.
 *
 * <p>The color track is the first track with an {@code av01} sample entry and samples that is
 * not itself an auxiliary track; the alpha track is the first such track that references it with
 * {@code auxl} and whose {@code auxi} box, when present, names the alpha URN. Every sample of the
 * two tracks shows one frame, and the frame of the n-th alpha sample is the alpha plane of the
 * frame of the n-th color sample, whatever the timing of the two tracks. The samples are read
 * through {@link Mp4Demuxer}.
 *
 * <p>Each frame is converted to RGBA: 16-bit RGBA when the reader keeps a source depth above 8
 * bits, 8-bit RGBA otherwise. Color premultiplied by alpha ({@code prem} track reference) is
 * divided back; alpha frames of another bit depth than the color frames are rescaled to it, and
 * alpha frames of another size are resampled to it with {@link HeifPictures#resampleAlpha}. A
 * frame's timestamp is the presentation time of its color sample relative to the first one, and
 * it lasts until that sample's duration ends.
 *
 * <p>The reader seeks: it restarts both tracks at their last sync samples at or before the
 * requested time, decodes the samples up to the one shown then, which is the frame a decode from
 * the start shows, and pairs it with the alpha sample of the same index, so a seek returns the
 * frames a read from the start does. When the alpha track restarts after that sample, the reader
 * restarts both tracks at earlier times, down to the start, until the alpha track restarts at or
 * before it. A reader is not thread-safe.
 *
 * @implNote This implementation chooses the tracks, and pairs their samples by index, as
 * libavif's {@code avifDecoderReset} and {@code avifDecoderNextImage} ({@code src/read.c}, BSD
 * 2-clause) do.
 */
public final class SequenceReader implements AnimationReader {
    private final ReaderCalls<State> calls = new ReaderCalls<>(State::new);

    /**
     * The demuxer of the file.
     */
    private final Mp4Demuxer demuxer;

    /**
     * The color track.
     */
    private final VideoTrack colorTrack;

    /**
     * The alpha track, or {@code null}.
     */
    private final VideoTrack alphaTrack;

    /**
     * The color box of the color track's sample entry, or {@code null}.
     */
    private final HeifProperty.ColorNclx nclx;

    /**
     * The color track's description from its sample entry.
     */
    private final HeifMovie.Track info;

    /**
     * Whether the color is premultiplied by the alpha.
     */
    private final boolean premultiplied;

    /**
     * The bounds of the frames.
     */
    private final MediaLimits limits;

    /**
     * The canvas width.
     */
    private final int width;

    /**
     * The canvas height.
     */
    private final int height;

    /**
     * The presentation time of the first color sample, in track time base units, or
     * {@link Packet#NO_TIMESTAMP} until it is known.
     */
    private long colorBase = Packet.NO_TIMESTAMP;

    /**
     * Whether the frames {@link #read()} returns keep a source depth above 8 bits.
     */
    private final boolean highBitDepth;

    /**
     * Opens the sequence of a file.
     *
     * @param source the file
     * @param file the parsed file, which has a {@code moov} box
     * @param limits the bounds
     * @param highBitDepth whether the frames {@link #read()} returns keep a source depth above 8
     * bits, as {@link Rgba16Picture} pictures
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the file has no AV1 color track or its tracks are
     * corrupt
     * @throws MediaException.LimitExceeded if the canvas or the sample count exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public SequenceReader(MediaSource source, HeifFile file, MediaLimits limits, boolean highBitDepth)
            throws IOException, MediaException, InterruptedException {
        var movie = HeifMovie.parse(source, file, limits);
        var color = colorTrack(movie);
        if (color == null) {
            throw new MediaException.Malformed("avif: the sequence has no AV1 color track");
        }
        var alpha = alphaTrack(movie, color.id());
        this.info = color;
        this.limits = limits;
        this.highBitDepth = highBitDepth;
        this.premultiplied = alpha != null && color.references("prem", alpha.id());
        this.nclx = color.property(HeifProperty.ColorNclx.class);
        this.demuxer = new Mp4Demuxer(source, DemuxerOptions.builder().limits(limits).build());
        try {
            this.colorTrack = videoTrack(color.id());
            this.alphaTrack = alpha == null ? null : videoTrack(alpha.id());
            this.width = color.width() > 0 ? color.width() : colorTrack.width();
            this.height = color.height() > 0 ? color.height() : colorTrack.height();
            LimitChecks.checkPicture(limits, width, height);
        } catch (Throwable exception) {
            demuxer.close();
            throw exception;
        }
        calls.state().run = new Run();
    }

    /**
     * Finds the color track.
     *
     * @param movie the parsed image sequence
     * @return the track, or {@code null} when there is none
     */
    static HeifMovie.Track colorTrack(HeifMovie movie) {
        for (var track : movie.tracks()) {
            if (track.id() > 0 && track.sampleEntry().equals("av01") && track.sampleCount() > 0
                    && !track.references().containsKey("auxl")) {
                return track;
            }
        }
        return null;
    }

    /**
     * Finds the alpha track of a color track.
     *
     * @param movie the parsed image sequence
     * @param colorId the color track identifier
     * @return the track, or {@code null} when there is none
     */
    static HeifMovie.Track alphaTrack(HeifMovie movie, int colorId) {
        for (var track : movie.tracks()) {
            if (track.id() <= 0 || !track.sampleEntry().equals("av01") || track.sampleCount() == 0) {
                continue;
            }
            var type = track.property(HeifProperty.AuxiliaryType.class);
            if (type != null && !type.isAlpha()) {
                continue;
            }
            if (track.references("auxl", colorId)) {
                return track;
            }
        }
        return null;
    }

    /**
     * Returns the demuxer's video track with an identifier.
     *
     * @param id the track identifier
     * @return the track
     * @throws MediaException.Malformed if the demuxer has no such AV1 track
     */
    private VideoTrack videoTrack(int id) throws MediaException.Malformed {
        for (var track : demuxer.tracks()) {
            if (track.id() == id && track instanceof VideoTrack video && video.codec() == Codec.AV1) {
                return video;
            }
        }
        throw new MediaException.Malformed("avif: track " + id + " is not an AV1 video track");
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
    public int loopCount() {
        return info.loopCount();
    }

    @Override
    public int frameCount() {
        return (int) Math.min(Integer.MAX_VALUE, info.sampleCount());
    }

    /**
     * Returns whether the sequence has an alpha track.
     *
     * @return {@code true} when frames carry alpha
     */
    public boolean hasAlpha() {
        return alphaTrack != null;
    }

    /**
     * Returns the orientation the color track's matrix declares.
     *
     * @return the orientation
     */
    public com.github.auties00.smalt.image.Orientation orientation() {
        return colorTrack.orientation();
    }

    @Override
    public AnimationFrame read() throws IOException, MediaException, InterruptedException {
        return calls.call(this::nextFrame);
    }

    private AnimationFrame nextFrame() throws IOException, MediaException, InterruptedException {
        var state = calls.state();
        if (state.pending != null) {
            var frame = state.pending;
            state.pending = null;
            return frame;
        }
        if (state.exhausted) {
            return null;
        }
        var run = state.run;
        if (run.color == null) {
            run.color = nextColor();
            if (run.color == null) {
                return null;
            }
        }
        var done = true;
        try {
            if (alphaTrack != null && run.alpha == null) {
                run.alpha = run.samples.nextAlpha();
                if (run.alpha == null) {
                    throw new MediaException.Malformed("avif: the alpha track has fewer samples than the color track");
                }
            }
            LimitChecks.checkFrames(limits, state.frames + 1L);
            var frame = frame();
            state.frames++;
            return frame;
        } catch (InterruptedException exception) {
            // the run keeps the samples and the color picture for the next call
            done = false;
            throw exception;
        } finally {
            if (done) {
                run.finishFrame();
            }
        }
    }

    /**
     * Decodes a color sample and its alpha sample into a frame.
     *
     * @return the frame
     */
    private AnimationFrame frame() throws MediaException, InterruptedException {
        var color = calls.state().run.color;
        var picture = decode(highBitDepth);
        var start = relative(color.pts());
        var end = relative(color.pts() + Math.max(0, color.duration()));
        var straight = premultiplied ? HeifPictures.unpremultiply(picture) : picture;
        var rgba = highBitDepth && (straight instanceof Yuv16Picture || straight instanceof Rgba16Picture)
                ? ImageOps.toRgba16(straight) : ImageOps.toRgba(straight);
        return new AnimationFrame(rgba, start, Math.max(0, end - start));
    }

    /**
     * {@return a presentation time of the color track relative to its first sample, in
     * microseconds}
     *
     * @param pts the presentation time, in track time base units
     */
    private long relative(long pts) {
        return colorTrack.timeBase().toMicros(pts - colorBase);
    }

    /**
     * {@return the next color sample, or {@code null} at the end of the track}
     */
    private Packet nextColor() throws IOException, MediaException, InterruptedException {
        var packet = calls.state().run.samples.nextColor();
        if (packet != null && colorBase == Packet.NO_TIMESTAMP) {
            colorBase = packet.pts();
        }
        return packet;
    }

    /**
     * {@inheritDoc}
     *
     * @return {@code true}
     */
    @Override
    public boolean isSeekable() {
        return true;
    }

    /**
     * {@inheritDoc}
     *
     * <p>The frame then returned equals the one a decode from the start returns at that time
     * (see the class description).
     *
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if a sample decoded while seeking is corrupt, or the alpha
     * track has no sample for the frame
     * @throws MediaException.LimitExceeded if the samples of the two tracks are too far apart
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    @Override
    public void seek(long micros) throws IOException, MediaException, InterruptedException {
        var state = calls.state();
        // the first sample stays queued
        calls.run(this::findStart);
        var before = state.run;
        var after = new Run();
        try {
            calls.seekUnlessInterrupted(() -> {
                state.run = after;
                seekFrom(Math.max(0, micros));
            });
        } finally {
            // an interrupt brought the run of before back
            (state.run == before ? after : before).close();
        }
    }

    /**
     * Finds the timestamp of the first color sample, where the sequence starts.
     */
    private void findStart() throws IOException, MediaException, InterruptedException {
        if (colorBase == Packet.NO_TIMESTAMP) {
            var first = calls.state().run.samples.peekColor();
            if (first != null) {
                colorBase = first.pts();
            }
        }
    }

    /**
     * Seeks to a time at or after the first frame.
     *
     * <p>The color sample shown at the target is found from the last sync samples at or before
     * it. When the alpha track restarts after that sample, both tracks restart at half the time,
     * then a quarter, down to the start, until the alpha track restarts at or before it, and the
     * color track is decoded again up to the same sample.
     *
     * @param target the time relative to the first color sample, in microseconds, at least zero
     */
    private void seekFrom(long target) throws IOException, MediaException, InterruptedException {
        var state = calls.state();
        var run = state.run;
        state.pending = null;
        state.exhausted = false;
        if (colorBase == Packet.NO_TIMESTAMP) {
            state.exhausted = true;
            return;
        }
        var base = colorTrack.timeBase().toMicros(colorBase);
        restart(base + target);
        Packet color;
        while (true) {
            color = nextColor();
            if (color == null) {
                state.exhausted = true;
                return;
            }
            if (relative(color.pts() + Math.max(0, color.duration())) > target) {
                break;
            }
            skip(run.colorDecoder, colorTrack, color);
        }
        Packet alpha = null;
        if (alphaTrack != null) {
            var index = color.sampleIndex();
            if (!alphaRestartsBy(index)) {
                var time = target;
                do {
                    time /= 2;
                    // the last attempt restarts every track at its first sync sample, which an alpha track timed
                    // faster than its color track may hold before the first color sample
                    restart(time > 0 ? base + time : Math.min(0, base));
                } while (time > 0 && !alphaRestartsBy(index));
                if (!alphaRestartsBy(index)) {
                    throw new MediaException.Malformed("avif: the alpha track has no sample for color sample " + index);
                }
                color = colorSample(index);
            }
            alpha = alphaSample(index);
        }
        run.color = color;
        run.alpha = alpha;
        try {
            state.pending = frame();
        } finally {
            run.finishFrame();
        }
    }

    /**
     * Seeks the demuxer and resets the decoders.
     *
     * @param micros the presentation time the demuxer seeks to, in microseconds
     */
    private void restart(long micros) throws IOException, MediaException, InterruptedException {
        var state = calls.state();
        state.run.samples.seek(micros);
        state.run.resetDecoders();
        state.frames = 0;
    }

    /**
     * {@return whether the next alpha sample comes at or before a sample, so that its frame can be decoded}
     *
     * @param index the index of the sample
     */
    private boolean alphaRestartsBy(long index) throws IOException, MediaException, InterruptedException {
        var first = calls.state().run.samples.peekAlpha();
        return first != null && first.sampleIndex() <= index;
    }

    /**
     * Decodes the color samples before a sample and returns that sample.
     *
     * @param index the index of the sample
     * @return the sample
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the color track has no such sample after where it restarted
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    private Packet colorSample(long index) throws IOException, MediaException, InterruptedException {
        while (true) {
            var color = nextColor();
            if (color == null || color.sampleIndex() > index) {
                throw new MediaException.Malformed("avif: the color track has no sample " + index);
            }
            if (color.sampleIndex() == index) {
                return color;
            }
            skip(calls.state().run.colorDecoder, colorTrack, color);
        }
    }

    /**
     * Decodes the alpha samples before a sample and returns that sample.
     *
     * @param index the index of the sample
     * @return the sample
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the alpha track has no such sample
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    private Packet alphaSample(long index) throws IOException, MediaException, InterruptedException {
        while (true) {
            var alpha = calls.state().run.samples.nextAlpha();
            if (alpha == null || alpha.sampleIndex() > index) {
                throw new MediaException.Malformed("avif: the alpha track has no sample for color sample " + index);
            }
            if (alpha.sampleIndex() == index) {
                return alpha;
            }
            skip(calls.state().run.alphaDecoder, alphaTrack, alpha);
        }
    }

    /**
     * Decodes a sample for the decoding state of the samples after it and drops its picture.
     *
     * @param decoder the decoder of the track
     * @param track the track the sample belongs to
     * @param sample the sample decoded and dropped
     */
    private static void skip(ItemDecoder decoder, VideoTrack track, Packet sample) throws MediaException,
            InterruptedException {
        var picture = decoder.decodeSample(track.codecConfig().orElse(null), sample.data());
        if (picture != null) {
            picture.release();
        }
    }

    /**
     * Decodes the first frame as a planar picture, for still decoding.
     *
     * <p>Without {@code highBitDepth}, a YCgCo-Re or YCgCo-Ro source of more than 8 bits decodes to 8-bit RGBA
     * (see {@link Colors#toEightBit}), and color premultiplied by alpha to straight RGBA.
     *
     * @param highBitDepth whether a source of more than 8 bits keeps its depth
     * @return the picture of the first frame
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the sequence has no frame
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public Picture readFirstPicture(boolean highBitDepth) throws IOException, MediaException, InterruptedException {
        var color = nextColor();
        if (color == null) {
            throw new MediaException.Malformed("avif: the sequence has no frame");
        }
        var run = calls.state().run;
        Packet alpha = alphaTrack == null ? null : run.samples.nextAlpha();
        if (alphaTrack != null && alpha == null) {
            throw new MediaException.Malformed("avif: the alpha track has no sample");
        }
        run.color = color;
        run.alpha = alpha;
        var picture = decode(highBitDepth);
        run.finishFrame();
        var straight = premultiplied ? HeifPictures.unpremultiply(picture) : picture;
        return highBitDepth ? straight : Colors.toEightBit(straight);
    }

    /**
     * Decodes the color sample and the alpha sample of the frame being decoded into a planar picture. An interrupted
     * call keeps the color picture for the next one.
     *
     * @param wide whether a source of more than 8 bits keeps its depth; a YCgCo-Re or YCgCo-Ro source keeps it
     * regardless (see {@link Colors#reducesToRgb})
     * @return the picture
     */
    private Picture decode(boolean wide) throws MediaException, InterruptedException {
        var run = calls.state().run;
        if (run.colorFrame == null) {
            run.colorFrame = run.colorDecoder.decodeSample(colorTrack.codecConfig().orElse(null), run.color.data());
            if (run.colorFrame == null) {
                throw new MediaException.Malformed("avif: a color sample shows no frame");
            }
        }
        var colorFrame = run.colorFrame;
        var lightProperty = info.property(HeifProperty.ContentLightLevel.class);
        var masteringProperty = info.property(HeifProperty.MasteringDisplay.class);
        var description = Colors.colorInfo(nclx, colorFrame.seqHdr,
                masteringProperty != null ? HeifPictures.masteringDisplay(masteringProperty) : run.colorDecoder.masteringDisplay(),
                lightProperty != null ? HeifPictures.contentLightLevel(lightProperty) : run.colorDecoder.contentLightLevel());
        var canvas = new Canvas(limits, colorFrame.w, colorFrame.h, SequenceHeader.chromaFormat(colorFrame.layout),
                colorFrame.bpc, colorFrame.bpc > 8 && (wide || Colors.reducesToRgb(description.matrix(),
                colorFrame.bpc)), run.alpha != null);
        canvas.writeColor(colorFrame, 0, 0, colorFrame.w, colorFrame.h, true);
        if (run.alpha != null) {
            var alphaFrame = run.alphaDecoder.decodeSample(alphaTrack.codecConfig().orElse(null), run.alpha.data());
            if (alphaFrame == null) {
                throw new MediaException.Malformed("avif: an alpha sample shows no frame");
            }
            try {
                var limited = !alphaFrame.seqHdr.colorRange;
                if (alphaFrame.w == colorFrame.w && alphaFrame.h == colorFrame.h) {
                    canvas.writeAlpha(alphaFrame, 0, 0, colorFrame.w, colorFrame.h, limited);
                } else {
                    var luma = HeifPictures.lumaPicture(alphaFrame.data[0], 0, alphaFrame.stride[0], alphaFrame.w,
                            alphaFrame.h, alphaFrame.bpc);
                    canvas.writeAlpha(HeifPictures.resampleAlpha(luma, colorFrame.w, colorFrame.h), 0, 0,
                            colorFrame.w, colorFrame.h, limited);
                }
            } finally {
                alphaFrame.release();
            }
        }
        return canvas.toPicture(description);
    }

    @Override
    public void close() {
        calls.state().run.close();
        demuxer.close();
    }

    /**
     * The decoding from the start of the sequence or from a seek on: the samples read and not decoded, the decoders, and
     * what an interrupted call holds of the frame it was decoding. A seek starts another one, so that a seek given up
     * leaves this one as it was.
     */
    private final class Run {
        /**
         * The samples read from the demuxer.
         */
        private final HeifSequence samples = new HeifSequence(demuxer, colorTrack.id(),
                alphaTrack == null ? -1 : alphaTrack.id(), limits, "avif");

        /**
         * The decoder of the color track.
         */
        private final ItemDecoder colorDecoder = new ItemDecoder(limits, true);

        /**
         * The decoder of the alpha track, or {@code null} without one.
         */
        private final ItemDecoder alphaDecoder = alphaTrack == null ? null : new ItemDecoder(limits, true);

        /**
         * The color sample of the frame being decoded, or {@code null}.
         */
        private Packet color;

        /**
         * The alpha sample of the frame being decoded, or {@code null}.
         */
        private Packet alpha;

        /**
         * The decoded color sample, or {@code null}.
         */
        private Av1Picture colorFrame;

        /**
         * Gives up what is held of the frame being decoded.
         */
        private void finishFrame() {
            color = null;
            alpha = null;
            if (colorFrame != null) {
                colorFrame.release();
                colorFrame = null;
            }
        }

        private void resetDecoders() {
            colorDecoder.close();
            if (alphaDecoder != null) {
                alphaDecoder.close();
            }
        }

        private void close() {
            finishFrame();
            resetDecoders();
            samples.clear();
        }
    }

    /**
     * Where the reader is.
     */
    static final class State implements ReaderState<State> {
        /**
         * The decoding the next frame comes from.
         */
        private Run run;

        /**
         * The frame a seek decoded and the next read returns, or {@code null}.
         */
        private AnimationFrame pending;

        /**
         * Whether a seek reached the end.
         */
        private boolean exhausted;

        /**
         * The number of frames returned since the start or the last seek.
         */
        private int frames;

        @Override
        public void copyFrom(State from) {
            run = from.run;
            pending = from.pending;
            exhausted = from.exhausted;
            frames = from.frames;
        }
    }
}

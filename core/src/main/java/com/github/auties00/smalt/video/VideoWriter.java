package com.github.auties00.smalt.video;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.Muxer;
import com.github.auties00.smalt.container.internal.MuxerCheckpoints;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.internal.codec.EncoderCheckpoints;
import com.github.auties00.smalt.internal.codec.WriterSupport;
import com.github.auties00.smalt.internal.task.Uninterruptible;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.transcode.OutputContainer;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;

/**
 * Encodes pictures into the video track of a new media file, the writing counterpart of
 * {@link VideoReader}.
 *
 * <p>The writer opens the encoder and the muxer, declares the track and keeps its timing: pictures
 * are passed in presentation order through {@code write} and {@link #finish()} drains the encoder
 * and completes the file. {@link #write(Picture)} places a frame right after the previous one, at
 * the nominal {@link VideoWriterOptions#frameRate()}, so a constant-rate stream needs no
 * timestamps; {@link #write(Picture, long)} and {@link #write(Picture, long, long)} place a frame
 * at a presentation time, for a variable-rate stream or a gap. The timestamps a
 * {@link VideoReader} of the file returns are those of the frames written, rounded to the track's
 * time base ({@link VideoWriterOptions#timeBase()}), shifted together where the container makes
 * the presentation start at its first frame. The encoder and the track are created at the first
 * picture when the options leave the size to it. An instance that is closed without finishing
 * leaves the output incomplete, so it is typically used as:
 * {@snippet :
 * try (var writer = VideoWriter.open(sink, OutputContainer.MP4)) {
 *     for (var frame = reader.read(); frame != null; frame = reader.read()) {
 *         writer.write(frame.picture());
 *     }
 *     writer.finish();
 * }
 * }
 *
 * <p>A call that ends with {@link InterruptedException} has had no effect: the writer and the bytes its sink finally
 * holds are as if it had not been made, so the same call may be made again, or another one, and the file is that of
 * a run without the interrupt. A {@code write} encodes its picture as its one step that answers an interrupt; once
 * the picture is encoded the call has its effect, and the packets that the muxer did not take before an interrupt
 * are handed over first by the next call, which returns normally with the interrupt status set. {@link #finish()}
 * saves the state of the encoder before it flushes it and takes the flush back, with the packets the flush made,
 * when it is interrupted before its output's commit, under the rules of the muxer's own
 * {@link com.github.auties00.smalt.container.Muxer#finish()} (a sink that cannot seek and took a part of the file
 * keeps it). An encoder of another provider, or a muxer of the caller's, offers no such state: their finish cannot be
 * taken back once begun, so an interrupted {@code finish()} keeps its place, and only {@code finish()}, which goes
 * on, or {@link #close()} can follow. A call that fails otherwise leaves the writer usable only for
 * {@link #close()}.
 *
 * <p>Instances are not thread-safe.
 */
public final class VideoWriter implements AutoCloseable {
    /**
     * The identifier of the written track.
     */
    private static final int TRACK_ID = 1;

    /**
     * The bits per pixel and frame of the default bitrate.
     */
    private static final double DEFAULT_BITS_PER_PIXEL = 0.1;

    /**
     * The lowest default bitrate, in bits per second.
     */
    private static final long MIN_DEFAULT_BITRATE = 100_000;

    /**
     * The highest default bitrate, in bits per second.
     */
    private static final long MAX_DEFAULT_BITRATE = 50_000_000;

    /**
     * The number of recent frames whose times are kept to restamp the encoder's packets, more than
     * any encoder holds back.
     */
    private static final int TIMING_WINDOW = 4096;

    private final Muxer muxer;
    private final Codec codec;
    private final VideoWriterOptions options;

    /**
     * The duration of one frame at the nominal rate, in seconds.
     */
    private final Rational interval;

    /**
     * The encoder, or {@code null} before the coded size is known.
     */
    private VideoEncoder encoder;

    /**
     * The declared track, or {@code null} before the coded size is known.
     */
    private VideoTrack track;

    /**
     * The time base of the track, or {@code null} before the coded size is known.
     */
    private Rational timeBase;

    /**
     * The interval between the timestamps the encoder receives, in encoder time base units, or 0
     * when the encoder receives the track's own timestamps.
     */
    private long step;

    /**
     * The presentation times of the last {@value #TIMING_WINDOW} frames in track time base units,
     * indexed by frame number modulo the window, or {@code null} when {@link #step} is 0.
     */
    private long[] starts;

    /**
     * The end times matching {@link #starts}.
     */
    private long[] ends;

    /**
     * The start of the current run of back-to-back nominal frames, in track time base units.
     */
    private long anchor;

    /**
     * The number of nominal frames in the current run.
     */
    private long run;

    /**
     * The presentation timestamp of the last frame, in track time base units, or
     * {@link Long#MIN_VALUE} before the first.
     */
    private long lastPts = Long.MIN_VALUE;

    /**
     * The end of the last frame, in track time base units.
     */
    private long end;

    private long framesWritten;

    /**
     * The number of frames passed to the encoder, counting the one being encoded.
     */
    private long framesFed;

    /**
     * Whether a key frame was requested before the encoder existed.
     */
    private boolean keyframePending;

    private boolean finished;

    /**
     * Whether a call failed after it started encoding, which leaves the output unusable.
     */
    private boolean failed;

    /**
     * Whether the muxer has not taken the declared track yet: the first picture was encoded, and its call was
     * interrupted before the muxer took it.
     */
    private boolean trackOwed;

    /**
     * Whether the muxer has not taken the tags of the options yet.
     */
    private boolean tagsOwed;

    /**
     * A packet taken from the encoder that the muxer has not taken yet, or {@code null}.
     */
    private Packet owed;

    /**
     * Whether the encoder may still queue packets of an encoded picture that the muxer has not taken.
     */
    private boolean polling;

    /**
     * The finish that cannot be taken back, after it was interrupted, or {@code null}.
     */
    private Finishing finishing;

    /**
     * Constructs a writer, creating the encoder and declaring the track when the size is known.
     *
     * @param muxer the muxer, owned by the writer, to which nothing was written
     * @param codec the codec to encode
     * @param options the settings
     */
    private VideoWriter(Muxer muxer, Codec codec, VideoWriterOptions options) throws IOException,
            MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
            InterruptedException {
        this.muxer = muxer;
        this.codec = codec;
        this.options = options;
        this.interval = options.frameRate().invert();
        if (options.alpha() && !VideoEncoders.encodesAlpha(codec)) {
            throw new MediaException.Unsupported.Feature("alpha", codec.displayName() + " cannot code alpha");
        }
        WriterSupport.requireTags(muxer, options.tags());
        if (options.width().isPresent()) {
            start(options.width().getAsInt(), options.height().getAsInt());
            settle();
        }
    }

    /**
     * Creates a writer of a file of a container profile, coded with the profile's default codec at
     * the size of the first picture and 30 frames per second.
     *
     * @param output the sink, written from its position and not closed by the writer
     * @param container the file profile
     * @return the writer, which the caller finishes and closes
     * @throws IllegalArgumentException if the profile carries no video
     * @throws MediaException.Unsupported if no encoder is available for a default codec of the
     * profile
     * @throws IOException if writing the sink fails
     * @throws MediaException.LimitExceeded if the options give the coded size and it exceeds the default limits
     * @throws MediaException.CapacityExceeded if the tags exceed what the container can store
     * @throws InterruptedException if the thread is interrupted
     * @see #open(MediaSink, OutputContainer, VideoWriterOptions)
     */
    public static VideoWriter open(MediaSink output, OutputContainer container) throws IOException,
            MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
            InterruptedException {
        return open(output, container, VideoWriterOptions.defaults());
    }

    /**
     * Creates a writer of a file of a container profile.
     *
     * <p>The codec is {@link VideoWriterOptions#codec()}, or else the first codec of
     * {@link OutputContainer#videoCodecs()} that an encoder is available for. The muxer is the one
     * {@link Containers#openMuxer(OutputContainer, MediaSink)} returns.
     *
     * @param output the sink, written from its position and not closed by the writer
     * @param container the file profile
     * @param options the codec, size, frame rate and coding settings
     * @return the writer, which the caller finishes and closes
     * @throws IllegalArgumentException if the profile cannot carry the codec or carries no video,
     * the orientation is not {@link Orientation#NORMAL} and the profile stores none, the options ask
     * for alpha, name no codec that codes it in band ({@link VideoEncoders#encodesAlphaInBand(Codec)}) and
     * the profile stores no alpha stream, or the codec cannot code the size, rate or bitrate
     * @throws IOException if writing the sink fails
     * @throws MediaException.Unsupported if no encoder is available for the codec, the options ask for
     * alpha and the codec cannot code it, or the tags are not empty and the profile cannot store tags
     * @throws MediaException.LimitExceeded if the options give the coded size and it exceeds the default limits
     * @throws MediaException.CapacityExceeded if the tags exceed what the container can store
     * @throws InterruptedException if the thread is interrupted
     */
    public static VideoWriter open(MediaSink output, OutputContainer container, VideoWriterOptions options)
            throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
                   MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(output, "output");
        Objects.requireNonNull(container, "container");
        Objects.requireNonNull(options, "options");
        if (options.alpha() && !container.storesAlpha() && !options.codec().map(VideoEncoders::encodesAlphaInBand)
                .orElse(false)) {
            throw new IllegalArgumentException(container + " files store no alpha stream; name a codec that codes "
                    + "alpha in its own bitstream");
        }
        var codec = WriterSupport.codec(options.codec(), container, container.videoCodecs(), VideoEncoders::isSupported,
                "video");
        if (options.orientation() != Orientation.NORMAL && !container.storesOrientation()) {
            throw new IllegalArgumentException(container + " files store no display orientation");
        }
        var muxer = Containers.openMuxer(container, output);
        VideoWriter writer = null;
        try {
            writer = new VideoWriter(muxer, codec, options);
        } finally {
            if (writer == null) {
                muxer.close();
            }
        }
        return writer;
    }

    /**
     * Creates a writer that writes its track to a caller's muxer, for muxer options the profiles of
     * {@link OutputContainer} do not choose.
     *
     * <p>The track is declared with the identifier 1. The writer owns the muxer from the moment
     * this method returns: {@link #finish()} finishes it and {@link #close()} closes it. When this
     * method fails, the muxer stays with the caller.
     *
     * @param muxer the muxer, to which nothing was written yet
     * @param options the codec, size, frame rate and coding settings; the codec is required
     * @return the writer, which the caller finishes and closes
     * @throws IllegalArgumentException if the options name no codec, or the muxer cannot carry the
     * codec, the options ask for alpha of a codec that codes it as a second stream and the muxer stores
     * none ({@link Muxer#supportsAlpha()}), or the codec cannot code the size, rate or bitrate
     * @throws IllegalStateException if a packet was already written to the muxer
     * @throws IOException if writing the sink fails
     * @throws MediaException.Unsupported if no encoder is available for the codec, the options ask for
     * alpha and the codec cannot code it, or the tags are not empty and the muxer cannot store tags
     * @throws MediaException.LimitExceeded if the options give the coded size and it exceeds the default limits
     * @throws MediaException.CapacityExceeded if the tags exceed what the muxer can store
     * @throws InterruptedException if the thread is interrupted
     */
    public static VideoWriter open(Muxer muxer, VideoWriterOptions options) throws IOException,
            MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
            InterruptedException {
        Objects.requireNonNull(muxer, "muxer");
        Objects.requireNonNull(options, "options");
        var codec = WriterSupport.codec(options.codec(), VideoEncoders::isSupported);
        if (options.alpha() && !muxer.supportsAlpha() && !VideoEncoders.encodesAlphaInBand(codec)) {
            throw new IllegalArgumentException(muxer.getClass().getSimpleName() + " stores no alpha stream");
        }
        return new VideoWriter(muxer, codec, options);
    }

    /**
     * Creates the encoder for the coded size and declares the track.
     *
     * @param width the coded width
     * @param height the coded height
     */
    private void start(int width, int height) throws MediaException.Unsupported, MediaException.LimitExceeded {
        var rate = options.frameRate();
        var bitrate = options.bitrate().orElseGet(() -> Math.clamp(
                Math.round(DEFAULT_BITS_PER_PIXEL * width * height * rate.toDouble()),
                MIN_DEFAULT_BITRATE, MAX_DEFAULT_BITRATE));
        var builder = VideoEncoderOptions.of(width, height, rate, bitrate).toBuilder()
                .realtime(options.realtime())
                .threads(options.threads())
                .alpha(options.alpha());
        if (!options.periodicKeyframes()) {
            builder.noPeriodicKeyframes();
        } else {
            options.keyframeInterval().ifPresent(builder::keyframeInterval);
        }
        var created = VideoEncoders.create(codec, builder.build());
        var failing = true;
        try {
            var trackTimeBase = options.timeBase().orElse(created.timeBase());
            var declared = VideoTrack.builder()
                    .id(TRACK_ID)
                    .codec(created.codec())
                    .timeBase(trackTimeBase)
                    .codecConfig(created.codecConfig().orElse(null))
                    .width(width)
                    .height(height)
                    .frameRate(rate)
                    .orientation(options.orientation())
                    .color(options.color().orElse(null))
                    .language(options.language().orElse(null))
                    .alpha(options.alpha() && !VideoEncoders.encodesAlphaInBand(codec))
                    .build();
            if (keyframePending) {
                created.requestKeyframe();
            }
            if (!trackTimeBase.reduce().equals(created.timeBase().reduce())) {
                step = Math.max(1, interval.rescale(1, created.timeBase()));
                starts = new long[TIMING_WINDOW];
                ends = new long[TIMING_WINDOW];
            }
            timeBase = trackTimeBase;
            track = declared;
            encoder = created;
            trackOwed = true;
            tagsOwed = !options.tags().isEmpty();
            failing = false;
        } finally {
            if (failing) {
                created.close();
            }
        }
    }

    /**
     * {@return the codec of the written track}
     */
    public Codec codec() {
        return codec;
    }

    /**
     * {@return the track as declared to the muxer: its codec, coded size, frame rate, time base
     * and the encoder's configuration, or empty while the size waits for the first picture}
     */
    public Optional<VideoTrack> track() {
        return Optional.ofNullable(track);
    }

    /**
     * {@return the number of frames written so far}
     */
    public long framesWritten() {
        return framesWritten;
    }

    /**
     * {@return the end of the last frame written, in microseconds, or 0 before the first}
     */
    public long durationMicros() {
        return track == null ? 0 : timeBase.toMicros(end);
    }

    /**
     * Encodes a frame that starts where the previous one ends, or at zero for the first, and lasts
     * one interval of the nominal frame rate.
     *
     * <p>A run of such frames after a timed one is placed on the nominal rate's grid from that
     * frame, so the timestamps do not drift however long the run. The picture is not retained.
     *
     * @param picture the frame, of the coded size, in any representation
     * @throws IllegalArgumentException if the picture size differs from the coded size
     * @throws IllegalStateException if the writer is finished or an earlier call failed
     * @throws IOException if writing the output fails
     * @throws MediaException.Unsupported if the size comes from the first picture and no encoder of the codec codes it,
     * the muxer cannot carry the track, or the muxer cannot store a change of the codec configuration
     * @throws MediaException.LimitExceeded if the size comes from the first picture and exceeds the default limits
     * @throws MediaException.CapacityExceeded if the tags exceed what the container can store, or the output exceeds
     * what the container can represent
     * @throws InterruptedException if the thread is interrupted
     */
    public void write(Picture picture) throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(picture, "picture");
        requireOpen();
        var fresh = prepare(picture);
        var pts = anchor + interval.rescale(run, timeBase);
        var frameEnd = anchor + interval.rescale(run + 1, timeBase);
        encode(picture, pts, frameEnd, fresh);
        run++;
    }

    /**
     * Encodes a frame presented at a time, lasting one interval of the nominal frame rate.
     *
     * <p>Later {@link #write(Picture)} calls continue the nominal grid from this frame. The
     * picture is not retained.
     *
     * @param picture the frame, of the coded size, in any representation
     * @param micros the presentation time in microseconds, non-negative and, in the track's time
     * base, after the previous frame's
     * @throws IllegalArgumentException if the picture size differs from the coded size, or the time
     * is negative or not after the previous frame's
     * @throws IllegalStateException if the writer is finished or an earlier call failed
     * @throws IOException if writing the output fails
     * @throws MediaException.Unsupported if the size comes from the first picture and no encoder of the codec codes it,
     * the muxer cannot carry the track, or the muxer cannot store a change of the codec configuration
     * @throws MediaException.LimitExceeded if the size comes from the first picture and exceeds the default limits
     * @throws MediaException.CapacityExceeded if the tags exceed what the container can store, or the output exceeds
     * what the container can represent
     * @throws InterruptedException if the thread is interrupted
     */
    public void write(Picture picture, long micros) throws IOException, MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(picture, "picture");
        requireOpen();
        nonNegative(micros);
        var fresh = prepare(picture);
        var pts = Rational.MICROSECONDS.rescale(micros, timeBase);
        requireAfterPrevious(pts, micros, fresh);
        encode(picture, pts, pts + interval.rescale(1, timeBase), fresh);
        anchor = pts;
        run = 1;
    }

    /**
     * Encodes a frame presented at a time for a duration.
     *
     * <p>Later {@link #write(Picture)} calls place their frames from the end of this one. The
     * picture is not retained.
     *
     * @param picture the frame, of the coded size, in any representation
     * @param micros the presentation time in microseconds, non-negative and, in the track's time
     * base, after the previous frame's
     * @param durationMicros the display duration in microseconds, positive
     * @throws IllegalArgumentException if the picture size differs from the coded size, the time is
     * negative or not after the previous frame's, or the duration is not positive
     * @throws IllegalStateException if the writer is finished or an earlier call failed
     * @throws IOException if writing the output fails
     * @throws MediaException.Unsupported if the size comes from the first picture and no encoder of the codec codes it,
     * the muxer cannot carry the track, or the muxer cannot store a change of the codec configuration
     * @throws MediaException.LimitExceeded if the size comes from the first picture and exceeds the default limits
     * @throws MediaException.CapacityExceeded if the tags exceed what the container can store, or the output exceeds
     * what the container can represent
     * @throws InterruptedException if the thread is interrupted
     */
    public void write(Picture picture, long micros, long durationMicros) throws IOException, MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(picture, "picture");
        requireOpen();
        nonNegative(micros);
        if (durationMicros <= 0) {
            throw new IllegalArgumentException("frame duration " + durationMicros + " is not positive");
        }
        var fresh = prepare(picture);
        var pts = Rational.MICROSECONDS.rescale(micros, timeBase);
        requireAfterPrevious(pts, micros, fresh);
        var frameEnd = Math.max(pts + 1,
                Rational.MICROSECONDS.rescale(Math.addExact(micros, durationMicros), timeBase));
        encode(picture, pts, frameEnd, fresh);
        anchor = frameEnd;
        run = 0;
    }

    /**
     * Requests that the next frame be coded as a key frame, from which a decoder can start without
     * any earlier packet.
     *
     * <p>Requests made before that frame collapse into one key frame. Before the encoder exists
     * (while the size waits for the first picture) the request is held for the first frame, which
     * is a key frame anyway.
     *
     * @throws IllegalStateException if the writer is finished or an earlier call failed
     * @throws MediaException.Unsupported if the encoder cannot force a key frame
     * @see VideoEncoder#requestKeyframe()
     */
    public void requestKeyframe() throws MediaException.Unsupported {
        requireOpen(false);
        if (encoder == null) {
            keyframePending = true;
        } else {
            encoder.requestKeyframe();
        }
    }

    /**
     * Rejects a call once the writer is finished or failed.
     *
     * @throws IllegalStateException if the writer is finished or failed
     */
    private void requireOpen() {
        requireOpen(false);
    }

    /**
     * Rejects a call once the writer is finished or failed, or, but for {@code finish}, once a finish that cannot
     * be taken back was interrupted.
     *
     * @param finish whether the call is {@link #finish()}
     * @throws IllegalStateException if the writer is finished or failed, or the call cannot follow
     */
    private void requireOpen(boolean finish) {
        if (finished) {
            throw new IllegalStateException("the writer is finished");
        }
        if (failed) {
            throw new IllegalStateException("an earlier call failed; the output is incomplete");
        }
        if (finishing != null && !finish) {
            throw new IllegalStateException("finish() was interrupted after the encoder or the muxer began a finish"
                    + " that cannot be taken back: only finish(), which goes on, or close() can follow");
        }
    }

    /**
     * Rejects a negative presentation time.
     *
     * @param micros the time in microseconds
     * @throws IllegalArgumentException if the time is negative
     */
    private static void nonNegative(long micros) {
        if (micros < 0) {
            throw new IllegalArgumentException("presentation time " + micros + " is negative");
        }
    }

    /**
     * Creates the encoder at the first picture when the size was left to it, and checks the
     * picture's size.
     *
     * @param picture the next picture
     * @return whether this call created the encoder
     * @throws IllegalArgumentException if the picture size differs from the coded size
     * @throws IOException if writing the sink fails
     * @throws MediaException.Unsupported if the input uses a feature that is not supported
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     * @throws InterruptedException if the thread is interrupted
     */
    private boolean prepare(Picture picture) throws IOException, MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        settleOrFail();
        if (encoder != null) {
            if (picture.width() != encoder.width() || picture.height() != encoder.height()) {
                throw new IllegalArgumentException("picture of " + picture.width() + "x" + picture.height()
                        + " does not match the coded size " + encoder.width() + "x" + encoder.height());
            }
            return false;
        }
        start(picture.width(), picture.height());
        return true;
    }

    /**
     * Puts the writer back to its state before {@link #start(int, int)}, when the call that created the encoder
     * ends without its effect.
     */
    private void unstart() {
        var created = encoder;
        encoder = null;
        track = null;
        timeBase = null;
        step = 0;
        starts = null;
        ends = null;
        trackOwed = false;
        tagsOwed = false;
        created.close();
    }

    /**
     * Rejects a timestamp at or before the previous frame's.
     *
     * @param pts the timestamp in track time base units
     * @param micros the requested time, for the message
     * @throws IllegalArgumentException if the timestamp is not after the previous frame's
     */
    private void requireAfterPrevious(long pts, long micros, boolean fresh) {
        if (pts <= lastPts) {
            if (fresh) {
                unstart();
            }
            throw new IllegalArgumentException("presentation time " + micros + " us is not after the previous frame "
                    + "in the track time base " + timeBase);
        }
    }

    /**
     * Encodes a frame and writes the packets it completes.
     *
     * @param picture the picture to encode
     * @param pts the presentation timestamp in track time base units
     * @param frameEnd the end of the frame in track time base units, after {@code pts}
     * @param fresh whether the call created the encoder, which it closes again when the encoder does not take the
     *     picture
     */
    private void encode(Picture picture, long pts, long frameEnd, boolean fresh) throws IOException,
            MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
            InterruptedException {
        var frame = framesFed;
        var failing = true;
        try {
            if (step == 0) {
                encoder.encode(new VideoFrame(picture, pts, frameEnd - pts, false));
            } else {
                encoder.encode(new VideoFrame(picture, frame * step, step, false));
            }
            failing = false;
        } catch (InterruptedException exception) {
            failing = false;
            // the encoder did not take the picture
            if (fresh) {
                unstart();
            }
            throw exception;
        } finally {
            if (failing) {
                failed = true;
            }
        }
        if (step != 0) {
            starts[(int) (frame % TIMING_WINDOW)] = pts;
            ends[(int) (frame % TIMING_WINDOW)] = frameEnd;
            framesFed++;
        }
        if (fresh) {
            keyframePending = false;
        }
        lastPts = pts;
        end = frameEnd;
        framesWritten++;
        polling = true;
        var settleFailed = true;
        try {
            // the call has its effect: the next call hands over what the muxer did not take, and the status is set
            Uninterruptible.<IOException, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded>attemptAll(this::settle);
            settleFailed = false;
        } finally {
            if (settleFailed) {
                failed = true;
            }
        }
    }

    /**
     * Hands over what earlier calls owe the muxer, failing the writer on an error other than an interrupt.
     *
     * @throws IOException if writing the sink fails
     * @throws MediaException.Unsupported if the muxer cannot store the track
     * @throws MediaException.LimitExceeded if a size exceeds the muxer's limits
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     * @throws InterruptedException if the thread is interrupted; what is owed stays owed
     */
    private void settleOrFail() throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded, InterruptedException {
        var failing = true;
        try {
            settle();
            failing = false;
        } catch (InterruptedException exception) {
            failing = false;
            throw exception;
        } finally {
            if (failing) {
                failed = true;
            }
        }
    }

    /**
     * Hands over, in order, what the muxer has not taken yet: the track, the tags, the packet taken from the encoder
     * and the packets the encoder still queues. Each of them is taken whole or not at all.
     *
     * @throws IOException if writing the sink fails
     * @throws MediaException.Unsupported if the muxer cannot store the track
     * @throws MediaException.LimitExceeded if a size exceeds the muxer's limits
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     * @throws InterruptedException if the thread is interrupted; what is left stays owed
     */
    private void settle() throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded, InterruptedException {
        settleDeclarations();
        settlePackets();
    }

    /**
     * Hands over the track and the tags if the muxer has not taken them yet, each whole or not at all.
     *
     * @throws IOException if writing the sink fails
     * @throws MediaException.Unsupported if the muxer cannot store the track
     * @throws MediaException.LimitExceeded if a size exceeds the muxer's limits
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     * @throws InterruptedException if the thread is interrupted; what is left stays owed
     */
    private void settleDeclarations() throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded, InterruptedException {
        if (trackOwed) {
            WriterSupport.addTrack(muxer, track);
            trackOwed = false;
        }
        if (tagsOwed) {
            WriterSupport.writeTags(muxer, options.tags());
            tagsOwed = false;
        }
    }

    /**
     * Hands over the packet taken from the encoder and the packets the encoder still queues, each whole or not at
     * all.
     *
     * @throws IOException if writing the sink fails
     * @throws MediaException.Unsupported if a packet changes the codec configuration and the muxer cannot store it
     * @throws MediaException.LimitExceeded if a size exceeds the muxer's limits
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     * @throws InterruptedException if the thread is interrupted; what is left stays owed
     */
    private void settlePackets() throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded, InterruptedException {
        if (owed != null) {
            WriterSupport.writePacket(muxer, owed);
            owed = null;
        }
        if (polling) {
            for (var packet = encoder.poll(); packet != null; packet = encoder.poll()) {
                owed = muxed(packet);
                WriterSupport.writePacket(muxer, owed);
                owed = null;
            }
            polling = false;
        }
    }

    /**
     * Gives a packet of the encoder the timing and the track of the file.
     *
     * @param packet a packet of the encoder
     * @return the packet the muxer takes
     */
    private Packet muxed(Packet packet) {
        if (step != 0) {
            var pts = restamp(packet.pts());
            var duration = packet.duration();
            if (packet.pts() != Packet.NO_TIMESTAMP && Math.floorMod(packet.pts(), step) == 0
                    && packet.pts() / step < framesFed) {
                duration = ends[slot(packet.pts() / step)] - pts;
            } else if (duration > 0) {
                duration = Math.max(1, interval.rescale(1, timeBase) * duration / step);
            }
            packet = packet.withTiming(pts, restamp(packet.dts()), duration);
        }
        return packet.withTrackId(TRACK_ID);
    }

    /**
     * Converts an encoder timestamp to the track's time base through the times of the frames.
     *
     * <p>Encoder timestamps of frame {@code k} are {@code k * step}; a timestamp between two
     * frames (a decoding timestamp shifted by the encoder's reordering delay) is placed between
     * their times in proportion, and one before the first frame is extrapolated back from it at the
     * nominal rate.
     *
     * @param value the encoder timestamp, or {@link Packet#NO_TIMESTAMP}
     * @return the track timestamp, or {@link Packet#NO_TIMESTAMP}
     */
    private long restamp(long value) {
        if (value == Packet.NO_TIMESTAMP) {
            return value;
        }
        var frame = Math.floorDiv(value, step);
        var offset = value - frame * step;
        var nominal = interval.rescale(1, timeBase);
        if (frame < 0) {
            return starts[0] + Math.multiplyExact(frame, nominal) + nominal * offset / step;
        }
        var start = starts[slot(frame)];
        if (offset == 0) {
            return start;
        }
        var next = frame + 1 < framesFed ? starts[slot(frame + 1)] : ends[slot(frame)];
        return start + (next - start) * offset / step;
    }

    /**
     * Returns the slot of a frame in the timing window.
     *
     * @param frame the frame number, of one of the last {@value #TIMING_WINDOW} frames
     * @return the slot
     * @throws IllegalStateException if the frame left the window
     */
    private int slot(long frame) {
        if (frame >= framesFed || frame < framesFed - TIMING_WINDOW) {
            throw new IllegalStateException("encoder timestamp of frame " + frame + " is outside the last "
                    + TIMING_WINDOW + " frames");
        }
        return (int) (frame % TIMING_WINDOW);
    }

    /**
     * Drains the encoder and completes the file.
     *
     * <p>A codec configuration the encoder reports differently once drained replaces the declared
     * one where the container can store it.
     *
     * @throws IllegalStateException if the writer is already finished, an earlier call failed, or
     * no picture was written and the options left the size to the first picture
     * @throws IOException if writing the output fails
     * @throws MediaException.Unsupported if a last packet changes the codec configuration and the container cannot
     * store the change
     * @throws MediaException.LimitExceeded if packet data the muxer reads exceeds the default limits
     * @throws MediaException.CapacityExceeded if the completed file exceeds what the container can represent
     * @throws InterruptedException if the thread is interrupted; the call has had no effect then, or, for an encoder
     * or a muxer whose finish cannot be taken back, goes on when it is made again
     */
    public void finish() throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded, InterruptedException {
        requireOpen(true);
        if (encoder == null) {
            throw new IllegalStateException("no picture was written, so the coded size is unknown");
        }
        var failing = true;
        try {
            if (finishing == null) {
                settleDeclarations();
                var saved = EncoderCheckpoints.checkpoint(encoder);
                if (saved != null) {
                    MuxerCheckpoints.Checkpoint held;
                    var holdFailed = true;
                    try {
                        held = MuxerCheckpoints.hold(muxer);
                        holdFailed = false;
                    } finally {
                        if (holdFailed) {
                            saved.release();
                        }
                    }
                    if (held != null) {
                        // the packets earlier calls owe are handed over inside the held finish, and taken back
                        // with it
                        finishWhole(saved, held);
                        failing = false;
                        return;
                    }
                    if (owed != null || polling) {
                        // a finish in steps keeps what it hands over, so it saves the encoder after that
                        saved.release();
                        settlePackets();
                        saved = EncoderCheckpoints.checkpoint(encoder);
                    }
                } else {
                    settlePackets();
                }
                finishing = new Finishing(saved);
            }
            finishInSteps();
            failing = false;
        } catch (InterruptedException exception) {
            failing = false;
            throw exception;
        } finally {
            if (failing) {
                failed = true;
            }
        }
    }

    /**
     * Finishes with the encoder's state saved and the muxer's output held, so that an interrupt before the commit of
     * the output takes the whole call back.
     *
     * @param saved the state of the encoder
     * @param held the state of the muxer, whose output gathers what the calls write
     */
    private void finishWhole(EncoderCheckpoints.Checkpoint saved, MuxerCheckpoints.Checkpoint held)
            throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
                   MediaException.CapacityExceeded, InterruptedException {
        var owed = this.owed;
        var polling = this.polling;
        var failing = true;
        try {
            settlePackets();
            encoder.finish();
            for (var packet = encoder.poll(); packet != null; packet = encoder.poll()) {
                WriterSupport.writePacket(muxer, muxed(packet));
            }
            configure();
            WriterSupport.finish(muxer);
            failing = false;
        } catch (InterruptedException exception) {
            failing = false;
            if (held.kept()) {
                // the sink, which cannot seek, took a part of the file: only the muxer's finish is left
                saved.release();
                finishing = new Finishing(null);
                finishing.flushed = true;
                finishing.configured = true;
            } else {
                held.restore();
                saved.restore();
                saved.release();
                this.owed = owed;
                this.polling = polling;
            }
            throw exception;
        } finally {
            if (failing) {
                saved.release();
            }
        }
        held.release();
        saved.release();
        finished = true;
    }

    /**
     * Finishes, or goes on with a finish that cannot be taken back: the encoder's finish is resumable, and every
     * packet, the configuration and the muxer's finish are each taken whole or not at all.
     */
    private void finishInSteps() throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded, InterruptedException {
        try {
            if (!finishing.flushed) {
                encoder.finish();
                for (var packet = encoder.poll(); packet != null; packet = encoder.poll()) {
                    finishing.packets.add(muxed(packet));
                }
                finishing.flushed = true;
            }
            while (!finishing.packets.isEmpty()) {
                WriterSupport.writePacket(muxer, finishing.packets.getFirst());
                finishing.packets.removeFirst();
                finishing.commit();
            }
            if (!finishing.configured) {
                configure();
                finishing.configured = true;
            }
            // an interrupted finish of the muxer may keep a part of the file in a sink that cannot seek
            finishing.commit();
            WriterSupport.finish(muxer);
        } catch (InterruptedException exception) {
            if (finishing.saved != null) {
                // the muxer took nothing of the flush: the call is taken back
                finishing.saved.restore();
                finishing.saved.release();
                finishing = null;
            }
            throw exception;
        }
        finishing = null;
        finished = true;
    }

    /**
     * Replaces the declared codec configuration with the one the drained encoder reports, if it differs.
     */
    private void configure() throws IOException, MediaException.CapacityExceeded, InterruptedException {
        var config = encoder.codecConfig();
        if (config.isPresent() && !Arrays.equals(config.get(), track.codecConfig().orElse(null))) {
            WriterSupport.updateCodecConfig(muxer, TRACK_ID, config.get());
        }
    }

    @Override
    public void close() {
        try {
            if (encoder != null) {
                encoder.close();
            }
        } finally {
            muxer.close();
        }
    }

    /**
     * A finish that cannot be taken back, kept across its interrupted calls.
     */
    private static final class Finishing {
        /**
         * The packets of the flush that the muxer has not taken, in order.
         */
        private final ArrayDeque<Packet> packets = new ArrayDeque<>();

        /**
         * The state of the encoder before the flush, while the muxer took nothing of it, or {@code null}.
         */
        private EncoderCheckpoints.Checkpoint saved;

        /**
         * Whether the encoder is drained.
         */
        private boolean flushed;

        /**
         * Whether the muxer took the configuration of the drained encoder.
         */
        private boolean configured;

        /**
         * Starts a finish.
         *
         * @param saved the state of the encoder before the flush, or {@code null} if it has none
         */
        private Finishing(EncoderCheckpoints.Checkpoint saved) {
            this.saved = saved;
        }

        /**
         * Lets go of the encoder's state once the muxer may have taken a part of the flush.
         */
        private void commit() {
            if (saved != null) {
                saved.release();
                saved = null;
            }
        }
    }
}

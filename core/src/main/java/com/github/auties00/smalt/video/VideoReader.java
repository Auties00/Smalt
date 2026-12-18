package com.github.auties00.smalt.video;

import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.container.internal.ConfigChanges;
import com.github.auties00.smalt.container.internal.DiscardedFrames;
import com.github.auties00.smalt.container.internal.SeekTimes;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.codec.DecodeOrderTimestamps;
import com.github.auties00.smalt.internal.io.ReaderCalls;
import com.github.auties00.smalt.internal.io.ReaderState;
import com.github.auties00.smalt.internal.plane.PictureCopy;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.VideoTrack;

import java.io.IOException;
import java.util.Objects;

/**
 * Decodes the first video track of any supported media file, frame by frame in presentation
 * order.
 *
 * <p>The reader recognizes the container from the content and decodes the track; frames are
 * pulled with {@link #read()}, which returns {@code null} at the end. Frames the container places
 * before the start of the presentation (a negative presentation timestamp, as an MP4 edit list
 * produces for the frames preceding its first key frame) are decoded, because later frames
 * reference them, but not returned, and so are the frames of packets flagged
 * {@link com.github.auties00.smalt.track.PacketFlag#DISCARD}. A packet whose side data carries a
 * {@link com.github.auties00.smalt.track.PacketSideData#newCodecConfig() new codec configuration}
 * that differs from the one in use drains the decoder and continues with a decoder created from
 * the new configuration, so frames may change size. A packet the decoder rejects as corrupt is
 * skipped, as players do; a run of {@value #MAX_CONSECUTIVE_FAILURES} corrupt packets in a row
 * fails the read. A track that {@linkplain VideoTrack#hasAlpha() carries alpha} as a second coded
 * stream decodes to pictures with an alpha plane, as {@link VideoDecoders} describes. The
 * track's {@link VideoTrack#orientation()} is reported but not applied: frames are returned as
 * coded. {@link #seek(long)} follows the contract shared by every Smalt reader: the next
 * {@link #read()} returns the frame displayed at the requested time.
 *
 * <p>A call that ends with {@link InterruptedException} had no effect: the same call made again returns what it would
 * have returned without the interrupt, and any other call works as if the interrupted one had never been made. A call
 * that ends with {@link IOException} or {@link MediaException} is not taken back: the next {@link #read()} goes on
 * after the packet that failed, where the decoder can.
 *
 * <p>A reader is not thread-safe, and the picture of a returned frame is valid only until the
 * next call to {@link #read()}, {@link #seek(long)} or {@link #close()}. The caller must not modify it:
 * it belongs to the codec decoder, which may predict later pictures from it.
 */
public final class VideoReader implements AutoCloseable {
    /**
     * The number of consecutive corrupt packets after which reading fails.
     */
    private static final int MAX_CONSECUTIVE_FAILURES = 16;

    /**
     * Runs the calls. They have no state to put back: every wait comes before what it changes, so that a call made
     * again goes on with the wait an interrupt ended, and a seek waits for the demuxer alone before it changes
     * anything.
     */
    private final ReaderCalls<ReaderState.None> calls = new ReaderCalls<>(ReaderState.None::new);

    /**
     * The demuxer reading the container.
     */
    private final Demuxer demuxer;

    /**
     * The track being decoded.
     */
    private final VideoTrack track;

    /**
     * The options the decoder was created with.
     */
    private final VideoDecoderOptions options;

    /**
     * The decoder of {@link #track}, replaced by every seek and every codec configuration change.
     */
    private VideoDecoder decoder;

    /**
     * The codec configuration of {@link #decoder}, or {@code null} when it has none.
     */
    private byte[] config;

    /**
     * The timestamps of the discarded packets whose frames have not been dropped yet.
     */
    private final DiscardedFrames discarded = new DiscardedFrames();

    /**
     * The presentation timestamps restored for decoding-order stamped packets, or {@code null} when
     * the codec does not reorder frames.
     */
    private final DecodeOrderTimestamps reordered;

    /**
     * The packet whose frames are being polled, or {@code null}.
     */
    private Packet decoding;

    /**
     * The packet that changes the codec configuration, waiting for {@link #decoder} to drain, or {@code null}.
     */
    private Packet switching;

    /**
     * Whether {@link #decoder} was finished, at the end of the input or for {@link #switching}.
     */
    private boolean finishing;

    /**
     * Whether the decoder was told of the end of the packets {@link #finishing} stands for.
     */
    private boolean finished;

    /**
     * The packet taken from the demuxer that the decoder has not taken yet, or {@code null}.
     */
    private Packet submitting;

    /**
     * The frame polled after {@link #candidate}, returned by the next read, or {@code null}.
     */
    private VideoFrame following;

    /**
     * The presentation timestamp before which frames are dropped after a seek, in track time base
     * units, or {@link Long#MIN_VALUE} when none is pending.
     */
    private long dropBefore;

    /**
     * A copy of the last frame without a duration that starts at or before the seek target, held until
     * the next frame shows whether it is the one displayed at the target, or {@code null}.
     */
    private VideoFrame candidate;

    /**
     * The number of consecutive packets the decoder rejected.
     */
    private int failures;

    /**
     * The presentation timestamp of the last frame decoded, or {@link Long#MIN_VALUE}.
     */
    private long previousPts = Long.MIN_VALUE;

    /**
     * The interval between the last two frames decoded, in track time base units, or 0 before two.
     */
    private long observedInterval;

    /**
     * Whether the input ended and the decoder is drained.
     */
    private boolean ended;

    /**
     * Constructs a reader over an open demuxer.
     *
     * @param demuxer the demuxer, owned by the reader
     * @param track the track to decode
     * @param decoder the decoder of {@code track}, owned by the reader
     * @param options the options the decoder was created with
     */
    private VideoReader(Demuxer demuxer, VideoTrack track, VideoDecoder decoder, VideoDecoderOptions options) {
        this.demuxer = demuxer;
        this.track = track;
        this.decoder = decoder;
        this.options = options;
        this.dropBefore = Long.MIN_VALUE;
        this.config = track.codecConfig().orElse(null);
        this.reordered = DecodeOrderTimestamps.of(track.codec());
    }

    /**
     * Opens the first video track of a media file under the default limits.
     *
     * @param source the input; read by the reader and not closed by it
     * @return the reader, which the caller closes
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the container or the codec configuration is corrupt
     * @throws MediaException.Unsupported if the container is not recognized, has no video track (reported as
     * {@code "no video"}), or its codec is not decodable
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static VideoReader open(MediaSource source) throws IOException, MediaException, InterruptedException {
        return open(source, VideoDecoderOptions.defaults());
    }

    /**
     * Opens the first video track of a media file with decoder options.
     *
     * <p>The demuxer enforces {@link VideoDecoderOptions#limits()} too, so a single set of options
     * bounds the whole read.
     *
     * @param source the input; read by the reader and not closed by it
     * @param options the limits the demuxer and decoder enforce and the decoder's settings
     * @return the reader, which the caller closes
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the container or the codec configuration is corrupt
     * @throws MediaException.Unsupported if the container is not recognized, has no video track (reported as
     * {@code "no video"}), or its codec is not decodable
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static VideoReader open(MediaSource source, VideoDecoderOptions options) throws IOException, MediaException,
            InterruptedException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(options, "options");
        var demuxer = Containers.openDemuxer(source, DemuxerOptions.builder().limits(options.limits()).build());
        VideoReader reader = null;
        try {
            var track = demuxer.tracks().stream()
                    .filter(VideoTrack.class::isInstance)
                    .map(VideoTrack.class::cast)
                    .findFirst()
                    .orElseThrow(() -> new MediaException.Unsupported.Feature("no video",
                            "the input has no video track"));
            reader = new VideoReader(demuxer, track, VideoDecoders.create(track, options), options);
        } finally {
            if (reader == null) {
                demuxer.close();
            }
        }
        return reader;
    }

    /**
     * Returns the recognized container format.
     *
     * @return the format
     */
    public ContainerFormat format() {
        return demuxer.format();
    }

    /**
     * {@return the short name of the container the input was recognized as, which identifies a container that
     * {@link ContainerFormat} does not name; see {@link com.github.auties00.smalt.container.Demuxer#formatName()}}
     */
    public String formatName() {
        return demuxer.formatName();
    }

    /**
     * Returns the track being decoded.
     *
     * @return the track
     */
    public VideoTrack track() {
        return track;
    }

    /**
     * {@return the duration of the video in microseconds as the file declares it: the track's
     * duration, else the container's, or {@code -1} when it declares neither}
     *
     * <p>Nothing is read to find it.
     * @throws IOException if reading the source fails
     * @throws MediaException if the demuxer reads the input to find the duration and it is damaged, unsupported or
     * above the limits
     * @throws InterruptedException if the thread is interrupted
     */
    public long durationMicros() throws IOException, MediaException, InterruptedException {
        return calls.call(this::readDuration);
    }

    private long readDuration() throws IOException, MediaException, InterruptedException {
        if (track.duration() > 0) {
            return track.timeBase().toMicros(track.duration());
        }
        var container = demuxer.durationMicros();
        return container > 0 ? container : -1;
    }

    /**
     * Returns the next frame in presentation order.
     *
     * @return the frame, with timestamps in the track's time base and a picture valid until the next call, or
     * {@code null} at the end of the track
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if {@value #MAX_CONSECUTIVE_FAILURES} consecutive packets are corrupt
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public VideoFrame read() throws IOException, MediaException, InterruptedException {
        return calls.call(this::nextFrame);
    }

    private VideoFrame nextFrame() throws IOException, MediaException, InterruptedException {
        if (following != null) {
            var frame = following;
            following = null;
            return frame;
        }
        while (!ended) {
            if (submitting != null) {
                decode();
                continue;
            }
            if (finishing && !finished) {
                finish();
            }
            var frame = poll();
            if (frame != null) {
                var shown = select(frame);
                if (shown != null) {
                    return shown;
                }
            } else if (!finishing) {
                advance();
            } else if (switching != null) {
                replaceDecoder();
            } else {
                ended = true;
                return lastCandidate();
            }
        }
        return null;
    }

    /**
     * Returns whether {@link #seek(long)} is supported, which depends on the container.
     *
     * @return {@code true} when the reader can seek
     */
    public boolean isSeekable() {
        return demuxer.isSeekable();
    }

    /**
     * Positions the reader so that the next {@link #read()} returns the frame displayed at a time.
     *
     * <p>The demuxer seeks to the key frame at or before {@code micros}, the codec decoder is
     * recreated, and the frames that end before {@code micros} are decoded but not returned. A
     * frame whose decoder reports no duration ends where the next frame starts, so the last such
     * frame starting at or before {@code micros} is returned. A time before zero seeks to the
     * start, and a time at or past the end makes the next {@link #read()} return {@code null}.
     *
     * @param micros the presentation time in microseconds
     * @throws UnsupportedOperationException if the container cannot seek ({@link #isSeekable()} is {@code false})
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the index needed to seek is corrupt or the track's configuration is
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public void seek(long micros) throws IOException, MediaException, InterruptedException {
        calls.run(() -> seekTo(micros));
    }

    private void seekTo(long micros) throws IOException, MediaException, InterruptedException {
        demuxer.seek(micros);
        var replacement = VideoDecoders.create(track, options);
        decoder.close();
        decoder = replacement;
        config = track.codecConfig().orElse(null);
        discarded.clear();
        if (reordered != null) {
            reordered.clear();
        }
        decoding = null;
        switching = null;
        finishing = false;
        finished = false;
        submitting = null;
        following = null;
        candidate = null;
        failures = 0;
        ended = false;
        previousPts = Long.MIN_VALUE;
        dropBefore = SeekTimes.floor(Math.max(0, micros), track.timeBase());
    }

    /**
     * Polls the decoder, skipping the rest of a corrupt packet.
     *
     * @return the next frame that is due, or {@code null} when none is
     * @throws MediaException.Malformed if too many consecutive packets are corrupt, or the frames left at the end of
     * a stream are
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    private VideoFrame poll() throws MediaException, InterruptedException {
        try {
            var frame = decoder.poll();
            if (frame == null && decoding != null) {
                decoding = null;
                failures = 0;
            }
            return frame;
        } catch (MediaException.Malformed exception) {
            if (decoding == null) {
                throw exception;
            }
            reject(exception);
            return null;
        }
    }

    /**
     * Reads the next packet and passes it to the decoder when it is one of the track, or finishes the decoder when the
     * input ended or the packet changes the codec configuration.
     */
    private void advance() throws IOException, MediaException, InterruptedException {
        var packet = demuxer.read();
        if (packet == null) {
            finishing = true;
            return;
        }
        if (packet.trackId() != track.id()) {
            return;
        }
        if (ConfigChanges.changed(packet, config) != null) {
            switching = packet;
            finishing = true;
            return;
        }
        submit(packet);
    }

    /**
     * Continues with a decoder of the configuration {@link #switching} carries, starting with that packet; when none
     * can be created, the drained decoder leaves nothing more to read.
     */
    private void replaceDecoder() throws MediaException, InterruptedException {
        var packet = switching;
        switching = null;
        var newConfig = ConfigChanges.changed(packet, config);
        var replacement = VideoDecoders.create(track.toBuilder().codecConfig(newConfig).build(), options);
        decoder.close();
        decoder = replacement;
        config = newConfig;
        finishing = false;
        finished = false;
        submit(packet);
    }

    /**
     * Passes a packet to the decoder.
     *
     * @param packet the next packet of the track
     */
    private void submit(Packet packet) {
        discarded.note(packet);
        if (reordered != null) {
            reordered.note(packet);
        }
        submitting = packet;
    }

    /**
     * Passes the packet that is due to the decoder; an interrupt leaves it due.
     *
     * @throws MediaException.Malformed if too many consecutive packets are corrupt
     * @throws MediaException if the packet cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    private void decode() throws MediaException, InterruptedException {
        var failing = true;
        try {
            decoder.decode(submitting);
            failing = false;
        } catch (InterruptedException exception) {
            failing = false;
            throw exception;
        } catch (MediaException.Malformed exception) {
            failing = false;
            decoding = submitting;
            submitting = null;
            reject(exception);
            return;
        } finally {
            if (failing) {
                decoding = submitting;
                submitting = null;
            }
        }
        decoding = submitting;
        submitting = null;
    }

    /**
     * Tells the decoder that no packet follows; an interrupt leaves that due.
     *
     * @throws MediaException if the decoder fails
     * @throws InterruptedException if the thread is interrupted
     */
    private void finish() throws MediaException, InterruptedException {
        var failing = true;
        try {
            decoder.finish();
            failing = false;
        } catch (InterruptedException exception) {
            failing = false;
            throw exception;
        } finally {
            if (failing) {
                finished = true;
            }
        }
        finished = true;
    }

    /**
     * Skips {@link #decoding}, which the decoder rejected as corrupt.
     *
     * @param exception the decoder's failure
     * @throws MediaException.Malformed if too many consecutive packets were corrupt
     */
    private void reject(MediaException.Malformed exception) throws MediaException.Malformed {
        if (reordered != null) {
            reordered.discard(decoding.pts());
        }
        decoding = null;
        if (++failures >= MAX_CONSECUTIVE_FAILURES) {
            throw new MediaException.Malformed(failures + " consecutive corrupt video packets", exception);
        }
    }

    /**
     * Drops a decoded frame that precedes the presentation or the seek target, and returns the frame to show.
     *
     * @param frame the decoded frame
     * @return {@code frame} with its presentation timestamp, the {@link #candidate} before it, which makes
     * {@code frame} the {@link #following} one, or {@code null} when neither is shown yet
     */
    private VideoFrame select(VideoFrame frame) {
        var pts = reordered != null ? reordered.presentation(frame.pts()) : frame.pts();
        var shown = pts == frame.pts() ? frame : new VideoFrame(frame.picture(), pts, frame.duration(),
                frame.keyframe(), frame.sideData(), frame.damaged());
        if (pts == Packet.NO_TIMESTAMP) {
            return shown;
        }
        if (previousPts != Long.MIN_VALUE && pts > previousPts) {
            observedInterval = pts - previousPts;
        }
        previousPts = pts;
        if (discarded.drop(pts) || pts < 0) {
            return null;
        }
        if (dropBefore == Long.MIN_VALUE) {
            return shown;
        }
        if (frame.duration() > 0 && pts + frame.duration() <= dropBefore) {
            return null;
        }
        if (frame.duration() <= 0 && pts <= dropBefore) {
            // the next poll recycles the frame, which may be the one displayed at the target
            var held = PictureCopy.copy(frame.picture(), candidate != null ? candidate.picture() : null);
            candidate = new VideoFrame(held, pts, frame.duration(), frame.keyframe(), frame.sideData(),
                    frame.damaged());
            return null;
        }
        var previous = candidate;
        candidate = null;
        var target = dropBefore;
        dropBefore = Long.MIN_VALUE;
        if (previous != null && pts > target) {
            following = shown;
            return previous;
        }
        return shown;
    }

    /**
     * {@return the candidate left at the end of the input when it lasts past the seek target, or {@code null}}
     */
    private VideoFrame lastCandidate() {
        var last = candidate;
        candidate = null;
        var target = dropBefore;
        dropBefore = Long.MIN_VALUE;
        return last != null && target != Long.MIN_VALUE && last.pts() + frameInterval() > target ? last : null;
    }

    /**
     * Returns the nominal interval between frames, which a frame without a duration is taken to
     * last when it is the last frame of the track: that of the track's frame rate, else the interval
     * between the last two frames decoded.
     *
     * @return the interval in track time base units, at least one
     */
    private long frameInterval() {
        var rate = track.frameRate();
        if (rate.isEmpty() || rate.get().numerator() <= 0) {
            return Math.max(1, observedInterval);
        }
        try {
            return Math.max(1, new Rational(rate.get().denominator(), rate.get().numerator()).rescale(1, track.timeBase()));
        } catch (ArithmeticException exception) {
            return 1;
        }
    }

    /**
     * Closes the decoder and the demuxer; the source is not closed.
     */
    @Override
    public void close() {
        try {
            decoder.close();
        } finally {
            demuxer.close();
        }
    }
}

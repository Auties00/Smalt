package com.github.auties00.smalt.container.packaging;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackKind;
import com.github.auties00.smalt.track.VideoTrack;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Locale;

/**
 * Decides where the segments of a stream that HLS playlists list end, so that none lasts longer than the target
 * duration of the presentation (RFC 8216 clause 4.3.3.1: a segment's duration rounded to whole seconds is at most
 * the target), and passes the packets on to the stream's muxer with the cuts.
 *
 * <p>A stream with video is cut only before a key frame of its video track. A segment ends at the first key frame
 * at or after the segment duration when that key frame comes before the limit, the target duration plus half a
 * second; otherwise at the last key frame before the limit. A key frame that comes before the segment duration is
 * therefore a candidate: the packets from it on are held back until the next key frame shows that the segment can
 * run on (it comes before the limit) or the video reaches the limit without one, which cuts at the candidate. The
 * cuts depend only on the times of the key frames and of the end, so renditions whose key frames fall at the same
 * times are cut at the same times. When no key frame comes before the limit, the segment cannot fit: a strict
 * cutter (an event or live presentation, or a declared target) fails, a lenient one lets it run on to the next key
 * frame; a strict one also fails when the stream ends past the limit. A predictive cutter, for the trick-play
 * stream of a low-latency video stream, holds nothing back and decides at each key frame as the low-latency stream
 * does: it cuts there once the segment lasts the segment duration, or when the longest interval between key frames
 * so far would take the segment to the limit. A stream without video (audio alone) is cut before any frame: at the
 * first frame at or after the segment duration, or before a frame that would take the segment to the limit.
 *
 * <p>Times are presentation times, rounded to milliseconds so that tracks of different time bases decide alike.
 * Instances are not thread-safe.
 */
final class SegmentCutter {
    /**
     * The time of none.
     */
    private static final long NONE = Long.MIN_VALUE;

    /**
     * Receives the packets of the stream, in order, with the cuts.
     */
    @FunctionalInterface
    interface Sink {
        /**
         * Receives one packet.
         *
         * @param track the track of the packet
         * @param packet the packet to write
         * @param cut whether a new segment starts with the packet
         * @throws IOException if writing a file of the package fails
         * @throws MediaException.Malformed if the muxer reads the packet's data and that data is corrupt
         * @throws MediaException.Unsupported if the muxer cannot store the packet, or a playlist cannot describe a
         * completed segment
         * @throws MediaException.LimitExceeded if the packet is above the default limits
         * @throws MediaException.CapacityExceeded if the packet makes a file exceed what its container can represent
         * @throws InterruptedException if the thread is interrupted while it waits for the output
         */
        void write(Track track, Packet packet, boolean cut) throws IOException, MediaException.Malformed,
                MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
                InterruptedException;
    }

    /**
     * A packet held back after a candidate key frame.
     *
     * @param track its track
     * @param packet the packet held
     */
    private record Held(Track track, Packet packet) {
    }

    /**
     * The stream name, for the messages.
     */
    private final String name;

    /**
     * Whether the stream has video, whose key frames alone may start a segment.
     */
    private final boolean video;

    /**
     * The segment duration, in milliseconds.
     */
    private final long segmentMillis;

    /**
     * The target duration, in seconds.
     */
    private final long targetSeconds;

    /**
     * The limit no segment reaches: the target duration plus half a second, in milliseconds.
     */
    private final long limitMillis;

    /**
     * Whether a segment that cannot fit the target fails rather than runs on.
     */
    private final boolean strict;

    /**
     * Whether the cutter decides at each key frame without waiting for the next, as a low-latency stream does
     * (see {@link #SegmentCutter(String, boolean, long, long, boolean, boolean, Sink)}).
     */
    private final boolean predictive;

    /**
     * Receives the packets.
     */
    private final Sink sink;

    /**
     * The packets held back from the candidate key frame on, the candidate first.
     */
    private final ArrayDeque<Held> held = new ArrayDeque<>();

    /**
     * The start of the segment being written, or {@link #NONE} before the first packet.
     */
    private long start = NONE;

    /**
     * The time of the candidate key frame, or {@link #NONE}.
     */
    private long candidate = NONE;

    /**
     * The end of the latest video frame or audio frame, or {@link #NONE}.
     */
    private long end = NONE;

    /**
     * The time of the last audio frame of a stream without video, or {@link #NONE}.
     */
    private long lastTime = NONE;

    /**
     * The step between the last two audio frames of a stream without video, in milliseconds.
     */
    private long lastStep;

    /**
     * The time of the last key frame of the video, or {@link #NONE}.
     */
    private long lastKey = NONE;

    /**
     * The longest interval between two key frames of the video so far, in milliseconds.
     */
    private long longestKey;

    /**
     * Constructs a cutter.
     *
     * @param name the stream name, for the messages
     * @param video whether the stream has video
     * @param segmentMicros the segment duration, in microseconds
     * @param targetSeconds the target duration, in seconds
     * @param strict whether a segment that cannot fit the target fails
     * @param predictive whether to decide at each key frame without holding packets back: cut there once the segment
     * lasts the segment duration, or when the longest interval between key frames so far would take the segment to
     * the limit, as {@link Presentation} cuts a low-latency stream, whose trick-play stream must be cut alike
     * @param sink the receiver of the packets
     */
    SegmentCutter(String name, boolean video, long segmentMicros, long targetSeconds, boolean strict,
                  boolean predictive, Sink sink) {
        this.name = name;
        this.video = video;
        this.segmentMillis = Math.ceilDiv(segmentMicros, 1000);
        this.targetSeconds = targetSeconds;
        this.limitMillis = targetSeconds * 1000 + 500;
        this.strict = strict;
        this.predictive = predictive;
        this.sink = sink;
    }

    /**
     * {@return the end of the latest frame, in milliseconds, or {@link Long#MIN_VALUE} before the first}
     */
    long end() {
        return end;
    }

    /**
     * Receives a packet of the stream.
     *
     * @param track the track of the packet
     * @param packet the packet received
     * @param boundary whether a period boundary starts a new segment with the packet, a key frame of video or any
     * packet of audio
     * @throws MediaException.Unsupported.Feature if a strict cutter finds no key frame before the limit
     * @throws IOException if writing a file of the package fails
     * @throws MediaException.Malformed if the muxer reads the packet's data and that data is corrupt
     * @throws MediaException.Unsupported if the muxer cannot store the packet
     * @throws MediaException.LimitExceeded if the packet is above the default limits
     * @throws MediaException.CapacityExceeded if the packet makes a file exceed what its container can represent
     * @throws InterruptedException if the thread is interrupted while it waits for the output
     */
    void offer(Track track, Packet packet, boolean boundary) throws IOException, MediaException.Malformed,
            MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
            InterruptedException {
        var time = millis(track, packet.pts() != Packet.NO_TIMESTAMP ? packet.pts() : packet.dts());
        var decides = video ? track instanceof VideoTrack : track.kind() != TrackKind.DATA;
        if (!decides || time == NONE) {
            if (boundary) {
                resolve(time);
                sink.write(track, packet, true);
            } else if (candidate != NONE) {
                held.addLast(new Held(track, packet));
            } else {
                sink.write(track, packet, false);
            }
            return;
        }
        var duration = packet.duration() > 0 ? millis(track, packet.duration()) : 0;
        if (start != NONE && time < start && (!video || packet.keyframe())) {
            // the timestamps went back: the segment this packet starts ends where its own packets do
            end = NONE;
        }
        var stamp = packet.pts() != Packet.NO_TIMESTAMP ? packet.pts() : packet.dts();
        end = Math.max(end, Math.floorDiv(track.timeBase().toMicros(stamp)
                + (packet.duration() > 0 ? track.timeBase().toMicros(packet.duration()) : 0) + 500, 1000));
        if (boundary) {
            resolve(time);
            if (start != NONE && time - start >= limitMillis) {
                overrun(time);
            }
            if (video && packet.keyframe()) {
                keyInterval(time);
            } else if (!video) {
                step(time);
            }
            start = time;
            sink.write(track, packet, true);
            return;
        }
        if (!video) {
            audio(track, packet, time, duration);
        } else if (packet.keyframe()) {
            keyFrame(track, packet, time);
        } else {
            frame(track, packet, time);
        }
    }

    /**
     * Ends the stream: cuts at the candidate key frame when the stream ends past the limit, and writes the packets
     * held back.
     *
     * @param endMillis the end of the stream when the packets of this one do not tell it (the key frames of a
     * trick-play stream end where its main stream does), in milliseconds, or {@link Long#MIN_VALUE}
     * @throws MediaException.Unsupported.Feature if a strict cutter's last segment cannot fit the target
     * @throws IOException if writing a file of the package fails
     * @throws MediaException.Malformed if the muxer reads a packet's data and that data is corrupt
     * @throws MediaException.Unsupported if the muxer cannot store a packet
     * @throws MediaException.LimitExceeded if a packet is above the default limits
     * @throws MediaException.CapacityExceeded if a packet makes a file exceed what its container can represent
     * @throws InterruptedException if the thread is interrupted while it waits for the output
     */
    void finish(long endMillis) throws IOException, MediaException.Malformed, MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        var last = Math.max(end, endMillis);
        resolve(last);
        if (start != NONE && last - start >= limitMillis) {
            // the last segment ends with the stream, past the limit
            overrun(last);
        }
    }

    /**
     * Records the state of the cutter, for a finish that is taken back.
     *
     * @return puts the cutter back to this time
     */
    Runnable checkpoint() {
        var held = List.copyOf(this.held);
        var start = this.start;
        var candidate = this.candidate;
        var end = this.end;
        var lastTime = this.lastTime;
        var lastStep = this.lastStep;
        var lastKey = this.lastKey;
        var longestKey = this.longestKey;
        return () -> {
            this.held.clear();
            this.held.addAll(held);
            this.start = start;
            this.candidate = candidate;
            this.end = end;
            this.lastTime = lastTime;
            this.lastStep = lastStep;
            this.lastKey = lastKey;
            this.longestKey = longestKey;
        };
    }

    /**
     * Receives a key frame of the video.
     *
     * @param track the video track
     * @param packet the key frame
     * @param time its time, in milliseconds
     */
    private void keyFrame(Track track, Packet packet, long time) throws IOException, MediaException.Malformed,
            MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
            InterruptedException {
        keyInterval(time);
        if (predictive && start != NONE) {
            var length = time - start;
            if (length >= limitMillis) {
                overrun(time);
            }
            var cut = length < 0 || length >= segmentMillis || length + longestKey >= limitMillis;
            if (cut) {
                start = time;
            }
            sink.write(track, packet, cut);
            return;
        }
        if (start == NONE) {
            start = time;
            sink.write(track, packet, false);
            return;
        }
        if (time < start) {
            // the timestamps went back: the key frame starts a segment of its own
            release();
            start = time;
            sink.write(track, packet, true);
            return;
        }
        resolve(time);
        var length = time - start;
        if (length >= limitMillis) {
            overrun(time);
        }
        if (length >= segmentMillis || length >= limitMillis) {
            start = time;
            sink.write(track, packet, true);
            return;
        }
        candidate = time;
        held.addLast(new Held(track, packet));
    }

    /**
     * Receives a video frame other than a key frame.
     *
     * @param track the video track
     * @param packet the frame
     * @param time its time, in milliseconds
     */
    private void frame(Track track, Packet packet, long time) throws IOException, MediaException.Malformed,
            MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
            InterruptedException {
        if (start == NONE) {
            // frames before the first key frame open a segment that does not start with one
            start = time;
            sink.write(track, packet, false);
            return;
        }
        if (candidate != NONE) {
            held.addLast(new Held(track, packet));
            if (time - start >= limitMillis) {
                commit();
            }
            return;
        }
        if (time - start >= limitMillis) {
            overrun(time);
        }
        sink.write(track, packet, false);
    }

    /**
     * Receives a frame of a stream without video, cutting before it once the segment lasts the segment duration or
     * when the frame would take the segment to the limit.
     *
     * @param track the audio track
     * @param packet the frame
     * @param time its time, in milliseconds
     * @param duration its duration, in milliseconds, or 0 when unknown
     */
    private void audio(Track track, Packet packet, long time, long duration) throws IOException,
            MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded, InterruptedException {
        step(time);
        var step = duration > 0 ? duration : lastStep;
        var cut = start != NONE && (time < start || time - start >= segmentMillis
                || time - start + step >= limitMillis);
        if (start == NONE || cut) {
            start = time;
        }
        sink.write(track, packet, cut);
    }

    /**
     * Records a key frame of the video, for the longest interval between key frames.
     *
     * @param time its time, in milliseconds
     */
    private void keyInterval(long time) {
        if (lastKey != NONE && time > lastKey) {
            longestKey = Math.max(longestKey, time - lastKey);
        }
        lastKey = time;
    }

    /**
     * Records a frame of a stream without video, for the step between frames.
     *
     * @param time its time, in milliseconds
     */
    private void step(long time) {
        if (lastTime != NONE && time > lastTime) {
            lastStep = time - lastTime;
        }
        lastTime = time;
    }

    /**
     * Settles the candidate key frame once the stream reaches a time: cuts at it when the time is at the limit or
     * past it, and otherwise lets the segment run on through the packets held back.
     *
     * @param time the time reached, in milliseconds, or {@link Long#MIN_VALUE} for none known
     */
    private void resolve(long time) throws IOException, MediaException.Malformed, MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        if (candidate == NONE) {
            return;
        }
        if (time != NONE && time - start >= limitMillis) {
            commit();
        } else {
            release();
        }
    }

    /**
     * Cuts at the candidate key frame and writes the packets held back after it, which may meet the limit of the
     * segment it starts.
     */
    private void commit() throws IOException, MediaException.Malformed, MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        var first = held.removeFirst();
        start = candidate;
        candidate = NONE;
        sink.write(first.track(), first.packet(), true);
        // the packets after the candidate are no key frames, so none of them holds the rest back again; a packet
        // that fails ends the stream, as its writer cannot go on
        while (!held.isEmpty()) {
            var element = held.removeFirst();
            offer(element.track(), element.packet(), false);
        }
    }

    /**
     * Drops the candidate key frame and writes the packets held back into the segment being written.
     */
    private void release() throws IOException, MediaException.Malformed, MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        candidate = NONE;
        while (!held.isEmpty()) {
            var element = held.removeFirst();
            sink.write(element.track(), element.packet(), false);
        }
    }

    /**
     * Reacts to a segment that reaches the limit without a key frame to end it before: a strict cutter fails.
     *
     * @param time the time reached, in milliseconds
     * @throws MediaException.Unsupported.Feature if the cutter is strict
     */
    private void overrun(long time) throws MediaException.Unsupported.Feature {
        if (strict) {
            throw exceeded(name, start, time, targetSeconds);
        }
    }

    /**
     * {@return the failure of a segment of HLS playlists that reaches the target duration plus half a second without
     * a key frame to end it}
     *
     * @param name the stream name
     * @param start the start of the segment, in milliseconds
     * @param time the time reached, in milliseconds
     * @param targetSeconds the target duration, in seconds
     */
    static MediaException.Unsupported.Feature exceeded(String name, long start, long time, long targetSeconds) {
        var needed = Math.max(targetSeconds + 1, Math.floorDiv(time - start - 500, 1000) + 1);
        return new MediaException.Unsupported.Feature("hls target duration", String.format(Locale.ROOT,
                "stream %s has no key frame from %.3f s to %.3f s, so its segment would last longer than the target "
                        + "duration of %d s the playlists declare (a segment may run at most half a second past "
                        + "it); key frames must be less than %d.5 s apart, or a target duration of %d s or more "
                        + "declared, more when key frames are further apart",
                name, start / 1000.0, time / 1000.0, targetSeconds, targetSeconds, needed));
    }

    /**
     * {@return a time of a track in milliseconds, rounded, or {@link Long#MIN_VALUE} for none}
     *
     * @param track the track whose time base counts the time
     * @param ticks the time, in the track's time base
     */
    private static long millis(Track track, long ticks) {
        if (ticks == Packet.NO_TIMESTAMP) {
            return NONE;
        }
        return Math.floorDiv(track.timeBase().toMicros(ticks) + 500, 1000);
    }
}

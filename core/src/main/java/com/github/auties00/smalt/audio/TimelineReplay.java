package com.github.auties00.smalt.audio;

import com.github.auties00.smalt.container.internal.ConfigChanges;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.PacketFlag;
import com.github.auties00.smalt.track.Rational;

import java.util.Arrays;

/**
 * Replays, without decoding, what a decode from the start of an audio track decides for each packet: the samples it
 * presents after its own trimming, the silence filling the gap before it and how far the output reaches, counting each
 * packet's samples from its header with a {@link PacketSamples}. It starts in the state of a {@link SeekPoints.Point}
 * and is fed the track's packets from the point's packet on, and it records the points it passes.
 *
 * <p>The arithmetic is that of {@link AudioStreamDecoder} on the same {@link PacketTimeline}, so the two agree on every
 * packet whose count the counter tells. The replay stops where it cannot know what the decoder does: a count the header
 * does not tell, a change of the codec configuration, the run of corrupt packets after which the decoder fails, and a
 * gap whose silence the decoder refuses.
 *
 * <p>Instances are not thread-safe.
 */
final class TimelineReplay {
    /**
     * The number of consecutive corrupt packets after which the decoder fails.
     */
    private static final int MAX_CONSECUTIVE_FAILURES = 16;

    private final AudioTrack track;

    private final Rational codecBase;

    private final int rate;

    private final PacketSamples counter;

    private final SeekPoints points;

    private final byte[] config;

    /**
     * The longest gap the replay fills; the decoder may refuse a longer one.
     */
    private final long maxFill;

    private final PacketTimeline timeline;

    private long position;

    private int failures;

    private long maxStamp;

    /**
     * The state before the last packet a restart can find, as in {@link SeekPoints#offer}: its packet, timestamp,
     * position, gap decisions and counter state.
     */
    private Packet candidate;

    private long candidateStamp;

    private long candidatePosition;

    private final PacketTimeline candidateTimeline;

    private long candidateCounter;

    /**
     * Constructs a replay in the state before a point's packet.
     *
     * @param track the audio track whose packets are replayed
     * @param point the recorded state the replay starts in
     * @param counter the counter of the track, in any state
     * @param points the record the replay adds points to
     * @param maxFill the longest gap the decoder fills, in samples at the codec rate
     */
    TimelineReplay(AudioTrack track, SeekPoints.Point point, PacketSamples counter, SeekPoints points, long maxFill) {
        this.track = track;
        this.rate = point.rate();
        this.codecBase = Rational.timeBaseOf(rate);
        this.counter = counter;
        this.points = points;
        this.config = track.codecConfig().orElse(null);
        this.maxFill = maxFill;
        this.timeline = point.timeline().copy();
        this.candidateTimeline = point.timeline().copy();
        this.position = point.position();
        this.maxStamp = point.timestamp() - 1;
        counter.restore(point.counter());
    }

    /**
     * Replays one packet of the track.
     *
     * @param packet the next packet of the track
     * @return {@code true} when the replay goes on, {@code false} when it cannot know what the decoder does with the
     * packet, which it then did not take
     */
    boolean advance(Packet packet) {
        var sideData = packet.sideData();
        try {
            ConfigChanges.rejectSwitch(packet);
        } catch (MediaException.Unsupported.Feature exception) {
            // the decoder fails on the packet
            return false;
        }
        var newConfig = sideData.newCodecConfig().orElse(null);
        if (newConfig != null && !Arrays.equals(newConfig, config)) {
            return false;
        }
        var stamp = packet.pts() != Packet.NO_TIMESTAMP ? packet.pts() : packet.dts();
        var state = counter.state();
        var count = counter.count(packet);
        if (count == PacketSamples.UNKNOWN) {
            counter.restore(state);
            return false;
        }
        if (stamp != Packet.NO_TIMESTAMP) {
            if (stamp > maxStamp && packet.keyframe() && failures == 0) {
                candidate = packet;
                candidateStamp = stamp;
                candidatePosition = position;
                candidateTimeline.copyFrom(timeline);
                candidateCounter = state;
                points.offer(packet, stamp, position, timeline, state, rate, true);
            }
            maxStamp = Math.max(maxStamp, stamp);
        }
        if (count == PacketSamples.REJECTED) {
            if (++failures >= MAX_CONSECUTIVE_FAILURES) {
                return false;
            }
            return true;
        }
        failures = 0;
        if (count == 0) {
            return true;
        }
        var discarded = packet.flags().contains(PacketFlag.DISCARD);
        var skip = sideData.discardStart() > 0 ? track.timeBase().rescale(sideData.discardStart(), codecBase) : 0;
        if (!discarded) {
            var declared = packet.duration() > 0 ? track.timeBase().rescale(packet.duration(), codecBase) : -1;
            var index = stamp == Packet.NO_TIMESTAMP ? PacketTimeline.UNKNOWN
                    : track.timeBase().rescale(stamp, codecBase);
            var fill = timeline.place(index, skip, declared);
            if (fill > maxFill) {
                // the decoder may refuse the silence; the replay ends here, its state no longer of use
                return false;
            }
            position += fill;
            var limit = sideData.discardEnd() > 0 && packet.duration() >= 0
                    ? track.timeBase().rescale(packet.duration(), codecBase) : Long.MAX_VALUE;
            var presented = Math.max(0, Math.min(count, limit) - skip);
            if (presented > 0) {
                timeline.presented(presented);
                position += presented;
            }
        }
        return true;
    }

    /**
     * {@return the output position after the packets replayed}
     */
    long position() {
        return position;
    }

    /**
     * {@return the output position before the last packet a restart can find, or -1 before the first}
     */
    long candidatePosition() {
        return candidate == null ? -1 : candidatePosition;
    }

    /**
     * {@return the state before the last packet a restart can find, as a point, or {@code null} before the first}
     */
    SeekPoints.Point candidate() {
        return candidate == null ? null : new SeekPoints.Point(candidateStamp, candidate.data().length,
                SeekPoints.checksum(candidate), candidatePosition, candidateTimeline.copy(), candidateCounter, rate,
                true);
    }

    /**
     * {@return the packet of {@link #candidate()}, or {@code null}}
     */
    Packet candidatePacket() {
        return candidate;
    }
}

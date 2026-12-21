package com.github.auties00.smalt.audio;

import com.github.auties00.smalt.track.Packet;

import java.util.Arrays;
import java.util.Objects;
import java.util.zip.CRC32;

/**
 * Records, for packets of one audio track, the exact state a decode from the start of the track is in just before
 * the packet: where its output stands and how the gaps before the packet were decided, so that a decoder restarted
 * at the packet continues exactly as that decode does.
 *
 * <p>A point is recorded only by a decode that is exact (one that started at the track's first packet, or one that
 * took the state of a point), or by a {@link TimelineReplay} that counts the packets' samples from their headers, and
 * only before a packet that a restart can find again: a key frame with a timestamp above every earlier one of the
 * track, decoded after no failed packet. The points are facts about the file, so they stay valid for every later
 * seek; they only grow, but for those replays recorded once a decode showed the headers wrong.
 *
 * <p>Instances are not thread-safe.
 */
final class SeekPoints {
    /**
     * A recorded point.
     *
     * @param timestamp the packet's timestamp, in the track's time base
     * @param size the packet's size in bytes
     * @param checksum the CRC-32 of the packet's bytes
     * @param position the output position before the packet, in samples at {@code rate}
     * @param timeline the gap decisions before the packet, not to be changed
     * @param counter the state of the sample counter before the packet, or 0 when the track has none
     * @param rate the codec rate
     * @param replayed whether a replay of the packet headers recorded the point, rather than a decode
     */
    record Point(long timestamp, int size, int checksum, long position, PacketTimeline timeline, long counter,
                 int rate, boolean replayed) {
        /**
         * Returns whether a packet is the one this point was recorded before.
         *
         * @param packet the packet to compare or record
         * @param stamp its timestamp
         * @return {@code true} when its timestamp, size and bytes agree
         */
        boolean matches(Packet packet, long stamp) {
            return stamp == timestamp && packet.data().length == size && SeekPoints.checksum(packet) == checksum;
        }
    }

    /**
     * The least distance between two recorded points, in samples at the codec rate.
     */
    private final long spacing;

    /**
     * The recorded points, by increasing position and timestamp.
     */
    private Point[] points = new Point[64];

    /**
     * The number of recorded points.
     */
    private int count;

    /**
     * Whether the track's packet headers were seen to tell the codec's counts, so that a replay may record points.
     */
    private boolean countsTrusted = true;

    /**
     * Whether no point may be recorded any more: the codec configuration changed, which a restart does not reproduce.
     */
    private boolean closed;

    /**
     * Constructs an empty record.
     *
     * @param spacing the least distance between two points, in samples at the codec rate
     */
    SeekPoints(long spacing) {
        this.spacing = spacing;
    }

    /**
     * Returns the CRC-32 of a packet's bytes.
     *
     * @param packet the packet to compare or record
     * @return the checksum
     */
    static int checksum(Packet packet) {
        var crc = new CRC32();
        crc.update(packet.data());
        return (int) crc.getValue();
    }

    /**
     * Offers the state before a packet; it is kept when it is at least the spacing past the last point.
     *
     * @param packet the packet to compare or record
     * @param stamp its timestamp, above every earlier one of the track
     * @param position the output position before it
     * @param timeline the gap decisions before it, copied when kept
     * @param counter the sample counter state before it
     * @param rate the codec rate
     * @param replayed whether a replay of the packet headers offers it
     */
    void offer(Packet packet, long stamp, long position, PacketTimeline timeline, long counter, int rate,
               boolean replayed) {
        if (!wants(stamp, position, replayed)) {
            return;
        }
        if (count == points.length) {
            points = Arrays.copyOf(points, 2 * count);
        }
        points[count++] = new Point(stamp, packet.data().length, checksum(packet), position, timeline.copy(), counter,
                rate, replayed);
    }

    /**
     * Returns whether {@link #offer} would keep the state before a packet.
     *
     * @param stamp the packet's timestamp
     * @param position the output position before it
     * @param replayed whether a replay of the packet headers offers it
     * @return {@code true} when it would be kept
     */
    boolean wants(long stamp, long position, boolean replayed) {
        return !closed && (!replayed || countsTrusted) && (count == 0
                || (position >= points[count - 1].position + spacing && stamp > points[count - 1].timestamp));
    }

    /**
     * Returns the last point at or before a position.
     *
     * @param position the output position
     * @return the point, or {@code null} when none is
     */
    Point floor(long position) {
        var low = 0;
        var high = count - 1;
        Point found = null;
        while (low <= high) {
            var middle = (low + high) >>> 1;
            if (points[middle].position <= position) {
                found = points[middle];
                low = middle + 1;
            } else {
                high = middle - 1;
            }
        }
        return found;
    }

    /**
     * {@return the last recorded point, or {@code null}}
     */
    Point last() {
        return count == 0 ? null : points[count - 1];
    }

    /**
     * {@return whether a replay may count samples from the packet headers}
     */
    boolean countsTrusted() {
        return countsTrusted && !closed;
    }

    /**
     * Stops replays from counting samples from the packet headers, after the codec produced another count, and drops
     * the points replays recorded.
     */
    void distrustCounts() {
        countsTrusted = false;
        var kept = 0;
        for (var index = 0; index < count; index++) {
            if (!points[index].replayed()) {
                points[kept++] = points[index];
            }
        }
        Arrays.fill(points, kept, count, null);
        count = kept;
    }

    /**
     * {@return an empty record with the same spacing, to hold points until they are known right}
     */
    SeekPoints emptyCopy() {
        return new SeekPoints(spacing);
    }

    /**
     * Keeps the points of another record up to a timestamp that {@link #offer} would keep, in their order.
     *
     * @param other the record whose points to add
     * @param maxStamp the latest timestamp of a point to add
     */
    void addAll(SeekPoints other, long maxStamp) {
        for (var index = 0; index < other.count && other.points[index].timestamp() <= maxStamp; index++) {
            var point = other.points[index];
            if (wants(point.timestamp(), point.position(), point.replayed())) {
                if (count == points.length) {
                    points = Arrays.copyOf(points, 2 * count);
                }
                points[count++] = point;
            }
        }
    }

    /**
     * Stops recording, after a change of the codec configuration.
     */
    void close() {
        closed = true;
    }

    /**
     * {@return whether recording stopped}
     */
    boolean isClosed() {
        return closed;
    }

    /**
     * Returns a recorded point.
     *
     * @param index the index of the point, from 0 to {@link #size()} exclusive
     * @return the point
     */
    Point get(int index) {
        return points[Objects.checkIndex(index, count)];
    }

    /**
     * {@return the number of recorded points}
     */
    int size() {
        return count;
    }
}

package com.github.auties00.smalt.harness.extremes;

import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.IntStream;

/**
 * The times of a short stream with one extreme value in it, in the time base of its track.
 *
 * @param name what is extreme: the place, {@code start} or {@code frame}, and the value
 * @param start when the first frame is presented
 * @param longest how long the frame at the place lasts, or 0 for as long as the others
 * @param place the rank of that frame: the last one is stored in another way than one with a successor
 */
public record Timing(String name, long start, long longest, int place) {
    /** The frames before the long one. */
    static final int MIDDLE = 5;

    /** The frames of a stream. */
    public static final int FRAMES = 10;

    /** The ticks of 71 minutes and 35 seconds of microseconds, just above what 32 bits hold. */
    private static final long MINUTES_71 = 71 * 60 * 1_000_000L;

    /** {@return the values around which fields overflow, as starts and as lengths of a frame} */
    static List<Timing> all() {
        var timings = new ArrayList<Timing>();
        timings.add(new Timing("plain", 0, 0, MIDDLE));
        timings.add(new Timing("frame-1", 0, 1, MIDDLE));
        // the signed and the unsigned fields of 32 bits, the 33 bits of a transport stream, the integers of a double
        for (var bits : new int[]{31, 32, 33, 53}) {
            for (var delta = -1; delta <= 1; delta++) {
                var value = (1L << bits) + delta;
                var suffix = "2^" + bits + (delta < 0 ? "-1" : delta > 0 ? "+1" : "");
                timings.add(new Timing("frame-" + suffix, 0, value, MIDDLE));
                if (delta == 0) {
                    timings.add(new Timing("start-" + suffix, value, 0, MIDDLE));
                }
            }
        }
        // a few frames before the clock of a stream begins again, or its fields need more bits
        timings.add(new Timing("across-2^32", (1L << 32) - 20_000, 0, MIDDLE));
        timings.add(new Timing("across-2^33", (1L << 33) - 20_000, 0, MIDDLE));
        timings.add(new Timing("frame-10-min", 0, 600_000_000, MIDDLE));
        timings.add(new Timing("last-10-min", 0, 600_000_000, FRAMES - 1));
        timings.add(new Timing("last-2^33", 0, 1L << 33, FRAMES - 1));
        timings.add(new Timing("frame-71-min", 0, MINUTES_71, MIDDLE));
        timings.add(new Timing("start-minus-2^33", -(1L << 33), 0, MIDDLE));
        timings.add(new Timing("start-minus-1", -1, 0, MIDDLE));
        return List.copyOf(timings);
    }

    /** Returns when the frame of a rank in presentation order is presented, the others lasting a number of ticks. */
    long at(int rank, long ticks) {
        return start + rank * ticks + (longest > 0 && rank > place ? longest - ticks : 0);
    }

    /** Returns how long the frame of a rank lasts. */
    long lasts(int rank, long ticks) {
        return longest > 0 && rank == place ? longest : ticks;
    }

    /**
     * Gives packets these times, their order in decoding and in presentation kept.
     *
     * @param packets the packets of one track, in decoding order
     * @param ticks how long a frame lasts that is not the long one
     * @param together whether the times of decoding and presenting jump at the same packet, as a transport stream asks,
     *        in which a packet is shown at most a second after it is decoded (ISO/IEC 13818-1 section 2.4.2.6)
     * @param gaps whether the long frame is a gap after a frame of usual length: a coded sound lasts what it lasts
     * @return the packets
     */
    public List<Packet> apply(List<Packet> packets, long ticks, boolean gaps, boolean together) {
        // the place of each packet among those that are shown
        var shown = IntStream.range(0, packets.size()).boxed().sorted(Comparator.comparingLong(index -> packets.get(index)
                .pts())).toList();
        var ranks = new int[packets.size()];
        for (var rank = 0; rank < ranks.length; rank++) {
            ranks[shown.get(rank)] = rank;
        }
        var delay = 0;
        for (var index = 0; index < packets.size(); index++) {
            delay = Math.max(delay, index - ranks[index]);
        }
        if (together && longest > ticks) {
            return jump(packets, ranks, delay, ticks);
        }
        var timed = new ArrayList<Packet>();
        for (var index = 0; index < packets.size(); index++) {
            var rank = ranks[index];
            var dts = index < delay ? start - (delay - index) * ticks : at(index - delay, ticks);
            timed.add(packets.get(index).withTiming(at(rank, ticks), dts, gaps ? ticks : lasts(rank, ticks)));
        }
        return timed;
    }

    /** Gives usual times, and puts the jump before a packet that all later ones are shown after or with. */
    private List<Packet> jump(List<Packet> packets, int[] ranks, int delay, long ticks) {
        var from = packets.size();
        for (int index = packets.size() - 1, least = Integer.MAX_VALUE; index >= place; index--) {
            least = Math.min(least, ranks[index]);
            from = least >= index ? index : from;
        }
        var timed = new ArrayList<Packet>();
        for (var index = 0; index < packets.size(); index++) {
            var origin = start + (index >= from ? longest - ticks : 0);
            timed.add(packets.get(index).withTiming(origin + ranks[index] * ticks, origin
                    + (index - delay) * ticks, ticks));
        }
        return timed;
    }

    /**
     * Returns whether the fields of a container hold these times.
     *
     * @param format the container
     * @param base the time base
     * @param ticks how long a usual frame lasts
     * @param reordered whether frames are decoded in another order than they are shown in
     */
    public boolean storable(ContainerFormat format, Rational base, long ticks, boolean reordered) {
        return switch (format) {
            // 32 bits for the distance of two samples, 31 for that of decoding and presenting one, which is some frames
            // at most, and 64 for a start (ISO/IEC 14496-12, 8.6.1 and 8.6.6)
            case MP4 -> start >= 0 && longest < (reordered ? (1L << 31) - FRAMES * ticks : 1L << 32);
            // half of the 33 bits of the clock tell before from after (ISO/IEC 13818-1 section 2.4.3.7)
            case MPEG_TS -> base.rescale(longest, new Rational(1, 90_000)) < 1L << 32;
            // 64 bits of milliseconds
            default -> true;
        };
    }

    /** Returns the index of the first packet that carries a value the plain stream does not have. */
    public static int firstExtreme(List<Packet> packets, long ticks) {
        var usual = 2L * packets.size() * ticks;
        for (var index = 0; index < packets.size(); index++) {
            var packet = packets.get(index);
            if (packet.pts() < 0 || Math.abs(packet.pts()) > usual || Math.abs(packet.dts()) > usual
                    || packet.duration() > usual || packet.duration() < ticks) {
                return index;
            }
        }
        return Integer.MAX_VALUE;
    }

    /** Returns a time in nanoseconds as a number that is exact: 2^53 ticks do not fit the seconds of a double. */
    public static BigDecimal nanos(long ticks, Rational base) {
        return BigDecimal.valueOf(ticks).multiply(BigDecimal.valueOf(base.numerator()))
                .multiply(BigDecimal.valueOf(1_000_000_000L)).divide(BigDecimal.valueOf(
                        base.denominator()), 3, RoundingMode.HALF_UP);
    }
}

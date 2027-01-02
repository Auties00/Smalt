package com.github.auties00.smalt.internal.codec;

import com.github.auties00.smalt.track.Packet;

/**
 * Tells when the sound of packets starts, which their timestamps may name too late
 * ({@link com.github.auties00.smalt.track.PacketSideData#timestampDelay()}).
 */
public final class PacketTimes {
    private PacketTimes() {
    }

    /**
     * {@return the time the sound of a packet starts at: its presentation timestamp, else its decoding timestamp,
     * less the delay of its stamp, or {@link Packet#NO_TIMESTAMP}}
     *
     * @param packet the packet, whose delay is taken off
     */
    public static long start(Packet packet) {
        var time = packet.pts() != Packet.NO_TIMESTAMP ? packet.pts() : packet.dts();
        return time == Packet.NO_TIMESTAMP ? time : time - packet.sideData().timestampDelay();
    }

    /**
     * {@return a packet stamped with the start of its sound}
     *
     * @param packet the packet, returned as it is when its stamp names the start
     */
    public static Packet exact(Packet packet) {
        var delay = packet.sideData().timestampDelay();
        if (delay == 0) {
            return packet;
        }
        var pts = less(packet.pts(), delay);
        // a decoding time that already lies before the sound is not delayed
        var dts = packet.pts() == Packet.NO_TIMESTAMP ? less(packet.dts(), delay)
                : packet.dts() == Packet.NO_TIMESTAMP ? packet.dts() : Math.min(packet.dts(), pts);
        return packet.withTiming(pts, dts, packet.duration())
                .withSideData(packet.sideData().toBuilder().timestampDelay(0).build());
    }

    private static long less(long time, long delay) {
        return time == Packet.NO_TIMESTAMP ? time : time - delay;
    }
}

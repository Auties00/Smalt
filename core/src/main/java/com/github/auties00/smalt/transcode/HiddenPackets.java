package com.github.auties00.smalt.transcode;

import com.github.auties00.smalt.internal.io.Backlog;
import com.github.auties00.smalt.internal.io.ReaderState;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.PacketFlag;

/**
 * Holds the hidden packets of a video track, those flagged {@link PacketFlag#DISCARD}, until one that is presented
 * follows in decoding order: those with none after them are of use to nothing and are left out of a copy, since many
 * players show a packet whatever a container says of it.
 *
 * <p>Instances are not thread-safe.
 */
final class HiddenPackets implements ReaderState<HiddenPackets> {
    private final Backlog<Packet> held = new Backlog<>();

    /**
     * Whether nothing decoded from here on is presented.
     */
    private boolean over;

    /**
     * Takes the next packet of the track.
     *
     * @param packet the next packet in decoding order
     * @param end the time the track ends in its time base, or -1 when unknown
     * @return {@code true} when the packet is written, after {@linkplain #release(Backlog) those held}
     */
    boolean pass(Packet packet, long end) {
        if (over) {
            return false;
        }
        if (!packet.flags().contains(PacketFlag.DISCARD)) {
            return true;
        }
        if (end >= 0 && packet.dts() != Packet.NO_TIMESTAMP && packet.dts() >= end) {
            over = true;
            held.clear();
        } else {
            held.add(packet);
        }
        return false;
    }

    /**
     * Moves the held packets to the end of a queue.
     *
     * @param target the queue
     */
    void release(Backlog<Packet> target) {
        while (!held.isEmpty()) {
            target.add(held.poll());
        }
    }

    /**
     * Forgets the packets held, for the start of another file.
     */
    void clear() {
        held.clear();
        over = false;
    }

    @Override
    public void copyFrom(HiddenPackets from) {
        held.copyFrom(from.held);
        over = from.over;
    }
}

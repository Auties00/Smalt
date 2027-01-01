package com.github.auties00.smalt.harness.join;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;

/**
 * A stream that starts late, or that lost or got something wrong on the way.
 *
 * @param name what was done, for a report
 * @param packets the packets that reach the decoder
 * @param packet the index of the packet it was done to
 * @param intactFrom the index from which on every packet arrives whole and in order
 * @param late whether the stream only starts late, so that nothing is missing in it
 * @param evident whether every decoder can see that something is missing, before or in the first picture it spoils
 */
record Fault(String name, List<CodedVideo.Coded> packets, int packet, int intactFrom, boolean late, boolean evident) {
    /** The seed of the damaged bytes. */
    private static final int SEED = 20_261_223;

    /** {@return whether every packet arrives, two of them in the wrong order} */
    boolean swapped() {
        return intactFrom == packet + 2;
    }

    /** What is done to one packet of a stream. */
    @FunctionalInterface
    interface Maker {
        Fault make(CodedVideo video, int index);
    }

    /** Starts at a packet. */
    static Fault cut(CodedVideo video, int index) {
        return new Fault("start at " + index, video.from(index), index, index, true, false);
    }

    /** Loses a packet. */
    static Fault drop(CodedVideo video, int index) {
        var packets = new ArrayList<>(video.packets);
        packets.remove(index);
        return new Fault("lost " + index, packets, index, index + 1, false, numbered(video, index));
    }

    /** Loses the last two thirds of the last slice of a packet, or of the packet for a codec without slices. */
    static Fault truncate(CodedVideo video, int index) {
        return change(video, index, "cut short ", true, data -> Arrays.copyOf(data, Math.max(4, data.length / 3)));
    }

    /** Changes 16 bytes in the middle of the last slice of a packet. */
    static Fault damage(CodedVideo video, int index) {
        var random = new Random(SEED + index);
        return change(video, index, "damaged ", false, data -> {
            var copy = data.clone();
            for (var i = data.length / 2; i < Math.min(data.length, data.length / 2 + 16); i++) {
                copy[i] ^= (byte) (1 + random.nextInt(255));
            }
            return copy;
        });
    }

    /** Swaps a packet and the next one, as a network without order does; no format allows it. */
    static Fault swap(CodedVideo video, int index) {
        var packets = new ArrayList<>(video.packets);
        packets.set(index, video.packets.get(index + 1));
        packets.set(index + 1, video.packets.get(index));
        return new Fault("swapped " + index, packets, index, index + 2, false, numbered(video, index)
                && numbered(video, index + 1));
    }

    /**
     * Whether the pictures after a packet tell that it is missing: the frame numbers of H.264 (7.4.3) and the reference
     * picture sets of HEVC (8.3.2) do for a reference picture, unless it is one that starts the numbers anew.
     */
    private static boolean numbered(CodedVideo video, int index) {
        var unit = video.packets.get(index).unit();
        return video.nal() && !unit.droppable() && unit.start() != AccessUnits.Start.CLOSED
                && unit.start() != AccessUnits.Start.OPEN;
    }

    private static Fault change(CodedVideo video, int index, String name, boolean evident,
                                UnaryOperator<byte[]> change) {
        var packets = new ArrayList<>(video.packets);
        var packet = packets.get(index);
        var units = new ArrayList<>(packet.unit().units());
        units.set(units.size() - 1, change.apply(units.getLast()));
        packets.set(index, video.with(packet, units));
        return new Fault(name + index, packets, index, index + 1, false, evident);
    }

    /**
     * Returns the packets a fault is tried on: every one that decoding can start from and its neighbors, and others
     * spread evenly.
     *
     * @param video the stream
     * @param most how many others
     * @param last the last index allowed
     */
    static List<Integer> places(CodedVideo video, int most, int last) {
        var step = Math.max(1, last / most);
        return IntStream.rangeClosed(1, last).filter(index -> index % step == 0 || starts(video, index - 1)
                || starts(video, index) || starts(video, index + 1)).boxed().toList();
    }

    private static boolean starts(CodedVideo video, int index) {
        return video.packets.get(index).unit().start() != AccessUnits.Start.NONE;
    }
}

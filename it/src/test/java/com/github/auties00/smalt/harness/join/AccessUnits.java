package com.github.auties00.smalt.harness.join;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Splits an Annex B stream into its coded frames and reads from their headers what tells where decoding can start. It
 * is written from ITU-T H.264 and H.265 for this check, so that Smalt's own reading of the headers is not the measure
 * of itself.
 */
final class AccessUnits {
    /** What decoding can start from at a packet. */
    enum Start {
        /** Nothing the format promises. */
        NONE,
        /** Everything from this packet on: an IDR picture, a VP8, VP9 or AV1 key frame. */
        CLOSED,
        /** This picture and those output after it: a CRA or BLA picture of HEVC. */
        OPEN,
        /** The picture a recovery point SEI message leads to and those output after it. */
        RECOVERY
    }

    /**
     * One coded frame.
     *
     * @param units its NAL units
     * @param start what decoding can start from here
     * @param recovery the distance of the recovery point: frame numbers for H.264, output positions for HEVC
     * @param exact whether the recovery point promises exact pictures
     * @param frameNumber the {@code frame_num} of H.264
     * @param slices the number of coded slices
     * @param droppable whether no other picture refers to it
     * @param intra whether an H.264 picture starts with an I slice
     */
    record Unit(List<byte[]> units, Start start, int recovery, boolean exact, int frameNumber, int slices,
                boolean droppable, boolean intra) {
    }

    /** The fields of a sequence parameter set of H.264 the slice headers need. */
    private record Sequence(int frameNumberBits, boolean framesOnly, boolean separatePlanes) {
    }

    /** What a slice header of H.264 tells. */
    private record Slice(boolean first, int frameNumber, boolean field, boolean bottom, boolean intra) {
    }

    private final boolean hevc;
    private final Map<Integer, Sequence> sequences = new HashMap<>();
    private final Map<Integer, Integer> pictures = new HashMap<>();
    private int modulus = 1;

    /** The highest temporal layer of an HEVC stream. */
    private int layers;

    private AccessUnits(boolean hevc) {
        this.hevc = hevc;
    }

    /** The coded frames of a stream, and the modulus of the frame numbers of H.264. */
    record Split(List<Unit> units, int modulus) {
    }

    static Split split(byte[] stream, boolean hevc) {
        var splitter = new AccessUnits(hevc);
        var all = units(stream);
        splitter.layers = hevc ? all.stream().filter(unit -> coded(unit, true)).mapToInt(AccessUnits::layer).max()
                .orElse(0) : 0;
        var units = splitter.read(all);
        return new Split(units, splitter.modulus);
    }

    /** {@return the NAL units of an Annex B stream} */
    static List<byte[]> units(byte[] stream) {
        var units = new ArrayList<byte[]>();
        var start = -1;
        for (var i = 0; i + 2 < stream.length; i++) {
            if (stream[i] == 0 && stream[i + 1] == 0 && stream[i + 2] == 1) {
                add(units, stream, start, i);
                start = i + 3;
                i += 2;
            }
        }
        add(units, stream, start, stream.length);
        return units;
    }

    private static void add(List<byte[]> units, byte[] stream, int start, int end) {
        if (start < 0) {
            return;
        }
        while (end > start && stream[end - 1] == 0) {
            end--;
        }
        if (end > start) {
            units.add(Arrays.copyOfRange(stream, start, end));
        }
    }

    static int type(byte[] unit, boolean hevc) {
        return hevc ? unit[0] >> 1 & 0x3F : unit[0] & 0x1F;
    }

    private static int layer(byte[] unit) {
        return (unit[1] & 7) - 1;
    }

    static boolean coded(byte[] unit, boolean hevc) {
        var type = type(unit, hevc);
        return hevc ? type < 32 : type == 1 || type == 2 || type == 5;
    }

    static boolean parameters(byte[] unit, boolean hevc) {
        var type = type(unit, hevc);
        return hevc ? type >= 32 && type <= 34 : type == 7 || type == 8 || type == 13;
    }

    /** Whether a unit after the slices of a picture belongs to that picture still. */
    private boolean trailing(byte[] unit) {
        var type = type(unit, hevc);
        return hevc ? type >= 36 && type <= 38 || type == 40 : type == 3 || type == 4 || type >= 10 && type <= 12
                || type == 19;
    }

    private List<Unit> read(List<byte[]> all) {
        var out = new ArrayList<Unit>();
        var current = new ArrayList<byte[]>();
        Slice slice = null;
        // the first field of a frame whose second one is still to come
        Slice open = null;
        // where the units between the fields of a frame, or between two frames, begin
        var mark = -1;
        for (var unit : all) {
            if (parameters(unit, hevc) && !hevc) {
                parameters(unit);
            }
            if (coded(unit, hevc)) {
                var next = hevc ? new Slice((unit[2] & 0x80) != 0, 0, false, false, false) : slice(unit);
                if (slice != null && next.first()) {
                    if (open == null && slice.field() && next.field() && next.bottom() != slice.bottom()
                            && next.frameNumber() == slice.frameNumber()) {
                        open = slice;
                    } else {
                        var end = mark < 0 ? current.size() : mark;
                        out.add(unit(current.subList(0, end)));
                        current = new ArrayList<>(current.subList(end, current.size()));
                        open = null;
                    }
                }
                mark = -1;
                slice = next;
            } else if (slice != null && !trailing(unit)) {
                if (slice.field() && open == null) {
                    // the next slice tells whether the frame ended
                    mark = mark < 0 ? current.size() : mark;
                    current.add(unit);
                    continue;
                }
                out.add(unit(current));
                current = new ArrayList<>();
                slice = null;
                open = null;
            }
            current.add(unit);
        }
        if (slice != null) {
            out.add(unit(current));
        }
        return out;
    }

    private Unit unit(List<byte[]> units) {
        var start = Start.NONE;
        var recovery = 0;
        var exact = true;
        var frameNumber = 0;
        var slices = 0;
        var droppable = true;
        var intra = false;
        for (var unit : units) {
            var type = type(unit, hevc);
            if (coded(unit, hevc)) {
                slices++;
                if (hevc) {
                    // the types below 16 that no picture of the same temporal layer refers to are even; a higher layer
                    // may refer to them
                    droppable &= type < 16 && type % 2 == 0 && layer(unit) == layers;
                    if (type == 19 || type == 20) {
                        start = Start.CLOSED;
                    } else if (type >= 16 && type <= 21) {
                        start = Start.OPEN;
                    }
                } else {
                    droppable &= (unit[0] & 0x60) == 0;
                    var header = slice(unit);
                    frameNumber = header.frameNumber();
                    intra |= slices == 1 && header.intra();
                    if (type == 5) {
                        start = Start.CLOSED;
                    }
                }
            } else if (type == (hevc ? 39 : 6) && start == Start.NONE) {
                var point = recovery(Bits.unescape(unit, hevc ? 2 : 1));
                if (point != null) {
                    start = Start.RECOVERY;
                    recovery = point[0];
                    exact = point[1] == 1;
                }
            }
        }
        return new Unit(List.copyOf(units), start, recovery, exact, frameNumber, slices, droppable, intra);
    }

    /** Returns the distance and the exact flag of the recovery point message of an SEI unit, or {@code null}. */
    private int[] recovery(byte[] payload) {
        var position = 0;
        while (position + 2 < payload.length) {
            var type = 0;
            while (position < payload.length && payload[position] == (byte) 0xFF) {
                type += 255;
                position++;
            }
            type += payload[position++] & 0xFF;
            var size = 0;
            while (position < payload.length && payload[position] == (byte) 0xFF) {
                size += 255;
                position++;
            }
            if (position >= payload.length) {
                return null;
            }
            size += payload[position++] & 0xFF;
            if (type == 6) {
                var bits = new Bits(payload, position);
                return new int[]{hevc ? bits.signed() : bits.unsigned(), bits.read(1)};
            }
            position += size;
        }
        return null;
    }

    private void parameters(byte[] unit) {
        var bits = Bits.payload(unit, 1);
        switch (unit[0] & 0x1F) {
            case 8 -> pictures.put(bits.unsigned(), bits.unsigned());
            case 7 -> {
                var profile = bits.read(8);
                bits.read(16);
                var id = bits.unsigned();
                var separate = false;
                if (List.of(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135).contains(profile)) {
                    var chroma = bits.unsigned();
                    separate = chroma == 3 && bits.flag();
                    bits.unsigned();
                    bits.unsigned();
                    bits.flag();
                    if (bits.flag()) {
                        for (var i = 0; i < (chroma == 3 ? 12 : 8); i++) {
                            if (bits.flag()) {
                                scaling(bits, i < 6 ? 16 : 64);
                            }
                        }
                    }
                }
                var frameNumberBits = bits.unsigned() + 4;
                switch (bits.unsigned()) {
                    case 0 -> bits.unsigned();
                    case 1 -> {
                        bits.flag();
                        bits.signed();
                        bits.signed();
                        for (var left = bits.unsigned(); left > 0; left--) {
                            bits.signed();
                        }
                    }
                    default -> {
                    }
                }
                bits.unsigned();
                bits.flag();
                bits.unsigned();
                bits.unsigned();
                sequences.put(id, new Sequence(frameNumberBits, bits.flag(), separate));
                modulus = 1 << frameNumberBits;
            }
            default -> {
            }
        }
    }

    private static void scaling(Bits bits, int size) {
        var last = 8;
        var next = 8;
        for (var i = 0; i < size; i++) {
            if (next != 0) {
                next = last + bits.signed() + 256 & 255;
            }
            last = next == 0 ? last : next;
        }
    }

    private Slice slice(byte[] unit) {
        var bits = Bits.payload(unit, 1);
        var first = bits.unsigned() == 0;
        // H.264 7.4.3: 2 is an I slice, 7 one of a picture that has no other
        var intra = bits.unsigned() % 5 == 2;
        var sequence = sequences.get(pictures.get(bits.unsigned()));
        if (sequence == null) {
            throw new IllegalStateException("a slice before its parameter sets");
        }
        if (sequence.separatePlanes()) {
            bits.read(2);
        }
        var frameNumber = bits.read(sequence.frameNumberBits());
        var field = !sequence.framesOnly() && bits.flag();
        return new Slice(first, frameNumber, field, field && bits.flag(), intra);
    }
}

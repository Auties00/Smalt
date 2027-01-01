package com.github.auties00.smalt.testkit.harness;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The presentation times of a fragmented MP4 as its boxes say them (ISO/IEC 14496-12 sections 8.8.8 and 8.8.12): the
 * decoding time of the fragment, the durations of the samples before, and the composition offset, which may be
 * negative. ffprobe adds the largest negative offset of a track to all its times, MP4Box and players do not.
 */
public final class Fragments {
    /**
     * The samples of one track.
     *
     * @param times their presentation times in seconds, in decoding order
     * @param lead the largest negative offset, in seconds
     * @param unsigned whether an offset below zero is in a version of the box where it is not one
     */
    record Track(List<Double> times, double lead, boolean unsigned) {
    }

    /**
     * What a segment index says about one subsegment, and what its fragments hold (ISO/IEC 14496-12 section 8.16.3), in
     * seconds of the media.
     *
     * @param said the start by the index
     * @param length the duration by the index
     * @param start the earliest sample
     * @param key the first sample
     * @param end the end of the last sample
     * @param tick the length of a tick
     */
    public record Subsegment(double said, double length, double start, double key, double end, double tick) {
    }

    private record Moof(long position, int first, int last) {
    }

    private static final class State {
        private long scale = 1;
        private double edit;
        private boolean unsigned;
        private final List<Double> ends = new ArrayList<>();
        private long next;
        private long lead;
        private long duration;
        private final List<Double> times = new ArrayList<>();
    }

    private final List<Moof> moofs = new ArrayList<>();
    private ByteBuffer data;
    private ByteBuffer index;
    private long indexEnd;
    private long length;
    private final Map<Integer, State> tracks = new HashMap<>();

    private Fragments() {
    }

    /**
     * Reads the tracks of a file.
     *
     * @param file the file
     * @return the tracks with samples in fragments and without an edit list, by their id; empty for other files
     */
    static Map<Integer, Track> of(Path file) throws IOException {
        var tracks = new HashMap<Integer, Track>();
        read(file).tracks.forEach((id, state) -> {
            if (!state.times.isEmpty()) {
                tracks.put(id, new Track(state.times.stream().map(time -> time - state.edit
                        / state.scale).toList(), state.lead
                        / (double) state.scale, state.unsigned));
            }
        });
        return tracks;
    }

    /**
     * Returns the time of the media at which the first edit of a track starts (ISO/IEC 14496-12 section 8.6.6).
     *
     * @param file the file, of one track
     * @return the time in seconds, 0 without an edit list
     */
    public static double edit(Path file) throws IOException {
        var state = read(file).tracks.values().iterator().next();
        return state.edit / state.scale;
    }

    /**
     * Compares the segment index of a file of one track with its fragments.
     *
     * @param file the file
     * @return its subsegments; empty without an index
     * @throws IllegalStateException if the index points elsewhere than to fragments, or not to all of them
     */
    public static List<Subsegment> index(Path file) throws IOException {
        var boxes = read(file);
        var subsegments = new ArrayList<Subsegment>();
        if (boxes.index == null) {
            return subsegments;
        }
        var data = boxes.index;
        var wide = data.get(8) == 1;
        double scale = Integer.toUnsignedLong(data.getInt(16));
        var said = wide ? data.getLong(20) : Integer.toUnsignedLong(data.getInt(20));
        var position = boxes.indexEnd + (wide ? data.getLong(28) : Integer.toUnsignedLong(data.getInt(24)));
        var entry = wide ? 36 : 28;
        var count = data.getInt(entry) & 0xFFFF;
        var track = boxes.tracks.values().iterator().next();
        var seen = 0;
        for (var reference = 0; reference < count; reference++) {
            entry += reference == 0 ? 4 : 12;
            var from = position;
            var to = position + (data.getInt(entry) & 0x7FFFFFFF);
            var length = Integer.toUnsignedLong(data.getInt(entry + 4));
            var moofs = boxes.moofs.stream().filter(moof -> moof.position >= from && moof.position < to).toList();
            if (moofs.isEmpty()) {
                throw new IllegalStateException("subsegment " + reference + " of the index holds no fragment");
            }
            seen += moofs.size();
            var first = moofs.getFirst().first;
            var last = moofs.getLast().last;
            subsegments.add(new Subsegment(said / scale, length / scale, java.util.Collections.min(track.times.subList(
                    first, last)), track.times.get(first), java.util.Collections.max(track.ends.subList(first, last)),
                    1 / (double) track.scale));
            said += length;
            position = to;
        }
        if (seen != boxes.moofs.size() || position != boxes.length) {
            throw new IllegalStateException("the index covers " + seen + " of " + boxes.moofs.size() + " fragments and "
                    + "ends at byte " + position + " of " + boxes.length);
        }
        return subsegments;
    }

    private static Fragments read(Path file) throws IOException {
        try (var channel = FileChannel.open(file, StandardOpenOption.READ)) {
            var boxes = new Fragments();
            boxes.length = channel.size();
            var header = ByteBuffer.allocate(16);
            for (long position = 0; position + 8 <= channel.size(); ) {
                channel.read(header.clear(), position);
                long size = Integer.toUnsignedLong(header.getInt(0));
                size = size == 1 ? header.getLong(8) : size == 0 ? channel.size() - position : size;
                var name = header.getInt(4);
                if (size < 8 || position + size > channel.size()) {
                    break;
                }
                // moov and moof; the media is large and is not needed
                if ((name == 0x6D6F6F76 || name == 0x6D6F6F66) && size < 1 << 28) {
                    boxes.data = ByteBuffer.allocate((int) size);
                    channel.read(boxes.data, position);
                    var samples = boxes.samples();
                    boxes.walk(0, (int) size, null);
                    if (name == 0x6D6F6F66) {
                        boxes.moofs.add(new Moof(position, samples, boxes.samples()));
                    }
                }
                // sidx, the first of them
                if (name == 0x73696478 && boxes.index == null && size < 1 << 28) {
                    boxes.index = ByteBuffer.allocate((int) size);
                    channel.read(boxes.index, position);
                    boxes.indexEnd = position + size;
                }
                position += size;
            }
            return boxes;
        }
    }

    private int samples() {
        return tracks.values().stream().mapToInt(state -> state.times.size()).sum();
    }

    private void walk(int start, int end, State track) {
        var position = start;
        var current = track;
        while (position + 8 <= end) {
            long size = Integer.toUnsignedLong(data.getInt(position));
            var name = new byte[4];
            data.get(position + 4, name);
            var body = position + 8;
            if (size == 1 && position + 16 <= end) {
                size = data.getLong(position + 8);
                body += 8;
            }
            if (size == 0) {
                size = end - position;
            }
            if (size < body - position || position + size > end) {
                return;
            }
            var stop = (int) (position + size);
            switch (new String(name, StandardCharsets.ISO_8859_1)) {
                case "moov", "moof", "traf", "mdia", "edts", "mvex" -> walk(body, stop, current);
                case "trak" -> walk(body, stop, new State());
                case "tkhd" -> tracks.put(data.getInt(body + (data.get(body) == 1 ? 20 : 12)), current);
                case "mdhd" -> current.scale = Integer.toUnsignedLong(data.getInt(body + (data.get(body) == 1 ? 20
                        : 12)));
                case "elst" -> current.edit = edit(body);
                case "trex" -> state(data.getInt(body + 4)).duration = Integer.toUnsignedLong(data.getInt(body + 12));
                case "tfhd" -> {
                    current = state(data.getInt(body + 4));
                    var flags = data.getInt(body) & 0xFFFFFF;
                    // a default of the fragment, which every writer gives in all of them or in none
                    if ((flags & 8) != 0) {
                        current.duration = Integer.toUnsignedLong(data.getInt(body + 8 + ((flags & 1) != 0 ? 8 : 0)
                                + ((flags & 2) != 0 ? 4 : 0)));
                    }
                }
                case "tfdt" -> current.next = data.get(body) == 1 ? data.getLong(body + 4)
                        : Integer.toUnsignedLong(data.getInt(body + 4));
                case "trun" -> run(body, current);
                default -> {
                }
            }
            position = stop;
        }
    }

    /** {@return the ticks of the media at which the first edit that is not empty starts, less the empty ones before} */
    private double edit(int body) {
        var wide = data.get(body) == 1;
        var count = data.getInt(body + 4);
        for (var entry = 0; entry < count; entry++) {
            var position = body + 8 + entry * (wide ? 20 : 12);
            var time = wide ? data.getLong(position + 8) : data.getInt(position + 4);
            if (time >= 0) {
                // an empty edit is as long in both readings: ffprobe's times decide where there is one
                return entry == 0 ? time : Double.NaN;
            }
        }
        return Double.NaN;
    }

    private State state(int id) {
        return tracks.computeIfAbsent(id, key -> new State());
    }

    private void run(int body, State track) {
        var flags = data.getInt(body) & 0xFFFFFF;
        var count = data.getInt(body + 4);
        var position = body + 8 + ((flags & 1) != 0 ? 4 : 0) + ((flags & 4) != 0 ? 4 : 0);
        for (var sample = 0; sample < count; sample++) {
            var duration = track.duration;
            if ((flags & 0x100) != 0) {
                duration = Integer.toUnsignedLong(data.getInt(position));
                position += 4;
            }
            position += ((flags & 0x200) != 0 ? 4 : 0) + ((flags & 0x400) != 0 ? 4 : 0);
            long offset = 0;
            if ((flags & 0x800) != 0) {
                offset = data.getInt(position);
                // version 0 has no sign: such an offset is years long, and is one written into the wrong version
                track.unsigned |= data.get(body) == 0 && offset < 0;
                position += 4;
            }
            track.lead = Math.max(track.lead, -offset);
            track.times.add((track.next + offset) / (double) track.scale);
            track.ends.add((track.next + offset + duration) / (double) track.scale);
            track.next += duration;
        }
    }
}

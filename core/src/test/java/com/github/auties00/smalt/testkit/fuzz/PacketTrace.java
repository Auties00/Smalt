package com.github.auties00.smalt.testkit.fuzz;

import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.testkit.container.DemuxDump;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.PacketFlag;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackKind;

import java.io.EOFException;
import java.io.IOException;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntPredicate;

/**
 * The packets one read of a container gave from its start, which every other way of reading it must give again.
 *
 * <p>The checks hold for every input a demuxer reads without a failure, valid or not: a demuxer that accepts a file
 * describes one sequence of packets, and a {@linkplain Demuxer#seek seek} or another kind of source only chooses where
 * the sequence starts. Where a seek lands is checked too, in the tracks whose key frames are in the order of their
 * times: in a hostile file that reverses them the last key frame before a time is ambiguous. A difference is an
 * {@link AssertionError}.
 *
 * @param tracks the tracks listed after the read
 * @param packets the packets, in the order they were read
 * @param complete whether the read reached the end of the file, not only the bound on the packets of a target
 */
record PacketTrace(List<Track> tracks, List<Packet> packets, boolean complete) {
    static {
        // what the checks leave out on purpose, each with its reason
        List.of("seek-in-damaged-track", "seek-restarts-at-key-frame", "seek-repeats-codec-configuration",
                "stream-lacks-late-track", "stream-numbers-late-tracks",
                "amr-stream-ends-at-tag").forEach(FuzzDifferences::require);
    }

    /** The packets compared after a seek. */
    private static final int SEEK_PACKETS = 256;

    /**
     * Reads a demuxer from its position to its end, or to {@link Fuzz#MAX_PACKETS} packets.
     *
     * @param run the run, which counts the packets
     * @param demuxer the demuxer
     * @return the trace
     */
    static PacketTrace read(FuzzRun run, Demuxer demuxer) throws IOException, MediaException, InterruptedException {
        var packets = new ArrayList<Packet>();
        var complete = read(run, demuxer, packets, Fuzz.MAX_PACKETS);
        return new PacketTrace(demuxer.tracks(), packets, complete);
    }

    private static boolean read(FuzzRun run, Demuxer demuxer, List<Packet> packets, int limit) throws IOException,
            MediaException, InterruptedException {
        while (packets.size() < limit) {
            var packet = demuxer.read();
            if (packet == null) {
                return true;
            }
            packets.add(packet);
            run.output();
        }
        return false;
    }

    /**
     * Seeks before the first packet, to the middle, to a time the input chooses and to the start again, and checks the
     * packets read after each.
     *
     * @param run the run
     * @param demuxer the demuxer the trace was read from
     * @param data the input, whose hash gives the time
     */
    void checkSeeks(FuzzRun run, Demuxer demuxer, byte[] data) throws Exception {
        if (!demuxer.isSeekable()) {
            run.refuse("seek", "Demuxer.isSeekable");
            return;
        }
        var start = beforeFirst();
        // of a file longer than the bound of a target, the times in the part it read
        var end = complete || packets.isEmpty() ? demuxer.durationMicros()
                : packets.getLast().pts() == Packet.NO_TIMESTAMP ? 0
                : time(packets.getLast(), packets.getLast().pts());
        run.check("seek to the start", () -> seek(run, demuxer, start == null ? 0 : start, start != null));
        if (end > 0) {
            run.check("seek to the middle", () -> seek(run, demuxer, end / 2, false));
            run.check("seek anywhere", () -> seek(run, demuxer, Integer.toUnsignedLong(Arrays.hashCode(data)) % end,
                    false));
            run.check("seek back to the start", () -> seek(run, demuxer, start == null ? 0 : start, start != null));
        }
    }

    /** Returns whether the seeks to the start and to the middle fail too, for which the time of one that failed says nothing. */
    private String others(Demuxer demuxer, long micros) throws Exception {
        for (var other : new long[]{0, demuxer.durationMicros() / 2}) {
            try {
                demuxer.seek(other);
                demuxer.read();
                return other == micros ? ", and not once more" : ", and another one does not";
            } catch (MediaException | EOFException _) {
                // the next
            }
        }
        return ", as every other one";
    }

    private void seek(FuzzRun run, Demuxer demuxer, long micros, boolean first) throws Exception {
        var what = "the seek to " + micros;
        var read = new ArrayList<Packet>();
        boolean ended;
        try {
            demuxer.seek(micros);
            ended = read(run, demuxer, read, first ? packets.size() + 1 : SEEK_PACKETS);
        } catch (MediaException | EOFException exception) {
            if (complete) {
                throw new AssertionError(what + " fails in a file that is read to its end" + others(demuxer, micros), exception);
            }
            throw exception;
        }
        var tracksRead = byTrack(read);
        for (var entry : tracksRead.entrySet()) {
            run.check("packets after a seek", () -> continues(what, entry.getKey(), entry.getValue(), ended, first,
                    micros));
        }
        if (!first && ended) {
            for (var entry : byTrack(packets).entrySet()) {
                run.check("tracks after a seek", () -> present(what, entry.getKey(), entry.getValue(), tracksRead
                        .containsKey(entry.getKey()), micros));
            }
        }
        if (first) {
            run.check("whole file after a seek to its start", () -> {
                // a track without a key frame has no packet that decoding can start from
                var expected = byTrack(packets);
                expected.values().removeIf(sequence -> sequence.stream().noneMatch(PacketTrace::isKey));
                if (!ended || !tracksRead.keySet().containsAll(expected.keySet())) {
                    throw new AssertionError(what + ", before every packet, gives " + read.size()
                            + " packets of the tracks " + tracksRead.keySet() + (ended ? "" : " and goes on")
                            + "; the linear read gives " + packets.size() + ", with key frames in the tracks "
                            + expected.keySet());
                }
            });
        }
        run.check("order after a seek", () -> inOrder(what, read));
    }

    private void present(String what, int track, List<Packet> packets, boolean read, long micros) {
        if (keyTimes(packets) != null && !read && !endsBy(packets, Math.max(0, keyAt(packets, micros)), packets.size(),
                micros)) {
            var last = packets.getLast();
            var begun = pictures(track) && last.pts() != Packet.NO_TIMESTAMP && time(last, last.pts()) <= micros;
            throw new AssertionError(what + " gives no packet of track " + track + ", whose last is "
                    + DemuxDump.packet(last) + (begun ? ", a picture that begins before that" : ""));
        }
    }

    /**
     * Checks that the packets of a track read after a seek are a part of its sequence without a gap, which reaches the
     * end when the demuxer ended. After a seek before every packet they start with the first one or the first key
     * frame, or another key frame of the same time: what precedes a key frame, as in a clip cut from a longer video,
     * does not decode.
     *
     * <p>A sequence with packets flagged as damaged is compared by its contents alone, without flags and
     * timestamps: both come from what was read before (the continuity counters of a transport stream, the time of the
     * last packet that had one), which a seek passes over.
     */
    private void continues(String what, int trackId, List<Packet> read, boolean ended, boolean first, long micros) {
        var sequence = byTrack(packets).getOrDefault(trackId, List.of());
        var found = false;
        var landed = "";
        var last = first && !sequence.isEmpty() ? lastStart(sequence) : sequence.size() - 1;
        var damaged = sequence.stream().anyMatch(PacketTrace::isDamaged);
        if (ended && read.size() == 1 && read.getFirst().duration() == Packet.UNKNOWN_DURATION && !sequence.isEmpty()
                && read.getFirst().pts() == sequence.getLast().pts()) {
            // a transport stream does not say how long a packet lasts: that of the last one is taken from those before it,
            // which the seek passed over
            read = List.of(read.getFirst().withTiming(read.getFirst().pts(), read.getFirst().dts(), sequence.getLast()
                    .duration()));
        }
        for (var start = 0; start <= last; start++) {
            if (!same(restarted(trackId, sequence, start, read.getFirst()), read.getFirst(), damaged)) {
                continue;
            }
            found = true;
            var length = Math.min(read.size(), sequence.size() - start);
            var equal = 1;
            while (equal < length && same(sequence.get(start + equal), read.get(equal), damaged)) {
                equal++;
            }
            if (equal == length && (read.size() == length || !complete)
                    && (!ended || start + read.size() >= sequence.size())) {
                landed = first ? "" : misplaced(trackId, sequence, start, micros);
                if (landed.isEmpty()) {
                    return;
                }
            }
        }
        if (!landed.isEmpty()) {
            throw new AssertionError(what + " starts track " + trackId + landed);
        }
        if (!found && !complete) {
            // the seek passed the packets the target read
            return;
        }
        var rate = sequence.size() == 1 && ended ? bytesPerTick(sequence.getFirst(), read) : bytesPerTick(sequence);
        if (rate > 0 && recut(sequence, read, rate, ended)) {
            var start = read.getFirst();
            if (!first && start.pts() > sequence.getFirst().pts() && after(start, micros)) {
                throw new AssertionError(what + " starts track " + trackId + " later, at " + DemuxDump.packet(start));
            }
            return;
        }
        throw new AssertionError(what + " gives packets of track " + trackId + " that are not a part of its sequence: "
                + (pictures(trackId) ? "pictures, " : "") + read.size() + " packets from " + DemuxDump.packet(read.getFirst()) + (found ? ", which the linear"
                + " read continues otherwise" : ", which the linear read does not give") + " (" + sequence.size()
                + " packets, complete " + complete + ", ended after the seek " + ended + ")" + moved(trackId, sequence, read,
                ended, first, micros));
    }

    /**
     * Tells whether packets read after a seek are those of the linear read with other times only, and how far those are
     * away, so that a demuxer that rounds a time otherwise is told from one that gives other bytes or lands elsewhere.
     */
    private String moved(int trackId, List<Packet> sequence, List<Packet> read, boolean ended, boolean first,
                         long micros) {
        var nearest = Long.MAX_VALUE;
        var place = -1;
        for (var start = 0; start + read.size() <= sequence.size(); start++) {
            var away = 0L;
            for (var index = 0; index < read.size() && away >= 0; index++) {
                var own = sequence.get(start + index);
                var other = read.get(index);
                away = Arrays.equals(own.data(), other.data()) && own.flags().equals(other.flags())
                        && own.pts() != Packet.NO_TIMESTAMP && other.pts() != Packet.NO_TIMESTAMP
                        ? Math.max(away, Math.abs(own.pts() - other.pts())) : -1;
            }
            if (away >= 0 && away < nearest && (!ended || start + read.size() == sequence.size())) {
                nearest = away;
                place = start;
            }
        }
        if (place < 0) {
            return "; other packets than those of the file";
        }
        var landed = first && place <= lastStart(sequence) ? "" : misplaced(trackId, sequence, place, micros);
        return "; the packets of the file from " + place + " on, their times up to " + nearest + " ticks away"
                + (landed.isEmpty() ? "" : ", starting" + landed);
    }

    /**
     * Tells how the place a track restarts at after a seek differs from the last key frame at or before the time, or
     * returns an empty text. It may be a later one when all packets in between end by the time, and one of a track of
     * cues an earlier one, whose text is still shown.
     */
    private String misplaced(int trackId, List<Packet> sequence, int start, long micros) {
        if (keyTimes(sequence) == null || !complete && sequence.stream().noneMatch(packet -> after(packet, micros))) {
            return "";
        }
        var expected = keyAt(sequence, micros);
        var packet = sequence.get(start);
        if (start > 0 && !isKey(packet)) {
            return " at a packet that is no key frame, " + DemuxDump.packet(packet) + ", with " + (sequence.size() - 1
                    - start) + " behind it";
        }
        if (start > Math.max(expected, 0) && !(expected < 0 && start <= lastStart(sequence))
                && after(packet, micros) && !endsBy(sequence, Math.max(expected, 0), start, micros)) {
            return " too late, at " + DemuxDump.packet(packet) + ", not at "
                    + DemuxDump.packet(sequence.get(Math.max(expected, 0)));
        }
        var cues = tracks.stream().anyMatch(track -> track.id() == trackId && track.kind() == TrackKind.DATA);
        if (!cues && start < expected && packet.pts() < sequence.get(expected).pts()
                && time(packet, sequence.get(expected).pts() + 1) < micros) {
            return " too early, at " + DemuxDump.packet(packet) + ", not at "
                    + DemuxDump.packet(sequence.get(expected)) + behind(trackId, packet, micros);
        }
        return "";
    }

    /** Says that a packet is the first of its track in the file behind the one with which another track passes a time. */
    private String behind(int trackId, Packet packet, long micros) {
        var passed = false;
        for (var other : packets) {
            if (other.trackId() != trackId) {
                passed |= other.pts() != Packet.NO_TIMESTAMP && time(other, other.pts()) > micros;
            } else if (passed) {
                return other == packet ? ", the first in the file behind the packet with which another track passes that time" : "";
            }
        }
        return "";
    }

    private boolean pictures(int trackId) {
        return tracks.stream().anyMatch(track -> track.id() == trackId && track.kind() == TrackKind.VIDEO);
    }

    /** Returns the last key frame at or before a time, or -1. */
    private int keyAt(List<Packet> sequence, long micros) {
        var last = -1;
        for (var index = 0; index < sequence.size(); index++) {
            var packet = sequence.get(index);
            if (isKey(packet) && time(packet, packet.pts()) <= micros) {
                last = index;
            }
        }
        return last;
    }

    /**
     * Returns whether a packet starts after a time by more than the rounding of a microsecond. A tick is no rounding: in
     * a time base of one picture it is a whole picture.
     */
    private boolean after(Packet packet, long micros) {
        return packet.pts() != Packet.NO_TIMESTAMP && time(packet, packet.pts()) - 1 > micros;
    }

    /**
     * Returns whether some packets of a sequence end at or before a time. One of unknown duration lasts until the next
     * one of the track, but not longer than the usual distance of its packets, since a gap may follow it where a
     * presentation joins parts; the last one is taken to end at once.
     */
    private boolean endsBy(List<Packet> sequence, int from, int to, long micros) {
        var usual = usualDistance(sequence);
        for (var index = from; index < to; index++) {
            var packet = sequence.get(index);
            var next = index + 1 < sequence.size() ? sequence.get(index + 1).pts() : packet.pts();
            var end = packet.duration() != Packet.UNKNOWN_DURATION ? packet.pts() + packet.duration()
                    : Math.clamp(next, packet.pts(), packet.pts() + usual);
            if (time(packet, end) > micros) {
                return false;
            }
        }
        return true;
    }

    /** Returns the median distance of the timestamps of successive packets, or 0. */
    private static long usualDistance(List<Packet> sequence) {
        var distances = new ArrayList<Long>();
        for (var index = 1; index < sequence.size(); index++) {
            distances.add(Math.clamp(sequence.get(index).pts() - sequence.get(index - 1).pts(), 0, 1L << 40));
        }
        distances.sort(null);
        return distances.isEmpty() ? 0 : distances.get(distances.size() / 2);
    }

    /** Returns the times of the key frames, or {@code null} where the place of a seek is ambiguous or there is none. */
    private List<Long> keyTimes(List<Packet> sequence) {
        var times = new ArrayList<Long>();
        for (var packet : sequence) {
            if (packet.pts() < -(1L << 61) || packet.pts() > 1L << 61 || packet.duration() > 1L << 61
                    || isDamaged(packet)) {
                // no timestamp, or one whose sums do not fit a long
                return null;
            }
            if (isKey(packet)) {
                if (!times.isEmpty() && times.getLast() > packet.pts()) {
                    return null;
                }
                times.add(packet.pts());
            }
        }
        return times.isEmpty() ? null : times;
    }

    /** Returns a timestamp of the track of a packet in microseconds, rounded down and held in the range of a long. */
    private long time(Packet packet, long ticks) {
        var timeBase = tracks.stream().filter(track -> track.id() == packet.trackId()).findFirst().orElseThrow()
                .timeBase();
        if (Math.abs(ticks) < 1L << 40 && timeBase.numerator() == 1) {
            return Math.floorDiv(ticks * 1_000_000, timeBase.denominator());
        }
        return BigInteger.valueOf(ticks).multiply(BigInteger.valueOf(timeBase.numerator()))
                .multiply(BigInteger.valueOf(1_000_000)).divide(BigInteger.valueOf(timeBase.denominator()))
                .max(BigInteger.valueOf(Long.MIN_VALUE)).min(BigInteger.valueOf(Long.MAX_VALUE)).longValue();
    }

    private static boolean isKey(Packet packet) {
        return packet.flags().contains(PacketFlag.KEY);
    }

    private static boolean isDamaged(Packet packet) {
        return packet.flags().contains(PacketFlag.CORRUPT);
    }

    /** Returns the last packet a sequence may restart from when it is read from its start: see {@link #continues}. */
    private static int lastStart(List<Packet> sequence) {
        var first = 0;
        while (first < sequence.size() && !isKey(sequence.get(first))) {
            first++;
        }
        if (first == sequence.size()) {
            return 0;
        }
        var last = first;
        for (var index = first; index < sequence.size(); index++) {
            if (isKey(sequence.get(index)) && sequence.get(index).pts() == sequence.get(first).pts()) {
                last = index;
            }
        }
        return last;
    }

    /**
     * Returns a packet of the sequence as it may come first after a seek: with the codec configuration in force there,
     * which a decoder that starts anew needs, when the packet read carries one.
     */
    private Packet restarted(int trackId, List<Packet> sequence, int start, Packet read) {
        var packet = sequence.get(start);
        if (read.sideData().newCodecConfig().isEmpty() || packet.sideData().newCodecConfig().isPresent()) {
            return packet;
        }
        var inForce = tracks.stream().filter(track -> track.id() == trackId).findFirst().flatMap(Track::codecConfig);
        for (var index = 0; index < start; index++) {
            var changed = sequence.get(index).sideData().newCodecConfig();
            inForce = changed.isPresent() ? changed : inForce;
        }
        return inForce.isEmpty() ? packet
                : packet.withSideData(packet.sideData().toBuilder().newCodecConfig(inForce.get()).build());
    }

    /**
     * Returns the bytes of one tick of a track whose packets all are independent and as long as their duration, such
     * as PCM, or -1: a demuxer cuts such samples into packets from the time a seek asks for. The last packet may end
     * inside a sample.
     */
    private static long bytesPerTick(List<Packet> sequence) {
        var rate = -1L;
        for (var packet : sequence) {
            if (!isKey(packet) || packet.duration() <= 0 || packet.pts() == Packet.NO_TIMESTAMP) {
                return -1;
            }
            var own = packet.size() / packet.duration();
            var partial = packet == sequence.getLast() && Math.abs(packet.size() - packet.duration() * rate) < rate;
            if (rate < 0 ? own == 0 || packet.size() % packet.duration() >= own : !partial
                    && packet.size() != packet.duration() * rate) {
                return -1;
            }
            rate = rate < 0 ? own : rate;
        }
        return rate;
    }

    /**
     * Returns the bytes of one tick of a track of a single packet, which may end inside a sample, from the bytes and the
     * ticks a seek left out, or -1 when they do not fit the length of the packet.
     */
    private static long bytesPerTick(Packet whole, List<Packet> read) {
        var ticks = read.getFirst().pts() - whole.pts();
        var skipped = whole.size() - read.stream().mapToLong(Packet::size).sum();
        if (!isKey(whole) || whole.pts() == Packet.NO_TIMESTAMP || ticks <= 0 || skipped <= 0 || skipped % ticks != 0) {
            return bytesPerTick(List.of(whole));
        }
        var rate = skipped / ticks;
        return whole.duration() > 0 && whole.duration() <= whole.size()
                && Math.abs(whole.size() - whole.duration() * rate) < rate ? rate : -1;
    }

    /** Returns whether packets cut otherwise hold the samples of a sequence from the time of the first on. */
    private boolean recut(List<Packet> sequence, List<Packet> read, long rate, boolean ended) {
        var length = sequence.stream().mapToInt(Packet::size).sum();
        var samples = new byte[length];
        var filled = 0;
        for (var packet : sequence) {
            System.arraycopy(packet.data(), 0, samples, filled, packet.size());
            filled += packet.size();
        }
        var first = sequence.getFirst().pts();
        var offset = (read.getFirst().pts() - first) * rate;
        if (offset < 0 || offset > length) {
            return !complete && offset > length;
        }
        var position = (int) offset;
        for (var packet : read) {
            var compared = Math.min(packet.size(), length - position);
            if (compared < packet.size() && complete || packet.pts() != first + position / rate
                    || !Arrays.equals(samples, position, position + compared, packet.data(), 0, compared)) {
                return false;
            }
            position += compared;
            if (compared < packet.size()) {
                return true;
            }
        }
        return !ended || !complete || position == length;
    }

    /** Checks that packets the linear read also gives come in its order, whatever their tracks. */
    private void inOrder(String what, List<Packet> read) {
        if (packets.stream().anyMatch(PacketTrace::isDamaged)) {
            return;
        }
        var position = 0;
        for (var packet : read) {
            var at = position;
            while (at < packets.size() && !same(packets.get(at), packet)) {
                at++;
            }
            if (at < packets.size()) {
                position = at + 1;
            } else if (complete && packets.stream().anyMatch(other -> same(other, packet))) {
                throw new AssertionError(what + " gives " + DemuxDump.packet(packet) + " out of the order of the file"
                        + (pictures(packet.trackId()) ? ", a picture" : "") + ", behind " + packets.subList(
                        packets.indexOf(packets.stream().filter(other -> same(other, packet)).findFirst().orElseThrow()),
                        position).size() + " that follow it there");
            }
        }
    }

    /**
     * Checks that a file read through another source gave these packets.
     *
     * <p>The source appends a track it finds while reading with an identifier of its own, so that such tracks are
     * compared in the order they appear. When a read stopped at the bound of a target, the other must give at least the
     * packets it gave.
     *
     * @param source the source, for the message
     * @param opened the tracks the source listed before the first packet was read
     * @param other what it gave
     * @param late the tracks whose packets the source may leave out when it does not list them
     */
    void sameFrom(String source, List<Track> opened, PacketTrace other, IntPredicate late) {
        var own = byTrack(packets);
        var others = byTrack(other.packets);
        for (var track : opened) {
            same("track " + track.id() + " read from " + source, own.getOrDefault(track.id(), List.of()),
                    others.getOrDefault(track.id(), List.of()), other.complete);
            own.remove(track.id());
            others.remove(track.id());
        }
        if (others.size() < own.size()) {
            own.keySet().removeIf(late::test);
        }
        var rest = own.entrySet().iterator();
        for (var found : others.entrySet()) {
            if (!rest.hasNext()) {
                if (complete) {
                    throw new AssertionError(source + " gives packets of track " + found.getKey()
                            + ", which the file does not");
                }
                return;
            }
            same("track " + found.getKey() + " found in " + source, rest.next().getValue().stream()
                    .map(packet -> packet.withTrackId(found.getKey())).toList(), found.getValue(), other.complete);
        }
        if (other.complete && rest.hasNext()) {
            throw new AssertionError(source + " leaves out track " + rest.next().getKey());
        }
    }

    /**
     * Checks that two reads gave the same packets.
     *
     * @param what the second read, for the message
     * @param expected the packets of the first
     * @param actual the packets of the second
     * @param actualComplete whether the second read reached the end
     */
    private void same(String what, List<Packet> expected, List<Packet> actual, boolean actualComplete) {
        var length = Math.min(expected.size(), actual.size());
        for (var index = 0; index < length; index++) {
            if (!same(expected.get(index), actual.get(index))) {
                throw new AssertionError(what + " gives " + DemuxDump.packet(actual.get(index)) + " as packet " + index
                        + ", not " + DemuxDump.packet(expected.get(index)));
            }
        }
        if (complete && expected.size() < actual.size() || actualComplete && actual.size() < expected.size()) {
            throw new AssertionError(what + " gives " + actual.size() + " packets, not " + expected.size());
        }
    }

    private static boolean same(Packet first, Packet second, boolean contentsOnly) {
        return contentsOnly ? Arrays.equals(first.data(), second.data()) : same(first, second);
    }

    private static boolean same(Packet first, Packet second) {
        return first.trackId() == second.trackId() && first.pts() == second.pts() && first.dts() == second.dts()
                && first.duration() == second.duration() && first.flags().equals(second.flags())
                && Arrays.equals(first.data(), second.data())
                && first.sideData().encryption().equals(second.sideData().encryption())
                && (first.sideData().isEmpty() && second.sideData().isEmpty()
                || DemuxDump.packet(first).equals(DemuxDump.packet(second)));
    }

    /**
     * {@return the packets of each track, in order}
     *
     * @param packets the packets
     */
    static Map<Integer, List<Packet>> byTrack(List<Packet> packets) {
        var tracks = new LinkedHashMap<Integer, List<Packet>>();
        for (var packet : packets) {
            tracks.computeIfAbsent(packet.trackId(), ignored -> new ArrayList<>()).add(packet);
        }
        return tracks;
    }

    /**
     * Returns a time before every packet, or {@code null} when a packet has no timestamp or the time does not fit.
     */
    private Long beforeFirst() {
        if (packets.isEmpty() || !complete) {
            // a packet past the bound may start before those read
            return null;
        }
        BigInteger first = null;
        for (var packet : packets) {
            var track = tracks.stream().filter(candidate -> candidate.id() == packet.trackId()).findFirst();
            if (packet.pts() == Packet.NO_TIMESTAMP || track.isEmpty()) {
                return null;
            }
            var timeBase = track.get().timeBase();
            var micros = BigInteger.valueOf(packet.pts()).multiply(BigInteger.valueOf(timeBase.numerator()))
                    .multiply(BigInteger.valueOf(1_000_000)).divide(BigInteger.valueOf(timeBase.denominator()));
            first = first == null ? micros : first.min(micros);
        }
        var before = first.subtract(BigInteger.TWO);
        return before.bitLength() < Long.SIZE - 1 ? before.longValue() : null;
    }
}

package com.github.auties00.smalt.testkit.fuzz;

import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.testkit.container.DemuxDump;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.PacketFlag;
import com.github.auties00.smalt.track.Track;

import java.io.IOException;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The packets one read of a container gave from its start, which every other way of reading it must give again.
 *
 * <p>The checks hold for every input a demuxer reads without a failure, valid or not: a demuxer that accepts a file
 * describes one sequence of packets, and a {@linkplain Demuxer#seek seek} or another kind of source only chooses where
 * the sequence starts. They compare contents and never where a seek lands, except before the first packet, since the
 * last key frame before a time is ambiguous when a hostile file repeats or reverses its timestamps. A difference is an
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
                "stream-lacks-late-track", "stream-numbers-late-tracks").forEach(FuzzDifferences::require);
    }

    /** The packets compared after a seek. */
    private static final int SEEK_PACKETS = 64;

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
    void checkSeeks(FuzzRun run, Demuxer demuxer, byte[] data) throws IOException, MediaException,
            InterruptedException {
        if (!demuxer.isSeekable()) {
            return;
        }
        var start = beforeFirst();
        var end = demuxer.durationMicros();
        seek(run, demuxer, start == null ? 0 : start, start != null);
        if (end > 0) {
            seek(run, demuxer, end / 2, false);
            seek(run, demuxer, Integer.toUnsignedLong(Arrays.hashCode(data)) % end, false);
            seek(run, demuxer, start == null ? 0 : start, start != null);
        }
    }

    private void seek(FuzzRun run, Demuxer demuxer, long micros, boolean first) throws IOException, MediaException,
            InterruptedException {
        demuxer.seek(micros);
        var read = new ArrayList<Packet>();
        var ended = read(run, demuxer, read, first ? packets.size() + 1 : SEEK_PACKETS);
        var what = "the seek to " + micros;
        var tracksRead = byTrack(read);
        for (var entry : tracksRead.entrySet()) {
            continues(what, entry.getKey(), entry.getValue(), ended, first);
        }
        if (first) {
            // a track without a key frame has no packet that decoding can start from
            var expected = byTrack(packets);
            expected.values().removeIf(sequence -> sequence.stream().noneMatch(PacketTrace::isKey));
            if (!ended || !tracksRead.keySet().containsAll(expected.keySet())) {
                throw new AssertionError(what + ", before every packet, gives " + read.size() + " packets of the tracks "
                        + tracksRead.keySet() + (ended ? "" : " and goes on") + "; the linear read gives "
                        + packets.size() + ", with key frames in the tracks " + expected.keySet());
            }
        }
        inOrder(what, read);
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
    private void continues(String what, int trackId, List<Packet> read, boolean ended, boolean first) {
        var sequence = byTrack(packets).getOrDefault(trackId, List.of());
        var found = false;
        var last = first && !sequence.isEmpty() ? lastStart(sequence) : sequence.size() - 1;
        var damaged = sequence.stream().anyMatch(PacketTrace::isDamaged);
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
                    && (!ended || !complete || start + length == sequence.size())) {
                return;
            }
        }
        if (!found && !complete) {
            // the seek passed the packets the target read
            return;
        }
        var rate = bytesPerTick(sequence);
        if (rate > 0 && recut(sequence, read, rate, ended)) {
            return;
        }
        throw new AssertionError(what + " gives packets of track " + trackId + " that are not a part of its sequence: "
                + read.size() + " packets from " + DemuxDump.packet(read.getFirst()) + (found ? ", which the linear"
                + " read continues otherwise" : ", which the linear read does not give") + " (" + sequence.size()
                + " packets, complete " + complete + ", ended after the seek " + ended + ")");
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
     * as PCM, or -1: a demuxer cuts such samples into packets from the time a seek asks for.
     */
    private static long bytesPerTick(List<Packet> sequence) {
        var rate = -1L;
        for (var packet : sequence) {
            if (!packet.flags().contains(PacketFlag.KEY) || packet.duration() <= 0 || packet.pts() == Packet.NO_TIMESTAMP
                    || packet.size() % packet.duration() != 0 || rate >= 0 && packet.size() / packet.duration() != rate) {
                return -1;
            }
            rate = packet.size() / packet.duration();
        }
        return rate;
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
                throw new AssertionError(what + " gives " + DemuxDump.packet(packet) + " out of the order of the file");
            }
        }
    }

    /**
     * Checks that a file read through another source gave these packets.
     *
     * <p>A stream read once may not know a track that a file does, such as one that a later program map adds, and
     * leaves out its packets. It appends a track it finds while reading with an identifier of its own, so that such
     * tracks are compared in the order they appear.
     *
     * @param source the source, for the message
     * @param opened the tracks the source listed before the first packet was read
     * @param other what it gave
     */
    void sameFrom(String source, List<Track> opened, PacketTrace other) {
        if (!complete || !other.complete) {
            return;
        }
        var own = byTrack(packets);
        var others = byTrack(other.packets);
        for (var track : opened) {
            same("track " + track.id() + " read from " + source, own.getOrDefault(track.id(), List.of()),
                    others.getOrDefault(track.id(), List.of()));
            own.remove(track.id());
            others.remove(track.id());
        }
        var rest = own.entrySet().iterator();
        for (var found : others.entrySet()) {
            if (!rest.hasNext()) {
                throw new AssertionError(source + " gives packets of track " + found.getKey()
                        + ", which the file does not");
            }
            var expected = rest.next();
            same("track " + found.getKey() + " found in " + source, expected.getValue().stream()
                    .map(packet -> packet.withTrackId(found.getKey())).toList(), found.getValue());
        }
    }

    /**
     * Checks that two reads gave the same packets.
     *
     * @param what the second read, for the message
     * @param expected the packets of the first
     * @param actual the packets of the second
     */
    private static void same(String what, List<Packet> expected, List<Packet> actual) {
        var length = Math.min(expected.size(), actual.size());
        for (var index = 0; index < length; index++) {
            if (!same(expected.get(index), actual.get(index))) {
                throw new AssertionError(what + " gives " + DemuxDump.packet(actual.get(index)) + " as packet " + index
                        + ", not " + DemuxDump.packet(expected.get(index)));
            }
        }
        if (expected.size() != actual.size()) {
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

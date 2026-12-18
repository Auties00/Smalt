package com.github.auties00.smalt.container.hls;

import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.io.Backlog;
import com.github.auties00.smalt.internal.io.ReaderCalls;
import com.github.auties00.smalt.internal.io.ReaderState;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.PacketSideData;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackDisposition;
import com.github.auties00.smalt.track.TrackKind;
import com.github.auties00.smalt.track.VideoTrack;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads the sections of an HLS media playlist, the runs of segments between two discontinuities or two
 * initialization sections (RFC 8216 clauses 4.3.2.3 and 4.3.2.5), one after the other as one stream.
 *
 * <p>Every section given to the constructor has its own demuxer, all opened before the first is read, so
 * {@link #tracks()} is complete from the start. The tracks of the first section are the stream's; a track of a later
 * section continues the first track of an earlier section of the same kind and codec that no other track of its
 * section continues, and any other track is appended. A continued track keeps the description of the section that
 * introduced it, but for its duration, which is unknown: its packets are rescaled to its time base, and the first
 * packet a section gives it carries the section's codec configuration as {@link PacketSideData#newCodecConfig()} when
 * it differs from the configuration in force, which after a {@link #seek(long)} is the track's own.
 *
 * <p>The sections are placed on the stream's timeline by {@link #targets(long[])}: a section's timestamps are moved
 * so that its earliest presentation time falls on its target, and the sections of one discontinuity sequence number
 * share the move of the first of them, whose timestamps they continue. A section's earliest presentation time is
 * measured on its first packets, read ahead when the section is reached. The independent packets of an audio or
 * data track that start at or after the target of the next section, when that section starts another
 * discontinuity sequence number and continues the track, are left out, so that the track's timestamps keep
 * increasing; the frames of a video track are all kept.
 *
 * <p>A live demuxer, for a followed live playlist, grows: {@link #append(SectionReader, long)} adds the sections of
 * the segments a reload lists after those given so far, each with its offset, and {@link #read()} returns {@code null}
 * once the sections given so far are read. An appended section's tracks continue the stream's tracks of
 * the same kind and codec, and its other tracks are left out; a packet that does not come after the last packet of
 * its track (a frame read before from a partial segment, a cue repeated in the next segment) is left out. A section is
 * closed once it is read. A live demuxer cannot seek and its duration is unknown.
 *
 * <p>Instances are not thread-safe.
 */
final class DiscontinuityDemuxer implements Demuxer {
    /**
     * The fewest packets read ahead of a section once every track has one: a video track's first packets in
     * decoding order hold its earliest presentation time among them when frames are reordered.
     */
    private static final int MIN_LOOKAHEAD = 16;

    /**
     * The most packets read ahead of a section.
     */
    private static final int MAX_LOOKAHEAD = 256;

    /**
     * The most bytes read ahead of a section.
     */
    private static final long MAX_LOOKAHEAD_BYTES = 8L << 20;

    /**
     * How far, in microseconds, the packets of a section may run past the start the playlist gives the next one: a
     * seek that lands this close to the start of a section starts in the section before, so that the frames of the
     * earlier section still shown at the target are read.
     */
    private static final long SEEK_OVERLAP_MICROS = 250_000;

    /**
     * A start not yet measured, or an offset not placed.
     */
    private static final long UNMEASURED = Long.MIN_VALUE;

    /**
     * One section of the playlist.
     *
     * @param demuxer the demuxer of its segments, closed with this demuxer
     * @param resources what is closed after the demuxer
     * @param discontinuity the discontinuity sequence number of its segments
     * @param positionMicros the time of its first segment on the playlist's timeline
     */
    record Section(Demuxer demuxer, List<MediaSource> resources, long discontinuity, long positionMicros) {
        /**
         * Copies the resources.
         */
        Section {
            resources = List.copyOf(resources);
        }
    }

    /**
     * The sections, in playlist order; {@code null} for a section of a live demuxer closed once read.
     */
    private final List<SectionReader> sections = new ArrayList<>();

    /**
     * Whether the demuxer grows as a live playlist does.
     */
    private final boolean live;

    /**
     * The first section, which a live demuxer closes and drops once it was read.
     */
    private final SectionReader first;

    /**
     * The format of the first section.
     */
    private final ContainerFormat format;

    /**
     * The format name of the first section.
     */
    private final String formatName;

    /**
     * The metadata of the first section.
     */
    private final Map<String, String> metadata;

    /**
     * The tracks, numbered from one.
     */
    private final List<Track> tracks = new ArrayList<>();

    /**
     * The metadata of each track, from the section that introduced it, by identifier less one.
     */
    private final List<Map<String, String>> trackMetadata = new ArrayList<>();

    /**
     * The dispositions of each track, from the section that introduced it, by identifier less one.
     */
    private final List<Set<TrackDisposition>> trackDispositions = new ArrayList<>();

    /**
     * The payloads of the packets of a data track at its last time, the last one first.
     *
     * @param data the payload
     * @param before the ones before it, or {@code null} for none
     */
    private record Payloads(byte[] data, Payloads before) {
    }

    /**
     * What changes while the demuxer reads, beside its sections.
     */
    private static final class State implements ReaderState<State> {
        /**
         * The section being read.
         */
        private int index;

        /**
         * Whether the section being read has been prepared.
         */
        private boolean entered;

        /**
         * The codec configuration a reader of each track has last been given, by identifier less one; {@code null}
         * for none.
         */
        private final byte[][] current;

        /**
         * The configuration the next packet of each track carries, by identifier less one, or {@code null}.
         */
        private final byte[][] pending;

        /**
         * Whether the packets of each track in the section being read are in the track's time base already, by
         * identifier less one.
         */
        private final boolean[] sameTimeBase;

        /**
         * The decoding time, in the track's time base, of the last packet returned of each track of a live demuxer, by
         * identifier less one; {@link Packet#NO_TIMESTAMP} before the first.
         */
        private final long[] lastTimes;

        /**
         * The discontinuity sequence number of the section of the last packet returned of each track of a live demuxer,
         * by identifier less one.
         */
        private final long[] lastNumbers;

        /**
         * The payloads of the packets of each data track of a live demuxer returned at its last decoding time, by
         * identifier less one.
         */
        private final Payloads[] lastPayloads;

        private State(int count) {
            current = new byte[count][];
            pending = new byte[count][];
            sameTimeBase = new boolean[count];
            lastTimes = new long[count];
            lastNumbers = new long[count];
            lastPayloads = new Payloads[count];
        }

        @Override
        public void copyFrom(State from) {
            index = from.index;
            entered = from.entered;
            System.arraycopy(from.current, 0, current, 0, current.length);
            System.arraycopy(from.pending, 0, pending, 0, pending.length);
            System.arraycopy(from.sameTimeBase, 0, sameTimeBase, 0, sameTimeBase.length);
            System.arraycopy(from.lastTimes, 0, lastTimes, 0, lastTimes.length);
            System.arraycopy(from.lastNumbers, 0, lastNumbers, 0, lastNumbers.length);
            System.arraycopy(from.lastPayloads, 0, lastPayloads, 0, lastPayloads.length);
        }
    }

    /**
     * A section with the packets read ahead of it and its place on the timeline. Its calls are taken back on their own,
     * so that a seek saves only the sections it touches.
     */
    static final class SectionReader {
        private final Section section;

        /**
         * The track of each of the section's demuxer, by its identifier there.
         */
        private final Map<Integer, Track> innerTracks = new HashMap<>();

        /**
         * The identifier of each track outside, by its identifier in the section's demuxer.
         */
        private final Map<Integer, Integer> outerIds = new HashMap<>();

        private final ReaderCalls<SectionState> calls = new ReaderCalls<>(SectionState::new);

        private final SectionState state = calls.state();

        /**
         * The first section with the same discontinuity number, which shares its offset.
         */
        private SectionReader leader = this;

        /**
         * The earliest time of the section's packets, in its own time, or {@link #UNMEASURED}.
         */
        private long start = UNMEASURED;

        /**
         * Where the section starts on the timeline in microseconds, for a leader after the first.
         */
        private long target;

        /**
         * The offset {@link #append(SectionReader, long)} gave the section, or {@link #UNMEASURED}.
         */
        private long placed = UNMEASURED;

        private SectionReader(Section section) {
            this.section = section;
            for (var track : section.demuxer().tracks()) {
                innerTracks.put(track.id(), track);
            }
        }

        private Packet read() throws IOException, MediaException, InterruptedException {
            return calls.call(() -> {
                state.pristine = false;
                var packet = state.lookahead.poll();
                return packet != null ? packet : section.demuxer().read();
            });
        }

        private void seek(long micros) throws IOException, MediaException, InterruptedException {
            calls.seek(() -> {
                state.lookahead.clear();
                state.pristine = false;
                state.rewind = false;
                section.demuxer().seek(micros);
            });
        }

        /**
         * Goes back to the start of the section if a seek before it asked for that.
         */
        private void rewind() throws IOException, MediaException, InterruptedException {
            if (state.rewind) {
                seek(startMicros());
            }
        }

        private void rewindLater() {
            calls.move(() -> state.rewind |= !state.pristine);
        }

        /**
         * Returns the earliest time of the section's packets in microseconds, in the time of the section, reading
         * packets ahead the first time it is needed.
         *
         * <p>The packets read ahead stay, whatever becomes of the call they are read for: they are what the section
         * returns next.
         */
        long startMicros() throws IOException, MediaException, InterruptedException {
            if (start == UNMEASURED) {
                ReaderCalls.apart(() -> calls.run(this::measure));
            }
            return start;
        }

        private void measure() throws IOException, MediaException, InterruptedException {
            var seen = new HashSet<Integer>();
            var earliest = Long.MAX_VALUE;
            var bytes = 0L;
            // an interrupted measurement left its packets
            for (var packet : state.lookahead) {
                earliest = Math.min(earliest, note(packet, seen));
                bytes += packet.data().length;
            }
            while (state.lookahead.size() < MAX_LOOKAHEAD && bytes < MAX_LOOKAHEAD_BYTES
                    && (seen.size() < innerTracks.size() || state.lookahead.size() < MIN_LOOKAHEAD)) {
                var packet = section.demuxer().read();
                if (packet == null) {
                    break;
                }
                state.lookahead.add(packet);
                calls.progress();
                bytes += packet.data().length;
                earliest = Math.min(earliest, note(packet, seen));
            }
            start = earliest == Long.MAX_VALUE ? 0 : earliest;
        }

        private long note(Packet packet, Set<Integer> seen) throws MediaException.Malformed {
            var track = innerTracks.get(packet.trackId());
            if (track == null) {
                return Long.MAX_VALUE;
            }
            seen.add(packet.trackId());
            var time = packet.pts() != Packet.NO_TIMESTAMP ? packet.pts() : packet.dts();
            return time == Packet.NO_TIMESTAMP ? Long.MAX_VALUE : micros(track.timeBase(), time);
        }

        /**
         * {@return whether a packet read ahead at the start of the section has a time}
         */
        boolean isTimed() throws IOException, MediaException, InterruptedException {
            startMicros();
            for (var packet : state.lookahead) {
                if (packet.pts() != Packet.NO_TIMESTAMP || packet.dts() != Packet.NO_TIMESTAMP) {
                    return true;
                }
            }
            return false;
        }

        /**
         * Closes the demuxer and the sources of the section.
         */
        void close() {
            DiscontinuityDemuxer.close(List.of(this));
        }
    }

    /**
     * What changes in a section while it is read.
     */
    private static final class SectionState implements ReaderState<SectionState> {
        /**
         * The packets read to measure the section and not returned yet.
         */
        private final Backlog<Packet> lookahead = new Backlog<>();

        /**
         * Whether no packet of the section was returned or passed over yet.
         */
        private boolean pristine = true;

        /**
         * Whether the section must be read from its start again when it is entered.
         */
        private boolean rewind;

        @Override
        public void copyFrom(SectionState from) {
            lookahead.copyFrom(from.lookahead);
            pristine = from.pristine;
            rewind = from.rewind;
        }
    }

    /**
     * Runs the calls of this demuxer, which an interrupt leaves as it was.
     */
    private final ReaderCalls<State> calls;

    /**
     * The state {@link #calls} saves.
     */
    private final State state;

    /**
     * Joins the sections of a playlist that ends and matches their tracks.
     *
     * @param sections the sections, in playlist order, at least one
     * @throws IllegalArgumentException if there is no section
     */
    DiscontinuityDemuxer(List<Section> sections) {
        this(sections, false);
    }

    /**
     * Joins the sections of a playlist and matches their tracks.
     *
     * @param sections the sections, in playlist order, at least one
     * @param live whether the playlist is followed live: sections are appended as it grows
     * @throws IllegalArgumentException if there is no section
     */
    DiscontinuityDemuxer(List<Section> sections, boolean live) {
        if (sections.isEmpty()) {
            throw new IllegalArgumentException("no section");
        }
        this.live = live;
        var count = sections.size();
        var counts = new ArrayList<Integer>();
        for (var position = 0; position < count; position++) {
            var section = sections.get(position);
            var reader = new SectionReader(section);
            for (var earlier = 0; earlier < position; earlier++) {
                if (sections.get(earlier).discontinuity() == section.discontinuity()) {
                    reader.leader = this.sections.get(earlier);
                    break;
                }
            }
            this.sections.add(reader);
            var taken = new HashSet<Integer>();
            for (var track : section.demuxer().tracks()) {
                var outer = position == 0 ? -1 : match(track, taken);
                if (outer < 0) {
                    outer = tracks.size();
                    tracks.add(renumber(track, outer + 1));
                    trackMetadata.add(Map.copyOf(section.demuxer().trackMetadata(track.id())));
                    trackDispositions.add(Set.copyOf(section.demuxer().trackDisposition(track.id())));
                    counts.add(0);
                }
                taken.add(outer);
                reader.outerIds.put(track.id(), outer + 1);
                counts.set(outer, counts.get(outer) + 1);
            }
        }
        this.first = this.sections.getFirst();
        var opening = first.section.demuxer();
        this.format = opening.format();
        this.formatName = opening.formatName();
        this.metadata = Map.copyOf(opening.metadata());
        this.calls = new ReaderCalls<>(() -> new State(tracks.size()));
        this.state = calls.state();
        Arrays.fill(state.lastTimes, Packet.NO_TIMESTAMP);
        for (var track = 0; track < tracks.size(); track++) {
            if (live || counts.get(track) > 1) {
                // the duration the introducing section declares ends where the next section continues the track
                tracks.set(track, withoutDuration(tracks.get(track)));
            }
            state.current[track] = tracks.get(track).codecConfig().orElse(null);
        }
    }

    /**
     * Returns the first track of the stream of a track's kind and codec that no other track of its section
     * continues.
     *
     * @param track a track of a section
     * @param taken the stream tracks the other tracks of the section continue, by identifier less one
     * @return the stream track's identifier less one, or -1 when none matches
     */
    private int match(Track track, Set<Integer> taken) {
        for (var candidate = 0; candidate < tracks.size(); candidate++) {
            var known = tracks.get(candidate);
            if (!taken.contains(candidate) && known.kind() == track.kind() && known.codec() == track.codec()) {
                return candidate;
            }
        }
        return -1;
    }

    /**
     * Opens the reader of a section for {@link #append}, so that it can be measured before the demuxer changes.
     *
     * @param section the section to open
     * @return the reader
     */
    static SectionReader prepare(Section section) {
        return new SectionReader(section);
    }

    /**
     * Adds a section of a followed live playlist after the last one, at a place of its own on the timeline. A track of
     * the section that matches none of the tracks of the first sections is dropped.
     *
     * @param reader the section, whose start is measured
     * @param offsetMicros what is added to the times of the section, in microseconds
     */
    void append(SectionReader reader, long offsetMicros) {
        if (!live) {
            throw new IllegalStateException("not a live demuxer");
        }
        if (reader.start == UNMEASURED) {
            throw new IllegalArgumentException("a section not measured yet");
        }
        sections.add(reader);
        var taken = new HashSet<Integer>();
        for (var track : reader.section.demuxer().tracks()) {
            var outer = match(track, taken);
            if (outer >= 0) {
                taken.add(outer);
                reader.outerIds.put(track.id(), outer + 1);
            }
        }
        reader.placed = offsetMicros;
        reader.target = saturatedAdd(reader.start, offsetMicros);
    }

    /**
     * Places the sections on the stream's timeline. Called once, before the first packet is read.
     *
     * @param sectionTargets the time on the stream's timeline of the earliest presentation time of each section
     * that is the first of its discontinuity sequence number, in microseconds; the values of the other sections,
     * and of the sections of the first section's number, are ignored
     * @throws IllegalArgumentException if there is not one target per section
     */
    void targets(long[] sectionTargets) {
        if (sectionTargets.length != sections.size()) {
            throw new IllegalArgumentException("one target per section");
        }
        for (var position = 0; position < sections.size(); position++) {
            var reader = sections.get(position);
            reader.target = reader.leader == first ? 0 : sectionTargets[sections.indexOf(reader.leader)];
        }
    }

    /**
     * Returns the earliest presentation time of a section on its own timeline, measured on its first packets.
     *
     * @param section the section index
     * @return the time in microseconds, zero for a section whose first packets carry no timestamp
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the section is corrupt
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    long startMicros(int section) throws IOException, MediaException, InterruptedException {
        return sections.get(section).startMicros();
    }

    /**
     * Returns the time added to a section's timestamps.
     *
     * @param section the section index
     * @return the offset in microseconds
     */
    long offsetMicros(int section) throws IOException, MediaException, InterruptedException {
        var reader = sections.get(section);
        if (reader.placed != UNMEASURED) {
            return reader.placed;
        }
        if (reader.leader == first) {
            return 0;
        }
        return reader.leader.target - reader.leader.startMicros();
    }

    /**
     * Converts a time to microseconds.
     *
     * @param timeBase the time base of the value
     * @param value the time, in units of {@code timeBase}
     * @return the microseconds
     * @throws MediaException.Malformed if the time does not fit in a {@code long}
     */
    private static long micros(Rational timeBase, long value) throws MediaException.Malformed {
        try {
            return timeBase.toMicros(value);
        } catch (ArithmeticException exception) {
            throw new MediaException.Malformed("an HLS segment timestamp beyond 63 bits of microseconds");
        }
    }

    /**
     * Adds two times, saturating at the ends of the {@code long} range.
     *
     * @param left a time
     * @param right a time
     * @return the sum
     */
    private static long saturatedAdd(long left, long right) {
        var sum = left + right;
        return ((left ^ sum) & (right ^ sum)) < 0 ? (left < 0 ? Long.MIN_VALUE : Long.MAX_VALUE) : sum;
    }

    /**
     * Returns a track under another identifier.
     *
     * @param track the track to number
     * @param id the identifier
     * @return the track
     */
    private static Track renumber(Track track, int id) {
        return switch (track) {
            case VideoTrack video -> video.toBuilder().id(id).build();
            case AudioTrack audio -> audio.toBuilder().id(id).build();
            case DataTrack data -> data.toBuilder().id(id).build();
        };
    }

    /**
     * Returns a track of unknown duration.
     *
     * @param track the track whose duration is dropped
     * @return the track
     */
    private static Track withoutDuration(Track track) {
        return switch (track) {
            case VideoTrack video -> video.toBuilder().duration(Track.UNKNOWN_DURATION).build();
            case AudioTrack audio -> audio.toBuilder().duration(Track.UNKNOWN_DURATION).build();
            case DataTrack data -> data.toBuilder().duration(Track.UNKNOWN_DURATION).build();
        };
    }

    /**
     * Prepares the section being read: moves its demuxer back to its start when it was read before, measures its
     * start, and queues the codec configuration its first packets carry.
     */
    private void enter() throws IOException, MediaException, InterruptedException {
        var reader = sections.get(state.index);
        reader.rewind();
        reader.startMicros();
        offsetMicros(state.index);
        // nothing waits from here on
        state.entered = true;
        queueConfigs(state.index);
    }

    /**
     * Queues the codec configuration of a section's tracks for their first packets, where it differs from the one
     * a reader holds, and notes which of them keep their track's time base.
     *
     * @param section the section index
     */
    private void queueConfigs(int section) {
        var reader = sections.get(section);
        for (var entry : reader.outerIds.entrySet()) {
            var outer = entry.getValue() - 1;
            var track = reader.innerTracks.get(entry.getKey());
            state.sameTimeBase[outer] = track.timeBase().reduce().equals(tracks.get(outer).timeBase().reduce());
            var config = track.codecConfig().orElse(null);
            state.pending[outer] = null;
            if (config != null && !Arrays.equals(config, state.current[outer])) {
                state.pending[outer] = config;
            }
        }
    }

    @Override
    public ContainerFormat format() {
        return format;
    }

    @Override
    public String formatName() {
        return formatName;
    }

    @Override
    public List<Track> tracks() {
        return List.copyOf(tracks);
    }

    @Override
    public Map<String, String> metadata() {
        return metadata;
    }

    @Override
    public Map<String, String> trackMetadata(int trackId) {
        if (trackId < 1 || trackId > tracks.size()) {
            return Map.of();
        }
        return trackMetadata.get(trackId - 1);
    }

    @Override
    public Set<TrackDisposition> trackDisposition(int trackId) {
        if (trackId < 1 || trackId > tracks.size()) {
            return Set.of();
        }
        return trackDispositions.get(trackId - 1);
    }

    /**
     * {@inheritDoc}
     *
     * <p>The duration is the end of the last section on the stream's timeline, or -1 when its demuxer reports none
     * or the demuxer is live.
     *
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public long durationMicros() throws IOException, MediaException, InterruptedException {
        if (live) {
            return -1;
        }
        var last = sections.size() - 1;
        var inner = sections.get(last).section.demuxer().durationMicros();
        return inner < 0 ? -1 : inner + offsetMicros(last);
    }

    @Override
    public Packet read() throws IOException, MediaException, InterruptedException {
        return calls.call(this::readNext);
    }

    private Packet readNext() throws IOException, MediaException, InterruptedException {
        while (state.index < sections.size()) {
            if (!state.entered) {
                enter();
            }
            // only the read of the section waits: the sections entered and the packets dropped before it stay so
            calls.progress();
            var packet = sections.get(state.index).read();
            if (packet == null) {
                if (live) {
                    release(state.index);
                }
                state.index++;
                state.entered = false;
                calls.progress();
                continue;
            }
            var outer = sections.get(state.index).outerIds.get(packet.trackId());
            if (outer == null || overruns(packet, outer) || live && repeats(packet, outer)) {
                continue;
            }
            return move(packet, outer);
        }
        return null;
    }

    /**
     * Closes a section of a live demuxer once it has been read.
     *
     * @param section the section index
     */
    private void release(int section) {
        sections.set(section, null).close();
    }

    /**
     * Returns whether a packet of a live demuxer does not come after the last packet returned of its track on the
     * same timeline, that of one discontinuity sequence number: a frame read before, from a partial segment of the
     * segment that holds it too, or a cue a segment repeats from the one before. A data track's packet at the
     * decoding time of the last one is kept unless it has the payload of a packet returned at that time.
     *
     * @param packet a packet of the section being read
     * @param outer the identifier of its track
     * @return {@code true} to leave the packet out
     */
    private boolean repeats(Packet packet, int outer) throws IOException, MediaException, InterruptedException {
        var time = packet.dts() != Packet.NO_TIMESTAMP ? packet.dts() : packet.pts();
        if (time == Packet.NO_TIMESTAMP) {
            return false;
        }
        var track = outer - 1;
        var moved = outerTime(packet, outer, time);
        var number = sections.get(state.index).section.discontinuity();
        var last = state.lastNumbers[track] == number ? state.lastTimes[track] : Packet.NO_TIMESTAMP;
        if (last != Packet.NO_TIMESTAMP) {
            if (moved < last) {
                return true;
            }
            if (moved == last) {
                if (tracks.get(track).kind() != TrackKind.DATA) {
                    return true;
                }
                for (var payload = state.lastPayloads[track]; payload != null; payload = payload.before()) {
                    if (Arrays.equals(payload.data(), packet.data())) {
                        return true;
                    }
                }
            }
        }
        if (moved != last) {
            state.lastPayloads[track] = null;
        }
        state.lastTimes[track] = moved;
        state.lastNumbers[track] = number;
        if (tracks.get(track).kind() == TrackKind.DATA) {
            state.lastPayloads[track] = new Payloads(packet.data(), state.lastPayloads[track]);
        }
        return false;
    }

    /**
     * Returns whether a packet of the section being read is an independent audio or data packet that starts at or
     * after the start of the next discontinuity, which continues its track: the encoder padding that runs past the
     * duration the playlist gives a section, which would otherwise overlap the next section's first packets.
     *
     * @param packet a packet of the section being read
     * @param outer the identifier of its track
     * @return {@code true} to leave the packet out
     */
    private boolean overruns(Packet packet, int outer) throws IOException, MediaException, InterruptedException {
        var next = state.index + 1;
        if (next >= sections.size()) {
            return false;
        }
        var following = sections.get(next);
        if (following.leader != following || !following.outerIds.containsValue(outer)
                || following.section.discontinuity() == sections.get(state.index).section.discontinuity()
                || !packet.keyframe() || packet.pts() == Packet.NO_TIMESTAMP
                || tracks.get(outer - 1).kind() == TrackKind.VIDEO) {
            return false;
        }
        var time = micros(sections.get(state.index).innerTracks.get(packet.trackId()).timeBase(), packet.pts());
        return time + offsetMicros(state.index) >= following.target;
    }

    /**
     * Returns a timestamp of a packet of the section being read on the stream's timeline, in its track's time base.
     *
     * @param packet a packet of the section being read
     * @param outer the identifier of its track
     * @param time the timestamp, in the time base of the section's track
     * @return the moved timestamp
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if it does not fit in a {@code long}
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    private long outerTime(Packet packet, int outer, long time) throws IOException, MediaException,
            InterruptedException {
        var from = sections.get(state.index).innerTracks.get(packet.trackId()).timeBase();
        var to = tracks.get(outer - 1).timeBase();
        try {
            return Math.addExact(state.sameTimeBase[outer - 1] ? time : from.rescale(time, to),
                    Rational.MICROSECONDS.rescale(offsetMicros(state.index), to));
        } catch (ArithmeticException exception) {
            throw new MediaException.Malformed("an HLS segment timestamp beyond 63 bits");
        }
    }

    /**
     * Moves a packet of the section being read onto the stream's timeline and its track.
     *
     * @param packet a packet of the section being read
     * @param outer the identifier of its track
     * @return the moved packet
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if a timestamp does not fit in a {@code long}
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    private Packet move(Packet packet, int outer) throws IOException, MediaException, InterruptedException {
        var from = sections.get(state.index).innerTracks.get(packet.trackId()).timeBase();
        var to = tracks.get(outer - 1).timeBase();
        var same = state.sameTimeBase[outer - 1];
        var sideData = packet.sideData();
        try {
            var pts = packet.pts() == Packet.NO_TIMESTAMP ? Packet.NO_TIMESTAMP
                    : outerTime(packet, outer, packet.pts());
            var dts = packet.dts() == Packet.NO_TIMESTAMP ? Packet.NO_TIMESTAMP
                    : outerTime(packet, outer, packet.dts());
            var duration = same || packet.duration() <= 0 ? packet.duration() : from.rescale(packet.duration(), to);
            if (!same && (sideData.discardStart() > 0 || sideData.discardEnd() > 0)) {
                sideData = sideData.toBuilder().discard(from.rescale(sideData.discardStart(), to),
                        from.rescale(sideData.discardEnd(), to)).build();
            }
            var own = sideData.newCodecConfig().orElse(null);
            if (own != null) {
                state.current[outer - 1] = own;
                state.pending[outer - 1] = null;
            } else if (state.pending[outer - 1] != null) {
                sideData = sideData.toBuilder().newCodecConfig(state.pending[outer - 1]).build();
                state.current[outer - 1] = state.pending[outer - 1];
                state.pending[outer - 1] = null;
            }
            return new Packet(outer, packet.data(), pts, dts, duration, packet.flags(), sideData);
        } catch (ArithmeticException exception) {
            throw new MediaException.Malformed("an HLS segment timestamp beyond 63 bits");
        }
    }

    @Override
    public boolean isSeekable() {
        if (live) {
            return false;
        }
        for (var section : sections) {
            if (!section.section.demuxer().isSeekable()) {
                return false;
            }
        }
        return true;
    }

    /**
     * {@inheritDoc}
     *
     * <p>The section seeked into is the last one whose first segment starts, on the playlist's timeline placed by
     * the targets, at least {@value #SEEK_OVERLAP_MICROS} microseconds before the requested time; the sections after
     * it are read from their start.
     *
     * @throws UnsupportedOperationException if the demuxer is live
     * @throws IOException if reading the source fails
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public void seek(long micros) throws IOException, MediaException, InterruptedException {
        if (live) {
            throw new UnsupportedOperationException("a followed live playlist cannot seek");
        }
        calls.seek(() -> seekTo(micros));
    }

    private void seekTo(long micros) throws IOException, MediaException, InterruptedException {
        var target = 0;
        for (var position = 1; position < sections.size(); position++) {
            if (approximateStart(position) <= micros - SEEK_OVERLAP_MICROS) {
                target = position;
            }
        }
        var offset = offsetMicros(target);
        for (var position = target + 1; position < sections.size(); position++) {
            sections.get(position).rewindLater();
        }
        sections.get(target).seek(micros - offset);
        for (var track = 0; track < tracks.size(); track++) {
            state.current[track] = tracks.get(track).codecConfig().orElse(null);
            state.pending[track] = null;
        }
        state.index = target;
        state.entered = true;
        queueConfigs(target);
    }

    /**
     * Returns where a section starts on the stream's timeline: its target, or the target of the first section of
     * its discontinuity sequence number moved by the playlist time between them.
     *
     * @param section the section index
     * @return the time in microseconds
     */
    private long approximateStart(int section) throws IOException, MediaException, InterruptedException {
        var reader = sections.get(section);
        var leader = reader.leader;
        var base = leader == first ? leader.startMicros() : leader.target;
        return base + reader.section.positionMicros() - leader.section.positionMicros();
    }

    @Override
    public void close() {
        close(sections);
    }

    /**
     * Closes sections, then throws the first failure.
     *
     * @param closing the sections, {@code null} for one closed already
     */
    private static void close(List<SectionReader> closing) {
        RuntimeException failure = null;
        for (var reader : closing) {
            if (reader == null) {
                continue;
            }
            var section = reader.section;
            try {
                section.demuxer().close();
            } catch (RuntimeException exception) {
                failure = failure == null ? exception : failure;
            }
            for (var resource : section.resources()) {
                try {
                    resource.close();
                } catch (RuntimeException exception) {
                    failure = failure == null ? exception : failure;
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }
}

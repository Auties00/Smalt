package com.github.auties00.smalt.container.dash;

import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.container.EventMessage;
import com.github.auties00.smalt.container.internal.StreamMerge;
import com.github.auties00.smalt.container.mp4.Mp4Demuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.io.ReaderCalls;
import com.github.auties00.smalt.internal.io.ReaderState;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackDisposition;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Follows one representation of a dynamic DASH manifest (ISO/IEC 23009-1 clause 5.4, and clause A.3 for the
 * availability of segments): the stream of one representation of a presentation, whose demuxer grows as its
 * segments become available.
 *
 * <p>The segments available when the presentation opened are read first, as one file behind the representation's
 * initialization segment. Once they are read, {@link #refill()} waits until more segments are available, reloading
 * the manifest when it is due ({@link Live#reloadIfDue()}), and reads those that come after the last one read as the
 * next chunk, behind the initialization segment again. When its period ends the stream continues in the
 * representation that continues it in the next period. A chunk's tracks continue the stream's tracks of the same
 * kind and codec, in order, its timestamps moved onto the stream's by the difference of their periods' offsets; its
 * other tracks are left out, and the first packet of a continued track carries the chunk's codec configuration when
 * it differs.
 *
 * <p>Instances are not thread-safe.
 */
final class DashLiveStream implements Demuxer, StreamMerge.Refillable {
    /**
     * The scheme of the events that tell the manifest has changed (ISO/IEC 23009-1 clause 5.10.4).
     */
    private static final String MPD_EVENT = "urn:mpeg:dash:event:2012";

    /**
     * The shortest wait between two looks for segments, in microseconds.
     */
    private static final long MIN_WAIT_MICROS = 100_000;

    /**
     * How far, in microseconds, the last segment read may end before its period's end and still end the period, as
     * the segment ends rounded to microseconds.
     */
    private static final long END_TOLERANCE_MICROS = 1_000;

    /**
     * What every followed stream of the presentation shares: the manifest, its reloads and the clock.
     */
    private final Live live;

    /**
     * The tracks of the stream, those of its first chunk.
     */
    private final List<Track> tracks;

    /**
     * The metadata of each track, by identifier, as its first chunk gives it.
     */
    private final Map<Integer, Map<String, String>> metadata = new HashMap<>();

    /**
     * The presentation time of media time zero of the first chunk, the stream's offset.
     */
    private final long baseOffset;

    /**
     * The events the closed chunks carried, timed on the presentation timeline.
     */
    private final List<EventMessage> events = new ArrayList<>();

    /**
     * The period of the representation followed.
     */
    private DashManifest.Period period;

    /**
     * The representation followed.
     */
    private DashManifest.Representation representation;

    /**
     * The last segment read, or {@code null} before the first of the period.
     */
    private DashManifest.Segment last;

    /**
     * The chunk being read, or {@code null}.
     */
    private Chunk chunk;

    /**
     * When the last segment became available to the stream.
     */
    private Instant progress;

    /**
     * The events of the current chunk counted so far, to spot a new MPD event.
     */
    private int chunkEvents;

    /**
     * The list {@link #eventMessages()} returned last, with the chunk and the events of the chunk it was made of.
     */
    private List<EventMessage> listed = List.of();

    private Chunk listedChunk;

    private List<EventMessage> listedEvents = List.of();

    /**
     * Runs the calls of the stream. An interrupt has nothing to put back: each step of a refill waits first and changes
     * the stream afterwards, so that the call made again goes on with the step that was interrupted.
     */
    private final ReaderCalls<ReaderState.None> calls = new ReaderCalls<>(ReaderState.None::new);

    /**
     * A chunk: the segments read together, with their demuxer.
     *
     * @param opened the demuxer and the sources it reads
     * @param offset the presentation time of media time zero of its period
     * @param map the stream track identifier of each of its tracks, by its track index, or 0 for a track left out
     * @param pending whether each stream track's next packet carries the chunk's codec configuration, by stream
     * track index
     */
    private record Chunk(DashDemuxer.Opened opened, long offset, int[] map, byte[][] pending) {
    }

    /**
     * Opens a followed stream on the segments available.
     *
     * @param live the shared state of the presentation
     * @param period the period of the representation
     * @param representation the representation followed
     * @param segments its segments to read first, at least one
     */
    DashLiveStream(Live live, DashManifest.Period period, DashManifest.Representation representation,
                   List<DashManifest.Segment> segments) throws IOException, MediaException, InterruptedException {
        this.live = live;
        this.period = period;
        this.representation = representation;
        this.baseOffset = representation.offsetMicros();
        this.progress = live.now();
        var opened = live.open(representation, segments);
        this.tracks = opened.demuxer().tracks();
        var map = new int[tracks.size()];
        for (var index = 0; index < map.length; index++) {
            map[index] = tracks.get(index).id();
            metadata.put(map[index], opened.demuxer().trackMetadata(map[index]));
        }
        this.chunk = new Chunk(opened, baseOffset, map, new byte[tracks.size()][]);
        this.last = segments.getLast();
    }

    /**
     * {@return the presentation time of media time zero of the stream}
     */
    long offsetMicros() {
        return baseOffset;
    }

    /**
     * {@return the representation followed now}
     */
    DashManifest.Representation representation() {
        return representation;
    }

    @Override
    public ContainerFormat format() {
        return ContainerFormat.DASH;
    }

    @Override
    public List<Track> tracks() {
        return tracks;
    }

    @Override
    public Map<String, String> metadata() {
        return Map.of();
    }

    @Override
    public Map<String, String> trackMetadata(int trackId) {
        return metadata.getOrDefault(trackId, Map.of());
    }

    @Override
    public Set<TrackDisposition> trackDisposition(int trackId) {
        return Set.of();
    }

    @Override
    public long durationMicros() {
        return -1;
    }

    @Override
    public Packet read() throws IOException, MediaException, InterruptedException {
        return calls.call(this::readNext);
    }

    private Packet readNext() throws IOException, MediaException, InterruptedException {
        if (chunk == null) {
            return null;
        }
        while (true) {
            var packet = chunk.opened().demuxer().read();
            noteEvents();
            if (packet == null) {
                return null;
            }
            var inner = chunk.opened().demuxer().tracks();
            var index = -1;
            for (var position = 0; position < inner.size(); position++) {
                if (inner.get(position).id() == packet.trackId()) {
                    index = position;
                }
            }
            if (index < 0 || chunk.map()[index] == 0) {
                continue;
            }
            return move(packet, inner.get(index), chunk.map()[index]);
        }
    }

    /**
     * Moves a packet of the chunk onto the stream's track it continues.
     *
     * @param packet a packet read from the chunk
     * @param from the chunk's track
     * @param outer the identifier of the stream's track
     * @return the moved packet
     */
    private Packet move(Packet packet, Track from, int outer) {
        var trackIndex = indexOf(outer);
        var to = tracks.get(trackIndex).timeBase();
        var shift = Rational.MICROSECONDS.rescale(chunk.offset() - baseOffset, to);
        var same = from.timeBase().equals(to);
        var pts = packet.pts() == Packet.NO_TIMESTAMP ? Packet.NO_TIMESTAMP
                : Math.addExact(same ? packet.pts() : from.timeBase().rescale(packet.pts(), to), shift);
        var dts = packet.dts() == Packet.NO_TIMESTAMP ? Packet.NO_TIMESTAMP
                : Math.addExact(same ? packet.dts() : from.timeBase().rescale(packet.dts(), to), shift);
        var duration = same || packet.duration() <= 0 ? packet.duration()
                : from.timeBase().rescale(packet.duration(), to);
        var sideData = packet.sideData();
        var config = chunk.pending()[trackIndex];
        if (config != null) {
            chunk.pending()[trackIndex] = null;
            if (sideData.newCodecConfig().isEmpty()) {
                sideData = sideData.toBuilder().newCodecConfig(config).build();
            }
        }
        return new Packet(outer, packet.data(), pts, dts, duration, packet.flags(), sideData);
    }

    /**
     * {@return the index of a stream track}
     *
     * @param id its identifier
     */
    private int indexOf(int id) {
        for (var index = 0; index < tracks.size(); index++) {
            if (tracks.get(index).id() == id) {
                return index;
            }
        }
        throw new IllegalStateException("no track " + id);
    }

    /**
     * Notes an MPD event of the chunk being read, which makes the manifest due for a reload.
     */
    private void noteEvents() {
        if (!(chunk.opened().demuxer() instanceof Mp4Demuxer segments)) {
            return;
        }
        var found = segments.eventMessages();
        for (var index = chunkEvents; index < found.size(); index++) {
            if (found.get(index).schemeIdUri().equals(MPD_EVENT)) {
                live.expire();
            }
        }
        chunkEvents = found.size();
    }

    /**
     * {@return the events the segments read so far carried, timed on the presentation timeline}
     */
    List<EventMessage> eventMessages() {
        var found = chunk != null && chunk.opened().demuxer() instanceof Mp4Demuxer segments
                ? segments.eventMessages() : List.<EventMessage>of();
        if (chunk != listedChunk || found != listedEvents) {
            var all = new ArrayList<>(events);
            if (chunk != null) {
                all.addAll(chunkEvents(chunk));
            }
            listed = all;
            listedChunk = chunk;
            listedEvents = found;
        }
        return listed;
    }

    /**
     * {@return the events of a chunk's event message boxes, timed on the presentation timeline}
     *
     * @param read the chunk
     */
    private static List<EventMessage> chunkEvents(Chunk read) {
        if (!(read.opened().demuxer() instanceof Mp4Demuxer segments)) {
            return List.of();
        }
        var moved = new ArrayList<EventMessage>();
        for (var event : segments.eventMessages()) {
            var shift = Rational.MICROSECONDS.rescale(read.offset(), Rational.timeBaseOf(event.timescale()));
            moved.add(EventMessage.of(event.schemeIdUri(), event.value(), event.timescale(),
                    Math.max(0, event.presentationTime() + shift), event.duration(), event.id(), event.messageData()));
        }
        return moved;
    }

    /**
     * Closes the chunk read, keeping its events.
     */
    private void closeChunk() {
        if (chunk == null) {
            return;
        }
        noteEvents();
        events.addAll(chunkEvents(chunk));
        var closing = chunk;
        chunk = null;
        chunkEvents = 0;
        DashDemuxer.closeQuietly(closing.opened());
    }

    @Override
    public boolean refill() throws IOException, MediaException, InterruptedException {
        return calls.call(this::loadNext);
    }

    private boolean loadNext() throws IOException, MediaException, InterruptedException {
        closeChunk();
        while (true) {
            var manifest = live.manifest();
            var current = locate(manifest);
            if (current == null) {
                return false;
            }
            var fresh = new ArrayList<DashManifest.Segment>();
            for (var segment : representation.segments()) {
                if (last == null || segment.after(last)) {
                    fresh.add(segment);
                }
            }
            if (!fresh.isEmpty()) {
                open(fresh);
                return true;
            }
            if (periodEnded(manifest)) {
                var index = manifest.periods().indexOf(period);
                if (index + 1 < manifest.periods().size()) {
                    if (continuation(manifest.periods().get(index + 1)) == null) {
                        return false;
                    }
                    continue;
                }
                if (manifest.ended()) {
                    return false;
                }
            } else if (!manifest.dynamic()) {
                return false;
            }
            if (live.reloadIfDue()) {
                continue;
            }
            var now = live.now();
            if (Duration.between(progress, now).compareTo(stallTimeout(manifest)) >= 0) {
                return false;
            }
            live.sleep(waitMicros(manifest, now));
        }
    }

    /**
     * Finds the period and representation followed in a manifest, by the period's key and the representation's
     * identifier.
     *
     * @param manifest the manifest last loaded
     * @return the period, or {@code null} when it or the representation has left the manifest
     */
    private DashManifest.Period locate(DashManifest.Manifest manifest) {
        for (var candidate : manifest.periods()) {
            if (candidate.key().equals(period.key())) {
                for (var found : candidate.representations()) {
                    if (found.id().equals(representation.id())
                            && found.description().contentType().equals(representation.description().contentType())) {
                        period = candidate;
                        representation = found;
                        return candidate;
                    }
                }
                return null;
            }
        }
        // a period that left the manifest was read up to the earliest period listed after it
        for (var candidate : manifest.periods()) {
            if (candidate.startMicros() > period.startMicros()) {
                period = candidate;
                last = null;
                var next = live.continuation(candidate, representation);
                if (next == null) {
                    return null;
                }
                representation = next;
                return candidate;
            }
        }
        return manifest.dynamic() ? period : null;
    }

    /**
     * {@return whether every segment of the period followed has been read}
     *
     * @param manifest the manifest last loaded
     */
    private boolean periodEnded(DashManifest.Manifest manifest) {
        if (period.endMicros() < 0) {
            return false;
        }
        if (!manifest.dynamic() || manifest.reachedMicros() >= period.endMicros()) {
            return true;
        }
        return last != null && last.endMicros() >= 0 && last.endMicros() >= period.endMicros() - END_TOLERANCE_MICROS;
    }

    /**
     * Moves to the representation that continues the one followed in the next period.
     *
     * @param next the next period
     * @return the representation, or {@code null} when none continues it
     */
    private DashManifest.Representation continuation(DashManifest.Period next) {
        var found = live.continuation(next, representation);
        if (found == null) {
            return null;
        }
        period = next;
        representation = found;
        last = null;
        return found;
    }

    /**
     * Opens the next chunk.
     *
     * @param segments its segments
     */
    private void open(List<DashManifest.Segment> segments) throws IOException, MediaException, InterruptedException {
        var opened = live.open(representation, segments);
        var inner = opened.demuxer().tracks();
        var map = new int[inner.size()];
        var pending = new byte[tracks.size()][];
        var taken = new HashSet<Integer>();
        for (var position = 0; position < inner.size(); position++) {
            var track = inner.get(position);
            for (var candidate = 0; candidate < tracks.size(); candidate++) {
                var known = tracks.get(candidate);
                if (!taken.contains(candidate) && known.kind() == track.kind() && known.codec() == track.codec()) {
                    taken.add(candidate);
                    map[position] = known.id();
                    var config = track.codecConfig().orElse(null);
                    if (config != null && !Arrays.equals(config, known.codecConfig().orElse(null))) {
                        pending[candidate] = config;
                    }
                    break;
                }
            }
        }
        chunk = new Chunk(opened, representation.offsetMicros(), map, pending);
        last = segments.getLast();
        progress = live.now();
    }

    /**
     * {@return how long the stream may make no progress before it ends}
     *
     * @param manifest the manifest last loaded
     */
    private Duration stallTimeout(DashManifest.Manifest manifest) {
        var configured = live.options().liveStallTimeout();
        if (configured.isPresent()) {
            return configured.get();
        }
        var longest = Math.max(Math.max(manifest.maxSegmentMicros(), manifest.minimumUpdateMicros()),
                Math.max(representation.segmentMicros(), last == null || last.startMicros() < 0 ? -1
                        : last.endMicros() - last.startMicros()));
        return Duration.of(6 * Math.max(longest, 1_000_000), ChronoUnit.MICROS);
    }

    /**
     * {@return how long to wait before looking for segments again: until the next segment should be available, or
     * the manifest is due for a reload, whichever comes first}
     *
     * @param manifest the manifest last loaded
     * @param now the current time
     */
    private long waitMicros(DashManifest.Manifest manifest, Instant now) {
        var wait = Long.MAX_VALUE;
        var segment = representation.segmentMicros() > 0 ? representation.segmentMicros()
                : manifest.maxSegmentMicros() > 0 ? manifest.maxSegmentMicros() : 1_000_000;
        if (manifest.availabilityStart() != null && manifest.reachedMicros() >= 0) {
            var nextEnd = last != null && last.endMicros() >= 0 ? last.endMicros() + segment
                    : manifest.reachedMicros() + segment;
            // a segment overdue comes with a reload of the manifest, or late: look again after half a segment
            wait = nextEnd > manifest.reachedMicros() ? nextEnd - manifest.reachedMicros() : segment / 2;
        }
        var reload = live.untilReloadMicros(now);
        if (reload >= 0) {
            wait = Math.min(wait, reload);
        }
        if (wait == Long.MAX_VALUE) {
            wait = segment;
        }
        return Math.max(MIN_WAIT_MICROS, wait);
    }

    @Override
    public long horizonMicros() {
        if (last == null || last.endMicros() < 0) {
            return Long.MIN_VALUE;
        }
        return last.endMicros() - baseOffset;
    }

    @Override
    public boolean isSeekable() {
        return false;
    }

    @Override
    public void seek(long micros) {
        throw new UnsupportedOperationException("seeking a followed dynamic manifest");
    }

    @Override
    public void close() {
        var closing = chunk;
        chunk = null;
        if (closing != null) {
            DashDemuxer.closeQuietly(closing.opened());
        }
    }

    /**
     * What the followed streams of a presentation share: the manifest last loaded, its reloads, the clock and the
     * opening of segments.
     */
    interface Live {
        /**
         * {@return the manifest last loaded, its segments listed at the current time}
         */
        DashManifest.Manifest manifest() throws MediaException.Malformed, MediaException.Unsupported.Feature,
                MediaException.LimitExceeded, InterruptedException;

        /**
         * Reloads the manifest when it is due: when its {@code minimumUpdatePeriod} has passed since it was loaded,
         * or an MPD event expired it.
         *
         * @return whether the manifest was reloaded
         */
        boolean reloadIfDue() throws IOException, MediaException, InterruptedException;

        /**
         * Marks the manifest expired, to be reloaded at once.
         */
        void expire();

        /**
         * {@return the time until the manifest is due for a reload, in microseconds, or -1 when it is not reloaded}
         *
         * @param now the current time
         */
        long untilReloadMicros(Instant now);

        /**
         * {@return the current time}
         */
        Instant now();

        /**
         * Waits.
         *
         * @param micros how long, positive
         * @throws InterruptedException if the thread is interrupted while it waits
         */
        void sleep(long micros) throws InterruptedException;

        /**
         * {@return the DASH options}
         */
        DashDemuxerOptions options();

        /**
         * Opens a representation's initialization segment and some of its media segments.
         *
         * @param representation the representation whose segments are opened
         * @param segments the media segments
         * @return the opened demuxer
         */
        DashDemuxer.Opened open(DashManifest.Representation representation, List<DashManifest.Segment> segments)
                throws IOException, MediaException, InterruptedException;

        /**
         * Chooses the representation of a period that continues one of the period before.
         *
         * @param period the period that follows the one of {@code previous}
         * @param previous the representation continued
         * @return the representation, or {@code null} when none continues it
         */
        DashManifest.Representation continuation(DashManifest.Period period, DashManifest.Representation previous);
    }
}

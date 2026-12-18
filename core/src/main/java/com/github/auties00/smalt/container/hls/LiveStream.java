package com.github.auties00.smalt.container.hls;

import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.container.internal.StreamMerge;
import com.github.auties00.smalt.container.internal.WebVttSegmentReader;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.io.ReaderCalls;
import com.github.auties00.smalt.internal.io.ReaderState;
import com.github.auties00.smalt.internal.io.Undo;
import com.github.auties00.smalt.io.DataReferenceResolver;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackDisposition;
import com.github.auties00.smalt.track.TrackKind;

import java.io.IOException;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

/**
 * Follows a live media playlist (RFC 8216 clause 6.3.4, and rfc8216bis clause 6.3.7 for Low-Latency HLS): the stream
 * of one media playlist of a presentation, whose demuxer grows as the playlist is reloaded.
 *
 * <p>The segments and partial segments read when the presentation opened are the first sections of a live
 * {@link DiscontinuityDemuxer}. Once they are read, {@link #refill()} reloads the playlist and appends the segments
 * and parts it lists after them, in media sequence order, as further sections. A section is placed on the stream's
 * timeline by the section before it of the same discontinuity sequence number: a transport stream or packed audio
 * section by the difference of their MPEG-2 timestamp origins, a fragmented MP4 section by the same offset, since its
 * media times continue; a section of a new discontinuity sequence number starts where another stream of the
 * presentation placed that number, or else after the last placed section by the time between their
 * {@code EXT-X-PROGRAM-DATE-TIME} dates when both are dated, or by the {@code EXTINF} durations between them. The cues
 * of a WebVTT stream are timed by their {@code X-TIMESTAMP-MAP}, after a discontinuity against the MPEG-2 origin of
 * the media section of the same number when one has been placed.
 *
 * <p>The playlist's timeline, on which the segments are placed between reloads and the date ranges timed, counts from
 * the start of the first segment read: a reload maps it through the parent segment of the last segment or part read,
 * or, when that has left the playlist, through the first segment listed, taken to follow what was read.
 *
 * <p>Instances are not thread-safe.
 */
final class LiveStream implements Demuxer, StreamMerge.Refillable {
    /**
     * The 33-bit wrap of MPEG-2 timestamps.
     */
    private static final long WRAP = 1L << 33;

    /**
     * What the streams of a presentation followed live share.
     *
     * @param resolver opens the playlists and segments
     * @param options the demuxing options
     * @param hlsOptions the HLS options
     * @param keys the keys read so far, by URI
     * @param starts the presentation time each discontinuity sequence number starts at, in microseconds, by number
     * @param cueTimelines the 90 kHz MPEG-2 origin of the first media section of each discontinuity sequence number
     * and the presentation time it maps to, by number
     * @param originTicks the 90 kHz MPEG-2 timestamp of presentation time zero
     * @param dateRanges receives the date ranges of each load of a playlist, with the time that moves their
     * positions onto the timeline of the first segment read
     */
    record Shared(DataReferenceResolver resolver, DemuxerOptions options, HlsDemuxerOptions hlsOptions,
                  Map<String, byte[]> keys, Map<Long, Long> starts, Map<Long, long[]> cueTimelines,
                  long originTicks, BiConsumer<List<HlsPlaylist.DateRange>, Long> dateRanges) {
    }

    /**
     * Where a discontinuity sequence number was placed.
     *
     * @param offsetMicros the offset of the first section placed of the number
     * @param origin the 90 kHz MPEG-2 origin of the last section placed, or {@code null} for sections on no MPEG-2
     * timeline
     * @param ticks the 90 kHz time from the origin of the first section to that of the last, unwrapped
     */
    private record Reference(long offsetMicros, Long origin, long ticks) {
    }

    /**
     * What the shared state and the presentation give the stream.
     */
    private final Shared shared;

    /**
     * The playlist followed.
     */
    private final HlsDemuxer.Planned plan;

    /**
     * The sections read.
     */
    private final DiscontinuityDemuxer joined;

    /**
     * The time the presentation timeline adds to the stream's timestamps.
     */
    private final long streamOffset;

    /**
     * Whether the playlist's segments are WebVTT files.
     */
    private final boolean cues;

    /**
     * The tracks of the stream.
     */
    private final List<Track> tracks;

    /**
     * The end of the last packet read of each audio and video track on the stream's timeline, in microseconds, by
     * track identifier.
     */
    private final Map<Integer, Long> reached = new HashMap<>();

    /**
     * Where each discontinuity sequence number was last placed, by number.
     */
    private final Map<Long, Reference> references = new HashMap<>();

    /**
     * The playlist last loaded.
     */
    private HlsPlaylist.MediaPlaylist playlist;

    /**
     * The text of the playlist last loaded.
     */
    private String text;

    /**
     * The time that moves a position on the timeline of the playlist last loaded onto the stream's playlist
     * timeline, which counts from the first segment read.
     */
    private long shift;

    /**
     * The media sequence number of the next segment to read.
     */
    private long nextSequence;

    /**
     * The index of the next part to read of the segment of {@link #nextSequence}; zero when none of it was read.
     */
    private int nextPart;

    /**
     * The media sequence number of the segment of the last segment or part read.
     */
    private long anchorSequence;

    /**
     * Where the segment of {@link #anchorSequence} starts on the stream's playlist timeline.
     */
    private long anchorSequenceStart;

    /**
     * Where the media loaded so far ends on the stream's playlist timeline.
     */
    private long loadedEnd;

    /**
     * The time on the stream's timeline of the earliest presentation time of the last timed section placed.
     */
    private long anchorTime;

    /**
     * Where the first segment of that section starts on the stream's playlist timeline.
     */
    private long anchorPosition;

    /**
     * The {@code EXT-X-PROGRAM-DATE-TIME} of that segment, or {@link HlsPlaylist.Segment#NO_DATE}.
     */
    private long anchorDate;

    /**
     * Whether the last load of the playlist changed it.
     */
    private boolean changed = true;

    /**
     * The time waited since the playlist last changed, in microseconds.
     */
    private long stalled;

    /**
     * The media sequence number and part index of the preload hint last requested, or {@code null}.
     */
    private long[] hinted;

    /**
     * Whether the wait before the next load of the playlist is over, so that a load given up is not waited for twice.
     */
    private boolean waited;

    /**
     * Runs the calls of the stream. An interrupt has nothing to put back: each step of a refill waits first and changes
     * the stream afterwards, so that the call made again goes on with the step that was interrupted.
     */
    private final ReaderCalls<ReaderState.None> calls = new ReaderCalls<>(ReaderState.None::new);

    /**
     * Follows a playlist whose first segments are read.
     *
     * @param shared what the streams of the presentation share
     * @param plan the playlist, as first loaded
     * @param joined the sections of the segments read, a live demuxer
     * @param origins the MPEG-2 origin of each of those sections, {@code null} for one on no MPEG-2 timeline
     * @param read the segments and parts read, in order, as segments
     * @param last the last of them, a full segment ({@code -1}) or the index of a part
     * @param streamOffset the time the presentation timeline adds to the stream's timestamps
     * @param cues whether the segments are WebVTT files
     */
    LiveStream(Shared shared, HlsDemuxer.Planned plan, DiscontinuityDemuxer joined, List<Long> origins,
               List<HlsPlaylist.Segment> read, int last, long streamOffset, boolean cues) throws IOException,
            MediaException, InterruptedException {
        this.shared = shared;
        this.plan = plan;
        this.joined = joined;
        this.tracks = joined.tracks();
        this.streamOffset = streamOffset;
        this.cues = cues;
        this.playlist = plan.playlist();
        this.text = plan.text();
        var first = read.getFirst();
        this.shift = -first.positionMicros();
        if (!cues) {
            var sections = HlsDemuxer.sections(read);
            for (var section = 0; section < sections.size(); section++) {
                // every section of the first load lies on the timeline the presentation gave the stream
                var number = sections.get(section).getFirst().discontinuity();
                var known = references.get(number);
                var origin = origins.get(section);
                references.put(number, known == null || origin == null || known.origin() == null
                        ? new Reference(joined.offsetMicros(section), origin, 0)
                        : new Reference(known.offsetMicros(), origin, known.ticks() + ticks(origin, known.origin())));
            }
        }
        advance(read, last);
        this.anchorTime = cues ? 0 : joined.startMicros(0) + joined.offsetMicros(0);
        this.anchorPosition = 0;
        this.anchorDate = first.dateMicros();
        shared.dateRanges().accept(playlist.dateRanges(), shift);
    }

    /**
     * Times a WebVTT stream: its first segment is taken to start where the first segment of a media stream of the
     * presentation does, or, when both are dated, after it by the time between their dates.
     *
     * @param presentationMicros the presentation time of the media stream's first section
     * @param dateMicros the date of that stream's first segment, or {@link HlsPlaylist.Segment#NO_DATE}
     */
    void anchor(long presentationMicros, long dateMicros) {
        var time = presentationMicros;
        if (dateMicros != HlsPlaylist.Segment.NO_DATE && anchorDate != HlsPlaylist.Segment.NO_DATE) {
            time += anchorDate - dateMicros;
        }
        anchorTime = time - streamOffset;
    }

    /**
     * {@return the presentation time of the stream's first section}
     */
    long startPresentationMicros() {
        return anchorTime + streamOffset;
    }

    /**
     * {@return the date of the stream's first segment, or {@link HlsPlaylist.Segment#NO_DATE}}
     */
    long startDateMicros() {
        return anchorDate;
    }

    /**
     * Notes that segments and parts were read: the next to read follows the last of them.
     *
     * @param read the segments and parts, as segments, in order
     * @param last whether the last is a full segment ({@code -1}) or the index of a part
     */
    private void advance(List<HlsPlaylist.Segment> read, int last) {
        var tail = read.getLast();
        if (last < 0) {
            nextSequence = tail.sequence() + 1;
            nextPart = 0;
        } else {
            nextSequence = tail.sequence();
            nextPart = last + 1;
        }
        anchorSequence = tail.sequence();
        anchorSequenceStart = parentStart(tail.sequence(), tail) + shift;
        loadedEnd = Math.max(loadedEnd, tail.positionMicros() + tail.durationMicros() + shift);
    }

    /**
     * Returns where a segment starts on the timeline of the playlist last loaded.
     *
     * @param sequence its media sequence number
     * @param fallback the segment or part read of it, whose own position serves when the playlist lists neither the
     * segment nor a part of it
     * @return the position
     */
    private long parentStart(long sequence, HlsPlaylist.Segment fallback) {
        for (var segment : playlist.segments()) {
            if (segment.sequence() == sequence) {
                return segment.positionMicros();
            }
        }
        for (var part : playlist.parts()) {
            if (part.segment().sequence() == sequence) {
                return part.parentPositionMicros();
            }
        }
        var hint = playlist.hint();
        return hint != null && hint.segment().sequence() == sequence ? hint.parentPositionMicros()
                : fallback.positionMicros();
    }

    /**
     * Returns whether the partial segments of a playlist are read.
     *
     * @param playlist the media playlist, its segments, parts and encryption
     * @param options the HLS options
     * @return {@code true} when the options read parts and the playlist's are fragmented MP4 not encrypted with
     * {@code AES-128}
     */
    static boolean partsUsable(HlsPlaylist.MediaPlaylist playlist, HlsDemuxerOptions options) {
        if (!options.readsPartialSegments() || playlist.iFramesOnly()
                || playlist.parts().isEmpty() && playlist.hint() == null) {
            return false;
        }
        var parts = new ArrayList<>(playlist.parts());
        if (playlist.hint() != null) {
            parts.add(playlist.hint());
        }
        for (var part : parts) {
            var segment = part.segment();
            if (segment.section() == null || segment.key() != null && segment.key().method().equals("AES-128")) {
                return false;
            }
        }
        return true;
    }

    /**
     * Returns the segments and parts of a playlist after a position, in order: the full segments from the media
     * sequence number on, the remaining parts of a segment some parts of which were read (or the whole segment when
     * the playlist no longer lists its parts, the packets read before being left out), and the parts of the segment
     * being made.
     *
     * @param playlist the media playlist just loaded
     * @param sequence the media sequence number of the next segment to read
     * @param part the index of the next part to read of that segment
     * @param partsUsable whether parts are read
     * @return the segments and parts, each as a segment, and with each the index of the part or -1 for a segment
     */
    static List<Item> pending(HlsPlaylist.MediaPlaylist playlist, long sequence, int part, boolean partsUsable) {
        var items = new ArrayList<Item>();
        for (var segment : playlist.segments()) {
            if (segment.sequence() < sequence) {
                continue;
            }
            if (segment.sequence() == sequence && part > 0) {
                var rest = new ArrayList<Item>();
                var listed = false;
                for (var candidate : playlist.parts()) {
                    if (candidate.segment().sequence() == sequence) {
                        listed = true;
                        if (candidate.index() >= part) {
                            rest.add(new Item(candidate.segment(), candidate.index()));
                        }
                    }
                }
                if (listed) {
                    items.addAll(rest);
                } else {
                    items.add(new Item(segment, -1));
                }
                continue;
            }
            items.add(new Item(segment, -1));
        }
        if (partsUsable) {
            for (var candidate : playlist.parts()) {
                var number = candidate.segment().sequence();
                if (number == playlist.nextSequence() && (number > sequence || candidate.index() >= part)) {
                    items.add(new Item(candidate.segment(), candidate.index()));
                }
            }
        }
        return items;
    }

    /**
     * A segment or part to read.
     *
     * @param segment the segment, or the part as a segment
     * @param part the index of the part, or -1 for a full segment
     */
    record Item(HlsPlaylist.Segment segment, int part) {
    }

    @Override
    public boolean refill() throws IOException, MediaException, InterruptedException {
        return calls.call(this::loadNext);
    }

    private boolean loadNext() throws IOException, MediaException, InterruptedException {
        while (true) {
            completeSegment();
            var usable = partsUsable(playlist, shared.hlsOptions());
            var items = pending(playlist, nextSequence, nextPart, usable);
            if (!items.isEmpty()) {
                append(items);
                return true;
            }
            if (playlist.ended()) {
                return false;
            }
            var hint = playlist.hint();
            if (usable && hint != null && hint.segment().sequence() == nextSequence && hint.index() == nextPart
                    && (hinted == null || hinted[0] != nextSequence || hinted[1] != nextPart)) {
                var before = hinted;
                hinted = new long[]{nextSequence, nextPart};
                try {
                    append(List.of(new Item(hint.segment(), hint.index())));
                    return true;
                } catch (InterruptedException exception) {
                    hinted = before;
                    throw exception;
                } catch (MediaException.Unsupported exception) {
                    // the server does not hold the hinted part (rfc8216bis clause 6.2.6): reload the playlist
                }
            }
            if (!reload(usable)) {
                return false;
            }
        }
    }

    /**
     * Moves the next position past a segment whose parts have all been read: one the playlist lists complete, every
     * part of which it lists comes before the next part to read.
     */
    private void completeSegment() {
        if (nextPart == 0) {
            return;
        }
        var listed = playlist.segments().stream().anyMatch(segment -> segment.sequence() == nextSequence);
        var last = -1;
        for (var part : playlist.parts()) {
            if (part.segment().sequence() == nextSequence) {
                last = Math.max(last, part.index());
            }
        }
        if (listed && last >= 0 && last < nextPart) {
            nextSequence++;
            nextPart = 0;
        }
    }

    /**
     * Opens segments and parts and appends them to the demuxer, each section placed on the stream's timeline.
     *
     * @param items the segments and parts, in order
     */
    private void append(List<Item> items) throws IOException, MediaException, InterruptedException {
        var segments = items.stream().map(Item::segment).toList();
        var groups = HlsDemuxer.sections(segments);
        var readers = new ArrayList<DiscontinuityDemuxer.SectionReader>();
        var origins = new ArrayList<Long>();
        var timed = new ArrayList<Boolean>();
        try (var undo = Undo.of(() -> closeFrom(readers, 0))) {
            for (var group : groups) {
                var opened = HlsDemuxer.open(plan, group, shared.resolver(), shared.options(), shared.keys());
                var demuxer = opened.demuxer();
                var failing = true;
                try {
                    if ((demuxer == null) != cues) {
                        throw new MediaException.Malformed("an HLS media playlist whose segments change between WebVTT "
                                + "and media segments");
                    }
                    if (cues) {
                        demuxer = cueReader(opened, group);
                    }
                    failing = false;
                } finally {
                    if (failing) {
                        HlsDemuxer.closeQuietly(demuxer, opened.resources());
                    }
                }
                var head = group.getFirst();
                var reader = DiscontinuityDemuxer.prepare(new DiscontinuityDemuxer.Section(demuxer, opened.resources(),
                        head.discontinuity(), head.positionMicros()));
                readers.add(reader);
                origins.add(HlsDemuxer.originOf(opened));
                timed.add(reader.isTimed());
            }
            undo.cancel();
        }
        // every section was opened and measured: the stream changes without a wait from here on
        for (var position = 0; position < groups.size(); position++) {
            place(readers.get(position), groups.get(position).getFirst(), origins.get(position), timed.get(position));
        }
        var last = items.getLast();
        advance(segments, last.part());
    }

    /**
     * Closes the readers of sections that a failed append opened, every one even when the close of one fails.
     *
     * @param readers the readers opened so far, in order
     * @param from the index of the first reader to close
     */
    private static void closeFrom(List<DiscontinuityDemuxer.SectionReader> readers, int from) {
        if (from < readers.size()) {
            try {
                readers.get(from).close();
            } finally {
                closeFrom(readers, from + 1);
            }
        }
    }

    /**
     * Opens the WebVTT segments of a section, each timed against the MPEG-2 origin of its discontinuity sequence
     * number.
     *
     * @param section the opened section, its parts the segments
     * @param segments the WebVTT segments of the section, in order
     * @return the demuxer of the cues
     */
    private Demuxer cueReader(HlsDemuxer.Opened section, List<HlsPlaylist.Segment> segments) throws IOException,
            MediaException, InterruptedException {
        var parts = section.parts();
        var origins = new long[parts.size()];
        var shifts = new long[parts.size()];
        for (var index = 0; index < parts.size(); index++) {
            var timeline = shared.cueTimelines().get(segments.get(index).discontinuity());
            origins[index] = timeline == null ? shared.originTicks() : timeline[0];
            shifts[index] = timeline == null ? 0 : timeline[1] - streamOffset;
        }
        return WebVttSegmentReader.open(parts, shared.resolver(), shared.options(), origins, shifts);
    }

    /**
     * Places a section on the stream's timeline and appends it, without a wait.
     *
     * @param reader the section, which was measured
     * @param head its first segment
     * @param origin its 90 kHz MPEG-2 origin, or {@code null}
     * @param timed whether a packet at its start has a time
     */
    private void place(DiscontinuityDemuxer.SectionReader reader, HlsPlaylist.Segment head, Long origin,
                       boolean timed) throws IOException, MediaException, InterruptedException {
        var number = head.discontinuity();
        var position = head.positionMicros() + shift;
        var offset = 0L;
        if (!cues) {
            var reference = references.get(number);
            if (reference != null) {
                var ticks = origin != null && reference.origin() != null
                        ? reference.ticks() + ticks(origin, reference.origin()) : reference.ticks();
                // converted once from the first section's origin, as the presentation converts its streams' origins
                offset = reference.offsetMicros() + Math.floorDiv(ticks * 100, 9);
                references.put(number, new Reference(reference.offsetMicros(), origin != null ? origin
                        : reference.origin(), ticks));
            } else {
                var target = shared.starts().get(number);
                if (target == null) {
                    target = streamOffset + anchorTime + (head.dateMicros() != HlsPlaylist.Segment.NO_DATE
                            && anchorDate != HlsPlaylist.Segment.NO_DATE ? head.dateMicros() - anchorDate
                            : position - anchorPosition);
                    shared.starts().put(number, target);
                }
                offset = target - streamOffset - reader.startMicros();
                if (origin != null) {
                    shared.cueTimelines().putIfAbsent(number, new long[]{origin, offset + streamOffset});
                }
                references.put(number, new Reference(offset, origin, 0));
            }
        }
        joined.append(reader, offset);
        if (!cues && timed) {
            anchorTime = reader.startMicros() + offset;
            anchorPosition = position;
            anchorDate = head.dateMicros();
        }
    }

    /**
     * Returns the 90 kHz time from one MPEG-2 timestamp to another, across a wrap of the 33-bit counter.
     *
     * @param to the later timestamp
     * @param from the earlier timestamp
     * @return the signed difference, within half the counter's range
     */
    private static long ticks(long to, long from) {
        var ticks = Math.floorMod(to - from, WRAP);
        return ticks >= WRAP / 2 ? ticks - WRAP : ticks;
    }

    /**
     * Reloads the playlist, after waiting as RFC 8216 clause 6.3.4 asks: the target duration (or the part target
     * duration when parts are read) after a load that changed it, half that after one that did not, and no time
     * before a blocking reload with delivery directives.
     *
     * @param partsUsable whether parts are read
     * @return {@code false} when the playlist has stayed unchanged for the stall timeout
     * @throws IOException if the wait is interrupted or reading fails
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.Unsupported if the input uses a feature that is not supported
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws InterruptedException if the thread is interrupted
     */
    private boolean reload(boolean partsUsable) throws IOException, MediaException.Malformed,
            MediaException.Unsupported, MediaException.LimitExceeded, InterruptedException {
        var target = playlist.targetMicros();
        if (target <= 0) {
            throw new MediaException.Malformed("the live HLS playlist " + plan.uri() + " has no EXT-X-TARGETDURATION");
        }
        var interval = partsUsable && playlist.partTargetMicros() > 0 ? playlist.partTargetMicros() : target;
        var blocking = playlist.control().canBlockReload();
        if (!changed) {
            var limit = shared.hlsOptions().liveStallTimeout().map(timeout -> timeout.toNanos() / 1000)
                    .orElse(6 * target);
            if (!waited && stalled >= limit) {
                return false;
            }
            if (!waited) {
                sleep(Math.max(1, interval / 2));
                stalled += Math.max(1, interval / 2);
                waited = true;
            }
        } else if (!blocking && !waited) {
            sleep(interval);
            waited = true;
        }
        var uri = plan.uri();
        if (blocking) {
            uri += (uri.indexOf('?') >= 0 ? "&" : "?") + "_HLS_msn=" + nextSequence
                    + (partsUsable ? "&_HLS_part=" + nextPart : "");
        }
        String loaded;
        var failing = true;
        try {
            loaded = HlsDemuxer.fetch(uri, shared.resolver(), shared.options());
            failing = false;
        } catch (InterruptedException exception) {
            failing = false;
            throw exception;
        } finally {
            if (failing) {
                waited = false;
            }
        }
        waited = false;
        if (loaded.equals(text)) {
            changed = false;
            return true;
        }
        var limits = shared.options().limits();
        var lines = HlsPlaylist.lines(loaded, limits);
        if (HlsPlaylist.isMaster(lines)) {
            throw new MediaException.Malformed("the media playlist " + plan.uri() + " is a master playlist");
        }
        var reloaded = HlsPlaylist.media(HlsPlaylist.define(lines, plan.uri(), plan.imported(), limits).lines(),
                plan.uri(), limits);
        playlist = reloaded;
        text = loaded;
        changed = true;
        stalled = 0;
        shift = remap();
        shared.dateRanges().accept(playlist.dateRanges(), shift);
        return true;
    }

    /**
     * Returns the time that moves positions of the reloaded playlist onto the stream's playlist timeline: through the
     * segment of the last segment or part read, or, when the playlist no longer lists it, through its first
     * segment or part, taken to follow the media loaded so far.
     *
     * @return the shift
     */
    private long remap() {
        for (var segment : playlist.segments()) {
            if (segment.sequence() == anchorSequence) {
                return anchorSequenceStart - segment.positionMicros();
            }
        }
        for (var part : playlist.parts()) {
            if (part.segment().sequence() == anchorSequence) {
                return anchorSequenceStart - part.parentPositionMicros();
            }
        }
        long first;
        if (!playlist.segments().isEmpty()) {
            first = playlist.segments().getFirst().positionMicros();
        } else if (!playlist.parts().isEmpty()) {
            first = playlist.parts().getFirst().parentPositionMicros();
        } else {
            first = playlist.endMicros();
        }
        return loadedEnd - first;
    }

    /**
     * Waits.
     *
     * @param micros how long, in microseconds
     * @throws InterruptedException if the thread is interrupted while it waits
     */
    private void sleep(long micros) throws InterruptedException {
        shared.hlsOptions().sleeper().sleep(Duration.of(micros, ChronoUnit.MICROS));
    }

    /**
     * {@inheritDoc}
     *
     * <p>Once its audio and video tracks have packets, the stream reaches the earliest end of their last packets: the
     * media of the next segment continues each track from there. Before, or for a stream of cues, it reaches the end
     * of the segments loaded, placed by the last timed section and the playlist time since.
     */
    @Override
    public long horizonMicros() {
        if (!reached.isEmpty()) {
            var horizon = Long.MAX_VALUE;
            for (var end : reached.values()) {
                horizon = Math.min(horizon, end);
            }
            return horizon;
        }
        return anchorTime + (loadedEnd - anchorPosition);
    }

    @Override
    public ContainerFormat format() {
        return joined.format();
    }

    @Override
    public String formatName() {
        return joined.formatName();
    }

    @Override
    public List<Track> tracks() {
        return tracks;
    }

    @Override
    public Map<String, String> metadata() {
        return joined.metadata();
    }

    @Override
    public Map<String, String> trackMetadata(int trackId) {
        return joined.trackMetadata(trackId);
    }

    @Override
    public Set<TrackDisposition> trackDisposition(int trackId) {
        return joined.trackDisposition(trackId);
    }

    /**
     * {@inheritDoc}
     *
     * <p>A followed live playlist has no known duration: always -1.
     */
    @Override
    public long durationMicros() {
        return -1;
    }

    @Override
    public Packet read() throws IOException, MediaException, InterruptedException {
        var packet = calls.call(joined::read);
        if (packet != null) {
            var track = tracks.get(packet.trackId() - 1);
            var time = packet.dts() != Packet.NO_TIMESTAMP ? packet.dts() : packet.pts();
            if (track.kind() != TrackKind.DATA && time != Packet.NO_TIMESTAMP) {
                try {
                    var end = track.timeBase().toMicros(Math.addExact(time, Math.max(0, packet.duration())));
                    reached.merge(packet.trackId(), end, Math::max);
                } catch (ArithmeticException exception) {
                    // a time past the long range in microseconds bounds nothing
                }
            }
        }
        return packet;
    }

    @Override
    public boolean isSeekable() {
        return false;
    }

    /**
     * {@inheritDoc}
     *
     * @throws UnsupportedOperationException always: a followed live playlist cannot seek
     * @throws IOException if reading the source fails
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public void seek(long micros) throws IOException, MediaException, InterruptedException {
        joined.seek(micros);
    }

    @Override
    public void close() {
        joined.close();
    }
}

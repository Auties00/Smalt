package com.github.auties00.smalt.container.ogg;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.container.AttachedPicture;
import com.github.auties00.smalt.container.Chapter;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.container.internal.Languages;
import com.github.auties00.smalt.container.internal.SeekFilter;
import com.github.auties00.smalt.container.internal.SeekTimes;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.io.ForwardOnlySource;
import com.github.auties00.smalt.internal.io.MeasuredSource;
import com.github.auties00.smalt.internal.io.ReaderCalls;
import com.github.auties00.smalt.internal.io.ReaderState;
import com.github.auties00.smalt.internal.io.SegmentBacked;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.VideoTrack;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Reads Ogg files (RFC 3533) carrying Opus, Vorbis, FLAC, Speex, Theora, VP8 or Kate streams.
 *
 * <p>Every logical stream becomes a track whose identifier is the stream's index in
 * beginning-of-stream order. Opus (RFC 7845), Vorbis, FLAC, Speex, Theora and VP8 ({@code OVP80}) streams are
 * fully mapped: their header packets become the track's codec configuration (the {@code OpusHead}
 * packet; the three Vorbis or Theora headers Xiph-laced; {@code fLaC} plus the FLAC metadata
 * blocks; the Speex header; none for VP8), their comment headers become {@link #metadata()} and
 * {@link #trackMetadata(int)}, and header packets are never returned by {@link #read()}. An Ogg
 * Skeleton stream (versions 3 and 4) becomes a {@link DataTrack} whose configuration is its
 * {@code fishead} packet. A Kate stream (Xiph's Karaoke And Text Encapsulation) becomes a {@link DataTrack} of
 * {@link com.github.auties00.smalt.track.Codec#KATE}, configured with its header packets Xiph-laced, its time base
 * the inverted granule rate and its language the one its identification header declares; its data packets are
 * stamped with the start of their events, which a Kate granule position gives, and a text packet lasts the duration
 * it declares. The message header fields of the {@code fisbone} packets of a Skeleton stream (such as
 * {@code Content-Type}, {@code Role} or {@code Name}) join the {@link #trackMetadata(int)} of the
 * stream they describe, their {@code Language} field gives that track's
 * {@linkplain Track#language() language}, and a stream of an unknown codec, otherwise a
 * {@link DataTrack} whose packets are returned untouched and without timestamps, takes its time
 * base and timestamps from the granule rate and shift its {@code fisbone} declares.
 *
 * <p>Timestamps are in units of each track's time base and follow the granule positions: a
 * stream's first packets are anchored backwards from the first granule position, later packets
 * advance by their durations, and the last packet on the end-of-stream page is shortened to end
 * at that page's granule position (end trimming), the samples it loses being reported as its
 * {@link com.github.auties00.smalt.track.PacketSideData#discardEnd()}. For Opus the pre-skip is subtracted, so the
 * first packet of a stream starting at granule zero is stamped {@code -preSkip} and the decoder's
 * own pre-skip removal makes output start at zero; the first Vorbis packet, which decodes to no
 * output, is stamped to end at zero. Theora timestamps count frames from the granule position's
 * key frame number plus the frames since that key frame, VP8 timestamps count frames from the frame number of
 * the granule position, and Speex timestamps count samples. A
 * track's {@code skipSamples} is non-zero only when a stream starts before granule zero, and its
 * {@code duration} is the exact sample (frame for Theora) a reader ends at, counted from time zero and after the
 * decoder's own priming removal and {@code skipSamples}.
 *
 * <p>Pages that fail their CRC, are truncated, or are separated by garbage are skipped by
 * searching for the next capture pattern; a lost page drops the packet it carried a piece of.
 * Grouped (multiplexed) streams are interleaved in file order. Chained streams, where a new set
 * of beginning-of-stream pages follows the end of the previous link, are exposed sequentially:
 * each link's streams are separate tracks, returned after the previous link's packets, and their
 * timestamps start where the previous link ended, so the concatenated presentation is
 * continuous. {@link #links()} describes every link, with its own tags, chapters and pictures;
 * {@link #durationMicros()} spans every link, {@link #metadata()} and {@link #attachedPictures()}
 * are those of the first link, and {@link #chapters()} holds the chapters of every link on the
 * presentation timeline.
 *
 * <p>Track durations come from the last granule position of every stream. Construction reads the
 * first link's headers and then the last pages of the file, from its end back to the last page of
 * every timestamped stream (at least the last 64 KiB, or everything after the headers when that is
 * shorter), so the pages in between are read once, by {@link #read()}. A file of up to
 * 64 MiB is scanned completely at construction instead, which discovers every chained link, when
 * those last pages do not settle the description: when one of them begins a stream or belongs to
 * a stream that did not start in the first link, when a stream of the first link is not described
 * and anchored by its first pages, when two of its streams share a serial number, or when the last
 * page of a timestamped stream is not within the last 960 KiB. In a larger file whose last pages
 * belong to a stream that did not start in the first link, the links are found by bisection
 * instead: the end of each link is the first page whose serial number none of the link's streams
 * has, the headers of the next link are read there, and the duration of each link comes from its
 * own last pages. In a larger file, a stream whose last page is not within the last 4 MiB of its
 * link has duration {@code -1}. A source of unknown size that has random access is first measured, by
 * probing reads that find its end, and then read as a source of that size. A source of at most 256 KiB that
 * is not in memory is read whole at construction, in one pass, and parsed in place. A larger
 * source that is not in memory is read through a cache of the {@value #MAX_CACHED_BYTES} bytes
 * that follow the headers, which keeps whatever construction reads there after the headers (the
 * last pages of a smaller file, the pages of a full scan) until the demux reaches it, so those
 * bytes are read from the source once even when construction scans the file completely.
 *
 * <p>A chain whose later link reuses a serial number of the link before it, which RFC 3533
 * forbids, is recognized when the file is scanned completely; otherwise that link is recognized
 * only when it begins within the pages examined near the end or on a page that bisection reads,
 * and its packets are not returned when it is not recognized.
 *
 * <p>The comment headers of each link also give its chapters ({@code CHAPTERxxx} and
 * {@code CHAPTERxxxNAME} fields, which are then left out of the tags) and pictures
 * ({@code METADATA_BLOCK_PICTURE} fields, and the {@code PICTURE} blocks of Ogg FLAC).
 *
 * <p>A file of known size can seek, chained or not. {@link #seek(long)} picks the link that plays at
 * the target and, for every timestamped stream of that link, bisects the link on the stream's
 * granule positions to the last of its pages whose granule position is at or before the target (for
 * Theora and VP8, then to the last page before the key frame that page's granule position names), reads the
 * link's headers again, continues reading at the earliest of those pages, and lets every track of
 * the link restart at its last packet at or before the target, as {@link SeekFilter} describes. The
 * packets of the first page read after a seek are stamped back from that page's granule position, so
 * their timestamps are exact, except for the first Vorbis packet, whose duration depends on the block
 * size of a packet that was not read: it is stamped as if that block were long, never later than its
 * true start. A seek that lands on the first data page of a link reads the link as a linear read does,
 * with the same timestamps.
 *
 * <p>A source that reads its input once, front to back (a stream), is told after every page which
 * bytes are no longer needed. The last pages that give the duration, and the scan for chained
 * links, are read only when its size is known and the whole input fits the source's memory budget;
 * otherwise the duration is unknown and construction describes only the first link. {@link #read()}
 * then describes every later link as it reaches it, as {@link Demuxer} allows: before the first
 * packet of a stream of the link, the stream's track is appended to {@link #tracks()} and the link
 * to {@link #links()}, both without a duration, and its chapters to {@link #chapters()}. The link
 * starts where the previous one ends, measured from the last granule positions of the previous
 * link, which RFC 3533 places before the next link, so the packets, track identifiers, tracks
 * (durations aside), tags and link starts are those of a read of the same bytes from memory. Such
 * a source seeks only forward, by reading, whatever its size: a target at or past the end of the
 * packets read so far is reached by reading on and dropping what precedes it, through the links
 * found on the way.
 *
 * @implNote This implementation relies on RFC 3533 section 4, under which every chained logical
 * bitstream has a serial number unique within the physical bitstream: when the pages near the end
 * carry only first-link serial numbers and none begins a stream, the last link is the first, so no
 * other link lies between the headers and the end, and a link ends at the first page of a serial
 * number it does not have. As in libopusfile (BSD-3), the last pages are found by resynchronizing
 * forward from chunk boundaries taken backwards from the end, the chunks doubling from 64 KiB and
 * stopping at the end of the headers, and link boundaries by bisecting on serial numbers. The pages
 * those readers accept are trusted by the demux, which skips their CRC as it does for the pages a
 * full scan accepted.
 */
public final class OggDemuxer implements Demuxer {
    /**
     * The largest file that is scanned completely at construction when its last pages do not
     * settle the durations.
     */
    private static final long MAX_SCANNED_BYTES = 64L << 20;

    /**
     * The byte range below which a seek or a link search stops bisecting and reads the pages in
     * between.
     */
    private static final long BISECTION_STOP = 64 * 1024;

    /**
     * The largest source that is not in memory and is read whole at construction.
     *
     * @implNote This implementation picks twice the buffer a page reader allocates for a source
     * that is not in memory ({@code 2 * OggPageReader.MAX_PAGE_SIZE}, about 128 KiB): a smaller file
     * then costs no more memory than reading it page by page, and the read of its last pages, which
     * would overlap what the page reader already buffered, disappears.
     */
    private static final int MAX_BUFFERED_BYTES = 256 * 1024;

    /**
     * The size of the window after the headers of a source that is not in memory whose bytes are
     * kept from construction to the demux.
     *
     * @implNote This implementation keeps up to 8 MiB, the budget other demuxers of this module
     * give the packets they keep from a construction-time walk: a file that must be scanned
     * completely and fits it is read from the source once instead of twice, while the common
     * case, whose last pages settle the description, keeps only the blocks of its last pages.
     */
    private static final long MAX_CACHED_BYTES = 8L << 20;

    /**
     * The largest prefix of a link read while collecting its headers.
     */
    private static final long MAX_HEADER_BYTES = 16L << 20;

    /**
     * The size of each backwards step when looking for the last pages of a large file.
     */
    private static final int TAIL_CHUNK = 64 * 1024;

    /**
     * The largest suffix examined when looking for the last pages of a large file.
     */
    private static final long MAX_TAIL_BYTES = 4L << 20;

    /**
     * The largest suffix examined when looking for the last pages of a file that is otherwise
     * scanned completely.
     *
     * @implNote This implementation bounds the search at four chunks that double from
     * {@value #TAIL_CHUNK} bytes (64, 128, 256 and 512 KiB, growing as libopusfile's backward search
     * does), so a file whose stream ends far from the end costs at most four extra reads before it
     * is scanned as a whole; the last page of a stream that runs to the end always starts within
     * the last {@value #TAIL_CHUNK} bytes unless garbage follows it.
     */
    private static final long MAX_SETTLED_TAIL_BYTES = 15L * TAIL_CHUNK;

    /**
     * The resource bounds.
     */
    private final MediaLimits limits;

    /**
     * What changes while the demuxer reads.
     */
    private static final class State implements ReaderState<State> {
        /**
         * The parser producing the packets, replaced by a seek.
         */
        private OggParser parser;

        /**
         * What the accessors return.
         */
        private View view;

        /**
         * The filter trimming the packets read after a seek, or {@code null}.
         */
        private SeekFilter filter;

        /**
         * The tracks of the links before the one the last seek by reading targeted, whose packets are
         * dropped.
         */
        private Set<Integer> passedTracks = Set.of();

        /**
         * The target of the last seek by reading while no link that starts after it was met, or {@link Long#MIN_VALUE};
         * a later link that starts at or before it moves the seek into that link.
         */
        private long readingTarget = Long.MIN_VALUE;

        /**
         * The latest end, in microseconds, of a timestamped packet the parser produced, or
         * {@link Long#MIN_VALUE}; tracked only for a source that seeks by reading.
         */
        private long producedMicros = Long.MIN_VALUE;

        @Override
        public void copyFrom(State from) {
            parser = from.parser;
            view = from.view;
            filter = from.filter;
            passedTracks = from.passedTracks;
            readingTarget = from.readingTarget;
            producedMicros = from.producedMicros;
        }
    }

    /**
     * Runs the calls of this demuxer, which an interrupt leaves as it was.
     */
    private final ReaderCalls<State> calls = new ReaderCalls<>(State::new);

    /**
     * The state {@link #calls} saves.
     */
    private final State state = calls.state();

    /**
     * The tracks, in stream order: those described at construction, then those of later links in the order
     * {@link #read()} met them.
     */
    private final List<Track> trackList;

    /**
     * The identifiers of {@link #tracks}.
     */
    private final Set<Integer> trackIds;

    /**
     * The time base of every track, by identifier.
     */
    private final Map<Integer, Rational> timeBases;

    /**
     * The tags of every track, by identifier.
     */
    private final Map<Integer, Map<String, String>> trackTags;

    /**
     * What the accessors return, with the links described so far. A read that describes a link and is then interrupted
     * goes on from there when it is made again, so {@link State#view} follows only when the call ends.
     */
    private View described;

    /**
     * What the demuxer shows of the links it described.
     *
     * @param tracks    the tracks, in container order
     * @param links     the links, in file order
     * @param chapters  the chapters of every link
     * @param trackTags the tags of each track, by its identifier
     */
    private record View(List<Track> tracks, List<OggLink> links, List<Chapter> chapters,
                        Map<Integer, Map<String, String>> trackTags) {
    }

    /**
     * The metadata of the first link.
     */
    private final Map<String, String> metadata;

    /**
     * The duration of every link together, or {@code -1}.
     */
    private final long durationMicros;

    /**
     * The source the parser reads, possibly buffered or cached.
     */
    private final MediaSource input;

    /**
     * The size of {@link #input}, or {@code -1} when unknown.
     */
    private final long size;

    /**
     * Whether {@link #input} reads its input once, front to back.
     */
    private final boolean forwardOnly;

    /**
     * The described links, in file order: those described at construction, then the later links {@link #read()}
     * met, as {@link #describeLate(int)} adds them.
     */
    private final List<Span> spans;

    /**
     * The number of links described at construction, the first entries of {@link #spans}, which are the links whose
     * place in the file is known and that a seek by bisection can reach.
     */
    private final int describedLinks;

    /**
     * The duration of each link described at construction in microseconds, or {@code -1} when unknown.
     */
    private final long[] linkDurations;

    /**
     * The start of every link in microseconds, indexed by link, grown by {@link #linkStarted} as later links begin.
     */
    private long[] linkStarts;

    /**
     * The numbering every parser applies to the described links.
     */
    private final OggParser.Plan plan;

    /**
     * The pictures of the first link.
     */
    private final List<AttachedPicture> pictures;

    /**
     * The increasing offsets of pages whose CRC is known to match, or {@code null}.
     */
    private long[] trustedPages;

    /**
     * The number of valid entries in {@link #trustedPages}.
     */
    private int trustedCount;

    /**
     * Holds a described link and where it lies in the file.
     *
     * @param link the link, as the parser that discovered it saw it
     * @param end the offset where the link ends, the file size for the last link, or {@code -1}
     *            when the size is unknown
     * @param granules the last granule position of every timestamped stream of the link, by serial
     *                 number, or {@code null} to take the parser's
     * @param startMicros the start of the link on the presentation timeline
     * @param tracks the tracks of the link
     */
    private record Span(OggParser.Link link, long end, Map<Integer, Long> granules, long startMicros,
                        List<Track> tracks) {
        /**
         * {@return a copy with the start time and tracks set}
         *
         * @param startMicros the start of the link
         * @param tracks the tracks of the link
         */
        Span with(long startMicros, List<Track> tracks) {
            return new Span(link, end, granules, startMicros, tracks);
        }
    }

    /**
     * Constructs a demuxer over {@code source} with {@link DemuxerOptions#defaults()}.
     *
     * @param source the input, not closed by this demuxer
     * @throws IOException if reading fails
     * @throws MediaException.Malformed if no logical stream is found or a header is invalid
     * @throws MediaException.Unsupported if a stream uses an unsupported header version
     * @throws MediaException.LimitExceeded if a stream exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public OggDemuxer(MediaSource source) throws IOException, MediaException, InterruptedException {
        this(source, DemuxerOptions.defaults());
    }

    /**
     * Constructs a demuxer over {@code source} that enforces the limits of {@code options}.
     *
     * @param source the input, not closed by this demuxer
     * @param options the demuxing options
     * @throws IOException if reading fails
     * @throws MediaException.Malformed if no logical stream is found or a header is invalid
     * @throws MediaException.Unsupported if a stream uses an unsupported header version
     * @throws MediaException.LimitExceeded if a stream exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public OggDemuxer(MediaSource source, DemuxerOptions options) throws IOException, MediaException,
            InterruptedException {
        this(source, options.limits());
    }

    private OggDemuxer(MediaSource source, MediaLimits limits) throws IOException, MediaException.Malformed,
            MediaException.Unsupported.Feature, MediaException.LimitExceeded, InterruptedException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(limits, "limits");
        this.limits = limits;
        source = buffered(MeasuredSource.measure(source));
        CachingSource cache = null;
        if (!SegmentBacked.isInMemory(source) && !ForwardOnlySource.isForwardOnly(source) && source.size() >= 0) {
            cache = new CachingSource(source, Math.min(MAX_CACHED_BYTES, limits.maxBytes()));
            source = cache;
        }
        state.parser = new OggParser(source, limits, false);
        while (!linkReady(state.parser) && state.parser.position() < MAX_HEADER_BYTES && state.parser.pump()) {
            // the headers of the first link are consumed as the pages arrive
        }
        if (state.parser.streams.isEmpty()) {
            throw new MediaException.Malformed("no Ogg logical stream found");
        }
        if (cache != null) {
            cache.start(state.parser.position());
        }
        for (var stream : state.parser.streams) {
            if (stream.link == 0 && stream.mapping != null && !stream.headersDone) {
                throw new MediaException.Malformed("incomplete headers in Ogg logical stream " + stream.index);
            }
        }
        var size = source.size();
        var firstLink = state.parser.link(0);
        var found = new ArrayList<Span>();
        var reachable = ForwardOnlySource.isCheapToReach(source, size);
        if (size >= 0 && size <= MAX_SCANNED_BYTES && reachable) {
            var tail = settledTail(source, size);
            if (tail != null) {
                var granules = new HashMap<Integer, Long>();
                for (var stream : firstLink.streams) {
                    granules.put(stream.serial, tail.granules().getOrDefault(stream.serial, stream.lastGranule));
                }
                found.add(new Span(firstLink, size, granules, 0, List.of()));
                trust(tail.pages(), tail.pageCount());
            } else {
                var scanner = scan(source, limits);
                for (var index = 0; index < scanner.links.size(); index++) {
                    var end = index + 1 < scanner.links.size() ? scanner.links.get(index + 1).start : size;
                    found.add(new Span(scanner.links.get(index), end, null, 0, List.of()));
                }
                trust(scanner.recordedPages(), scanner.recordedCount());
            }
        } else if (size > MAX_SCANNED_BYTES && reachable) {
            var serials = serials(firstLink);
            var tail = tail(source, size, 0, serials, serials, false);
            if (tail != null) {
                found.add(new Span(firstLink, size, tail.granules(), 0, List.of()));
                trust(tail.pages(), tail.pageCount());
            } else {
                found.addAll(discover(source, size, firstLink));
            }
        } else {
            found.add(new Span(firstLink, -1, null, 0, List.of()));
        }
        var known = found.getLast().end() >= 0;
        var result = new ArrayList<Track>();
        var ids = new HashSet<Integer>();
        var bases = new HashMap<Integer, Rational>();
        var tags = new HashMap<Integer, Map<String, String>>();
        var durations = new long[found.size()];
        var linkTracks = new ArrayList<List<Track>>();
        for (var index = 0; index < found.size(); index++) {
            var span = found.get(index);
            var spanTracks = new ArrayList<Track>();
            var linkDuration = -1L;
            for (var stream : span.link().streams) {
                if (stream.mapping == null || !stream.headersDone) {
                    continue;
                }
                var lastGranule = !known ? -1 : span.granules() == null ? stream.lastGranule
                        : span.granules().getOrDefault(stream.serial, -1L);
                var track = describe(stream, lastGranule);
                linkDuration = Math.max(linkDuration, endMicros(stream, lastGranule));
                spanTracks.add(track);
                result.add(track);
                ids.add(stream.index);
                bases.put(stream.index, track.timeBase());
                tags.put(stream.index, Collections.unmodifiableMap(stream.trackTags()));
            }
            durations[index] = linkDuration;
            linkTracks.add(spanTracks);
        }
        if (result.isEmpty()) {
            throw new MediaException.Malformed("no complete Ogg logical stream found");
        }
        var starts = new long[found.size()];
        for (var index = 1; index < found.size(); index++) {
            starts[index] = starts[index - 1] + Math.max(0, durations[index - 1]);
            // the packets of a link are stamped on the timeline of the whole file, and so are the ends of its tracks
            var moved = new ArrayList<Track>();
            for (var track : linkTracks.get(index)) {
                moved.add(endingLater(track, starts[index]));
                result.set(result.indexOf(track), moved.getLast());
            }
            linkTracks.set(index, moved);
        }
        var total = starts[found.size() - 1] + Math.max(0, durations[found.size() - 1]);
        this.durationMicros = known && total > 0 ? total : -1;
        var planStarts = new long[found.size()];
        var planIndexes = new int[found.size()];
        var streamCount = 0;
        var spans = new ArrayList<Span>();
        var described = new ArrayList<OggLink>();
        var allChapters = new ArrayList<Chapter>();
        for (var index = 0; index < found.size(); index++) {
            var span = found.get(index).with(starts[index], List.copyOf(linkTracks.get(index)));
            spans.add(span);
            planStarts[index] = span.link().start;
            planIndexes[index] = span.link().streams.getFirst().index;
            streamCount = Math.max(streamCount, span.link().streams.getLast().index + 1);
            var linkDuration = known ? durations[index] : -1;
            var linkChapters = new ArrayList<Chapter>();
            for (var chapter : span.link().annotations.chapters(linkDuration)) {
                linkChapters.add(Chapter.of(chapter.startMicros() + starts[index], chapter.endMicros() + starts[index],
                        chapter.title().orElse(null)));
            }
            allChapters.addAll(linkChapters);
            var trackList = new ArrayList<Integer>();
            for (var track : span.tracks()) {
                trackList.add(track.id());
            }
            described.add(new OggLink(starts[index], linkDuration, trackList, span.link().metadata(), linkChapters,
                    span.link().annotations.pictures()));
        }
        this.plan = new OggParser.Plan(planStarts, planIndexes, streamCount);
        this.linkStarts = starts;
        this.describedLinks = found.size();
        this.linkDurations = known ? durations : new long[found.size()];
        if (!known) {
            Arrays.fill(linkDurations, -1);
        }
        state.parser.setPlan(plan);
        state.parser.setLinkStarts(starts);
        state.parser.observeLinks(this::linkStarted);
        if (trustedPages != null) {
            state.parser.trustPages(trustedPages, trustedCount);
        }
        this.spans = spans;
        var links = List.copyOf(described);
        this.trackList = result;
        var tracks = List.copyOf(result);
        this.trackIds = ids;
        this.timeBases = bases;
        this.trackTags = tags;
        this.metadata = links.getFirst().metadata();
        this.described = new View(tracks, links, List.copyOf(allChapters), Map.copyOf(tags));
        state.view = this.described;
        this.pictures = links.getFirst().pictures();
        this.input = source;
        this.size = size;
        this.forwardOnly = ForwardOnlySource.isForwardOnly(source);
        if (cache != null) {
            cache.seal();
        }
    }

    /**
     * Describes a stream as a track.
     *
     * <p>The track's {@code skipSamples} comes from the stream's first timestamp whenever the stream is anchored; its
     * duration, the time of the last granule position, only when that granule position is
     * known, and neither when the stream would end before it starts.
     *
     * @param stream a stream whose headers are complete
     * @param lastGranule the last granule position of the stream, or {@code -1} when unknown
     * @return the track
     */
    private static Track describe(OggParser.Stream stream, long lastGranule) {
        var mapping = stream.mapping;
        var duration = -1L;
        var skip = 0L;
        if (mapping.timestamped() && stream.anchored) {
            var start = stream.firstTimestamp + mapping.decoderDelay();
            skip = Math.max(0, -start);
            if (lastGranule != -1) {
                duration = mapping.granuleToTime(lastGranule);
                if (duration < Math.max(0, start)) {
                    duration = -1;
                    skip = 0;
                }
            }
        }
        return withLanguage(mapping.track(stream.index, duration, skip), stream.skeletonLanguage());
    }

    /**
     * {@return a track whose known end lies later}
     *
     * @param track the track to move
     * @param micros how much later, in microseconds
     */
    private static Track endingLater(Track track, long micros) {
        if (track.duration() < 0 || micros == 0) {
            return track;
        }
        var end = track.duration() + Rational.MICROSECONDS.rescale(micros, track.timeBase());
        return switch (track) {
            case AudioTrack audio -> audio.toBuilder().duration(end).build();
            case VideoTrack video -> video.toBuilder().duration(end).build();
            case DataTrack data -> data.toBuilder().duration(end).build();
        };
    }

    /**
     * Returns where a stream ends on its link's timeline.
     *
     * @param stream a stream whose headers are complete
     * @param lastGranule the last granule position of the stream, or {@code -1} when unknown
     * @return the time of the last granule position in microseconds, or {@code -1} when the stream is not
     *         timestamped, not anchored, its last granule position is unknown, or it would end before it starts
     */
    private static long endMicros(OggParser.Stream stream, long lastGranule) {
        var mapping = stream.mapping;
        if (!mapping.timestamped() || !stream.anchored || lastGranule == -1) {
            return -1;
        }
        var end = mapping.granuleToTime(lastGranule);
        if (end - Math.max(0, stream.firstTimestamp + mapping.decoderDelay()) < 0) {
            return -1;
        }
        return mapping.timeBase().toMicros(end);
    }

    /**
     * Gives a link that no earlier link start covers its start on the presentation timeline, where the link before it
     * ends.
     *
     * <p>RFC 3533 section 4 places a chained link after every page of the link before it, so when the parser starts
     * a link the last granule positions of the previous one are final, and the start is the one a construction that
     * described both links computes.
     *
     * @param reader the parser that started the link
     * @param link the link at its first beginning-of-stream page
     * @param previous the link before it, or {@code null}
     */
    private void linkStarted(OggParser reader, OggParser.Link link, OggParser.Link previous) {
        if (link.index < linkStarts.length) {
            return;
        }
        var start = 0L;
        if (previous != null && previous.index < linkStarts.length) {
            start = linkStarts[previous.index] + Math.max(0, linkDuration(previous));
        }
        var grown = Arrays.copyOf(linkStarts, link.index + 1);
        Arrays.fill(grown, linkStarts.length, grown.length, start);
        linkStarts = grown;
        reader.setLinkStarts(grown);
    }

    /**
     * Returns the duration of a link: the one construction measured when it described the link with its end, and
     * otherwise the latest end of the link's streams as a parser that read the whole link saw it.
     *
     * @param link a link a parser read to its end
     * @return the duration in microseconds, or {@code -1} when unknown
     */
    private long linkDuration(OggParser.Link link) {
        if (link.index < describedLinks && spans.get(link.index).end() >= 0) {
            return linkDurations[link.index];
        }
        var duration = -1L;
        for (var stream : link.streams) {
            if (stream.mapping != null && stream.headersDone) {
                duration = Math.max(duration, endMicros(stream, stream.lastGranule));
            }
        }
        return duration;
    }

    /**
     * Describes a stream of a link that was not described at construction, as {@link #read()} meets its first packet.
     *
     * <p>The stream's track is appended to {@link #tracks()}, and its link to {@link #links()} the first time one of
     * its streams is described, without a duration; its tags and chapters join the description. During a seek by
     * reading, a link that starts at or before the target moves the seek into it, and the tracks of a link that
     * starts later join the seek filter.
     *
     * @param trackId the identifier of the packet's stream
     * @return {@code true} when the stream is now described, {@code false} when it belongs to a link described at
     *         construction or its headers are incomplete
     */
    private boolean describeLate(int trackId) {
        var stream = state.parser.stream(trackId);
        if (stream == null || stream.link < describedLinks || stream.mapping == null || !stream.headersDone) {
            return false;
        }
        var owner = stream.owner;
        var position = -1;
        for (var index = describedLinks; index < spans.size(); index++) {
            if (spans.get(index).link().index == owner.index) {
                position = index;
            }
        }
        var start = owner.index < linkStarts.length ? linkStarts[owner.index] : 0;
        var track = describe(stream, -1);
        var fresh = position < 0;
        var linkTracks = new ArrayList<Track>();
        if (fresh) {
            position = spans.size();
            spans.add(new Span(owner, -1, null, start, List.of()));
        } else {
            linkTracks.addAll(spans.get(position).tracks());
        }
        linkTracks.add(track);
        spans.set(position, spans.get(position).with(start, List.copyOf(linkTracks)));
        trackList.add(track);
        trackIds.add(track.id());
        timeBases.put(track.id(), track.timeBase());
        trackTags.put(track.id(), Collections.unmodifiableMap(stream.trackTags()));
        var linkChapters = new ArrayList<Chapter>();
        for (var chapter : owner.annotations.chapters(-1)) {
            linkChapters.add(Chapter.of(chapter.startMicros() + start, chapter.endMicros() + start,
                    chapter.title().orElse(null)));
        }
        var ids = new ArrayList<Integer>();
        for (var described : linkTracks) {
            ids.add(described.id());
        }
        var links = new ArrayList<>(this.described.links());
        var entry = new OggLink(start, -1, ids, owner.metadata(), linkChapters, owner.annotations.pictures());
        if (fresh) {
            links.add(entry);
        } else {
            links.set(position, entry);
        }
        var allChapters = new ArrayList<Chapter>();
        for (var link : links) {
            allChapters.addAll(link.chapters());
        }
        described = new View(List.copyOf(trackList), List.copyOf(links), List.copyOf(allChapters),
                Map.copyOf(trackTags));
        if (fresh && state.readingTarget != Long.MIN_VALUE && start <= state.readingTarget) {
            var passed = new HashSet<>(state.passedTracks);
            for (var index = 0; index < position; index++) {
                for (var earlier : spans.get(index).tracks()) {
                    passed.add(earlier.id());
                }
            }
            state.passedTracks = passed;
            state.filter = new SeekFilter(List.of(track), state.readingTarget);
        } else {
            if (fresh) {
                state.readingTarget = Long.MIN_VALUE;
            }
            if (state.filter != null) {
                state.filter.addTrack(track);
            } else if (state.readingTarget != Long.MIN_VALUE) {
                // a stream of the link the seek moved into whose first page follows the end of the filter
                state.filter = new SeekFilter(List.of(track), state.readingTarget);
            }
        }
        return true;
    }

    /**
     * Gives a track the language of its Ogg Skeleton description.
     *
     * @param track the track as its mapping describes it
     * @param language the BCP 47 tag of the {@code fisbone} {@code Language} field, or {@code null}
     * @return the track with its language set, or {@code track} itself when there is none
     */
    private static Track withLanguage(Track track, String language) {
        if (language == null) {
            return track;
        }
        var code = Languages.bibliographicCode(language.strip());
        if (code.equals("und")) {
            return track;
        }
        return switch (track) {
            case AudioTrack audio -> audio.toBuilder().language(code).build();
            case VideoTrack video -> video.toBuilder().language(code).build();
            case DataTrack data -> data.toBuilder().language(code).build();
        };
    }

    /**
     * Remembers the pages whose CRC every parser may skip.
     *
     * @param offsets the increasing offsets of pages a reader over the input accepted, or {@code null}
     * @param count the number of valid entries
     */
    private void trust(long[] offsets, int count) {
        this.trustedPages = offsets;
        this.trustedCount = count;
    }

    /**
     * Reads a small source that is not in memory whole, so that it is parsed in place.
     *
     * @param source the file
     * @return an in-memory source over the file's bytes, or {@code source} itself when it is in
     *         memory, larger than {@value #MAX_BUFFERED_BYTES} bytes, or of unknown size
     */
    private static MediaSource buffered(MediaSource source) throws IOException, InterruptedException {
        var size = source.size();
        if (size < 0 || size > MAX_BUFFERED_BYTES || SegmentBacked.isInMemory(source)) {
            return source;
        }
        var bytes = new byte[(int) size];
        var length = ForwardOnlySource.readOnce(source, 0, bytes, 0, bytes.length);
        return MediaSource.of(bytes, 0, length);
    }

    /**
     * Returns whether the streams of the first link a parser reads are all described and anchored.
     *
     * @param reader a parser started at the first page of a link
     * @return {@code true} once pumping more pages is unnecessary to describe the link
     */
    private static boolean linkReady(OggParser reader) {
        if (reader.link > reader.firstLink || reader.exhausted) {
            return true;
        }
        if (!reader.linkHeadersDone) {
            return false;
        }
        return reader.streamsReady();
    }

    /**
     * Scans the whole file to discover every link and the last granule position of every stream.
     *
     * <p>The scanner records the pages it accepts, which every parser of the demux then trusts.
     *
     * @param source the file
     * @param limits the resource bounds
     * @return the scanner, whose links are every link of the file
     */
    private static OggParser scan(MediaSource source, MediaLimits limits) throws IOException,
            MediaException.Malformed, MediaException.Unsupported.Feature, MediaException.LimitExceeded,
            InterruptedException {
        var scanner = new OggParser(source, limits, true);
        scanner.recordPages();
        while (scanner.pump()) {
            // pages are only examined for their headers and granule positions
        }
        return scanner;
    }

    /**
     * Finds the links of a large chained file by bisection.
     *
     * <p>Starting from the first link, each link ends at the first page after its headers whose
     * serial number none of its streams has (or that begins a stream); the headers of the next
     * link are read there, until the pages near the end of the file carry only serial numbers of
     * the current link. The last granule positions of each link come from its own last pages.
     *
     * @param source the file
     * @param size the file size
     * @param first the first link, as the demux parser read it
     * @return every link found, in file order
     */
    private List<Span> discover(MediaSource source, long size, OggParser.Link first) throws IOException,
            MediaException.Malformed, MediaException.Unsupported.Feature, MediaException.LimitExceeded,
            InterruptedException {
        var found = new ArrayList<Span>();
        var link = first;
        while (true) {
            var serials = serials(link);
            var wanted = timestamped(link);
            var last = tail(source, size, link.dataStart, serials, wanted, false);
            if (last != null) {
                found.add(new Span(link, size, last.granules(), 0, List.of()));
                return found;
            }
            // the data of an unknown codec starts on its first page, so the link's own beginning-of-stream pages are
            // skipped explicitly
            var boundary = boundary(source, Math.max(link.dataStart, link.beginningsEnd), size, serials);
            if (boundary < 0) {
                found.add(new Span(link, size, Map.of(), 0, List.of()));
                return found;
            }
            var own = tail(source, boundary, link.dataStart, serials, wanted, false);
            found.add(new Span(link, boundary, own == null ? Map.of() : own.granules(), 0, List.of()));
            var nextIndex = link.streams.getLast().index + 1;
            var headers = new OggParser(source, limits, true, boundary, nextIndex, link.index + 1);
            while (!linkReady(headers) && headers.position() - boundary < MAX_HEADER_BYTES && headers.pump()) {
                // the headers of the next link are consumed as the pages arrive
            }
            var next = headers.link(link.index + 1);
            if (next == null || next.streams.isEmpty()) {
                return found;
            }
            for (var stream : next.streams) {
                if (stream.mapping != null && !stream.headersDone) {
                    throw new MediaException.Malformed("incomplete headers in Ogg logical stream " + stream.index);
                }
            }
            link = next;
        }
    }

    /**
     * Finds where a link ends: the first page at or after an offset that belongs to no stream of
     * the link or begins a stream.
     *
     * @param source the file
     * @param low the offset of a page of the link after its beginning-of-stream pages
     * @param high the offset where the search stops
     * @param serials the serial numbers of the link's streams
     * @return the offset of that page, or {@code -1} when every page up to {@code high} belongs to the link
     */
    private static long boundary(MediaSource source, long low, long high, Set<Integer> serials) throws IOException,
            InterruptedException {
        var foreign = -1L;
        while (high - low > BISECTION_STOP) {
            var middle = low + (high - low) / 2;
            var reader = new OggPageReader(source, middle, high);
            if (!reader.next()) {
                high = middle;
                continue;
            }
            if (serials.contains(reader.serial) && (reader.flags & OggPageReader.FLAG_BOS) == 0) {
                low = reader.position();
            } else {
                foreign = reader.pageOffset;
                high = reader.pageOffset;
            }
        }
        var reader = new OggPageReader(source, low, foreign >= 0 ? foreign + 1 : high);
        while (reader.next()) {
            if (!serials.contains(reader.serial) || (reader.flags & OggPageReader.FLAG_BOS) != 0) {
                return reader.pageOffset;
            }
        }
        return foreign;
    }

    /**
     * Holds what a search of the last pages of a file found.
     *
     * @param granules  the last granule position of every wanted stream found, keyed by serial
     *                  number
     * @param pages     the increasing offsets of the pages the search accepted, whose CRC
     *                  {@link State#parser} can then skip, in the first {@code pageCount} entries
     * @param pageCount the number of valid entries in {@code pages}
     */
    private record Tail(Map<Integer, Long> granules, long[] pages, int pageCount) {
    }

    /**
     * Returns the serial numbers of a link's streams.
     *
     * @param link a described link
     * @return the serial numbers
     */
    private static Set<Integer> serials(OggParser.Link link) {
        var serials = new HashSet<Integer>();
        for (var stream : link.streams) {
            serials.add(stream.serial);
        }
        return serials;
    }

    /**
     * Returns the serial numbers of a link's timestamped streams.
     *
     * @param link a described link
     * @return the serial numbers
     */
    private static Set<Integer> timestamped(OggParser.Link link) {
        var serials = new HashSet<Integer>();
        for (var stream : link.streams) {
            if (stream.mapping != null && stream.mapping.timestamped()) {
                serials.add(stream.serial);
            }
        }
        return serials;
    }

    /**
     * Finds the last granule position of every timestamped stream of a file whose only link is
     * the first, without reading the pages between the headers and the end.
     *
     * <p>The result is what a scan of the whole file would record, provided the file follows
     * RFC 3533. It is {@code null}, and the file must be scanned, unless the headers were read
     * without meeting a second link, every stream of the first link is described and anchored (so
     * later pages only move its last granule position), no two streams share a serial number, and
     * the pages from the end back to the last page of every timestamped stream, which must lie
     * within {@value #MAX_SETTLED_TAIL_BYTES} bytes of the end, carry only first-link serial
     * numbers and never begin a stream. The search stops at the end of the headers, where
     * {@link State#parser} stopped; a stream that has no page with a granule position after that point
     * keeps the parser's last granule position, which is then final, and so does every stream when
     * the parser already reached the end of the file.
     *
     * @param source the file
     * @param size   the file size
     * @return the last granule positions found after the headers and the pages accepted on the
     *         way, or {@code null} when the file must be scanned
     */
    private Tail settledTail(MediaSource source, long size) throws IOException, InterruptedException {
        if (state.parser.link != 0) {
            return null;
        }
        if (state.parser.exhausted) {
            return new Tail(Map.of(), new long[0], 0);
        }
        var serials = new HashSet<Integer>();
        var wanted = new HashSet<Integer>();
        for (var stream : state.parser.streams) {
            var mapping = stream.mapping;
            if (mapping == null || !stream.headersDone || mapping.timestamped() && !stream.anchored
                    || !serials.add(stream.serial)) {
                return null;
            }
            if (mapping.timestamped()) {
                wanted.add(stream.serial);
            }
        }
        return tail(source, size, state.parser.position(), serials, wanted, true);
    }

    /**
     * Finds the last granule position of streams from the end of a file or link.
     *
     * <p>The range is examined in chunks taken backwards from its end, each read by a page reader
     * that resynchronizes from the chunk's start and returns the pages starting inside the chunk,
     * until a page was found and every wanted stream has a page with a granule position, the
     * chunks reach {@code floor}, or the search limit is reached. The pages of the last chunk that
     * holds any page are therefore always checked against {@code serials}, even when no stream is
     * wanted. A lenient search uses chunks of {@value #TAIL_CHUNK} bytes and examines at most
     * {@value #MAX_TAIL_BYTES} bytes; a strict one doubles its chunks from {@value #TAIL_CHUNK}
     * bytes and examines at most {@value #MAX_SETTLED_TAIL_BYTES} bytes. The offsets of the
     * accepted pages of at least {@value OggPageReader#MIN_RECORDED_PAGE} bytes are returned too,
     * since their CRC is known to match.
     *
     * @param source  the file
     * @param size    the offset where the range ends
     * @param floor   the offset of a page boundary below which nothing is examined
     * @param serials the serial numbers the pages may carry
     * @param wanted  the serial numbers whose last granule position is wanted
     * @param strict  whether a page that begins a stream, or reaching the search limit before
     *                every wanted stream is found, makes the search fail
     * @return the last granule position of every wanted stream found and the accepted pages, or
     *         {@code null} when a page carries a serial number outside {@code serials} or a strict
     *         search fails
     */
    private static Tail tail(MediaSource source, long size, long floor, Set<Integer> serials, Set<Integer> wanted,
                             boolean strict) throws IOException, InterruptedException {
        var granules = new HashMap<Integer, Long>();
        var chunks = new ArrayList<OggPageReader>();
        var end = size;
        var found = false;
        var chunkSize = (long) TAIL_CHUNK;
        while (end > floor && (!found || granules.size() < wanted.size())) {
            if (size - end >= (strict ? MAX_SETTLED_TAIL_BYTES : MAX_TAIL_BYTES)) {
                if (strict) {
                    return null;
                }
                break;
            }
            var start = Math.max(floor, end - chunkSize);
            if (strict) {
                chunkSize *= 2;
            }
            var reader = new OggPageReader(source, start, end);
            reader.recordPages();
            chunks.add(reader);
            var chunk = new HashMap<Integer, Long>();
            while (reader.next()) {
                if (!serials.contains(reader.serial) || strict && (reader.flags & OggPageReader.FLAG_BOS) != 0) {
                    return null;
                }
                found = true;
                if (reader.granule != -1 && wanted.contains(reader.serial)) {
                    chunk.put(reader.serial, reader.granule);
                }
            }
            for (var entry : chunk.entrySet()) {
                granules.putIfAbsent(entry.getKey(), entry.getValue());
            }
            end = start;
        }
        var count = 0;
        for (var reader : chunks) {
            count += reader.recordedCount();
        }
        var pages = new long[count];
        var filled = 0;
        for (var index = chunks.size() - 1; index >= 0; index--) {
            var reader = chunks.get(index);
            System.arraycopy(reader.recordedPages(), 0, pages, filled, reader.recordedCount());
            filled += reader.recordedCount();
        }
        return new Tail(granules, pages, count);
    }

    @Override
    public ContainerFormat format() {
        return ContainerFormat.OGG;
    }

    @Override
    public List<Track> tracks() {
        return state.view.tracks();
    }

    @Override
    public Map<String, String> metadata() {
        return metadata;
    }

    /**
     * {@inheritDoc}
     *
     * <p>The tags of an Ogg track are its stream's comment header, without the chapter and picture
     * fields, followed by the message header fields of its Ogg Skeleton {@code fisbone} that the
     * comments do not name.
     */
    @Override
    public Map<String, String> trackMetadata(int trackId) {
        return state.view.trackTags().getOrDefault(trackId, Map.of());
    }

    @Override
    public long durationMicros() {
        return durationMicros;
    }

    @Override
    public List<Chapter> chapters() {
        return state.view.chapters();
    }

    @Override
    public List<AttachedPicture> attachedPictures() {
        return pictures;
    }

    /**
     * Returns the links of the file found so far, in file order.
     *
     * <p>A file that is not chained has one link. When the source reads its input once and its size
     * is unknown or the whole input does not fit its memory budget, construction describes only the
     * first link, and each later link joins the list, with a duration of {@code -1}, when
     * {@link #read()} reaches it.
     *
     * @return the links; unmodifiable and never empty
     */
    public List<OggLink> links() {
        return state.view.links();
    }

    /**
     * {@inheritDoc}
     *
     * <p>A packet of a chained link that construction did not describe is preceded by the
     * description of the link's stream, which {@link #tracks()} and {@link #links()} then list.
     *
     * @throws IOException {@inheritDoc}
     * @throws MediaException.Malformed {@inheritDoc}
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public Packet read() throws IOException, MediaException, InterruptedException {
        return calls.call(this::readNextPacket);
    }

    private Packet readNextPacket() throws IOException, MediaException, InterruptedException {
        try {
            return nextFilteredPacket();
        } finally {
            state.view = described;
        }
    }

    private Packet nextFilteredPacket() throws IOException, MediaException, InterruptedException {
        while (true) {
            if (state.filter != null) {
                var packet = state.filter.poll();
                if (packet != null) {
                    return packet;
                }
                if (state.filter.isTransparent()) {
                    state.filter = null;
                }
            }
            // reading may describe a later link, which can start a filter for a seek by reading
            var next = nextPacket();
            if (state.filter == null) {
                return next;
            }
            if (next == null) {
                state.filter.finish();
            } else {
                state.filter.offer(next);
            }
            calls.progress();
        }
    }

    /**
     * Returns the next packet of a described track in file order, without the seek filter.
     *
     * @return the packet, or {@code null} at the end of the input
     */
    private Packet nextPacket() throws IOException, MediaException.Malformed, MediaException.Unsupported.Feature,
            MediaException.LimitExceeded, InterruptedException {
        while (true) {
            var packet = state.parser.output.poll();
            if (packet != null) {
                if (!trackIds.contains(packet.trackId()) && !describeLate(packet.trackId())) {
                    continue;
                }
                if (seeksByReading() && packet.pts() != Packet.NO_TIMESTAMP) {
                    var end = packet.pts() + Math.max(0, packet.duration());
                    state.producedMicros = Math.max(state.producedMicros,
                            timeBases.get(packet.trackId()).toMicros(end));
                }
                if (!state.passedTracks.contains(packet.trackId())) {
                    return packet;
                }
                continue;
            }
            if (!state.parser.pump() && state.parser.output.isEmpty()) {
                return null;
            }
            // the packets of the page wait in the parser: an interrupted call goes on from them
            calls.release(input, state.parser.position());
            calls.progress();
        }
    }

    /**
     * Returns whether a seek reads its way to the target instead of bisecting the file.
     *
     * @return {@code true} for a source of unknown size or one that reads its input once
     */
    private boolean seeksByReading() {
        return size < 0 || forwardOnly;
    }

    /**
     * {@inheritDoc}
     *
     * @return {@code true} when a stream is timestamped and the source has random access; a source
     *         that reads its input once seeks only forward and reports {@code false}
     */
    @Override
    public boolean isSeekable() {
        return !forwardOnly && hasTimestamps();
    }

    /**
     * Returns whether a described stream is timestamped.
     *
     * @return {@code true} when a track can be positioned in time
     */
    private boolean hasTimestamps() {
        for (var span : spans) {
            for (var stream : span.link().streams) {
                if (trackIds.contains(stream.index) && stream.mapping.timestamped()) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * {@inheritDoc}
     *
     * <p>On a source that reads its input once, a target at or past the end of every packet read
     * so far is reached by reading on. A Theora or VP8 stream restarts at the key frame at or before the
     * target, which may precede the packets read, so such a source with a Theora or VP8 stream seeks only
     * before its first packet is read.
     *
     * @throws UnsupportedOperationException if no stream is timestamped
     * @throws IOException if reading the source fails
     * @throws MediaException.Unsupported if the source reads its input once and the target precedes the end of the
     * packets read or a packet of a link with a Theora or VP8 stream was read
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public void seek(long micros) throws IOException, MediaException, InterruptedException {
        calls.seek(() -> seekTo(micros));
    }

    private void seekTo(long micros) throws IOException, MediaException, InterruptedException {
        if (!hasTimestamps()) {
            throw new UnsupportedOperationException("this Ogg file cannot seek: no stream is timestamped");
        }
        if (seeksByReading()) {
            seekByReading(micros);
            return;
        }
        state.readingTarget = Long.MIN_VALUE;
        var span = spans.get(linkAt(micros, describedLinks));
        var position = span.end();
        var located = false;
        for (var stream : span.link().streams) {
            if (!trackIds.contains(stream.index) || !stream.mapping.timestamped()) {
                continue;
            }
            var mapping = stream.mapping;
            var target = SeekTimes.floor(micros, mapping.timeBase())
                    - Rational.MICROSECONDS.rescale(span.startMicros(), mapping.timeBase());
            var page = locatePage(span, stream, target);
            if (page[1] != -1) {
                var keyframe = mapping.keyframeTime(page[1]);
                if (keyframe < mapping.granuleToTime(page[1])) {
                    page = locatePage(span, stream, keyframe);
                }
            }
            position = Math.min(position, page[0]);
            located = true;
        }
        if (!located) {
            position = span.link().dataStart;
        }
        var replacement = parserAt(span);
        if (position > span.link().dataStart) {
            replacement.reposition(position);
        }
        state.parser = replacement;
        state.filter = new SeekFilter(span.tracks(), micros);
        state.passedTracks = Set.of();
    }

    /**
     * Seeks a source of unknown size, or one that reads its input once, by reading.
     *
     * @param micros the target
     * @throws MediaException.Unsupported.Feature if the source reads its input once and the target precedes
     *                                    the end of the packets read
     */
    private void seekByReading(long micros) throws MediaException.Unsupported.Feature {
        if (forwardOnly && state.producedMicros != Long.MIN_VALUE && hasKeyFrameVideo()) {
            throw new MediaException.Unsupported.Feature("seek",
                    "an Ogg stream with Theora or VP8 video that is read once"
                    + " cannot seek after a packet was read");
        }
        if (micros < state.producedMicros) {
            if (forwardOnly) {
                throw new MediaException.Unsupported.Feature("seek",
                        "an Ogg stream that is read once cannot seek backward");
            }
            state.parser = newParser(spans.getFirst());
            state.producedMicros = Long.MIN_VALUE;
        }
        var index = linkAt(micros, spans.size());
        var kept = new ArrayList<Track>();
        var passed = new HashSet<Integer>();
        for (var link = 0; link < spans.size(); link++) {
            for (var track : spans.get(link).tracks()) {
                if (link < index) {
                    passed.add(track.id());
                } else {
                    kept.add(track);
                }
            }
        }
        state.filter = new SeekFilter(kept, micros);
        state.passedTracks = passed;
        state.readingTarget = micros;
    }

    /**
     * Returns whether a link holds a Theora or VP8 stream, whose decoding restarts at a key frame.
     *
     * @return {@code true} when a track of a link is Theora or VP8 video
     */
    private boolean hasKeyFrameVideo() {
        for (var span : spans) {
            for (var track : span.tracks()) {
                if (track.codec() == Codec.THEORA || track.codec() == Codec.VP8) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Returns the link that plays at a time: the last whose start is at or before it, or the first.
     *
     * @param micros the time
     * @param count the number of leading links of {@link #spans} to consider
     * @return the index of the link in {@link #spans}
     */
    private int linkAt(long micros, int count) {
        var index = 0;
        for (var candidate = 1; candidate < count; candidate++) {
            if (spans.get(candidate).startMicros() <= micros) {
                index = candidate;
            }
        }
        return index;
    }

    /**
     * Creates a parser that has read the headers of a link and stands at its first data page.
     *
     * <p>The data packets completed on the pages that also carry headers (a page that ends one
     * stream's headers and starts its audio, or the data pages of a stream whose headers ended
     * before another's) stay queued, so reading on from here returns what a linear read returns.
     *
     * @param span the link
     * @return the parser
     */
    private OggParser parserAt(Span span) throws IOException, MediaException.Malformed,
            MediaException.Unsupported.Feature,
            MediaException.LimitExceeded, InterruptedException {
        var created = newParser(span);
        while (created.position() < span.link().dataStart && created.pump()) {
            // the link's header packets are consumed again, which resets every mapping
        }
        return created;
    }

    /**
     * Creates a parser standing at the first page of a link, numbering links and streams as the
     * parser of the construction did.
     *
     * @param span the link
     * @return the parser
     */
    private OggParser newParser(Span span) {
        var link = span.link();
        var created = new OggParser(input, limits, false, link.start, link.streams.getFirst().index, link.index);
        created.setPlan(plan);
        created.setLinkStarts(linkStarts);
        created.observeLinks(this::linkStarted);
        if (trustedPages != null) {
            created.trustPages(trustedPages, trustedCount);
        }
        return created;
    }

    /**
     * Finds the last page of a stream whose granule position maps to a time at or before a target.
     *
     * @param span the link of the stream
     * @param stream a timestamped stream of the link
     * @param target the target in the stream's time base, without the link's offset
     * @return {offset, granule position} of that page, or {offset of the link's first data page,
     *         {@code -1}} when every granule position is later
     */
    private long[] locatePage(Span span, OggParser.Stream stream, long target) throws IOException,
            InterruptedException {
        var mapping = stream.mapping;
        var start = span.link().dataStart;
        var end = span.end();
        var low = start;
        var high = end;
        while (high - low > BISECTION_STOP) {
            var middle = low + (high - low) / 2;
            var page = granulePage(stream.serial, middle, high, end);
            if (page == null || mapping.granuleToTime(page[1]) > target) {
                high = middle;
            } else {
                low = page[0];
            }
        }
        var best = new long[]{start, -1};
        var reader = new OggPageReader(input, low, end);
        while (reader.next()) {
            if (reader.serial != stream.serial || reader.granule == -1) {
                continue;
            }
            if (mapping.granuleToTime(reader.granule) > target) {
                break;
            }
            best[0] = reader.pageOffset;
            best[1] = reader.granule;
        }
        return best;
    }

    /**
     * Finds the first page of a stream with a granule position that starts at or after an offset
     * and before a limit.
     *
     * @param serial the serial number of the stream
     * @param from  the offset where the search starts
     * @param limit the offset the page must start before
     * @param end the offset where the stream's link ends
     * @return {offset, granule position}, or {@code null} when there is none
     */
    private long[] granulePage(int serial, long from, long limit, long end) throws IOException, InterruptedException {
        var reader = new OggPageReader(input, from, Math.min(end, limit + OggPageReader.MAX_PAGE_SIZE));
        while (reader.next()) {
            if (reader.pageOffset >= limit) {
                return null;
            }
            if (reader.serial == serial && reader.granule != -1) {
                return new long[]{reader.pageOffset, reader.granule};
            }
        }
        return null;
    }
}

package com.github.auties00.smalt.container.hls;

import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.container.internal.Ac3FramesDemuxer;
import com.github.auties00.smalt.container.internal.ExactSeeks;
import com.github.auties00.smalt.container.internal.FragmentKeyFrames;
import com.github.auties00.smalt.container.internal.Languages;
import com.github.auties00.smalt.container.internal.SegmentSource;
import com.github.auties00.smalt.container.internal.StreamMerge;
import com.github.auties00.smalt.container.internal.TsKeyFrames;
import com.github.auties00.smalt.container.internal.WebVttSegmentReader;
import com.github.auties00.smalt.container.mp4.Mp4Demuxer;
import com.github.auties00.smalt.container.ts.SampleAesKey;
import com.github.auties00.smalt.container.ts.SampleAesKeys;
import com.github.auties00.smalt.container.ts.TsDemuxer;
import com.github.auties00.smalt.container.ts.TsDemuxerOptions;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.io.ReaderCalls;
import com.github.auties00.smalt.internal.io.ReaderState;
import com.github.auties00.smalt.internal.io.SourceBytes;
import com.github.auties00.smalt.internal.subtitle.TextFiles;
import com.github.auties00.smalt.internal.tags.Id3v2Tag;
import com.github.auties00.smalt.io.DataReferenceResolver;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackDisposition;

import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Demuxes an HTTP Live Streaming presentation (RFC 8216, and the tags of its revision draft-pantos-hls-rfc8216bis): a
 * master playlist with the media playlists it references, or one media playlist.
 *
 * <p>The playlist is the source; every other file (media playlists, initialization sections, segments, keys) is
 * opened through the {@link DemuxerOptions#dataReferences() resolver} of the options, which receives each URI
 * resolved against the playlist that names it, relative to the first playlist unless it is absolute:
 * {@link DataReferenceResolver#directory(Path)} over the playlist's directory reads a presentation on disk, as
 * {@link #open(Path)} does, and an application's resolver reads one served over HTTP. Without a resolver the
 * demuxer fails with {@link MediaException.Unsupported}. {@link #open(String, DemuxerOptions, HlsDemuxerOptions)}
 * opens the playlist itself through the resolver, by its URI.
 *
 * <p>Every media playlist of a master playlist is a stream: the variants, then the renditions with a URI, each
 * read once even when several variants or groups name it. With a
 * {@linkplain HlsDemuxerOptions#variantSelector() variant selector} the streams are the one variant it chooses among
 * the {@link #variants()} and the renditions of the groups that variant names, and with
 * {@linkplain HlsDemuxerOptions#preferredLanguages() preferred languages} one rendition of each group, by its
 * {@code LANGUAGE}. Variables ({@code EXT-X-DEFINE}: a {@code NAME} and {@code VALUE}, an {@code IMPORT} of the
 * master playlist's, or a {@code QUERYPARAM} of the playlist URI) are substituted in the URI lines and the
 * quoted-string and hexadecimal attribute values after their definition; a reference to an undefined variable
 * fails with {@link MediaException.Malformed}. The {@code AES-128} and {@code identity} keys of the master playlist's
 * {@code EXT-X-SESSION-KEY} tags are read when the demuxer opens, before the media playlists that use them; one that
 * cannot be read then is read where a segment needs it, which keys given in the options may make unneeded. A stream's
 * segments (those of each section, below) are
 * read as one file: transport stream segments joined, an initialization section ({@code EXT-X-MAP}) followed by its
 * fragmented MP4 segments,
 * the WebVTT segments of a subtitle rendition (cue times moved by each segment's {@code X-TIMESTAMP-MAP}, a cue
 * repeated in the segments it spans read once), or the segments of another container joined (packed audio
 * without the ID3 tag that opens each segment, timed by the MPEG-2 timestamp of the tag's
 * {@code com.apple.streaming.transportStreamTimestamp} frame); byte ranges
 * ({@code EXT-X-BYTERANGE}) are honored and gaps ({@code EXT-X-GAP}) skipped. An I-frame playlist read on its own
 * gives its key frames: those of transport stream segments, each range read on its own behind the program tables of
 * its {@code EXT-X-MAP} (without one, those that open the range's resource), and
 * for fragmented MP4 the first sample of each range's movie fragment, timed by its {@code tfdt} and composition
 * offset alone and not decrypted. The tracks of all streams are numbered from one in stream order, and their
 * packets are interleaved in decoding order on one timeline: transport streams and packed audio share their MPEG-2
 * timestamps, shifted so that the earliest presentation time of the first of them is zero, and fragmented MP4 streams
 * keep their media times. A rendition's {@code LANGUAGE} becomes its tracks' language when they declare none, its
 * {@code NAME} their {@code title} metadata, and its {@code DEFAULT}, {@code FORCED} and accessibility
 * {@code CHARACTERISTICS} their dispositions.
 *
 * <p>A media playlist whose segments change encoding or timeline is read in sections (RFC 8216 clauses 4.3.2.3,
 * 4.3.2.5 and 6.3.3): a section ends before an {@code EXT-X-DISCONTINUITY} or a change of {@code EXT-X-MAP}, and each
 * is read with its own demuxer. Every track is listed when the demuxer opens. A track of a later section continues
 * the first track of an earlier section with its kind and codec, behind that track's description (its duration then
 * unknown) and with the section's codec configuration as the
 * {@link com.github.auties00.smalt.track.PacketSideData#newCodecConfig() new codec configuration} of its first packet
 * where it differs; any other track of a later section is a track of its own. A section after a change of
 * initialization section alone continues the timeline of the one before. Each discontinuity sequence number
 * ({@code EXT-X-DISCONTINUITY-SEQUENCE} plus the discontinuities before) starts on the presentation timeline where
 * the first playlist that holds it in its first section starts, or else, in the first playlist that holds it, after
 * that playlist's first section by the time between their {@code EXT-X-PROGRAM-DATE-TIME} dates when both are dated,
 * or by the {@code EXTINF} durations between them; a section's earliest presentation time is moved there, so that the
 * renditions of a master playlist change encoding together; the audio and data packets of a section that start at or
 * after that place, the encoder padding past the section's {@code EXTINF} durations, are left out of a track the next
 * section continues, so that its timestamps keep increasing. The {@code X-TIMESTAMP-MAP} of a WebVTT segment after a
 * discontinuity refers to the media timestamps of the section of the same number. A seek lands in the last section
 * that starts at least a quarter of a second before the requested time, so that the frames of the section before
 * still shown at the boundary are read.
 *
 * <p>Segments encrypted with {@code METHOD=AES-128} are decrypted with the key their URI names; fragmented MP4
 * segments of {@code SAMPLE-AES} and {@code SAMPLE-AES-CTR} are decrypted with the
 * {@link DemuxerOptions#decryptionKeys() keys of the options}, or else, for the {@code identity} key format, with
 * the key the URI names. Transport stream segments of {@code SAMPLE-AES} (H.264, AAC, AC-3 and E-AC-3 streams, as
 * {@link com.github.auties00.smalt.container.ts.TsDemuxerOptions#sampleAesKeys()} describes) are decrypted with the
 * key the keys of the options give for the identifier of sixteen zero bytes (which
 * {@link com.github.auties00.smalt.container.DecryptionKeys#single(byte[])} answers), or else, for the
 * {@code identity} key format, with the key the URI names, each segment with the {@code IV} of its
 * {@code EXT-X-KEY} or else its media sequence number as the initialization vector. Packed audio segments of
 * {@code SAMPLE-AES} (ADTS, AC-3 and E-AC-3 frames, as Apple's "MPEG-2 Stream Encryption Format for HTTP Live
 * Streaming" defines them, the codec named by the {@code com.apple.streaming.audioDescription} frame of their ID3
 * tag) are decrypted with the same keys and vectors; the first AC-3 or E-AC-3 syncframe a key decrypts must pass its
 * CRC check. The audio setup information of the first segment gives the track's skipped samples (its priming) and,
 * for HE-AAC over the core the ADTS headers describe, its configuration. WebVTT segments encrypted with {@code AES-128}
 * are decrypted; under a {@code SAMPLE-AES} key they are read as they are, since sample encryption covers the samples
 * of audio and video codecs only.
 *
 * <p>A live playlist, without {@code EXT-X-ENDLIST} and not of {@code EXT-X-PLAYLIST-TYPE:VOD}, is read as far as it
 * lists, the partial segments ({@code EXT-X-PART}) of the segment being made included when the options
 * {@linkplain HlsDemuxerOptions#readsPartialSegments() read them}, or, when the options
 * {@linkplain HlsDemuxerOptions#followsLive() follow live playlists}, from near its end on as the server adds to it:
 * the playlist is reloaded as RFC 8216 clause 6.3.4 asks, blocking with delivery directives when its
 * {@code EXT-X-SERVER-CONTROL} allows, and the part its {@code EXT-X-PRELOAD-HINT} announces is requested ahead of
 * the reload. The streams then stay interleaved: a stream whose loaded segments are read is reloaded, and
 * {@link #read()} waits for it, once every packet of the other streams before the end of those segments is read.
 * {@link HlsDemuxerOptions#honorsStart()} starts reading where the {@code EXT-X-START} asks. The date ranges
 * ({@code EXT-X-DATERANGE}) of the playlists read, and of each reload, are {@link #dateRanges()}.
 *
 * <p>Instances are not thread-safe. The source is not closed by the demuxer; the files it resolves are closed by
 * {@link #close()}.
 *
 * @apiNote Without a variant selector every stream of a master playlist is read, so a ladder of variants is read in
 * full once per variant: choose one with {@link HlsDemuxerOptions#variantSelector()}, such as
 * {@link HlsDemuxerOptions.VariantSelector#bandwidthAtMost(long)}, or open its media playlist.
 */
public final class HlsDemuxer implements Demuxer {
    static {
        // each stream seeks as the demuxer of its segments does
        ExactSeeks.register(HlsDemuxer.class, demuxer -> ((HlsDemuxer) demuxer).merge.seeksExactly());
    }

    /**
     * The tag of a WebVTT file.
     */
    private static final String WEBVTT = "WEBVTT";

    /**
     * The streams.
     */
    private final StreamMerge merge;

    /**
     * The duration the playlists declare, in microseconds, or -1 when a playlist is followed live.
     */
    private final long playlistDuration;

    /**
     * The variants of the master playlist, in order.
     */
    private final List<HlsVariant> variants;

    /**
     * The date ranges of the playlists read, merged by identifier, in the order they were first read.
     */
    private final Map<String, DateRangeState> dateRanges = new LinkedHashMap<>();

    /**
     * The date ranges of {@link #dateRanges}, which {@link #dateRanges()} returns once the call that found them ends.
     */
    private List<HlsDateRange> found = List.of();

    /**
     * What changes while the demuxer reads, beside its streams.
     */
    private static final class State implements ReaderState<State> {
        /**
         * The date ranges of the playlists loaded by the calls that ended.
         */
        private List<HlsDateRange> dateRanges = List.of();

        @Override
        public void copyFrom(State from) {
            dateRanges = from.dateRanges;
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
     * Opens a presentation under the default options, which resolve no file: a playlist that names a file fails,
     * so a presentation is read with {@link #HlsDemuxer(MediaSource, DemuxerOptions)} and a resolver.
     *
     * @param source the playlist
     * @throws IOException if reading fails
     * @throws MediaException.Malformed if a playlist or a segment is malformed
     * @throws MediaException.Unsupported if a file the playlist names cannot be resolved
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public HlsDemuxer(MediaSource source) throws IOException, MediaException, InterruptedException {
        this(source, DemuxerOptions.defaults());
    }

    /**
     * Opens a presentation under the default HLS options.
     *
     * @param source the playlist, master or media, not closed by the demuxer
     * @param options the limits, the resolver of the files the playlist names, and the decryption keys
     * @throws IOException if reading fails
     * @throws MediaException.Malformed if a playlist or a segment is malformed
     * @throws MediaException.Unsupported if a file the playlist names cannot be resolved, or a key method cannot be
     * decrypted
     * @throws MediaException.MissingKey if a segment is encrypted with a key that the options do not give and that
     * the playlist does not name by a URI of the {@code identity} key format
     * @throws MediaException.LimitExceeded if a playlist or a decrypted segment exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public HlsDemuxer(MediaSource source, DemuxerOptions options) throws IOException, MediaException,
            InterruptedException {
        this(source, options, HlsDemuxerOptions.defaults());
    }

    /**
     * Opens a presentation. The playlist has no location here, so the URIs it names resolve against an empty base,
     * and a live media playlist read on its own cannot be reloaded: open it with
     * {@link #open(String, DemuxerOptions, HlsDemuxerOptions)} to follow it.
     *
     * @param source the playlist, master or media, not closed by the demuxer
     * @param options the limits, the resolver of the files the playlist names, and the decryption keys
     * @param hlsOptions the variant, renditions and start to read, and how a live playlist is followed
     * @throws IllegalStateException if the variant selector of the HLS options returns no variant of the master
     * playlist
     * @throws IOException if reading fails, or the wait for a followed live playlist is interrupted
     * @throws MediaException.Malformed if a playlist or a segment is malformed
     * @throws MediaException.Unsupported if a file the playlist names cannot be resolved, a key method cannot be
     * decrypted, or a live media playlist read on its own is to be followed
     * @throws MediaException.MissingKey if a segment is encrypted with a key that the options do not give and that
     * the playlist does not name by a URI of the {@code identity} key format
     * @throws MediaException.LimitExceeded if a playlist or a decrypted segment exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public HlsDemuxer(MediaSource source, DemuxerOptions options, HlsDemuxerOptions hlsOptions) throws IOException,
            MediaException, InterruptedException {
        this(text(SourceBytes.readAll(Objects.requireNonNull(source, "source"),
                Objects.requireNonNull(options, "options").limits(), true)), "", options, hlsOptions);
    }

    /**
     * Opens a presentation from its playlist text.
     *
     * @param playlistText the text of the playlist, master or media
     * @param uri the location of the playlist, against which its URIs resolve; empty when unknown
     * @param options the demuxing options
     * @param hlsOptions the HLS options
     */
    private HlsDemuxer(String playlistText, String uri, DemuxerOptions options, HlsDemuxerOptions hlsOptions)
            throws IOException, MediaException, InterruptedException {
        Objects.requireNonNull(hlsOptions, "hlsOptions");
        var lines = HlsPlaylist.lines(playlistText, options.limits());
        var resolver = options.dataReferences();
        var keys = new HashMap<String, byte[]>();
        var planned = new ArrayList<Planned>();
        HlsPlaylist.Start start = null;
        if (HlsPlaylist.isMaster(lines)) {
            var defined = HlsPlaylist.define(lines, uri, null, options.limits());
            var master = HlsPlaylist.master(defined.lines(), uri, defined.variables());
            var described = new ArrayList<HlsVariant>(master.variants().size());
            for (var variant : master.variants()) {
                described.add(HlsVariant.of(variant));
            }
            this.variants = List.copyOf(described);
            for (var key : master.sessionKeys()) {
                // a session key lets the keys of the media playlists be read before them (RFC 8216 clause 4.3.4.5);
                // one that cannot be read is left to the segments that need it, which the options' keys may decrypt
                if (key.uri() != null && (key.method().equals("AES-128") || key.format().equals("identity"))
                        && !keys.containsKey(key.uri())) {
                    try {
                        keys.put(key.uri(), keyBytes(key.uri(), resolver, options));
                    } catch (MediaException | EOFException exception) {
                        // read again, and reported, where a segment needs the key
                    }
                }
            }
            var chosen = hlsOptions.variantSelector().isEmpty() || variants.isEmpty() ? null
                    : choose(hlsOptions.variantSelector().get(), variants);
            var seen = new HashSet<String>();
            for (var variant : chosen == null ? master.variantUris() : List.of(chosen.uri())) {
                seen.add(variant);
                planned.add(readPlaylist(variant, null, resolver, options, master.variables()));
            }
            for (var media : renditions(master.media(), chosen, hlsOptions.preferredLanguages())) {
                if (media.uri() == null || !seen.add(media.uri())) {
                    continue;
                }
                planned.add(readPlaylist(media.uri(), media, resolver, options, master.variables()));
            }
            start = master.start();
        } else {
            this.variants = List.of();
            var playlist = HlsPlaylist.media(HlsPlaylist.define(lines, uri, Map.of(), options.limits()).lines(), uri,
                    options.limits());
            planned.add(new Planned(uri, playlist, null, playlistText, Map.of()));
        }
        if (!hlsOptions.honorsStart()) {
            start = null;
        } else if (start == null) {
            start = planned.stream().map(plan -> plan.playlist().start()).filter(Objects::nonNull).findFirst()
                    .orElse(null);
        }
        var all = new ArrayList<Opened>();
        var built = new ArrayList<StreamMerge.Stream>();
        var duration = 0L;
        var followed = false;
        try {
            var opened = new ArrayList<OpenedStream>();
            Long origin = null;
            for (var index = 0; index < planned.size(); index++) {
                var plan = planned.get(index);
                var live = hlsOptions.followsLive() && !plan.playlist().ended();
                if (live && plan.uri().isEmpty()) {
                    throw new MediaException.Unsupported.Feature("hls",
                            "following a live media playlist read from a source:"
                            + " open it by its URI to reload it");
                }
                if (live) {
                    plan = awaitMedia(plan, resolver, options, hlsOptions);
                    planned.set(index, plan);
                }
                var items = startItems(plan.playlist(), live, hlsOptions, start);
                var segments = items.stream().map(LiveStream.Item::segment).toList();
                if (segments.isEmpty()) {
                    continue;
                }
                followed |= live;
                if (!live) {
                    addDateRanges(plan.playlist().dateRanges(), -segments.getFirst().positionMicros());
                }
                var total = 0L;
                for (var segment : segments) {
                    total += segment.durationMicros();
                }
                duration = Math.max(duration, total);
                var sections = sections(segments);
                var first = open(plan, sections.size() == 1 ? segments : sections.getFirst(), resolver, options, keys);
                all.add(first);
                if (first.demuxer() == null && sections.size() > 1) {
                    // WebVTT segments are timed by their timestamp maps, whatever their sections
                    first = open(plan, segments, resolver, options, keys);
                    sections = List.of(segments);
                }
                var parts = new ArrayList<>(List.of(first));
                for (var position = 1; position < sections.size(); position++) {
                    var next = open(plan, sections.get(position), resolver, options, keys);
                    all.add(next);
                    if (next.demuxer() == null) {
                        throw new MediaException.Malformed("an HLS media playlist of media segments followed by "
                                + "WebVTT segments");
                    }
                    parts.add(next);
                }
                opened.add(new OpenedStream(plan, parts, sections, live ? items : null));
                if (origin == null) {
                    origin = originOf(first);
                }
            }
            var originTicks = origin == null ? 0 : origin;
            var shared = new LiveStream.Shared(resolver, options, hlsOptions, keys, new HashMap<>(), new HashMap<>(),
                    originTicks, this::addDateRanges);
            timeline(opened, shared, built);
        } catch (Throwable exception) {
            for (var stream : all) {
                closeQuietly(stream.demuxer(), stream.resources());
            }
            for (var stream : built) {
                if (!(stream.demuxer() instanceof DiscontinuityDemuxer) && !(stream.demuxer() instanceof LiveStream)
                        && all.stream().noneMatch(candidate -> candidate.demuxer() == stream.demuxer())) {
                    closeQuietly(stream.demuxer(), List.of());
                }
            }
            throw exception;
        }
        this.merge = new StreamMerge(built);
        state.dateRanges = found;
        this.playlistDuration = followed ? -1 : duration;
        if (start != null && !followed && !planned.isEmpty()) {
            try {
                seekToStart(start, planned.getFirst().playlist());
            } catch (Throwable exception) {
                merge.close();
                throw exception;
            }
        }
    }

    /**
     * Returns the variant a selector chooses.
     *
     * @param selector the selector of the options, which picks one variant
     * @param variants the variants, at least one
     * @return the variant
     * @throws IllegalStateException if the selector returns no variant of the list
     */
    private static HlsVariant choose(HlsDemuxerOptions.VariantSelector selector, List<HlsVariant> variants) {
        var chosen = selector.select(variants);
        if (chosen == null || !variants.contains(chosen)) {
            throw new IllegalStateException("the variant selector returned " + chosen + ", not a variant of the "
                    + "master playlist");
        }
        return chosen;
    }

    /**
     * Returns the renditions to read: those of the groups a chosen variant names, or every rendition, then, with
     * preferred languages, one rendition of each group.
     *
     * @param media the renditions of the master playlist, in order
     * @param chosen the chosen variant, or {@code null} when every variant is read
     * @param languages the preferred languages, lower case, most preferred first; empty to keep every rendition
     * @return the renditions, in order
     */
    static List<HlsPlaylist.Media> renditions(List<HlsPlaylist.Media> media, HlsVariant chosen,
                                              List<String> languages) {
        var selected = media.stream().filter(rendition -> chosen == null || chosen.group(rendition.type())
                .filter(group -> group.equals(rendition.attributes().get("GROUP-ID"))).isPresent()).toList();
        if (languages.isEmpty()) {
            return selected;
        }
        var groups = new LinkedHashMap<List<String>, List<HlsPlaylist.Media>>();
        for (var rendition : selected) {
            groups.computeIfAbsent(Arrays.asList(rendition.type(), rendition.attributes().get("GROUP-ID")),
                    key -> new ArrayList<>()).add(rendition);
        }
        var result = new ArrayList<HlsPlaylist.Media>();
        for (var group : groups.values()) {
            HlsPlaylist.Media pick = null;
            for (var language : languages) {
                for (var rendition : group) {
                    var tag = rendition.attributes().get("LANGUAGE");
                    if (tag != null && (tag.toLowerCase(Locale.ROOT).equals(language)
                            || tag.toLowerCase(Locale.ROOT).startsWith(language + "-"))) {
                        pick = rendition;
                        break;
                    }
                }
                if (pick != null) {
                    break;
                }
            }
            if (pick == null) {
                pick = group.stream().filter(rendition -> "YES".equals(rendition.attributes().get("DEFAULT")))
                        .findFirst().orElse(group.getFirst());
            }
            result.add(pick);
        }
        return result;
    }

    /**
     * Returns the segments and parts of a media playlist to read when the demuxer opens: all of them, or, for a
     * followed live playlist, those from where playback starts (RFC 8216 clause 6.3.3, rfc8216bis clause 6.3.7):
     * the segment that holds an honored {@code EXT-X-START}, or else the last segment, or {@code INDEPENDENT=YES} part
     * when parts are read, that starts at least the hold-back before the end of the playlist.
     *
     * @param playlist the media playlist the demuxer opens
     * @param live whether it is followed live
     * @param options the HLS options
     * @param start the honored start, or {@code null}
     * @return the segments and parts, in order
     */
    static List<LiveStream.Item> startItems(HlsPlaylist.MediaPlaylist playlist, boolean live, HlsDemuxerOptions options,
                                           HlsPlaylist.Start start) {
        var usable = LiveStream.partsUsable(playlist, options);
        if (!live || options.liveFromFirstSegment()) {
            return LiveStream.pending(playlist, Long.MIN_VALUE, 0, usable);
        }
        // the places playback may start at: segments, and independent parts, by their position
        var candidates = new ArrayList<long[]>();
        for (var segment : playlist.segments()) {
            candidates.add(new long[]{segment.positionMicros(), segment.sequence(), 0});
        }
        if (usable && start == null) {
            for (var part : playlist.parts()) {
                if (part.independent() && (part.index() > 0
                        || part.segment().sequence() == playlist.nextSequence())) {
                    candidates.add(new long[]{part.segment().positionMicros(), part.segment().sequence(),
                            part.index()});
                }
            }
        }
        if (candidates.isEmpty()) {
            return LiveStream.pending(playlist, Long.MIN_VALUE, 0, usable);
        }
        candidates.sort(Comparator.comparingLong(candidate -> candidate[0]));
        var end = playlist.endMicros();
        long target;
        if (start != null) {
            target = start.offsetMicros() >= 0 ? Math.min(start.offsetMicros(), end)
                    : Math.max(end + start.offsetMicros(), 0);
        } else {
            var control = playlist.control();
            var hold = usable && control.partHoldBackMicros() >= 0 ? control.partHoldBackMicros()
                    : control.holdBackMicros() >= 0 ? control.holdBackMicros() : 3 * playlist.targetMicros();
            target = end - hold;
        }
        var chosen = candidates.getFirst();
        for (var candidate : candidates) {
            if (candidate[0] <= target) {
                chosen = candidate;
            }
        }
        return LiveStream.pending(playlist, chosen[1], (int) chosen[2], usable);
    }

    /**
     * Waits for a followed live playlist that lists no segment yet to list one, reloading it as RFC 8216 clause
     * 6.3.4 asks.
     *
     * @param plan the playlist as first loaded
     * @param resolver opens it
     * @param options the limits
     * @param hlsOptions the HLS options
     * @return the playlist as last loaded: listing a segment or part to read, ended, or unchanged for the stall
     * timeout
     */
    private static Planned awaitMedia(Planned plan, DataReferenceResolver resolver, DemuxerOptions options,
                                      HlsDemuxerOptions hlsOptions) throws IOException, MediaException.Malformed,
            MediaException.Unsupported, MediaException.LimitExceeded, InterruptedException {
        var waited = 0L;
        while (startItems(plan.playlist(), true, hlsOptions, null).isEmpty() && !plan.playlist().ended()) {
            var target = plan.playlist().targetMicros();
            if (target <= 0) {
                throw new MediaException.Malformed("the live HLS playlist " + plan.uri()
                        + " has no EXT-X-TARGETDURATION");
            }
            var limit = hlsOptions.liveStallTimeout().map(timeout -> timeout.toNanos() / 1000).orElse(6 * target);
            if (waited >= limit) {
                break;
            }
            hlsOptions.sleeper().sleep(Duration.of(target, ChronoUnit.MICROS));
            waited += target;
            var reloaded = readPlaylist(plan.uri(), plan.media(), resolver, options, plan.imported());
            if (!reloaded.text().equals(plan.text())) {
                waited = 0;
            }
            plan = reloaded;
        }
        return plan;
    }

    /**
     * Seeks to the start an {@code EXT-X-START} asks for, when the presentation can seek: the offset from the first
     * packet's time, clamped to the first playlist's duration, moved back to the start of its segment unless
     * {@code PRECISE=YES}.
     *
     * @param start the honored {@code EXT-X-START} of the playlist
     * @param playlist the first media playlist
     */
    private void seekToStart(HlsPlaylist.Start start, HlsPlaylist.MediaPlaylist playlist) throws IOException,
            MediaException, InterruptedException {
        if (!merge.isSeekable() || playlist.segments().isEmpty()) {
            return;
        }
        var first = playlist.segments().getFirst().positionMicros();
        var length = playlist.endMicros() - first;
        var offset = start.offsetMicros() >= 0 ? Math.min(start.offsetMicros(), length)
                : Math.max(length + start.offsetMicros(), 0);
        if (!start.precise()) {
            var segmentStart = 0L;
            for (var segment : playlist.segments()) {
                if (segment.positionMicros() - first <= offset) {
                    segmentStart = segment.positionMicros() - first;
                }
            }
            offset = segmentStart;
        }
        var packet = merge.read();
        if (packet == null) {
            return;
        }
        var track = merge.tracks().get(packet.trackId() - 1);
        var time = packet.pts() != Packet.NO_TIMESTAMP ? packet.pts() : packet.dts();
        merge.seek(add(time == Packet.NO_TIMESTAMP ? 0 : track.timeBase().toMicros(time), offset));
    }

    /**
     * Adds the date ranges of a load of a media playlist: a range whose identifier was read before takes the
     * attributes it did not have.
     *
     * @param ranges the date ranges of the playlist
     * @param shift the time that moves their positions onto the timeline of the first segment read
     */
    private void addDateRanges(List<HlsPlaylist.DateRange> ranges, long shift) {
        for (var range : ranges) {
            var time = range.positionMicros() == HlsPlaylist.Segment.NO_DATE ? HlsPlaylist.Segment.NO_DATE
                    : range.positionMicros() + shift;
            var id = range.attributes().get("ID");
            var known = dateRanges.get(id);
            if (known == null) {
                dateRanges.put(id, new DateRangeState(new LinkedHashMap<>(range.attributes()),
                        range.startDateMicros(), time));
            } else {
                for (var entry : range.attributes().entrySet()) {
                    known.attributes().putIfAbsent(entry.getKey(), entry.getValue());
                }
                var start = known.startDateMicros() != HlsPlaylist.Segment.NO_DATE ? known.startDateMicros()
                        : range.startDateMicros();
                var placed = known.timeMicros() != HlsPlaylist.Segment.NO_DATE ? known.timeMicros() : time;
                dateRanges.put(id, new DateRangeState(known.attributes(), start, placed));
            }
        }
        found = resolvedDateRanges();
    }

    /**
     * A date range read, its tags merged.
     *
     * @param attributes the attributes of its tags
     * @param startDateMicros its start date, in microseconds since the epoch, or {@link HlsPlaylist.Segment#NO_DATE}
     * while no tag of it has given one
     * @param timeMicros its time on the timeline of the first segment read, or
     * {@link HlsPlaylist.Segment#NO_DATE}
     */
    private record DateRangeState(Map<String, String> attributes, long startDateMicros, long timeMicros) {
    }

    /**
     * Places the opened media playlists on one timeline (RFC 8216 clause 6.3.3) and adds their streams to the merge:
     * each playlist's first section lies on the MPEG-2 timestamps it shares with the others or on its media times, as
     * in a presentation without discontinuities, and every later discontinuity sequence number starts where the
     * playlists put it. The earliest presentation time of a first section that holds the number puts it there;
     * otherwise the first playlist that holds the number puts it after its first section by the time between their
     * {@code EXT-X-PROGRAM-DATE-TIME} dates when both have one, or else by the {@code EXTINF} durations between them.
     * A followed live playlist becomes a {@link LiveStream}, which places what its reloads add the same way.
     *
     * @param opened the opened playlists, in order
     * @param shared the MPEG-2 timestamp of presentation time zero, the resolver and options, and the places of the
     * discontinuity sequence numbers, which the live streams share
     * @param streams receives the streams of the merge, in order, as each is made
     */
    private static void timeline(List<OpenedStream> opened, LiveStream.Shared shared,
                                 List<StreamMerge.Stream> streams) throws IOException, MediaException,
            InterruptedException {
        var originTicks = shared.originTicks();
        var resolver = shared.resolver();
        var options = shared.options();
        var needed = new HashSet<Long>();
        var hasCues = false;
        for (var stream : opened) {
            if (stream.sections().getFirst().demuxer() == null) {
                hasCues = true;
                continue;
            }
            var sections = stream.segments();
            for (var index = 1; index < sections.size(); index++) {
                var number = sections.get(index).getFirst().discontinuity();
                if (number != sections.getFirst().getFirst().discontinuity()) {
                    needed.add(number);
                }
            }
        }
        var offsets = new long[opened.size()];
        var demuxers = new Demuxer[opened.size()];
        for (var position = 0; position < opened.size(); position++) {
            var stream = opened.get(position);
            var first = stream.sections().getFirst();
            if (first.demuxer() == null) {
                continue;
            }
            var firstOrigin = originOf(first);
            if (firstOrigin != null) {
                var ticks = Math.floorMod(firstOrigin - originTicks, 1L << 33);
                if (ticks >= 1L << 32) {
                    ticks -= 1L << 33;
                }
                offsets[position] = ticks * 100 / 9;
            }
            var d0 = stream.segments().getFirst().getFirst().discontinuity();
            if (stream.sections().size() == 1 && !needed.contains(d0) && stream.items() == null) {
                demuxers[position] = first.demuxer();
                continue;
            }
            var sections = new ArrayList<DiscontinuityDemuxer.Section>();
            for (var index = 0; index < stream.sections().size(); index++) {
                var section = stream.sections().get(index);
                var head = stream.segments().get(index).getFirst();
                sections.add(new DiscontinuityDemuxer.Section(section.demuxer(), section.resources(),
                        head.discontinuity(), head.positionMicros()));
            }
            demuxers[position] = new DiscontinuityDemuxer(sections, stream.items() != null);
        }
        // the earliest presentation time of a first section places its number before any duration does
        var starts = shared.starts();
        for (var position = 0; position < opened.size(); position++) {
            if (demuxers[position] instanceof DiscontinuityDemuxer joined) {
                var d0 = opened.get(position).segments().getFirst().getFirst().discontinuity();
                if (needed.contains(d0) && !starts.containsKey(d0)) {
                    starts.put(d0, add(joined.startMicros(0), offsets[position]));
                }
            }
        }
        var cueTimelines = shared.cueTimelines();
        for (var position = 0; position < opened.size(); position++) {
            if (!(demuxers[position] instanceof DiscontinuityDemuxer joined)) {
                continue;
            }
            var stream = opened.get(position);
            var segments = stream.segments();
            var head = segments.getFirst().getFirst();
            var targets = new long[segments.size()];
            for (var index = 1; index < segments.size(); index++) {
                var segment = segments.get(index).getFirst();
                var number = segment.discontinuity();
                if (number == head.discontinuity() || continuesNumber(segments, index)) {
                    continue;
                }
                var target = starts.get(number);
                if (target == null) {
                    var delta = segment.dateMicros() != HlsPlaylist.Segment.NO_DATE
                            && head.dateMicros() != HlsPlaylist.Segment.NO_DATE
                            ? subtract(segment.dateMicros(), head.dateMicros())
                            : segment.positionMicros() - head.positionMicros();
                    target = add(add(joined.startMicros(0), offsets[position]), delta);
                    starts.put(number, target);
                }
                targets[index] = subtract(target, offsets[position]);
            }
            joined.targets(targets);
            if (!hasCues) {
                continue;
            }
            for (var index = 1; index < segments.size(); index++) {
                var number = segments.get(index).getFirst().discontinuity();
                if (number == head.discontinuity() || continuesNumber(segments, index)
                        || cueTimelines.containsKey(number)) {
                    continue;
                }
                var sectionOrigin = originOf(stream.sections().get(index));
                cueTimelines.put(number, new long[]{sectionOrigin == null ? 0 : sectionOrigin,
                        add(offsets[position], joined.offsetMicros(index))});
            }
        }
        LiveStream timed = null;
        var cueStreams = new ArrayList<LiveStream>();
        for (var position = 0; position < opened.size(); position++) {
            var stream = opened.get(position);
            var media = stream.plan().media();
            var items = stream.items();
            if (demuxers[position] == null) {
                var parts = stream.sections().getFirst().parts();
                var segments = stream.segments().getFirst();
                var origins = new long[parts.size()];
                var shifts = new long[parts.size()];
                for (var index = 0; index < parts.size(); index++) {
                    var timeline = cueTimelines.get(segments.get(index).discontinuity());
                    origins[index] = timeline == null ? originTicks : timeline[0];
                    shifts[index] = timeline == null ? 0 : timeline[1];
                }
                var cues = WebVttSegmentReader.open(parts, resolver, options, origins, shifts);
                if (items == null) {
                    streams.add(stream(cues, 0, media, List.of()));
                    continue;
                }
                var head = segments.getFirst();
                var joined = new DiscontinuityDemuxer(List.of(new DiscontinuityDemuxer.Section(cues, List.of(),
                        head.discontinuity(), head.positionMicros())), true);
                var live = new LiveStream(shared, stream.plan(), joined, List.of(), segments, items.getLast().part(),
                        0, true);
                cueStreams.add(live);
                streams.add(stream(live, 0, media, List.of()));
            } else if (demuxers[position] instanceof DiscontinuityDemuxer joined) {
                if (items == null) {
                    streams.add(stream(joined, offsets[position], media, List.of()));
                    continue;
                }
                var origins = new ArrayList<Long>();
                for (var section : stream.sections()) {
                    origins.add(originOf(section));
                }
                var segments = items.stream().map(LiveStream.Item::segment).toList();
                var live = new LiveStream(shared, stream.plan(), joined, origins, segments, items.getLast().part(),
                        offsets[position], false);
                if (timed == null) {
                    timed = live;
                }
                streams.add(stream(live, offsets[position], media, List.of()));
            } else {
                streams.add(stream(demuxers[position], offsets[position], media,
                        stream.sections().getFirst().resources()));
            }
        }
        if (timed != null) {
            for (var cues : cueStreams) {
                cues.anchor(timed.startPresentationMicros(), timed.startDateMicros());
            }
        }
    }

    /**
     * Returns whether a section continues the discontinuity sequence number of an earlier section of its playlist,
     * which it follows after a change of initialization section alone.
     *
     * @param segments the segments of each section
     * @param index the section index
     * @return {@code true} when an earlier section has its number
     */
    private static boolean continuesNumber(List<List<HlsPlaylist.Segment>> segments, int index) {
        var number = segments.get(index).getFirst().discontinuity();
        for (var earlier = 0; earlier < index; earlier++) {
            if (segments.get(earlier).getFirst().discontinuity() == number) {
                return true;
            }
        }
        return false;
    }

    /**
     * Adds two times.
     *
     * @param left a time in microseconds
     * @param right a time in microseconds
     * @return the sum
     * @throws MediaException.Malformed if it does not fit in a {@code long}
     */
    private static long add(long left, long right) throws MediaException.Malformed {
        try {
            return Math.addExact(left, right);
        } catch (ArithmeticException exception) {
            throw new MediaException.Malformed("an HLS timeline beyond 63 bits of microseconds");
        }
    }

    /**
     * Subtracts two times.
     *
     * @param left a time in microseconds
     * @param right a time in microseconds
     * @return the difference
     * @throws MediaException.Malformed if it does not fit in a {@code long}
     */
    private static long subtract(long left, long right) throws MediaException.Malformed {
        try {
            return Math.subtractExact(left, right);
        } catch (ArithmeticException exception) {
            throw new MediaException.Malformed("an HLS timeline beyond 63 bits of microseconds");
        }
    }

    /**
     * Splits the segments of a media playlist into its sections: a section ends before a segment of another
     * discontinuity sequence number or another initialization section.
     *
     * @param segments the segments, at least one
     * @return the segments of each section, in order
     */
    static List<List<HlsPlaylist.Segment>> sections(List<HlsPlaylist.Segment> segments) {
        var sections = new ArrayList<List<HlsPlaylist.Segment>>();
        var start = 0;
        for (var index = 1; index <= segments.size(); index++) {
            if (index == segments.size() || segments.get(index).discontinuity() != segments.get(start).discontinuity()
                    || !Objects.equals(segments.get(index).section(), segments.get(start).section())) {
                sections.add(segments.subList(start, index));
                start = index;
            }
        }
        return sections;
    }

    /**
     * Opens a presentation on disk under the default limits: the playlist file, and the files it names in its
     * directory and the directories below it.
     *
     * @param playlist the master or media playlist
     * @return the demuxer, which the caller closes
     * @throws IOException if reading fails
     * @throws MediaException.Malformed if a playlist or a segment is malformed
     * @throws MediaException.Unsupported if a file the playlist names is not in its directory, or a key method
     * cannot be decrypted
     * @throws MediaException.MissingKey if a segment is encrypted with a key that the options do not give and that
     * the playlist does not name by a URI of the {@code identity} key format
     * @throws MediaException.LimitExceeded if a playlist or a decrypted segment exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static HlsDemuxer open(Path playlist) throws IOException, MediaException, InterruptedException {
        return open(playlist, DemuxerOptions.defaults());
    }

    /**
     * Opens a presentation on disk: the playlist file, and the files it names in its directory and the directories
     * below it, whatever resolver the options hold.
     *
     * @param playlist the master or media playlist
     * @param options the limits and the decryption keys
     * @return the demuxer, which the caller closes
     * @throws IOException if reading fails
     * @throws MediaException.Malformed if a playlist or a segment is malformed
     * @throws MediaException.Unsupported if a file the playlist names is not in its directory, or a key method
     * cannot be decrypted
     * @throws MediaException.MissingKey if a segment is encrypted with a key that the options do not give and that
     * the playlist does not name by a URI of the {@code identity} key format
     * @throws MediaException.LimitExceeded if a playlist or a decrypted segment exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static HlsDemuxer open(Path playlist, DemuxerOptions options) throws IOException, MediaException,
            InterruptedException {
        return open(playlist, options, HlsDemuxerOptions.defaults());
    }

    /**
     * Opens a presentation on disk: the playlist file, and the files it names in its directory and the directories
     * below it, whatever resolver the options hold. A followed live playlist is reloaded from its file.
     *
     * @param playlist the master or media playlist
     * @param options the limits and the decryption keys
     * @param hlsOptions the variant, renditions and start to read, and how a live playlist is followed
     * @return the demuxer, which the caller closes
     * @throws IllegalStateException if the variant selector of the HLS options returns no variant of the master
     * playlist
     * @throws IOException if reading fails, or the wait for a followed live playlist is interrupted
     * @throws MediaException.Malformed if a playlist or a segment is malformed
     * @throws MediaException.Unsupported if a file the playlist names is not in its directory, or a key method
     * cannot be decrypted
     * @throws MediaException.MissingKey if a segment is encrypted with a key that the options do not give and that
     * the playlist does not name by a URI of the {@code identity} key format
     * @throws MediaException.LimitExceeded if a playlist or a decrypted segment exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static HlsDemuxer open(Path playlist, DemuxerOptions options, HlsDemuxerOptions hlsOptions)
            throws IOException, MediaException, InterruptedException {
        Objects.requireNonNull(playlist, "playlist");
        Objects.requireNonNull(options, "options");
        var directory = playlist.toAbsolutePath().getParent();
        var name = new StringBuilder();
        for (var character : playlist.getFileName().toString().toCharArray()) {
            // the characters a relative URL reads as a query, a fragment, an escape or a scheme
            switch (character) {
                case '%' -> name.append("%25");
                case '?' -> name.append("%3F");
                case '#' -> name.append("%23");
                case ':' -> name.append("%3A");
                default -> name.append(character);
            }
        }
        return open(name.toString(), options.toBuilder().dataReferences(DataReferenceResolver.directory(directory))
                .build(), hlsOptions);
    }

    /**
     * Opens a presentation by the location of its playlist, which the {@linkplain DemuxerOptions#dataReferences()
     * resolver} of the options opens like every file it names: the URIs of the playlist resolve against it, an
     * {@code EXT-X-DEFINE} of the master playlist may read its query ({@code QUERYPARAM}), and a followed live media
     * playlist is reloaded from it.
     *
     * @param uri the location of the master or media playlist, such as the URL an
     * {@linkplain DataReferenceResolver#http(java.net.URI, com.github.auties00.smalt.io.HttpSourceOptions) HTTP
     * resolver} resolves
     * @param options the limits, the resolver of the playlist and the files it names, and the decryption keys
     * @param hlsOptions the variant, renditions and start to read, and how a live playlist is followed
     * @return the demuxer, which the caller closes
     * @throws IllegalStateException if the variant selector of the HLS options returns no variant of the master
     * playlist
     * @throws IOException if reading fails, or the wait for a followed live playlist is interrupted
     * @throws MediaException.Malformed if a playlist or a segment is malformed
     * @throws MediaException.Unsupported if the playlist or a file it names cannot be resolved, or a key method
     * cannot be decrypted
     * @throws MediaException.MissingKey if a segment is encrypted with a key that the options do not give and that
     * the playlist does not name by a URI of the {@code identity} key format
     * @throws MediaException.LimitExceeded if a playlist or a decrypted segment exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static HlsDemuxer open(String uri, DemuxerOptions options, HlsDemuxerOptions hlsOptions)
            throws IOException, MediaException, InterruptedException {
        Objects.requireNonNull(uri, "uri");
        Objects.requireNonNull(options, "options");
        return new HlsDemuxer(fetch(uri, options.dataReferences(), options), uri, options, hlsOptions);
    }

    /**
     * A media playlist to read, with the rendition that names it.
     *
     * @param uri the location of the playlist
     * @param playlist the parsed playlist
     * @param media the rendition, or {@code null} for a variant or a playlist read alone
     * @param text the text of the playlist, as loaded
     * @param imported the variables of the master playlist, which it may import
     */
    record Planned(String uri, HlsPlaylist.MediaPlaylist playlist, HlsPlaylist.Media media, String text,
                   Map<String, String> imported) {
    }

    /**
     * A media playlist opened: its demuxer, or the parts of its WebVTT segments.
     *
     * @param plan the playlist
     * @param demuxer the demuxer, or {@code null} for WebVTT segments
     * @param parts the WebVTT segments
     * @param resources the sources the demuxer reads
     * @param packedOrigin the 90 kHz MPEG-2 timestamp of the first frame of packed audio, which its demuxer reports
     * as zero, or {@code null}
     */
    record Opened(Planned plan, Demuxer demuxer, List<SegmentSource.Part> parts,
                          List<MediaSource> resources, Long packedOrigin) {
        /**
         * Describes a stream opened without packed audio.
         *
         * @param plan the playlist
         * @param demuxer the demuxer, or {@code null} for WebVTT segments
         * @param parts the WebVTT segments
         * @param resources the sources the demuxer reads
         */
        Opened(Planned plan, Demuxer demuxer, List<SegmentSource.Part> parts, List<MediaSource> resources) {
            this(plan, demuxer, parts, resources, null);
        }
    }

    /**
     * A media playlist opened section by section.
     *
     * @param plan the playlist
     * @param sections each section opened, in order; one for WebVTT segments
     * @param segments the segments of each section
     * @param items the segments and parts read of a followed live playlist, or {@code null} for a playlist read as
     * far as it lists
     */
    private record OpenedStream(Planned plan, List<Opened> sections, List<List<HlsPlaylist.Segment>> segments,
                                List<LiveStream.Item> items) {
    }

    /**
     * Reads a media playlist.
     *
     * @param uri the location of the playlist
     * @param media the rendition that names it, or {@code null}
     * @param resolver opens it
     * @param options the limits
     * @param imported the variables of the master playlist
     * @return the playlist to read
     */
    private static Planned readPlaylist(String uri, HlsPlaylist.Media media, DataReferenceResolver resolver,
                                        DemuxerOptions options, Map<String, String> imported) throws IOException,
            MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded, InterruptedException {
        var text = fetch(uri, resolver, options);
        var lines = HlsPlaylist.lines(text, options.limits());
        if (HlsPlaylist.isMaster(lines)) {
            throw new MediaException.Malformed("the media playlist " + uri + " is a master playlist");
        }
        return new Planned(uri, HlsPlaylist.media(HlsPlaylist.define(lines, uri, imported, options.limits()).lines(),
                uri, options.limits()), media, text, imported);
    }

    /**
     * Reads the text of a playlist.
     *
     * @param uri the location of the playlist
     * @param resolver opens it
     * @param options the limits
     * @return the text
     */
    static String fetch(String uri, DataReferenceResolver resolver, DemuxerOptions options) throws IOException,
            MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded, InterruptedException {
        try (var source = new SegmentSource(List.of(SegmentSource.Part.of(uri)), resolver, options.limits())) {
            return text(SourceBytes.readAll(source, options.limits(), false));
        }
    }

    /**
     * Opens the demuxer of segments of a media playlist that share one initialization section.
     *
     * @param plan the playlist
     * @param segments the segments, at least one
     * @param resolver opens the files
     * @param options the demuxing options
     * @param keys the AES-128 keys read so far, by URI
     * @return the opened stream
     */
    static Opened open(Planned plan, List<HlsPlaylist.Segment> segments, DataReferenceResolver resolver,
                               DemuxerOptions options, Map<String, byte[]> keys) throws IOException, MediaException,
            InterruptedException {
        var section = segments.getFirst().section();
        HlsPlaylist.Key sampleKey = null;
        var parts = new ArrayList<SegmentSource.Part>();
        var segmentKeys = new ArrayList<HlsPlaylist.Key>();
        for (var segment : segments) {
            var key = segment.key();
            byte[] aesKey = null;
            byte[] iv = null;
            if (key != null && key.method().equals("AES-128")) {
                if (key.uri() == null) {
                    throw new MediaException.Malformed("an AES-128 key without a URI");
                }
                aesKey = keys.get(key.uri());
                if (aesKey == null) {
                    aesKey = keyBytes(key.uri(), resolver, options);
                    keys.put(key.uri(), aesKey);
                }
                iv = key.iv() != null ? key.iv() : sequenceIv(segment.sequence());
            } else if (key != null) {
                sampleKey = key;
            }
            segmentKeys.add(aesKey == null ? key : null);
            parts.add(new SegmentSource.Part(segment.uri(), segment.offset(), segment.length(), aesKey, iv));
        }
        var fragmented = false;
        if (section != null) {
            var part = new SegmentSource.Part(section.uri(), section.offset(), section.length(), null, null);
            parts.addFirst(part);
            // the map of an I-frame playlist of transport stream segments is their program tables
            fragmented = !isTransportStream(part, resolver, options);
        }
        if (section == null && isWebVtt(segments.getFirst(), parts.getFirst(), resolver, options)) {
            // SAMPLE-AES encrypts the samples of audio and video codecs only (RFC 8216 clause 4.3.2.4): the cues of
            // WebVTT segments under its keys are clear, and segments encrypted whole with AES-128 decrypt as read
            return new Opened(plan, null, parts, List.of());
        }
        var decryption = options.decryptionKeys();
        List<SampleAesKey> tsKeys = null;
        if (sampleKey != null && !fragmented) {
            tsKeys = new ArrayList<>();
            for (var index = 0; index < segments.size(); index++) {
                var key = segmentKeys.get(index);
                tsKeys.add(key == null ? null : sampleAesKey(key, segments.get(index).sequence(), resolver, options,
                        keys));
            }
        } else if (sampleKey != null) {
            var given = decryption;
            var fallback = sampleKey.uri() != null && sampleKey.format().equals("identity")
                    ? keyBytes(sampleKey.uri(), resolver, options) : null;
            decryption = fallback == null ? given : keyId -> given.find(keyId).or(() -> Optional.of(fallback.clone()));
        }
        var inner = options.toBuilder().noDataReferences().decryptionKeys(decryption).build();
        if (!fragmented && plan.playlist().iFramesOnly()) {
            var tables = section != null ? parts.getFirst() : null;
            var ranges = section != null ? parts.subList(1, parts.size()) : parts;
            return new Opened(plan, new TsKeyFrames(tables, ranges, resolver, inner, tsKeys), parts, List.of());
        }
        if (fragmented && plan.playlist().iFramesOnly()) {
            return new Opened(plan, new FragmentKeyFrames(parts.getFirst(), parts.subList(1, parts.size()), resolver,
                    inner), parts, List.of());
        }
        var source = new SegmentSource(parts, resolver, options.limits());
        try {
            Demuxer demuxer;
            if (fragmented) {
                demuxer = new Mp4Demuxer(source, inner);
            } else {
                var format = Containers.detect(source).orElse(null);
                if (format == null && !isAc3(source)) {
                    throw new MediaException.Unsupported.Feature("hls", "the segments of " + plan.uri()
                            + " are not a recognized container");
                }
                if (format == ContainerFormat.MPEG_TS) {
                    var tsOptions = TsDemuxerOptions.builder().limits(inner.limits());
                    if (tsKeys != null) {
                        tsOptions.sampleAesKeys(segmentSchedule(source, tsKeys, section != null ? 1 : 0));
                    }
                    demuxer = new TsDemuxer(source, tsOptions.build());
                } else {
                    // packed audio: each segment opens with the ID3 tag of its timestamp, which joins nothing
                    var uris = parts.stream().map(SegmentSource.Part::uri).toList();
                    var packed = new PackedAudioSource(source, uris, tsKeys, inner.limits());
                    source = null;
                    try {
                        demuxer = format != null ? Containers.openDemuxer(packed, inner)
                                : new Ac3FramesDemuxer(packed, inner);
                    } catch (Throwable exception) {
                        packed.close();
                        throw exception;
                    }
                    var described = false;
                    try {
                        demuxer = SetupDemuxer.of(demuxer, packed.setup());
                        described = true;
                    } finally {
                        if (!described) {
                            demuxer.close();
                            packed.close();
                        }
                    }
                    return new Opened(plan, demuxer, parts, List.of(packed), packed.origin());
                }
            }
            return new Opened(plan, demuxer, parts, List.of(source));
        } catch (Throwable exception) {
            if (source != null) {
                source.close();
            }
            throw exception;
        }
    }

    /**
     * Returns whether the packed audio segments of a media playlist hold AC-3 or E-AC-3 sync frames after the ID3 tag
     * of their timestamp.
     *
     * @param source the segments
     * @return {@code true} for AC-3 or E-AC-3 packed audio
     * @throws IOException if reading the segments fails
     * @throws InterruptedException if the thread is interrupted
     */
    private static boolean isAc3(MediaSource source) throws IOException, InterruptedException {
        var header = new byte[4096];
        var length = source.read(0, header, 0, header.length);
        if (length <= 0) {
            return false;
        }
        var tag = (int) Math.max(0, Id3v2Tag.size(header, 0));
        if (tag >= length) {
            return false;
        }
        return Ac3FramesDemuxer.matches(Arrays.copyOfRange(header, tag, length));
    }

    /**
     * Returns whether a media playlist's segments are WebVTT files: their name ends in {@code .vtt} or
     * {@code .webvtt}, or the first starts with the WebVTT signature.
     *
     * @param segment the first segment
     * @param part its part
     * @param resolver opens it
     * @param options the limits
     * @return {@code true} for WebVTT segments
     */
    private static boolean isWebVtt(HlsPlaylist.Segment segment, SegmentSource.Part part,
                                    DataReferenceResolver resolver, DemuxerOptions options) throws IOException,
            MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded, InterruptedException {
        var path = segment.uri();
        var query = path.indexOf('?');
        if (query >= 0) {
            path = path.substring(0, query);
        }
        var lower = path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".vtt") || lower.endsWith(".webvtt")) {
            return true;
        }
        try (var source = new SegmentSource(List.of(part), resolver, options.limits())) {
            var head = new byte[(int) Math.min(16, source.size())];
            source.readFully(0, head, 0, head.length);
            var text = new String(head, StandardCharsets.UTF_8);
            if (text.startsWith("﻿")) {
                text = text.substring(1);
            }
            return text.startsWith(WEBVTT);
        }
    }

    /**
     * Returns the MPEG-2 timestamp a stream's timeline starts from: the PES timestamp of a transport stream
     * demuxer's origin, or the timestamp of the first frame of packed audio.
     *
     * @param stream the opened stream
     * @return the 90 kHz origin, or {@code null} for a stream on no MPEG-2 timeline
     */
    static Long originOf(Opened stream) {
        if (stream.packedOrigin() != null) {
            return stream.packedOrigin();
        }
        if (stream.demuxer() instanceof TsDemuxer ts) {
            return ts.originTicks();
        }
        return stream.demuxer() instanceof TsKeyFrames keyFrames ? keyFrames.originTicks() : null;
    }

    /**
     * Returns whether a part starts with a transport stream packet.
     *
     * @param part the part to look at
     * @param resolver opens it
     * @param options the limits
     * @return {@code true} when its first byte is the sync byte {@code 0x47}
     */
    private static boolean isTransportStream(SegmentSource.Part part, DataReferenceResolver resolver,
                                             DemuxerOptions options) throws IOException, MediaException.Malformed,
            MediaException.Unsupported, MediaException.LimitExceeded, InterruptedException {
        try (var source = new SegmentSource(List.of(part), resolver, options.limits())) {
            var head = new byte[1];
            return source.size() >= 188 && source.read(0, head, 0, 1) == 1 && head[0] == 0x47;
        }
    }

    /**
     * Reads an AES-128 key.
     *
     * @param uri the location of the key
     * @param resolver opens it
     * @param options the limits
     * @return the 16-byte key
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the key is not 16 bytes
     * @throws MediaException.Unsupported if the input uses a feature that is not supported
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws InterruptedException if the thread is interrupted
     */
    private static byte[] keyBytes(String uri, DataReferenceResolver resolver, DemuxerOptions options)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                   InterruptedException {
        try (var source = new SegmentSource(List.of(SegmentSource.Part.of(uri)), resolver, options.limits())) {
            if (source.size() != 16) {
                throw new MediaException.Malformed("the AES-128 key " + uri + " is " + source.size()
                        + " bytes, not 16");
            }
            var key = new byte[16];
            source.readFully(0, key, 0, 16);
            return key;
        }
    }

    /**
     * Returns the {@code SAMPLE-AES} key of a transport stream or packed audio segment: the key the
     * {@linkplain DemuxerOptions#decryptionKeys() keys of the options} give for the identifier of sixteen zero bytes,
     * or else, for the {@code identity} key format, the key its URI names; with the {@code IV} of its
     * {@code EXT-X-KEY} or else its media sequence number as the initialization vector.
     *
     * @param key the key tag in force
     * @param sequence the media sequence number of the segment
     * @param resolver opens the key files
     * @param options the limits and the keys
     * @param fetched the keys read so far, by URI
     * @return the key
     * @throws IllegalStateException if the keys of the options return a key that is not 16 bytes long
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.Unsupported if the method is not {@code SAMPLE-AES}
     * @throws MediaException.MissingKey if the options give no key and the key format is not {@code identity} or
     * the key has no URI
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws InterruptedException if the thread is interrupted
     */
    private static SampleAesKey sampleAesKey(HlsPlaylist.Key key, long sequence, DataReferenceResolver resolver,
                                             DemuxerOptions options, Map<String, byte[]> fetched) throws IOException,
            MediaException.Malformed, MediaException.Unsupported, MediaException.MissingKey,
            MediaException.LimitExceeded, InterruptedException {
        if (!key.method().equals("SAMPLE-AES")) {
            throw new MediaException.Unsupported.Feature("hls", "the key method " + key.method()
                    + " for transport stream "
                    + "and packed audio segments");
        }
        var given = options.decryptionKeys().find(new byte[16]).orElse(null);
        if (given == null) {
            if (key.uri() == null || !key.format().equals("identity")) {
                throw new MediaException.MissingKey(null, key.format(), key.uri(), "no decryption key for the "
                        + "SAMPLE-AES key of format " + key.format() + (key.uri() == null ? " without a URI" : " at "
                        + key.uri()) + ": supply it through DemuxerOptions.decryptionKeys");
            }
            given = fetched.get(key.uri());
            if (given == null) {
                given = keyBytes(key.uri(), resolver, options);
                fetched.put(key.uri(), given);
            }
        } else if (given.length != 16) {
            throw new IllegalStateException("the decryption keys returned a SAMPLE-AES key of " + given.length
                    + " bytes, not 16");
        }
        return SampleAesKey.of(given, key.iv() != null ? key.iv() : sequenceIv(sequence));
    }

    /**
     * Returns the keys of the segments joined in a source, each from the start of its part.
     *
     * @param source the joined segments
     * @param keys the key of each segment, {@code null} for a clear one
     * @param first the index of the first segment's part: {@code 1} behind an initialization section
     * @return the keys
     */
    private static SampleAesKeys segmentSchedule(SegmentSource source, List<SampleAesKey> keys, int first) {
        var offsets = new ArrayList<Long>();
        var values = new ArrayList<SampleAesKey>();
        for (var index = 0; index < keys.size(); index++) {
            var start = source.start(first + index);
            if (!offsets.isEmpty() && offsets.getLast() == start) {
                // an empty segment: the next one starts at the same offset
                offsets.removeLast();
                values.removeLast();
            }
            offsets.add(start);
            values.add(keys.get(index));
        }
        return SampleAesKeys.ranges(offsets.stream().mapToLong(Long::longValue).toArray(),
                values.toArray(SampleAesKey[]::new));
    }

    /**
     * Returns the initialization vector of a segment without an {@code IV}: its media sequence number as a 128-bit
     * big-endian integer.
     *
     * @param sequence the media sequence number
     * @return the initialization vector
     */
    private static byte[] sequenceIv(long sequence) {
        var iv = new byte[16];
        for (var index = 0; index < 8; index++) {
            iv[15 - index] = (byte) (sequence >>> (8 * index));
        }
        return iv;
    }

    /**
     * Describes one stream of the merge.
     *
     * @param demuxer the demuxer of the stream, or {@code null}
     * @param offsetMicros the time added to its timestamps
     * @param media the rendition that names it, or {@code null}
     * @param resources the sources it reads
     * @return the stream
     */
    private static StreamMerge.Stream stream(Demuxer demuxer, long offsetMicros, HlsPlaylist.Media media,
                                             List<MediaSource> resources) {
        if (media == null) {
            return new StreamMerge.Stream(demuxer, offsetMicros, null, null, Set.of(), resources);
        }
        var attributes = media.attributes();
        var language = attributes.get("LANGUAGE");
        var dispositions = new HashSet<TrackDisposition>();
        if ("YES".equals(attributes.get("DEFAULT"))) {
            dispositions.add(TrackDisposition.DEFAULT);
        }
        if ("YES".equals(attributes.get("FORCED"))) {
            dispositions.add(TrackDisposition.FORCED);
        }
        var characteristics = attributes.getOrDefault("CHARACTERISTICS", "");
        if (characteristics.contains("public.accessibility.transcribes-spoken-dialog")) {
            dispositions.add(TrackDisposition.HEARING_IMPAIRED);
        }
        if (characteristics.contains("public.accessibility.describes-video")) {
            dispositions.add(TrackDisposition.VISUAL_IMPAIRED);
        }
        return new StreamMerge.Stream(demuxer, offsetMicros, language == null ? null
                : Languages.bibliographicCode(language), attributes.get("NAME"), dispositions, resources);
    }

    /**
     * Closes a stream after a failure, keeping the failure.
     *
     * @param demuxer the demuxer of the stream, or {@code null}
     * @param resources the sources it reads
     */
    static void closeQuietly(Demuxer demuxer, List<MediaSource> resources) {
        try {
            if (demuxer != null) {
                demuxer.close();
            }
        } catch (RuntimeException ignored) {
            // the failure being reported matters more
        }
        for (var resource : resources) {
            try {
                resource.close();
            } catch (RuntimeException ignored) {
                // the failure being reported matters more
            }
        }
    }

    /**
     * Decodes playlist text: UTF-8, a byte order mark removed, line breaks normalized.
     *
     * @param bytes the playlist bytes
     * @return the text
     */
    private static String text(byte[] bytes) {
        var text = TextFiles.normalizeLineBreaks(new String(bytes, StandardCharsets.UTF_8));
        return text.startsWith("﻿") ? text.substring(1) : text;
    }

    /**
     * {@return the variant streams of the master playlist, in playlist order, whether read or not; empty for a media
     * playlist read on its own}
     */
    public List<HlsVariant> variants() {
        return variants;
    }

    /**
     * Returns the date ranges of the media playlists read so far ({@code EXT-X-DATERANGE}), by start date: the tags of
     * one {@code ID}, in one playlist or several, merged into one range. A followed live playlist adds the ranges of
     * each reload.
     *
     * <p>A range whose tags lack an {@code ID} or a {@code START-DATE} in the form of RFC 8216 clause 4.3.2.6 is left
     * out, as a date range only informs. A range ends at its {@code END-DATE}, or else after its {@code DURATION}
     * from its start, or else, with {@code END-ON-NEXT=YES}, where the next range of its {@code CLASS} starts.
     *
     * @return the date ranges
     */
    public List<HlsDateRange> dateRanges() {
        return state.dateRanges;
    }

    private List<HlsDateRange> resolvedDateRanges() {
        var states = new ArrayList<>(dateRanges.values());
        states.removeIf(dated -> dated.startDateMicros() == HlsPlaylist.Segment.NO_DATE);
        states.sort(Comparator.comparingLong(DateRangeState::startDateMicros));
        var result = new ArrayList<HlsDateRange>();
        for (var index = 0; index < states.size(); index++) {
            var dated = states.get(index);
            var attributes = dated.attributes();
            Instant end = null;
            var endDate = attributes.get("END-DATE");
            var endMicros = endDate == null ? HlsPlaylist.Segment.NO_DATE : HlsPlaylist.date(endDate.strip());
            if (endMicros != HlsPlaylist.Segment.NO_DATE) {
                end = instant(endMicros);
            }
            var range = new HlsDateRange(attributes.get("ID"), instant(dated.startDateMicros()), null,
                    dated.timeMicros(), attributes);
            if (end == null && range.duration().isPresent()) {
                end = range.startDate().plus(range.duration().get());
            }
            if (end == null && range.endsOnNext()) {
                for (var later = index + 1; later < states.size() && end == null; later++) {
                    var next = states.get(later);
                    if (next.startDateMicros() > dated.startDateMicros()
                            && Objects.equals(next.attributes().get("CLASS"), attributes.get("CLASS"))) {
                        end = instant(next.startDateMicros());
                    }
                }
            }
            result.add(end == null ? range : new HlsDateRange(range.id(), range.startDate(), end, dated.timeMicros(),
                    attributes));
        }
        return List.copyOf(result);
    }

    /**
     * Converts microseconds since the epoch to an instant.
     *
     * @param micros the microseconds
     * @return the instant
     */
    private static Instant instant(long micros) {
        return Instant.ofEpochSecond(Math.floorDiv(micros, 1_000_000), Math.floorMod(micros, 1_000_000) * 1000L);
    }

    @Override
    public ContainerFormat format() {
        return ContainerFormat.HLS;
    }

    @Override
    public List<Track> tracks() {
        return merge.tracks();
    }

    @Override
    public Map<String, String> metadata() {
        return Map.of();
    }

    @Override
    public Map<String, String> trackMetadata(int trackId) {
        return merge.trackMetadata(trackId);
    }

    @Override
    public Set<TrackDisposition> trackDisposition(int trackId) {
        return merge.trackDisposition(trackId);
    }

    /**
     * {@inheritDoc}
     *
     * <p>The duration is the longest stream's, or the longest sum of a media playlist's segment durations; -1 when a
     * live playlist is followed.
     * @throws IOException if reading the source fails
     * @throws MediaException if the demuxer reads the input to find the duration and it is damaged, unsupported or
     * above the limits
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public long durationMicros() throws IOException, MediaException, InterruptedException {
        return calls.call(this::readDuration);
    }

    private long readDuration() throws IOException, MediaException, InterruptedException {
        if (playlistDuration < 0) {
            return -1;
        }
        var measured = merge.durationMicros();
        return measured >= 0 ? measured : playlistDuration;
    }

    @Override
    public Packet read() throws IOException, MediaException, InterruptedException {
        return calls.call(() -> {
            try {
                return merge.read();
            } finally {
                state.dateRanges = found;
            }
        });
    }

    @Override
    public boolean isSeekable() {
        return merge.isSeekable();
    }

    @Override
    public void seek(long micros) throws IOException, MediaException, InterruptedException {
        calls.seek(() -> merge.seek(micros));
    }

    @Override
    public void close() {
        merge.close();
    }
}

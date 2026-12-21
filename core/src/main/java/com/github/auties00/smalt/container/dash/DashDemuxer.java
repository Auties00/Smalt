package com.github.auties00.smalt.container.dash;

import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.container.EventMessage;
import com.github.auties00.smalt.container.internal.ExactSeeks;
import com.github.auties00.smalt.container.internal.Languages;
import com.github.auties00.smalt.container.internal.SegmentSource;
import com.github.auties00.smalt.container.internal.StreamMerge;
import com.github.auties00.smalt.container.internal.Uris;
import com.github.auties00.smalt.container.internal.WebVttSegmentReader;
import com.github.auties00.smalt.container.mp4.Mp4Demuxer;
import com.github.auties00.smalt.container.mp4.TrackEncryption;
import com.github.auties00.smalt.container.ts.TsDemuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.io.ReaderCalls;
import com.github.auties00.smalt.internal.io.ReaderState;
import com.github.auties00.smalt.internal.io.SourceBytes;
import com.github.auties00.smalt.internal.subtitle.TextFiles;
import com.github.auties00.smalt.io.DataReferenceResolver;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackDisposition;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Demuxes an MPEG-DASH presentation (ISO/IEC 23009-1): a media presentation description with the segments of
 * every representation it describes.
 *
 * <p>The manifest is the source; every segment is opened through the {@link DemuxerOptions#dataReferences()
 * resolver} of the options, which receives each URL resolved against the base URLs of the manifest, its period,
 * adaptation set and representation, relative to the manifest's location (empty for a manifest read from a source)
 * unless it is absolute: {@link DataReferenceResolver#directory(Path)} over the manifest's directory reads a
 * presentation on disk, as {@link #open(Path)} does, and an application's resolver reads one served over HTTP.
 * {@link #open(String, DemuxerOptions, DashDemuxerOptions)} opens the manifest itself through the resolver, by its
 * location. Without a resolver the demuxer fails with {@link MediaException.Unsupported}. Several {@code BaseURL}
 * elements of one element are alternative locations (clause 5.6.5): a segment that cannot be resolved or opened at
 * the first is read from the next. The remote elements of the manifest ({@code xlink:href}, clause 5.5) are read
 * through the resolver when the demuxer opens, whatever their {@code xlink:actuate}; a link to
 * {@code urn:mpeg:dash:resolve-to-zero:2013}, and one that cannot be resolved or read, removes its element.
 *
 * <p>Every representation of every period is a stream, except those of adaptation sets or representations with an
 * {@code EssentialProperty} the demuxer does not understand (clause 5.8.4.8; trick play among them; the colour
 * description of ISO/IEC 23001-8 is understood); a {@linkplain DashDemuxerOptions#representationSelector()
 * representation selector} reads one representation of each adaptation set, or of the adaptation sets an adaptation
 * set switching property links, and {@linkplain DashDemuxerOptions#preferredLanguages() preferred languages} one
 * audio and one text adaptation set of each period. {@link #representations()} lists them all. A representation's
 * segments are read as one file: the initialization segment and the media segments of a {@code SegmentTemplate}
 * (with a {@code SegmentTimeline}, whose segment sequences ({@code S@k}) give the segments {@code $SubNumber$}
 * numbers from 1, as ISO/IEC 23009-1:2022 does, or a segment duration over the period or, in a dynamic manifest, the
 * segments that end within its {@code timeShiftBufferDepth} before its {@code publishTime}), a {@code SegmentList}
 * (with media ranges), or the single file of a {@code SegmentBase} or a {@code BaseURL}; the segments of a timeline
 * that start at or after the end of their period are not read. Fragmented MP4 segments are read with
 * {@link Mp4Demuxer}, transport stream segments with {@link TsDemuxer}, WebVTT segments as one track (each segment's
 * {@code X-TIMESTAMP-MAP}, if any, moving its cue times), and a single file of another container, such as a WebVTT or
 * TTML subtitle file, with the demuxer {@link Containers} recognizes. The tracks of all streams are numbered from one
 * in stream order and their packets interleaved in decoding order, each stream's timestamps moved to the
 * presentation timeline by its period start less its {@code presentationTimeOffset}. An adaptation set's (or
 * representation's) {@code lang} becomes its tracks' language when they declare none, its {@code Label} their
 * {@code title} metadata, and its roles and audio description accessibility their dispositions. Protected
 * fragmented MP4 segments are decrypted with the {@link DemuxerOptions#decryptionKeys() keys of the options}, or
 * passed through encrypted when the options {@linkplain DemuxerOptions#keepsEncryption() keep the encryption};
 * {@link #contentProtection(int)} gives the {@code ContentProtection} descriptors of a track's adaptation set and
 * representation, and {@link #trackEncryption(int)} the protection its initialization segment declares.
 * {@link #eventMessages()} gives the events of the periods' {@code EventStream} elements and the event message boxes
 * ({@code emsg}) of the fragmented MP4 segments.
 *
 * <p>A dynamic manifest is read as far as it lists at its {@code publishTime}, or, when the options
 * {@linkplain DashDemuxerOptions#followsLive() follow live manifests}, from near its live edge on as its segments
 * become available, the manifest reloaded when its {@code minimumUpdatePeriod} asks or an MPD event expires it:
 * each stream then continues from period to period, and {@link #read()} waits for the next segments of a stream
 * once every packet of the other streams before their time is read.
 *
 * <p>Instances are not thread-safe. The source is not closed by the demuxer; the files it resolves are closed by
 * {@link #close()}.
 *
 * @apiNote Without a representation selector every representation is read, so a ladder of representations is read
 * in full once per representation: choose one with {@link DashDemuxerOptions#representationSelector()}, such as
 * {@link DashDemuxerOptions.RepresentationSelector#bandwidthAtMost(long)}.
 */
public final class DashDemuxer implements Demuxer {
    static {
        // each stream seeks as the demuxer of its segments does
        ExactSeeks.register(DashDemuxer.class, demuxer -> ((DashDemuxer) demuxer).merge.seeksExactly());
    }

    /**
     * The streams.
     */
    private final StreamMerge merge;

    /**
     * The events found so far, which {@link #eventMessages()} returns once the call that found them ends.
     */
    private List<EventMessage> found = List.of();

    /**
     * What {@link #found} was made of: the list of each stream, and the number of events of the followed manifest.
     */
    private final List<List<EventMessage>> foundIn = new ArrayList<>();

    private int foundInManifest;

    /**
     * What changes while the demuxer reads, beside its streams.
     */
    private static final class State implements ReaderState<State> {
        /**
         * The events the calls that ended found.
         */
        private List<EventMessage> events = List.of();

        @Override
        public void copyFrom(State from) {
            events = from.events;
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
     * The presentation duration the manifest declares, or -1; -1 for a followed manifest.
     */
    private final long declaredDuration;

    /**
     * The content protection descriptors of each stream, in stream order.
     */
    private final List<List<ContentProtection>> protections;

    /**
     * The events of the manifest's event streams, or {@code null} for a followed manifest, whose reloads add to
     * them.
     */
    private final List<EventMessage> manifestEvents;

    /**
     * The shared state of a followed manifest, or {@code null}.
     */
    private final LiveState live;

    /**
     * The presentation time of media time zero of each stream, in microseconds, in stream order.
     */
    private final long[] offsets;

    /**
     * Every representation the manifest describes, in document order.
     */
    private final List<DashRepresentation> representations;

    /**
     * Opens a presentation under the default options, which resolve no file: a manifest that names a segment
     * fails, so a presentation is read with {@link #DashDemuxer(MediaSource, DemuxerOptions)} and a resolver.
     *
     * @param source the manifest
     * @throws IOException if reading fails
     * @throws MediaException.Malformed if the manifest or a segment is malformed
     * @throws MediaException.Unsupported if a segment cannot be resolved
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public DashDemuxer(MediaSource source) throws IOException, MediaException, InterruptedException {
        this(source, DemuxerOptions.defaults());
    }

    /**
     * Opens a presentation under the default DASH options.
     *
     * @param source the manifest, not closed by the demuxer
     * @param options the limits, the resolver of the segments, and the decryption keys
     * @throws IOException if reading fails
     * @throws MediaException.Malformed if the manifest or a segment is malformed
     * @throws MediaException.Unsupported if a segment cannot be resolved, a live manifest addresses segments by
     * duration without a publish time, or a representation's segments are in no container Smalt reads
     * @throws MediaException.LimitExceeded if the manifest or a representation exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public DashDemuxer(MediaSource source, DemuxerOptions options) throws IOException, MediaException,
            InterruptedException {
        this(source, options, DashDemuxerOptions.defaults());
    }

    /**
     * Opens a presentation. The manifest has no location here, so the URLs it names resolve against an empty base,
     * and a dynamic manifest with a {@code minimumUpdatePeriod} but no {@code Location} cannot be reloaded: open it
     * with {@link #open(String, DemuxerOptions, DashDemuxerOptions)} to follow it.
     *
     * @param source the manifest, not closed by the demuxer
     * @param options the limits, the resolver of the segments, and the decryption keys
     * @param dashOptions the representations to read, and how a dynamic manifest is followed
     * @throws IllegalStateException if the representation selector returns no representation it was offered
     * @throws IOException if reading fails, or the wait for a followed manifest is interrupted
     * @throws MediaException.Malformed if the manifest or a segment is malformed
     * @throws MediaException.Unsupported if a segment cannot be resolved, a live manifest addresses segments by
     * duration without a publish time, a representation's segments are in no container Smalt reads, or a dynamic
     * manifest to follow cannot be reloaded
     * @throws MediaException.LimitExceeded if the manifest or a representation exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public DashDemuxer(MediaSource source, DemuxerOptions options, DashDemuxerOptions dashOptions)
            throws IOException, MediaException, InterruptedException {
        this(text(SourceBytes.readAll(Objects.requireNonNull(source, "source"),
                Objects.requireNonNull(options, "options").limits(), true)), "", options, dashOptions);
    }

    /**
     * Opens a presentation from its manifest text.
     *
     * @param text the manifest text
     * @param uri the location of the manifest, against which its URLs resolve; empty when unknown
     * @param options the demuxing options
     * @param dashOptions the DASH options
     */
    private DashDemuxer(String text, String uri, DemuxerOptions options, DashDemuxerOptions dashOptions)
            throws IOException, MediaException, InterruptedException {
        Objects.requireNonNull(dashOptions, "dashOptions");
        var resolver = options.dataReferences();
        var inner = options.toBuilder().noDataReferences().build();
        var follow = dashOptions.followsLive();
        var context = new DashManifest.Context(uri, resolver, options.limits(),
                follow ? dashOptions.clock().instant() : null, new HashMap<>());
        var manifest = DashManifest.parse(text, context);
        var offset = Duration.ZERO;
        if (follow && manifest.dynamic()) {
            var measured = clockOffset(manifest, uri, resolver, options, dashOptions, true);
            if (measured != null && !measured.isZero()) {
                offset = measured;
                context = context.at(context.now().plus(offset));
                manifest = DashManifest.parse(text, context);
            }
        }
        this.representations = manifest.representations().stream().map(DashManifest.Representation::description)
                .toList();
        var streams = new ArrayList<StreamMerge.Stream>();
        var descriptors = new ArrayList<List<ContentProtection>>();
        var streamOffsets = new ArrayList<Long>();
        if (follow && manifest.dynamic()) {
            if (manifest.minimumUpdateMicros() >= 0 && manifest.location() == null && uri.isEmpty()) {
                throw new MediaException.Unsupported.Feature("dash",
                        "following a dynamic manifest that changes, read from "
                        + "a source: open it by its location to reload it");
            }
            this.live = new LiveState(text, context, manifest, options, dashOptions, inner, offset);
            try {
                live.start(streams, descriptors, streamOffsets);
            } catch (Throwable exception) {
                closeAll(streams);
                throw exception;
            }
            this.declaredDuration = -1;
            this.manifestEvents = null;
        } else {
            this.live = null;
            try {
                for (var period : manifest.periods()) {
                    for (var representation : select(period.representations(), dashOptions)) {
                        var opened = open(representation.mimeType(), representation.parts(), resolver, options,
                                inner);
                        streams.add(stream(opened, representation, representation.offsetMicros()));
                        descriptors.add(representation.protections());
                        streamOffsets.add(representation.offsetMicros());
                    }
                }
            } catch (Throwable exception) {
                closeAll(streams);
                throw exception;
            }
            this.declaredDuration = manifest.durationMicros();
            this.manifestEvents = manifest.events();
        }
        this.merge = new StreamMerge(streams);
        this.protections = List.copyOf(descriptors);
        this.offsets = streamOffsets.stream().mapToLong(Long::longValue).toArray();
        this.found = joinedEvents();
        noteEvents();
    }

    /**
     * Opens a presentation on disk under the default limits: the manifest file, and the segments it addresses in its
     * directory and the directories below it.
     *
     * @param manifest the manifest file
     * @return the demuxer, which the caller closes
     * @throws IOException if reading fails
     * @throws MediaException.Malformed if the manifest or a segment is malformed
     * @throws MediaException.Unsupported if a segment is not in the manifest's directory, a live manifest addresses
     * segments by duration without a publish time, or a representation's segments are in no container Smalt reads
     * @throws MediaException.LimitExceeded if the manifest or a representation exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static DashDemuxer open(Path manifest) throws IOException, MediaException, InterruptedException {
        return open(manifest, DemuxerOptions.defaults());
    }

    /**
     * Opens a presentation on disk under the default DASH options: the manifest file, and the segments it addresses
     * in its directory and the directories below it, whatever resolver the options hold.
     *
     * @param manifest the manifest file
     * @param options the limits and the decryption keys
     * @return the demuxer, which the caller closes
     * @throws IOException if reading fails
     * @throws MediaException.Malformed if the manifest or a segment is malformed
     * @throws MediaException.Unsupported if a segment is not in the manifest's directory, a live manifest addresses
     * segments by duration without a publish time, or a representation's segments are in no container Smalt reads
     * @throws MediaException.LimitExceeded if the manifest or a representation exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static DashDemuxer open(Path manifest, DemuxerOptions options) throws IOException, MediaException,
            InterruptedException {
        return open(manifest, options, DashDemuxerOptions.defaults());
    }

    /**
     * Opens a presentation on disk: the manifest file, and the segments and remote elements it addresses in its
     * directory and the directories below it, whatever resolver the options hold. A followed dynamic manifest is
     * reloaded from the file.
     *
     * @param manifest the manifest file
     * @param options the limits and the decryption keys
     * @param dashOptions the representations to read, and how a dynamic manifest is followed
     * @return the demuxer, which the caller closes
     * @throws IllegalStateException if the representation selector returns no representation it was offered
     * @throws IOException if reading fails, or the wait for a followed manifest is interrupted
     * @throws MediaException.Malformed if the manifest or a segment is malformed
     * @throws MediaException.Unsupported if a segment is not in the manifest's directory, a live manifest addresses
     * segments by duration without a publish time, or a representation's segments are in no container Smalt reads
     * @throws MediaException.LimitExceeded if the manifest or a representation exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static DashDemuxer open(Path manifest, DemuxerOptions options, DashDemuxerOptions dashOptions)
            throws IOException, MediaException, InterruptedException {
        Objects.requireNonNull(manifest, "manifest");
        Objects.requireNonNull(options, "options");
        var directory = manifest.toAbsolutePath().getParent();
        var name = new StringBuilder();
        for (var character : manifest.getFileName().toString().toCharArray()) {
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
                .build(), dashOptions);
    }

    /**
     * Opens a presentation by the location of its manifest, which the {@linkplain DemuxerOptions#dataReferences()
     * resolver} of the options opens like every file it names: the URLs of the manifest resolve against it, and a
     * followed dynamic manifest is reloaded from it unless it names a {@code Location}.
     *
     * @param uri the location of the manifest, such as the URL an
     * {@linkplain DataReferenceResolver#http(java.net.URI, com.github.auties00.smalt.io.HttpSourceOptions) HTTP
     * resolver} resolves
     * @param options the limits, the resolver of the manifest and the files it names, and the decryption keys
     * @param dashOptions the representations to read, and how a dynamic manifest is followed
     * @return the demuxer, which the caller closes
     * @throws IllegalStateException if the representation selector returns no representation it was offered
     * @throws IOException if reading fails, or the wait for a followed manifest is interrupted
     * @throws MediaException.Malformed if the manifest or a segment is malformed
     * @throws MediaException.Unsupported if the manifest or a segment cannot be resolved, a live manifest addresses
     * segments by duration without a publish time, or a representation's segments are in no container Smalt reads
     * @throws MediaException.LimitExceeded if the manifest or a representation exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static DashDemuxer open(String uri, DemuxerOptions options, DashDemuxerOptions dashOptions)
            throws IOException, MediaException, InterruptedException {
        Objects.requireNonNull(uri, "uri");
        Objects.requireNonNull(options, "options");
        return new DashDemuxer(fetch(uri, options.dataReferences(), options), uri, options, dashOptions);
    }

    /**
     * Reads a manifest through a resolver.
     *
     * @param uri its location
     * @param resolver opens it
     * @param options the limits
     * @return its text
     */
    static String fetch(String uri, DataReferenceResolver resolver, DemuxerOptions options) throws IOException,
            MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded, InterruptedException {
        try (var source = new SegmentSource(List.of(SegmentSource.Part.of(uri)), resolver, options.limits())) {
            return text(SourceBytes.readAll(source, options.limits(), false));
        }
    }

    /**
     * Returns how far the server's clock is ahead of the options' clock, as the first {@code UTCTiming} element of a
     * manifest whose scheme the demuxer reads gives it (ISO/IEC 23009-1 clause 5.8.5.7): the time of a
     * {@code direct} scheme, which the server wrote when it served the manifest, or that the first URL of an
     * {@code http-xsdate} or {@code http-iso} scheme returns. An element whose URL cannot be read or whose time is
     * malformed is passed over, and the other schemes are not read.
     *
     * @param manifest the manifest whose {@code UTCTiming} elements are read
     * @param uri the location of the manifest, against which a URL resolves
     * @param resolver opens a URL
     * @param options the limits of a read
     * @param dashOptions the clock
     * @param remote whether the time may be fetched; otherwise only a {@code direct} scheme is read
     * @return the offset, or {@code null} when no element gives one
     * @throws InterruptedException if the thread is interrupted
     */
    private static Duration clockOffset(DashManifest.Manifest manifest, String uri, DataReferenceResolver resolver,
                                        DemuxerOptions options, DashDemuxerOptions dashOptions, boolean remote)
            throws InterruptedException {
        for (var timing : manifest.timings()) {
            try {
                var scheme = timing.scheme();
                if (scheme.equals("urn:mpeg:dash:utc:direct:2014") || scheme.equals("urn:mpeg:dash:utc:direct:2012")) {
                    return Duration.between(dashOptions.clock().instant(), DashManifest.time(timing.value()));
                }
                if (remote && resolver != null && (scheme.startsWith("urn:mpeg:dash:utc:http-xsdate:")
                        || scheme.startsWith("urn:mpeg:dash:utc:http-iso:"))) {
                    var location = timing.value().split("\\s+")[0];
                    var served = DashManifest.time(fetch(Uris.resolve(uri, location), resolver, options).strip());
                    return Duration.between(dashOptions.clock().instant(), served);
                }
            } catch (IOException | MediaException ignored) {
                // a time server that does not answer leaves the next element, or the options' clock
            }
        }
        return null;
    }

    /**
     * {@return the text of a manifest, its line breaks normalized and its byte order mark left out}
     *
     * @param bytes the manifest
     */
    private static String text(byte[] bytes) {
        var text = TextFiles.normalizeLineBreaks(TextFiles.decode(bytes, StandardCharsets.UTF_8));
        return text.startsWith("﻿") ? text.substring(1) : text;
    }

    /**
     * Chooses the representations of a period to read: with preferred languages, those of one audio and one text
     * selection group, then, with a representation selector, one of each selection group.
     *
     * @param representations the representations of the period, in document order
     * @param options the DASH options
     * @return the representations read, in document order
     * @throws IllegalStateException if the selector returns no representation it was offered
     */
    static List<DashManifest.Representation> select(List<DashManifest.Representation> representations,
                                                    DashDemuxerOptions options) {
        var groups = new LinkedHashMap<Integer, List<DashManifest.Representation>>();
        for (var representation : representations) {
            groups.computeIfAbsent(representation.group(), group -> new ArrayList<>()).add(representation);
        }
        if (!options.preferredLanguages().isEmpty()) {
            for (var type : List.of("audio", "text")) {
                var ofType = groups.values().stream().filter(group -> group.getFirst().description().contentType()
                        .equals(type)).toList();
                if (ofType.size() > 1) {
                    var kept = preferred(ofType, options.preferredLanguages());
                    groups.values().removeIf(group -> group != kept
                            && ofType.stream().anyMatch(other -> other == group));
                }
            }
        }
        var chosen = Collections.newSetFromMap(new IdentityHashMap<DashManifest.Representation, Boolean>());
        for (var group : groups.values()) {
            if (options.representationSelector().isEmpty()) {
                chosen.addAll(group);
                continue;
            }
            var descriptions = group.stream().map(DashManifest.Representation::description).toList();
            var picked = options.representationSelector().get().select(descriptions);
            var index = picked == null ? -1 : descriptions.indexOf(picked);
            if (index < 0) {
                throw new IllegalStateException("the representation selector returned " + picked + ", not one of "
                        + "the representations it was offered");
            }
            chosen.add(group.get(index));
        }
        return representations.stream().filter(chosen::contains).toList();
    }

    /**
     * Chooses the selection group of a content type by language: the first that matches the most preferred
     * language any of them matches, or else the first of the {@code main} role, or else the first.
     *
     * @param groups the groups, in order, at least one
     * @param languages the preferred languages, lower case, most preferred first
     * @return the group
     */
    private static List<DashManifest.Representation> preferred(List<List<DashManifest.Representation>> groups,
                                                               List<String> languages) {
        for (var language : languages) {
            for (var group : groups) {
                for (var representation : group) {
                    var declared = representation.language();
                    if (declared != null && matches(declared.strip().toLowerCase(java.util.Locale.ROOT), language)) {
                        return group;
                    }
                }
            }
        }
        for (var group : groups) {
            if (group.getFirst().main()) {
                return group;
            }
        }
        return groups.getFirst();
    }

    /**
     * {@return whether a language tag matches a preferred language: it is the language, or starts with it followed
     * by a hyphen}
     *
     * @param tag the declared tag, lower case
     * @param language the preferred language, lower case
     */
    private static boolean matches(String tag, String language) {
        return tag.equals(language) || tag.startsWith(language + "-");
    }

    /**
     * A representation's segments opened.
     *
     * @param demuxer the demuxer that reads them
     * @param resources the sources it reads, closed after it
     */
    record Opened(Demuxer demuxer, List<MediaSource> resources) {
    }

    /**
     * Opens the demuxer of a representation's segments.
     *
     * @param mime the MIME type of the segments, lower case
     * @param parts the initialization segment and media segments
     * @param resolver opens the segments
     * @param options the demuxing options of the presentation
     * @param inner the options of the segment demuxers, which resolve no data reference
     * @return the demuxer
     */
    static Opened open(String mime, List<SegmentSource.Part> parts, DataReferenceResolver resolver,
                       DemuxerOptions options, DemuxerOptions inner) throws IOException, MediaException,
            InterruptedException {
        if (mime.startsWith("text/vtt") && parts.size() > 1) {
            return new Opened(WebVttSegmentReader.open(parts, resolver, options, 0), List.of());
        }
        var source = new SegmentSource(parts, resolver, options.limits());
        try {
            Demuxer demuxer;
            if (mime.endsWith("/mp4")) {
                demuxer = new Mp4Demuxer(source, inner);
            } else if (mime.equals("video/mp2t")) {
                demuxer = new TsDemuxer(source, inner);
            } else {
                demuxer = Containers.openDemuxer(source, inner);
            }
            return new Opened(demuxer, List.of(source));
        } catch (Throwable exception) {
            source.close();
            throw exception;
        }
    }

    /**
     * {@return the stream of a representation opened}
     *
     * @param opened the demuxer of its segments
     * @param representation the representation whose language, label and dispositions the stream takes
     * @param offset the time added to its timestamps
     */
    private static StreamMerge.Stream stream(Opened opened, DashManifest.Representation representation, long offset) {
        var language = representation.language();
        return new StreamMerge.Stream(opened.demuxer(), offset,
                language == null ? null : Languages.bibliographicCode(language), representation.label(),
                representation.dispositions(), opened.resources());
    }

    /**
     * Closes the streams opened before a failure.
     *
     * @param streams the streams opened so far
     */
    private static void closeAll(List<StreamMerge.Stream> streams) {
        for (var stream : streams) {
            closeQuietly(new Opened(stream.demuxer(), stream.resources()));
        }
    }

    /**
     * Closes a demuxer and its sources, keeping a failure being reported.
     *
     * @param opened the demuxer and its sources
     */
    static void closeQuietly(Opened opened) {
        try {
            opened.demuxer().close();
        } catch (RuntimeException ignored) {
            // the failure being reported matters more
        }
        for (var resource : opened.resources()) {
            try {
                resource.close();
            } catch (RuntimeException ignored) {
                // the failure being reported matters more
            }
        }
    }

    /**
     * {@return every representation the manifest describes when the demuxer opened, in document order, whether read
     * or not: those of adaptation sets or representations with an essential property the demuxer does not
     * understand left out}
     */
    public List<DashRepresentation> representations() {
        return representations;
    }

    @Override
    public ContainerFormat format() {
        return ContainerFormat.DASH;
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
     * Returns the {@code ContentProtection} descriptors that apply to a track: those of its adaptation set, then
     * those of its representation, in document order.
     *
     * @param trackId the identifier of a track of {@link #tracks()}
     * @return the descriptors, empty for a clear representation or an unknown identifier
     */
    public List<ContentProtection> contentProtection(int trackId) {
        var index = merge.streamIndex(trackId);
        return index < 0 ? List.of() : protections.get(index);
    }

    /**
     * Returns how a track of fragmented MP4 segments is protected, as its initialization segment declares; see
     * {@link Mp4Demuxer#trackEncryption(int)}.
     *
     * @param trackId the identifier of a track of {@link #tracks()}
     * @return the protection, or empty for a clear track, a track of other segments, a track of a followed
     * manifest, or an unknown identifier
     */
    public Optional<TrackEncryption> trackEncryption(int trackId) {
        var index = merge.streamIndex(trackId);
        if (index < 0 || !(merge.demuxer(index) instanceof Mp4Demuxer segments)) {
            return Optional.empty();
        }
        return segments.trackEncryption(merge.innerTrackId(trackId));
    }

    /**
     * Returns the events of the presentation, timed on its timeline: those the periods' {@code EventStream} elements
     * list (ISO/IEC 23009-1 clause 5.10.2), in document order, then those the event message boxes of the fragmented
     * MP4 segments carry in band (clause 5.10.3.3), stream by stream, each moved by its stream's period start less
     * its {@code presentationTimeOffset}, and an event several representations, or several loads of a followed
     * manifest, repeat listed once.
     *
     * <p>The SCTE-35 splice information an {@code EventStream} of {@code urn:scte:scte35:2014:xml+bin} holds as a
     * base64 {@code Binary} is reported under {@code urn:scte:scte35:2013:bin}, as it arrives in band; another event's
     * message is its {@code messageData} attribute or its text, in UTF-8, or decoded from base64 when the event's
     * {@code contentEncoding} is {@code base64}. The segments are read as the demux reaches them, so the in-band events
     * join the list as their packets are read, and a followed manifest's events as it is reloaded.
     *
     * @return the events, an unmodifiable list
     */
    public List<EventMessage> eventMessages() {
        return state.events;
    }

    /**
     * Brings {@link State#events} up to date with the streams and the manifest at the end of a call.
     */
    private void noteEvents() {
        var changed = live != null && live.events().size() != foundInManifest;
        for (var index = 0; index < offsets.length; index++) {
            var events = streamEvents(index);
            if (index == foundIn.size()) {
                foundIn.add(events);
                changed = true;
            } else if (foundIn.get(index) != events) {
                foundIn.set(index, events);
                changed = true;
            }
        }
        if (changed) {
            foundInManifest = live == null ? 0 : live.events().size();
            found = joinedEvents();
        }
        state.events = found;
    }

    private List<EventMessage> streamEvents(int index) {
        return switch (merge.demuxer(index)) {
            case DashLiveStream followed -> followed.eventMessages();
            case Mp4Demuxer segments -> segments.eventMessages();
            default -> List.of();
        };
    }

    private List<EventMessage> joinedEvents() {
        var events = new ArrayList<>(live == null ? manifestEvents : live.events());
        for (var index = 0; index < offsets.length; index++) {
            var demuxer = merge.demuxer(index);
            if (demuxer instanceof DashLiveStream followed) {
                for (var event : followed.eventMessages()) {
                    if (!events.contains(event)) {
                        events.add(event);
                    }
                }
                continue;
            }
            if (!(demuxer instanceof Mp4Demuxer segments)) {
                continue;
            }
            for (var event : segments.eventMessages()) {
                var shift = Rational.MICROSECONDS.rescale(offsets[index], Rational.timeBaseOf(event.timescale()));
                var moved = EventMessage.of(event.schemeIdUri(), event.value(), event.timescale(),
                        Math.max(0, event.presentationTime() + shift), event.duration(), event.id(),
                        event.messageData());
                if (!events.contains(moved)) {
                    events.add(moved);
                }
            }
        }
        return List.copyOf(events);
    }

    /**
     * {@inheritDoc}
     *
     * <p>The duration is the manifest's {@code mediaPresentationDuration}, or the longest stream's; unknown for a
     * followed dynamic manifest.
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
        if (live != null) {
            return -1;
        }
        return declaredDuration >= 0 ? declaredDuration : merge.durationMicros();
    }

    @Override
    public Packet read() throws IOException, MediaException, InterruptedException {
        return calls.call(() -> {
            try {
                return merge.read();
            } finally {
                noteEvents();
            }
        });
    }

    @Override
    public boolean isSeekable() {
        return live == null && merge.isSeekable();
    }

    @Override
    public void seek(long micros) throws IOException, MediaException, InterruptedException {
        calls.seek(() -> {
            seekTo(micros);
            noteEvents();
        });
    }

    private void seekTo(long micros) throws IOException, MediaException, InterruptedException {
        if (live != null) {
            throw new UnsupportedOperationException("seeking a followed dynamic manifest");
        }
        merge.seek(micros);
    }

    @Override
    public void close() {
        merge.close();
    }

    /**
     * The state the followed streams of a dynamic manifest share.
     */
    private static final class LiveState implements DashLiveStream.Live {
        /**
         * The fewest live-edge segment durations a stream starts behind the current time without a
         * {@code suggestedPresentationDelay}.
         */
        private static final int EDGE_SEGMENTS = 3;

        private final DemuxerOptions options;
        private final DashDemuxerOptions dashOptions;
        private final DemuxerOptions inner;
        private final List<EventMessage> events = new ArrayList<>();
        private String text;
        private DashManifest.Context context;
        private DashManifest.Manifest manifest;
        private Instant loadedAt;
        private boolean expired;

        /**
         * How far the server's clock is ahead of the options' clock.
         */
        private Duration offset;

        /**
         * Holds the manifest loaded when the demuxer opened.
         *
         * @param text its text
         * @param context its location and resolver, at the time it was listed
         * @param manifest the manifest parsed from the text
         * @param options the demuxing options
         * @param dashOptions the DASH options
         * @param inner the options of the segment demuxers
         * @param offset how far the server's clock is ahead of the options' clock
         */
        LiveState(String text, DashManifest.Context context, DashManifest.Manifest manifest, DemuxerOptions options,
                  DashDemuxerOptions dashOptions, DemuxerOptions inner, Duration offset) {
            this.text = text;
            this.offset = offset;
            this.context = context;
            this.manifest = manifest;
            this.options = options;
            this.dashOptions = dashOptions;
            this.inner = inner;
            this.loadedAt = context.now();
            addEvents(manifest);
        }

        /**
         * Opens the streams: those of the representations read in the period of the start time, each from the
         * segment that holds it, waiting for the first segments when none is available yet.
         *
         * @param streams receives the streams
         * @param descriptors receives their content protection descriptors
         * @param offsets receives their offsets
         */
        void start(List<StreamMerge.Stream> streams, List<List<ContentProtection>> descriptors, List<Long> offsets)
                throws IOException, MediaException, InterruptedException {
            var since = now();
            while (true) {
                var start = startMicros(manifest);
                var period = startPeriod(manifest, start);
                if (period != null) {
                    for (var representation : select(period.representations(), dashOptions)) {
                        var segments = startSegments(representation.segments(), start);
                        if (segments.isEmpty()) {
                            continue;
                        }
                        var stream = new DashLiveStream(this, period, representation, segments);
                        streams.add(stream(new Opened(stream, List.of()), representation, stream.offsetMicros()));
                        descriptors.add(representation.protections());
                        offsets.add(stream.offsetMicros());
                    }
                }
                if (!streams.isEmpty() || manifest.ended()) {
                    return;
                }
                var timeout = dashOptions.liveStallTimeout().orElse(Duration.of(6 * Math.max(1_000_000,
                        Math.max(manifest.maxSegmentMicros(), manifest.minimumUpdateMicros())), ChronoUnit.MICROS));
                if (Duration.between(since, now()).compareTo(timeout) >= 0) {
                    return;
                }
                if (!reloadIfDue()) {
                    var reload = untilReloadMicros(now());
                    sleep(reload >= 0 ? Math.max(100_000, Math.min(reload, 1_000_000)) : 1_000_000);
                    manifest();
                }
            }
        }

        /**
         * {@return the presentation time reading starts at: the start of the time-shift buffer, or the live edge
         * less the presentation delay}
         *
         * @param listed the manifest
         */
        private long startMicros(DashManifest.Manifest listed) {
            if (dashOptions.liveFromFirstSegment() || listed.reachedMicros() < 0) {
                return Long.MIN_VALUE;
            }
            var delay = listed.suggestedDelayMicros();
            if (delay < 0) {
                var segment = listed.maxSegmentMicros();
                if (segment <= 0) {
                    segment = listed.representations().stream().mapToLong(DashManifest.Representation::segmentMicros)
                            .filter(micros -> micros > 0).findFirst().orElse(0);
                }
                delay = EDGE_SEGMENTS * segment;
            }
            return listed.reachedMicros() - delay;
        }

        /**
         * {@return the period reading starts in: the last whose start is at most the start time and that has a
         * segment, or else the first that has one}
         *
         * @param listed the manifest
         * @param start the start time
         */
        private static DashManifest.Period startPeriod(DashManifest.Manifest listed, long start) {
            DashManifest.Period found = null;
            for (var period : listed.periods()) {
                var available = period.representations().stream().anyMatch(representation ->
                        !representation.segments().isEmpty());
                if (!available) {
                    continue;
                }
                if (found == null || period.startMicros() <= start) {
                    found = period;
                }
            }
            return found;
        }

        /**
         * {@return the segments a stream starts with: from the last that starts at most the start time, or all}
         *
         * @param segments the segments available
         * @param start the start time
         */
        private static List<DashManifest.Segment> startSegments(List<DashManifest.Segment> segments, long start) {
            var first = 0;
            for (var index = 0; index < segments.size(); index++) {
                var segment = segments.get(index);
                if (segment.startMicros() >= 0 && segment.startMicros() <= start && segment.sub() <= 1) {
                    first = index;
                }
            }
            return segments.subList(first, segments.size());
        }

        /**
         * {@return the events of the manifest's event streams over its loads}
         */
        List<EventMessage> events() {
            return events;
        }

        /**
         * Adds the events of a load of the manifest that are new.
         *
         * @param loaded the manifest
         */
        private void addEvents(DashManifest.Manifest loaded) {
            for (var event : loaded.events()) {
                if (!events.contains(event)) {
                    events.add(event);
                }
            }
        }

        @Override
        public DashManifest.Manifest manifest() throws MediaException.Malformed, MediaException.Unsupported.Feature,
                MediaException.LimitExceeded, InterruptedException {
            manifest = DashManifest.parse(text, context.at(now()));
            addEvents(manifest);
            return manifest;
        }

        @Override
        public boolean reloadIfDue() throws IOException, MediaException.Malformed, MediaException.Unsupported,
                MediaException.LimitExceeded, InterruptedException {
            var update = manifest.minimumUpdateMicros();
            if (update < 0 && !expired) {
                return false;
            }
            var target = manifest.location() != null ? manifest.location() : context.uri();
            if (target.isEmpty()) {
                expired = false;
                return false;
            }
            var now = now();
            if (!expired && Duration.between(loadedAt, now).compareTo(Duration.of(update, ChronoUnit.MICROS)) < 0) {
                return false;
            }
            var reloaded = fetch(target, options.dataReferences(), options);
            var reloadedContext = new DashManifest.Context(target, options.dataReferences(), options.limits(), now,
                    new HashMap<>());
            manifest = DashManifest.parse(reloaded, reloadedContext);
            // the time a direct scheme gives follows every version, for the next; a time server is asked once, when
            // opening
            var direct = clockOffset(manifest, target, options.dataReferences(), options, dashOptions, false);
            if (direct != null) {
                offset = direct;
            }
            text = reloaded;
            context = reloadedContext;
            loadedAt = now;
            expired = false;
            addEvents(manifest);
            return true;
        }

        @Override
        public void expire() {
            expired = true;
        }

        @Override
        public long untilReloadMicros(Instant now) {
            if (expired) {
                return 0;
            }
            var update = manifest.minimumUpdateMicros();
            if (update < 0) {
                return -1;
            }
            var elapsed = Duration.between(loadedAt, now);
            return Math.max(0, update - Math.min(update, elapsed.isNegative() ? 0 : elapsed.toNanos() / 1000));
        }

        @Override
        public Instant now() {
            return dashOptions.clock().instant().plus(offset);
        }

        @Override
        public void sleep(long micros) throws InterruptedException {
            dashOptions.sleeper().sleep(Duration.of(micros, ChronoUnit.MICROS));
        }

        @Override
        public DashDemuxerOptions options() {
            return dashOptions;
        }

        @Override
        public Opened open(DashManifest.Representation representation, List<DashManifest.Segment> segments)
                throws IOException, MediaException, InterruptedException {
            return DashDemuxer.open(representation.mimeType(), representation.parts(segments),
                    options.dataReferences(), options, inner);
        }

        @Override
        public DashManifest.Representation continuation(DashManifest.Period period,
                                                        DashManifest.Representation previous) {
            var candidates = select(period.representations(), dashOptions);
            var type = previous.description().contentType();
            for (var candidate : candidates) {
                if (candidate.id().equals(previous.id()) && candidate.description().contentType().equals(type)) {
                    return candidate;
                }
            }
            var set = previous.description().adaptationSetId();
            if (set.isPresent()) {
                for (var candidate : candidates) {
                    if (candidate.description().adaptationSetId().equals(set)) {
                        return candidate;
                    }
                }
            }
            for (var candidate : candidates) {
                if (candidate.description().contentType().equals(type)) {
                    return candidate;
                }
            }
            return null;
        }
    }
}

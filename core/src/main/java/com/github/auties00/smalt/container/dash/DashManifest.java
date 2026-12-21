package com.github.auties00.smalt.container.dash;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.container.EventMessage;
import com.github.auties00.smalt.container.ProtectionSystem;
import com.github.auties00.smalt.container.internal.SegmentSource;
import com.github.auties00.smalt.container.internal.Uris;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.internal.io.SourceBytes;
import com.github.auties00.smalt.internal.subtitle.TextFiles;
import com.github.auties00.smalt.internal.xml.XmlReader;
import com.github.auties00.smalt.io.DataReference;
import com.github.auties00.smalt.io.DataReferenceResolver;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.TrackDisposition;

import java.nio.ByteBuffer;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses a DASH media presentation description (ISO/IEC 23009-1 clause 5) into the segments of each
 * representation: its periods, adaptation sets and representations, the base URLs (several at one level being
 * alternatives, clause 5.6.5), and the segment addressing of {@code SegmentTemplate} (with a {@code SegmentTimeline},
 * whose segment sequences {@code $SubNumber$} numbers, or a segment duration), {@code SegmentList} and
 * {@code SegmentBase}, inherited from the period and the adaptation set, and the events of the periods'
 * {@code EventStream} elements (clause 5.10.2). The remote elements of the manifest ({@code xlink:href}, clause 5.5)
 * are resolved before it is read. The segments of a dynamic manifest are those available at a time, its
 * {@code publishTime} or the wall clock.
 */
final class DashManifest {
    /**
     * The MPD namespace.
     */
    static final String NAMESPACE = "urn:mpeg:dash:schema:mpd:2011";

    /**
     * The XLink namespace.
     */
    private static final String XLINK = "http://www.w3.org/1999/xlink";

    /**
     * The link of a remote element that resolves to nothing (ISO/IEC 23009-1 clause 5.5.3).
     */
    private static final String RESOLVE_TO_ZERO = "urn:mpeg:dash:resolve-to-zero:2013";

    /**
     * The deepest chain of remote elements resolved, each naming the next.
     */
    private static final int MAX_LINK_DEPTH = 5;

    /**
     * The most alternative base URLs kept for one element.
     */
    private static final int MAX_BASE_URLS = 8;

    /**
     * The scheme of the trick-play property, whose adaptation sets are read only by trick play.
     */
    private static final String TRICK_MODE = "http://dashif.org/guidelines/trickmode";

    /**
     * The scheme of the property that links adaptation sets a player may switch between (clause 5.3.3.5).
     */
    private static final String SWITCHING = "urn:mpeg:dash:adaptation-set-switching:2016";

    /**
     * The essential property schemes the demuxer understands: the colour description of ISO/IEC 23001-8, which
     * describes the samples and changes nothing in how the segments are read.
     */
    private static final Set<String> UNDERSTOOD_PROPERTIES = Set.of("urn:mpeg:mpegB:cicp:ColourPrimaries",
            "urn:mpeg:mpegB:cicp:TransferCharacteristics", "urn:mpeg:mpegB:cicp:MatrixCoefficients");

    /**
     * An identifier of a segment template, with its optional width format tag.
     */
    private static final Pattern IDENTIFIER = Pattern.compile("\\$(RepresentationID|Number|Bandwidth|Time|SubNumber)"
            + "(?:%0(\\d+)d)?\\$|\\$\\$");

    /**
     * An {@code xs:duration} of days, hours, minutes and seconds.
     */
    private static final Pattern DURATION = Pattern.compile(
            "P(?:(\\d+)Y)?(?:(\\d+)M)?(?:(\\d+)D)?(?:T(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+(?:\\.\\d*)?)S)?)?");

    /**
     * The scheme of SCTE-35 splice information in an MPD event, as XML or a base64 binary (ANSI/SCTE 214-1).
     */
    private static final String SCTE35_XML_BINARY = "urn:scte:scte35:2014:xml+bin";

    /**
     * The scheme of binary SCTE-35 splice information, as event message boxes carry it (ANSI/SCTE 214-3).
     */
    private static final String SCTE35_BINARY = "urn:scte:scte35:2013:bin";

    private DashManifest() {
        throw new AssertionError();
    }

    /**
     * What a manifest is read with.
     *
     * @param uri the location of the manifest, against which its base URLs and links resolve; empty when unknown
     * @param resolver opens the remote elements
     * @param limits bounds the remote elements read
     * @param now the time at which the segments of a dynamic manifest are listed, or {@code null} for its
     * {@code publishTime}
     * @param remote the remote elements read so far, by resolved link, which a later reading of the same manifest
     * text reuses
     */
    record Context(String uri, DataReferenceResolver resolver, MediaLimits limits, Instant now,
                   Map<String, List<XmlReader.Element>> remote) {
        /**
         * {@return this context at another time, sharing its remote elements}
         *
         * @param time the time at which the segments of a dynamic manifest are listed
         */
        Context at(Instant time) {
            return new Context(uri, resolver, limits, time, remote);
        }
    }

    /**
     * One media segment.
     *
     * @param part where it is
     * @param time its {@code $Time$}, the media time it starts at in the addressing's timescale, or its index when
     * the addressing gives no time
     * @param sub its {@code $SubNumber$} in its segment sequence, from 1, or 0 outside a segment sequence
     * @param startMicros its start on the presentation timeline, in microseconds, or -1 when unknown
     * @param endMicros its end on the presentation timeline, in microseconds, or -1 when unknown
     */
    record Segment(SegmentSource.Part part, long time, int sub, long startMicros, long endMicros) {
        /**
         * {@return whether this segment comes after another of the same representation}
         *
         * @param other the other segment
         */
        boolean after(Segment other) {
            return time != other.time ? time > other.time : sub > other.sub;
        }
    }

    /**
     * One representation to read.
     *
     * @param description what the manifest declares of it
     * @param period the index of its period in the manifest
     * @param group the selection group of its adaptation set, unique in the manifest: the adaptation sets an
     * adaptation set switching property links share one
     * @param mimeType the MIME type of its segments, lower case, empty when undeclared
     * @param initialization its initialization segment, or {@code null}
     * @param segments its media segments available, in order
     * @param offsetMicros the presentation time of media time zero: the period start less the presentation time
     * offset
     * @param language the language of the adaptation set or representation, or {@code null}
     * @param label the label, or {@code null}
     * @param dispositions the dispositions its roles and accessibility descriptors give
     * @param protections the content protection descriptors of its adaptation set, then its own
     * @param main whether its adaptation set has the {@code main} role
     * @param segmentMicros its nominal segment duration in microseconds, or -1 when unknown
     */
    record Representation(DashRepresentation description, int period, int group, String mimeType,
                          SegmentSource.Part initialization, List<Segment> segments, long offsetMicros,
                          String language, String label, Set<TrackDisposition> dispositions,
                          List<ContentProtection> protections, boolean main, long segmentMicros) {
        /**
         * {@return the representation identifier}
         */
        String id() {
            return description.id();
        }

        /**
         * {@return its initialization segment followed by its media segments}
         */
        List<SegmentSource.Part> parts() {
            return parts(segments);
        }

        /**
         * {@return its initialization segment followed by some of its media segments}
         *
         * @param media the media segments
         */
        List<SegmentSource.Part> parts(List<Segment> media) {
            var parts = new ArrayList<SegmentSource.Part>(media.size() + 1);
            if (initialization != null) {
                parts.add(initialization);
            }
            for (var segment : media) {
                parts.add(segment.part());
            }
            return parts;
        }
    }

    /**
     * One period.
     *
     * @param key its {@code id}, or {@code #} and its index when it has none
     * @param startMicros its start on the presentation timeline
     * @param endMicros its end, or -1 when unknown
     * @param representations its representations, in document order, those of adaptation sets with an essential
     * property the demuxer does not understand left out
     */
    record Period(String key, long startMicros, long endMicros, List<Representation> representations) {
    }

    /**
     * A {@code UTCTiming} element of a manifest (ISO/IEC 23009-1 clause 5.8.4.11).
     *
     * @param scheme its {@code schemeIdUri}
     * @param value its {@code value}
     */
    record UtcTiming(String scheme, String value) {
    }

    /**
     * A manifest.
     *
     * @param periods the periods, in document order
     * @param durationMicros the presentation duration, or -1 when undeclared
     * @param events the events of the periods' event streams, in document order, timed on the presentation timeline
     * @param dynamic whether the manifest is dynamic
     * @param location the location of its next version, resolved, or {@code null}
     * @param minimumUpdateMicros its {@code minimumUpdatePeriod}, or -1 when it does not change
     * @param suggestedDelayMicros its {@code suggestedPresentationDelay}, or -1
     * @param maxSegmentMicros its {@code maxSegmentDuration}, or -1
     * @param availabilityStart its {@code availabilityStartTime}, or {@code null}
     * @param reachedMicros the time on the presentation timeline at which the segments of a dynamic manifest are
     * listed, or -1 when it has no availability start or is static
     * @param timings its {@code UTCTiming} elements, in document order
     */
    record Manifest(List<Period> periods, long durationMicros, List<EventMessage> events, boolean dynamic,
                    String location, long minimumUpdateMicros, long suggestedDelayMicros, long maxSegmentMicros,
                    Instant availabilityStart, long reachedMicros, List<UtcTiming> timings) {
        /**
         * {@return the representations of every period, in document order}
         */
        List<Representation> representations() {
            var all = new ArrayList<Representation>();
            for (var period : periods) {
                all.addAll(period.representations());
            }
            return all;
        }

        /**
         * {@return whether no segment is added to the manifest any more: it is static, or its last period ends}
         */
        boolean ended() {
            return !dynamic || !periods.isEmpty() && periods.getLast().endMicros() >= 0;
        }
    }

    /**
     * The time window in which the segments of a dynamic manifest are available.
     *
     * @param nowMicros the time on the presentation timeline at which they are listed
     * @param depthMicros the time-shift buffer depth, or -1 for an unbounded buffer
     */
    private record Window(long nowMicros, long depthMicros) {
        /**
         * {@return whether a segment is available}
         *
         * @param endMicros the end of the segment on the presentation timeline
         * @param offsetMicros its availability time offset, possibly infinite
         */
        boolean holds(long endMicros, double offsetMicros) {
            return endMicros - offsetMicros <= nowMicros && (depthMicros < 0 || endMicros >= nowMicros - depthMicros);
        }
    }

    /**
     * What one representation is read in.
     *
     * @param period its period element
     * @param set its adaptation set element
     * @param element the representation element
     * @param bases its base URLs, the first preferred
     * @param baseOffset the availability time offset of its base URLs, in seconds
     * @param periodStart the period start, in microseconds
     * @param periodLength the period duration, or -1 when unknown
     * @param window the window of a dynamic manifest, or {@code null}
     * @param limits bounds the segments listed
     */
    private record Scope(XmlReader.Element period, XmlReader.Element set, XmlReader.Element element,
                         List<String> bases, double baseOffset, long periodStart, long periodLength, Window window,
                         MediaLimits limits) {
        /**
         * {@return the representation, its adaptation set and its period, lowest first}
         */
        List<XmlReader.Element> levels() {
            return List.of(element, set, period);
        }
    }

    /**
     * Parses a manifest read from a source, without a location or a resolver of remote elements, whose segments of a
     * dynamic manifest are those of its {@code publishTime}.
     *
     * @param text the manifest text
     * @return the manifest
     * @throws MediaException.Malformed if the manifest is not an MPD or its addressing is malformed
     * @throws MediaException.Unsupported.Feature if a live manifest addresses segments by duration without a publish
     * time
     * @throws MediaException.LimitExceeded if a representation lists too many segments
     * @throws InterruptedException if the thread is interrupted
     */
    static Manifest parse(String text) throws MediaException.Malformed, MediaException.Unsupported.Feature,
            MediaException.LimitExceeded, InterruptedException {
        return parse(text, new Context("", reference -> Optional.empty(), MediaLimits.DEFAULT, null, new HashMap<>()));
    }

    /**
     * Parses a manifest.
     *
     * @param text the manifest text
     * @param context the location, the resolver of remote elements and the time of the listing
     * @return the manifest
     * @throws MediaException.Malformed if the manifest is not an MPD or its addressing is malformed
     * @throws MediaException.Unsupported.Feature if a live manifest addresses segments by duration without a time to
     * list them at
     * @throws MediaException.LimitExceeded if a representation lists too many segments, the manifest too many remote
     * elements, or a document nests too deeply or holds too many elements
     * @throws InterruptedException if the thread is interrupted
     */
    static Manifest parse(String text, Context context) throws MediaException.Malformed,
            MediaException.Unsupported.Feature,
            MediaException.LimitExceeded, InterruptedException {
        try {
            var root = XmlReader.parse(text, context.limits());
            var resolved = link(root, context, 0, new int[1]);
            if (resolved.size() != 1) {
                throw new MediaException.Malformed("a DASH manifest whose root element is remote");
            }
            return parse(resolved.getFirst(), context);
        } catch (ArithmeticException | NumberFormatException exception) {
            throw new MediaException.Malformed("a DASH manifest value is out of range", exception);
        }
    }

    /**
     * Resolves the remote elements in an element (ISO/IEC 23009-1 clause 5.5): an element with an
     * {@code xlink:href} is replaced by the elements of the same name its link names, whatever its
     * {@code xlink:actuate}, since every element is read; a link to {@code urn:mpeg:dash:resolve-to-zero:2013}
     * removes it, and so does a link that cannot be resolved or read, or that is nested more than
     * {@value #MAX_LINK_DEPTH} deep, as an invalid reference is removed. A link resolves against the location of the
     * manifest.
     *
     * @param element the element that may carry an {@code xlink:href}
     * @param context the location and the resolver
     * @param depth how many links led to the element
     * @param count the number of links resolved so far, updated
     * @return the elements that take its place
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.LimitExceeded if the manifest resolves too many links
     * @throws InterruptedException if the thread is interrupted
     */
    private static List<XmlReader.Element> link(XmlReader.Element element, DashManifest.Context context, int depth,
                                                int[] count) throws MediaException.Malformed,
            MediaException.LimitExceeded, InterruptedException {
        var href = element.attribute(XLINK, "href");
        if (href != null) {
            href = href.strip();
            if (href.equals(RESOLVE_TO_ZERO) || depth >= MAX_LINK_DEPTH) {
                return List.of();
            }
            LimitChecks.checkEntries(context.limits(), ++count[0], "remote elements of a DASH manifest");
            var uri = Uris.resolve(context.uri(), href);
            var key = uri + "#" + element.name();
            var remote = context.remote().get(key);
            if (remote == null) {
                remote = remote(uri, element.name(), context);
                context.remote().put(key, remote);
            }
            var out = new ArrayList<XmlReader.Element>();
            for (var found : remote) {
                out.addAll(link(found, context, depth + 1, count));
            }
            return out;
        }
        var children = new ArrayList<>(element.children().size());
        var changed = false;
        for (var child : element.children()) {
            if (child instanceof XmlReader.Element nested) {
                var replaced = link(nested, context, depth, count);
                changed |= replaced.size() != 1 || replaced.getFirst() != nested;
                children.addAll(replaced);
            } else {
                children.add(child);
            }
        }
        if (!changed) {
            return List.of(element);
        }
        return List.of(new XmlReader.Element(element.namespace(), element.name(), element.prefix(),
                element.attributes(), children, element.declared()));
    }

    /**
     * Reads the elements a link names: the top-level elements of the remote entity of a name, in order.
     *
     * @param uri the resolved link
     * @param name the local name of the linking element
     * @param context the resolver and the limits
     * @return the elements, empty when the link cannot be resolved or its entity is not well formed
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.LimitExceeded if the entity exceeds the limits
     * @throws InterruptedException if the thread is interrupted
     */
    private static List<XmlReader.Element> remote(String uri, String name, DashManifest.Context context)
            throws MediaException.Malformed, MediaException.LimitExceeded, InterruptedException {
        String text;
        try (var source = context.resolver().resolve(new DataReference(DataReference.Kind.URL, uri, ""))
                .orElse(null)) {
            if (source == null) {
                return List.of();
            }
            text = TextFiles.normalizeLineBreaks(TextFiles.decode(SourceBytes.readAll(source, context.limits(),
                    true), StandardCharsets.UTF_8));
        } catch (IOException unreadable) {
            return List.of();
        }
        if (text.startsWith("﻿")) {
            text = text.substring(1);
        }
        if (text.startsWith("<?xml")) {
            var end = text.indexOf("?>");
            text = end < 0 ? "" : text.substring(end + 2);
        }
        XmlReader.Element wrapper;
        try {
            // the remote entity is zero or more elements, not a document: they are read inside one element that
            // binds the namespaces a manifest's elements use
            wrapper = XmlReader.parse("<remote xmlns=\"" + NAMESPACE + "\" xmlns:xlink=\"" + XLINK + "\">" + text
                    + "</remote>", context.limits());
        } catch (MediaException.Malformed malformed) {
            return List.of();
        }
        return children(wrapper, name);
    }

    /**
     * Parses the root element of a manifest.
     *
     * @param mpd the root element, its remote elements resolved
     * @param context the location and the time of the listing
     * @return the manifest
     */
    private static Manifest parse(XmlReader.Element mpd, Context context) throws MediaException.Malformed,
            MediaException.Unsupported.Feature, MediaException.LimitExceeded {
        if (!mpd.name().equals("MPD") || !mpd.namespace().equals(NAMESPACE) && !mpd.namespace().isEmpty()) {
            throw new MediaException.Malformed("not a DASH manifest: the root element is " + mpd.name());
        }
        var dynamic = "dynamic".equals(mpd.attribute("", "type"));
        var presentation = duration(mpd.attribute("", "mediaPresentationDuration"));
        var availability = time(mpd.attribute("", "availabilityStartTime"));
        var publish = time(mpd.attribute("", "publishTime"));
        var depth = duration(mpd.attribute("", "timeShiftBufferDepth"));
        var now = context.now() != null ? context.now() : publish;
        var window = dynamic && availability != null && now != null
                ? new Window(micros(java.time.Duration.between(availability, now)), depth) : null;
        var bases = baseUrls(List.of(context.uri()), mpd);
        var baseOffset = baseOffset(mpd);
        var periodElements = children(mpd, "Period");
        var periods = new ArrayList<Period>();
        var events = new ArrayList<EventMessage>();
        var start = 0L;
        var groups = 0;
        for (var index = 0; index < periodElements.size(); index++) {
            var period = periodElements.get(index);
            var declared = duration(period.attribute("", "start"));
            if (declared >= 0) {
                start = declared;
            }
            var length = duration(period.attribute("", "duration"));
            if (length < 0 && index + 1 < periodElements.size()) {
                var next = duration(periodElements.get(index + 1).attribute("", "start"));
                length = next >= 0 ? next - start : -1;
            }
            if (length < 0 && presentation >= 0) {
                length = presentation - start;
            }
            for (var stream : children(period, "EventStream")) {
                events(stream, start, events);
            }
            var periodBases = baseUrls(bases, period);
            var periodOffset = baseOffset + baseOffset(period);
            var sets = new ArrayList<XmlReader.Element>();
            for (var set : children(period, "AdaptationSet")) {
                if (understood(set)) {
                    sets.add(set);
                }
            }
            var setGroups = groups(sets, groups);
            groups += sets.size();
            var representations = new ArrayList<Representation>();
            for (var position = 0; position < sets.size(); position++) {
                var set = sets.get(position);
                var setBases = baseUrls(periodBases, set);
                var setOffset = periodOffset + baseOffset(set);
                for (var element : children(set, "Representation")) {
                    if (!understood(element)) {
                        continue;
                    }
                    var scope = new Scope(period, set, element, baseUrls(setBases, element),
                            setOffset + baseOffset(element), start, length, window, context.limits());
                    representations.add(representation(scope, periods.size(), setGroups[position], dynamic,
                            context.now() != null));
                }
            }
            var key = period.attribute("", "id") != null ? period.attribute("", "id") : "#" + index;
            periods.add(new Period(key, start, length >= 0 ? start + length : -1, List.copyOf(representations)));
            if (length >= 0) {
                start += length;
            }
        }
        var locations = children(mpd, "Location");
        var location = locations.isEmpty() ? null : Uris.resolve(context.uri(), locations.getFirst().text().strip());
        var timings = new ArrayList<UtcTiming>();
        for (var timing : children(mpd, "UTCTiming")) {
            var scheme = timing.attribute("", "schemeIdUri");
            var value = timing.attribute("", "value");
            if (scheme != null && value != null) {
                timings.add(new UtcTiming(scheme.strip(), value.strip()));
            }
        }
        return new Manifest(List.copyOf(periods), presentation, List.copyOf(events), dynamic, location,
                dynamic ? duration(mpd.attribute("", "minimumUpdatePeriod")) : -1,
                duration(mpd.attribute("", "suggestedPresentationDelay")),
                duration(mpd.attribute("", "maxSegmentDuration")), availability,
                window == null ? -1 : window.nowMicros(), List.copyOf(timings));
    }

    /**
     * {@return a duration in microseconds}
     *
     * @param duration the duration to convert
     * @throws ArithmeticException if it does not fit
     */
    private static long micros(java.time.Duration duration) {
        return Math.addExact(Math.multiplyExact(duration.getSeconds(), 1_000_000L), duration.getNano() / 1000);
    }

    /**
     * {@return whether the demuxer reads an adaptation set or a representation: whether every essential property
     * it has is one the demuxer understands (ISO/IEC 23009-1 clause 5.8.4.8), trick play not being read}
     *
     * @param element the adaptation set or representation
     */
    private static boolean understood(XmlReader.Element element) {
        for (var property : children(element, "EssentialProperty")) {
            if (!UNDERSTOOD_PROPERTIES.contains(String.valueOf(property.attribute("", "schemeIdUri")))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Numbers the selection groups of a period's adaptation sets: each its own, but those an adaptation set
     * switching property links (ISO/IEC 23009-1 clause 5.3.3.5), which share the group of the first of them.
     *
     * @param sets the adaptation sets read, in order
     * @param first the number of the first group
     * @return the group of each adaptation set
     */
    private static int[] groups(List<XmlReader.Element> sets, int first) {
        var parents = new int[sets.size()];
        var byId = new HashMap<String, Integer>();
        for (var index = 0; index < sets.size(); index++) {
            parents[index] = index;
            var id = sets.get(index).attribute("", "id");
            if (id != null) {
                byId.putIfAbsent(id.strip(), index);
            }
        }
        for (var index = 0; index < sets.size(); index++) {
            for (var property : children(sets.get(index), "SupplementalProperty")) {
                if (!SWITCHING.equals(property.attribute("", "schemeIdUri"))
                        || property.attribute("", "value") == null) {
                    continue;
                }
                for (var id : property.attribute("", "value").split(",")) {
                    var other = byId.get(id.strip());
                    if (other != null) {
                        var left = root(parents, index);
                        var right = root(parents, other);
                        parents[Math.max(left, right)] = Math.min(left, right);
                    }
                }
            }
        }
        var groups = new int[sets.size()];
        for (var index = 0; index < sets.size(); index++) {
            groups[index] = first + root(parents, index);
        }
        return groups;
    }

    /**
     * {@return the first adaptation set of the group of one}
     *
     * @param parents the parent of each adaptation set in its group
     * @param index the adaptation set
     */
    private static int root(int[] parents, int index) {
        while (parents[index] != index) {
            index = parents[index];
        }
        return index;
    }

    /**
     * Returns the base URLs of an element (ISO/IEC 23009-1 clause 5.6): each of its {@code BaseURL} elements, in
     * document order, resolved against each base URL of its parent, the alternatives of a segment's location; its
     * parent's when it has none.
     *
     * @param parents the parent's base URLs, the first preferred
     * @param element the element whose base URLs are returned
     * @return the base URLs, the first preferred, at most {@value #MAX_BASE_URLS}
     */
    private static List<String> baseUrls(List<String> parents, XmlReader.Element element) {
        var urls = children(element, "BaseURL");
        if (urls.isEmpty()) {
            return parents;
        }
        var resolved = new LinkedHashSet<String>();
        for (var url : urls) {
            for (var parent : parents) {
                if (resolved.size() < MAX_BASE_URLS) {
                    resolved.add(Uris.resolve(parent, url.text().strip()));
                }
            }
        }
        return List.copyOf(resolved);
    }

    /**
     * {@return the {@code availabilityTimeOffset} of an element's first {@code BaseURL}, in seconds, possibly
     * infinite; 0 when it has none}
     *
     * @param element the element whose {@code BaseURL} children are read
     */
    private static double baseOffset(XmlReader.Element element) throws MediaException.Malformed {
        var urls = children(element, "BaseURL");
        return urls.isEmpty() ? 0 : availabilityOffset(urls.getFirst().attribute("", "availabilityTimeOffset"));
    }

    /**
     * Parses an {@code availabilityTimeOffset}.
     *
     * @param text the value, or {@code null}
     * @return the offset in seconds, possibly infinite; 0 when absent
     * @throws MediaException.Malformed if it is not a non-negative number or {@code INF}
     */
    private static double availabilityOffset(String text) throws MediaException.Malformed {
        if (text == null) {
            return 0;
        }
        if (text.strip().equals("INF")) {
            return Double.POSITIVE_INFINITY;
        }
        try {
            var value = Double.parseDouble(text.strip());
            if (!(value >= 0) || Double.isNaN(value)) {
                throw new NumberFormatException(text);
            }
            return value;
        } catch (NumberFormatException exception) {
            throw new MediaException.Malformed("a DASH availabilityTimeOffset " + text);
        }
    }

    /**
     * Reads the events of an {@code EventStream} (ISO/IEC 23009-1 clause 5.10.2): each {@code Event}'s presentation
     * time, less the stream's {@code presentationTimeOffset}, counts from the period start. The message is the
     * deprecated {@code messageData} attribute, or else the event's text, in UTF-8, or decoded from base64 when the
     * event's {@code contentEncoding}, which earlier editions of ISO/IEC 23009-1 define, is {@code base64}; the
     * SCTE-35 splice information of a {@code urn:scte:scte35:2014:xml+bin} event's {@code Signal}/{@code Binary}
     * element is decoded from base64 and reported under the scheme of event message boxes,
     * {@code urn:scte:scte35:2013:bin}, as it would arrive in band. An event whose numbers are out of range, or whose
     * binary is not base64, is skipped, as players skip it.
     *
     * @param stream the event stream
     * @param periodStart the start of its period, in microseconds
     * @param events receives the events
     */
    private static void events(XmlReader.Element stream, long periodStart, List<EventMessage> events) {
        var scheme = stream.attribute("", "schemeIdUri");
        if (scheme == null || scheme.isEmpty()) {
            return;
        }
        var value = stream.attribute("", "value") == null ? "" : stream.attribute("", "value");
        long timescale;
        long offset;
        try {
            timescale = number(stream.attribute("", "timescale"), 1);
            offset = number(stream.attribute("", "presentationTimeOffset"), 0);
        } catch (MediaException.Malformed ignored) {
            return;
        }
        if (timescale <= 0) {
            return;
        }
        var start = Rational.MICROSECONDS.rescale(periodStart, Rational.timeBaseOf(timescale));
        for (var event : children(stream, "Event")) {
            try {
                var time = Math.max(0, Math.addExact(start, number(event.attribute("", "presentationTime"), 0)
                        - offset));
                var duration = event.attribute("", "duration") == null ? EventMessage.UNKNOWN_DURATION
                        : number(event.attribute("", "duration"), 0);
                var id = number(event.attribute("", "id"), 0);
                var eventScheme = scheme;
                byte[] message;
                var binary = scheme.equals(SCTE35_XML_BINARY) ? descendant(event, "Binary") : null;
                var data = event.attribute("", "messageData") != null ? event.attribute("", "messageData")
                        : event.text();
                if (binary != null) {
                    message = Base64.getMimeDecoder().decode(binary.text().strip());
                    eventScheme = SCTE35_BINARY;
                } else if ("base64".equals(event.attribute("", "contentEncoding"))) {
                    message = Base64.getMimeDecoder().decode(data.strip());
                } else {
                    message = data.getBytes(StandardCharsets.UTF_8);
                }
                events.add(EventMessage.of(eventScheme, value, timescale, time, duration, id, message));
            } catch (IllegalArgumentException | ArithmeticException | MediaException.Malformed ignored) {
                // an event no scheme can use leaves the presentation readable
            }
        }
    }

    /**
     * {@return the first element of a local name below an element, depth first, or {@code null}}
     *
     * @param parent the element searched
     * @param name the local name
     */
    private static XmlReader.Element descendant(XmlReader.Element parent, String name) {
        for (var child : parent.elements()) {
            if (child.name().equals(name)) {
                return child;
            }
            var found = descendant(child, name);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /**
     * Reads a {@code ContentProtection} descriptor: its scheme and value, the {@code default_KID} attribute and
     * the {@code pssh} element of the Common Encryption namespace (matched by local name, as players do for
     * manifests that bind the prefix loosely). A key identifier that is not a UUID and a {@code pssh} element that
     * does not hold a whole {@code pssh} box in base64 are left out.
     *
     * @param descriptor the element
     * @return the descriptor
     * @throws MediaException.Malformed if the element has no {@code schemeIdUri}
     */
    private static ContentProtection protection(XmlReader.Element descriptor) throws MediaException.Malformed {
        var scheme = descriptor.attribute("", "schemeIdUri");
        if (scheme == null) {
            throw new MediaException.Malformed("a DASH ContentProtection without a schemeIdUri");
        }
        byte[] keyId = null;
        for (var attribute : descriptor.attributes()) {
            if (attribute.name().equals("default_KID")) {
                try {
                    var uuid = UUID.fromString(attribute.value().strip());
                    keyId = ByteBuffer.allocate(16).putLong(uuid.getMostSignificantBits())
                            .putLong(uuid.getLeastSignificantBits()).array();
                } catch (IllegalArgumentException malformed) {
                    keyId = null;
                }
            }
        }
        ProtectionSystem system = null;
        for (var child : descriptor.elements()) {
            if (child.name().equals("pssh") && system == null) {
                try {
                    system = ProtectionSystem.parse(Base64.getMimeDecoder().decode(child.text().strip()));
                } catch (IllegalArgumentException malformed) {
                    system = null;
                }
            }
        }
        return ContentProtection.of(scheme, descriptor.attribute("", "value"), keyId, system);
    }

    /**
     * Describes one representation.
     *
     * @param scope the representation and what it is read in
     * @param period the index of its period
     * @param group its selection group
     * @param dynamic whether the manifest is dynamic
     * @param followed whether the segments are listed at the wall clock, for a followed manifest
     * @return the representation
     */
    private static Representation representation(Scope scope, int period, int group, boolean dynamic,
                                                 boolean followed) throws MediaException.Malformed,
            MediaException.Unsupported.Feature, MediaException.LimitExceeded {
        var element = scope.element();
        var set = scope.set();
        var id = element.attribute("", "id");
        if (id == null) {
            throw new MediaException.Malformed("a DASH Representation without an id");
        }
        var mime = attribute(element, set, "mimeType");
        var levels = scope.levels();
        var template = first(levels, "SegmentTemplate");
        var list = first(levels, "SegmentList");
        var segmentBase = first(levels, "SegmentBase");
        var addressing = template != null ? "SegmentTemplate" : list != null ? "SegmentList"
                : segmentBase != null ? "SegmentBase" : null;
        var timescale = addressing == null ? 1 : timescale(inherited(levels, addressing, "timescale"));
        var pto = addressing == null ? 0 : number(inherited(levels, addressing, "presentationTimeOffset"), 0);
        var offset = addressing == null ? 0 : availabilityOffset(inherited(levels, addressing,
                "availabilityTimeOffset"));
        var timing = new Timing(scope, timescale, pto, (offset + scope.baseOffset()) * 1_000_000,
                dynamic && !followed);
        SegmentSource.Part initialization = null;
        var segments = new ArrayList<Segment>();
        var nominal = -1L;
        if (template != null) {
            var source = inherited(levels, "SegmentTemplate", "initialization");
            if (source != null) {
                initialization = part(scope.bases(), substitute(source, element, 0, 0, 0), null);
            } else {
                var child = firstChild(levels, "SegmentTemplate", "Initialization");
                if (child != null) {
                    initialization = part(scope.bases(), child.attribute("", "sourceURL"),
                            child.attribute("", "range"));
                }
            }
            nominal = template(levels, element, scope, timing, segments);
        } else if (list != null) {
            var child = firstChild(levels, "SegmentList", "Initialization");
            if (child != null) {
                initialization = part(scope.bases(), child.attribute("", "sourceURL"), child.attribute("", "range"));
            }
            nominal = list(levels, list, scope, timing, segments);
        } else {
            var child = firstChild(levels, "SegmentBase", "Initialization");
            if (child != null && child.attribute("", "sourceURL") != null) {
                initialization = part(scope.bases(), child.attribute("", "sourceURL"), child.attribute("", "range"));
            }
            var end = scope.periodLength() >= 0 ? scope.periodStart() + scope.periodLength() : -1;
            segments.add(new Segment(part(scope.bases(), null, null), 0, 0, scope.periodStart(), end));
        }
        var language = element.attribute("", "lang") != null ? element.attribute("", "lang")
                : set.attribute("", "lang");
        var labels = children(element, "Label").isEmpty() ? children(set, "Label") : children(element, "Label");
        var dispositions = new HashSet<TrackDisposition>();
        var main = false;
        for (var role : children(set, "Role")) {
            if ("urn:mpeg:dash:role:2011".equals(role.attribute("", "schemeIdUri"))) {
                switch (String.valueOf(role.attribute("", "value"))) {
                    case "main" -> {
                        dispositions.add(TrackDisposition.DEFAULT);
                        main = true;
                    }
                    case "forced-subtitle" -> dispositions.add(TrackDisposition.FORCED);
                    case "caption" -> dispositions.add(TrackDisposition.HEARING_IMPAIRED);
                    case "description" -> dispositions.add(TrackDisposition.VISUAL_IMPAIRED);
                    case "commentary" -> dispositions.add(TrackDisposition.COMMENTARY);
                    case "dub" -> dispositions.add(TrackDisposition.DUB);
                    default -> {
                    }
                }
            }
        }
        for (var accessibility : children(set, "Accessibility")) {
            if ("urn:tva:metadata:cs:AudioPurposeCS:2007".equals(accessibility.attribute("", "schemeIdUri"))
                    && "1".equals(accessibility.attribute("", "value"))) {
                dispositions.add(TrackDisposition.VISUAL_IMPAIRED);
            }
        }
        var protections = new ArrayList<ContentProtection>();
        var schemes = new ArrayList<String>();
        for (var level : List.of(set, element)) {
            for (var descriptor : children(level, "ContentProtection")) {
                protections.add(protection(descriptor));
            }
            for (var stream : children(level, "InbandEventStream")) {
                if (stream.attribute("", "schemeIdUri") != null) {
                    schemes.add(stream.attribute("", "schemeIdUri").strip());
                }
            }
        }
        var lowerMime = mime == null ? "" : mime.toLowerCase(Locale.ROOT);
        var codecs = new ArrayList<String>();
        var codecText = attribute(element, set, "codecs");
        if (codecText != null) {
            for (var codec : codecText.split(",")) {
                if (!codec.isBlank()) {
                    codecs.add(codec.strip());
                }
            }
        }
        var periodId = Optional.ofNullable(scope.period().attribute("", "id"));
        var description = new DashRepresentation(periodId, Optional.ofNullable(set.attribute("", "id")), id,
                contentType(set, lowerMime, codecs), lowerMime, codecs, lenient(element.attribute("", "bandwidth")),
                size(attribute(element, set, "width")), size(attribute(element, set, "height")),
                frameRate(attribute(element, set, "frameRate")), Optional.ofNullable(language), schemes);
        var segmentMicros = nominal < 0 ? -1 : Rational.timeBaseOf(timescale).rescale(nominal, Rational.MICROSECONDS);
        return new Representation(description, period, group, lowerMime, initialization, List.copyOf(segments),
                timing.micros(0), language, labels.isEmpty() ? null : labels.getFirst().text().strip(), dispositions,
                List.copyOf(protections), main, segmentMicros);
    }

    /**
     * Places the media times of one representation's addressing on the presentation timeline.
     *
     * @param scope the representation and what it is read in
     * @param timescale the timescale of the addressing
     * @param pto its presentation time offset
     * @param offsetMicros its availability time offset, in microseconds, possibly infinite
     * @param asListed whether a dynamic manifest listed at its publish time is read as far as its segment timelines
     * and segment lists list, whatever the time
     */
    private record Timing(Scope scope, long timescale, long pto, double offsetMicros, boolean asListed) {
        /**
         * {@return the presentation time of a media time, in microseconds}
         *
         * @param time the media time, in the timescale
         */
        long micros(long time) {
            return Math.addExact(scope.periodStart(), Rational.timeBaseOf(timescale).rescale(Math.subtractExact(time,
                    pto), Rational.MICROSECONDS));
        }

        /**
         * {@return a duration in microseconds as media ticks, rounded down}
         *
         * @param micros the duration
         */
        long ticks(long micros) {
            return Math.floorDiv(Rational.MICROSECONDS.rescale(micros, Rational.timeBaseOf(timescale * 2)), 2);
        }

        /**
         * {@return a duration in microseconds as media ticks, rounded up}
         *
         * @param micros the duration
         */
        long ticksUp(long micros) {
            return -ticks(-micros);
        }

        /**
         * {@return the media time the period ends at, or {@link Long#MAX_VALUE} when its length is unknown}
         */
        long end() {
            return scope.periodLength() >= 0 ? Math.addExact(pto, ticks(scope.periodLength())) : Long.MAX_VALUE;
        }

        /**
         * {@return whether a listed segment is available, which every segment of a static manifest is}
         *
         * @param endMicros the end of the segment on the presentation timeline
         */
        boolean available(long endMicros) {
            return asListed || scope.window() == null || scope.window().holds(endMicros, offsetMicros);
        }
    }

    /**
     * Lists the segments of a {@code SegmentTemplate}: those of its {@code SegmentTimeline}, each segment sequence
     * ({@code S@k}) as its segments numbered by {@code $SubNumber$} from 1 (ISO/IEC 23009-1:2022 clause 5.3.9.6), or
     * those of its segment duration over the period, or the segments a dynamic manifest has made available so far;
     * a segment that starts at or after the end of the period is not of the period.
     *
     * @param levels the representation, its adaptation set and its period
     * @param element the representation
     * @param scope what it is read in
     * @param timing its timeline
     * @param segments receives the segments
     * @return the nominal segment duration in the timescale, or -1
     */
    private static long template(List<XmlReader.Element> levels, XmlReader.Element element, Scope scope,
                                 Timing timing, List<Segment> segments)
            throws MediaException.Malformed, MediaException.Unsupported.Feature, MediaException.LimitExceeded {
        var media = inherited(levels, "SegmentTemplate", "media");
        var number = number(inherited(levels, "SegmentTemplate", "startNumber"), 1);
        var endNumber = number(inherited(levels, "SegmentTemplate", "endNumber"), Long.MAX_VALUE);
        if (media == null) {
            throw new MediaException.Malformed("a DASH SegmentTemplate without media");
        }
        var timeline = firstChild(levels, "SegmentTemplate", "SegmentTimeline");
        var end = timing.end();
        if (timeline != null) {
            var nominal = -1L;
            for (var entry : timeline(timeline, end, scope.limits())) {
                nominal = Math.max(nominal, entry.duration());
                for (var count = 0L; count <= entry.repeat() && number <= endNumber; count++, number++) {
                    var time = entry.time() + count * entry.duration();
                    if (time >= end) {
                        return nominal;
                    }
                    var segmentEnd = timing.micros(time + entry.duration());
                    if (!timing.available(segmentEnd)) {
                        continue;
                    }
                    var start = timing.micros(time);
                    if (entry.sequence() == 0) {
                        add(segments, new Segment(part(scope.bases(), substitute(media, element, number, time, 0),
                                null), time, 0, start, segmentEnd), scope.limits());
                    }
                    for (var sub = 1; sub <= entry.sequence(); sub++) {
                        // the segments of a sequence share its time; their own times are known from their media
                        var span = segmentEnd - start;
                        add(segments, new Segment(part(scope.bases(), substitute(media, element, number, time, sub),
                                null), time, sub, start + span * (sub - 1) / entry.sequence(),
                                start + span * sub / entry.sequence()), scope.limits());
                    }
                }
            }
            return nominal;
        }
        var duration = number(inherited(levels, "SegmentTemplate", "duration"), -1);
        if (duration <= 0) {
            throw new MediaException.Malformed("a DASH SegmentTemplate without a timeline or a segment duration");
        }
        var count = scope.periodLength() >= 0
                ? (timing.ticks(scope.periodLength()) + duration - 1) / duration : Long.MAX_VALUE;
        var firstIndex = 0L;
        var window = scope.window();
        if (window != null) {
            // the segments whose end is available: those that end at most the time reached, less the offset
            var reached = window.nowMicros() - scope.periodStart();
            if (Double.isInfinite(timing.offsetMicros())) {
                if (count == Long.MAX_VALUE) {
                    count = Math.max(0, timing.ticks(reached) / duration);
                }
            } else {
                var available = timing.ticks(Math.addExact(reached, (long) timing.offsetMicros()));
                count = Math.min(count, Math.max(0, Math.floorDiv(available, duration)));
            }
            if (window.depthMicros() >= 0) {
                // the first segment still available is the one that ends at or after the buffer's start
                var buffer = timing.ticksUp(reached - window.depthMicros());
                firstIndex = Math.min(count, Math.max(0, Math.ceilDiv(buffer, duration) - 1));
            }
        } else if (count == Long.MAX_VALUE) {
            throw new MediaException.Unsupported.Feature("dash", "a live manifest that addresses segments by duration "
                    + "without an availability start time and a publish time");
        }
        LimitChecks.checkEntries(scope.limits(), count - firstIndex, "segments of a DASH representation");
        number = Math.addExact(number, firstIndex);
        for (var index = firstIndex; index < count && number <= endNumber; index++, number++) {
            var time = timing.pto() + index * duration;
            add(segments, new Segment(part(scope.bases(), substitute(media, element, number, time, 0), null), time, 0,
                    timing.micros(time), timing.micros(time + duration)), scope.limits());
        }
        return duration;
    }

    /**
     * Lists the segments of a {@code SegmentList}, timed by its {@code SegmentTimeline} or its segment duration
     * when it has one; the segments of a dynamic manifest that are not available yet, or no longer, are left out.
     *
     * @param levels the representation, its adaptation set and its period
     * @param list the segment list
     * @param scope what it is read in
     * @param timing its timeline
     * @param segments receives the segments
     * @return the nominal segment duration in the timescale, or -1
     */
    private static long list(List<XmlReader.Element> levels, XmlReader.Element list, Scope scope, Timing timing,
                             List<Segment> segments) throws MediaException.Malformed,
            MediaException.Unsupported.Feature, MediaException.LimitExceeded {
        var urls = children(list, "SegmentURL");
        var timeline = firstChild(levels, "SegmentList", "SegmentTimeline");
        var duration = number(inherited(levels, "SegmentList", "duration"), -1);
        var times = new ArrayList<long[]>();
        if (timeline != null) {
            for (var entry : timeline(timeline, timing.end(), scope.limits())) {
                for (var count = 0L; count <= entry.repeat() && times.size() < urls.size(); count++) {
                    var time = entry.time() + count * entry.duration();
                    times.add(new long[]{time, time + entry.duration()});
                }
                duration = Math.max(duration, entry.duration());
            }
        }
        for (var index = 0; index < urls.size(); index++) {
            var url = urls.get(index);
            var part = part(scope.bases(), url.attribute("", "media"), url.attribute("", "mediaRange"));
            Segment segment;
            if (index < times.size()) {
                var time = times.get(index);
                segment = new Segment(part, time[0], 0, timing.micros(time[0]), timing.micros(time[1]));
            } else if (timeline == null && duration > 0) {
                var time = timing.pto() + index * duration;
                segment = new Segment(part, time, 0, timing.micros(time), timing.micros(time + duration));
            } else {
                segment = new Segment(part, index, 0, -1, -1);
            }
            if (segment.endMicros() < 0 || timing.available(segment.endMicros())) {
                add(segments, segment, scope.limits());
            }
        }
        return duration;
    }

    /**
     * One entry of a segment timeline.
     *
     * @param time the media time of its first segment
     * @param duration the duration of each of its segments, or segment sequences
     * @param repeat how many segments follow the first
     * @param sequence the number of segments of each segment sequence, or 0 for segments
     */
    private record Entry(long time, long duration, long repeat, long sequence) {
    }

    /**
     * Reads the entries of a {@code SegmentTimeline}, a negative repeat count repeating the entry up to the next
     * entry's time, or the end of the period.
     *
     * @param timeline the {@code SegmentTimeline} element
     * @param end the media time the period ends at, or {@link Long#MAX_VALUE} when unknown
     * @param limits bounds the segments listed
     * @return the entries
     * @throws MediaException.Malformed if an entry has no positive duration
     * @throws MediaException.Unsupported.Feature if an entry repeats to the end of a period of unknown length
     * @throws MediaException.LimitExceeded if the timeline lists too many segments
     */
    private static List<Entry> timeline(XmlReader.Element timeline, long end, MediaLimits limits)
            throws MediaException.Malformed, MediaException.Unsupported.Feature, MediaException.LimitExceeded {
        var entries = children(timeline, "S");
        var out = new ArrayList<Entry>();
        var time = 0L;
        var total = 0L;
        for (var index = 0; index < entries.size(); index++) {
            var s = entries.get(index);
            if (s.attribute("", "t") != null) {
                time = number(s.attribute("", "t"), 0);
            }
            var duration = number(s.attribute("", "d"), -1);
            if (duration <= 0) {
                throw new MediaException.Malformed("a DASH segment timeline entry without a positive duration");
            }
            var sequence = number(s.attribute("", "k"), 1);
            if (sequence <= 0) {
                throw new MediaException.Malformed("a DASH segment sequence of " + sequence + " segments");
            }
            LimitChecks.checkEntries(limits, sequence, "segments of a DASH segment sequence");
            var repeat = signed(s.attribute("", "r"));
            if (repeat < 0) {
                var stop = index + 1 < entries.size() && entries.get(index + 1).attribute("", "t") != null
                        ? number(entries.get(index + 1).attribute("", "t"), 0) : end;
                if (stop == Long.MAX_VALUE) {
                    throw new MediaException.Unsupported.Feature("dash", "a segment timeline repeated to the end of a "
                            + "period of unknown length");
                }
                repeat = Math.max(0, (stop - time + duration - 1) / duration - 1);
            }
            total = Math.addExact(total, Math.multiplyExact(repeat + 1, sequence));
            LimitChecks.checkEntries(limits, total, "segments of a DASH representation");
            out.add(new Entry(time, duration, repeat, sequence == 1 && s.attribute("", "k") == null ? 0 : sequence));
            time = Math.addExact(time, Math.multiplyExact(repeat + 1, duration));
        }
        return out;
    }

    /**
     * Adds a segment to those of a representation.
     *
     * @param segments the segments of the representation listed so far
     * @param segment the segment added
     * @param limits bounds the segments listed
     * @throws MediaException.LimitExceeded if the representation lists too many segments
     */
    private static void add(List<Segment> segments, Segment segment, MediaLimits limits)
            throws MediaException.LimitExceeded {
        LimitChecks.checkEntries(limits, segments.size() + 1L, "segments of a DASH representation");
        segments.add(segment);
    }

    /**
     * Returns a part named by a URL and a byte range, at each base URL.
     *
     * @param bases the base URLs, the first preferred
     * @param url the URL, or {@code null} for the base URL itself
     * @param range the byte range {@code first-last}, or {@code null} for the whole file
     * @return the part, its other base URLs its alternatives
     * @throws MediaException.Malformed if the range is malformed
     */
    private static SegmentSource.Part part(List<String> bases, String url, String range)
            throws MediaException.Malformed {
        var locations = new ArrayList<String>();
        for (var base : bases) {
            var uri = url == null ? base : Uris.resolve(base, url);
            if (!locations.contains(uri)) {
                locations.add(uri);
            }
        }
        var first = 0L;
        var length = -1L;
        if (range != null) {
            var dash = range.indexOf('-');
            if (dash < 0) {
                throw new MediaException.Malformed("a DASH byte range " + range);
            }
            long last;
            try {
                first = Long.parseLong(range.substring(0, dash).strip());
                last = Long.parseLong(range.substring(dash + 1).strip());
            } catch (NumberFormatException exception) {
                throw new MediaException.Malformed("a DASH byte range " + range, exception);
            }
            if (first < 0 || last < first || last == Long.MAX_VALUE) {
                throw new MediaException.Malformed("a DASH byte range " + range);
            }
            length = last - first + 1;
        }
        return new SegmentSource.Part(locations.getFirst(), first, length, null, null,
                locations.subList(1, locations.size()));
    }

    /**
     * Substitutes the identifiers of a segment template (ISO/IEC 23009-1 clause 5.3.9.4.4).
     *
     * @param template the template, with its identifiers
     * @param representation the representation whose identifier and bandwidth fill the template
     * @param number the segment number, of the segment sequence for a segment of one
     * @param time the segment time, of the segment sequence for a segment of one
     * @param sub the number of the segment in its segment sequence, from 1, or 0 outside a segment sequence
     * @return the URL
     * @throws MediaException.Malformed if the template names {@code $Bandwidth$} of a representation without one, or
     * {@code $SubNumber$} outside a segment sequence
     */
    private static String substitute(String template, XmlReader.Element representation, long number, long time,
                                     long sub) throws MediaException.Malformed {
        var matcher = IDENTIFIER.matcher(template);
        var out = new StringBuilder();
        while (matcher.find()) {
            String value;
            if (matcher.group(1) == null) {
                value = "$";
            } else {
                value = switch (matcher.group(1)) {
                    case "RepresentationID" -> String.valueOf(representation.attribute("", "id"));
                    case "Number" -> Long.toString(number);
                    case "Bandwidth" -> {
                        var bandwidth = representation.attribute("", "bandwidth");
                        if (bandwidth == null) {
                            throw new MediaException.Malformed("a DASH template names $Bandwidth$ of a "
                                    + "Representation without a bandwidth");
                        }
                        yield bandwidth;
                    }
                    case "Time" -> Long.toString(time);
                    default -> {
                        if (sub == 0) {
                            throw new MediaException.Malformed("a DASH template names $SubNumber$ outside a "
                                    + "segment sequence");
                        }
                        yield Long.toString(sub);
                    }
                };
                if (matcher.group(2) != null) {
                    var width = Math.min(32, Integer.parseInt(matcher.group(2)));
                    value = "0".repeat(Math.max(0, width - value.length())) + value;
                }
            }
            matcher.appendReplacement(out, Matcher.quoteReplacement(value));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    /**
     * {@return the content type of an adaptation set: its {@code contentType}, or the type its MIME type and codecs
     * give, or empty}
     *
     * @param set the adaptation set
     * @param mime the MIME type of the representation, lower case
     * @param codecs its codecs
     */
    private static String contentType(XmlReader.Element set, String mime, List<String> codecs) {
        var declared = set.attribute("", "contentType");
        if (declared != null && !declared.isBlank()) {
            return declared.strip().toLowerCase(Locale.ROOT);
        }
        if (mime.startsWith("video/") || mime.startsWith("audio/") || mime.startsWith("image/")) {
            return mime.substring(0, mime.indexOf('/'));
        }
        if (mime.startsWith("text/") || mime.equals("application/ttml+xml") || codecs.stream().anyMatch(codec ->
                codec.startsWith("stpp") || codec.startsWith("wvtt"))) {
            return "text";
        }
        return "";
    }

    /**
     * {@return a non-negative integer attribute, or 0 when it is absent or malformed}
     *
     * @param text the value, or {@code null}
     */
    private static long lenient(String text) {
        try {
            return text == null ? 0 : Math.max(0, Long.parseLong(text.strip()));
        } catch (NumberFormatException malformed) {
            return 0;
        }
    }

    /**
     * {@return a width or height attribute, or empty when it is absent or malformed}
     *
     * @param text the value, or {@code null}
     */
    private static OptionalInt size(String text) {
        try {
            var value = text == null ? -1 : Integer.parseInt(text.strip());
            return value < 0 ? OptionalInt.empty() : OptionalInt.of(value);
        } catch (NumberFormatException malformed) {
            return OptionalInt.empty();
        }
    }

    /**
     * {@return a {@code frameRate} attribute, a number or a ratio such as {@code 30000/1001}, or empty when it is
     * absent or malformed}
     *
     * @param text the value, or {@code null}
     */
    private static OptionalDouble frameRate(String text) {
        if (text == null) {
            return OptionalDouble.empty();
        }
        try {
            var slash = text.indexOf('/');
            var value = slash < 0 ? Double.parseDouble(text.strip())
                    : Double.parseDouble(text.substring(0, slash).strip())
                    / Double.parseDouble(text.substring(slash + 1).strip());
            return value >= 0 && !Double.isInfinite(value) ? OptionalDouble.of(value) : OptionalDouble.empty();
        } catch (NumberFormatException malformed) {
            return OptionalDouble.empty();
        }
    }

    /**
     * Returns the first element of a name among the levels, lowest first.
     *
     * @param levels the representation, its adaptation set and its period
     * @param name the element name
     * @return the element, or {@code null}
     */
    private static XmlReader.Element first(List<XmlReader.Element> levels, String name) {
        for (var level : levels) {
            var found = children(level, name);
            if (!found.isEmpty()) {
                return found.getFirst();
            }
        }
        return null;
    }

    /**
     * Returns an attribute of an addressing element, inherited from the higher levels.
     *
     * @param levels the representation, its adaptation set and its period
     * @param element the addressing element name
     * @param attribute the attribute name
     * @return the value of the lowest level that has it, or {@code null}
     */
    private static String inherited(List<XmlReader.Element> levels, String element, String attribute) {
        for (var level : levels) {
            for (var found : children(level, element)) {
                var value = found.attribute("", attribute);
                if (value != null) {
                    return value;
                }
            }
        }
        return null;
    }

    /**
     * Returns a child of an addressing element, inherited from the higher levels.
     *
     * @param levels the representation, its adaptation set and its period
     * @param element the addressing element name
     * @param child the child name
     * @return the child of the lowest level that has it, or {@code null}
     */
    private static XmlReader.Element firstChild(List<XmlReader.Element> levels, String element, String child) {
        for (var level : levels) {
            for (var found : children(level, element)) {
                var children = children(found, child);
                if (!children.isEmpty()) {
                    return children.getFirst();
                }
            }
        }
        return null;
    }

    /**
     * Returns an attribute of a representation or of its adaptation set.
     *
     * @param representation the representation element
     * @param set its adaptation set
     * @param name the attribute
     * @return the value, or {@code null}
     */
    private static String attribute(XmlReader.Element representation, XmlReader.Element set, String name) {
        var value = representation.attribute("", name);
        return value != null ? value : set.attribute("", name);
    }

    /**
     * Returns the children of an element with a local name.
     *
     * @param parent the element
     * @param name the local name
     * @return the children, in order
     */
    private static List<XmlReader.Element> children(XmlReader.Element parent, String name) {
        var found = new ArrayList<XmlReader.Element>();
        for (var child : parent.elements()) {
            if (child.name().equals(name)) {
                found.add(child);
            }
        }
        return found;
    }

    /**
     * Parses a non-negative integer attribute.
     *
     * @param text the value, or {@code null}
     * @param fallback the value when absent
     * @return the value
     * @throws MediaException.Malformed if it is not a non-negative integer
     */
    private static long number(String text, long fallback) throws MediaException.Malformed {
        if (text == null) {
            return fallback;
        }
        try {
            var value = Long.parseLong(text.strip());
            if (value < 0) {
                throw new NumberFormatException(text);
            }
            return value;
        } catch (NumberFormatException exception) {
            throw new MediaException.Malformed("a DASH number " + text);
        }
    }

    /**
     * Parses a timescale.
     *
     * @param text the value, or {@code null} for the default of 1
     * @return the timescale
     * @throws MediaException.Malformed if it is not a positive integer
     */
    private static long timescale(String text) throws MediaException.Malformed {
        var value = number(text, 1);
        if (value == 0) {
            throw new MediaException.Malformed("a DASH timescale of 0");
        }
        return value;
    }

    /**
     * Parses a segment timeline repeat count.
     *
     * @param text the value, or {@code null}
     * @return the count, zero when absent, negative to repeat to the next entry
     * @throws MediaException.Malformed if it is not an integer
     */
    private static long signed(String text) throws MediaException.Malformed {
        if (text == null) {
            return 0;
        }
        try {
            return Long.parseLong(text.strip());
        } catch (NumberFormatException exception) {
            throw new MediaException.Malformed("a DASH repeat count " + text);
        }
    }

    /**
     * Parses an {@code xs:duration}.
     *
     * @param text the value, or {@code null}
     * @return the duration in microseconds, or -1 when absent
     * @throws MediaException.Malformed if it is malformed or uses years or months
     */
    static long duration(String text) throws MediaException.Malformed {
        if (text == null) {
            return -1;
        }
        var matcher = DURATION.matcher(text.strip());
        if (!matcher.matches() || text.strip().equals("P") || text.strip().endsWith("T")) {
            throw new MediaException.Malformed("a DASH duration " + text);
        }
        if (matcher.group(1) != null || matcher.group(2) != null) {
            throw new MediaException.Malformed("a DASH duration in years or months: " + text);
        }
        try {
            var micros = 0L;
            micros = Math.addExact(micros, Math.multiplyExact(group(matcher, 3), 86_400_000_000L));
            micros = Math.addExact(micros, Math.multiplyExact(group(matcher, 4), 3_600_000_000L));
            micros = Math.addExact(micros, Math.multiplyExact(group(matcher, 5), 60_000_000L));
            if (matcher.group(6) != null) {
                var seconds = new java.math.BigDecimal(matcher.group(6)).movePointRight(6);
                micros = Math.addExact(micros, seconds.setScale(0, java.math.RoundingMode.HALF_UP).longValueExact());
            }
            return micros;
        } catch (ArithmeticException exception) {
            throw new MediaException.Malformed("a DASH duration " + text + " out of range");
        }
    }

    /**
     * Returns a numeric group of a duration.
     *
     * @param matcher the matched duration
     * @param group the index of the group
     * @return the number, zero when absent
     */
    private static long group(Matcher matcher, int group) {
        return matcher.group(group) == null ? 0 : Long.parseLong(matcher.group(group));
    }

    /**
     * Parses an {@code xs:dateTime}.
     *
     * @param text the value, or {@code null}
     * @return the time, UTC when it has no offset, or {@code null} when absent
     * @throws MediaException.Malformed if it is malformed
     */
    static Instant time(String text) throws MediaException.Malformed {
        if (text == null) {
            return null;
        }
        try {
            return OffsetDateTime.parse(text.strip()).toInstant();
        } catch (DateTimeParseException exception) {
            try {
                return LocalDateTime.parse(text.strip()).toInstant(ZoneOffset.UTC);
            } catch (DateTimeParseException ignored) {
                throw new MediaException.Malformed("a DASH time " + text);
            }
        }
    }
}

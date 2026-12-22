package com.github.auties00.smalt.testkit.validate;

import com.github.auties00.smalt.testkit.Conformance;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.ls.LSInput;
import org.xml.sax.ErrorHandler;
import org.xml.sax.SAXParseException;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.stream.StreamSource;
import javax.xml.validation.Schema;
import javax.xml.validation.SchemaFactory;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.math.BigInteger;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks an MPEG-DASH presentation against ISO/IEC 23009-1 in the manner of the DASH-IF conformance tool: the MPD
 * against the normative XML schema (fetched through {@code tools/testdata/vectors.tsv}), the attributes the profiles
 * require, the segment addressing of every Representation ({@code SegmentTemplate} with or without a
 * {@code SegmentTimeline}, {@code SegmentList} and {@code SegmentBase} with its index), every initialization and
 * media segment (validated as ISOBMFF segments), the timeline of the segments against {@code tfdt} and the fragment
 * durations, {@code codecs}, {@code width} and {@code height} against the sample entries, the presentation duration,
 * and {@code bandwidth} with {@code minBufferTime} against the segment sizes. A dynamic MPD must declare its
 * {@code availabilityStartTime} and {@code publishTime}, an update period until it declares its duration, and list
 * only segments available at its publish time; a trick-play adaptation set (DASH-IF IOP clause 3.2.9) must name a
 * video adaptation set of its period, and its representations hold sync samples only and declare
 * {@code codingDependency="false"} and a {@code maxPlayoutRate}; text adaptation sets carry ISOBMFF text tracks.
 */
public final class DashValidator {
    /** The schema files of ISO/IEC 23009-1 and the W3C schemas it imports, by the name they are imported with. */
    private static final Map<String, String> SCHEMAS = Map.of("DASH-MPD.xsd", "dash-schema-cc941bd-DASH-MPD.xsd",
            "DASH-MPD-UP.xsd", "dash-schema-cc941bd-DASH-MPD-UP.xsd", "xlink.xsd", "w3c-xlink-2008-06.xsd",
            "xml.xsd", "w3c-xml-2001.xsd");

    /** The MPD namespace. */
    private static final String NAMESPACE = "urn:mpeg:dash:schema:mpd:2011";

    /** The DASH-IF low-latency profile (DASH-IF IOP low-latency modes). */
    private static final String LOW_LATENCY_PROFILE = "http://www.dashif.org/guidelines/low-latency-live-v5";

    /** A template identifier, with its optional width format tag. */
    private static final Pattern IDENTIFIER = Pattern.compile("\\$(RepresentationID|Number|Bandwidth|Time|SubNumber)"
            + "(?:%0(\\d+)d)?\\$|\\$\\$");

    private static Schema schema;

    private final Findings findings;

    /** The availability start of a dynamic MPD, or {@code null}. */
    private java.time.Instant availabilityStart;

    /** The publish time of a dynamic MPD, or {@code null}. */
    private java.time.Instant publishTime;

    private DashValidator(Findings findings) {
        this.findings = findings;
    }

    /**
     * Validates a manifest with every segment it references.
     *
     * @param manifest the MPD
     * @param findings receives the problems
     */
    public static void validate(Path manifest, Findings findings) {
        new DashValidator(findings).run(manifest);
    }

    private static synchronized Schema schema() throws IOException {
        if (schema == null) {
            var files = new HashMap<String, Path>();
            var contents = new HashMap<String, byte[]>();
            for (var entry : SCHEMAS.entrySet()) {
                var file = Conformance.vector(entry.getValue());
                files.put(entry.getKey(), file);
                // read here: the resolver and the LSInput it returns cannot throw IOException
                contents.put(entry.getKey(), Files.readAllBytes(file));
            }
            try {
                var factory = SchemaFactory.newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI);
                factory.setResourceResolver((type, namespace, publicId, systemId, baseUri) -> {
                    if (systemId == null) {
                        return null;
                    }
                    var name = systemId.substring(systemId.lastIndexOf('/') + 1);
                    var content = contents.get(name);
                    if (content == null) {
                        throw new IllegalStateException("the DASH schema imports " + systemId
                                + ", which tools/testdata/vectors.tsv does not list");
                    }
                    return new LocalInput(content, systemId, publicId, baseUri);
                });
                schema = factory.newSchema(new StreamSource(files.get("DASH-MPD.xsd").toFile()));
            } catch (org.xml.sax.SAXException exception) {
                throw new IllegalStateException("the DASH schema does not load", exception);
            }
        }
        return schema;
    }

    private void run(Path manifest) {
        var where = manifest.getFileName().toString();
        var problems = new ArrayList<String>();
        try {
            var validator = schema().newValidator();
            validator.setErrorHandler(new ErrorHandler() {
                @Override
                public void warning(SAXParseException exception) {
                }

                @Override
                public void error(SAXParseException exception) {
                    problems.add("line " + exception.getLineNumber() + ": " + exception.getMessage());
                }

                @Override
                public void fatalError(SAXParseException exception) {
                    problems.add("line " + exception.getLineNumber() + ": " + exception.getMessage());
                }
            });
            validator.validate(new StreamSource(manifest.toFile()));
        } catch (org.xml.sax.SAXException | IOException exception) {
            problems.add(exception.getMessage());
        }
        problems.forEach(problem -> findings.add(where + " (schema)", problem));
        Element mpd;
        try {
            var factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            mpd = factory.newDocumentBuilder().parse(manifest.toFile()).getDocumentElement();
        } catch (Exception exception) {
            findings.add(where, "does not parse: " + exception.getMessage());
            return;
        }
        findings.require(NAMESPACE.equals(mpd.getNamespaceURI()) && mpd.getLocalName().equals("MPD"), where,
                "the root is not an MPD of " + NAMESPACE);
        findings.require(!mpd.getAttribute("profiles").isBlank(), where, "MPD@profiles is missing");
        findings.require(!mpd.getAttribute("minBufferTime").isBlank(), where, "MPD@minBufferTime is missing");
        var type = mpd.hasAttribute("type") ? mpd.getAttribute("type") : "static";
        var presentation = seconds(mpd.getAttribute("mediaPresentationDuration"), where);
        if (type.equals("static")) {
            findings.require(presentation >= 0, where, "a static MPD without mediaPresentationDuration");
        } else {
            availabilityStart = dateTime(mpd.getAttribute("availabilityStartTime"), where);
            publishTime = dateTime(mpd.getAttribute("publishTime"), where);
            findings.require(availabilityStart != null, where, "a dynamic MPD without availabilityStartTime");
            findings.require(publishTime != null, where, "a dynamic MPD without publishTime");
            if (availabilityStart != null && publishTime != null) {
                findings.require(!publishTime.isBefore(availabilityStart), where, "publishTime before "
                        + "availabilityStartTime");
            }
            findings.require(presentation >= 0 || mpd.hasAttribute("minimumUpdatePeriod"), where, "a dynamic MPD "
                    + "with neither mediaPresentationDuration nor minimumUpdatePeriod");
            utcTimings(mpd, where);
        }
        lowLatencyAndSteering(mpd, type, where);
        var minBuffer = Math.max(0, seconds(mpd.getAttribute("minBufferTime"), where));
        var base = manifest.toAbsolutePath().getParent();
        var longest = 0.0;
        var periods = children(mpd, "Period");
        findings.require(!periods.isEmpty(), where, "no Period");
        for (var period : periods) {
            var periodBase = baseUrl(base, period);
            var periodStart = Math.max(0, seconds(period.getAttribute("start"), where));
            var ids = new HashSet<String>();
            var videoSets = new HashSet<String>();
            for (var set : children(period, "AdaptationSet")) {
                var content = set.getAttribute("contentType");
                if (content.equals("video") || set.getAttribute("mimeType").startsWith("video/")) {
                    videoSets.add(set.getAttribute("id"));
                }
            }
            for (var set : children(period, "AdaptationSet")) {
                var setBase = baseUrl(periodBase, set);
                var representations = children(set, "Representation");
                findings.require(!representations.isEmpty(), where, "an AdaptationSet without a Representation");
                var trick = false;
                for (var property : children(set, "EssentialProperty")) {
                    if (property.getAttribute("schemeIdUri").equals("http://dashif.org/guidelines/trickmode")) {
                        trick = true;
                        findings.require(videoSets.contains(property.getAttribute("value")), where, "a trick-play "
                                + "AdaptationSet names " + property.getAttribute("value") + ", no video AdaptationSet");
                    }
                }
                if (set.getAttribute("contentType").equals("text")) {
                    findings.require(List.of("application/mp4", "text/vtt", "application/ttml+xml")
                            .contains(set.getAttribute("mimeType")), where, "a text AdaptationSet of mimeType "
                            + set.getAttribute("mimeType"));
                }
                for (var representation : representations) {
                    var id = representation.getAttribute("id");
                    var at = where + " Representation " + id;
                    findings.require(!id.isBlank() && !id.contains(" "), at, "an id that is empty or has spaces");
                    findings.require(ids.add(id), at, "a duplicate Representation id");
                    if (trick) {
                        findings.require("false".equals(attribute(representation, set, "codingDependency")), at,
                                "a trick-play Representation without codingDependency=\"false\"");
                        var rate = attribute(representation, set, "maxPlayoutRate");
                        findings.require(rate.matches("\\d+(\\.\\d+)?") && Double.parseDouble(rate) > 0, at,
                                "a trick-play Representation with maxPlayoutRate " + rate);
                    }
                    var duration = representation(representation, set, period, baseUrl(setBase, representation),
                            minBuffer, at, periodStart, trick);
                    longest = Math.max(longest, periodStart + duration);
                }
            }
        }
        if (presentation >= 0 && longest > 0) {
            findings.require(Math.abs(presentation - longest) <= 0.1, where, "mediaPresentationDuration " + presentation
                    + " s, the longest Representation lasts " + longest + " s");
        }
    }

    /** Returns the duration of a Representation's segments, in seconds, after checking them. */
    private double representation(Element representation, Element set, Element period, Path base, double minBuffer,
                                  String at, double periodStart, boolean trick) {
        var bandwidth = attribute(representation, set, "bandwidth");
        findings.require(bandwidth.matches("\\d+") && Long.parseLong(bandwidth) > 0, at, "bandwidth " + bandwidth);
        var codecs = attribute(representation, set, "codecs");
        findings.require(!codecs.isBlank(), at, "no codecs on the Representation or its AdaptationSet");
        var mime = attribute(representation, set, "mimeType");
        findings.require(!mime.isBlank(), at, "no mimeType on the Representation or its AdaptationSet");
        var segments = new ArrayList<Segment>();
        Segment init = null;
        var timescale = 1L;
        var timeOffset = 0L;
        var template = inherited(representation, set, period, "SegmentTemplate");
        var list = inherited(representation, set, period, "SegmentList");
        var segmentBase = inherited(representation, set, period, "SegmentBase");
        var schemes = (template != null ? 1 : 0) + (list != null ? 1 : 0) + (segmentBase != null && template == null
                && list == null ? 1 : 0);
        findings.require(schemes == 1, at, "not exactly one of SegmentTemplate, SegmentList and SegmentBase");
        if (template != null) {
            timescale = number(template, "timescale", 1);
            var initialization = template.getAttribute("initialization");
            if (!initialization.isBlank()) {
                init = new Segment(resolve(base, substitute(initialization, representation, 0, 0, at), at), null,
                        -1, -1);
            }
            var media = template.getAttribute("media");
            findings.require(!media.isBlank(), at, "SegmentTemplate without media");
            var number = number(template, "startNumber", 1);
            var offset = number(template, "presentationTimeOffset", 0);
            timeOffset = offset;
            for (var entry : timeline(template, timescale, at)) {
                available(entry, timescale, offset, periodStart, at);
                var file = resolve(base, substitute(media, representation, number, entry[0], at), at);
                segments.add(new Segment(file, null, entry[0], entry[1]));
                number++;
            }
        } else if (list != null) {
            timescale = number(list, "timescale", 1);
            var initialization = child(list, "Initialization");
            if (initialization != null) {
                init = new Segment(resolve(base, initialization.getAttribute("sourceURL"), at),
                        range(initialization.getAttribute("range"), at), -1, -1);
            }
            var urls = children(list, "SegmentURL");
            var times = timeline(list, timescale, at);
            var offset = number(list, "presentationTimeOffset", 0);
            timeOffset = offset;
            for (var entry : times) {
                available(entry, timescale, offset, periodStart, at);
            }
            if (times.isEmpty() || times.size() == urls.size()) {
                for (var index = 0; index < urls.size(); index++) {
                    var url = urls.get(index);
                    var media = url.hasAttribute("media") ? resolve(base, url.getAttribute("media"), at)
                            : base;
                    var time = times.isEmpty() ? -1 : times.get(index)[0];
                    var duration = times.isEmpty() ? -1 : times.get(index)[1];
                    segments.add(new Segment(media, range(url.getAttribute("mediaRange"), at), time, duration));
                }
            } else {
                findings.add(at, "a SegmentTimeline of " + times.size() + " segments for " + urls.size()
                        + " SegmentURL elements");
            }
        } else if (segmentBase != null) {
            if (mime.endsWith("/webm")) {
                return webmIndexed(segmentBase, base, codecs, representation, set, minBuffer, at);
            }
            return indexed(segmentBase, base, codecs, representation, set, minBuffer, at);
        } else {
            return 0;
        }
        if (init == null || init.file() == null) {
            findings.add(at, "no initialization segment");
            return 0;
        }
        var initBytes = bytes(init.file(), init.range(), at);
        if (initBytes == null) {
            return 0;
        }
        if (mime.endsWith("/webm")) {
            return webm(initBytes, segments, timescale, codecs, bandwidth, minBuffer, at);
        }
        var initFindings = new Findings(at);
        var movie = IsoBmffValidator.validate(initBytes, initFindings, IsoBmffValidator.Kind.INIT_SEGMENT, Map.of());
        initFindings.problems().forEach(problem -> findings.add(at + " initialization", problem));
        tracks(movie, codecs, representation, set, at);
        var total = 0.0;
        var sizes = new ArrayList<long[]>();
        var nextTime = new HashMap<Integer, Long>();
        for (var segment : segments) {
            if (segment.file() == null) {
                continue;
            }
            var bytes = bytes(segment.file(), segment.range(), at);
            if (bytes == null) {
                continue;
            }
            var segmentFindings = new Findings(at);
            var media = IsoBmffValidator.validate(bytes, segmentFindings, IsoBmffValidator.Kind.MEDIA_SEGMENT,
                    movie.tracks());
            if (trick) {
                for (var fragment : media.fragments()) {
                    segmentFindings.require(fragment.syncSamples() == fragment.samples(), "track " + fragment.trackId(),
                            "a trick-play fragment of " + fragment.samples() + " samples, " + fragment.syncSamples()
                                    + " of them sync samples");
                }
            }
            var duration = segmentDuration(media, movie.tracks(), segment, timescale, nextTime,
                    segmentFindings);
            segmentFindings.problems().forEach(problem -> findings.add(at + " " + segment.file().getFileName()
                    + (segment.range() != null ? " " + segment.range()[0] + "-" + segment.range()[1] : ""), problem));
            total += duration;
            sizes.add(new long[]{bytes.length, Math.round(duration * 1_000_000)});
        }
        bucket(Long.parseLong(bandwidth.matches("\\d+") ? bandwidth : "0"), minBuffer, sizes, at);
        if (availabilityStart == null) {
            return total;
        }
        // a dynamic MPD lists a window of segments: the presentation lasts until the end of the last one
        var end = 0.0;
        for (var segment : segments) {
            if (segment.time() >= 0) {
                end = Math.max(end, (double) (segment.time() + segment.duration() - timeOffset) / timescale);
            }
        }
        return Math.max(total, end);
    }

    /**
     * Checks the WebM segments of a representation with {@link WebmSegmentValidator}, the initialization segment
     * followed by every media segment with the Matroska validator, and each media segment's first cluster timestamp
     * against its {@code SegmentTimeline} entry; returns the duration in seconds.
     */
    private double webm(byte[] initBytes, List<Segment> segments, long timescale, String codecs, String bandwidth,
                        double minBuffer, String at) {
        var initFindings = new Findings(at + " initialization");
        var init = WebmSegmentValidator.init(initBytes, initBytes.length, initFindings);
        initFindings.problems().forEach(problem -> findings.add(at + " initialization", problem));
        webmCodec(init.codecId(), codecs, at);
        var whole = new java.io.ByteArrayOutputStream();
        whole.writeBytes(initBytes);
        var total = 0.0;
        var sizes = new ArrayList<long[]>();
        for (var segment : segments) {
            var bytes = segment.file() == null ? null : bytes(segment.file(), segment.range(), at);
            if (bytes == null) {
                continue;
            }
            whole.writeBytes(bytes);
            var segmentFindings = new Findings(at);
            var ticks = WebmSegmentValidator.media(bytes, segmentFindings);
            if (ticks >= 0 && segment.time() >= 0) {
                // the cluster timestamp counts timestamp-scale ticks, the timeline the representation's timescale;
                // the samples of a block play the track's CodecDelay before its timestamp (RFC 9559 5.1.4.1.11)
                var seconds = ((double) ticks * init.timestampScale() - init.codecDelay()) / 1e9;
                segmentFindings.require(Math.abs(seconds - (double) segment.time() / timescale)
                        <= Math.max(1.0 / timescale, init.timestampScale() / 1e9), "Cluster", "a first cluster at "
                        + seconds + " s, the SegmentTimeline starts the segment at " + segment.time());
            }
            segmentFindings.problems().forEach(problem -> findings.add(at + " " + segment.file().getFileName(),
                    problem));
            var duration = segment.duration() >= 0 ? (double) segment.duration() / timescale : 0;
            total += duration;
            sizes.add(new long[]{bytes.length, Math.round(duration * 1_000_000)});
        }
        var fileFindings = new Findings(at);
        MatroskaValidator.validate(whole.toByteArray(), fileFindings);
        fileFindings.problems().forEach(problem -> findings.add(at + " joined segments", problem));
        bucket(Long.parseLong(bandwidth.matches("\\d+") ? bandwidth : "0"), minBuffer, sizes, at);
        return total;
    }

    /**
     * Checks a single WebM file addressed by a {@code SegmentBase} (the WebM on-demand profile): the Matroska
     * validator, the initialization range ending before the first cluster, and the index range holding the
     * {@code Cues} of its clusters; returns the duration of the file's track in seconds.
     */
    private double webmIndexed(Element segmentBase, Path base, String codecs, Element representation, Element set,
                               double minBuffer, String at) {
        var file = base;
        if (!Files.isRegularFile(file)) {
            findings.add(at, "the BaseURL of a SegmentBase names no file: " + file);
            return 0;
        }
        var bytes = bytes(file, null, at);
        if (bytes == null) {
            return 0;
        }
        var fileFindings = new Findings(at);
        MatroskaValidator.validate(bytes, fileFindings);
        var init = WebmSegmentValidator.init(bytes, -1, fileFindings);
        webmCodec(init.codecId(), codecs, at);
        var initialization = child(segmentBase, "Initialization");
        var range = initialization == null ? null : range(initialization.getAttribute("range"), at);
        fileFindings.require(range != null && range[0] == 0 && range[1] == init.size() - 1, "Initialization",
                "the range does not end before the first cluster at " + init.size());
        var seconds = WebmSegmentValidator.span(bytes, init.segmentData(), init.timestampScale(), fileFindings);
        var index = range(segmentBase.getAttribute("indexRange"), at);
        var sizes = new ArrayList<long[]>();
        if (index == null) {
            fileFindings.add("SegmentBase", "no indexRange");
        } else {
            // each cue opens a subsegment that lasts until the next one, the last until the end of the track
            var cues = WebmSegmentValidator.cues(bytes, index, init.segmentData(), fileFindings);
            for (var number = 0; number < cues.size(); number++) {
                var cue = cues.get(number);
                var next = number + 1 < cues.size() ? cues.get(number + 1) : null;
                var end = next != null ? next[1] : index[0];
                var start = (double) cue[0] * init.timestampScale() / 1e9;
                var stop = next != null ? (double) next[0] * init.timestampScale() / 1e9 : seconds;
                sizes.add(new long[]{end - cue[1], Math.round(Math.max(0, stop - start) * 1_000_000)});
            }
        }
        fileFindings.problems().forEach(problem -> findings.add(at + " " + file.getFileName(), problem));
        var bandwidth = attribute(representation, set, "bandwidth");
        bucket(bandwidth.matches("\\d+") ? Long.parseLong(bandwidth) : 0, minBuffer, sizes, at);
        return seconds;
    }

    /**
     * Checks that a WebM track's codec identifier agrees with the {@code codecs} of its representation.
     */
    private void webmCodec(String codecId, String codecs, String at) {
        var expected = switch (codecId) {
            case "V_VP8" -> "vp8";
            case "V_VP9" -> "vp09";
            case "V_AV1" -> "av01";
            case "A_OPUS" -> "opus";
            case "A_VORBIS" -> "vorbis";
            default -> null;
        };
        findings.require(expected != null, at, "the WebM codec " + codecId);
        if (expected != null) {
            findings.require(codecs.startsWith(expected) || expected.equals("vp09") && codecs.equals("vp9"), at,
                    "codecs " + codecs + " for the WebM codec " + codecId);
        }
    }

    /** Checks a single indexed file addressed by a {@code SegmentBase}, and returns its duration in seconds. */
    private double indexed(Element segmentBase, Path base, String codecs,
                           Element representation, Element set, double minBuffer, String at) {
        var file = base;
        if (!Files.isRegularFile(file)) {
            findings.add(at, "the BaseURL of a SegmentBase names no file: " + file);
            return 0;
        }
        var bytes = bytes(file, null, at);
        if (bytes == null) {
            return 0;
        }
        var fileFindings = new Findings(at);
        var movie = IsoBmffValidator.validate(bytes, fileFindings, IsoBmffValidator.Kind.FILE, Map.of());
        fileFindings.problems().forEach(problem -> findings.add(at + " " + file.getFileName(), problem));
        tracks(movie, codecs, representation, set, at);
        var index = range(segmentBase.getAttribute("indexRange"), at);
        var sidx = movie.boxes().stream().filter(box -> box.type().equals("sidx")).findFirst();
        if (index == null || sidx.isEmpty()) {
            findings.add(at, "a SegmentBase without an indexRange over a sidx");
        } else {
            findings.require(index[0] == sidx.get().offset() && index[1] == sidx.get().end() - 1, at, "indexRange "
                    + index[0] + "-" + index[1] + " is not the sidx at " + sidx.get().offset() + "-"
                    + (sidx.get().end() - 1));
        }
        var initialization = child(segmentBase, "Initialization");
        if (initialization != null) {
            var range = range(initialization.getAttribute("range"), at);
            var moov = movie.boxes().stream().filter(box -> box.type().equals("moov")).findFirst();
            if (range != null && moov.isPresent()) {
                findings.require(range[0] == 0 && range[1] == moov.get().end() - 1, at, "the Initialization range "
                        + range[0] + "-" + range[1] + " does not end with the moov at " + (moov.get().end() - 1));
            }
        }
        var total = 0L;
        var timescaleOfTrack = movie.tracks().values().stream().findFirst().map(IsoBmffValidator.Track::timescale)
                .orElse(1L);
        var sizes = new ArrayList<long[]>();
        for (var fragment : movie.fragments()) {
            total += fragment.duration();
            sizes.add(new long[]{fragment.bytes(), fragment.duration() * 1_000_000 / timescaleOfTrack});
        }
        var bandwidth = attribute(representation, set, "bandwidth");
        bucket(bandwidth.matches("\\d+") ? Long.parseLong(bandwidth) : 0, minBuffer, sizes, at);
        return (double) total / timescaleOfTrack;
    }

    private void tracks(IsoBmffValidator.Movie movie, String codecs, Element representation, Element set, String at) {
        findings.require(movie.tracks().size() == 1, at, movie.tracks().size() + " tracks, a Representation of"
                + " ISOBMFF segments carries one");
        for (var track : movie.tracks().values()) {
            if (!track.codecs().isEmpty() && !codecs.isBlank()) {
                findings.require(SampleEntryCodecs.agree(codecs, track.codecs()), at, "codecs " + codecs
                        + ", the sample entry is " + track.codecs());
            }
            if (track.width() > 0) {
                var width = attribute(representation, set, "width");
                var height = attribute(representation, set, "height");
                findings.require(width.equals(Integer.toString(track.width()))
                        && height.equals(Integer.toString(track.height())), at, "width and height " + width + "x"
                        + height + ", the sample entry is " + track.width() + "x" + track.height());
            }
        }
    }

    /** Checks a media segment's timeline and returns its duration in seconds. */
    private double segmentDuration(IsoBmffValidator.Movie media, Map<Integer, IsoBmffValidator.Track> tracks,
                                   Segment segment, long timescale, Map<Integer, Long> nextTime,
                                   Findings segmentFindings) {
        var duration = 0.0;
        var perTrack = new HashMap<Integer, long[]>();
        for (var fragment : media.fragments()) {
            var entry = perTrack.computeIfAbsent(fragment.trackId(), key -> new long[]{fragment.baseDecodeTime(), 0});
            entry[1] += fragment.duration();
            if (perTrack.size() == 1 && entry[1] == fragment.duration()) {
                segmentFindings.require(fragment.firstSync(), "track " + fragment.trackId(),
                        "a segment that does not start with a sync sample");
            }
        }
        for (var entry : perTrack.entrySet()) {
            var track = tracks.get(entry.getKey());
            if (track == null || track.timescale() == 0) {
                continue;
            }
            var start = entry.getValue()[0];
            var length = entry.getValue()[1];
            duration = Math.max(duration, (double) length / track.timescale());
            var previous = nextTime.get(entry.getKey());
            if (previous != null && start >= 0) {
                segmentFindings.require(previous == start, "track " + entry.getKey(), "starts at " + start
                        + ", the previous segment ended at " + previous);
            }
            nextTime.put(entry.getKey(), start + length);
            if (segment.time() >= 0 && start >= 0) {
                // S@t counts on the media timeline (tfdt) or on the presentation timeline, after the edit list's
                // skip of the initialization segment, which also shortens the first segment
                var skip = track.editOffset();
                var expected = (double) segment.time() * track.timescale() / timescale;
                segmentFindings.require(Math.abs(expected - start) <= 1 || Math.abs(expected - (start - skip)) <= 1,
                        "track " + entry.getKey(), "tfdt " + start + ", the timeline places the segment at "
                                + segment.time());
                var declared = (double) segment.duration() * track.timescale() / timescale;
                var shortened = start <= skip ? length - (skip - start) : length;
                segmentFindings.require(Math.abs(declared - length) <= 1 || Math.abs(declared - shortened) <= 1,
                        "track " + entry.getKey(), "the fragments last " + length + ", the timeline says "
                                + segment.duration());
            }
        }
        return duration;
    }

    /**
     * Checks the necessary condition of {@code bandwidth} and {@code minBufferTime}: delivered at the bandwidth from the
     * start of any segment, every segment arrives before the end of its own presentation interval.
     */
    private void bucket(long bandwidth, double minBuffer, List<long[]> sizes, String at) {
        if (bandwidth <= 0) {
            return;
        }
        for (var start = 0; start < sizes.size(); start++) {
            var bits = 0.0;
            var played = 0.0;
            for (var index = start; index < sizes.size(); index++) {
                bits += sizes.get(index)[0] * 8.0;
                played += sizes.get(index)[1] / 1e6;
                if (bits / bandwidth > minBuffer + played + 1e-6) {
                    findings.add(at, "at bandwidth " + bandwidth + " the segments from " + start + " to " + index
                            + " arrive " + String.format(Locale.ROOT, "%.3f", bits / bandwidth - minBuffer - played)
                            + " s after their presentation ends");
                    return;
                }
            }
        }
    }

    /** Checks that a dynamic MPD lists a segment only once it is available, at its publish time. */
    private void available(long[] entry, long timescale, long offset, double periodStart, String at) {
        if (availabilityStart == null || publishTime == null) {
            return;
        }
        var end = availabilityStart.toEpochMilli() / 1000.0 + periodStart
                + (double) (entry[0] + entry[1] - offset) / timescale;
        var publish = publishTime.toEpochMilli() / 1000.0;
        findings.require(end <= publish + 0.002, at, "the segment at " + entry[0] + " ends " + (end - publish)
                + " s after the publish time");
    }

    /** Parses an {@code xs:dateTime}, or returns {@code null} for none or a malformed one. */
    private java.time.Instant dateTime(String text, String at) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return java.time.OffsetDateTime.parse(text).toInstant();
        } catch (java.time.format.DateTimeParseException exception) {
            findings.add(at, "date " + text);
            return null;
        }
    }

    /** Returns the start and duration of each segment of a timeline, or of the segments of a fixed duration. */
    private List<long[]> timeline(Element scheme, long timescale, String at) {
        var segments = new ArrayList<long[]>();
        var timeline = child(scheme, "SegmentTimeline");
        if (timeline == null) {
            if (scheme.hasAttribute("duration")) {
                findings.add(at, "a fixed segment duration without a SegmentTimeline is not validated");
            }
            return segments;
        }
        var time = 0L;
        for (var s : children(timeline, "S")) {
            if (s.hasAttribute("t")) {
                var t = Long.parseLong(s.getAttribute("t"));
                findings.require(segments.isEmpty() || t == time, at, "S@t " + t + " leaves a gap or an overlap after "
                        + time);
                time = t;
            }
            var d = Long.parseLong(s.getAttribute("d"));
            findings.require(d > 0, at, "S@d " + d);
            var repeat = s.hasAttribute("r") ? Long.parseLong(s.getAttribute("r")) : 0;
            findings.require(repeat >= 0, at, "a negative S@r");
            for (var index = 0; index <= repeat; index++) {
                segments.add(new long[]{time, d});
                time += d;
            }
        }
        return segments;
    }

    private String substitute(String template, Element representation, long number, long time, String at) {
        var matcher = IDENTIFIER.matcher(template);
        var out = new StringBuilder();
        while (matcher.find()) {
            String value;
            if (matcher.group(1) == null) {
                value = "$";
            } else {
                value = switch (matcher.group(1)) {
                    case "RepresentationID" -> representation.getAttribute("id");
                    case "Number" -> Long.toString(number);
                    case "Bandwidth" -> representation.getAttribute("bandwidth");
                    case "Time" -> Long.toString(time);
                    default -> {
                        findings.add(at, "template identifier " + matcher.group());
                        yield "";
                    }
                };
                if (matcher.group(2) != null) {
                    var width = Integer.parseInt(matcher.group(2));
                    value = "0".repeat(Math.max(0, width - value.length())) + value;
                }
            }
            matcher.appendReplacement(out, Matcher.quoteReplacement(value));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private Path resolve(Path base, String uri, String at) {
        if (uri.contains("://")) {
            findings.add(at, "an absolute URL " + uri + " in a local presentation");
            return null;
        }
        var directory = Files.isDirectory(base) ? base : base.getParent();
        var file = directory.resolve(uri).normalize();
        if (!Files.isRegularFile(file)) {
            findings.add(at, uri + " does not exist");
            return null;
        }
        return file;
    }

    private Path baseUrl(Path base, Element element) {
        var url = child(element, "BaseURL");
        if (url == null) {
            return base;
        }
        var directory = Files.isDirectory(base) ? base : base.getParent();
        return directory.resolve(url.getTextContent().trim()).normalize();
    }

    private byte[] bytes(Path file, long[] range, String at) {
        try {
            var all = Files.readAllBytes(file);
            if (range == null) {
                return all;
            }
            if (range[0] < 0 || range[1] < range[0] || range[1] >= all.length) {
                findings.add(at, "range " + range[0] + "-" + range[1] + " outside the " + all.length + "-byte "
                        + file.getFileName());
                return null;
            }
            return java.util.Arrays.copyOfRange(all, (int) range[0], (int) range[1] + 1);
        } catch (IOException exception) {
            findings.add(at, "cannot read " + file + ": " + exception);
            return null;
        }
    }

    private long[] range(String text, String at) {
        if (text == null || text.isBlank()) {
            return null;
        }
        var parts = text.split("-");
        try {
            return new long[]{Long.parseLong(parts[0]), Long.parseLong(parts[1])};
        } catch (RuntimeException exception) {
            findings.add(at, "byte range " + text);
            return null;
        }
    }

    private static long number(Element element, String name, long fallback) {
        return element.hasAttribute(name) ? Long.parseLong(element.getAttribute(name)) : fallback;
    }

    private static String attribute(Element representation, Element set, String name) {
        return representation.hasAttribute(name) ? representation.getAttribute(name) : set.getAttribute(name);
    }

    private static Element inherited(Element representation, Element set, Element period, String name) {
        for (var element : List.of(representation, set, period)) {
            var found = child(element, name);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static Element child(Element parent, String name) {
        var all = children(parent, name);
        return all.isEmpty() ? null : all.getFirst();
    }

    private static List<Element> children(Element parent, String name) {
        var found = new ArrayList<Element>();
        for (var node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node.getNodeType() == Node.ELEMENT_NODE && name.equals(node.getLocalName())) {
                found.add((Element) node);
            }
        }
        return found;
    }

    /** Parses an {@code xs:duration} of days, hours, minutes and seconds, or returns -1 for none. */
    private double seconds(String text, String at) {
        if (text == null || text.isBlank()) {
            return -1;
        }
        var matcher = Pattern.compile("P(?:(\\d+)D)?(?:T(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+(?:\\.\\d+)?)S)?)?")
                .matcher(text);
        if (!matcher.matches() || text.equals("P") || text.endsWith("T")) {
            findings.add(at, "duration " + text);
            return -1;
        }
        var value = 0.0;
        value += matcher.group(1) != null ? Long.parseLong(matcher.group(1)) * 86400.0 : 0;
        value += matcher.group(2) != null ? Long.parseLong(matcher.group(2)) * 3600.0 : 0;
        value += matcher.group(3) != null ? Long.parseLong(matcher.group(3)) * 60.0 : 0;
        value += matcher.group(4) != null ? Double.parseDouble(matcher.group(4)) : 0;
        return value;
    }

    /**
     * A segment to check.
     *
     * @param file the file, or {@code null} when it could not be resolved
     * @param range the first and last byte, or {@code null} for the whole file
     * @param time the timeline start, in the scheme's timescale, or -1 when there is no timeline
     * @param duration the timeline duration, or -1 when there is no timeline
     */
    private record Segment(Path file, long[] range, long time, long duration) {
    }

    /** A schema file the resolver hands to the schema loader. */
    private static final class LocalInput implements LSInput {
        private final byte[] content;
        private String systemId;
        private String publicId;
        private String baseUri;

        LocalInput(byte[] content, String systemId, String publicId, String baseUri) {
            this.content = content;
            this.systemId = systemId;
            this.publicId = publicId;
            this.baseUri = baseUri;
        }

        @Override
        public Reader getCharacterStream() {
            return null;
        }

        @Override
        public void setCharacterStream(Reader characterStream) {
        }

        @Override
        public InputStream getByteStream() {
            return new java.io.ByteArrayInputStream(content);
        }

        @Override
        public void setByteStream(InputStream byteStream) {
        }

        @Override
        public String getStringData() {
            return null;
        }

        @Override
        public void setStringData(String stringData) {
        }

        @Override
        public String getSystemId() {
            return systemId;
        }

        @Override
        public void setSystemId(String systemId) {
            this.systemId = systemId;
        }

        @Override
        public String getPublicId() {
            return publicId;
        }

        @Override
        public void setPublicId(String publicId) {
            this.publicId = publicId;
        }

        @Override
        public String getBaseURI() {
            return baseUri;
        }

        @Override
        public void setBaseURI(String baseURI) {
            this.baseUri = baseURI;
        }

        @Override
        public String getEncoding() {
            return null;
        }

        @Override
        public void setEncoding(String encoding) {
        }

        @Override
        public boolean getCertifiedText() {
            return false;
        }

        @Override
        public void setCertifiedText(boolean certifiedText) {
        }
    }

    /**
     * Checks the {@code UTCTiming} elements of a dynamic manifest (ISO/IEC 23009-1 clauses 5.8.4.11 and 5.8.5.7): a
     * scheme of the standard, the date of a {@code direct} scheme, and the white-space separated URLs of an HTTP
     * scheme, each an absolute {@code http} or {@code https} URI or a relative reference. A manifest of the DASH-IF
     * low-latency profile names at least one, and its schemes are {@code http-xsdate}, {@code http-iso} and
     * {@code http-ntp} (DASH-IF IOP low-latency modes clause 9.X.4.2); one rule is relaxed there: a manifest whose
     * only clock is one {@code direct} element of its publish time, Smalt's documented default without time sources,
     * passes, while a {@code direct} element beside the HTTP ones does not.
     */
    private void utcTimings(Element mpd, String where) {
        var timings = children(mpd, "UTCTiming");
        var schemes = new HashSet<String>();
        for (var timing : timings) {
            var scheme = timing.getAttribute("schemeIdUri");
            schemes.add(scheme);
            var value = timing.getAttribute("value");
            switch (scheme) {
                case "urn:mpeg:dash:utc:direct:2014" -> findings.require(dateTime(value, where) != null, where,
                        "a direct UTCTiming whose value is not a date");
                case "urn:mpeg:dash:utc:http-xsdate:2014", "urn:mpeg:dash:utc:http-iso:2014",
                     "urn:mpeg:dash:utc:http-ntp:2014", "urn:mpeg:dash:utc:http-head:2014" -> {
                    var urls = value.strip().isEmpty() ? new String[0] : value.strip().split("\\s+");
                    findings.require(urls.length > 0, where, "a UTCTiming of " + scheme + " without a URL");
                    for (var url : urls) {
                        findings.require(httpUrl(url), where, "a UTCTiming URL \"" + url + "\" of " + scheme
                                + " that is not an http or https URL");
                    }
                }
                case "urn:mpeg:dash:utc:ntp:2014", "urn:mpeg:dash:utc:sntp:2014" -> findings.require(
                        !value.isBlank(), where, "a UTCTiming of " + scheme + " without a server");
                default -> findings.require(scheme.startsWith("urn:mpeg:dash:utc:"), where, "UTCTiming scheme "
                        + scheme);
            }
        }
        if (List.of(mpd.getAttribute("profiles").split(",")).stream().map(String::strip)
                .anyMatch(LOW_LATENCY_PROFILE::equals)) {
            findings.require(!timings.isEmpty(), where, "a low-latency MPD without a UTCTiming");
            var allowed = Set.of("urn:mpeg:dash:utc:http-xsdate:2014", "urn:mpeg:dash:utc:http-iso:2014",
                    "urn:mpeg:dash:utc:http-ntp:2014");
            var publishedDirect = timings.size() == 1 && schemes.equals(Set.of("urn:mpeg:dash:utc:direct:2014"))
                    && publishTime != null && publishTime.equals(dateTime(timings.getFirst().getAttribute("value"),
                    where));
            findings.require(allowed.containsAll(schemes) || publishedDirect,
                    where, "a low-latency MPD whose UTCTiming schemes " + schemes + " are not http-xsdate, http-iso "
                            + "and http-ntp");
        }
    }

    /** Returns whether a URL of a {@code UTCTiming} is an absolute HTTP URL or a reference relative to the manifest. */
    private static boolean httpUrl(String url) {
        try {
            var uri = new URI(url);
            if (!uri.isAbsolute()) {
                return !url.isEmpty();
            }
            return (uri.getScheme().equalsIgnoreCase("http") || uri.getScheme().equalsIgnoreCase("https"))
                    && uri.getHost() != null;
        } catch (URISyntaxException exception) {
            return false;
        }
    }

    /**
     * Checks the low-latency signalling (DASH-IF IOP low-latency modes) and the content steering of a manifest: a
     * {@code ServiceDescription} latency referring to a {@code ProducerReferenceTime} of the manifest, which every
     * adaptation set declares as {@link #producerReferenceTimes} checks, an
     * {@code availabilityTimeOffset} only on a dynamic manifest and below the longest segment, the
     * {@code ContentSteering} default naming the {@code serviceLocation} of a {@code BaseURL}, and the closed-caption
     * {@code Accessibility} values of ANSI/SCTE 214-1 clause 7.2.3.
     */
    private void lowLatencyAndSteering(Element mpd, String type, String where) {
        var latencies = new ArrayList<Element>();
        for (var description : children(mpd, "ServiceDescription")) {
            latencies.addAll(children(description, "Latency"));
        }
        for (var latency : latencies) {
            findings.require(type.equals("dynamic"), where, "a Latency in a static MPD");
            findings.require(latency.getAttribute("target").matches("\\d+"), where, "a Latency without a target");
        }
        var longest = seconds(mpd.getAttribute("maxSegmentDuration"), where);
        var offsets = mpd.getElementsByTagNameNS(NAMESPACE, "*");
        for (var index = 0; index < offsets.getLength(); index++) {
            var element = (Element) offsets.item(index);
            if (element.hasAttribute("availabilityTimeOffset")) {
                var offset = Double.parseDouble(element.getAttribute("availabilityTimeOffset"));
                findings.require(type.equals("dynamic"), where, "an availabilityTimeOffset in a static MPD");
                findings.require(offset >= 0 && (longest < 0 || offset < longest), where, "availabilityTimeOffset "
                        + offset + " is not below the longest segment " + longest);
            }
            if (element.getLocalName().equals("Accessibility")) {
                var scheme = element.getAttribute("schemeIdUri");
                var value = element.getAttribute("value");
                if (scheme.equals("urn:scte:dash:cc:cea-608:2015")) {
                    findings.require(value.matches("CC[1-4](=[a-z]{3})?(;CC[1-4](=[a-z]{3})?)*"), where,
                            "a CEA-608 Accessibility value " + value);
                } else if (scheme.equals("urn:scte:dash:cc:cea-708:2015")) {
                    findings.require(value.matches("\\d{1,2}(=lang:[a-z]{3})?(;\\d{1,2}(=lang:[a-z]{3})?)*"), where,
                            "a CEA-708 Accessibility value " + value);
                }
            }
        }
        if (!latencies.isEmpty()) {
            var ids = producerReferenceTimes(mpd, where);
            for (var latency : latencies) {
                if (latency.hasAttribute("referenceId")) {
                    var reference = latency.getAttribute("referenceId");
                    findings.require(ids.contains(reference), where, "Latency@referenceId " + reference
                            + " names no ProducerReferenceTime");
                } else {
                    // the only ProducerReferenceTime of the MPD (ETSI TS 103 285 clause 10.20.4)
                    findings.require(ids.size() <= 1, where, "a Latency without a referenceId among "
                            + ids.size() + " ProducerReferenceTime elements");
                }
            }
        }
        for (var steering : children(mpd, "ContentSteering")) {
            var locations = children(mpd, "BaseURL").stream().map(url -> url.getAttribute("serviceLocation"))
                    .toList();
            findings.require(locations.contains(steering.getAttribute("defaultServiceLocation")), where,
                    "ContentSteering@defaultServiceLocation " + steering.getAttribute("defaultServiceLocation")
                            + " names no BaseURL@serviceLocation " + locations);
            findings.require(!steering.getTextContent().isBlank(), where, "ContentSteering without a server URL");
        }
    }

    /**
     * Checks the producer reference times of a low-latency manifest. Each (ISO/IEC 23009-1 clause 5.12, DASH-IF IOP
     * low-latency modes clauses 9.X.4.2 and 9.X.4.3) has a numeric identifier unique in the MPD, the type
     * {@code encoder} or {@code captured}, a {@code UTCTiming} identical to one of the MPD and to those of the other
     * references, whose scheme gives the {@code wallClockTime} its form, a {@code wallClockTime}, and the
     * {@code presentationTimeOffset} of each representation it applies to (or 0) as its {@code presentationTime}. Two
     * rules go beyond the specifications, which ask a reference of one low-latency set per media type only and allow
     * references of different producers: every adaptation set has one, of the set or of each of its representations,
     * and the references of one type all tie the media timeline to one wall-clock time, the {@code PRT0} of ETSI
     * TS 103 285 clause 10.20.4, within the millisecond of the {@code wallClockTime} and half a tick of each
     * timescale.
     *
     * @return the identifiers of the references
     */
    private Set<String> producerReferenceTimes(Element mpd, String where) {
        var timings = children(mpd, "UTCTiming");
        var ids = new HashSet<String>();
        var clocks = new HashSet<String>();
        var earliest = new HashMap<String, Double>();
        var latest = new HashMap<String, Double>();
        for (var period : children(mpd, "Period")) {
            var periodStart = Math.max(0, seconds(period.getAttribute("start"), where));
            for (var set : children(period, "AdaptationSet")) {
                var at = where + " Period " + period.getAttribute("id") + " AdaptationSet " + set.getAttribute("id");
                var representations = children(set, "Representation");
                var shared = children(set, "ProducerReferenceTime");
                var each = !representations.isEmpty() && representations.stream()
                        .noneMatch(representation -> children(representation, "ProducerReferenceTime").isEmpty());
                findings.require(!shared.isEmpty() || each, at, "an AdaptationSet without a ProducerReferenceTime in "
                        + "a low-latency MPD");
                for (var reference : shared) {
                    producerReferenceTime(reference, timings, ids, clocks, at);
                }
                for (var representation : representations) {
                    var references = new ArrayList<>(shared);
                    references.addAll(children(representation, "ProducerReferenceTime"));
                    var addressing = inherited(representation, set, period, "SegmentTemplate");
                    if (addressing == null) {
                        addressing = inherited(representation, set, period, "SegmentList");
                    }
                    if (addressing == null) {
                        addressing = inherited(representation, set, period, "SegmentBase");
                    }
                    var timescale = addressing == null ? 1 : number(addressing, "timescale", 1);
                    var offset = addressing == null ? 0 : number(addressing, "presentationTimeOffset", 0);
                    for (var reference : references) {
                        if (reference.getParentNode() != set) {
                            producerReferenceTime(reference, timings, ids, clocks, at);
                        }
                        var time = reference.getAttribute("presentationTime");
                        if (!time.matches("\\d+")) {
                            continue;
                        }
                        // an xs:unsignedLong, which may pass a long
                        var presentation = new BigInteger(time);
                        findings.require(presentation.equals(BigInteger.valueOf(offset)), at + " Representation "
                                + representation.getAttribute("id"), "ProducerReferenceTime@presentationTime "
                                + presentation + " is not the presentationTimeOffset " + offset);
                        var clock = child(reference, "UTCTiming");
                        var wallClock = reference.getAttribute("wallClockTime").isBlank() || clock == null
                                || !List.of("urn:mpeg:dash:utc:direct:2014", "urn:mpeg:dash:utc:http-xsdate:2014",
                                "urn:mpeg:dash:utc:http-iso:2014").contains(clock.getAttribute("schemeIdUri")) ? null
                                : dateTime(reference.getAttribute("wallClockTime"), at);
                        if (wallClock == null) {
                            continue;
                        }
                        var anchor = wallClock.toEpochMilli() / 1000.0 - (presentation
                                .subtract(BigInteger.valueOf(offset)).doubleValue() / timescale + periodStart);
                        var slack = 0.001 + 0.5 / timescale + 0.000001;
                        var type = reference.hasAttribute("type") ? reference.getAttribute("type") : "encoder";
                        earliest.merge(type, anchor - slack, Math::max);
                        latest.merge(type, anchor + slack, Math::min);
                    }
                }
            }
        }
        for (var type : earliest.keySet()) {
            findings.require(earliest.get(type) <= latest.get(type), where, "the ProducerReferenceTime elements of "
                    + "type " + type + " tie the media timeline to different wall-clock times");
        }
        findings.require(clocks.size() <= 1, where, "ProducerReferenceTime elements on different clocks " + clocks);
        return ids;
    }

    /** Returns the attributes of an element, by name, without the namespace declarations. */
    private static Map<String, String> attributes(Element element) {
        var attributes = new TreeMap<String, String>();
        var list = element.getAttributes();
        for (var index = 0; index < list.getLength(); index++) {
            var attribute = list.item(index);
            if (!XMLConstants.XMLNS_ATTRIBUTE_NS_URI.equals(attribute.getNamespaceURI())) {
                attributes.put(attribute.getNodeName(), attribute.getNodeValue());
            }
        }
        return attributes;
    }

    /** Checks the attributes of one producer reference time and its clock, and records its identifier and clock. */
    private void producerReferenceTime(Element reference, List<Element> timings, Set<String> ids, Set<String> clocks,
                                       String at) {
        var id = reference.getAttribute("id");
        findings.require(id.matches("\\d+"), at, "ProducerReferenceTime@id \"" + id + "\"");
        findings.require(ids.add(id), at, "ProducerReferenceTime@id " + id + " is not unique");
        var type = reference.hasAttribute("type") ? reference.getAttribute("type") : "encoder";
        findings.require(type.equals("encoder") || type.equals("captured"), at, "ProducerReferenceTime@type " + type);
        findings.require(!reference.getAttribute("wallClockTime").isBlank(), at, "a ProducerReferenceTime without a "
                + "wallClockTime");
        findings.require(reference.getAttribute("presentationTime").matches("\\d+"), at,
                "ProducerReferenceTime@presentationTime \"" + reference.getAttribute("presentationTime") + "\"");
        var clock = child(reference, "UTCTiming");
        if (clock == null) {
            findings.add(at, "a ProducerReferenceTime without a UTCTiming, whose wallClockTime is then an NTP "
                    + "timestamp");
            return;
        }
        var attributes = attributes(clock);
        clocks.add(attributes.toString());
        // identical: the same attributes and the same content
        findings.require(timings.stream().anyMatch(timing -> attributes(timing).equals(attributes)
                && timing.getTextContent().strip().equals(clock.getTextContent().strip())), at,
                "a ProducerReferenceTime whose UTCTiming " + attributes + " is not identical to one of the MPD");
    }
}

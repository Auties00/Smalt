package com.github.auties00.smalt.container.packaging;

import com.github.auties00.smalt.container.EventMessage;
import com.github.auties00.smalt.container.internal.Languages;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.TrackDisposition;
import com.github.auties00.smalt.track.VideoTrack;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Writes HLS playlists (RFC 8216) and DASH manifests (ISO/IEC 23009-1) for a packaged presentation.
 */
final class Manifests {
    /**
     * The format of program dates and DASH times: UTC with milliseconds.
     */
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'",
            Locale.ROOT).withZone(ZoneOffset.UTC);

    /**
     * The group of the HLS subtitle renditions.
     */
    private static final String SUBTITLE_GROUP = "subs";

    /**
     * The scheme of SCTE-35 splice information carried in event message boxes (ANSI/SCTE 214-3).
     */
    private static final String SCTE35_BINARY = "urn:scte:scte35:2013:bin";

    /**
     * The scheme of SCTE-35 splice information listed in a manifest, as XML or a base64 binary (ANSI/SCTE 214-1).
     */
    private static final String SCTE35_XML_BINARY = "urn:scte:scte35:2014:xml+bin";

    /**
     * The namespace of the ANSI/SCTE 214-1 extensions of the DASH manifest.
     */
    private static final String SCTE214 = "urn:scte:dash:scte214-extensions";

    /**
     * The profile of a low-latency DASH manifest (DASH-IF IOP, low-latency modes).
     */
    private static final String LOW_LATENCY_PROFILE = "http://www.dashif.org/guidelines/low-latency-live-v5";

    /**
     * One period of a DASH manifest.
     *
     * @param boundary the index of the period boundary that starts it, or -1 for the first period
     * @param id the period identifier
     * @param startMicros the start of the period on the media timeline
     */
    private record Period(int boundary, String id, long startMicros) {
    }

    private Manifests() {
        throw new AssertionError();
    }

    /**
     * Returns the HLS protocol version a playlist of the packaging needs (RFC 8216 clause 7).
     *
     * @param cmaf whether segments are fragmented MP4
     * @param byteRanges whether segments are addressed by byte range
     * @return the version
     */
    static int hlsVersion(boolean cmaf, boolean byteRanges) {
        if (cmaf) {
            return 7;
        }
        return byteRanges ? 4 : 3;
    }

    /**
     * Returns the index of the first segment a playlist or manifest lists: zero, or for a live presentation the
     * first of the last {@link PackagingOptions#windowSegments()} segments, extended to last three target
     * durations (RFC 8216 clause 6.2.2).
     *
     * @param presentation the packaged presentation, its options and streams
     * @param stream the segmented stream
     * @return the index
     */
    static int windowStart(Presentation presentation, SegmentedStream stream) {
        if (presentation.options.presentation() != PackagingOptions.Presentation.LIVE) {
            return 0;
        }
        var durations = durations(stream);
        var first = Math.max(0, durations.length - presentation.options.windowSegments());
        var length = 0L;
        for (var index = first; index < durations.length; index++) {
            length += durations[index];
        }
        var needed = 3 * targetDuration(presentation, stream) * 1_000_000;
        while (first > 0 && length < needed) {
            first--;
            length += durations[first];
        }
        return first;
    }

    /**
     * Returns the target duration the playlists of a stream declare (see {@link PackagingOptions#targetDuration()}).
     * With HLS playlists it is one for every media and I-frame playlist of the presentation (RFC 8216 clause 6.2.4):
     * the declared target; otherwise, for an event or live presentation, the segment duration rounded to whole
     * seconds, which the segments are cut to fit ({@link Presentation#boundSeconds}); on demand, the longest segment
     * of every HLS playlist, rounded to whole seconds. Without HLS playlists, the value only sizes the live window of
     * the DASH manifest: the longest segment of the stream, rounded to whole seconds.
     *
     * @param presentation the packaged presentation, its options and streams
     * @param stream the segmented stream
     * @return the target duration in seconds, at least one
     */
    static long targetDuration(Presentation presentation, SegmentedStream stream) {
        var options = presentation.options;
        if (!options.hlsEnabled()) {
            return target(durations(stream));
        }
        if (options.targetDuration().isPresent() || options.presentation() != PackagingOptions.Presentation.ON_DEMAND) {
            return presentation.boundSeconds;
        }
        var target = 1L;
        for (var output : presentation.outputs) {
            if (output.role != Presentation.Role.TEXT && output.role != Presentation.Role.TRICK) {
                target = Math.max(target, target(durations(output.stream)));
            }
        }
        return target;
    }

    /**
     * Checks that every duration a playlist lists, rounded to whole seconds, is at most its target duration (RFC
     * 8216 clause 4.3.3.1).
     *
     * @param stream the segmented stream, for the message
     * @param target the target duration in seconds
     * @param durations the durations, in microseconds
     * @param from the index of the first duration listed
     * @param kind what the durations are, for the message
     * @throws MediaException.Unsupported.Feature if a duration exceeds the target
     */
    private static void checkTarget(SegmentedStream stream, long target, long[] durations, int from, String kind)
            throws MediaException.Unsupported.Feature {
        for (var index = from; index < durations.length; index++) {
            if ((durations[index] + 500_000) / 1_000_000 > target) {
                throw new MediaException.Unsupported.Feature("hls target duration", String.format(Locale.ROOT,
                        "%s %d of stream %s lasts %.6f s, longer than the target duration of %d s the playlist "
                                + "declares; key frames are too far apart for the segment duration, or the target "
                                + "duration must be raised", kind, index + 1, stream.name,
                        durations[index] / 1_000_000.0, target));
            }
        }
    }

    /**
     * Returns the target duration of segments: their longest duration, rounded to whole seconds, at least one.
     *
     * @param durations the durations, in microseconds
     * @return the target duration in seconds
     */
    private static long target(long[] durations) {
        var target = 1L;
        for (var duration : durations) {
            target = Math.max(target, (duration + 500_000) / 1_000_000);
        }
        return target;
    }

    /**
     * Writes the media playlist of an output (RFC 8216 clause 4.3.3): the target duration (see
     * {@link #targetDuration(Presentation, SegmentedStream)}), the playlist type of
     * the presentation, the server control and part target of a low-latency stream, the initialization segment of a
     * CMAF stream as {@code EXT-X-MAP}, the encryption, the date ranges of the events, and every segment of the
     * window with its program date, duration and byte range, preceded by its parts when it is one of the last three
     * target durations of a low-latency stream; then the parts of the segment being written, the hint of the next
     * part and the rendition reports of the other low-latency streams.
     *
     * @param presentation the packaged presentation, its options and streams
     * @param output the output the playlist describes
     * @return the playlist text
     * @throws MediaException.Unsupported.Feature if a segment listed lasts longer than the target duration, or a part
     * listed longer than the part target or, before the last part of its segment, shorter than 85% of it
     */
    static String mediaPlaylist(Presentation presentation, Presentation.Output output)
            throws MediaException.Unsupported.Feature {
        var stream = output.stream;
        var durations = durations(stream);
        var first = windowStart(presentation, stream);
        var target = targetDuration(presentation, stream);
        checkTarget(stream, target, durations, first, "segment");
        var lowLatency = stream.isLowLatency();
        var partTarget = presentation.options.partMicros().orElse(0);
        var partsFrom = lowLatency ? partsFrom(stream, durations, first, target) : stream.segments.size();
        if (lowLatency) {
            checkParts(stream, partTarget, partsFrom);
        }
        var text = new StringBuilder();
        header(text, presentation, target, first);
        if (stream.independent() && (stream.openParts == null || stream.openParts.isEmpty()
                || stream.openParts.getFirst().independent())) {
            text.append("#EXT-X-INDEPENDENT-SEGMENTS\n");
        }
        if (lowLatency) {
            text.append("#EXT-X-SERVER-CONTROL:CAN-BLOCK-RELOAD=YES,PART-HOLD-BACK=").append(seconds(3 * partTarget, 6))
                    .append('\n');
            text.append("#EXT-X-PART-INF:PART-TARGET=").append(seconds(partTarget, 6)).append('\n');
        }
        if (stream.init != null) {
            text.append("#EXT-X-MAP:URI=\"").append(stream.init.uri()).append('"');
            if (presentation.version >= 4 && stream.init.ranged()) {
                text.append(",BYTERANGE=\"").append(stream.init.size()).append('@').append(stream.init.offset()).append('"');
            }
            text.append('\n');
        }
        if (presentation.keys != null && output.role != Presentation.Role.SUBTITLES) {
            text.append(presentation.keys.playlistTag()).append('\n');
        }
        dateRanges(text, presentation, first < stream.segments.size() ? stream.segments.get(first).startMicros()
                : stream.durationMicros());
        for (var index = first; index < stream.segments.size(); index++) {
            var segment = stream.segments.get(index);
            programDate(text, presentation, segment.startMicros());
            if (index >= partsFrom) {
                parts(text, stream.parts.get(index));
            }
            text.append("#EXTINF:").append(seconds(durations[index], 6)).append(",\n");
            if (segment.ranged()) {
                text.append("#EXT-X-BYTERANGE:").append(segment.size()).append('@').append(segment.offset()).append('\n');
            }
            text.append(segment.uri()).append('\n');
        }
        if (lowLatency) {
            if (stream.openParts != null) {
                parts(text, stream.openParts);
            }
            if (!presentation.ended) {
                text.append("#EXT-X-PRELOAD-HINT:TYPE=PART,URI=\"");
                if (stream.isRanged()) {
                    text.append(stream.singleFileName()).append("\",BYTERANGE-START=").append(stream.nextPartOffset());
                } else {
                    text.append(stream.partName(stream.partCount + 1)).append('"');
                }
                text.append('\n');
            }
            for (var other : presentation.outputs) {
                if (other == output || !other.stream.isLowLatency() || other.stream.partCount == 0) {
                    continue;
                }
                var open = other.stream.openParts;
                var segments = other.stream.segments.size();
                var lastSequence = open != null && !open.isEmpty() ? segments : segments - 1;
                var lastPart = open != null && !open.isEmpty() ? open.size() - 1
                        : other.stream.parts.get(segments - 1).size() - 1;
                text.append("#EXT-X-RENDITION-REPORT:URI=\"").append(other.playlistName()).append("\",LAST-MSN=")
                        .append(lastSequence).append(",LAST-PART=").append(lastPart).append('\n');
            }
        }
        footer(text, presentation);
        return text.toString();
    }

    /**
     * Returns the index of the first segment whose parts a low-latency playlist lists: the first of the segments
     * that end within three target durations of the end of the playlist (rfc8216bis clause 6.2.2), at least the
     * first of the window.
     *
     * @param stream the low-latency stream
     * @param durations the duration of each segment, in microseconds
     * @param first the index of the first segment of the window
     * @param target the target duration in seconds
     * @return the index
     */
    private static int partsFrom(SegmentedStream stream, long[] durations, int first, long target) {
        var end = stream.segments.isEmpty() ? 0 : stream.segments.getLast().startMicros() + durations[durations.length - 1];
        if (stream.openParts != null) {
            for (var part : stream.openParts) {
                end = Math.max(end, part.startMicros() + part.durationMicros());
            }
        }
        var from = stream.segments.size();
        while (from > first && from - 1 < stream.parts.size()) {
            var segment = stream.segments.get(from - 1);
            if (segment.startMicros() + durations[from - 1] <= end - 3 * target * 1_000_000) {
                break;
            }
            from--;
        }
        return from;
    }

    /**
     * Checks the parts a low-latency playlist lists against the part target (rfc8216bis clause 4.4.4.9): none
     * lasts longer, and each but the last of its segment lasts at least 85% of it.
     *
     * @param stream the low-latency stream
     * @param partTarget the part target in microseconds
     * @param from the index of the first segment whose parts are listed
     * @throws MediaException.Unsupported.Feature if a part breaks either rule
     */
    private static void checkParts(SegmentedStream stream, long partTarget, int from)
            throws MediaException.Unsupported.Feature {
        var lists = new ArrayList<List<SegmentedStream.Written>>(stream.parts.subList(from, stream.parts.size()));
        if (stream.openParts != null) {
            lists.add(stream.openParts);
        }
        for (var index = 0; index < lists.size(); index++) {
            var parts = lists.get(index);
            for (var position = 0; position < parts.size(); position++) {
                var duration = parts.get(position).durationMicros();
                var last = position == parts.size() - 1;
                if (duration > partTarget || !last && duration * 100 < partTarget * 85) {
                    throw new MediaException.Unsupported.Feature("hls part target", String.format(Locale.ROOT,
                            "a part of stream %s lasts %.6f s, %s the part target of %.6f s; the frames are too "
                                    + "long for the part duration, which must be raised", stream.name,
                            duration / 1_000_000.0, duration > partTarget ? "longer than" : "shorter than 85% of",
                            partTarget / 1_000_000.0));
                }
            }
        }
    }

    /**
     * Writes the {@code EXT-X-PART} tags of the parts of a segment.
     *
     * @param text the playlist being written
     * @param parts the parts, in order
     */
    private static void parts(StringBuilder text, List<SegmentedStream.Written> parts) {
        for (var part : parts) {
            text.append("#EXT-X-PART:DURATION=").append(seconds(part.durationMicros(), 6)).append(",URI=\"")
                    .append(part.uri()).append('"');
            if (part.independent()) {
                text.append(",INDEPENDENT=YES");
            }
            if (part.ranged()) {
                text.append(",BYTERANGE=\"").append(part.size()).append('@').append(part.offset()).append('"');
            }
            text.append('\n');
        }
    }

    /**
     * Writes the {@code EXT-X-DATERANGE} tags of the events the manifests list (see
     * {@link PackagingOptions.EventDelivery#MANIFEST}) that end at or after the start of the playlist, in the order
     * of their presentation times; none without a program date and time.
     *
     * @param text the playlist being written
     * @param presentation the packaged presentation, its options and streams
     * @param fromMicros the media time the playlist starts at
     */
    private static void dateRanges(StringBuilder text, Presentation presentation, long fromMicros) {
        var options = presentation.options;
        if (presentation.events.isEmpty() || options.programDateTime().isEmpty()
                || options.eventDelivery() != PackagingOptions.EventDelivery.MANIFEST) {
            return;
        }
        var events = new ArrayList<>(presentation.events);
        events.sort(java.util.Comparator.comparingLong(EventMessage::presentationMicros));
        // the SCTE35-OUT of each break still open, by splice_event_id
        var breaks = new HashMap<Long, Break>();
        for (var event : events) {
            var start = event.presentationMicros();
            var duration = event.duration() == EventMessage.UNKNOWN_DURATION ? -1
                    : Rational.timeBaseOf(event.timescale()).toMicros(event.duration());
            var tag = new StringBuilder("#EXT-X-DATERANGE:ID=\"");
            var end = duration < 0 ? start : start + duration;
            if (event.schemeIdUri().equals(SCTE35_BINARY)) {
                var data = event.messageData();
                var splice = Splice.of(data);
                String attribute;
                String id;
                var rangeStart = start;
                var rangeDuration = -1L;
                var planned = -1L;
                if (splice != null && splice.out()) {
                    attribute = "SCTE35-OUT";
                    id = "splice-" + splice.eventId() + "-" + event.id();
                    breaks.put(splice.eventId(), new Break(id, start));
                    planned = duration;
                } else if (splice != null && splice.in() && breaks.containsKey(splice.eventId())) {
                    attribute = "SCTE35-IN";
                    var out = breaks.remove(splice.eventId());
                    id = out.id();
                    rangeStart = out.startMicros();
                    rangeDuration = start - rangeStart;
                } else {
                    attribute = splice != null && splice.in() ? "SCTE35-IN" : "SCTE35-CMD";
                    id = splice != null && splice.in() ? "splice-" + splice.eventId() + "-" + event.id()
                            : "scte35-" + event.id();
                    rangeDuration = duration;
                }
                end = Math.max(end, rangeStart + Math.max(0, Math.max(rangeDuration, planned)));
                tag.append(id).append("\",START-DATE=\"").append(TIME.format(at(presentation.start, rangeStart)))
                        .append('"');
                if (rangeDuration >= 0) {
                    tag.append(",DURATION=").append(seconds(rangeDuration, 6));
                }
                if (planned >= 0) {
                    tag.append(",PLANNED-DURATION=").append(seconds(planned, 6));
                }
                tag.append(',').append(attribute).append("=0x").append(HexFormat.of().formatHex(data));
            } else {
                tag.append(event.schemeIdUri()).append('/').append(event.value()).append('/').append(event.id())
                        .append("\",CLASS=\"").append(event.schemeIdUri()).append("\",START-DATE=\"")
                        .append(TIME.format(at(presentation.start, start))).append('"');
                if (duration >= 0) {
                    tag.append(",DURATION=").append(seconds(duration, 6));
                }
                if (!event.value().isEmpty()) {
                    tag.append(",X-EVENT-VALUE=\"").append(event.value()).append('"');
                }
                if (event.messageData().length > 0) {
                    tag.append(",X-EVENT-DATA=0x").append(HexFormat.of().formatHex(event.messageData()));
                }
            }
            if (end >= fromMicros) {
                text.append(tag).append('\n');
            }
        }
    }

    /**
     * An SCTE-35 break whose {@code SCTE35-OUT} a date range listed.
     *
     * @param id the identifier of the date range
     * @param startMicros the media time the break starts at
     */
    private record Break(String id, long startMicros) {
    }

    /**
     * What maps SCTE-35 splice information (ANSI/SCTE 35 clause 9.6) onto an HLS date range: whether it is a
     * {@code splice_insert} that leaves or returns to the network, and of which splice event; any other command, a
     * cancelled or encrypted one included, is neither.
     *
     * @param eventId the {@code splice_event_id} of a {@code splice_insert}
     * @param out whether a {@code splice_insert} leaves the network ({@code out_of_network_indicator} set)
     * @param in whether a {@code splice_insert} returns to the network
     */
    private record Splice(long eventId, boolean out, boolean in) {
        /**
         * The {@code table_id} of a {@code splice_info_section}.
         */
        private static final int TABLE_ID = 0xFC;

        /**
         * The {@code splice_command_type} of {@code splice_insert}.
         */
        private static final int SPLICE_INSERT = 0x05;

        /**
         * Reads the command of a {@code splice_info_section}.
         *
         * @param section the bytes of the {@code splice_info_section}
         * @return the command, or {@code null} when the data is not a section
         */
        static Splice of(byte[] section) {
            if (section.length < 14 || (section[0] & 0xFF) != TABLE_ID) {
                return null;
            }
            if ((section[4] & 0x80) != 0 || (section[13] & 0xFF) != SPLICE_INSERT || section.length < 19) {
                return new Splice(0, false, false);
            }
            var eventId = Integer.toUnsignedLong((section[14] & 0xFF) << 24 | (section[15] & 0xFF) << 16
                    | (section[16] & 0xFF) << 8 | section[17] & 0xFF);
            var cancelled = (section[18] & 0x80) != 0;
            if (cancelled || section.length < 20) {
                return new Splice(eventId, false, false);
            }
            var out = (section[19] & 0x80) != 0;
            return new Splice(eventId, out, !out);
        }
    }

    /**
     * Checks that HLS date ranges can carry an event: its scheme and value fit in a quoted attribute.
     *
     * @param event the event message the playlists would list
     * @throws IllegalArgumentException if the scheme or the value holds a double quote or a line break
     */
    static void checkDateRange(EventMessage event) {
        for (var string : List.of(event.schemeIdUri(), event.value())) {
            if (string.indexOf('"') >= 0 || string.indexOf('\n') >= 0 || string.indexOf('\r') >= 0) {
                throw new IllegalArgumentException("the scheme or value of event " + event.id() + " holds a double "
                        + "quote or a line break, which an HLS date range cannot");
            }
        }
    }

    /**
     * Returns the RFC 5646 tag of a language: an ISO 639-2 primary language becomes its ISO 639-1 code when it has
     * one, any subtags kept.
     *
     * @param tag the language, an RFC 5646 tag or an ISO 639-2 code with optional subtags
     * @return the tag
     */
    static String languageTag(String tag) {
        var dash = tag.indexOf('-');
        return dash < 0 ? Languages.languageTag(tag) : Languages.languageTag(tag.substring(0, dash))
                + tag.substring(dash);
    }

    /**
     * Writes the I-frame playlist of an output (RFC 8216 clause 4.3.3.6): one byte-range segment per key frame,
     * lasting until the next key frame, with the initialization section of a CMAF stream or the program tables of
     * the first transport stream segment as {@code EXT-X-MAP}.
     *
     * @param presentation the packaged presentation, its options and streams
     * @param output the output whose key frames the playlist addresses
     * @return the playlist text
     * @throws MediaException.Unsupported.Feature if a key frame listed lasts longer than the target duration
     */
    static String iFramePlaylist(Presentation presentation, Presentation.Output output)
            throws MediaException.Unsupported.Feature {
        var stream = output.stream;
        var frames = stream.keyFrames;
        var first = windowStart(presentation, stream);
        var from = 0;
        if (first > 0 && first < stream.segments.size()) {
            var windowStart = stream.segments.get(first).startMicros();
            while (from < frames.size() && frames.get(from).startMicros() < windowStart) {
                from++;
            }
        }
        var durations = keyFrameDurations(stream);
        var target = targetDuration(presentation, stream);
        checkTarget(stream, target, durations, from, "key frame");
        var text = new StringBuilder();
        header(text, presentation, target, from);
        text.append("#EXT-X-I-FRAMES-ONLY\n");
        if (stream.init != null) {
            text.append("#EXT-X-MAP:URI=\"").append(stream.init.uri()).append('"');
            if (stream.init.ranged()) {
                text.append(",BYTERANGE=\"").append(stream.init.size()).append('@').append(stream.init.offset()).append('"');
            }
            text.append('\n');
        } else if (stream.tablesUri != null) {
            text.append("#EXT-X-MAP:URI=\"").append(stream.tablesUri).append("\",BYTERANGE=\"").append(stream.tablesSize)
                    .append('@').append(stream.tablesOffset).append("\"\n");
        }
        if (presentation.keys != null) {
            text.append(presentation.keys.playlistTag()).append('\n');
        }
        for (var index = from; index < frames.size(); index++) {
            var frame = frames.get(index);
            programDate(text, presentation, frame.startMicros());
            text.append("#EXTINF:").append(seconds(durations[index], 6)).append(",\n");
            text.append("#EXT-X-BYTERANGE:").append(frame.size()).append('@').append(frame.offset()).append('\n');
            text.append(frame.uri()).append('\n');
        }
        footer(text, presentation);
        return text.toString();
    }

    /**
     * Returns the duration of each key frame of a stream: the distance to the next one, and for the last the
     * distance to the end of the stream.
     *
     * @param stream the segmented stream
     * @return the durations in microseconds
     */
    static long[] keyFrameDurations(SegmentedStream stream) {
        var frames = stream.keyFrames;
        var durations = new long[frames.size()];
        var end = stream.durationMicros();
        for (var index = 0; index < durations.length; index++) {
            var next = index + 1 < durations.length ? frames.get(index + 1).startMicros() : end;
            durations[index] = Math.max(0, next - frames.get(index).startMicros());
        }
        return durations;
    }

    /**
     * Writes the tags that open a media playlist.
     *
     * @param text the playlist being written
     * @param presentation the packaged presentation, its options and streams
     * @param target the target duration in seconds
     * @param sequence the media sequence number of the first segment listed
     */
    private static void header(StringBuilder text, Presentation presentation, long target, int sequence) {
        text.append("#EXTM3U\n");
        text.append("#EXT-X-VERSION:").append(presentation.version).append('\n');
        text.append("#EXT-X-TARGETDURATION:").append(target).append('\n');
        text.append("#EXT-X-MEDIA-SEQUENCE:").append(sequence).append('\n');
        switch (presentation.options.presentation()) {
            case ON_DEMAND -> text.append("#EXT-X-PLAYLIST-TYPE:VOD\n");
            case EVENT -> text.append("#EXT-X-PLAYLIST-TYPE:EVENT\n");
            case LIVE -> {
            }
        }
    }

    /**
     * Writes the tag that closes a complete media playlist.
     *
     * @param text the playlist being written
     * @param presentation the packaged presentation, its options and streams
     */
    private static void footer(StringBuilder text, Presentation presentation) {
        if (presentation.ended || presentation.options.presentation() == PackagingOptions.Presentation.ON_DEMAND) {
            text.append("#EXT-X-ENDLIST\n");
        }
    }

    /**
     * Writes the program date of a segment, when the options ask for them.
     *
     * @param text the playlist being written
     * @param presentation the packaged presentation, its options and streams
     * @param startMicros the media time of the segment
     */
    private static void programDate(StringBuilder text, Presentation presentation, long startMicros) {
        if (presentation.options.programDateTime().isPresent()) {
            text.append("#EXT-X-PROGRAM-DATE-TIME:").append(TIME.format(at(presentation.start, startMicros)))
                    .append('\n');
        }
    }

    /**
     * Returns a wall-clock time a media time after another.
     *
     * @param start the wall-clock time of media time zero
     * @param micros the media time
     * @return the time
     */
    private static Instant at(Instant start, long micros) {
        return start.plusNanos(Math.multiplyExact(micros, 1000L));
    }

    /**
     * Returns the duration of each media segment of a stream: the distance to the next segment's
     * start, so that the durations add up to the timeline, and the measured duration for the last
     * segment.
     *
     * @param stream the segmented stream
     * @return the durations in microseconds
     */
    static long[] durations(SegmentedStream stream) {
        var segments = stream.segments;
        var durations = new long[segments.size()];
        for (var index = 0; index < durations.length; index++) {
            var segment = segments.get(index);
            var next = index + 1 < durations.length ? segments.get(index + 1).startMicros() - segment.startMicros() : 0;
            durations[index] = next > 0 ? next : Math.max(0, segment.durationMicros());
        }
        return durations;
    }

    /**
     * Writes the master playlist (RFC 8216 clause 4.3.4): the session keys and data, the content steering, the audio
     * rendition groups, the subtitle group, the closed-caption groups, one {@code EXT-X-STREAM-INF} per variant (and
     * per audio group, when the presentation has audio renditions) and one {@code EXT-X-I-FRAME-STREAM-INF} per
     * I-frame playlist; a variant or I-frame playlist whose video is Dolby Vision with a backward compatible base
     * layer names the base codec in {@code CODECS} and the Dolby Vision codec and compatibility brand in
     * {@code SUPPLEMENTAL-CODECS}, and HDR or Dolby Vision video declares its {@code VIDEO-RANGE}. With content
     * steering, the groups, variants and I-frame streams are repeated for each pathway (see {@link ContentSteering}).
     *
     * @param presentation the packaged presentation, its options and streams
     * @return the playlist text
     */
    static String masterPlaylist(Presentation presentation) {
        var options = presentation.options;
        var outputs = presentation.outputs;
        var text = new StringBuilder();
        text.append("#EXTM3U\n");
        text.append("#EXT-X-VERSION:").append(presentation.version).append('\n');
        var independent = true;
        for (var output : outputs) {
            if (output.role != Presentation.Role.SUBTITLES && !output.stream.independent()) {
                independent = false;
            }
        }
        if (independent) {
            text.append("#EXT-X-INDEPENDENT-SEGMENTS\n");
        }
        if (presentation.keys != null) {
            // the same attributes as the EXT-X-KEY of the media playlists (rfc8216bis clause 4.4.6.5)
            text.append("#EXT-X-SESSION-KEY:").append(presentation.keys.playlistTag().substring("#EXT-X-KEY:".length()))
                    .append('\n');
        }
        for (var data : options.sessionData()) {
            text.append("#EXT-X-SESSION-DATA:DATA-ID=\"").append(data.dataId()).append('"');
            data.value().ifPresent(value -> text.append(",VALUE=\"").append(value).append('"'));
            data.uri().ifPresent(uri -> text.append(",URI=\"").append(uri).append('"'));
            if (data.uri().isPresent() && data.format() == SessionData.Format.RAW) {
                text.append(",FORMAT=RAW");
            }
            data.language().ifPresent(language -> text.append(",LANGUAGE=\"").append(language).append('"'));
            text.append('\n');
        }
        var steering = options.contentSteering().orElse(null);
        if (steering != null) {
            text.append("#EXT-X-CONTENT-STEERING:SERVER-URI=\"").append(steering.serverUri())
                    .append("\",PATHWAY-ID=\"").append(steering.defaultPathway().id()).append("\"\n");
        }
        if (steering == null) {
            pathwayStreams(text, presentation, null, "", "");
            return text.toString();
        }
        for (var pathway : steering.pathways()) {
            var suffix = steering.pathways().size() == 1 ? "" : "-" + pathway.id();
            pathwayStreams(text, presentation, pathway.id(), pathway.baseUri(), suffix);
        }
        return text.toString();
    }

    /**
     * Writes the rendition groups, variant streams and I-frame streams of the master playlist served by one pathway.
     *
     * @param text the playlist being written
     * @param presentation the packaged presentation, its options and streams
     * @param pathway the {@code PATHWAY-ID} of the variants, or {@code null} without content steering
     * @param prefix the prefix of every URI: the pathway's base URI, or empty
     * @param suffix the suffix of every group identifier, which tells the groups of the pathways apart, or empty
     */
    private static void pathwayStreams(StringBuilder text, Presentation presentation, String pathway, String prefix,
                                       String suffix) {
        var outputs = presentation.outputs;
        var groups = new LinkedHashMap<String, List<Presentation.Output>>();
        if (presentation.alternateAudio) {
            var byCodec = new LinkedHashMap<String, List<Presentation.Output>>();
            for (var output : outputs) {
                if (output.role == Presentation.Role.AUDIO && output.member.kind() == Rendition.Kind.AUDIO) {
                    byCodec.computeIfAbsent(output.stream.codecString(), ignored -> new ArrayList<>()).add(output);
                }
            }
            for (var entry : byCodec.entrySet()) {
                var id = byCodec.size() == 1 ? "audio" : "audio-" + entry.getKey().replaceAll("[^A-Za-z0-9._-]", "_");
                groups.put(id + suffix, entry.getValue());
            }
        } else {
            for (var output : outputs) {
                if (output.role == Presentation.Role.AUDIO && videoOf(presentation, output.member) != null) {
                    groups.put("audio_" + output.member.name + suffix, List.of(output));
                }
            }
        }
        for (var entry : groups.entrySet()) {
            var renditions = entry.getValue();
            var chosen = renditions.stream().filter(output -> output.member.rendition.isDefault()).findFirst()
                    .orElse(renditions.getFirst());
            for (var output : renditions) {
                var track = output.stream.audio();
                text.append("#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"").append(entry.getKey()).append("\",NAME=\"")
                        .append(output.member.label()).append('"');
                var language = output.member.language();
                if (language != null) {
                    text.append(",LANGUAGE=\"").append(language).append('"');
                }
                text.append(",DEFAULT=").append(output == chosen ? "YES" : "NO").append(",AUTOSELECT=YES");
                if (track != null && track.layout().isPresent()) {
                    text.append(",CHANNELS=\"").append(track.layout().get().channels()).append('"');
                }
                var dispositions = output.member.dispositions;
                if (dispositions.contains(TrackDisposition.VISUAL_IMPAIRED)
                        || dispositions.contains(TrackDisposition.DESCRIPTIONS)) {
                    text.append(",CHARACTERISTICS=\"public.accessibility.describes-video\"");
                }
                text.append(",URI=\"").append(prefix).append(output.playlistName()).append("\"\n");
            }
        }
        var subtitles = outputs.stream().filter(output -> output.role == Presentation.Role.SUBTITLES).toList();
        var defaultSubtitles = subtitles.stream().filter(output -> output.member.rendition.isDefault()).findFirst()
                .orElse(null);
        for (var output : subtitles) {
            text.append("#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"").append(SUBTITLE_GROUP).append(suffix)
                    .append("\",NAME=\"").append(output.member.label()).append('"');
            var language = output.member.language();
            if (language != null) {
                text.append(",LANGUAGE=\"").append(language).append('"');
            }
            text.append(",DEFAULT=").append(output == defaultSubtitles ? "YES" : "NO").append(",AUTOSELECT=YES");
            if (output.member.rendition.isForced()) {
                text.append(",FORCED=YES");
            }
            var dispositions = output.member.dispositions;
            if (dispositions.contains(TrackDisposition.HEARING_IMPAIRED)
                    || dispositions.contains(TrackDisposition.CAPTIONS)) {
                text.append(",CHARACTERISTICS=\"public.accessibility.transcribes-spoken-dialog,"
                        + "public.accessibility.describes-music-and-sound\"");
            }
            text.append(",URI=\"").append(prefix).append(output.playlistName()).append("\"\n");
        }
        var subtitleGroup = subtitles.isEmpty() ? null : SUBTITLE_GROUP + suffix;
        var captionGroups = new HashMap<Presentation.Member, String>();
        for (var member : presentation.members) {
            var services = member.rendition.closedCaptions();
            if (services.isEmpty()) {
                continue;
            }
            var group = "cc_" + member.name + suffix;
            captionGroups.put(member, group);
            for (var service : services) {
                text.append("#EXT-X-MEDIA:TYPE=CLOSED-CAPTIONS,GROUP-ID=\"").append(group).append("\",NAME=\"")
                        .append(service.label().orElse(service.instreamId())).append('"');
                service.language().ifPresent(language -> text.append(",LANGUAGE=\"")
                        .append(languageTag(language)).append('"'));
                text.append(",DEFAULT=").append(service.isDefault() ? "YES" : "NO")
                        .append(",AUTOSELECT=YES,INSTREAM-ID=\"").append(service.instreamId()).append("\"\n");
            }
        }
        var streams = new Streams(pathway, prefix, subtitleGroup, subtitles, captionGroups);
        var mains = new ArrayList<Presentation.Output>();
        for (var output : outputs) {
            if (output.member.kind() != Rendition.Kind.VARIANT) {
                continue;
            }
            if (output.role == Presentation.Role.MUXED || output.role == Presentation.Role.VIDEO
                    || output.role == Presentation.Role.AUDIO && videoOf(presentation, output.member) == null) {
                mains.add(output);
            }
        }
        if (mains.isEmpty()) {
            for (var entry : groups.entrySet()) {
                var renditions = entry.getValue();
                var chosen = renditions.stream().filter(output -> output.member.rendition.isDefault()).findFirst()
                        .orElse(renditions.getFirst());
                variant(text, streams, null, entry.getKey(), renditions, chosen.playlistName());
            }
        }
        for (var main : mains) {
            if (presentation.alternateAudio) {
                for (var entry : groups.entrySet()) {
                    variant(text, streams, main, entry.getKey(), entry.getValue(), main.playlistName());
                }
                continue;
            }
            var group = groups.entrySet().stream().filter(entry -> entry.getValue().getFirst().member == main.member
                    && main.role == Presentation.Role.VIDEO).findFirst().orElse(null);
            variant(text, streams, main, group == null ? null : group.getKey(),
                    group == null ? List.of() : group.getValue(), main.playlistName());
        }
        for (var output : outputs) {
            if (!output.iFrames) {
                continue;
            }
            var stream = output.stream;
            var frames = stream.keyFrames;
            var durations = keyFrameDurations(stream);
            var sizes = new long[frames.size()];
            var bits = 0L;
            var micros = 0L;
            for (var index = 0; index < frames.size(); index++) {
                sizes[index] = frames.get(index).size();
                bits += frames.get(index).size() * 8;
                micros += durations[index];
            }
            var peak = SegmentedStream.peakBitRate(sizes, durations);
            var average = micros > 0 ? bits * 1_000_000L / micros : 0;
            text.append("#EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=").append(Math.max(1, Math.max(peak, average)))
                    .append(",AVERAGE-BANDWIDTH=").append(Math.max(1, average));
            var video = stream.video();
            var codec = video == null ? null : CodecStrings.of(video, stream.keyFrame);
            if (codec != null) {
                text.append(",CODECS=\"").append(codec).append('"');
            }
            var supplemental = video == null ? null : CodecStrings.supplemental(video);
            if (supplemental != null) {
                text.append(",SUPPLEMENTAL-CODECS=\"").append(supplemental).append('"');
            }
            var range = video == null ? null : CodecStrings.videoRange(video);
            if (range != null) {
                text.append(",VIDEO-RANGE=").append(range);
            }
            if (video != null && video.width() > 0 && video.height() > 0) {
                text.append(",RESOLUTION=").append(video.width()).append('x').append(video.height());
            }
            if (pathway != null) {
                text.append(",PATHWAY-ID=\"").append(pathway).append('"');
            }
            text.append(",URI=\"").append(prefix).append(output.iFramePlaylistName()).append("\"\n");
        }
    }

    /**
     * What the variant streams of one pathway share.
     *
     * @param pathway the {@code PATHWAY-ID} of the variants, or {@code null} without content steering
     * @param prefix the prefix of every URI, or empty
     * @param subtitleGroup the subtitle group, or {@code null}
     * @param subtitles the streams of the subtitle group, whose largest bit rates the bandwidths include
     * @param captionGroups the closed-caption group of each variant that declares closed captions
     */
    private record Streams(String pathway, String prefix, String subtitleGroup, List<Presentation.Output> subtitles,
                           Map<Presentation.Member, String> captionGroups) {
    }

    /**
     * Returns the video stream of a rendition.
     *
     * @param presentation the packaged presentation, its options and streams
     * @param member the rendition
     * @return the stream carrying its video, or {@code null}
     */
    private static Presentation.Output videoOf(Presentation presentation, Presentation.Member member) {
        for (var output : presentation.outputs) {
            if (output.member == member && output.hasVideo() && output.role != Presentation.Role.TRICK) {
                return output;
            }
        }
        return null;
    }

    /**
     * Writes one {@code EXT-X-STREAM-INF}.
     *
     * @param text the playlist being written
     * @param streams what the variant streams of the pathway share
     * @param main the video or muxed stream of the variant, or {@code null} for an audio-only variant of an audio
     * group
     * @param group the audio group, or {@code null}
     * @param renditions the streams of the audio group
     * @param uri the media playlist of the variant, without the pathway's prefix
     */
    private static void variant(StringBuilder text, Streams streams, Presentation.Output main, String group,
                                List<Presentation.Output> renditions, String uri) {
        var peak = main == null ? 0 : main.stream.peakBandwidth();
        var average = main == null ? 0 : main.stream.averageBandwidth();
        var codecs = new ArrayList<String>();
        if (main != null && !main.stream.codecString().isEmpty()) {
            codecs.add(main.stream.codecString());
        }
        var groupPeak = 0L;
        var groupAverage = 0L;
        for (var rendition : renditions) {
            groupPeak = Math.max(groupPeak, rendition.stream.peakBandwidth());
            groupAverage = Math.max(groupAverage, rendition.stream.averageBandwidth());
            var codec = rendition.stream.codecString();
            if (!codec.isEmpty() && !codecs.contains(codec)) {
                codecs.add(codec);
            }
        }
        peak += groupPeak;
        average += groupAverage;
        var subtitlePeak = 0L;
        var subtitleAverage = 0L;
        for (var rendition : streams.subtitles()) {
            subtitlePeak = Math.max(subtitlePeak, rendition.stream.peakBandwidth());
            subtitleAverage = Math.max(subtitleAverage, rendition.stream.averageBandwidth());
        }
        peak += subtitlePeak;
        average += subtitleAverage;
        text.append("#EXT-X-STREAM-INF:BANDWIDTH=").append(Math.max(1, peak))
                .append(",AVERAGE-BANDWIDTH=").append(Math.max(1, average));
        if (!codecs.isEmpty()) {
            text.append(",CODECS=\"").append(String.join(",", codecs)).append('"');
        }
        if (main != null && !main.stream.supplementalCodecString().isEmpty()) {
            text.append(",SUPPLEMENTAL-CODECS=\"").append(main.stream.supplementalCodecString()).append('"');
        }
        var video = main == null ? null : main.stream.video();
        var range = video == null ? null : CodecStrings.videoRange(video);
        if (range != null) {
            text.append(",VIDEO-RANGE=").append(range);
        }
        if (video != null && video.width() > 0 && video.height() > 0) {
            text.append(",RESOLUTION=").append(video.width()).append('x').append(video.height());
        }
        if (video != null && video.frameRate().isPresent()) {
            text.append(",FRAME-RATE=").append(String.format(Locale.ROOT, "%.3f", video.frameRate().get().toDouble()));
        }
        if (group != null) {
            text.append(",AUDIO=\"").append(group).append('"');
        }
        if (streams.subtitleGroup() != null) {
            text.append(",SUBTITLES=\"").append(streams.subtitleGroup()).append('"');
        }
        if (!streams.captionGroups().isEmpty()) {
            var captions = main == null || main.role == Presentation.Role.AUDIO ? null
                    : streams.captionGroups().get(main.member);
            text.append(",CLOSED-CAPTIONS=").append(captions == null ? "NONE" : '"' + captions + '"');
        }
        if (streams.pathway() != null) {
            text.append(",PATHWAY-ID=\"").append(streams.pathway()).append('"');
        }
        text.append('\n').append(streams.prefix()).append(uri).append('\n');
    }

    /**
     * Writes the DASH manifest (ISO/IEC 23009-1) of the CMAF or WebM streams: static for a presentation on demand,
     * dynamic for an event or live presentation; one adaptation set per kind, codec, language and role, one
     * representation per stream, each with a {@code SegmentTemplate} and {@code SegmentTimeline} under the live and
     * CMAF profiles, a {@code SegmentList} with media ranges under the main profile when the streams are addressed by
     * byte range, or a {@code SegmentBase} under the on-demand profile when each is one indexed file; WebM streams
     * are declared under the full profile, or the WebM on-demand profile when indexed by their {@code Cues}, timed in
     * milliseconds. Each period placed at a
     * boundary of {@link PackagingOptions#periodStarts()} lists the segments that start in it, from its
     * {@code presentationTimeOffset}, with a period continuity descriptor naming the period before; while the
     * presentation grows, a period is listed once every stream has a segment in it, and at the end a stream without
     * one is left out of it. A period lists the events of the manifest that fall in it in {@code EventStream}
     * elements, the adaptation sets of the streams that carry events in band declare their schemes in
     * {@code InbandEventStream} elements, and the preselections follow the adaptation sets.
     *
     * @param presentation the packaged presentation, its options and streams
     * @return the manifest text
     */
    static String dashManifest(Presentation presentation) {
        var options = presentation.options;
        var streams = new ArrayList<Presentation.Output>();
        for (var output : presentation.outputs) {
            if (output.role == Presentation.Role.VIDEO || output.role == Presentation.Role.AUDIO
                    || output.role == Presentation.Role.TEXT || output.role == Presentation.Role.TRICK) {
                streams.add(output);
            }
        }
        var sets = new LinkedHashMap<String, List<Presentation.Output>>();
        var keyOf = new HashMap<Presentation.Output, String>();
        for (var output : streams) {
            var key = setKey(output, keyOf);
            keyOf.put(output, key);
            sets.computeIfAbsent(key, ignored -> new ArrayList<>()).add(output);
        }
        var ids = new HashMap<String, Integer>();
        for (var key : sets.keySet()) {
            ids.put(key, ids.size());
        }
        var first = streams.isEmpty() ? null : streams.getFirst().stream;
        var ranged = first != null && first.init != null && first.init.ranged();
        var indexed = first != null && first.isIndexed();
        var webm = first != null && isWebm(first);
        // the ISO base media file format profiles constrain the segments to it: WebM streams follow the WebM
        // on-demand profile when indexed by their Cues, and else the full profile, which constrains no format
        var profiles = webm ? indexed ? "urn:webm:dash:profile:webm-on-demand:2012" : "urn:mpeg:dash:profile:full:2011"
                : indexed ? "urn:mpeg:dash:profile:isoff-on-demand:2011"
                : ranged ? "urn:mpeg:dash:profile:isoff-main:2011"
                : "urn:mpeg:dash:profile:isoff-live:2011,urn:mpeg:dash:profile:cmaf:2019";
        var lowLatency = options.partMicros().isPresent();
        if (lowLatency) {
            profiles += "," + LOW_LATENCY_PROFILE;
        }
        var dynamic = options.presentation() != PackagingOptions.Presentation.ON_DEMAND;
        var scheme = presentation.keys == null ? null : presentation.keys.dashScheme();
        var keyId = presentation.keys == null ? null : presentation.keys.settings().keyId().orElse(null);
        var text = new StringBuilder();
        text.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        text.append("<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\"");
        if (scheme != null) {
            text.append(" xmlns:cenc=\"urn:mpeg:cenc:2013\"");
        }
        for (var output : streams) {
            if (supplemental(output.stream) != null) {
                text.append(" xmlns:scte214=\"").append(SCTE214).append('"');
                break;
            }
        }
        text.append(" profiles=\"").append(profiles).append('"');
        String publish = null;
        if (dynamic) {
            var reached = 0L;
            var longest = 0L;
            var depth = 0L;
            for (var output : streams) {
                reached = Math.max(reached, output.stream.durationMicros());
                longest = Math.max(longest, output.stream.longestSegment());
                var durations = durations(output.stream);
                var window = 0L;
                for (var index = windowStart(presentation, output.stream); index < durations.length; index++) {
                    window += durations[index];
                }
                depth = Math.max(depth, window);
            }
            var time = at(presentation.start, reached);
            if (presentation.published == null || time.isAfter(presentation.published)) {
                presentation.published = time;
            }
            publish = TIME.format(presentation.published);
            text.append(" type=\"dynamic\" availabilityStartTime=\"").append(TIME.format(presentation.start))
                    .append("\" publishTime=\"").append(publish).append('"');
            if (presentation.ended) {
                text.append(" mediaPresentationDuration=\"").append(duration(presentation.durationMicros())).append('"');
            } else {
                text.append(" minimumUpdatePeriod=\"").append(duration(options.segmentMicros())).append('"');
            }
            if (options.presentation() == PackagingOptions.Presentation.LIVE) {
                text.append(" timeShiftBufferDepth=\"").append(duration(depth)).append('"');
            }
            text.append(" maxSegmentDuration=\"").append(duration(longest)).append('"');
        } else {
            text.append(" type=\"static\" mediaPresentationDuration=\"").append(duration(presentation.durationMicros()))
                    .append('"');
        }
        text.append(" minBufferTime=\"").append(duration(Presentation.MIN_BUFFER_MICROS)).append("\">\n");
        var steering = options.contentSteering().orElse(null);
        if (steering != null) {
            for (var pathway : steering.pathways()) {
                text.append("  <BaseURL serviceLocation=\"").append(escape(pathway.id())).append("\">")
                        .append(escape(pathway.baseUri())).append("</BaseURL>\n");
            }
        }
        var periods = periods(presentation, streams);
        var reference = lowLatency && dynamic ? latencyReference(presentation, sets, ids, periods) : -1;
        if (reference >= 0) {
            text.append("  <ServiceDescription id=\"0\">\n    <Latency target=\"")
                    .append(3 * options.partMicros().getAsLong() / 1000).append("\" referenceId=\"").append(reference)
                    .append("\"/>\n  </ServiceDescription>\n");
        }
        Set<String> previousSets = Set.of();
        for (var index = 0; index < periods.size(); index++) {
            var period = periods.get(index);
            var next = index + 1 < periods.size() ? periods.get(index + 1) : null;
            var listed = new LinkedHashMap<String, List<Presentation.Output>>();
            var ranges = new HashMap<Presentation.Output, int[]>();
            for (var entry : sets.entrySet()) {
                for (var output : entry.getValue()) {
                    var range = range(presentation, output, period, next);
                    if (range[1] > range[0]) {
                        ranges.put(output, range);
                        listed.computeIfAbsent(entry.getKey(), ignored -> new ArrayList<>()).add(output);
                    }
                }
            }
            text.append("  <Period id=\"").append(period.id()).append("\" start=\"")
                    .append(preciseDuration(period.startMicros())).append("\">\n");
            eventStreams(text, presentation, period, next);
            for (var entry : listed.entrySet()) {
                adaptationSet(text, presentation, entry.getValue(), ids.get(entry.getKey()), ids, keyOf, indexed,
                        scheme, keyId, index > 0 && previousSets.contains(entry.getKey())
                                ? periods.get(index - 1).id() : null, period, ranges);
            }
            preselections(text, presentation, ids, keyOf, listed.keySet());
            text.append("  </Period>\n");
            previousSets = listed.keySet();
        }
        if (publish != null) {
            var sources = options.timeSources();
            if (sources.isEmpty()) {
                text.append("  ");
                utcTiming(text, null, publish);
            }
            for (var source : sources) {
                text.append("  ");
                utcTiming(text, source, publish);
            }
        }
        if (steering != null) {
            text.append("  <ContentSteering defaultServiceLocation=\"").append(escape(steering.defaultPathway().id()))
                    .append("\" queryBeforeStart=\"").append(steering.queryBeforeStart()).append("\">")
                    .append(escape(steering.serverUri())).append("</ContentSteering>\n");
        }
        text.append("</MPD>\n");
        return text.toString();
    }

    /**
     * Returns the periods a DASH manifest lists: the first, then one per period boundary the cue reference placed
     * and, while the presentation grows, every stream passed with a segment in the period; at the end, a period
     * without any segment is left out.
     *
     * @param presentation the packaged presentation, its options and streams
     * @param streams the streams the manifest describes
     * @return the periods, in order
     */
    private static List<Period> periods(Presentation presentation, List<Presentation.Output> streams) {
        var periods = new ArrayList<Period>();
        periods.add(new Period(-1, "0", 0));
        var reference = presentation.cueReference;
        for (var boundary = 0; boundary < presentation.boundaries.length; boundary++) {
            var placed = presentation.boundaries[boundary];
            if (placed == Presentation.UNPLACED || placed == Presentation.SKIPPED) {
                continue;
            }
            var first = reference.firstSegment[boundary];
            if (first < 0 || first >= reference.stream.segments.size()) {
                break;
            }
            var period = new Period(boundary, String.valueOf(boundary + 1),
                    reference.stream.segments.get(first).startMicros());
            if (!presentation.ended) {
                var complete = true;
                for (var output : streams) {
                    var segments = output.stream.segments.size();
                    complete &= output.firstSegment[boundary] >= 0 && output.firstSegment[boundary] < segments;
                }
                if (!complete) {
                    break;
                }
            }
            periods.add(period);
        }
        var listed = new ArrayList<Period>();
        for (var index = 0; index < periods.size(); index++) {
            var period = periods.get(index);
            var next = index + 1 < periods.size() ? periods.get(index + 1) : null;
            var all = true;
            var any = false;
            for (var output : streams) {
                var range = range(presentation, output, period, next);
                all &= range[1] > range[0];
                any |= range[1] > range[0];
            }
            if (presentation.ended ? any : all) {
                listed.add(period);
            }
        }
        return listed;
    }

    /**
     * Returns the segments of a stream a period lists: those from the period's first segment of the stream, or
     * from the start of the live window when it is later, to the next period's.
     *
     * @param presentation the packaged presentation, its options and streams
     * @param output the stream
     * @param period the period whose segments are listed
     * @param next the period after it, or {@code null}
     * @return the index of the first segment and the index past the last
     */
    private static int[] range(Presentation presentation, Presentation.Output output, Period period, Period next) {
        var size = output.stream.segments.size();
        var from = period.boundary() < 0 ? 0 : output.firstSegment[period.boundary()];
        if (from < 0) {
            from = size;
        }
        var to = next == null ? size : output.firstSegment[next.boundary()];
        if (to < 0) {
            to = size;
        }
        from = Math.max(from, windowStart(presentation, output.stream));
        return new int[]{from, Math.max(from, to)};
    }

    /**
     * Writes the {@code EventStream} elements of a period: the events of the manifest whose presentation time falls
     * in it, one stream per scheme, value and timescale, each event timed from the period start.
     *
     * @param text the manifest being written
     * @param presentation the packaged presentation, its options and streams
     * @param period the period whose events are written
     * @param next the period after it, or {@code null}
     */
    private static void eventStreams(StringBuilder text, Presentation presentation, Period period, Period next) {
        var streams = new LinkedHashMap<List<Object>, List<EventMessage>>();
        for (var event : presentation.events) {
            var time = event.presentationMicros();
            if (period.boundary() >= 0 && time < period.startMicros() || next != null && time >= next.startMicros()) {
                continue;
            }
            var scheme = event.schemeIdUri().equals(SCTE35_BINARY) ? SCTE35_XML_BINARY : event.schemeIdUri();
            streams.computeIfAbsent(List.of(scheme, event.value(), event.timescale()), ignored -> new ArrayList<>())
                    .add(event);
        }
        for (var entry : streams.entrySet()) {
            var key = entry.getKey();
            var timescale = (long) key.get(2);
            text.append("    <EventStream schemeIdUri=\"").append(escape((String) key.get(0))).append('"');
            if (!((String) key.get(1)).isEmpty()) {
                text.append(" value=\"").append(escape((String) key.get(1))).append('"');
            }
            text.append(" timescale=\"").append(timescale).append("\">\n");
            var offset = Rational.MICROSECONDS.rescale(period.startMicros(), Rational.timeBaseOf(timescale));
            for (var event : entry.getValue()) {
                text.append("      <Event presentationTime=\"").append(Math.max(0, event.presentationTime() - offset))
                        .append('"');
                if (event.duration() != EventMessage.UNKNOWN_DURATION) {
                    text.append(" duration=\"").append(event.duration()).append('"');
                }
                text.append(" id=\"").append(event.id()).append("\">").append(eventText(event)).append("</Event>\n");
            }
            text.append("    </EventStream>\n");
        }
    }

    /**
     * Checks that a manifest can list an event: its message data is UTF-8 text an XML document holds, or SCTE-35
     * splice information.
     *
     * @param event the event message the manifest would list
     * @throws IllegalArgumentException if the message data is binary
     */
    static void checkEvent(EventMessage event) {
        eventText(event);
    }

    /**
     * Returns the content of the {@code Event} element of an event: the escaped text of its message, or for SCTE-35
     * splice information a {@code Signal} element holding it in base64 (ANSI/SCTE 214-1 clause 6.8).
     *
     * @param event the event message whose data the element holds
     * @return the content
     * @throws IllegalArgumentException if the message data is not UTF-8 text an XML document can hold
     */
    private static String eventText(EventMessage event) {
        var data = event.messageData();
        if (event.schemeIdUri().equals(SCTE35_BINARY)) {
            return "<Signal xmlns=\"http://www.scte.org/schemas/35/2016\"><Binary>"
                    + Base64.getEncoder().encodeToString(data) + "</Binary></Signal>";
        }
        String message;
        try {
            message = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data)).toString();
        } catch (CharacterCodingException exception) {
            throw new IllegalArgumentException("the message of event " + event.id() + " of " + event.schemeIdUri()
                    + " is not UTF-8 text a manifest can list; deliver it in band", exception);
        }
        var escaped = new StringBuilder(message.length());
        for (var index = 0; index < message.length(); index++) {
            var character = message.charAt(index);
            if (character < 0x20 && character != '\t' && character != '\n' && character != '\r'
                    || character == 0xFFFE || character == 0xFFFF) {
                throw new IllegalArgumentException("the message of event " + event.id() + " of "
                        + event.schemeIdUri() + " holds a character an XML document cannot; deliver it in band");
            }
            switch (character) {
                case '&' -> escaped.append("&amp;");
                case '<' -> escaped.append("&lt;");
                case '>' -> escaped.append("&gt;");
                case '\r' -> escaped.append("&#13;");
                default -> escaped.append(character);
            }
        }
        return escaped.toString();
    }

    /**
     * Writes the {@code Preselection} elements of a period whose components it lists.
     *
     * @param text the manifest being written
     * @param presentation the packaged presentation, its options and streams
     * @param ids the identifier of each adaptation set, by key
     * @param keyOf the adaptation set of each stream
     * @param listed the keys of the adaptation sets of the period
     */
    private static void preselections(StringBuilder text, Presentation presentation, Map<String, Integer> ids,
                                      Map<Presentation.Output, String> keyOf, Set<String> listed) {
        for (var preselection : presentation.options.preselections()) {
            var components = new LinkedHashSet<Integer>();
            var complete = true;
            String codecs = null;
            for (var name : preselection.components()) {
                var output = presentation.audioOf(name);
                var key = keyOf.get(output);
                if (key == null || !listed.contains(key)) {
                    complete = false;
                    break;
                }
                components.add(ids.get(key));
                if (codecs == null) {
                    codecs = output.stream.codecString();
                }
            }
            if (!complete) {
                continue;
            }
            text.append("    <Preselection id=\"").append(escape(preselection.id()))
                    .append("\" preselectionComponents=\"");
            var first = true;
            for (var id : components) {
                text.append(first ? "" : " ").append(id);
                first = false;
            }
            text.append('"');
            if (preselection.language().isPresent()) {
                text.append(" lang=\"").append(escape(preselection.language().get())).append('"');
            }
            if (codecs != null && !codecs.isEmpty()) {
                text.append(" codecs=\"").append(escape(codecs)).append('"');
            }
            if (preselection.label().isPresent()) {
                text.append(">\n      <Label>").append(escape(preselection.label().get()))
                        .append("</Label>\n    </Preselection>\n");
            } else {
                text.append("/>\n");
            }
        }
    }

    /**
     * Writes one {@code AdaptationSet} of a period.
     *
     * @param text the manifest being written
     * @param presentation the packaged presentation, its options and streams
     * @param members the streams of the set the period lists
     * @param id the identifier of the set
     * @param ids the identifier of each adaptation set, by key
     * @param keyOf the adaptation set of each stream
     * @param indexed whether the streams are single indexed files
     * @param scheme the Common Encryption scheme, or {@code null}
     * @param keyId the default key identifier, or {@code null}
     * @param continues the identifier of the period before, when the set continues one of it, or {@code null}
     * @param period the period that lists the set
     * @param ranges the segments each stream lists in the period
     */
    private static void adaptationSet(StringBuilder text, Presentation presentation,
                                      List<Presentation.Output> members, int id, Map<String, Integer> ids,
                                      Map<Presentation.Output, String> keyOf, boolean indexed, String scheme,
                                      byte[] keyId, String continues, Period period,
                                      Map<Presentation.Output, int[]> ranges) {
        var head = members.getFirst();
        var track = head.stream.tracks.getFirst();
        var contentType = head.role == Presentation.Role.TEXT ? "text" : track instanceof VideoTrack ? "video"
                : "audio";
        var mime = head.role == Presentation.Role.TEXT ? "application/mp4"
                : contentType + (isWebm(head.stream) ? "/webm" : "/mp4");
        text.append("    <AdaptationSet id=\"").append(id).append("\" contentType=\"")
                .append(contentType).append("\" mimeType=\"").append(mime)
                .append(indexed ? "\" subsegmentAlignment=\"true\" subsegmentStartsWithSAP=\"1\"" : "\" startWithSAP=\"1\"");
        var language = head.role == Presentation.Role.VIDEO || head.role == Presentation.Role.TRICK ? null
                : head.member.kind() == Rendition.Kind.VARIANT ? track.language()
                .filter(code -> !code.equals("und")).map(Languages::languageTag).orElse(null)
                : head.member.language();
        if (language != null) {
            text.append(" lang=\"").append(escape(language)).append('"');
        }
        text.append(">\n");
        if (scheme != null && head.role != Presentation.Role.TEXT) {
            text.append("      <ContentProtection schemeIdUri=\"urn:mpeg:dash:mp4protection:2011\" value=\"")
                    .append(scheme).append('"');
            if (keyId != null) {
                var hex = HexFormat.of().formatHex(keyId);
                text.append(" cenc:default_KID=\"").append(hex, 0, 8).append('-').append(hex, 8, 12).append('-')
                        .append(hex, 12, 16).append('-').append(hex, 16, 20).append('-').append(hex, 20, 32)
                        .append('"');
            }
            text.append("/>\n");
            text.append("      <ContentProtection schemeIdUri=\"urn:uuid:e2719d58-a985-b3c9-781a-b030af78d30e\""
                    + " value=\"ClearKey1.0\"/>\n");
        }
        if (head.role == Presentation.Role.TRICK) {
            text.append("      <EssentialProperty schemeIdUri=\"http://dashif.org/guidelines/trickmode\" value=\"")
                    .append(ids.get(keyOf.get(head.main))).append("\"/>\n");
        }
        if (continues != null) {
            text.append("      <SupplementalProperty schemeIdUri=\"urn:mpeg:dash:period-continuity:2015\" value=\"")
                    .append(continues).append("\"/>\n");
        }
        if (presentation.carriesEvents(head)) {
            for (var inband : presentation.inbandSchemes) {
                text.append("      <InbandEventStream schemeIdUri=\"").append(escape(inband.get(0))).append('"');
                if (!inband.get(1).isEmpty()) {
                    text.append(" value=\"").append(escape(inband.get(1))).append('"');
                }
                text.append("/>\n");
            }
        }
        if (head.member.kind() != Rendition.Kind.VARIANT) {
            text.append("      <Label>").append(escape(head.member.label())).append("</Label>\n");
        }
        var references = presentation.options.partMicros().isPresent()
                && presentation.options.presentation() != PackagingOptions.Presentation.ON_DEMAND;
        var shared = references && oneTimescale(members);
        if (shared) {
            producerReferenceTime(text, "      ", presentation, timescale(head.stream),
                    referenceId(presentation, period, ids.size(), id, null), period);
        }
        if (head.role == Presentation.Role.VIDEO) {
            captions(text, head.member.rendition.closedCaptions());
        }
        var dispositions = head.member.dispositions;
        if (head.member.kind() == Rendition.Kind.AUDIO && (dispositions.contains(TrackDisposition.VISUAL_IMPAIRED)
                || dispositions.contains(TrackDisposition.DESCRIPTIONS))) {
            text.append("      <Accessibility schemeIdUri=\"urn:tva:metadata:cs:AudioPurposeCS:2007\" value=\"1\"/>\n");
        }
        for (var role : roles(presentation, head)) {
            text.append("      <Role schemeIdUri=\"urn:mpeg:dash:role:2011\" value=\"").append(role).append("\"/>\n");
        }
        for (var output : members) {
            representation(text, presentation, output, period, ranges.get(output), references && !shared
                    ? referenceId(presentation, period, ids.size(), id, output) : -1);
        }
        text.append("    </AdaptationSet>\n");
    }

    /**
     * Returns the identifier of the {@code ProducerReferenceTime} a low-latency manifest's {@code Latency} names, in
     * the first period listed: that of the cue reference's set when its representations share a timescale, else of
     * the first such set listed there, else of the representation of least bandwidth of the cue reference's set or of
     * the first set listed, which a player reads a reference of the set in the timescale of.
     *
     * @param presentation the packaged presentation, its options and streams
     * @param sets the streams of each adaptation set, by key
     * @param ids the identifier of each adaptation set, by key
     * @param periods the periods the manifest lists
     * @return the identifier, or -1 when the manifest lists no period
     */
    private static long latencyReference(Presentation presentation, Map<String, List<Presentation.Output>> sets,
                                         Map<String, Integer> ids, List<Period> periods) {
        if (periods.isEmpty()) {
            return -1;
        }
        var period = periods.getFirst();
        var next = periods.size() > 1 ? periods.get(1) : null;
        var shared = -1L;
        var own = -1L;
        for (var entry : sets.entrySet()) {
            var listed = new ArrayList<Presentation.Output>();
            for (var output : entry.getValue()) {
                var range = range(presentation, output, period, next);
                if (range[1] > range[0]) {
                    listed.add(output);
                }
            }
            if (listed.isEmpty()) {
                continue;
            }
            var cue = listed.contains(presentation.cueReference);
            var set = ids.get(entry.getKey());
            if (oneTimescale(listed)) {
                // a reference of a set applies in one timescale, which every player reads it in
                if (cue) {
                    return referenceId(presentation, period, ids.size(), set, null);
                }
                if (shared < 0) {
                    shared = referenceId(presentation, period, ids.size(), set, null);
                }
            } else if (cue || own < 0) {
                var least = listed.getFirst();
                for (var output : listed) {
                    if (Math.max(1, output.stream.peakBandwidth()) < Math.max(1, least.stream.peakBandwidth())) {
                        least = output;
                    }
                }
                own = referenceId(presentation, period, ids.size(), set, least);
            }
        }
        return shared >= 0 ? shared : own;
    }

    /**
     * Returns the identifier of a {@code ProducerReferenceTime} of a period, unique in the manifest and the same in
     * every version of it: that of an adaptation set, or of one representation of a set whose representations count
     * time in different timescales.
     *
     * @param presentation the packaged presentation, its options and streams
     * @param period the period that lists the set
     * @param sets the number of adaptation sets
     * @param set the identifier of the adaptation set
     * @param output the stream of the representation, or {@code null} for the set
     * @return the identifier
     */
    private static long referenceId(Presentation presentation, Period period, int sets, int set,
                                    Presentation.Output output) {
        var each = sets + presentation.outputs.size();
        return (long) (period.boundary() + 1) * each + (output == null ? set
                : sets + presentation.outputs.indexOf(output));
    }

    /**
     * {@return whether the representations of a set count time in one timescale, and so share one
     * {@code presentationTimeOffset}}
     *
     * @param members the streams of the set the period lists
     */
    private static boolean oneTimescale(List<Presentation.Output> members) {
        var timescale = timescale(members.getFirst().stream);
        for (var output : members) {
            if (timescale(output.stream) != timescale) {
                return false;
            }
        }
        return true;
    }

    /**
     * Writes a {@code ProducerReferenceTime} of a low-latency manifest (ISO/IEC 23009-1 clause 5.12, DASH-IF IOP
     * low-latency modes clause 9.X.4.3): the {@code presentationTimeOffset} of the period's start, produced at the
     * {@code availabilityStartTime} plus that start, on the manifest's first {@code UTCTiming}, which it carries.
     *
     * @param text the manifest being written
     * @param indent the indentation of the element
     * @param presentation the packaged presentation, its options and streams
     * @param timescale the timescale of the representations it applies to
     * @param id the identifier of the reference
     * @param period the period that lists it
     */
    private static void producerReferenceTime(StringBuilder text, String indent, Presentation presentation,
                                              long timescale, long id, Period period) {
        var start = period.startMicros();
        text.append(indent).append("<ProducerReferenceTime id=\"").append(id)
                .append("\" type=\"encoder\" wallClockTime=\"").append(TIME.format(at(presentation.start, start)))
                .append("\" presentationTime=\"").append(ticks(start, timescale)).append("\">\n").append(indent)
                .append("  ");
        var sources = presentation.options.timeSources();
        utcTiming(text, sources.isEmpty() ? null : sources.getFirst(), TIME.format(presentation.published));
        text.append(indent).append("</ProducerReferenceTime>\n");
    }

    /**
     * Writes a {@code UTCTiming} of a dynamic manifest: a time source, or else the time the manifest was published
     * at, in the manifest ({@code urn:mpeg:dash:utc:direct:2014}).
     *
     * @param text the manifest being written
     * @param source the time source, or {@code null} for the publish time
     * @param publish the publish time, as an {@code xs:dateTime}
     */
    private static void utcTiming(StringBuilder text, TimeSource source, String publish) {
        text.append("<UTCTiming schemeIdUri=\"")
                .append(source == null ? "urn:mpeg:dash:utc:direct:2014" : source.scheme().schemeIdUri())
                .append("\" value=\"").append(source == null ? publish : escape(source.uri())).append("\"/>\n");
    }

    /**
     * Returns the adaptation set of a stream: video by codec, the audio of variants by codec and language, audio
     * and text renditions by codec, language, label and roles, and trick play by the set of its video.
     *
     * @param output the stream
     * @param keys the sets of the streams before it
     * @return the key of its adaptation set
     */
    private static String setKey(Presentation.Output output, Map<Presentation.Output, String> keys) {
        var track = output.stream.tracks.getFirst();
        var member = output.member;
        return switch (output.role) {
            case VIDEO -> "video|" + track.codec() + "|" + member.rendition.closedCaptions();
            case TRICK -> "trick|" + keys.getOrDefault(output.main, "video|" + track.codec());
            case AUDIO -> member.kind() == Rendition.Kind.VARIANT
                    ? "audio|" + track.codec() + "|" + track.language().orElse("")
                    : "rendition|" + track.codec() + "|" + member.language() + "|" + member.label() + "|"
                    + member.dispositions;
            case TEXT -> "text|" + track.codec() + "|" + member.language() + "|" + member.label() + "|"
                    + member.rendition.isForced() + "|" + member.dispositions;
            default -> throw new IllegalArgumentException(output.role.name());
        };
    }

    /**
     * Returns the values of the DASH role scheme ({@code urn:mpeg:dash:role:2011}) of an adaptation set.
     *
     * @param presentation the packaged presentation, its options and streams
     * @param output the first stream of the set
     * @return the roles: {@code main} or {@code alternate} for audio renditions, with {@code commentary},
     * {@code dub} and {@code description} from their dispositions, and {@code subtitle},
     * {@code forced-subtitle} or {@code caption} for text
     */
    private static List<String> roles(Presentation presentation, Presentation.Output output) {
        var roles = new ArrayList<String>();
        var member = output.member;
        var dispositions = member.dispositions;
        if (output.role == Presentation.Role.TEXT) {
            roles.add(member.rendition.isForced() ? "forced-subtitle"
                    : dispositions.contains(TrackDisposition.HEARING_IMPAIRED)
                    || dispositions.contains(TrackDisposition.CAPTIONS) ? "caption" : "subtitle");
            return roles;
        }
        if (output.role != Presentation.Role.AUDIO || member.kind() != Rendition.Kind.AUDIO) {
            return roles;
        }
        var codec = output.stream.codecString();
        Presentation.Member chosen = null;
        for (var candidate : presentation.outputs) {
            if (candidate.role == Presentation.Role.AUDIO && candidate.member.kind() == Rendition.Kind.AUDIO
                    && candidate.stream.codecString().equals(codec)
                    && (chosen == null || candidate.member.rendition.isDefault() && !chosen.rendition.isDefault())) {
                chosen = candidate.member;
            }
        }
        roles.add(chosen == member ? "main" : "alternate");
        if (dispositions.contains(TrackDisposition.COMMENTARY)) {
            roles.add("commentary");
        }
        if (dispositions.contains(TrackDisposition.DUB)) {
            roles.add("dub");
        }
        if (dispositions.contains(TrackDisposition.VISUAL_IMPAIRED) || dispositions.contains(TrackDisposition.DESCRIPTIONS)) {
            roles.add("description");
        }
        return roles;
    }

    /**
     * Returns the Dolby Vision layer a stream's video supplements its base layer with, in the form of
     * {@link CodecStrings#supplemental}.
     *
     * @param stream the stream whose video is described
     * @return the codec string and brand, or {@code null} when the stream has no such layer
     */
    private static String supplemental(SegmentedStream stream) {
        var video = stream.video();
        return video == null ? null : CodecStrings.supplemental(video);
    }

    /**
     * Writes one {@code Representation}.
     *
     * @param text the manifest being written
     * @param presentation the packaged presentation, its options and streams
     * @param output the stream the representation describes
     * @param period the period that lists it
     * @param range the index of the first segment the period lists and the index past the last
     * @param reference the identifier of the representation's {@code ProducerReferenceTime}, or -1 for none
     */
    private static void representation(StringBuilder text, Presentation presentation, Presentation.Output output,
                                       Period period, int[] range, long reference) {
        var stream = output.stream;
        var track = stream.tracks.getFirst();
        text.append("      <Representation id=\"").append(escape(stream.name)).append("\" bandwidth=\"")
                .append(Math.max(1, stream.peakBandwidth())).append("\" codecs=\"").append(escape(stream.codecString()))
                .append('"');
        var supplemental = supplemental(stream);
        if (supplemental != null) {
            // ANSI/SCTE 214-1 names the codec string and the compatibility brand of the base layer apart
            var slash = supplemental.indexOf('/');
            text.append(" scte214:supplementalCodecs=\"")
                    .append(escape(slash < 0 ? supplemental : supplemental.substring(0, slash))).append('"');
            if (slash >= 0) {
                text.append(" scte214:supplementalProfiles=\"").append(escape(supplemental.substring(slash + 1)))
                        .append('"');
            }
        }
        if (track instanceof VideoTrack video) {
            if (video.width() > 0 && video.height() > 0) {
                text.append(" width=\"").append(video.width()).append("\" height=\"").append(video.height()).append('"');
            }
            if (output.role != Presentation.Role.TRICK) {
                video.frameRate().ifPresent(rate -> text.append(" frameRate=\"").append(rate.reduce().numerator())
                        .append('/').append(rate.reduce().denominator()).append('"'));
            }
        }
        if (track instanceof AudioTrack audio && audio.sampleRate() > 0) {
            text.append(" audioSamplingRate=\"").append(audio.sampleRate()).append('"');
        }
        if (output.role == Presentation.Role.TRICK) {
            text.append(" maxPlayoutRate=\"").append(maxPlayoutRate(output)).append("\" codingDependency=\"false\"");
        }
        text.append(">\n");
        if (track instanceof AudioTrack audio && audio.layout().isPresent()) {
            text.append("        <AudioChannelConfiguration schemeIdUri=\"urn:mpeg:dash:23003:3:audio_channel_configuration:2011\"")
                    .append(" value=\"").append(audio.layout().get().channels()).append("\"/>\n");
        }
        var timescale = timescale(stream);
        if (reference >= 0) {
            producerReferenceTime(text, "        ", presentation, timescale, reference, period);
        }
        var ranged = stream.init != null && stream.init.ranged();
        var first = range[0];
        var end = range[1];
        var offset = ticks(period.startMicros(), timescale);
        if (stream.isIndexed()) {
            text.append("        <BaseURL>").append(escape(stream.init.uri())).append("</BaseURL>\n");
            text.append("        <SegmentBase timescale=\"").append(timescale).append("\" indexRange=\"")
                    .append(stream.indexOffset).append('-').append(stream.indexOffset + stream.indexSize - 1)
                    .append("\" indexRangeExact=\"true\">\n");
            text.append("          <Initialization range=\"").append(stream.init.offset()).append('-')
                    .append(stream.init.offset() + stream.init.size() - 1).append("\"/>\n");
            text.append("        </SegmentBase>\n");
        } else if (ranged) {
            text.append("        <SegmentList timescale=\"").append(timescale).append('"');
            availability(text, presentation, stream);
            if (offset > 0) {
                text.append(" presentationTimeOffset=\"").append(offset).append('"');
            }
            if (first > 0) {
                text.append(" startNumber=\"").append(first + 1).append('"');
            }
            text.append(">\n");
            text.append("          <Initialization sourceURL=\"").append(escape(stream.init.uri())).append("\" range=\"")
                    .append(stream.init.offset()).append('-').append(stream.init.offset() + stream.init.size() - 1)
                    .append("\"/>\n");
            timeline(text, stream, timescale, "          ", first, end);
            for (var index = first; index < end; index++) {
                var segment = stream.segments.get(index);
                text.append("          <SegmentURL media=\"").append(escape(segment.uri())).append("\" mediaRange=\"")
                        .append(segment.offset()).append('-').append(segment.offset() + segment.size() - 1).append("\"/>\n");
            }
            text.append("        </SegmentList>\n");
        } else {
            text.append("        <SegmentTemplate timescale=\"").append(timescale).append('"');
            availability(text, presentation, stream);
            if (offset > 0) {
                text.append(" presentationTimeOffset=\"").append(offset).append('"');
            }
            text.append(" initialization=\"").append(escape(stream.initName())).append("\" media=\"")
                    .append(escape(stream.name)).append("_$Number%05d$").append(stream.extension())
                    .append("\" startNumber=\"").append(first + 1).append("\">\n");
            timeline(text, stream, timescale, "          ", first, end);
            text.append("        </SegmentTemplate>\n");
        }
        text.append("      </Representation>\n");
    }

    /**
     * Writes the availability attributes of the segments of a low-latency stream while the presentation grows: an
     * {@code availabilityTimeOffset} of the segment duration less one part, since the first part of a segment is
     * available once written, and {@code availabilityTimeComplete="false"}, since a segment is then still growing.
     *
     * @param text the manifest being written
     * @param presentation the packaged presentation, its options and streams
     * @param stream the segmented stream whose availability is described
     */
    private static void availability(StringBuilder text, Presentation presentation, SegmentedStream stream) {
        if (!stream.isLowLatency() || presentation.ended) {
            return;
        }
        var options = presentation.options;
        text.append(" availabilityTimeOffset=\"").append(seconds(options.segmentMicros()
                - options.partMicros().getAsLong(), 6)).append("\" availabilityTimeComplete=\"false\"");
    }

    /**
     * Writes the {@code Accessibility} descriptors of the closed-caption services of a video adaptation set (ANSI/SCTE
     * 214-1 clause 7.2.3): CEA-608 channels as {@code CC1=eng;CC3=spa}, CEA-708 services as
     * {@code 1=lang:eng;2=lang:spa}, each language as its ISO 639-2 code.
     *
     * @param text the manifest being written
     * @param services the services, in order
     */
    private static void captions(StringBuilder text, List<ClosedCaptionService> services) {
        for (var standard : ClosedCaptionService.Standard.values()) {
            var values = new ArrayList<String>();
            for (var service : services) {
                if (service.standard() != standard) {
                    continue;
                }
                var code = service.language().map(language -> Languages.codeOfTag(languageTag(language)))
                        .orElse(null);
                if (standard == ClosedCaptionService.Standard.CEA_608) {
                    values.add(service.instreamId() + (code == null ? "" : "=" + code));
                } else {
                    values.add(service.number() + (code == null ? "" : "=lang:" + code));
                }
            }
            if (!values.isEmpty()) {
                text.append("      <Accessibility schemeIdUri=\"urn:scte:dash:cc:")
                        .append(standard == ClosedCaptionService.Standard.CEA_608 ? "cea-608" : "cea-708")
                        .append(":2015\" value=\"").append(escape(String.join(";", values))).append("\"/>\n");
            }
        }
    }

    /**
     * {@return whether a stream is WebM segments, whose clusters are timed in milliseconds}
     *
     * @param stream the segmented stream
     */
    private static boolean isWebm(SegmentedStream stream) {
        return stream.extension().equals(".webm");
    }

    /**
     * Returns the highest playout rate of a trick-play stream: the average number of frames of its video per key
     * frame, at least one.
     *
     * @param output the trick-play stream
     * @return the rate
     */
    private static long maxPlayoutRate(Presentation.Output output) {
        var main = output.main;
        if (main == null || output.samples == 0) {
            return 1;
        }
        return Math.max(1, Math.round((double) main.samples / output.samples));
    }

    /**
     * Writes a {@code SegmentTimeline}, merging runs of equal durations with {@code r}.
     *
     * @param text the manifest being written
     * @param stream the segmented stream whose segments are listed
     * @param timescale the ticks per second of the timeline
     * @param indent the indentation of the element
     * @param from the index of the first segment listed
     * @param to the index past the last segment listed
     */
    private static void timeline(StringBuilder text, SegmentedStream stream, long timescale, String indent, int from,
                                 int to) {
        text.append(indent).append("<SegmentTimeline>\n");
        var segments = stream.segments;
        var starts = new long[segments.size() + 1];
        for (var index = 0; index < segments.size(); index++) {
            starts[index] = ticks(segments.get(index).startMicros(), timescale);
        }
        if (!segments.isEmpty()) {
            var last = segments.getLast();
            starts[segments.size()] = ticks(last.startMicros() + last.durationMicros(), timescale);
        }
        var index = from;
        while (index < to) {
            var duration = Math.max(1, starts[index + 1] - starts[index]);
            var repeat = 0;
            while (index + repeat + 1 < to
                    && starts[index + repeat + 2] - starts[index + repeat + 1] == duration) {
                repeat++;
            }
            text.append(indent).append("  <S t=\"").append(starts[index]).append("\" d=\"").append(duration).append('"');
            if (repeat > 0) {
                text.append(" r=\"").append(repeat).append('"');
            }
            text.append("/>\n");
            index += repeat + 1;
        }
        text.append(indent).append("</SegmentTimeline>\n");
    }

    /**
     * Returns the timescale of a representation: the track's, when its time base is one tick of
     * a whole rate, and 90 kHz otherwise.
     *
     * @param timeBase the track time base
     * @return the timescale
     */
    private static long timescaleOf(Rational timeBase) {
        var reduced = timeBase.reduce();
        return reduced.numerator() == 1 && reduced.denominator() <= Integer.MAX_VALUE ? reduced.denominator() : 90_000;
    }

    /**
     * {@return the timescale of a stream's representation: milliseconds for WebM, else its track's time base}
     *
     * @param stream the segmented stream
     */
    private static long timescale(SegmentedStream stream) {
        return isWebm(stream) ? WebmSegmentMuxer.TIMESCALE : timescaleOf(stream.tracks.getFirst().timeBase());
    }

    /**
     * Converts microseconds to timescale ticks, rounding to nearest.
     *
     * @param micros the time
     * @param timescale the ticks per second
     * @return the ticks
     */
    private static long ticks(long micros, long timescale) {
        return Rational.MICROSECONDS.rescale(micros, Rational.timeBaseOf(timescale));
    }

    /**
     * Formats a duration as an ISO 8601 duration in seconds.
     *
     * @param micros the duration
     * @return the duration, for example {@code PT6.006S}
     */
    private static String duration(long micros) {
        return "PT" + seconds(micros, 3) + "S";
    }

    /**
     * Formats a duration as an ISO 8601 duration in seconds, to the microsecond, as a period start that the
     * presentation time offsets of its representations must match.
     *
     * @param micros the duration
     * @return the duration, for example {@code PT6.006006S}, or {@code PT0S}
     */
    private static String preciseDuration(long micros) {
        return micros == 0 ? "PT0S" : "PT" + seconds(micros, 6) + "S";
    }

    /**
     * Formats microseconds as decimal seconds.
     *
     * @param micros the time
     * @param decimals the number of decimals
     * @return the seconds
     */
    private static String seconds(long micros, int decimals) {
        return String.format(Locale.ROOT, "%." + decimals + "f", micros / 1_000_000.0);
    }

    /**
     * Escapes the XML special characters of an attribute value or character data.
     *
     * @param value the raw value
     * @return the escaped value
     */
    private static String escape(String value) {
        Objects.requireNonNull(value, "value");
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}

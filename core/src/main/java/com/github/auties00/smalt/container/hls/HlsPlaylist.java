package com.github.auties00.smalt.container.hls;

import com.github.auties00.smalt.container.internal.Uris;
import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.limits.LimitChecks;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Parses HLS playlists (RFC 8216 clause 4 and its revision draft-pantos-hls-rfc8216bis): the variants, renditions,
 * session keys and start of a master playlist, and the segments of a media playlist with their byte ranges,
 * initialization sections and keys, its partial segments and preload hint, its server control, start and date
 * ranges. Variables ({@code EXT-X-DEFINE}) are substituted by {@link #define(List, String, Map, MediaLimits)}
 * before a playlist is parsed.
 */
final class HlsPlaylist {
    /**
     * The forms of an {@code EXT-X-PROGRAM-DATE-TIME}: an ISO 8601 offset date and time, and the same with an offset
     * without a colon ({@code +0100}), which servers also write.
     */
    private static final List<DateTimeFormatter> DATE_FORMATS = List.of(DateTimeFormatter.ISO_OFFSET_DATE_TIME,
            new DateTimeFormatterBuilder().append(DateTimeFormatter.ISO_LOCAL_DATE_TIME).appendOffset("+HHmm", "Z")
                    .toFormatter(Locale.ROOT));

    /**
     * The name of a variable (rfc8216bis clause 4.4.2.3): letters, digits, hyphens and underscores.
     */
    private static final Pattern VARIABLE_NAME = Pattern.compile("[A-Za-z0-9_-]+");

    /**
     * The tags whose value is not an attribute list, in which no variable is substituted.
     */
    private static final Set<String> PLAIN_TAGS = Set.of("#EXT-X-VERSION", "#EXT-X-TARGETDURATION",
            "#EXT-X-MEDIA-SEQUENCE", "#EXT-X-DISCONTINUITY-SEQUENCE", "#EXT-X-PROGRAM-DATE-TIME",
            "#EXT-X-PLAYLIST-TYPE", "#EXT-X-BYTERANGE", "#EXT-X-BITRATE", "#EXT-X-DEFINE");

    private HlsPlaylist() {
        throw new AssertionError();
    }

    /**
     * A rendition of a master playlist ({@code EXT-X-MEDIA}).
     *
     * @param type the {@code TYPE}
     * @param uri the media playlist, resolved against the master playlist, or {@code null} for a rendition carried
     * by the variants
     * @param attributes the attributes, unquoted
     */
    record Media(String type, String uri, Map<String, String> attributes) {
    }

    /**
     * A variant stream of a master playlist ({@code EXT-X-STREAM-INF}).
     *
     * @param uri the media playlist, resolved against the master playlist
     * @param attributes the attributes, unquoted
     */
    record Variant(String uri, Map<String, String> attributes) {
    }

    /**
     * Where a playlist asks playback to start ({@code EXT-X-START}).
     *
     * @param offsetMicros the {@code TIME-OFFSET}: from the start of the playlist when positive or zero, from its
     * end when negative
     * @param precise whether {@code PRECISE=YES}: playback starts at the offset itself rather than at the start of
     * the segment that holds it
     */
    record Start(long offsetMicros, boolean precise) {
    }

    /**
     * A master playlist.
     *
     * @param variants the variant streams, in order, repeats of a media playlist included
     * @param media the renditions, in order
     * @param sessionKeys the keys of its {@code EXT-X-SESSION-KEY} tags, in order
     * @param start its {@code EXT-X-START}, or {@code null}
     * @param variables the variables it defines, by name, which its media playlists may import
     */
    record Master(List<Variant> variants, List<Media> media, List<Key> sessionKeys, Start start,
                  Map<String, String> variables) {
        /**
         * {@return the media playlists of the variant streams, without repeats, in order}
         */
        List<String> variantUris() {
            var uris = new ArrayList<String>();
            for (var variant : variants) {
                if (!uris.contains(variant.uri())) {
                    uris.add(variant.uri());
                }
            }
            return uris;
        }
    }

    /**
     * An initialization section ({@code EXT-X-MAP}).
     *
     * @param uri the file, resolved
     * @param offset the offset of its byte range
     * @param length the length of its byte range, or -1 for the whole file
     */
    record Section(String uri, long offset, long length) {
    }

    /**
     * The encryption of segments ({@code EXT-X-KEY}).
     *
     * @param method the {@code METHOD}
     * @param uri the key, resolved, or {@code null}
     * @param iv the 16-byte initialization vector, or {@code null} for the media sequence number
     * @param format the {@code KEYFORMAT}, {@code identity} when absent
     */
    record Key(String method, String uri, byte[] iv, String format) {
    }

    /**
     * A media segment.
     *
     * @param uri the file, resolved
     * @param offset the offset of its byte range
     * @param length the length of its byte range, or -1 for the whole file
     * @param durationMicros the {@code EXTINF} duration
     * @param section the initialization section in force, or {@code null}
     * @param key the encryption in force, the {@code identity} key when several key formats apply, or
     * {@code null} for clear segments
     * @param sequence the media sequence number
     * @param discontinuity the discontinuity sequence number: the {@code EXT-X-DISCONTINUITY-SEQUENCE} plus the
     * {@code EXT-X-DISCONTINUITY} tags before the segment
     * @param positionMicros the time of the segment on the playlist's timeline: the {@code EXTINF} durations of the
     * segments before it, gaps included
     * @param dateMicros the {@code EXT-X-PROGRAM-DATE-TIME} of the segment's first sample in microseconds since the
     * epoch, given by a tag before it or by the last such tag and the durations since, or {@link #NO_DATE}
     */
    record Segment(String uri, long offset, long length, long durationMicros, Section section, Key key,
                   long sequence, long discontinuity, long positionMicros, long dateMicros) {
        /**
         * The date of a segment that no {@code EXT-X-PROGRAM-DATE-TIME} dates.
         */
        static final long NO_DATE = Long.MIN_VALUE;
    }

    /**
     * A partial segment ({@code EXT-X-PART}, rfc8216bis clause 4.4.4.9), or the part a preload hint announces.
     *
     * @param segment the part as a segment: its file and byte range, its duration, the initialization section, key,
     * discontinuity sequence number and media sequence number of its parent segment, its time on the playlist's
     * timeline and its date
     * @param index the index of the part in its parent segment, from zero
     * @param independent whether {@code INDEPENDENT=YES}: the part starts with an independent frame
     * @param parentPositionMicros the time of its parent segment on the playlist's timeline
     */
    record Part(Segment segment, int index, boolean independent, long parentPositionMicros) {
    }

    /**
     * The server control of a media playlist ({@code EXT-X-SERVER-CONTROL}, rfc8216bis clause 4.4.3.8).
     *
     * @param canBlockReload whether the server holds a playlist request with delivery directives until the playlist
     * holds the segment or part they name
     * @param holdBackMicros the {@code HOLD-BACK}: how close to the end of the playlist playback may start, or -1
     * for three target durations
     * @param partHoldBackMicros the {@code PART-HOLD-BACK} of a playlist with partial segments, or -1
     */
    record ServerControl(boolean canBlockReload, long holdBackMicros, long partHoldBackMicros) {
        /**
         * The server control of a playlist without the tag.
         */
        static final ServerControl NONE = new ServerControl(false, -1, -1);
    }

    /**
     * A date range ({@code EXT-X-DATERANGE}, RFC 8216 clause 4.3.2.7) of a media playlist.
     *
     * @param attributes its attributes, unquoted
     * @param startDateMicros its {@code START-DATE} in microseconds since the epoch, or {@link Segment#NO_DATE} for a
     * tag without one in the form {@link #date(String)} reads, such as a later tag of the range that adds its end
     * @param positionMicros where its start falls on the playlist's timeline (the {@code EXTINF} durations from the
     * first segment the playlist lists), measured from the last dated segment that starts at or before it, or else the
     * first dated segment; {@link Segment#NO_DATE} when the playlist dates no segment or the tag has no start date
     */
    record DateRange(Map<String, String> attributes, long startDateMicros, long positionMicros) {
    }

    /**
     * A media playlist.
     *
     * @param segments the segments, without the gaps
     * @param iFramesOnly whether each segment is one I-frame
     * @param ended whether the playlist holds {@code EXT-X-ENDLIST} or is of {@code EXT-X-PLAYLIST-TYPE:VOD}: it will
     * not change
     * @param targetMicros the {@code EXT-X-TARGETDURATION}, or 0 without one
     * @param partTargetMicros the {@code PART-TARGET} of its {@code EXT-X-PART-INF}, or 0 without one
     * @param control its server control
     * @param start its {@code EXT-X-START}, or {@code null}
     * @param parts the partial segments, without the gaps, in order: those of listed segments, then those of the
     * segment being made, whose media sequence number is {@code nextSequence}
     * @param hint the part an {@code EXT-X-PRELOAD-HINT} of {@code TYPE=PART} announces, or {@code null}
     * @param dateRanges the valid date ranges, in order
     * @param nextSequence the media sequence number after the last segment listed
     * @param endMicros the time on the playlist's timeline after the last segment and part listed
     */
    record MediaPlaylist(List<Segment> segments, boolean iFramesOnly, boolean ended, long targetMicros,
                         long partTargetMicros, ServerControl control, Start start, List<Part> parts, Part hint,
                         List<DateRange> dateRanges, long nextSequence, long endMicros) {
    }

    /**
     * Playlist lines with their variables substituted.
     *
     * @param lines the lines of the playlist, each reference replaced by its value
     * @param variables the variables the playlist defines, by name
     */
    record Defined(List<String> lines, Map<String, String> variables) {
    }

    /**
     * Returns whether playlist text is a master playlist.
     *
     * @param lines the playlist lines
     * @return {@code true} when it has a variant or a rendition tag
     */
    static boolean isMaster(List<String> lines) {
        for (var line : lines) {
            if (line.startsWith("#EXT-X-STREAM-INF:") || line.startsWith("#EXT-X-MEDIA:")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Splits playlist text into its lines.
     *
     * @param text the text, a byte order mark removed
     * @param limits bounds the entries of the playlist
     * @return the lines without their line ends and trailing blanks
     * @throws MediaException.Malformed if the first line is not {@code #EXTM3U}
     * @throws MediaException.LimitExceeded if the playlist has too many lines
     */
    static List<String> lines(String text, MediaLimits limits) throws MediaException.Malformed,
            MediaException.LimitExceeded {
        var lines = new ArrayList<String>();
        var start = 0;
        while (start <= text.length()) {
            var end = text.indexOf('\n', start);
            if (end < 0) {
                end = text.length();
            }
            var line = text.substring(start, end).stripTrailing();
            lines.add(line);
            LimitChecks.checkEntries(limits, lines.size(), "lines of an HLS playlist");
            start = end + 1;
        }
        if (lines.isEmpty() || !lines.getFirst().equals("#EXTM3U")) {
            throw new MediaException.Malformed("not an HLS playlist: the first line is not #EXTM3U");
        }
        return lines;
    }

    /**
     * Parses a master playlist.
     *
     * @param lines the playlist lines, its variables substituted
     * @param base the location of the playlist, against which its URIs resolve
     * @param variables the variables it defines
     * @return the playlist
     * @throws MediaException.Malformed if a tag is malformed
     * @throws MediaException.Unsupported.Feature if a session key has a method other than {@code AES-128},
     * {@code SAMPLE-AES} or {@code SAMPLE-AES-CTR}
     */
    static Master master(List<String> lines, String base, Map<String, String> variables)
            throws MediaException.Malformed, MediaException.Unsupported.Feature {
        var variants = new ArrayList<Variant>();
        var media = new ArrayList<Media>();
        var sessionKeys = new ArrayList<Key>();
        Start start = null;
        for (var index = 0; index < lines.size(); index++) {
            var line = lines.get(index);
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                var next = index + 1;
                while (next < lines.size() && (lines.get(next).isBlank() || lines.get(next).startsWith("#")
                        && !lines.get(next).startsWith("#EXT"))) {
                    next++;
                }
                if (next >= lines.size() || lines.get(next).startsWith("#")) {
                    throw new MediaException.Malformed("an EXT-X-STREAM-INF without a URI");
                }
                variants.add(new Variant(resolve(base, lines.get(next).strip()),
                        attributes(line.substring("#EXT-X-STREAM-INF:".length()))));
            } else if (line.startsWith("#EXT-X-MEDIA:")) {
                var attributes = attributes(line.substring("#EXT-X-MEDIA:".length()));
                var type = attributes.get("TYPE");
                if (type == null) {
                    throw new MediaException.Malformed("an EXT-X-MEDIA without a TYPE");
                }
                var uri = attributes.get("URI");
                media.add(new Media(type, uri == null ? null : resolve(base, uri), attributes));
            } else if (line.startsWith("#EXT-X-SESSION-KEY:")) {
                var key = key(attributes(line.substring("#EXT-X-SESSION-KEY:".length())), base);
                if (key == null) {
                    throw new MediaException.Malformed("an EXT-X-SESSION-KEY of METHOD=NONE");
                }
                sessionKeys.add(key);
            } else if (line.startsWith("#EXT-X-START:")) {
                start = start(line.substring("#EXT-X-START:".length()));
            }
        }
        return new Master(variants, media, sessionKeys, start, variables);
    }

    /**
     * Substitutes the variables of a playlist (rfc8216bis clause 4.3): each {@code EXT-X-DEFINE} defines a variable
     * by its {@code NAME} and {@code VALUE}, imports one the master playlist defines ({@code IMPORT}, in a media
     * playlist), or takes the value of a query parameter of the playlist's URI ({@code QUERYPARAM}); a reference
     * {@code {$name}} after it is replaced by the value in the URI lines and in the quoted-string and
     * hexadecimal-sequence attribute values of the tags.
     *
     * @param lines the playlist lines
     * @param uri the location of the playlist, whose query {@code QUERYPARAM} reads; empty when unknown
     * @param imported the variables of the master playlist, or {@code null} when the playlist is the master playlist
     * @param limits bounds the entries of the playlist
     * @return the substituted lines and the variables
     * @throws MediaException.Malformed if a definition is malformed or repeated, or a reference names no variable
     * defined before it
     * @throws MediaException.LimitExceeded if the playlist defines too many variables
     */
    static Defined define(List<String> lines, String uri, Map<String, String> imported, MediaLimits limits)
            throws MediaException.Malformed, MediaException.LimitExceeded {
        var defines = false;
        for (var line : lines) {
            if (line.startsWith("#EXT-X-DEFINE:") || line.contains("{$")) {
                defines = true;
                break;
            }
        }
        if (!defines) {
            return new Defined(lines, Map.of());
        }
        var variables = new LinkedHashMap<String, String>();
        var result = new ArrayList<String>(lines.size());
        for (var line : lines) {
            if (line.startsWith("#EXT-X-DEFINE:")) {
                define(attributes(line.substring("#EXT-X-DEFINE:".length())), uri, imported, variables, limits);
                result.add(line);
            } else if (line.isBlank() || line.startsWith("#") && !line.startsWith("#EXT")) {
                result.add(line);
            } else if (!line.startsWith("#")) {
                result.add(substitute(line, variables));
            } else {
                var colon = line.indexOf(':');
                if (colon < 0 || !line.startsWith("#EXT-X-") || PLAIN_TAGS.contains(line.substring(0, colon))) {
                    result.add(line);
                } else {
                    result.add(line.substring(0, colon + 1) + substituteAttributes(line.substring(colon + 1),
                            variables));
                }
            }
        }
        return new Defined(result, variables);
    }

    /**
     * Adds the variable of one {@code EXT-X-DEFINE}.
     *
     * @param attributes its attributes
     * @param uri the location of the playlist
     * @param imported the variables of the master playlist, or {@code null} in the master playlist
     * @param variables the variables defined so far, which receive it
     * @param limits bounds the variables defined
     */
    private static void define(Map<String, String> attributes, String uri, Map<String, String> imported,
                               Map<String, String> variables, MediaLimits limits) throws MediaException.Malformed,
            MediaException.LimitExceeded {
        var forms = (attributes.containsKey("NAME") ? 1 : 0) + (attributes.containsKey("IMPORT") ? 1 : 0)
                + (attributes.containsKey("QUERYPARAM") ? 1 : 0);
        if (forms != 1) {
            throw new MediaException.Malformed("an EXT-X-DEFINE without exactly one of NAME, IMPORT and QUERYPARAM");
        }
        String name;
        String value;
        if (attributes.containsKey("NAME")) {
            name = attributes.get("NAME");
            value = attributes.get("VALUE");
            if (value == null) {
                throw new MediaException.Malformed("an EXT-X-DEFINE NAME without a VALUE");
            }
        } else if (attributes.containsKey("IMPORT")) {
            name = attributes.get("IMPORT");
            if (imported == null) {
                throw new MediaException.Malformed("an EXT-X-DEFINE IMPORT in a master playlist");
            }
            value = imported.get(name);
            if (value == null) {
                throw new MediaException.Malformed("an EXT-X-DEFINE IMPORT of " + name + ", which the master "
                        + "playlist does not define");
            }
        } else {
            name = attributes.get("QUERYPARAM");
            value = queryParameter(uri, name);
            if (value == null) {
                throw new MediaException.Malformed("an EXT-X-DEFINE QUERYPARAM of " + name + ", which the playlist "
                        + "URI does not hold");
            }
        }
        if (!VARIABLE_NAME.matcher(name).matches()) {
            throw new MediaException.Malformed("an EXT-X-DEFINE of the invalid name " + name);
        }
        if (value.indexOf('"') >= 0 || value.indexOf('\n') >= 0) {
            throw new MediaException.Malformed("an EXT-X-DEFINE value with a quote or a line break");
        }
        if (variables.putIfAbsent(name, value) != null) {
            throw new MediaException.Malformed("two EXT-X-DEFINE of " + name);
        }
        LimitChecks.checkEntries(limits, variables.size(), "variables of an HLS playlist");
    }

    /**
     * Returns the value of a query parameter of a URI, its percent-encoding decoded.
     *
     * @param uri the URI
     * @param name the parameter name
     * @return the value, empty for a parameter without one, or {@code null} when the query holds no such parameter
     */
    private static String queryParameter(String uri, String name) throws MediaException.Malformed {
        var question = uri.indexOf('?');
        if (question < 0) {
            return null;
        }
        var hash = uri.indexOf('#', question);
        var query = uri.substring(question + 1, hash < 0 ? uri.length() : hash);
        for (var pair : query.split("&")) {
            var equals = pair.indexOf('=');
            var key = equals < 0 ? pair : pair.substring(0, equals);
            if (percentDecode(key).equals(name)) {
                return equals < 0 ? "" : percentDecode(pair.substring(equals + 1));
            }
        }
        return null;
    }

    /**
     * Decodes the percent-encoded octets of URI text (RFC 3986 clause 2.1) as UTF-8.
     *
     * @param text the URI text, which may hold percent-encoded octets
     * @return the decoded text
     * @throws MediaException.Malformed if an escape is incomplete
     */
    private static String percentDecode(String text) throws MediaException.Malformed {
        if (text.indexOf('%') < 0) {
            return text;
        }
        var bytes = new ByteArrayOutputStream();
        for (var index = 0; index < text.length(); index++) {
            var character = text.charAt(index);
            if (character == '%') {
                if (index + 2 >= text.length() || Character.digit(text.charAt(index + 1), 16) < 0
                        || Character.digit(text.charAt(index + 2), 16) < 0) {
                    throw new MediaException.Malformed("an incomplete percent-encoding in " + text);
                }
                bytes.write(Character.digit(text.charAt(index + 1), 16) << 4
                        | Character.digit(text.charAt(index + 2), 16));
                index += 2;
            } else {
                bytes.writeBytes(String.valueOf(character).getBytes(StandardCharsets.UTF_8));
            }
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    /**
     * Replaces the variable references of text.
     *
     * @param text the attribute value or URI line, which may hold {@code {$name}} references
     * @param variables the variables defined so far
     * @return the text with each reference replaced
     * @throws MediaException.Malformed if a reference names an undefined variable
     */
    private static String substitute(String text, Map<String, String> variables) throws MediaException.Malformed {
        var start = text.indexOf("{$");
        if (start < 0) {
            return text;
        }
        var result = new StringBuilder();
        var position = 0;
        while (start >= 0) {
            var close = text.indexOf('}', start + 2);
            if (close < 0) {
                break;
            }
            var name = text.substring(start + 2, close);
            if (!VARIABLE_NAME.matcher(name).matches()) {
                start = text.indexOf("{$", start + 2);
                continue;
            }
            var value = variables.get(name);
            if (value == null) {
                throw new MediaException.Malformed("a reference to the undefined HLS variable " + name);
            }
            result.append(text, position, start).append(value);
            position = close + 1;
            start = text.indexOf("{$", position);
        }
        return result.append(text, position, text.length()).toString();
    }

    /**
     * Replaces the variable references of the quoted-string and hexadecimal-sequence values of an attribute list.
     *
     * @param list the attribute list
     * @param variables the variables defined so far
     * @return the list with each reference in those values replaced
     * @throws MediaException.Malformed if a reference names an undefined variable
     */
    private static String substituteAttributes(String list, Map<String, String> variables)
            throws MediaException.Malformed {
        var result = new StringBuilder(list.length());
        var position = 0;
        while (position < list.length()) {
            var equals = list.indexOf('=', position);
            if (equals < 0) {
                break;
            }
            result.append(list, position, equals + 1);
            position = equals + 1;
            if (position < list.length() && list.charAt(position) == '"') {
                var close = list.indexOf('"', position + 1);
                if (close < 0) {
                    break;
                }
                result.append('"').append(substitute(list.substring(position + 1, close), variables)).append('"');
                position = close + 1;
            } else {
                var comma = list.indexOf(',', position);
                var end = comma < 0 ? list.length() : comma;
                var value = list.substring(position, end);
                var stripped = value.strip();
                result.append(stripped.startsWith("0x") || stripped.startsWith("0X") ? substitute(value, variables)
                        : value);
                position = end;
            }
        }
        return result.append(list, position, list.length()).toString();
    }

    /**
     * Parses a media playlist.
     *
     * @param lines the playlist lines, its variables substituted
     * @param base the location of the playlist, against which its URIs resolve
     * @param limits bounds the entries of the playlist
     * @return the playlist
     * @throws MediaException.Malformed if a tag or a byte range is malformed
     * @throws MediaException.Unsupported.Feature if the input uses a feature that is not supported
     * @throws MediaException.LimitExceeded if the playlist lists too many segments or parts
     */
    static MediaPlaylist media(List<String> lines, String base, MediaLimits limits) throws MediaException.Malformed,
            MediaException.Unsupported.Feature, MediaException.LimitExceeded {
        var segments = new ArrayList<Segment>();
        var ends = new HashMap<String, Long>();
        var sequence = 0L;
        var discontinuity = 0L;
        var position = 0L;
        var date = Segment.NO_DATE;
        var duration = -1L;
        long[] range = null;
        Section section = null;
        // the keys in force by key format: a key tag applies until the next one of the same format (RFC 8216
        // clause 4.3.2.4)
        var keys = new LinkedHashMap<String, Key>();
        var gap = false;
        var iFramesOnly = false;
        var ended = false;
        var target = 0L;
        var partTarget = 0L;
        var control = ServerControl.NONE;
        Start start = null;
        var parts = new ArrayList<Part>();
        // the parts listed since the last segment, which belong to the next one, and their durations
        var partIndex = 0;
        var partOffset = 0L;
        Part hint = null;
        var dateRanges = new ArrayList<Map<String, String>>();
        for (var line : lines) {
            if (line.isBlank()) {
                continue;
            }
            if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                sequence = number(line.substring("#EXT-X-MEDIA-SEQUENCE:".length()), "EXT-X-MEDIA-SEQUENCE");
            } else if (line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE:")) {
                discontinuity = number(line.substring("#EXT-X-DISCONTINUITY-SEQUENCE:".length()),
                        "EXT-X-DISCONTINUITY-SEQUENCE");
            } else if (line.equals("#EXT-X-DISCONTINUITY")) {
                if (discontinuity == Long.MAX_VALUE) {
                    throw new MediaException.Malformed("an HLS discontinuity sequence number beyond 63 bits");
                }
                discontinuity++;
            } else if (line.startsWith("#EXT-X-PROGRAM-DATE-TIME:")) {
                date = date(line.substring("#EXT-X-PROGRAM-DATE-TIME:".length()).strip());
            } else if (line.startsWith("#EXTINF:")) {
                var value = line.substring("#EXTINF:".length());
                var comma = value.indexOf(',');
                duration = seconds((comma >= 0 ? value.substring(0, comma) : value).strip(), "EXTINF duration");
            } else if (line.startsWith("#EXT-X-BYTERANGE:")) {
                range = byteRange(line.substring("#EXT-X-BYTERANGE:".length()), false);
            } else if (line.startsWith("#EXT-X-MAP:")) {
                var attributes = attributes(line.substring("#EXT-X-MAP:".length()));
                var uri = attributes.get("URI");
                if (uri == null) {
                    throw new MediaException.Malformed("an EXT-X-MAP without a URI");
                }
                var mapRange = attributes.containsKey("BYTERANGE") ? byteRange(attributes.get("BYTERANGE"), true)
                        : new long[]{-1, 0};
                section = new Section(resolve(base, uri), mapRange[1], mapRange[0]);
            } else if (line.startsWith("#EXT-X-KEY:")) {
                var attributes = attributes(line.substring("#EXT-X-KEY:".length()));
                var key = key(attributes, base);
                if (key == null) {
                    keys.clear();
                } else {
                    keys.put(key.format(), key);
                }
            } else if (line.equals("#EXT-X-GAP")) {
                gap = true;
            } else if (line.equals("#EXT-X-I-FRAMES-ONLY")) {
                iFramesOnly = true;
            } else if (line.equals("#EXT-X-ENDLIST")) {
                ended = true;
            } else if (line.startsWith("#EXT-X-PLAYLIST-TYPE:")) {
                ended |= line.substring("#EXT-X-PLAYLIST-TYPE:".length()).strip().equals("VOD");
            } else if (line.startsWith("#EXT-X-TARGETDURATION:")) {
                var seconds = number(line.substring("#EXT-X-TARGETDURATION:".length()), "EXT-X-TARGETDURATION");
                if (seconds > 1_000_000_000) {
                    throw new MediaException.Malformed("an EXT-X-TARGETDURATION of " + seconds + " seconds");
                }
                target = seconds * 1_000_000;
            } else if (line.startsWith("#EXT-X-PART-INF:")) {
                var value = attributes(line.substring("#EXT-X-PART-INF:".length())).get("PART-TARGET");
                if (value == null) {
                    throw new MediaException.Malformed("an EXT-X-PART-INF without a PART-TARGET");
                }
                partTarget = seconds(value, "PART-TARGET");
            } else if (line.startsWith("#EXT-X-SERVER-CONTROL:")) {
                var attributes = attributes(line.substring("#EXT-X-SERVER-CONTROL:".length()));
                var holdBack = attributes.get("HOLD-BACK");
                var partHoldBack = attributes.get("PART-HOLD-BACK");
                control = new ServerControl("YES".equals(attributes.get("CAN-BLOCK-RELOAD")),
                        holdBack == null ? -1 : seconds(holdBack, "HOLD-BACK"),
                        partHoldBack == null ? -1 : seconds(partHoldBack, "PART-HOLD-BACK"));
            } else if (line.startsWith("#EXT-X-START:")) {
                start = start(line.substring("#EXT-X-START:".length()));
            } else if (line.startsWith("#EXT-X-SKIP:")) {
                // a delta update (rfc8216bis clause 4.4.5.2) leaves out the oldest segments
                var skipped = attributes(line.substring("#EXT-X-SKIP:".length())).get("SKIPPED-SEGMENTS");
                if (skipped == null || !segments.isEmpty() || !parts.isEmpty()) {
                    throw new MediaException.Malformed("an EXT-X-SKIP without SKIPPED-SEGMENTS or after a segment");
                }
                sequence = add(sequence, number(skipped, "SKIPPED-SEGMENTS"));
            } else if (line.startsWith("#EXT-X-PART:")) {
                var attributes = attributes(line.substring("#EXT-X-PART:".length()));
                var uri = attributes.get("URI");
                var value = attributes.get("DURATION");
                if (uri == null || value == null) {
                    throw new MediaException.Malformed("an EXT-X-PART without a URI or a DURATION");
                }
                var partDuration = seconds(value, "EXT-X-PART DURATION");
                var resolved = resolve(base, uri);
                var offset = 0L;
                var length = -1L;
                if (attributes.containsKey("BYTERANGE")) {
                    var partRange = byteRange(attributes.get("BYTERANGE"), false);
                    length = partRange[0];
                    offset = partRange[1] >= 0 ? partRange[1] : ends.getOrDefault(resolved, -1L);
                    if (offset < 0) {
                        throw new MediaException.Malformed("an EXT-X-PART BYTERANGE without an offset after no "
                                + "range of " + resolved);
                    }
                    ends.put(resolved, add(offset, length));
                }
                if (!"YES".equals(attributes.get("GAP"))) {
                    parts.add(new Part(new Segment(resolved, offset, length, partDuration, section, inForce(keys),
                            sequence, discontinuity, add(position, partOffset),
                            date == Segment.NO_DATE ? date : add(date, partOffset)), partIndex,
                            "YES".equals(attributes.get("INDEPENDENT")), position));
                    LimitChecks.checkEntries(limits, parts.size(), "partial segments of an HLS media playlist");
                }
                partIndex++;
                partOffset = add(partOffset, partDuration);
            } else if (line.startsWith("#EXT-X-PRELOAD-HINT:")) {
                var attributes = attributes(line.substring("#EXT-X-PRELOAD-HINT:".length()));
                var uri = attributes.get("URI");
                if (uri == null || attributes.get("TYPE") == null) {
                    throw new MediaException.Malformed("an EXT-X-PRELOAD-HINT without a TYPE or a URI");
                }
                if (attributes.get("TYPE").equals("PART")) {
                    var offset = attributes.containsKey("BYTERANGE-START")
                            ? number(attributes.get("BYTERANGE-START"), "BYTERANGE-START") : 0;
                    var length = attributes.containsKey("BYTERANGE-LENGTH")
                            ? number(attributes.get("BYTERANGE-LENGTH"), "BYTERANGE-LENGTH") : -1;
                    hint = new Part(new Segment(resolve(base, uri), offset, length, partTarget, section, inForce(keys),
                            sequence, discontinuity, add(position, partOffset),
                            date == Segment.NO_DATE ? date : add(date, partOffset)), partIndex, false, position);
                }
            } else if (line.startsWith("#EXT-X-DATERANGE:")) {
                dateRanges.add(attributes(line.substring("#EXT-X-DATERANGE:".length())));
            } else if (!line.startsWith("#")) {
                if (duration < 0) {
                    throw new MediaException.Malformed("a segment URI without EXTINF");
                }
                var uri = resolve(base, line.strip());
                var offset = 0L;
                var length = -1L;
                if (range != null) {
                    length = range[0];
                    if (range[1] >= 0) {
                        offset = range[1];
                    } else {
                        var previous = ends.get(uri);
                        if (previous == null) {
                            throw new MediaException.Malformed("an EXT-X-BYTERANGE without an offset after no range"
                                    + " of " + uri);
                        }
                        offset = previous;
                    }
                    ends.put(uri, add(offset, length));
                }
                if (!gap) {
                    segments.add(new Segment(uri, offset, length, duration, section, inForce(keys), sequence,
                            discontinuity, position, date));
                    LimitChecks.checkEntries(limits, segments.size(), "segments of an HLS media playlist");
                }
                sequence = add(sequence, 1);
                position = add(position, duration);
                if (date != Segment.NO_DATE) {
                    date = add(date, duration);
                }
                duration = -1;
                range = null;
                gap = false;
                partIndex = 0;
                partOffset = 0;
            }
        }
        if (hint != null && (hint.segment().sequence() != sequence || hint.index() != partIndex)) {
            // a hint before the last segment or part names media the playlist lists already
            hint = null;
        }
        return new MediaPlaylist(segments, iFramesOnly, ended, target, partTarget, control, start, parts, hint,
                dateRanges(dateRanges, segments), sequence, add(position, partOffset));
    }

    /**
     * Returns the key in force: the {@code identity} key among the key formats in force, or else the first of them.
     *
     * @param keys the keys in force, by key format
     * @return the key, or {@code null} for clear segments
     */
    private static Key inForce(Map<String, Key> keys) {
        var key = keys.get("identity");
        return key == null && !keys.isEmpty() ? keys.values().iterator().next() : key;
    }

    /**
     * Returns the date ranges of a playlist, each placed on its timeline: those with an {@code ID}; a tag without one
     * only informs and is left out.
     *
     * @param tags the attributes of each {@code EXT-X-DATERANGE}, in order
     * @param segments the segments of the playlist
     * @return the date ranges
     */
    private static List<DateRange> dateRanges(List<Map<String, String>> tags, List<Segment> segments) {
        var ranges = new ArrayList<DateRange>();
        for (var attributes : tags) {
            if (attributes.get("ID") == null) {
                continue;
            }
            var text = attributes.get("START-DATE");
            var startDate = text == null ? Segment.NO_DATE : date(text.strip());
            if (startDate == Segment.NO_DATE) {
                ranges.add(new DateRange(attributes, Segment.NO_DATE, Segment.NO_DATE));
                continue;
            }
            Segment dated = null;
            for (var segment : segments) {
                if (segment.dateMicros() != Segment.NO_DATE && (dated == null || segment.dateMicros() <= startDate)) {
                    dated = segment;
                }
            }
            var time = Segment.NO_DATE;
            if (dated != null) {
                try {
                    time = Math.addExact(dated.positionMicros(), Math.subtractExact(startDate, dated.dateMicros()));
                } catch (ArithmeticException exception) {
                    time = Segment.NO_DATE;
                }
            }
            ranges.add(new DateRange(attributes, startDate, time));
        }
        return ranges;
    }

    /**
     * Parses the attributes of an {@code EXT-X-START}.
     *
     * @param list the attribute list
     * @return the start
     * @throws MediaException.Malformed if the offset is missing or malformed
     */
    private static Start start(String list) throws MediaException.Malformed {
        var attributes = attributes(list);
        var offset = attributes.get("TIME-OFFSET");
        if (offset == null) {
            throw new MediaException.Malformed("an EXT-X-START without a TIME-OFFSET");
        }
        var negative = offset.startsWith("-");
        var micros = seconds(negative ? offset.substring(1) : offset, "EXT-X-START TIME-OFFSET");
        return new Start(negative ? -micros : micros, "YES".equals(attributes.get("PRECISE")));
    }

    /**
     * Parses the key of an {@code EXT-X-KEY} or {@code EXT-X-SESSION-KEY}.
     *
     * @param attributes the attributes of the tag
     * @param base the location of the playlist
     * @return the key, or {@code null} for {@code METHOD=NONE}
     * @throws MediaException.Malformed if the initialization vector is malformed
     * @throws MediaException.Unsupported.Feature if the method is not {@code AES-128}, {@code SAMPLE-AES} or
     * {@code SAMPLE-AES-CTR}
     */
    private static Key key(Map<String, String> attributes, String base)
            throws MediaException.Malformed, MediaException.Unsupported.Feature {
        var method = attributes.getOrDefault("METHOD", "");
        if (method.equals("NONE")) {
            return null;
        }
        if (!List.of("AES-128", "SAMPLE-AES", "SAMPLE-AES-CTR").contains(method)) {
            throw new MediaException.Unsupported.Feature("hls", "the key method " + method);
        }
        byte[] iv = null;
        var ivText = attributes.get("IV");
        if (ivText != null) {
            if (!ivText.matches("0[xX][0-9a-fA-F]{1,32}")) {
                throw new MediaException.Malformed("an EXT-X-KEY IV " + ivText);
            }
            var hex = "0".repeat(32 - (ivText.length() - 2)) + ivText.substring(2);
            iv = HexFormat.of().parseHex(hex);
        }
        var uri = attributes.get("URI");
        var format = attributes.getOrDefault("KEYFORMAT", "identity");
        return new Key(method, uri == null ? null : resolve(base, uri), iv, format);
    }

    /**
     * Parses a non-negative decimal number of seconds.
     *
     * @param text the decimal text
     * @param what what the number is, for the message
     * @return the microseconds
     * @throws MediaException.Malformed if it is not a non-negative number of at most a billion seconds
     */
    private static long seconds(String text, String what) throws MediaException.Malformed {
        try {
            var seconds = Double.parseDouble(text.strip());
            if (!(seconds >= 0) || seconds > 1e9) {
                throw new NumberFormatException(text);
            }
            return Math.round(seconds * 1_000_000);
        } catch (NumberFormatException exception) {
            throw new MediaException.Malformed("an HLS " + what + " " + text);
        }
    }

    /**
     * Adds two values of a playlist.
     *
     * @param left a value
     * @param right a value
     * @return the sum
     * @throws MediaException.Malformed if it does not fit in a {@code long}
     */
    private static long add(long left, long right) throws MediaException.Malformed {
        try {
            return Math.addExact(left, right);
        } catch (ArithmeticException exception) {
            throw new MediaException.Malformed("an HLS media playlist value beyond 63 bits");
        }
    }

    /**
     * Parses the date of an {@code EXT-X-PROGRAM-DATE-TIME} tag: an ISO 8601 date and time with a time zone (RFC 8216
     * clause 4.3.2.6), its offset written with or without a colon. A date in another form, such as one without a time
     * zone, dates nothing: the tag only informs, and a playlist that carries one is still read.
     *
     * @param text the date
     * @return the microseconds since the epoch, or {@link Segment#NO_DATE} when the date is in another form
     */
    static long date(String text) {
        for (var format : DATE_FORMATS) {
            try {
                var instant = OffsetDateTime.parse(text, format).toInstant();
                return Math.addExact(Math.multiplyExact(instant.getEpochSecond(), 1_000_000L), instant.getNano() / 1000);
            } catch (DateTimeParseException | ArithmeticException ignored) {
                // the next format, or no date
            }
        }
        return Segment.NO_DATE;
    }

    /**
     * Parses a byte range {@code n[@o]}.
     *
     * @param text the range
     * @param offsetRequired whether the offset must be present
     * @return the length and the offset, -1 when absent
     * @throws MediaException.Malformed if the range is malformed
     */
    private static long[] byteRange(String text, boolean offsetRequired) throws MediaException.Malformed {
        var at = text.indexOf('@');
        if (at < 0 && offsetRequired) {
            throw new MediaException.Malformed("a byte range without an offset: " + text);
        }
        var length = number(at < 0 ? text : text.substring(0, at), "byte range length");
        var offset = at < 0 ? -1 : number(text.substring(at + 1), "byte range offset");
        return new long[]{length, offset};
    }

    /**
     * Parses a decimal integer.
     *
     * @param text the decimal text
     * @param what what the number is, for the message
     * @return the number
     * @throws MediaException.Malformed if it is not a non-negative decimal integer
     */
    private static long number(String text, String what) throws MediaException.Malformed {
        try {
            var value = Long.parseLong(text.strip());
            if (value < 0) {
                throw new NumberFormatException(text);
            }
            return value;
        } catch (NumberFormatException exception) {
            throw new MediaException.Malformed("an HLS " + what + " " + text);
        }
    }

    /**
     * Parses an attribute list (RFC 8216 clause 4.2), unquoting quoted strings.
     *
     * @param list the attribute list
     * @return the attributes, by name, in order
     * @throws MediaException.Malformed if the list is malformed
     */
    static Map<String, String> attributes(String list) throws MediaException.Malformed {
        var attributes = new LinkedHashMap<String, String>();
        var position = 0;
        while (position < list.length()) {
            var equals = list.indexOf('=', position);
            if (equals < 0) {
                throw new MediaException.Malformed("an HLS attribute without a value in " + list);
            }
            var name = list.substring(position, equals).strip();
            position = equals + 1;
            String value;
            if (position < list.length() && list.charAt(position) == '"') {
                var close = list.indexOf('"', position + 1);
                if (close < 0) {
                    throw new MediaException.Malformed("an unterminated HLS quoted string in " + list);
                }
                value = list.substring(position + 1, close);
                position = close + 1;
            } else {
                var comma = list.indexOf(',', position);
                var end = comma < 0 ? list.length() : comma;
                value = list.substring(position, end).strip();
                position = end;
            }
            attributes.put(name, value);
            while (position < list.length() && (list.charAt(position) == ',' || list.charAt(position) == ' ')) {
                position++;
            }
        }
        return attributes;
    }

    /**
     * Resolves a URI against the location of the playlist that names it.
     *
     * @param base the location of the playlist
     * @param reference the URI
     * @return the resolved URI
     */
    static String resolve(String base, String reference) {
        return Uris.resolve(base, reference);
    }
}

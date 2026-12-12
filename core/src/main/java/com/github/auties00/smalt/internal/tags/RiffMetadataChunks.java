package com.github.auties00.smalt.internal.tags;

import com.github.auties00.smalt.container.Chapter;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.io.ByteArrays;
import com.github.auties00.smalt.internal.io.ByteWriter;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.StandardTag;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Converts the descriptive chunks of WAV and AIFF files to and from tags and chapters.
 *
 * <p>WAV: the Broadcast Wave {@code bext} chunk (EBU Tech 3285 version 2) becomes the keys {@code description},
 * {@code originator}, {@code originator_reference}, {@code origination_date}, {@code origination_time},
 * {@code time_reference} (in samples since midnight), {@code umid} ({@code 0x} and the hexadecimal digits of its 32
 * bytes, or of all 64 when the last 32 are not zero), {@code loudness_value}, {@code loudness_range},
 * {@code max_true_peak_level}, {@code max_momentary_loudness} and {@code max_short_term_loudness} (in LUFS, LU or
 * dBTP with two decimals, version 2 only, and only when set) and {@code coding_history}; the {@code iXML} and
 * {@code axml} chunks the keys {@code ixml} and {@code axml}, holding the XML text; the {@code chna} chunk (ITU-R
 * BS.2076 and BS.2088) the key {@code chna}, one line per audio identifier holding its track index, UID, track
 * format reference and pack format reference separated by spaces; the {@code smpl} chunk the keys
 * {@code smpl:manufacturer}, {@code smpl:product}, {@code smpl:sample_period} (in nanoseconds),
 * {@code smpl:unity_note}, {@code smpl:pitch_fraction}, {@code smpl:smpte_format}, {@code smpl:smpte_offset}
 * ({@code HH:MM:SS:FF}) and one {@code smpl:loop} per loop (its cue point identifier, type, start, end, fraction
 * and play count separated by spaces); the AES46 {@code cart} chunk the keys {@code cart:version},
 * {@code cart:title}, {@code cart:artist}, {@code cart:cut_id}, {@code cart:client_id}, {@code cart:category},
 * {@code cart:classification}, {@code cart:out_cue}, {@code cart:start_date}, {@code cart:start_time},
 * {@code cart:end_date}, {@code cart:end_time}, {@code cart:producer_app_id}, {@code cart:producer_app_version},
 * {@code cart:user_def} (its text fields), {@code cart:level_reference} (the signed sample value of the 0 dB
 * reference), one {@code cart:post_timer} per timer in use (its usage FourCC and its sample offset separated by a
 * space), {@code cart:url} and {@code cart:tag_text}; the ACID {@code acid} chunk the keys {@code acid:flags},
 * {@code acid:root_note} (a MIDI note number), {@code acid:beats}, {@code acid:meter} ({@code numerator/denominator})
 * and {@code acid:tempo} (in beats per minute); a {@code DISP} chunk of the {@code CF_TEXT} clipboard format the key
 * {@code disp}, holding its text; the Dolby metadata {@code dbmd} chunk (EBU Tech 3285 Supplement 6) the keys
 * {@code dbmd:version} (its four version bytes, most significant first, separated by dots) and one
 * {@code dbmd:segment} per metadata segment (its segment identifier and the hexadecimal digits of its payload,
 * separated by a space), the checksums being checked on reading, a segment whose checksum is wrong being dropped, and
 * computed on writing. The cue points of the {@code cue } chunk become chapters, titled by the
 * {@code labl} entries of the {@code LIST} chunk of form {@code adtl} and ended by its {@code ltxt} entries (or at
 * the next cue point); a cue point's position is its sample offset in the {@code data} chunk, its play order
 * position for a cue point in another chunk.
 *
 * <p>AIFF: the markers of the {@code MARK} chunk become chapters titled by their names, except the markers the
 * loops of the {@code INST} chunk use; the {@code INST} chunk becomes the keys {@code inst:base_note},
 * {@code inst:detune}, {@code inst:low_note}, {@code inst:high_note}, {@code inst:low_velocity},
 * {@code inst:high_velocity}, {@code inst:gain} (in decibels) and {@code inst:sustain_loop} and
 * {@code inst:release_loop} (its play mode, 0 none, 1 forward, 2 forward and backward, then the sample positions of
 * its two markers, separated by spaces); the texts of the {@code COMT} chunk become {@code comment} values.
 *
 * <p>Writing reverses each mapping; the {@code COMT} texts are not written back, the {@code comment} values going
 * to the AIFF {@code ANNO} chunks instead.
 */
public final class RiffMetadataChunks {
    /**
     * The size of the fixed fields of a {@code bext} chunk, before the coding history.
     */
    private static final int BEXT_FIXED = 602;

    /**
     * The loudness value of a {@code bext} chunk that is not set.
     */
    private static final int LOUDNESS_UNSET = 0x7FFF;

    /**
     * The {@code bext} keys of the text fields, with their sizes.
     */
    private static final String[] BEXT_TEXT = {"description", "originator", "originator_reference",
            "origination_date", "origination_time"};

    private static final int[] BEXT_TEXT_SIZES = {256, 32, 32, 10, 8};

    /**
     * The {@code bext} keys of the version 2 loudness fields, in field order.
     */
    private static final String[] LOUDNESS = {"loudness_value", "loudness_range", "max_true_peak_level",
            "max_momentary_loudness", "max_short_term_loudness"};

    private static final String TIME_REFERENCE = "time_reference";
    private static final String UMID = "umid";
    private static final String CODING_HISTORY = "coding_history";
    private static final String IXML = "ixml";
    private static final String AXML = "axml";
    private static final String CHNA = "chna";

    /**
     * The {@code smpl} keys of the fixed fields, in field order.
     */
    private static final String[] SMPL = {"smpl:manufacturer", "smpl:product", "smpl:sample_period",
            "smpl:unity_note", "smpl:pitch_fraction", "smpl:smpte_format", "smpl:smpte_offset"};

    private static final String SMPL_LOOP = "smpl:loop";

    /**
     * The keys of the {@code cart} text fields, in field order, with their sizes.
     */
    private static final String[] CART_TEXT = {"cart:version", "cart:title", "cart:artist", "cart:cut_id",
            "cart:client_id", "cart:category", "cart:classification", "cart:out_cue", "cart:start_date",
            "cart:start_time", "cart:end_date", "cart:end_time", "cart:producer_app_id", "cart:producer_app_version",
            "cart:user_def"};

    private static final int[] CART_TEXT_SIZES = {4, 64, 64, 64, 64, 64, 64, 64, 10, 8, 10, 8, 64, 64, 64};

    private static final String CART_LEVEL = "cart:level_reference";
    private static final String CART_TIMER = "cart:post_timer";
    private static final String CART_URL = "cart:url";
    private static final String CART_TAG_TEXT = "cart:tag_text";

    /**
     * The offset of the {@code dwLevelReference} field of a {@code cart} chunk, after its text fields.
     */
    private static final int CART_LEVEL_OFFSET = 680;

    /**
     * The number of post timers of a {@code cart} chunk.
     */
    private static final int CART_TIMERS = 8;

    /**
     * The offset of the {@code URL} field of a {@code cart} chunk, after the post timers and 276 reserved bytes.
     */
    private static final int CART_URL_OFFSET = 1024;

    /**
     * The size of the fixed fields of a {@code cart} chunk, before its tag text.
     */
    private static final int CART_FIXED = 2048;

    /**
     * The {@code cart} version written when the tags give none: version 1.01 of AES46.
     */
    private static final String CART_VERSION = "0101";

    /**
     * The {@code acid} keys, in field order.
     */
    private static final String[] ACID = {"acid:flags", "acid:root_note", "acid:beats", "acid:meter", "acid:tempo"};

    /**
     * The size of an {@code acid} chunk.
     */
    private static final int ACID_SIZE = 24;

    private static final String DISP = "disp";

    /**
     * The {@code CF_TEXT} clipboard format of a {@code DISP} chunk.
     */
    private static final int CF_TEXT = 1;

    private static final String DBMD_VERSION = "dbmd:version";
    private static final String DBMD_SEGMENT = "dbmd:segment";

    /**
     * The {@code dbmd} version written when the tags give none: 1.0.0.6, that of EBU Tech 3285 Supplement 6.
     */
    private static final String DBMD_DEFAULT_VERSION = "1.0.0.6";

    /**
     * The {@code INST} keys of the byte fields, in field order, then the gain.
     */
    private static final String[] INST = {"inst:base_note", "inst:detune", "inst:low_note", "inst:high_note",
            "inst:low_velocity", "inst:high_velocity", "inst:gain"};

    /**
     * The smallest and largest value of each {@code INST} byte field: the values its byte holds as the reader
     * decodes it (signed for the detune), so that every chunk read is written back as it was.
     */
    private static final int[] INST_MIN = {0, -128, 0, 0, 0, 0};

    private static final int[] INST_MAX = {255, 127, 255, 255, 255, 255};

    /**
     * The smallest and largest hours, minutes, seconds and frames of a {@code smpl} SMPTE offset: the values its
     * bytes hold as the reader decodes them (signed for the hours).
     */
    private static final int[] SMPTE_MIN = {-128, 0, 0, 0};

    private static final int[] SMPTE_MAX = {127, 255, 255, 255};

    private static final String SUSTAIN_LOOP = "inst:sustain_loop";
    private static final String RELEASE_LOOP = "inst:release_loop";

    /**
     * The largest number of cue points, markers, loops or comments read from one chunk.
     */
    private static final int MAX_ENTRIES = 4096;

    private RiffMetadataChunks() {
        throw new AssertionError();
    }

    /**
     * Returns whether a key belongs to a chunk this class writes, so that it goes to no text chunk or ID3v2 tag.
     *
     * @param key the normalized key
     * @param aiff whether the file is AIFF
     * @return {@code true} for the keys of the {@code bext}, {@code iXML}, {@code axml}, {@code chna},
     * {@code smpl}, {@code cart}, {@code acid}, {@code DISP} and {@code dbmd} chunks of a WAV file and of the
     * {@code INST} chunk of an AIFF file
     */
    public static boolean isOwned(String key, boolean aiff) {
        var lower = key.toLowerCase(Locale.ROOT);
        if (aiff) {
            return lower.startsWith("inst:") && (List.of(INST).contains(lower) || lower.equals(SUSTAIN_LOOP)
                    || lower.equals(RELEASE_LOOP));
        }
        return List.of(BEXT_TEXT).contains(lower) || List.of(LOUDNESS).contains(lower) || lower.equals(TIME_REFERENCE)
                || lower.equals(UMID) || lower.equals(CODING_HISTORY) || lower.equals(IXML) || lower.equals(AXML)
                || lower.equals(CHNA) || List.of(SMPL).contains(lower) || lower.equals(SMPL_LOOP)
                || List.of(CART_TEXT).contains(lower) || lower.equals(CART_LEVEL) || lower.equals(CART_TIMER)
                || lower.equals(CART_URL) || lower.equals(CART_TAG_TEXT) || List.of(ACID).contains(lower)
                || lower.equals(DISP) || lower.equals(DBMD_VERSION) || lower.equals(DBMD_SEGMENT);
    }

    /**
     * Returns tags without the keys the descriptive chunks store: every key {@link #isOwned} claims, except a
     * {@code bext} text key the chunk cannot hold whole (one with several values, or whose value is longer than
     * its field), whose values all stay for the text chunks and the ID3v2 tag, which a read prefers.
     *
     * @param tags the tags to filter
     * @param aiff whether the file is AIFF
     * @return the remaining tags
     */
    public static MediaTags withoutOwned(MediaTags tags, boolean aiff) {
        var builder = tags.toBuilder();
        for (var key : tags.keys()) {
            if (isOwned(key, aiff) && fitsBext(tags, key.toLowerCase(Locale.ROOT), aiff)) {
                builder.remove(key);
            }
        }
        return builder.build();
    }

    /**
     * Returns whether the descriptive chunks hold every value of an owned key.
     *
     * @param tags the tags holding the key
     * @param key the normalized key
     * @param aiff whether the file is AIFF
     * @return {@code false} for a {@code bext} text key with several values or a value longer than its field
     */
    private static boolean fitsBext(MediaTags tags, String key, boolean aiff) {
        var field = aiff ? -1 : List.of(BEXT_TEXT).indexOf(key);
        if (field < 0) {
            return true;
        }
        var values = tags.getAll(key);
        return values.size() <= 1 && (values.isEmpty()
                || values.getFirst().getBytes(StandardCharsets.UTF_8).length <= BEXT_TEXT_SIZES[field]);
    }

    /**
     * Decodes a {@code bext} chunk.
     *
     * @param data the chunk payload
     * @param little whether the integers are little-endian (RIFF) rather than big-endian
     * @param out receives the entries
     */
    public static void decodeBext(byte[] data, boolean little, List<MediaTags.Entry> out)
            throws MediaException.Malformed {
        if (data.length < BEXT_FIXED) {
            return;
        }
        var offset = 0;
        for (var index = 0; index < BEXT_TEXT.length; index++) {
            add(out, BEXT_TEXT[index], RiffTagFile.text(java.util.Arrays.copyOfRange(data, offset,
                    offset + BEXT_TEXT_SIZES[index])));
            offset += BEXT_TEXT_SIZES[index];
        }
        var low = ByteArrays.u32(data, 338, little);
        var high = ByteArrays.u32(data, 342, little);
        var reference = high << 32 | low;
        if (reference != 0) {
            add(out, TIME_REFERENCE, Long.toUnsignedString(reference));
        }
        var version = ByteArrays.u16(data, 346, little);
        if (version >= 1) {
            var extended = false;
            var any = false;
            for (var index = 348; index < 348 + 64; index++) {
                any |= data[index] != 0;
                extended |= index >= 380 && data[index] != 0;
            }
            if (any) {
                var umid = new StringBuilder("0x");
                for (var index = 348; index < 348 + (extended ? 64 : 32); index++) {
                    umid.append(Character.toUpperCase(Character.forDigit((data[index] >> 4) & 0xF, 16)));
                    umid.append(Character.toUpperCase(Character.forDigit(data[index] & 0xF, 16)));
                }
                add(out, UMID, umid.toString());
            }
        }
        if (version >= 2) {
            for (var index = 0; index < LOUDNESS.length; index++) {
                var value = (short) ByteArrays.u16(data, 412 + 2 * index, little);
                if (value != LOUDNESS_UNSET) {
                    add(out, LOUDNESS[index], hundredths(value));
                }
            }
        }
        if (data.length > BEXT_FIXED) {
            add(out, CODING_HISTORY, RiffTagFile.text(java.util.Arrays.copyOfRange(data, BEXT_FIXED, data.length)));
        }
    }

    /**
     * Encodes the {@code bext} chunk payload of the tags.
     *
     * <p>Text fields are written in UTF-8, cut at a character boundary to their size; the version is 2 with a
     * loudness value, otherwise 1 with a UMID, otherwise 0.
     *
     * @param tags the tags holding the {@code bext} keys
     * @param little whether the integers are little-endian
     * @return the payload, or {@code null} when the tags hold no {@code bext} key
     */
    public static byte[] encodeBext(MediaTags tags, boolean little) {
        var any = false;
        for (var key : BEXT_TEXT) {
            any |= tags.contains(key);
        }
        for (var key : LOUDNESS) {
            any |= tags.contains(key);
        }
        any |= tags.contains(TIME_REFERENCE) || tags.contains(UMID) || tags.contains(CODING_HISTORY);
        if (!any) {
            return null;
        }
        var history = tags.get(CODING_HISTORY).map(text -> text.getBytes(StandardCharsets.UTF_8))
                .orElse(new byte[0]);
        var data = new byte[BEXT_FIXED + history.length];
        var offset = 0;
        for (var index = 0; index < BEXT_TEXT.length; index++) {
            var text = cut(tags.get(BEXT_TEXT[index]).orElse(""), BEXT_TEXT_SIZES[index]);
            System.arraycopy(text, 0, data, offset, text.length);
            offset += BEXT_TEXT_SIZES[index];
        }
        var reference = parseUnsigned(tags.get(TIME_REFERENCE).orElse("0"));
        ByteArrays.put32(data, 338, reference & 0xFFFFFFFFL, little);
        ByteArrays.put32(data, 342, reference >>> 32, little);
        var loudness = false;
        for (var key : LOUDNESS) {
            loudness |= tags.contains(key);
        }
        var umid = tags.get(UMID).map(RiffMetadataChunks::hex).orElse(null);
        ByteArrays.put16(data, 346, loudness ? 2 : umid != null ? 1 : 0, little);
        if (umid != null) {
            System.arraycopy(umid, 0, data, 348, Math.min(64, umid.length));
        }
        if (loudness) {
            for (var index = 0; index < LOUDNESS.length; index++) {
                var value = tags.get(LOUDNESS[index]).map(RiffMetadataChunks::fromHundredths).orElse(LOUDNESS_UNSET);
                ByteArrays.put16(data, 412 + 2 * index, value, little);
            }
        }
        System.arraycopy(history, 0, data, BEXT_FIXED, history.length);
        return data;
    }

    /**
     * Decodes an XML chunk ({@code iXML} or {@code axml}).
     *
     * @param id the chunk identifier
     * @param data the chunk payload
     * @param out receives the entry
     */
    public static void decodeXml(String id, byte[] data, List<MediaTags.Entry> out) throws MediaException.Malformed {
        add(out, id.equals("iXML") ? IXML : AXML, RiffTagFile.text(data));
    }

    /**
     * Decodes a {@code chna} chunk.
     *
     * @param data the chunk payload
     * @param little whether the integers are little-endian
     * @param out receives the entry
     */
    public static void decodeChna(byte[] data, boolean little, List<MediaTags.Entry> out)
            throws MediaException.Malformed {
        if (data.length < 4) {
            return;
        }
        var count = Math.min(ByteArrays.u16(data, 2, little), MAX_ENTRIES);
        var lines = new StringBuilder();
        for (var index = 0; index < count && 4 + (index + 1) * 40 <= data.length; index++) {
            var at = 4 + index * 40;
            var track = ByteArrays.u16(data, at, little);
            var uid = ascii(data, at + 2, 12);
            var trackRef = ascii(data, at + 14, 14);
            var packRef = ascii(data, at + 28, 11);
            // an unused entry, or one whose references the space-separated line could not hold apart
            if (track == 0 || !isToken(uid) || !isToken(trackRef) || !packRef.isEmpty() && !isToken(packRef)) {
                continue;
            }
            if (!lines.isEmpty()) {
                lines.append('\n');
            }
            lines.append(track).append(' ').append(uid).append(' ').append(trackRef).append(' ').append(packRef);
        }
        add(out, CHNA, lines.toString());
    }

    /**
     * {@return whether a field is one word: not empty and without blanks or control characters}
     *
     * @param field the text of one reference
     */
    private static boolean isToken(String field) {
        return !field.isEmpty() && field.chars().allMatch(c -> c > 0x20 && c != 0x7F && !Character.isWhitespace(c)
                && !Character.isISOControl(c));
    }

    /**
     * Encodes the {@code chna} chunk payload of its tag.
     *
     * @param text the tag value, one line per audio identifier: the track index, the {@code audioTrackUID}, the track
     * reference and, unless the entry has none, the pack reference
     * @param little whether the integers are little-endian
     * @return the payload
     * @throws IllegalArgumentException if a line does not hold a track index and two or three references
     */
    public static byte[] encodeChna(String text, boolean little) {
        var lines = text.lines().map(String::strip).filter(line -> !line.isEmpty()).toList();
        var data = new byte[4 + lines.size() * 40];
        var tracks = new HashSet<Integer>();
        for (var index = 0; index < lines.size(); index++) {
            var fields = lines.get(index).split("\\s+");
            if (fields.length != 4 && fields.length != 3) {
                throw new IllegalArgumentException("chna line \"" + lines.get(index)
                        + "\" does not hold three or four fields");
            }
            int track;
            try {
                track = Integer.parseInt(fields[0]);
            } catch (NumberFormatException exception) {
                throw new IllegalArgumentException("chna track index " + fields[0] + " is not a number", exception);
            }
            if (track < 1 || track > 0xFFFF) {
                throw new IllegalArgumentException("chna track index " + track + " is out of range");
            }
            tracks.add(track);
            var at = 4 + index * 40;
            ByteArrays.put16(data, at, track, little);
            putAscii(data, at + 2, 12, fields[1]);
            putAscii(data, at + 14, 14, fields[2]);
            putAscii(data, at + 28, 11, fields.length == 4 ? fields[3] : "");
        }
        ByteArrays.put16(data, 0, tracks.size(), little);
        ByteArrays.put16(data, 2, lines.size(), little);
        return data;
    }

    /**
     * Decodes a {@code smpl} chunk.
     *
     * @param data the chunk payload
     * @param little whether the integers are little-endian
     * @param out receives the entries
     */
    public static void decodeSmpl(byte[] data, boolean little, List<MediaTags.Entry> out)
            throws MediaException.Malformed {
        if (data.length < 36) {
            return;
        }
        for (var index = 0; index < SMPL.length; index++) {
            var value = ByteArrays.u32(data, 4 * index, little);
            if (index == 6) {
                var hours = (int) data[24 + (little ? 3 : 0)];
                add(out, SMPL[index], String.format(Locale.ROOT, "%s%02d:%02d:%02d:%02d", hours < 0 ? "-" : "",
                        Math.abs(hours), data[24 + (little ? 2 : 1)] & 0xFF, data[24 + (little ? 1 : 2)] & 0xFF,
                        data[24 + (little ? 0 : 3)] & 0xFF));
            } else {
                add(out, SMPL[index], Long.toString(value));
            }
        }
        var loops = Math.min(ByteArrays.u32(data, 28, little), MAX_ENTRIES);
        for (var index = 0; index < loops && 36 + (index + 1) * 24L <= data.length; index++) {
            var at = 36 + index * 24;
            var fields = new StringBuilder();
            for (var field = 0; field < 6; field++) {
                if (field > 0) {
                    fields.append(' ');
                }
                fields.append(ByteArrays.u32(data, at + 4 * field, little));
            }
            add(out, SMPL_LOOP, fields.toString());
        }
    }

    /**
     * Encodes the {@code smpl} chunk payload of the tags; a missing fixed field is 0.
     *
     * @param tags the tags holding the {@code smpl} keys
     * @param little whether the integers are little-endian
     * @return the payload, or {@code null} when the tags hold no {@code smpl} key
     * @throws IllegalArgumentException if a value is not a number or does not fit its field, or a loop does not
     * hold six numbers
     */
    public static byte[] encodeSmpl(MediaTags tags, boolean little) {
        var any = tags.contains(SMPL_LOOP);
        for (var key : SMPL) {
            any |= tags.contains(key);
        }
        if (!any) {
            return null;
        }
        var loops = tags.getAll(SMPL_LOOP);
        var data = new byte[36 + loops.size() * 24];
        for (var index = 0; index < SMPL.length; index++) {
            var value = tags.get(SMPL[index]).orElse(null);
            if (value == null) {
                continue;
            }
            if (index == 6) {
                var parts = value.split(":");
                if (parts.length != 4) {
                    throw new IllegalArgumentException("smpl SMPTE offset " + value + " is not HH:MM:SS:FF");
                }
                var bytes = new byte[4];
                for (var part = 0; part < 4; part++) {
                    bytes[part] = (byte) parseInt(parts[part], SMPTE_MIN[part], SMPTE_MAX[part], SMPL[index]);
                }
                for (var part = 0; part < 4; part++) {
                    data[24 + (little ? 3 - part : part)] = bytes[part];
                }
            } else {
                ByteArrays.put32(data, 4 * index, parseU32(value), little);
            }
        }
        ByteArrays.put32(data, 28, loops.size(), little);
        for (var index = 0; index < loops.size(); index++) {
            var fields = loops.get(index).strip().split("\\s+");
            if (fields.length != 6) {
                throw new IllegalArgumentException("smpl loop \"" + loops.get(index) + "\" does not hold six numbers");
            }
            for (var field = 0; field < 6; field++) {
                ByteArrays.put32(data, 36 + index * 24 + 4 * field, parseU32(fields[field]), little);
            }
        }
        return data;
    }

    /**
     * Decodes a {@code cart} chunk (AES46-2002): its text fields, level reference, post timers, URL and tag text.
     *
     * @param data the chunk payload
     * @param little whether the integers are little-endian
     * @param out receives the entries
     */
    public static void decodeCart(byte[] data, boolean little, List<MediaTags.Entry> out)
            throws MediaException.Malformed {
        if (data.length < CART_FIXED) {
            return;
        }
        var offset = 0;
        for (var index = 0; index < CART_TEXT.length; index++) {
            add(out, CART_TEXT[index], RiffTagFile.text(Arrays.copyOfRange(data, offset,
                    offset + CART_TEXT_SIZES[index])));
            offset += CART_TEXT_SIZES[index];
        }
        var level = (int) ByteArrays.u32(data, CART_LEVEL_OFFSET, little);
        if (level != 0) {
            add(out, CART_LEVEL, Integer.toString(level));
        }
        var timers = out.stream().filter(entry -> entry.key().equals(CART_TIMER)).count();
        for (var timer = 0; timer < CART_TIMERS && timers < CART_TIMERS; timer++) {
            var at = CART_LEVEL_OFFSET + 4 + 8 * timer;
            // a timer without a FourCC of printable characters is unused or damaged
            var used = data[at] > 0x20;
            for (var index = 0; index < 4; index++) {
                used &= data[at + index] >= 0x20 && data[at + index] < 0x7F;
            }
            if (!used) {
                continue;
            }
            timers++;
            var usage = new String(data, at, 4, StandardCharsets.ISO_8859_1);
            add(out, CART_TIMER, usage + " " + ByteArrays.u32(data, at + 4, little));
        }
        add(out, CART_URL, RiffTagFile.text(Arrays.copyOfRange(data, CART_URL_OFFSET, CART_FIXED)));
        add(out, CART_TAG_TEXT, RiffTagFile.text(Arrays.copyOfRange(data, CART_FIXED, data.length)));
    }

    /**
     * Encodes the {@code cart} chunk payload of the tags (AES46-2002): the text fields in UTF-8, the version
     * {@value #CART_VERSION} when the tags give none, a level reference of 0 and unused post timers when absent, then
     * the tag text, ended by a NUL.
     *
     * @param tags the tags holding the {@code cart} keys
     * @param little whether the integers are little-endian
     * @return the payload, or {@code null} when the tags hold no {@code cart} key
     * @throws IllegalArgumentException if a text is longer than its field, the level reference is not a signed
     * 32-bit number, or a post timer is not a four-character usage and an unsigned 32-bit number, or there are more
     * than eight
     */
    public static byte[] encodeCart(MediaTags tags, boolean little) {
        var any = tags.contains(CART_LEVEL) || tags.contains(CART_TIMER) || tags.contains(CART_URL)
                || tags.contains(CART_TAG_TEXT);
        for (var key : CART_TEXT) {
            any |= tags.contains(key);
        }
        if (!any) {
            return null;
        }
        var tagText = tags.get(CART_TAG_TEXT).map(text -> (text + "\0").getBytes(StandardCharsets.UTF_8))
                .orElse(new byte[0]);
        var data = new byte[CART_FIXED + tagText.length];
        var offset = 0;
        for (var index = 0; index < CART_TEXT.length; index++) {
            var text = tags.get(CART_TEXT[index]).orElse(index == 0 ? CART_VERSION : "");
            putText(data, offset, CART_TEXT_SIZES[index], text, CART_TEXT[index]);
            offset += CART_TEXT_SIZES[index];
        }
        var level = tags.get(CART_LEVEL).orElse(null);
        if (level != null) {
            ByteArrays.put32(data, CART_LEVEL_OFFSET, parseInt(level, Integer.MIN_VALUE, Integer.MAX_VALUE,
                    CART_LEVEL), little);
        }
        var timers = tags.getAll(CART_TIMER);
        if (timers.size() > CART_TIMERS) {
            throw new IllegalArgumentException("a cart chunk holds at most " + CART_TIMERS + " post timers, not "
                    + timers.size());
        }
        for (var timer = 0; timer < timers.size(); timer++) {
            var value = timers.get(timer);
            var space = value.lastIndexOf(' ');
            var usage = space < 0 ? value : value.substring(0, space);
            if (usage.length() != 4 || !StandardCharsets.US_ASCII.newEncoder().canEncode(usage)) {
                throw new IllegalArgumentException("cart post timer \"" + value
                        + "\" does not hold a four-character usage and a sample offset");
            }
            var at = CART_LEVEL_OFFSET + 4 + 8 * timer;
            System.arraycopy(usage.getBytes(StandardCharsets.US_ASCII), 0, data, at, 4);
            ByteArrays.put32(data, at + 4, parseU32(value.substring(space + 1)), little);
        }
        putText(data, CART_URL_OFFSET, CART_FIXED - CART_URL_OFFSET, tags.get(CART_URL).orElse(""), CART_URL);
        System.arraycopy(tagText, 0, data, CART_FIXED, tagText.length);
        return data;
    }

    /**
     * Decodes an {@code acid} chunk: its flags, root note, beats, meter and tempo.
     *
     * @param data the chunk payload
     * @param little whether the integers are little-endian
     * @param out receives the entries
     */
    public static void decodeAcid(byte[] data, boolean little, List<MediaTags.Entry> out)
            throws MediaException.Malformed {
        if (data.length < ACID_SIZE) {
            return;
        }
        add(out, ACID[0], Long.toString(ByteArrays.u32(data, 0, little)));
        add(out, ACID[1], Integer.toString(ByteArrays.u16(data, 4, little)));
        add(out, ACID[2], Long.toString(ByteArrays.u32(data, 12, little)));
        add(out, ACID[3], ByteArrays.u16(data, 18, little) + "/" + ByteArrays.u16(data, 16, little));
        var tempo = Float.intBitsToFloat((int) ByteArrays.u32(data, 20, little));
        if (Float.isFinite(tempo)) {
            add(out, ACID[4], new BigDecimal(Float.toString(tempo)).stripTrailingZeros().toPlainString());
        }
    }

    /**
     * Encodes the {@code acid} chunk payload of the tags; a missing field is 0, the meter 4/4, and the two fields of
     * no published meaning are {@code 0x8000} and 0, as ACID writes them.
     *
     * @param tags the tags holding the {@code acid} keys
     * @param little whether the integers are little-endian
     * @return the payload, or {@code null} when the tags hold no {@code acid} key
     * @throws IllegalArgumentException if a value is not a number or does not fit its field, or the meter is not
     * two numbers separated by a slash
     */
    public static byte[] encodeAcid(MediaTags tags, boolean little) {
        var any = false;
        for (var key : ACID) {
            any |= tags.contains(key);
        }
        if (!any) {
            return null;
        }
        var data = new byte[ACID_SIZE];
        ByteArrays.put32(data, 0, parseU32(tags.get(ACID[0]).orElse("0")), little);
        ByteArrays.put16(data, 4, parseInt(tags.get(ACID[1]).orElse("0"), 0, 0xFFFF, ACID[1]), little);
        ByteArrays.put16(data, 6, 0x8000, little);
        ByteArrays.put32(data, 12, parseU32(tags.get(ACID[2]).orElse("0")), little);
        var meter = tags.get(ACID[3]).orElse("4/4").split("/");
        if (meter.length != 2) {
            throw new IllegalArgumentException("acid meter " + tags.get(ACID[3]).orElse("")
                    + " is not numerator/denominator");
        }
        ByteArrays.put16(data, 16, parseInt(meter[1], 0, 0xFFFF, ACID[3]), little);
        ByteArrays.put16(data, 18, parseInt(meter[0], 0, 0xFFFF, ACID[3]), little);
        var tempo = tags.get(ACID[4]).orElse("0");
        float value;
        try {
            value = Float.parseFloat(tempo.strip());
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException("acid tempo " + tempo + " is not a number", exception);
        }
        ByteArrays.put32(data, 20, Float.floatToIntBits(value) & 0xFFFFFFFFL, little);
        return data;
    }

    /**
     * Decodes a {@code DISP} chunk of the {@code CF_TEXT} clipboard format; one of another format holds no tag.
     *
     * @param data the chunk payload
     * @param little whether the integers are little-endian
     * @param out receives the entry
     */
    public static void decodeDisp(byte[] data, boolean little, List<MediaTags.Entry> out)
            throws MediaException.Malformed {
        if (isTextDisp(data, little)) {
            add(out, DISP, RiffTagFile.text(Arrays.copyOfRange(data, 4, data.length)));
        }
    }

    /**
     * Returns whether a {@code DISP} chunk holds text: whether its clipboard format is {@code CF_TEXT}.
     *
     * @param data the chunk payload, or its first four bytes
     * @param little whether the integers are little-endian
     * @return {@code true} for a {@code CF_TEXT} chunk
     */
    public static boolean isTextDisp(byte[] data, boolean little) {
        return data.length >= 4 && ByteArrays.u32(data, 0, little) == CF_TEXT;
    }

    /**
     * Decodes a {@code dbmd} chunk (EBU Tech 3285 Supplement 6): its version and its metadata segments up to the
     * terminating identifier 0, each segment whose checksum is right.
     *
     * @param data the chunk payload
     * @param little whether the integers are little-endian
     * @param out receives the entries
     */
    public static void decodeDbmd(byte[] data, boolean little, List<MediaTags.Entry> out)
            throws MediaException.Malformed {
        if (data.length < 4) {
            return;
        }
        var version = ByteArrays.u32(data, 0, little);
        add(out, DBMD_VERSION, (version >>> 24) + "." + (version >>> 16 & 0xFF) + "." + (version >>> 8 & 0xFF) + "."
                + (version & 0xFF));
        var offset = 4;
        var count = 0;
        while (offset + 3 <= data.length && data[offset] != 0 && count++ < MAX_ENTRIES) {
            var id = data[offset] & 0xFF;
            var size = ByteArrays.u16(data, offset + 1, little);
            if (size == 0) {
                size = 0xFFFF;
            }
            var payload = offset + 3;
            if (payload + size + 1 > data.length) {
                return;
            }
            if (dbmdChecksum(size, data, payload) == (data[payload + size] & 0xFF)) {
                add(out, DBMD_SEGMENT, id + " " + HexFormat.of().withUpperCase().formatHex(data, payload,
                        payload + size));
            }
            offset = payload + size + 1;
        }
    }

    /**
     * Encodes the {@code dbmd} chunk payload of the tags (EBU Tech 3285 Supplement 6): the version
     * ({@value #DBMD_DEFAULT_VERSION} when the tags give none), the segments with their checksums, and the
     * terminating identifier 0.
     *
     * @param tags the tags holding the {@code dbmd} keys
     * @param little whether the integers are little-endian
     * @return the payload, or {@code null} when the tags hold no {@code dbmd} key
     * @throws IllegalArgumentException if the version is not four numbers of 0 to 255 separated by dots, or a segment
     * is not an identifier of 1 to 255 and from 1 to 65535 bytes of hexadecimal digits
     */
    public static byte[] encodeDbmd(MediaTags tags, boolean little) {
        if (!tags.contains(DBMD_VERSION) && !tags.contains(DBMD_SEGMENT)) {
            return null;
        }
        var out = new ByteWriter(256);
        var version = tags.get(DBMD_VERSION).orElse(DBMD_DEFAULT_VERSION);
        var parts = version.strip().split("\\.");
        if (parts.length != 4) {
            throw new IllegalArgumentException("dbmd version " + version + " is not four numbers separated by dots");
        }
        var word = 0L;
        for (var part : parts) {
            word = word << 8 | parseInt(part, 0, 0xFF, DBMD_VERSION);
        }
        u32(out, word, little);
        for (var segment : tags.getAll(DBMD_SEGMENT)) {
            var fields = segment.strip().split("\\s+");
            byte[] payload;
            try {
                payload = fields.length == 2 ? HexFormat.of().parseHex(fields[1]) : null;
            } catch (IllegalArgumentException exception) {
                payload = null;
            }
            if (payload == null || payload.length == 0 || payload.length > 0xFFFF) {
                throw new IllegalArgumentException("dbmd segment \"" + segment
                        + "\" is not an identifier and 1 to 65535 bytes of hexadecimal digits");
            }
            out.u8(parseInt(fields[0], 1, 0xFF, DBMD_SEGMENT));
            if (little) {
                out.u16le(payload.length);
            } else {
                out.u16be(payload.length);
            }
            out.bytes(payload);
            out.u8(dbmdChecksum(payload.length, payload, 0));
        }
        out.u8(0);
        return out.toByteArray();
    }

    /**
     * Computes the checksum of a {@code dbmd} metadata segment (EBU Tech 3285 Supplement 6 section 3.3): the segment
     * size plus every payload byte, modulo 256, negated in two's complement.
     *
     * @param size the payload size
     * @param data the bytes holding the payload
     * @param offset the index of the payload's first byte
     * @return the checksum byte
     */
    private static int dbmdChecksum(int size, byte[] data, int offset) {
        var sum = size;
        for (var index = 0; index < size; index++) {
            sum = (sum + (data[offset + index] & 0xFF)) & 0xFF;
        }
        return (~sum + 1) & 0xFF;
    }

    /**
     * Writes text into a fixed field in UTF-8, or in ISO 8859-1 when only that form fits.
     *
     * @param data the chunk payload
     * @param offset the index of the field
     * @param length the size of the field
     * @param text the text to write
     * @param key the key the text belongs to, for the error message
     * @throws IllegalArgumentException if the text is longer than the field
     */
    private static void putText(byte[] data, int offset, int length, String text, String key) {
        var bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > length && StandardCharsets.ISO_8859_1.newEncoder().canEncode(text)) {
            bytes = text.getBytes(StandardCharsets.ISO_8859_1);
        }
        if (bytes.length > length) {
            throw new IllegalArgumentException(key + " \"" + text + "\" is longer than its " + length + " bytes");
        }
        System.arraycopy(bytes, 0, data, offset, bytes.length);
    }

    /**
     * Decodes the chapters of a {@code cue } chunk and its {@code adtl} list.
     *
     * @param cue the {@code cue } chunk payload
     * @param adtl the payload of the {@code LIST} chunk of form {@code adtl}, starting with {@code adtl}, or
     * {@code null}
     * @param little whether the integers are little-endian
     * @param sampleRate the sampling rate, in hertz
     * @param durationMicros the duration that ends the last chapter without a length, or {@code -1}
     * @return the chapters in start order
     */
    public static List<Chapter> decodeCue(byte[] cue, byte[] adtl, boolean little, int sampleRate,
                                          long durationMicros) {
        if (cue.length < 4 || sampleRate <= 0) {
            return List.of();
        }
        var count = Math.min(ByteArrays.u32(cue, 0, little), MAX_ENTRIES);
        var points = new LinkedHashMap<Long, Long>();
        for (var index = 0; index < count && 4 + (index + 1) * 24L <= cue.length; index++) {
            var at = 4 + index * 24;
            var id = ByteArrays.u32(cue, at, little);
            var position = ByteArrays.u32(cue, at + 4, little);
            var chunk = new String(cue, at + 8, 4, StandardCharsets.ISO_8859_1);
            var offset = ByteArrays.u32(cue, at + 20, little);
            points.putIfAbsent(id, chunk.equals("data") ? offset : position);
        }
        var labels = new HashMap<Long, String>();
        var lengths = new HashMap<Long, Long>();
        if (adtl != null) {
            var position = 4;
            while (adtl.length - position >= 8) {
                var id = new String(adtl, position, 4, StandardCharsets.ISO_8859_1);
                var size = ByteArrays.u32(adtl, position + 4, little);
                position += 8;
                if (size > adtl.length - position) {
                    break;
                }
                var body = java.util.Arrays.copyOfRange(adtl, position, position + (int) size);
                position += (int) (size + (size & 1));
                if (body.length < 4) {
                    continue;
                }
                var cueId = ByteArrays.u32(body, 0, little);
                if (id.equals("labl")) {
                    var text = RiffTagFile.text(java.util.Arrays.copyOfRange(body, 4, body.length));
                    if (!text.isEmpty()) {
                        labels.putIfAbsent(cueId, text);
                    }
                } else if (id.equals("ltxt") && body.length >= 8) {
                    lengths.putIfAbsent(cueId, ByteArrays.u32(body, 4, little));
                }
            }
        }
        var ids = new ArrayList<>(points.keySet());
        ids.sort(Comparator.comparingLong(points::get));
        var chapters = new ArrayList<Chapter>(ids.size());
        for (var index = 0; index < ids.size(); index++) {
            var id = ids.get(index);
            var start = micros(points.get(id), sampleRate);
            long end;
            if (lengths.containsKey(id)) {
                end = micros(points.get(id) + lengths.get(id), sampleRate);
            } else if (index + 1 < ids.size()) {
                end = micros(points.get(ids.get(index + 1)), sampleRate);
            } else {
                end = Math.max(start, durationMicros);
            }
            chapters.add(Chapter.of(start, Math.max(start, end), labels.get(id)));
        }
        return chapters;
    }

    /**
     * Encodes the {@code cue } chunk and the {@code LIST adtl} chunk of chapters: cue points numbered from 1 in
     * the {@code data} chunk, a {@code labl} entry for each titled chapter and an {@code ltxt} region entry giving
     * each chapter's length.
     *
     * @param chapters the chapters, in start order
     * @param little whether the integers are little-endian
     * @param sampleRate the sampling rate, in hertz
     * @return the two complete chunks, or an empty list without chapters or rate
     */
    public static List<byte[]> encodeCue(List<Chapter> chapters, boolean little, int sampleRate) {
        if (chapters.isEmpty() || sampleRate <= 0) {
            return List.of();
        }
        var cue = new ByteWriter(4 + chapters.size() * 24);
        u32(cue, chapters.size(), little);
        var adtl = new ByteWriter(64 + chapters.size() * 48);
        adtl.fourCc("adtl");
        for (var index = 0; index < chapters.size(); index++) {
            var chapter = chapters.get(index);
            var start = Math.min(samples(chapter.startMicros(), sampleRate), 0xFFFFFFFFL);
            var length = Math.min(samples(chapter.endMicros(), sampleRate) - start, 0xFFFFFFFFL);
            var id = index + 1L;
            u32(cue, id, little);
            u32(cue, start, little);
            cue.fourCc("data");
            u32(cue, 0, little);
            u32(cue, 0, little);
            u32(cue, start, little);
            if (chapter.title().isPresent()) {
                var text = chapter.title().get().getBytes(StandardCharsets.UTF_8);
                adtl.fourCc("labl");
                u32(adtl, 4 + text.length + 1, little);
                u32(adtl, id, little);
                adtl.bytes(text);
                adtl.u8(0);
                if (((text.length + 1) & 1) != 0) {
                    adtl.u8(0);
                }
            }
            adtl.fourCc("ltxt");
            u32(adtl, 20, little);
            u32(adtl, id, little);
            u32(adtl, Math.max(0, length), little);
            adtl.fourCc("rgn ");
            adtl.zeros(8);
        }
        return List.of(RiffTagFile.chunk(!little, "cue ", cue.toByteArray()),
                RiffTagFile.chunk(!little, "LIST", adtl.toByteArray()));
    }

    /**
     * Decodes the markers of a {@code MARK} chunk.
     *
     * @param data the chunk payload
     * @return the sample position of each marker by identifier, in chunk order, with the names in a second map
     */
    public static Markers decodeMarkers(byte[] data) {
        var positions = new LinkedHashMap<Integer, Long>();
        var names = new HashMap<Integer, String>();
        if (data.length >= 2) {
            var count = Math.min(ByteArrays.u16be(data, 0), MAX_ENTRIES);
            var position = 2;
            for (var index = 0; index < count && data.length - position >= 7; index++) {
                var id = (short) ByteArrays.u16be(data, position);
                var sample = ByteArrays.u32be(data, position + 2);
                var length = data[position + 6] & 0xFF;
                if (position + 7 + length > data.length) {
                    break;
                }
                var name = new String(data, position + 7, length, StandardCharsets.ISO_8859_1).strip();
                position += 7 + length + ((1 + length) & 1);
                positions.putIfAbsent((int) id, sample);
                if (!name.isEmpty()) {
                    names.putIfAbsent((int) id, name);
                }
            }
        }
        return new Markers(positions, names);
    }

    /**
     * Decodes an {@code INST} chunk.
     *
     * @param data the chunk payload
     * @param markers the markers its loops refer to
     * @param out receives the entries
     * @param loopMarkers receives the identifiers of the markers the loops use
     */
    public static void decodeInst(byte[] data, Markers markers, List<MediaTags.Entry> out, Set<Integer> loopMarkers)
            throws MediaException.Malformed {
        if (data.length < 20) {
            return;
        }
        add(out, INST[0], Integer.toString(data[0] & 0xFF));
        for (var index = 1; index < 6; index++) {
            add(out, INST[index], Integer.toString(index == 1 ? data[index] : data[index] & 0xFF));
        }
        add(out, INST[6], Integer.toString((short) ByteArrays.u16be(data, 6)));
        loop(data, 8, markers, SUSTAIN_LOOP, out, loopMarkers);
        loop(data, 14, markers, RELEASE_LOOP, out, loopMarkers);
    }

    private static void loop(byte[] data, int offset, Markers markers, String key, List<MediaTags.Entry> out,
                             Set<Integer> loopMarkers) throws MediaException.Malformed {
        var mode = (short) ByteArrays.u16be(data, offset);
        var begin = (int) (short) ByteArrays.u16be(data, offset + 2);
        var end = (int) (short) ByteArrays.u16be(data, offset + 4);
        var from = markers.positions().get(begin);
        var to = markers.positions().get(end);
        if (mode != 1 && mode != 2 || from == null || to == null) {
            return;
        }
        loopMarkers.add(begin);
        loopMarkers.add(end);
        add(out, key, mode + " " + from + " " + to);
    }

    /**
     * Decodes the texts of a {@code COMT} chunk.
     *
     * @param data the chunk payload
     * @param out receives one {@code comment} entry per text
     */
    public static void decodeComments(byte[] data, List<MediaTags.Entry> out) throws MediaException.Malformed {
        if (data.length < 2) {
            return;
        }
        var count = Math.min(ByteArrays.u16be(data, 0), MAX_ENTRIES);
        var position = 2;
        for (var index = 0; index < count && data.length - position >= 8; index++) {
            var length = ByteArrays.u16be(data, position + 6);
            if (position + 8 + length > data.length) {
                break;
            }
            add(out, StandardTag.COMMENT.key(), RiffTagFile.text(java.util.Arrays.copyOfRange(data, position + 8,
                    position + 8 + length)));
            position += 8 + length + (length & 1);
        }
    }

    /**
     * Returns the chapters of the markers that no loop uses.
     *
     * @param markers the markers of the {@code MARK} chunk
     * @param loopMarkers the identifiers of the markers the loops use
     * @param sampleRate the sampling rate, in hertz
     * @param durationMicros the duration that ends the last chapter, or {@code -1}
     * @return the chapters in start order, each ending where the next starts
     */
    public static List<Chapter> markerChapters(Markers markers, Set<Integer> loopMarkers, double sampleRate,
                                               long durationMicros) {
        if (sampleRate <= 0) {
            return List.of();
        }
        var ids = new ArrayList<Integer>();
        for (var id : markers.positions().keySet()) {
            if (!loopMarkers.contains(id)) {
                ids.add(id);
            }
        }
        ids.sort(Comparator.comparingLong(markers.positions()::get));
        var chapters = new ArrayList<Chapter>(ids.size());
        for (var index = 0; index < ids.size(); index++) {
            var start = Math.round(markers.positions().get(ids.get(index)) * 1e6 / sampleRate);
            var end = index + 1 < ids.size() ? Math.round(markers.positions().get(ids.get(index + 1)) * 1e6 / sampleRate)
                    : Math.max(start, durationMicros);
            chapters.add(Chapter.of(start, Math.max(start, end), markers.names().get(ids.get(index))));
        }
        return chapters;
    }

    /**
     * Encodes the {@code MARK} and {@code INST} chunks: one marker per chapter, named by its title (cut to 255
     * ISO-8859-1 bytes), numbered from 1, then the markers of the loops of the {@code INST} keys.
     *
     * @param chapters the chapters, in start order
     * @param tags the tags holding the {@code INST} keys
     * @param sampleRate the sampling rate, in hertz
     * @return the complete chunks, possibly empty
     * @throws IllegalArgumentException if an {@code INST} value is not a number or does not fit its field, or a
     * loop does not hold three numbers
     */
    public static List<byte[]> encodeMarkers(List<Chapter> chapters, MediaTags tags, double sampleRate) {
        var markers = new ArrayList<long[]>();
        var names = new ArrayList<String>();
        if (sampleRate > 0) {
            for (var chapter : chapters) {
                markers.add(new long[]{markers.size() + 1, Math.min(0xFFFFFFFFL,
                        Math.round(chapter.startMicros() * sampleRate / 1e6))});
                names.add(chapter.title().orElse(""));
            }
        }
        var any = false;
        for (var key : INST) {
            any |= tags.contains(key);
        }
        any |= tags.contains(SUSTAIN_LOOP) || tags.contains(RELEASE_LOOP);
        byte[] inst = null;
        if (any) {
            inst = new byte[20];
            for (var index = 0; index < 6; index++) {
                inst[index] = (byte) parseInt(tags.get(INST[index]).orElse(index == 0 ? "60" : index == 3 ? "127"
                        : index == 5 ? "127" : index == 4 ? "1" : "0"), INST_MIN[index], INST_MAX[index], INST[index]);
            }
            ByteArrays.put16be(inst, 6, parseInt(tags.get(INST[6]).orElse("0"), Short.MIN_VALUE, Short.MAX_VALUE,
                    INST[6]));
            var loops = new String[]{SUSTAIN_LOOP, RELEASE_LOOP};
            for (var index = 0; index < 2; index++) {
                var value = tags.get(loops[index]).orElse(null);
                if (value == null) {
                    continue;
                }
                var fields = value.strip().split("\\s+");
                if (fields.length != 3) {
                    throw new IllegalArgumentException("AIFF loop \"" + value + "\" does not hold three numbers");
                }
                var at = 8 + 6 * index;
                ByteArrays.put16be(inst, at, parseInt(fields[0], 0, 2, loops[index]));
                for (var end = 0; end < 2; end++) {
                    var id = markers.size() + 1;
                    markers.add(new long[]{id, parseU32(fields[1 + end])});
                    names.add(end == 0 ? "beg loop" : "end loop");
                    ByteArrays.put16be(inst, at + 2 + 2 * end, id);
                }
            }
        }
        var result = new ArrayList<byte[]>();
        if (!markers.isEmpty()) {
            var mark = new ByteWriter(2 + markers.size() * 16);
            mark.u16be(markers.size());
            for (var index = 0; index < markers.size(); index++) {
                mark.u16be((int) markers.get(index)[0]);
                mark.u32be(markers.get(index)[1]);
                var name = names.get(index).getBytes(StandardCharsets.ISO_8859_1);
                var length = Math.min(255, name.length);
                mark.u8(length);
                mark.bytes(name, 0, length);
                if (((1 + length) & 1) != 0) {
                    mark.u8(0);
                }
            }
            result.add(RiffTagFile.chunk(true, "MARK", mark.toByteArray()));
        }
        if (inst != null) {
            result.add(RiffTagFile.chunk(true, "INST", inst));
        }
        return result;
    }

    /**
     * Encodes the WAV chunks of the tags and chapters: {@code bext}, {@code iXML}, {@code axml}, {@code chna},
     * {@code smpl}, {@code cart}, {@code acid}, {@code DISP}, {@code dbmd}, then {@code cue } and {@code LIST adtl}.
     *
     * @param tags the tags and chapters to store
     * @param little whether the integers are little-endian
     * @param sampleRate the sampling rate, in hertz, or 0 when unknown, which writes no cue points
     * @return the complete chunks
     * @throws IllegalArgumentException if a {@code chna}, {@code smpl}, {@code cart}, {@code acid} or {@code dbmd}
     * value is malformed
     */
    public static List<byte[]> waveChunks(MediaTags tags, boolean little, int sampleRate) {
        var result = new ArrayList<byte[]>();
        var bext = encodeBext(tags, little);
        if (bext != null) {
            result.add(RiffTagFile.chunk(!little, "bext", bext));
        }
        tags.get(IXML).ifPresent(xml -> result.add(RiffTagFile.chunk(!little, "iXML",
                xml.getBytes(StandardCharsets.UTF_8))));
        tags.get(AXML).ifPresent(xml -> result.add(RiffTagFile.chunk(!little, "axml",
                xml.getBytes(StandardCharsets.UTF_8))));
        tags.get(CHNA).ifPresent(text -> result.add(RiffTagFile.chunk(!little, "chna", encodeChna(text, little))));
        var smpl = encodeSmpl(tags, little);
        if (smpl != null) {
            result.add(RiffTagFile.chunk(!little, "smpl", smpl));
        }
        var cart = encodeCart(tags, little);
        if (cart != null) {
            result.add(RiffTagFile.chunk(!little, "cart", cart));
        }
        var acid = encodeAcid(tags, little);
        if (acid != null) {
            result.add(RiffTagFile.chunk(!little, "acid", acid));
        }
        tags.get(DISP).ifPresent(text -> {
            var bytes = (text + "\0").getBytes(StandardCharsets.UTF_8);
            var disp = new byte[4 + bytes.length];
            ByteArrays.put32(disp, 0, CF_TEXT, little);
            System.arraycopy(bytes, 0, disp, 4, bytes.length);
            result.add(RiffTagFile.chunk(!little, "DISP", disp));
        });
        var dbmd = encodeDbmd(tags, little);
        if (dbmd != null) {
            result.add(RiffTagFile.chunk(!little, "dbmd", dbmd));
        }
        result.addAll(encodeCue(tags.chapters(), little, sampleRate));
        return result;
    }

    private static void add(List<MediaTags.Entry> out, String key, String value) throws MediaException.Malformed {
        if (!value.isBlank()) {
            out.add(TagEntries.entry(key, value.strip().replace("\0", "")));
        }
    }

    private static String hundredths(int value) {
        var sign = value < 0 ? "-" : "";
        var magnitude = Math.abs(value);
        return sign + magnitude / 100 + "." + (magnitude % 100 < 10 ? "0" : "") + magnitude % 100;
    }

    private static int fromHundredths(String text) {
        try {
            var value = Math.round(Double.parseDouble(text.strip()) * 100);
            if (value < Short.MIN_VALUE || value >= LOUDNESS_UNSET) {
                throw new IllegalArgumentException("loudness " + text + " is out of range");
            }
            return (int) value;
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException("loudness " + text + " is not a number", exception);
        }
    }

    private static byte[] hex(String text) {
        var digits = text.strip();
        if (digits.startsWith("0x") || digits.startsWith("0X")) {
            digits = digits.substring(2);
        }
        if (digits.length() % 2 != 0 || digits.length() > 128) {
            throw new IllegalArgumentException("UMID " + text + " is not up to 64 hexadecimal bytes");
        }
        var bytes = new byte[digits.length() / 2];
        for (var index = 0; index < bytes.length; index++) {
            var high = Character.digit(digits.charAt(2 * index), 16);
            var low = Character.digit(digits.charAt(2 * index + 1), 16);
            if (high < 0 || low < 0) {
                throw new IllegalArgumentException("UMID " + text + " is not hexadecimal");
            }
            bytes[index] = (byte) (high << 4 | low);
        }
        return bytes;
    }

    private static byte[] cut(String text, int size) {
        var bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= size) {
            return bytes;
        }
        var end = size;
        while (end > 0 && (bytes[end] & 0xC0) == 0x80) {
            end--;
        }
        return java.util.Arrays.copyOf(bytes, end);
    }

    private static long parseU32(String text) {
        var value = parseUnsigned(text);
        if (Long.compareUnsigned(value, 0xFFFFFFFFL) > 0) {
            throw new IllegalArgumentException(text + " does not fit 32 bits");
        }
        return value;
    }

    private static long parseUnsigned(String text) {
        try {
            return Long.parseUnsignedLong(text.strip());
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException(text + " is not an unsigned number", exception);
        }
    }

    private static int parseInt(String text, int min, int max, String key) {
        int value;
        try {
            value = Integer.parseInt(text.strip());
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException(key + " " + text + " is not a number", exception);
        }
        if (value < min || value > max) {
            throw new IllegalArgumentException(key + " " + value + " is not from " + min + " to " + max);
        }
        return value;
    }

    private static String ascii(byte[] data, int offset, int length) {
        var end = offset;
        while (end < offset + length && data[end] != 0) {
            end++;
        }
        return new String(data, offset, end - offset, StandardCharsets.ISO_8859_1).strip();
    }

    private static void putAscii(byte[] data, int offset, int length, String text) {
        var bytes = text.getBytes(StandardCharsets.ISO_8859_1);
        if (bytes.length > length) {
            throw new IllegalArgumentException("chna field " + text + " is longer than " + length + " characters");
        }
        System.arraycopy(bytes, 0, data, offset, bytes.length);
    }

    private static void u32(ByteWriter out, long value, boolean little) {
        if (little) {
            out.u32le(value);
        } else {
            out.u32be(value);
        }
    }

    private static long micros(long samples, int sampleRate) {
        return samples * 1_000_000L / sampleRate;
    }

    private static long samples(long micros, int sampleRate) {
        return Math.multiplyHigh(micros, sampleRate) == 0 && micros * sampleRate >= 0
                ? (micros * sampleRate + 500_000) / 1_000_000 : Math.round(micros / 1e6 * sampleRate);
    }

    /**
     * The markers of a {@code MARK} chunk.
     *
     * @param positions the sample position of each marker, by identifier, in chunk order
     * @param names the name of each named marker, by identifier
     */
    public record Markers(Map<Integer, Long> positions, Map<Integer, String> names) {
    }
}

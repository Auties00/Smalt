package com.github.auties00.smalt.internal.subtitle;

import com.github.auties00.smalt.internal.io.ByteArrays;
import com.github.auties00.smalt.internal.io.ByteWriter;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Track;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Reads and writes the sample entries of the plain text tracks of ISO base media files: the simple text entry
 * ({@code stxt}) of timed text media, under the {@code text} handler, and the text subtitle entry ({@code sbtt}) of
 * subtitle media, under the {@code subt} handler (ISO/IEC 14496-12 clauses 12.5 and 12.6, profiled for subtitles by
 * ISO/IEC 14496-30).
 *
 * <p>Both entries hold, after the eight leading bytes of every sample entry:
 * {@snippet :
 * string content_encoding;   // null-terminated UTF-8, empty when the samples are not encoded
 * string mime_format;        // null-terminated UTF-8, the MIME type of the samples, such as text/plain
 * BitRateBox();              // optional
 * TextConfigBox();           // optional: FullBox('txtC', 0, 0) { string text_config; }
 * }
 * Smalt carries such a track as a {@link Codec#DATA} track whose {@linkplain DataTrack#format() format} is the
 * entry type and whose configuration is those fields and boxes. A track whose samples are plain text (the MIME
 * type {@code text/plain}, with any parameters, and no content encoding) holds one cue per sample: the sample's text
 * in UTF-8 (UTF-16 after a byte order mark), shown for the sample's duration; an empty sample shows nothing.
 */
public final class SimpleText {
    /**
     * The entry type of simple text ({@code stxt}).
     */
    public static final String SIMPLE_TEXT = "stxt";

    /**
     * The entry type of text subtitles ({@code sbtt}).
     */
    public static final String TEXT_SUBTITLE = "sbtt";

    /**
     * The MIME type of plain text samples.
     */
    public static final String PLAIN_TEXT = "text/plain";

    /**
     * The text configuration box type ({@code txtC}).
     */
    private static final int TXTC = 0x74787443;

    private SimpleText() {
        throw new AssertionError();
    }

    /**
     * Holds the fields of an {@code stxt} or {@code sbtt} sample entry.
     *
     * @param contentEncoding the content encoding of the samples, empty when they are not encoded
     * @param mimeFormat the MIME type of the samples
     * @param textConfig the text of the {@code txtC} box, the initial content the samples build on (the header of
     * the format the MIME type names), or {@code null} when the entry has no such box
     */
    public record Entry(String contentEncoding, String mimeFormat, String textConfig) {
        /**
         * Returns whether the samples are plain text that needs no decoding.
         *
         * @return {@code true} for the {@code text/plain} MIME type, with or without parameters, and no content
         * encoding
         */
        public boolean plainText() {
            if (!contentEncoding.isEmpty()) {
                return false;
            }
            var semicolon = mimeFormat.indexOf(';');
            var type = (semicolon < 0 ? mimeFormat : mimeFormat.substring(0, semicolon)).strip();
            return type.toLowerCase(Locale.ROOT).equals(PLAIN_TEXT);
        }
    }

    /**
     * Returns whether a track is an {@code stxt} or {@code sbtt} track.
     *
     * @param track the track to test
     * @return whether it is a {@link Codec#DATA} track whose format is one of those entry types
     */
    public static boolean isEntry(Track track) {
        return track.codec() == Codec.DATA && track instanceof DataTrack data && data.format()
                .filter(format -> format.equals(SIMPLE_TEXT) || format.equals(TEXT_SUBTITLE)).isPresent();
    }

    /**
     * Returns whether a track is a plain text track: an {@code stxt} or {@code sbtt} track whose entry
     * {@linkplain Entry#plainText() holds plain text}.
     *
     * @param track the track to test
     * @return whether its samples are cues of plain text
     */
    public static boolean isPlainText(Track track) {
        if (!isEntry(track)) {
            return false;
        }
        var entry = parse(track.codecConfig().orElse(null));
        return entry != null && entry.plainText();
    }

    /**
     * Parses the configuration of an {@code stxt} or {@code sbtt} track.
     *
     * @param config the entry fields and boxes after the eight leading bytes, or {@code null}
     * @return the entry, or {@code null} when the configuration lacks the two strings
     */
    public static Entry parse(byte[] config) {
        if (config == null) {
            return null;
        }
        var encodingEnd = indexOfNull(config, 0);
        if (encodingEnd < 0) {
            return null;
        }
        var mimeEnd = indexOfNull(config, encodingEnd + 1);
        if (mimeEnd < 0) {
            return null;
        }
        var encoding = new String(config, 0, encodingEnd, StandardCharsets.UTF_8);
        var mime = new String(config, encodingEnd + 1, mimeEnd - encodingEnd - 1, StandardCharsets.UTF_8);
        String textConfig = null;
        var position = mimeEnd + 1;
        while (position + 8 <= config.length) {
            var size = ByteArrays.i32be(config, position);
            if (size < 8 || size > config.length - position) {
                break;
            }
            if (ByteArrays.i32be(config, position + 4) == TXTC && size >= 12 && textConfig == null) {
                var start = position + 12;
                var end = start;
                while (end < position + size && config[end] != 0) {
                    end++;
                }
                textConfig = new String(config, start, end - start, StandardCharsets.UTF_8);
            }
            position += size;
        }
        return new Entry(encoding, mime, textConfig);
    }

    /**
     * Writes the configuration of an {@code stxt} or {@code sbtt} track.
     *
     * @param entry the entry fields; a {@code txtC} box is written when its text configuration is not {@code null}
     * @return the entry fields and boxes after the eight leading bytes
     */
    public static byte[] config(Entry entry) {
        var out = new ByteWriter(64);
        out.cString(entry.contentEncoding());
        out.cString(entry.mimeFormat());
        if (entry.textConfig() != null) {
            out.beginFull(TXTC, 0, 0);
            out.cString(entry.textConfig());
            out.end();
        }
        return out.toByteArray();
    }

    /**
     * Decodes the text of a plain text sample.
     *
     * @param sample the sample payload, UTF-8 text
     * @return the text, its line breaks normalized to line feeds and its trailing line feeds dropped; empty for an
     * empty sample
     */
    public static String decode(byte[] sample) {
        var charset = TextFiles.byteOrderMark(sample);
        var text = charset != null ? TextFiles.decode(sample)
                : TextFiles.normalizeLineBreaks(TextFiles.decodeUtf8OrLegacy(sample, 0, sample.length));
        var end = text.length();
        while (end > 0 && (text.charAt(end - 1) == '\n' || text.charAt(end - 1) == '\0')) {
            end--;
        }
        return text.substring(0, end);
    }

    /**
     * Encodes the text of a plain text sample.
     *
     * @param text the cue text, with any line breaks
     * @return the UTF-8 bytes
     */
    public static byte[] encode(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Returns the index of the first null byte from a position.
     *
     * @param data the bytes
     * @param from the first index searched
     * @return the index, or {@code -1} when there is none
     */
    private static int indexOfNull(byte[] data, int from) {
        for (var index = from; index < data.length; index++) {
            if (data[index] == 0) {
                return index;
            }
        }
        return -1;
    }
}

package com.github.auties00.smalt.internal.tags;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.StandardTag;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads and writes the 128-byte ID3v1 and ID3v1.1 tag found at the end of MP3 files.
 *
 * <p>The tag is {@code "TAG"}, a 30-byte title, artist and album, a 4-byte year, a 30-byte
 * comment whose last two bytes hold a zero and the track number in version 1.1, and a genre
 * code. Text is ISO-8859-1, padded with NUL or space characters.
 *
 * <p>An enhanced {@code TAG+} block of 227 bytes may precede the tag: it continues the title, artist and album
 * with 60 more characters each, and holds a speed, a free-text genre and a start and an end time.
 */
public final class Id3v1Tag {
    /**
     * The size of the tag, in bytes.
     */
    public static final int SIZE = 128;

    /**
     * The size of the enhanced {@code TAG+} block that may precede the tag, in bytes.
     */
    public static final int ENHANCED_SIZE = 227;
    private Id3v1Tag() {
        throw new AssertionError();
    }

    /**
     * Returns whether bytes hold an ID3v1 tag.
     *
     * @param data the bytes
     * @param offset the index of the candidate's first byte
     * @return {@code true} when {@code "TAG"} starts there and 128 bytes are available
     */
    public static boolean isTag(byte[] data, int offset) {
        return offset >= 0 && offset + SIZE <= data.length && TagIo.matches(data, offset, "TAG");
    }

    /**
     * Decodes a tag.
     *
     * @param data the bytes
     * @param offset the index of the tag's first byte
     * @return the non-empty fields as entries
     */
    public static List<MediaTags.Entry> parse(byte[] data, int offset) throws MediaException.Malformed {
        return parse(data, offset, null);
    }

    /**
     * Decodes a tag and the enhanced {@code TAG+} block that precedes it.
     *
     * <p>The block's title, artist and album continue the tag's 30-byte fields, so each is appended to the tag's
     * field when that field is full; its free-text genre, when present, replaces the genre the tag's code names.
     *
     * @param data the bytes of the tag
     * @param offset the index of the tag's first byte
     * @param enhanced the 227 bytes of the enhanced block, or {@code null} without one
     * @return the non-empty fields as entries
     */
    public static List<MediaTags.Entry> parse(byte[] data, int offset, byte[] enhanced)
            throws MediaException.Malformed {
        var result = new ArrayList<MediaTags.Entry>();
        var extended = enhanced != null && isEnhanced(enhanced, 0);
        add(result, StandardTag.TITLE, extended ? joined(data, offset + 3, enhanced, 4) : text(data, offset + 3, 30));
        add(result, StandardTag.ARTIST, extended ? joined(data, offset + 33, enhanced, 64)
                : text(data, offset + 33, 30));
        add(result, StandardTag.ALBUM, extended ? joined(data, offset + 63, enhanced, 124)
                : text(data, offset + 63, 30));
        add(result, StandardTag.DATE, text(data, offset + 93, 4));
        if (data[offset + 125] == 0 && data[offset + 126] != 0) {
            add(result, StandardTag.COMMENT, text(data, offset + 97, 28));
            add(result, StandardTag.TRACK, Integer.toString(data[offset + 126] & 0xFF));
        } else {
            add(result, StandardTag.COMMENT, text(data, offset + 97, 30));
        }
        var genre = extended ? text(enhanced, 185, 30) : "";
        if (genre.isBlank()) {
            genre = Id3Genres.name(data[offset + 127] & 0xFF);
        }
        if (genre != null) {
            add(result, StandardTag.GENRE, genre);
        }
        return result;
    }

    /**
     * Returns whether bytes hold an enhanced {@code TAG+} block.
     *
     * @param data the bytes
     * @param offset the index of the candidate's first byte
     * @return {@code true} when {@code "TAG+"} starts there and 227 bytes are available
     */
    public static boolean isEnhanced(byte[] data, int offset) {
        return offset >= 0 && offset + ENHANCED_SIZE <= data.length && TagIo.matches(data, offset, "TAG+");
    }

    /**
     * Encodes the enhanced {@code TAG+} block that goes before the tag {@link #encode(MediaTags)} writes.
     *
     * <p>The block is {@code "TAG+"}, the 60 characters of the title, artist and album that follow the 30 the
     * tag holds, a speed byte, a 30-character free-text genre and a start and an end time of six characters
     * ({@code mmm:ss}). It is written when the tags have a title, artist or album longer than 30 bytes, or a
     * genre without an ID3v1 code, or when the file already had one, whose speed and times it keeps.
     *
     * @param tags the tags to encode
     * @param previous the 227 bytes of the file's block, or {@code null} without one
     * @return the 227 bytes of the block, or {@code null} when none is needed
     */
    public static byte[] encodeEnhanced(MediaTags tags, byte[] previous) {
        var title = tags.get(StandardTag.TITLE).orElse("").getBytes(StandardCharsets.ISO_8859_1);
        var artist = tags.get(StandardTag.ARTIST).orElse("").getBytes(StandardCharsets.ISO_8859_1);
        var album = tags.get(StandardTag.ALBUM).orElse("").getBytes(StandardCharsets.ISO_8859_1);
        var genre = tags.get(StandardTag.GENRE).orElse("");
        var kept = previous != null && isEnhanced(previous, 0);
        var needed = title.length > 30 || artist.length > 30 || album.length > 30
                || !genre.isBlank() && Id3Genres.code(genre) < 0;
        if (!needed && !kept) {
            return null;
        }
        var data = new byte[ENHANCED_SIZE];
        data[0] = 'T';
        data[1] = 'A';
        data[2] = 'G';
        data[3] = '+';
        rest(data, 4, title);
        rest(data, 64, artist);
        rest(data, 124, album);
        if (kept) {
            data[184] = previous[184];
            System.arraycopy(previous, 215, data, 215, 12);
        }
        put(data, 185, 30, genre);
        return data;
    }

    /**
     * Copies the bytes of a field past the 30 the tag holds into the enhanced block.
     *
     * @param data the block
     * @param offset the index of the 60-byte field
     * @param value the ISO-8859-1 bytes of the whole value
     */
    private static void rest(byte[] data, int offset, byte[] value) {
        if (value.length > 30) {
            System.arraycopy(value, 30, data, offset, Math.min(60, value.length - 30));
        }
    }

    /**
     * Decodes a 30-byte tag field continued by a 60-byte field of the enhanced block.
     *
     * @param data the bytes of the tag
     * @param offset the index of the tag field
     * @param enhanced the bytes of the enhanced block
     * @param extension the index of the block field
     * @return the joined text, without trailing spaces; the tag field alone when it is not full
     */
    private static String joined(byte[] data, int offset, byte[] enhanced, int extension) {
        for (var index = offset; index < offset + 30; index++) {
            if (data[index] == 0) {
                return text(data, offset, 30);
            }
        }
        var head = new String(data, offset, 30, StandardCharsets.ISO_8859_1);
        return (head + raw(enhanced, extension, 60)).strip();
    }

    /**
     * Decodes a tag into the fields a demuxer reports, keyed by the ID3v2.3 frame identifier of
     * each field: {@code TIT2}, {@code TPE1}, {@code TALB}, {@code TYER}, {@code COMM},
     * {@code TRCK} and {@code TCON}.
     *
     * @param data the bytes
     * @param offset the index of the tag's first byte
     * @return the non-empty fields in tag order
     */
    public static Map<String, String> fields(byte[] data, int offset) throws MediaException.Malformed {
        var fields = new LinkedHashMap<String, String>();
        for (var entry : parse(data, offset)) {
            var key = switch (StandardTag.fromName(entry.key()).orElseThrow()) {
                case TITLE -> "TIT2";
                case ARTIST -> "TPE1";
                case ALBUM -> "TALB";
                case DATE -> "TYER";
                case COMMENT -> "COMM";
                case TRACK -> "TRCK";
                default -> "TCON";
            };
            fields.put(key, entry.value());
        }
        return fields;
    }

    /**
     * Encodes a version 1.1 tag from the first values of the standard tags.
     *
     * @param tags the tags to encode
     * @return the 128 bytes of the tag
     */
    public static byte[] encode(MediaTags tags) {
        var data = new byte[SIZE];
        data[0] = 'T';
        data[1] = 'A';
        data[2] = 'G';
        put(data, 3, 30, tags.get(StandardTag.TITLE).orElse(""));
        put(data, 33, 30, tags.get(StandardTag.ARTIST).orElse(""));
        put(data, 63, 30, tags.get(StandardTag.ALBUM).orElse(""));
        put(data, 93, 4, tags.get(StandardTag.DATE).orElse(""));
        var track = tags.trackNumber();
        if (track.isPresent() && track.getAsInt() > 0 && track.getAsInt() < 256) {
            put(data, 97, 28, tags.get(StandardTag.COMMENT).orElse(""));
            data[126] = (byte) track.getAsInt();
        } else {
            put(data, 97, 30, tags.get(StandardTag.COMMENT).orElse(""));
        }
        var genre = tags.get(StandardTag.GENRE).map(Id3Genres::code).orElse(-1);
        data[127] = (byte) (genre >= 0 ? genre : 255);
        return data;
    }

    /**
     * Returns whether a set of tags has a value an ID3v1 tag can hold.
     *
     * @param tags the tags to test
     * @return {@code true} when a title, artist, album, date, comment, track or genre is present
     */
    public static boolean hasFields(MediaTags tags) {
        for (var tag : new StandardTag[]{StandardTag.TITLE, StandardTag.ARTIST, StandardTag.ALBUM, StandardTag.DATE,
                StandardTag.COMMENT, StandardTag.TRACK, StandardTag.GENRE}) {
            if (tags.get(tag).isPresent()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Adds a non-blank field.
     *
     * @param result the target
     * @param tag the standard tag the field stores
     * @param value the field text, trimmed; a blank value is ignored
     */
    private static void add(List<MediaTags.Entry> result, StandardTag tag, String value)
            throws MediaException.Malformed {
        if (!value.isBlank()) {
            result.add(TagEntries.entry(tag.key(), value));
        }
    }

    /**
     * Decodes a fixed-size field.
     *
     * @param data the bytes
     * @param offset the index of the field
     * @param length the size of the field
     * @return the text up to the first NUL, without trailing spaces
     */
    private static String text(byte[] data, int offset, int length) {
        return raw(data, offset, length).strip();
    }

    /**
     * Decodes a fixed-size field, keeping its spaces.
     *
     * @param data the bytes
     * @param offset the index of the field
     * @param length the size of the field
     * @return the text up to the first NUL
     */
    private static String raw(byte[] data, int offset, int length) {
        var end = offset;
        while (end < offset + length && data[end] != 0) {
            end++;
        }
        return new String(data, offset, end - offset, StandardCharsets.ISO_8859_1);
    }

    /**
     * Encodes a fixed-size field, truncating it and replacing characters ISO-8859-1 lacks.
     *
     * @param data the destination
     * @param offset the index of the field
     * @param length the size of the field
     * @param value the text
     */
    private static void put(byte[] data, int offset, int length, String value) {
        var bytes = value.getBytes(StandardCharsets.ISO_8859_1);
        System.arraycopy(bytes, 0, data, offset, Math.min(length, bytes.length));
    }
}

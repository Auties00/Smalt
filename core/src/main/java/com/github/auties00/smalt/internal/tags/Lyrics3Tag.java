package com.github.auties00.smalt.internal.tags;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.StandardTag;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Reads and rewrites the Lyrics3 blocks found between the audio of an MP3 file and its ID3v1 tag.
 *
 * <p>A Lyrics3 v1 block is {@code "LYRICSBEGIN"}, at most 5100 bytes of lyrics and {@code "LYRICSEND"}. A
 * Lyrics3 v2.00 block is {@code "LYRICSBEGIN"}, a sequence of fields, each a three-letter identifier, a
 * five-digit decimal size and that many bytes of data, then a six-digit decimal size of the block up to the
 * fields' end and {@code "LYRICS200"}. The fields the specification defines are {@code IND} (three flag
 * characters: lyrics present, timestamps in the lyrics, not for random selection), {@code LYR} (the lyrics,
 * lines separated by CR LF, each optionally preceded by {@code [mm:ss]} timestamps), {@code INF} (additional
 * information), {@code AUT} (the lyrics or music author), {@code EAL}, {@code EAR} and {@code ETT} (the
 * extended album, artist and title, which the 30-byte ID3v1 fields truncate) and {@code IMG} (image links).
 * Text is ISO-8859-1.
 *
 * <p>The fields are read as {@link StandardTag#LYRICS} (CR LF line breaks turned into line feeds),
 * {@link StandardTag#COMMENT}, {@link StandardTag#LYRICIST}, {@link StandardTag#ALBUM}, {@link StandardTag#ARTIST}
 * and {@link StandardTag#TITLE}, each without its surrounding whitespace; {@code IND}, {@code IMG} and fields of
 * other identifiers are not read and are kept by a rewrite when unknown items are preserved.
 */
final class Lyrics3Tag {
    /**
     * The marker that starts a block.
     */
    private static final String BEGIN = "LYRICSBEGIN";

    /**
     * The marker that ends a v1 block.
     */
    private static final String END_V1 = "LYRICSEND";

    /**
     * The marker that ends a v2.00 block.
     */
    private static final String END_V2 = "LYRICS200";

    /**
     * The largest lyrics a v1 block holds, in bytes.
     */
    private static final int MAX_V1_TEXT = 5100;

    /**
     * The largest field data, bounded by its five-digit size.
     */
    private static final int MAX_FIELD = 99_999;

    /**
     * The largest extended album, artist and title, in characters, as the specification bounds them.
     */
    private static final int MAX_EXTENDED = 250;

    /**
     * A timestamp of the form the specification puts before a lyrics line.
     */
    private static final Pattern TIMESTAMP = Pattern.compile("\\[\\d{2}:\\d{2}]");

    /**
     * Whether the block is a v1 block.
     */
    private final boolean v1;

    /**
     * The fields, in block order; a v1 block has one {@code LYR} field.
     */
    private final List<Field> fields;

    /**
     * Creates a parsed block.
     *
     * @param v1 whether the block is a v1 block
     * @param fields the fields, in block order
     */
    private Lyrics3Tag(boolean v1, List<Field> fields) {
        this.v1 = v1;
        this.fields = List.copyOf(fields);
    }

    /**
     * Parses a block.
     *
     * <p>A v2.00 field whose identifier or size is not well formed, or that runs past the fields, ends the
     * parse; the fields before it are kept.
     *
     * @param block the bytes of the block, from {@code "LYRICSBEGIN"} to its end marker
     * @return the block
     */
    static Lyrics3Tag parse(byte[] block) {
        var fields = new ArrayList<Field>();
        if (TagIo.isLyrics3v1(block)) {
            var text = latin1(block, BEGIN.length(), Math.max(0, block.length - BEGIN.length() - END_V1.length()));
            fields.add(new Field("LYR", text));
            return new Lyrics3Tag(true, fields);
        }
        var end = block.length - 6 - END_V2.length();
        var offset = BEGIN.length();
        while (offset + 8 <= end) {
            var id = latin1(block, offset, 3);
            var size = digits(block, offset + 3, 5);
            if (!isIdentifier(id) || size < 0 || offset + 8 + size > end) {
                break;
            }
            fields.add(new Field(id, latin1(block, offset + 8, size)));
            offset += 8 + size;
        }
        return new Lyrics3Tag(false, fields);
    }

    /**
     * {@return whether the block is a v1 block}
     */
    boolean isV1() {
        return v1;
    }

    /**
     * Returns the fields the block stores as standard tags.
     *
     * @return the non-blank fields as entries, in block order
     */
    List<MediaTags.Entry> entries() throws MediaException.Malformed {
        var result = new ArrayList<MediaTags.Entry>();
        for (var field : fields) {
            var tag = tagOf(field.id());
            if (tag == null || field.value().isBlank()) {
                continue;
            }
            var value = (tag == StandardTag.LYRICS ? field.value().replace("\r\n", "\n") : field.value()).strip();
            result.add(TagEntries.entry(tag.key(), value));
        }
        return result;
    }

    /**
     * Encodes the block that replaces this one.
     *
     * <p>A v1 block stays a v1 block holding the first lyrics value while it fits the 5100 bytes such a block holds and
     * contains no marker, and is dropped without lyrics; otherwise, and for a v2.00 block, the result is a v2.00 block
     * holding {@code IND}, then {@code LYR}, {@code INF}, {@code AUT}, {@code EAL}, {@code EAR} and {@code ETT} from
     * the first value of the lyrics, comment, lyricist, album, artist and title, then the {@code IMG} and unknown
     * fields of this block when {@code preserveUnknown} is set. Characters ISO-8859-1 lacks become {@code '?'}; the
     * extended album, artist and title are cut to 250 characters and the other fields to the 99999 bytes a field holds.
     * The {@code IND} flags state whether lyrics are present and whether they hold timestamps (kept from this block
     * while the lyrics do not change), and keep this block's random-selection flag.
     *
     * @param tags the tags to store
     * @param preserveUnknown whether the {@code IMG} and unknown fields are kept
     * @return the block, or {@code null} when it would store nothing
     */
    byte[] encode(MediaTags tags, boolean preserveUnknown) {
        var lyrics = tags.get(StandardTag.LYRICS).map(value -> value.replace("\r\n", "\n").replace("\n", "\r\n"))
                .orElse(null);
        if (v1 && (lyrics == null || lyrics.isEmpty())) {
            return null;
        }
        if (v1 && lyrics.length() <= MAX_V1_TEXT && !lyrics.contains("LYRICS")) {
            return (BEGIN + latin1Safe(lyrics) + END_V1).getBytes(StandardCharsets.ISO_8859_1);
        }
        var written = new ArrayList<Field>();
        if (lyrics != null && !lyrics.isEmpty()) {
            written.add(new Field("LYR", cut(lyrics, MAX_FIELD)));
        }
        add(written, "INF", tags, StandardTag.COMMENT, MAX_FIELD);
        add(written, "AUT", tags, StandardTag.LYRICIST, MAX_FIELD);
        add(written, "EAL", tags, StandardTag.ALBUM, MAX_EXTENDED);
        add(written, "EAR", tags, StandardTag.ARTIST, MAX_EXTENDED);
        add(written, "ETT", tags, StandardTag.TITLE, MAX_EXTENDED);
        if (preserveUnknown) {
            for (var field : fields) {
                if (!field.id().equals("IND") && tagOf(field.id()) == null) {
                    written.add(new Field(field.id(), cut(field.value(), MAX_FIELD)));
                }
            }
        }
        if (written.isEmpty()) {
            return null;
        }
        written.addFirst(new Field("IND", indications(lyrics)));
        var body = new StringBuilder(BEGIN);
        for (var field : written) {
            var value = latin1Safe(field.value());
            body.append(field.id()).append(String.format("%05d", value.length())).append(value);
        }
        body.append(String.format("%06d", body.length())).append(END_V2);
        return body.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    /**
     * Builds the {@code IND} field data.
     *
     * @param lyrics the new lyrics with CR LF line breaks, or {@code null}
     * @return the three flag characters
     */
    private String indications(String lyrics) {
        String previous = null;
        String previousLyrics = null;
        for (var field : fields) {
            if (field.id().equals("IND") && previous == null) {
                previous = field.value();
            } else if (field.id().equals("LYR") && previousLyrics == null) {
                previousLyrics = field.value();
            }
        }
        var present = lyrics != null && !lyrics.isEmpty();
        char timestamps;
        if (!present) {
            timestamps = '0';
        } else if (lyrics.equals(previousLyrics) && previous != null && previous.length() >= 2) {
            timestamps = previous.charAt(1) == '1' ? '1' : '0';
        } else {
            timestamps = TIMESTAMP.matcher(lyrics).find() ? '1' : '0';
        }
        var random = previous != null && previous.length() >= 3 && previous.charAt(2) == '1' ? '1' : '0';
        return "" + (present ? '1' : '0') + timestamps + random;
    }

    /**
     * Adds the field of a standard tag when the tags hold a non-blank value of it.
     *
     * @param written receives the field
     * @param id the field identifier
     * @param tags the tags to store
     * @param tag the standard tag the field stores
     * @param max the largest number of characters stored
     */
    private static void add(List<Field> written, String id, MediaTags tags, StandardTag tag, int max) {
        var value = tags.get(tag).orElse("");
        if (!value.isBlank()) {
            written.add(new Field(id, cut(value, max)));
        }
    }

    /**
     * Returns the standard tag a field stores.
     *
     * @param id the field identifier
     * @return the tag, or {@code null} for {@code IND}, {@code IMG} and unknown fields
     */
    private static StandardTag tagOf(String id) {
        return switch (id) {
            case "LYR" -> StandardTag.LYRICS;
            case "INF" -> StandardTag.COMMENT;
            case "AUT" -> StandardTag.LYRICIST;
            case "EAL" -> StandardTag.ALBUM;
            case "EAR" -> StandardTag.ARTIST;
            case "ETT" -> StandardTag.TITLE;
            default -> null;
        };
    }

    /**
     * Returns whether text is a field identifier: three upper-case letters or digits.
     *
     * @param id the candidate
     * @return {@code true} for a well-formed identifier
     */
    private static boolean isIdentifier(String id) {
        for (var index = 0; index < id.length(); index++) {
            var c = id.charAt(index);
            if (!(c >= 'A' && c <= 'Z' || c >= '0' && c <= '9')) {
                return false;
            }
        }
        return id.length() == 3;
    }

    /**
     * Reads a fixed-width decimal number.
     *
     * @param data the bytes
     * @param offset the index of the first digit
     * @param length the number of digits
     * @return the number, or {@code -1} when a byte is not a digit
     */
    private static int digits(byte[] data, int offset, int length) {
        var value = 0;
        for (var index = offset; index < offset + length; index++) {
            if (data[index] < '0' || data[index] > '9') {
                return -1;
            }
            value = value * 10 + data[index] - '0';
        }
        return value;
    }

    /**
     * Decodes ISO-8859-1 text.
     *
     * @param data the bytes
     * @param offset the index of the first byte
     * @param length the number of bytes
     * @return the text
     */
    private static String latin1(byte[] data, int offset, int length) {
        return new String(data, offset, length, StandardCharsets.ISO_8859_1);
    }

    /**
     * Replaces the characters ISO-8859-1 lacks with {@code '?'}, so that the text has one byte per character.
     *
     * @param text the text to make storable
     * @return the text as ISO-8859-1 stores it
     */
    private static String latin1Safe(String text) {
        return new String(text.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.ISO_8859_1);
    }

    /**
     * Cuts text to a number of characters, never between the two halves of a surrogate pair.
     *
     * @param text the text to cut
     * @param max the largest number of characters
     * @return the text, or its first characters
     */
    private static String cut(String text, int max) {
        if (text.length() <= max) {
            return text;
        }
        var end = Character.isHighSurrogate(text.charAt(max - 1)) ? max - 1 : max;
        return text.substring(0, end);
    }

    /**
     * Holds one field.
     *
     * @param id the three-letter identifier
     * @param value the data, decoded as ISO-8859-1
     */
    private record Field(String id, String value) {
    }
}

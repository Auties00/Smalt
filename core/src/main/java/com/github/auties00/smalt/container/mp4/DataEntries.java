package com.github.auties00.smalt.container.mp4;

import com.github.auties00.smalt.internal.io.FourCc;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Track;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;

/**
 * Describes the sample entries of the {@link Codec#DATA} tracks the MP4 muxers write and the demuxer reads back:
 * timed metadata (ISO/IEC 14496-12 clause 12.3: {@code mett}, {@code metx} and {@code urim} entries under the
 * {@code meta} handler with a null media header), plain text ({@code stxt} under the {@code text} handler and
 * {@code sbtt} under the {@code subt} handler, ISO/IEC 14496-12 clauses 12.5 and 12.6), QuickTime metadata
 * ({@code mebx}), GoPro metadata ({@code gpmd}), camera motion metadata ({@code camm}) and any other entry a demuxer
 * read, and ID3 timed metadata.
 *
 * <p>A track names its entry with its {@linkplain DataTrack#format() format}, a four-character sample entry type,
 * and the entry's fields and boxes after the data reference index with its configuration, as
 * {@link Mp4Demuxer} returns them. Its handler type is the track's {@linkplain DataTrack#handler() handler} when that
 * is a four-character code of a data handler, else {@code camm} for a {@code camm} entry, {@code text} for an
 * {@code stxt} entry, {@code subt} for an {@code sbtt} entry and {@code meta} otherwise; a track under the
 * {@code subt} handler gets the subtitle media header ({@code sthd}), the others a null media header.
 * A track without a format whose handler is {@code id3}, as the transport stream demuxer returns ID3 timed metadata,
 * becomes a {@code urim} entry whose URI is {@value #ID3_URI}, the scheme that identifies ID3v2 timed metadata in
 * ISO base media files (AOMedia, "Carriage of ID3 Timed Metadata in CMAF"); the demuxer gives such a track the
 * {@code id3} handler back.
 */
final class DataEntries {
    /**
     * The URI that identifies ID3v2 timed metadata.
     */
    static final String ID3_URI = "https://aomedia.org/emsg/ID3";

    /**
     * The handler the transport stream demuxer gives ID3 timed metadata.
     */
    private static final String ID3_HANDLER = "id3";

    /**
     * The text metadata sample entry ({@code mett}).
     */
    private static final int METT = 0x6D657474;

    /**
     * The XML metadata sample entry ({@code metx}).
     */
    private static final int METX = 0x6D657478;

    /**
     * The simple text sample entry ({@code stxt}).
     */
    private static final int STXT = 0x73747874;

    /**
     * The text subtitle sample entry ({@code sbtt}).
     */
    private static final int SBTT = 0x73627474;

    /**
     * The QuickTime metadata sample entry ({@code mebx}).
     */
    private static final int MEBX = 0x6D656278;

    /**
     * The metadata key table box of a {@code mebx} entry ({@code keys}).
     */
    private static final int KEYS = 0x6B657973;

    /**
     * The camera motion metadata sample entry and handler ({@code camm}).
     */
    private static final int CAMM = 0x63616D6D;

    private DataEntries() {
        throw new AssertionError();
    }

    /**
     * Checks that a data track names an entry the muxers can write.
     *
     * @param track the data track to check
     * @throws IllegalArgumentException if the track names neither a format nor the ID3 handler, its format is not
     * four characters, is the entry of a codec Smalt reads as text or captions ({@code tx3g}, {@code text},
     * {@code wvtt}, {@code stpp}, {@code c608}, {@code c708}, {@code mp4s}), or the configuration of a
     * {@code mett}, {@code stxt}, {@code sbtt}, {@code metx}, {@code urim} or {@code mebx} entry lacks the strings or
     * box ISO/IEC 14496-12 and the QuickTime file format require
     */
    static void validate(Track track) {
        if (!(track instanceof DataTrack data)) {
            throw new IllegalArgumentException("a data track of codec " + track.codec() + " must be a DataTrack");
        }
        var format = data.format().orElse(null);
        if (format == null) {
            if (!isId3(data)) {
                throw new IllegalArgumentException("data track " + track.id() + " needs the sample entry type of"
                        + " its format, or the id3 handler");
            }
            return;
        }
        if (format.length() != 4 || !format.chars().allMatch(character -> character >= 0x20 && character < 0x7F)) {
            throw new IllegalArgumentException("the format of data track " + track.id() + " is not a sample entry"
                    + " type: " + format);
        }
        var type = FourCc.of(format);
        switch (type) {
            case SampleEntry.TX3G, SampleEntry.TEXT, SampleEntry.WVTT, SampleEntry.STPP, SampleEntry.C608,
                 SampleEntry.C708, SampleEntry.MP4S -> throw new IllegalArgumentException("data track " + track.id()
                    + " names the sample entry of a text or caption codec: " + format);
            default -> {
            }
        }
        var content = data.codecConfig().orElse(new byte[0]);
        var problem = switch (type) {
            case METT, STXT, SBTT -> boxesAfterStrings(content, 2) ? null : "a content encoding and a MIME type";
            case METX -> boxesAfterStrings(content, 3) ? null : "a content encoding, a namespace and a schema location";
            case BoxTypes.URIM -> holdsBox(content, BoxTypes.URI) ? null : "a URI box";
            case MEBX -> holdsBox(content, KEYS) ? null : "a metadata key table box";
            default -> null;
        };
        if (problem != null) {
            throw new IllegalArgumentException("the configuration of the " + format + " entry of data track "
                    + track.id() + " needs " + problem);
        }
    }

    /**
     * Returns the sample entry type of a data track.
     *
     * @param track a track {@link #validate} accepted
     * @return the type
     */
    static int entryType(DataTrack track) {
        return track.format().map(FourCc::of).orElse(BoxTypes.URIM);
    }

    /**
     * Returns the handler type of a data track.
     *
     * @param track a track {@link #validate} accepted
     * @return the handler type
     */
    static int handlerType(DataTrack track) {
        var handler = track.handler().orElse("");
        if (handler.length() == 4 && handler.chars().allMatch(character -> character >= 0x20 && character < 0x7F)) {
            var type = FourCc.of(handler);
            if (type != BoxTypes.VIDE && type != BoxTypes.SOUN && type != BoxTypes.PICT && type != BoxTypes.AUXV) {
                return type;
            }
        }
        return switch (entryType(track)) {
            case CAMM -> CAMM;
            case STXT -> BoxTypes.TEXT;
            case SBTT -> BoxTypes.SUBT;
            default -> BoxTypes.META;
        };
    }

    /**
     * Returns the fields and boxes of the sample entry of a data track, after its data reference index.
     *
     * @param track a track {@link #validate} accepted
     * @return the bytes: the configuration, or for ID3 timed metadata the {@code uri } box naming its scheme
     */
    static byte[] entryContent(DataTrack track) {
        if (track.format().isPresent()) {
            return track.codecConfig().orElse(new byte[0]);
        }
        var uri = (ID3_URI + '\0').getBytes(StandardCharsets.US_ASCII);
        var box = new byte[12 + uri.length];
        putU32(box, 0, box.length);
        putU32(box, 4, BoxTypes.URI);
        System.arraycopy(uri, 0, box, 12, uri.length);
        return box;
    }

    /**
     * Returns whether the fields of a {@code urim} entry name the ID3 timed metadata scheme.
     *
     * @param format the sample entry type
     * @param content the fields and boxes after the data reference index, or {@code null}
     * @return whether the entry carries ID3 timed metadata
     */
    static boolean isId3Entry(int format, byte[] content) {
        if (format != BoxTypes.URIM || content == null) {
            return false;
        }
        var position = 0;
        while (position + 8 <= content.length) {
            var size = (int) u32(content, position);
            if (size < 8 || size > content.length - position) {
                return false;
            }
            if ((int) u32(content, position + 4) == BoxTypes.URI && size > 12) {
                var end = position + size;
                while (end > position + 12 && content[end - 1] == 0) {
                    end--;
                }
                return new String(content, position + 12, end - position - 12, StandardCharsets.UTF_8).equals(ID3_URI);
            }
            position += size;
        }
        return false;
    }

    /**
     * Returns whether a track without a format is ID3 timed metadata.
     */
    private static boolean isId3(DataTrack track) {
        return track.handler().map(handler -> handler.toLowerCase(Locale.ROOT).equals(ID3_HANDLER)).orElse(false);
    }

    /**
     * Returns whether entry content holds a number of null-terminated UTF-8 strings followed by well-formed boxes.
     */
    private static boolean boxesAfterStrings(byte[] content, int strings) {
        var position = 0;
        for (var index = 0; index < strings; index++) {
            while (position < content.length && content[position] != 0) {
                position++;
            }
            if (position == content.length) {
                return false;
            }
            position++;
        }
        return wellFormedBoxes(Arrays.copyOfRange(content, position, content.length));
    }

    /**
     * Returns whether entry content is a sequence of well-formed boxes holding one of a type.
     */
    private static boolean holdsBox(byte[] content, int type) {
        if (!wellFormedBoxes(content)) {
            return false;
        }
        for (var position = 0; position < content.length; position += (int) u32(content, position)) {
            if ((int) u32(content, position + 4) == type) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns whether bytes are a sequence of boxes with 32-bit sizes that ends where the bytes end.
     */
    private static boolean wellFormedBoxes(byte[] content) {
        var position = 0;
        while (position < content.length) {
            if (content.length - position < 8) {
                return false;
            }
            var size = u32(content, position);
            if (size < 8 || size > content.length - position) {
                return false;
            }
            position += (int) size;
        }
        return true;
    }

    /**
     * Reads a 32-bit big-endian value.
     */
    private static long u32(byte[] data, int offset) {
        return (data[offset] & 0xFFL) << 24 | (data[offset + 1] & 0xFF) << 16 | (data[offset + 2] & 0xFF) << 8
                | data[offset + 3] & 0xFF;
    }

    /**
     * Stores a 32-bit big-endian value.
     */
    private static void putU32(byte[] out, int offset, int value) {
        out[offset] = (byte) (value >>> 24);
        out[offset + 1] = (byte) (value >>> 16);
        out[offset + 2] = (byte) (value >>> 8);
        out[offset + 3] = (byte) value;
    }
}

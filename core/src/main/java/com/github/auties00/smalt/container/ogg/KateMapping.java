package com.github.auties00.smalt.container.ogg;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.container.internal.Annotations;
import com.github.auties00.smalt.container.internal.Languages;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.header.XiphLacing;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Implements the Ogg mapping of the Kate (Karaoke And Text Encapsulation) format of libkate's bitstream
 * documentation ("Format", "Granule encoding" and the header and data packet pages), so that Kate streams are
 * described, timestamped and remuxed as {@link Codec#KATE} tracks.
 *
 * <p>Every Kate header packet starts with its type byte (0x80 to 0xFF), the magic {@code "kate\0\0\0"} and a
 * reserved byte. The identification header (type 0x80) gives the number of header packets, the granule shift, the
 * granule rate and the default language; the comment header (type 0x81) holds Vorbis comments, which become stream
 * metadata. The header packets are Xiph-laced into the track's configuration, the form of the Matroska
 * {@code S_KATE} {@code CodecPrivate}.
 *
 * <p>Unlike the audio and video mappings, a Kate granule position marks the start of the event of the packet its page
 * ends with: its high bits (above the granule shift) the start of the earliest event still active, its low bits the
 * offset from there, at the granule rate. Each data packet stands on its own page, so a packet is stamped with the
 * time of its page's granule position; a text packet (type 0x00) lasts the duration it declares, the keepalive
 * (0x01) and end (0x7F) packets last nothing. Seeking lands on the earliest event still active at the target.
 */
final class KateMapping extends OggMapping {
    /**
     * The size of the type byte, magic and reserved byte that open every header packet.
     */
    private static final int HEADER_PREFIX = 9;

    /**
     * The size of the identification header.
     */
    private static final int ID_HEADER_SIZE = 64;

    /**
     * The type of a text data packet.
     */
    private static final int TEXT_PACKET = 0x00;

    /**
     * The largest number of header packets kept; the identification header's count is one byte.
     */
    private static final int MAX_HEADERS = 255;

    /**
     * The header packets, the first {@link #headerCount} of them filled.
     */
    private byte[][] headers = new byte[1][];

    /**
     * The number of header packets the identification header declares, 1 until it is read.
     */
    private int headerCount = 1;

    /**
     * The number of low granule position bits holding the offset from the earliest active event.
     */
    private int granuleShift;

    /**
     * The duration of one granule unit, the inverted granule rate.
     */
    private Rational timeBase = Rational.MILLISECONDS;

    /**
     * The default language of the stream as a BCP 47 tag, or {@code null}.
     */
    private String language;

    /**
     * Returns whether a packet is the identification header of a Kate stream.
     *
     * @param packet the first packet of a stream
     * @return {@code true} when it starts with {@code 0x80} and the magic {@code "kate\0\0\0"}
     */
    static boolean isIdentification(byte[] packet) {
        return packet.length >= 8 && (packet[0] & 0xFF) == 0x80 && startsWith(packet, 1, "kate\0\0\0");
    }

    @Override
    int headerCount() {
        return headerCount;
    }

    @Override
    boolean isHeader(int index, byte[] packet) {
        return index < headerCount && packet.length > 0 && (packet[0] & 0x80) != 0;
    }

    @Override
    void header(int index, byte[] packet, MediaLimits limits, Map<String, String> metadata)
            throws MediaException.Malformed {
        if (packet.length < HEADER_PREFIX || (packet[0] & 0xFF) != 0x80 + index || !startsWith(packet, 1, "kate\0\0\0")) {
            throw new MediaException.Malformed("Kate header " + (index + 1) + " is invalid");
        }
        if (index == 0) {
            identification(packet);
        } else if (index == 1 && metadata != null) {
            try {
                Annotations.readVorbisComments(packet, HEADER_PREFIX, packet.length - HEADER_PREFIX, metadata,
                        annotations);
            } catch (MediaException.Malformed ignored) {
                // comments are optional; a damaged comment header does not prevent demuxing
            }
        }
        headers[index] = packet;
    }

    /**
     * Reads the identification header.
     *
     * @param packet the header, type 0x80
     * @throws MediaException.Malformed if it is truncated, declares no header packets, or has no granule rate
     */
    private void identification(byte[] packet) throws MediaException.Malformed {
        if (packet.length < ID_HEADER_SIZE) {
            throw new MediaException.Malformed("Kate identification header truncated");
        }
        var count = packet[11] & 0xFF;
        if (count == 0) {
            throw new MediaException.Malformed("Kate identification header declares no header packets");
        }
        headerCount = Math.min(count, MAX_HEADERS);
        headers = new byte[headerCount][];
        granuleShift = Math.min(packet[15] & 0xFF, 63);
        var numerator = le32(packet, 24);
        var denominator = le32(packet, 28);
        if (numerator == 0 || denominator == 0) {
            throw new MediaException.Malformed("Kate identification header declares no granule rate");
        }
        timeBase = new Rational(denominator, numerator).reduce();
        var end = 32;
        while (end < 48 && packet[end] != 0) {
            end++;
        }
        var declared = new String(packet, 32, end - 32, StandardCharsets.US_ASCII).replace('_', '-');
        language = declared.isEmpty() ? null : declared;
    }

    /**
     * Reads an unsigned little-endian 32-bit value.
     *
     * @param data the bytes
     * @param offset the index of the first byte
     * @return the value
     */
    private static long le32(byte[] data, int offset) {
        return (data[offset] & 0xFFL) | (data[offset + 1] & 0xFFL) << 8 | (data[offset + 2] & 0xFFL) << 16
                | (data[offset + 3] & 0xFFL) << 24;
    }

    @Override
    Track track(int id, long duration, long skipSamples) {
        var code = language == null ? null : Languages.codeOfTag(language);
        var complete = headers[headers.length - 1] != null;
        return DataTrack.builder().id(id).codec(Codec.KATE).timeBase(timeBase).duration(duration)
                .codecConfig(complete ? XiphLacing.lace(headers) : null)
                .language(code)
                .languageTag(language == null ? null : Languages.declaredTag(language, code == null ? "und" : code))
                .build();
    }

    @Override
    Rational timeBase() {
        return timeBase;
    }

    @Override
    boolean timestamped() {
        return true;
    }

    @Override
    boolean granuleMarksStart() {
        return true;
    }

    @Override
    long packetDuration(byte[] packet) {
        if (packet.length < 17 || (packet[0] & 0xFF) != TEXT_PACKET) {
            return 0;
        }
        var duration = 0L;
        for (var index = 7; index >= 0; index--) {
            duration = duration << 8 | (packet[9 + index] & 0xFF);
        }
        return Math.max(duration, 0);
    }

    @Override
    long granuleToTime(long granule) {
        return (granule >>> granuleShift) + (granuleShift == 0 ? 0 : granule & ((1L << granuleShift) - 1));
    }

    @Override
    long keyframeTime(long granule) {
        return granuleShift == 0 ? granule : granule >>> granuleShift;
    }

    @Override
    long defaultStart() {
        return 0;
    }
}

package com.github.auties00.smalt.container.ts;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.PacketFlag;
import com.github.auties00.smalt.track.PacketSideData;
import com.github.auties00.smalt.track.TrackKind;
import com.github.auties00.smalt.track.VideoTrack;

import java.util.Arrays;
import java.util.EnumSet;

/**
 * Passes every PES payload of a stream through as one packet: ID3 timed metadata, private data,
 * and the streams whose coding this module does not parse.
 *
 * <p>DVB subtitle payloads lose their {@code data_identifier}, {@code subtitle_stream_id} and end marker, so that
 * a packet holds the subtitling segments alone; the payload of a synchronous KLV metadata stream ({@code stream_type
 * 0x15}) that is a run of metadata access unit cells (ISO/IEC 13818-1 clause 2.12.4) loses the cell headers, so that
 * a packet holds the KLV items alone; other payloads pass unchanged.
 *
 * <p>The track is known from the program map entry alone: a {@link DataTrack}, or a video or
 * audio track of {@link Codec#UNKNOWN_VIDEO} or {@link Codec#UNKNOWN_AUDIO} for the video and audio stream types
 * without a parser. Timestamps are the PES ones on the 90 kHz timeline ({@link Packet#NO_TIMESTAMP} when the PES
 * packet has none). A data or audio packet is always a key frame; a video packet is one when its PES packet started
 * with the random access indicator.
 */
final class PesParser extends ElementaryParser {
    /**
     * The handler of an ID3 timed metadata track.
     */
    static final String ID3_HANDLER = "id3";

    /**
     * The handler of an SMPTE KLV metadata track.
     */
    static final String KLV_HANDLER = "klv";

    /**
     * Whether the payloads are DVB subtitling PES data fields, whose {@code data_identifier},
     * {@code subtitle_stream_id} and end marker are removed.
     */
    private final boolean dvbSubtitle;

    /**
     * Whether the payloads may be metadata access unit cells (ISO/IEC 13818-1 clause 2.12.4), which synchronous KLV
     * metadata ({@code stream_type 0x15}) uses.
     */
    private final boolean metadataCells;

    /**
     * Constructs a parser whose track is known.
     *
     * @param entry the program map entry of the stream
     * @param limits the resource bounds
     * @param codec the codec of the track: {@link Codec#DATA} or an unparsed video or audio codec
     * @param handler the handler of a data track, or {@code null}
     */
    PesParser(Psi.StreamEntry entry, MediaLimits limits, Codec codec, String handler) {
        this(entry, limits, codec, handler, null);
    }

    /**
     * Constructs a parser whose track is known and has a configuration.
     *
     * @param entry the program map entry of the stream
     * @param limits the resource bounds
     * @param codec the codec of the track: a data codec or an unparsed video or audio codec
     * @param handler the handler of a data track, or {@code null}
     * @param config the configuration of a data track, or {@code null}
     */
    PesParser(Psi.StreamEntry entry, MediaLimits limits, Codec codec, String handler, byte[] config) {
        super(entry, limits);
        this.dvbSubtitle = codec == Codec.DVB_SUBTITLE;
        this.metadataCells = KLV_HANDLER.equals(handler) && entry.streamType() == 0x15;
        this.track = switch (codec.kind()) {
            case VIDEO -> VideoTrack.builder().id(entry.trackId()).codec(codec).timeBase(NalParser.TIME_BASE)
                    .language(entry.language()).build();
            case AUDIO -> AudioTrack.builder().id(entry.trackId()).codec(codec).timeBase(NalParser.TIME_BASE)
                    .language(entry.language()).build();
            case DATA -> DataTrack.builder().id(entry.trackId()).codec(codec).timeBase(NalParser.TIME_BASE)
                    .language(entry.language()).handler(handler).codecConfig(config).build();
        };
    }

    /**
     * Constructs a parser sharing the track of another.
     *
     * @param other the parser
     */
    private PesParser(PesParser other) {
        super(other.entry, other.limits);
        this.dvbSubtitle = other.dvbSubtitle;
        this.metadataCells = other.metadataCells;
        this.track = other.track;
    }

    @Override
    ElementaryParser fresh() {
        return new PesParser(this);
    }

    @Override
    void accept(Pes pes, TsClock clock, UnitSink sink) {
        if (pes.length() == 0) {
            return;
        }
        var dts = pes.dts() == TsClock.NONE ? Packet.NO_TIMESTAMP : clock.ticks(trackId(), pes.dts(), true);
        var pts = pes.pts() == TsClock.NONE ? Packet.NO_TIMESTAMP : clock.ticks(trackId(), pes.pts(), dts == Packet.NO_TIMESTAMP);
        if (dts == Packet.NO_TIMESTAMP) {
            dts = pts;
        }
        var flags = EnumSet.noneOf(PacketFlag.class);
        if (track.kind() != TrackKind.VIDEO || pes.randomAccess()) {
            flags.add(PacketFlag.KEY);
        }
        if (pes.corrupt()) {
            flags.add(PacketFlag.CORRUPT);
        }
        var start = pes.offset();
        var end = pes.offset() + pes.length();
        if (dvbSubtitle) {
            var data = pes.data();
            if (end - start >= 2 && (data[start] & 0xFF) == 0x20) {
                start += 2;
            }
            end = start + segmentsLength(data, start, end);
            if (end == start) {
                return;
            }
        }
        var payload = metadataCells ? cellData(pes.data(), start, end) : null;
        if (payload == null) {
            payload = Arrays.copyOfRange(pes.data(), start, end);
        }
        sink.accept(new Packet(trackId(), payload, pts, dts, Packet.UNKNOWN_DURATION, flags, PacketSideData.NONE), pes.fileOffset());
    }

    @Override
    void flush(TsClock clock, UnitSink sink) {
    }

    /**
     * Joins the data of the metadata access unit cells (ISO/IEC 13818-1 clause 2.12.4) that make up a PES payload:
     * each cell is a {@code metadata_service_id}, a {@code sequence_number}, a byte of flags and a 16-bit
     * {@code AU_cell_data_length}, then that many bytes of data.
     *
     * @param data the bytes
     * @param start the index of the payload
     * @param end the index after the payload
     * @return the data of the cells, or {@code null} when the payload is not exactly a run of cells
     */
    static byte[] cellData(byte[] data, int start, int end) {
        var total = 0;
        var position = start;
        while (position + 5 <= end) {
            var length = (data[position + 3] & 0xFF) << 8 | (data[position + 4] & 0xFF);
            if (position + 5 + length > end) {
                return null;
            }
            total += length;
            position += 5 + length;
        }
        if (position != end || position == start) {
            return null;
        }
        var out = new byte[total];
        var at = 0;
        for (position = start; position < end; ) {
            var length = (data[position + 3] & 0xFF) << 8 | (data[position + 4] & 0xFF);
            System.arraycopy(data, position + 5, out, at, length);
            at += length;
            position += 5 + length;
        }
        return out;
    }

    /**
     * Returns the length of the complete subtitling segments at the start of a DVB subtitling payload, which drops
     * the end marker and anything after it.
     *
     * @param data the bytes
     * @param start the index of the first segment
     * @param end the index after the payload
     * @return the number of bytes the segments span
     */
    static int segmentsLength(byte[] data, int start, int end) {
        var position = start;
        while (position + 6 <= end && (data[position] & 0xFF) == 0x0F) {
            var length = (data[position + 4] & 0xFF) << 8 | (data[position + 5] & 0xFF);
            if (position + 6 + length > end) {
                break;
            }
            position += 6 + length;
        }
        return position - start;
    }
}

package com.github.auties00.smalt.container.ts;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.container.Muxer;
import com.github.auties00.smalt.container.Segment;
import com.github.auties00.smalt.container.SegmentSink;
import com.github.auties00.smalt.container.internal.ConfigChanges;
import com.github.auties00.smalt.container.internal.Latm;
import com.github.auties00.smalt.container.internal.LatmWriter;
import com.github.auties00.smalt.container.internal.MuxerCheckpoints;
import com.github.auties00.smalt.internal.header.AdtsHeader;
import com.github.auties00.smalt.internal.header.Crc32Mpeg;
import com.github.auties00.smalt.internal.io.ByteWriter;
import com.github.auties00.smalt.internal.codec.Ac3Configs;
import com.github.auties00.smalt.internal.codec.AudioConfigs;
import com.github.auties00.smalt.internal.codec.DolbyVisionConfigs;
import com.github.auties00.smalt.internal.codec.MpegVideoHeaders;
import com.github.auties00.smalt.internal.codec.NalConfigs;
import com.github.auties00.smalt.internal.codec.VideoConfigs;
import com.github.auties00.smalt.internal.codec.VvcSyntax;
import com.github.auties00.smalt.internal.io.CallOutput;
import com.github.auties00.smalt.internal.nal.NalRecords;
import com.github.auties00.smalt.internal.nal.NalUnits;
import com.github.auties00.smalt.internal.subtitle.TtmlDocument;
import com.github.auties00.smalt.internal.subtitle.TtmlWriter;
import com.github.auties00.smalt.subtitle.TtmlProfile;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.TransferCharacteristics;
import com.github.auties00.smalt.audio.Speaker;
import com.github.auties00.smalt.internal.tags.TsDescriptors;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.StandardTag;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.PacketSideData;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackDisposition;
import com.github.auties00.smalt.track.TrackKind;
import com.github.auties00.smalt.track.VideoTrack;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.zip.GZIPOutputStream;

/**
 * Writes MPEG-2 transport streams (ISO/IEC 13818-1) of one or more programs, as a single stream or as
 * the key-frame-aligned segments of HLS.
 *
 * <p>The tracks of {@link #addTrack(Track)} make one program; {@link #addTrack(Track, int)} declares the tracks of
 * several, which makes a multi-program transport stream: the program association table lists every program, each
 * with a map table and a clock reference of its own.
 *
 * <p>Supported codecs, with their {@code stream_type}, PES {@code stream_id} and descriptors:
 * <ul>
 *   <li>H.264 ({@code 0x1B}), HEVC ({@code 0x24}) and VVC ({@code 0x33}), stream ids from
 *       {@code 0xE0}: each packet becomes an Annex B access unit that starts with an access unit
 *       delimiter (which ISO/IEC 13818-1 clause 2.14 requires; the VVC one sets
 *       {@code aud_irap_or_gdr_flag} on key frames), and every key frame that carries no parameter
 *       set gets those of the track's {@code avcC}, {@code hvcC} or {@code vvcC} record, so
 *       decoding can start at any key frame;</li>
 *   <li>AV1 ({@code 0x06}, id {@code 0xBD}, the {@code "AV01"} registration and, when the track
 *       has an {@code av1C} record, the AV1 video descriptor built from it, as the AOM "Carriage of
 *       AV1 in MPEG-2 TS" specifies): each temporal unit becomes an access unit that opens with a
 *       temporal delimiter, whose OBUs (with their size fields) each get a start code and emulation
 *       prevention bytes; a key frame without a sequence header gets the one of the track's
 *       {@code av1C} record. The descriptor's {@code hdr_wcg_idc} follows the track's color
 *       description;</li>
 *   <li>an H.264, HEVC or AV1 track with a
 *       {@link VideoTrack#dolbyVision() Dolby Vision configuration} also gets the {@code "DOVI"} registration and
 *       the DOVI video stream descriptor (tag {@code 0xB0}) of its configuration, as Dolby's "Dolby Vision
 *       Streams Within the MPEG-2 Transport Stream Format" specifies; a track without a base layer names the PID
 *       of the first track of the same codec added before it whose Dolby Vision configuration declares a base
 *       layer, else of the first such track without a Dolby Vision configuration, or {@code 0x1FFF} when there
 *       is none;</li>
 *   <li>MPEG-4 Part 2 ({@code 0x10}, ids from {@code 0xE0}): frames as they are, a key frame that
 *       does not start with the visual object sequence, visual object or video object layer
 *       headers getting those of the track's configuration;</li>
 *   <li>MPEG-1 and MPEG-2 video ({@code 0x01}, {@code 0x02}, ids from {@code 0xE0}): frames as they are, a key
 *       frame that does not start with a sequence header getting the one of the track's configuration, when it
 *       has one;</li>
 *   <li>AAC ({@code 0x0F}, ids from {@code 0xC0}): every packet gets an ADTS header built from the
 *       {@code AudioSpecificConfig} (HE-AAC is signaled implicitly, by its core); with
 *       {@link TsMuxerOptions.AacFraming#LATM} the stream is LOAS/LATM ({@code 0x11}) instead, every packet a LOAS
 *       {@code AudioSyncStream} frame, the first frame of every PES packet carrying the {@code StreamMuxConfig};</li>
 *   <li>MP3 and MP2 ({@code 0x03}, or {@code 0x04} below 32 kHz, ids from {@code 0xC0}): frames as
 *       they are;</li>
 *   <li>AC-3 ({@code 0x81}) and E-AC-3 ({@code 0x87}), id {@code 0xBD}, with the {@code "AC-3"} or
 *       {@code "EAC3"} registration descriptor: sync frames as they are;</li>
 *   <li>Opus ({@code 0x06}, id {@code 0xBD}, the {@code "Opus"} registration and the DVB extension
 *       descriptor with its {@code channel_config_code}): every packet gets an
 *       {@code opus_control_header}; the first carries the {@code OpusHead} pre-skip as its start
 *       trim, and a packet whose duration is shorter than its coded duration carries the
 *       difference as its end trim. Up to eight channels with the Vorbis channel order are
 *       supported;</li>
 *   <li>16-bit and 24-bit PCM, id {@code 0xBD}: SMPTE ST 302 AES3 data ({@code 0x06} with the
 *       {@code "BSSD"} registration) in a plain transport stream at 48 kHz with two, four, six or
 *       eight channels, and Blu-ray linear PCM ({@code 0x80}, with the {@code "HDMV"} registration
 *       for the program) otherwise and in M2TS, at 48, 96 or 192 kHz with one to eight channels.
 *       A 24-bit track that declares 20 {@linkplain AudioTrack#bitsPerSample() bits per sample}
 *       is written as 20-bit words. Channels are taken in the order of the track's layout; a
 *       Blu-ray channel assignment is chosen by the channel count (and, for three and four
 *       channels, by whether the layout has a back center or a front center). A PCM packet is cut
 *       into PES packets of at most 5 ms (Blu-ray) or 40 ms (ST 302);</li>
 *   <li>TTML, id {@code 0xBD}: DVB TTML subtitles (ETSI EN 303 560), {@code 0x06} with the TTML subtitling
 *       descriptor of the track: its language ({@code und} when it has none), a {@code subtitle_purpose} from its
 *       dispositions (hard-of-hearing for {@link TrackDisposition#HEARING_IMPAIRED} and
 *       {@link TrackDisposition#CAPTIONS}, audio-description for {@link TrackDisposition#DESCRIPTIONS},
 *       content-related-commentary for {@link TrackDisposition#COMMENTARY}, else same-lang-dialogue), its name as the
 *       service text, and the {@code dvb_ttml_profile} of {@link TsMuxerOptions#ttmlProfile()}. A packet is one TTML
 *       document whose times are times of the track, as
 *       those of an MP4 {@code stpp} sample are; each TTML segment is a PES packet whose PTS is its activation time
 *       and whose {@code segment_mediatime} is that time on the document's timeline, followed by the document,
 *       uncompressed or, when that does not fit a PES packet, gzip compressed, and the {@code CRC_32} of the data
 *       field. A packet that lasts at most the five-second maximum period of activation of a segment is one
 *       segment, its document as it is; a longer one (a whole TTML file, say) is cut into segments of three seconds,
 *       each a document of the packet's profile with the cues active during it, or the empty document of clause
 *       5.2.3.5 when none is, so that every segment stays within the rules of clause 5.2.3.4. The gaps between
 *       packets are not filled with empty segments. Only text documents are carried: a document with images is
 *       refused;</li>
 *   <li>data tracks, id {@code 0xBD}: a track whose handler is {@code "id3"} becomes ID3 timed
 *       metadata ({@code 0x15} with the metadata pointer and metadata descriptors of the HLS
 *       timed metadata convention), one whose handler is {@code "klv"} synchronous SMPTE KLV metadata (MISB ST 1402:
 *       {@code 0x15}, id {@code 0xFC}, with the {@code "KLVA"} metadata pointer and metadata descriptors, each packet
 *       a metadata access unit cell of ISO/IEC 13818-1 clause 2.12.4 with its presentation time; the metadata streams
 *       of a program take {@code metadata_service_id}s from 0 in declaration order), one whose handler is
 *       {@code "scte35"} SCTE 35 splice
 *       information ({@code 0x86}, its packets whole {@code splice_info_section}s written as
 *       sections, with the {@code "CUEI"} registration for the program and a cue identifier
 *       descriptor for the stream; a section's splice times plus its {@code pts_adjustment} are
 *       times of the track timeline, so the {@code pts_adjustment} is moved by the offset added to
 *       every timestamp and the {@code CRC_32} recomputed), any other a private PES stream ({@code 0x06}). SCTE 35 and
 *       Blu-ray linear PCM cannot share a program, where {@code 0x86} is DTS-HD audio.</li>
 * </ul>
 * A packet that changes the codec configuration of an H.264, HEVC, AV1, MPEG-4 Part 2, MPEG-1 video or MPEG-2 video
 * track
 * replaces the headers key frames get from then on, and one that changes the {@code AudioSpecificConfig} of an AAC
 * track the ADTS header of the following packets; a change on any other track is rejected.
 * Every track gets the language descriptor of its language. The track tags of
 * {@link #setTags(MediaTags)} give an audio track the {@code audio_type} of that descriptor
 * ({@link TrackDisposition#CLEAN_EFFECTS} 1, {@link TrackDisposition#HEARING_IMPAIRED} 2,
 * {@link TrackDisposition#VISUAL_IMPAIRED} 3, the first of them in that order, with the language
 * {@code und} when the track has none) and, for its name, an ATSC A/65 component name descriptor. A title or
 * publisher among the tags of {@link #setTags(MediaTags)} or {@link #setProgramTags(int, MediaTags)} names the DVB
 * service of a program, in a service description table on PID {@code 0x11}.
 * Audio frames are gathered into PES
 * packets of up to 2930 payload bytes and 400 ms (100 ms for the stream that carries the clock
 * reference); video and data packets each make a PES packet of their own.
 *
 * <p>Timing. A video track whose packets carry presentation timestamps only (H.264 from
 * Matroska) gets decoding times from its sorted presentation times, delayed by the reordering of
 * its first packets. Packets of every track are interleaved by decoding time: a packet is written once
 * every video and audio track has a later one queued, or once it is more than a second older than
 * the newest packet. Timestamps become 90 kHz PES timestamps, shifted so that the first decoding
 * time (or the {@linkplain TsMuxerOptions#timestampOriginMicros() timestamp origin}) equals
 * {@link TsMuxerOptions#delayMicros()}, modulo 2^33. The program clock reference rides
 * on the first video track (the first track otherwise): at a variable rate it is the decoding time
 * of the PES packet being written less the delay, with adaptation-field-only packets filling
 * longer gaps than {@link TsMuxerOptions#pcrIntervalMicros()}; at a constant rate it is the
 * position in the stream, and null packets hold every PES packet back until the clock reaches its
 * decoding time less the delay. The programs share one timeline; the clock reference of each program is written
 * on its own clock PID, the program whose last one is the oldest first. The program association and map tables
 * (and the service description table) open the stream and every segment and repeat every
 * {@link TsMuxerOptions#psiIntervalMicros()}. M2TS packets carry an
 * arrival time stamp equal to the clock at the packet.
 *
 * <p>Outputs. With a {@link MediaSink} the stream is written in order and the sink is never
 * repositioned, so a streaming sink works. With a {@link SegmentSink} the stream is cut before
 * the first key frame of the reference track (the first video track, or the first track) once the
 * current segment lasts {@link TsMuxerOptions#segmentMicros()}, and before a packet of the reference
 * track that {@link #startSegment()} marks; each segment is held in memory and handed to a sink of
 * its own, which the muxer closes. Instances are not thread-safe.
 *
 * @implNote This implementation stamps the clock reference from decoding times rather than
 * modeling the transport stream system target decoder buffers, which players and segmenters do
 * not need; at a constant rate a stream whose content exceeds the rate gets a clock that lags its
 * decoding times rather than an error.
 */
public final class TsMuxer implements Muxer {
    static {
        MuxerCheckpoints.register(TsMuxer.class, (muxer, hold) -> ((TsMuxer) muxer).checkpoint(hold));
    }

    /**
     * The size of a transport packet.
     */
    private static final int PACKET = 188;

    /**
     * The largest {@code section_length} of a PSI section (ISO/IEC 13818-1 clause 2.4.4).
     */
    private static final int MAX_SECTION_LENGTH = 1021;

    /**
     * The payload capacity of a transport packet without an adaptation field.
     */
    private static final int PAYLOAD = 184;

    /**
     * The 90 kHz time base of PES timestamps.
     */
    private static final Rational TICKS = Rational.timeBaseOf(90_000);

    /**
     * The mask of a 33-bit timestamp.
     */
    private static final long WRAP_MASK = (1L << 33) - 1;

    /**
     * The largest audio PES payload, the value most writers use.
     */
    private static final int MAX_AUDIO_PES = 2930;

    /**
     * The longest stretch of audio gathered into one PES packet, in 90 kHz ticks.
     */
    private static final long MAX_AUDIO_TICKS = 36_000;

    /**
     * The largest decoding-time gap between the oldest queued packet and the newest one before
     * the oldest is written without waiting for the other tracks.
     */
    private static final long MAX_INTERLEAVE_MICROS = 1_000_000;

    /**
     * The largest number of queued packet bytes before the oldest packet is written without
     * waiting for the other tracks.
     */
    private static final long MAX_QUEUED_BYTES = 64L << 20;

    /**
     * The maximum period of activation of a DVB TTML segment, five seconds (ETSI EN 303 560 clause 5.2.3.3): a packet
     * that lasts longer is cut into segments.
     */
    private static final long TTML_MAX_ACTIVATION_MICROS = 5_000_000;

    /**
     * The length of the DVB TTML segments a long packet is cut into, the three seconds of the acquisition example of
     * ETSI EN 303 560 clause 5.2.5.
     */
    private static final long TTML_SEGMENT_MICROS = 3_000_000;

    /**
     * The unit of the {@code segment_mediatime} of a DVB TTML PES data field, 100 microseconds.
     */
    private static final Rational TTML_MEDIA_TIME = Rational.timeBaseOf(10_000);

    /**
     * The longest TTML segment a PES packet holds: the 65535 bytes its length counts, less the 8 of the header
     * fields with a PTS and the 11 of the PES data field around the segment.
     */
    private static final int MAX_TTML_SEGMENT = 0xFFFF - 8 - 11;

    /**
     * The empty TTML document of a DVB TTML segment without subtitles (ETSI EN 303 560 clause 5.2.3.5, from EBU Tech
     * 3381).
     */
    private static final byte[] EMPTY_TTML = "<tt xml:lang=\"\" xmlns=\"http://www.w3.org/ns/ttml\" />"
            .getBytes(StandardCharsets.UTF_8);

    /**
     * The number of buffered bytes after which a single-stream output is flushed to its sink.
     */
    private static final int FLUSH_BYTES = 256 * 1024;

    /**
     * The number of packets of a track with presentation timestamps only held back to give them
     * decoding times; it bounds the reordering depth handled.
     */
    private static final int REORDER_WINDOW = 16;

    /**
     * The PID of the program association table.
     */
    private static final int PAT_PID = 0;

    /**
     * The PID of null packets.
     */
    private static final int NULL_PID = 0x1FFF;

    /**
     * The {@code transport_stream_id} of the program association and service description tables.
     */
    private static final int TRANSPORT_STREAM_ID = 1;

    /**
     * The {@code original_network_id} of the service description table, from the range ETSI TS 101 162 leaves to
     * temporary private use.
     */
    private static final int ORIGINAL_NETWORK_ID = 0xFF01;

    /**
     * The largest number of programs one program association section lists.
     */
    private static final int MAX_PROGRAMS = (MAX_SECTION_LENGTH - 9) / 4;

    /**
     * An H.264 access unit delimiter allowing every slice type, start code included.
     */
    private static final byte[] AVC_DELIMITER = {0, 0, 0, 1, 0x09, (byte) 0xF0};

    /**
     * An HEVC access unit delimiter allowing every slice type, start code included.
     */
    private static final byte[] HEVC_DELIMITER = {0, 0, 0, 1, 0x46, 0x01, 0x50};

    /**
     * A VVC access unit delimiter of an access unit that is not an IRAP or GDR access unit, allowing every slice
     * type ({@code aud_pic_type} 2), start code included.
     */
    private static final byte[] VVC_DELIMITER = {0, 0, 0, 1, 0x00, (byte) 0xA1, 0x28};

    /**
     * A VVC access unit delimiter of an IRAP or GDR access unit ({@code aud_irap_or_gdr_flag} set), allowing every
     * slice type, start code included.
     */
    private static final byte[] VVC_KEY_DELIMITER = {0, 0, 0, 1, 0x00, (byte) 0xA1, (byte) 0xA8};

    /**
     * The single-stream output; for a segmented output one over memory that carries the writes of the segments.
     */
    private final CallOutput output;

    /**
     * The segmented output, or {@code null}.
     */
    private final SegmentSink segments;

    /**
     * The configuration.
     */
    private final TsMuxerOptions options;

    /**
     * The declared streams, in declaration order.
     */
    private final List<Stream> streams = new ArrayList<>();

    /**
     * The bytes written but not yet handed to the sink: the current segment, or a block of the
     * single stream.
     */
    private final ByteWriter buffer = new ByteWriter(FLUSH_BYTES + PACKET * 4);

    /**
     * The scratch bytes of one transport packet.
     */
    private final byte[] packet = new byte[PACKET];

    /**
     * The programs, in program association table order.
     */
    private final List<Program> programs = new ArrayList<>();

    /**
     * The stream whose key frames delimit segments.
     */
    private Stream reference;

    /**
     * The value added to 90 kHz timestamps to make PES timestamps, or {@link Long#MIN_VALUE}
     * before the first packet.
     */
    private long shift = Long.MIN_VALUE;

    /**
     * The latest program clock reference written on any program, in 27 MHz ticks, or {@code -1}.
     */
    private long lastPcr = -1;

    /**
     * The clock value stamped on packets written now at a variable rate, in 27 MHz ticks.
     */
    private long currentPcr;

    /**
     * The clock value of the first packet at a constant rate, in 27 MHz ticks: zero, since the
     * first decoding time equals the multiplexing delay.
     */
    private final long pcrBase = 0;

    /**
     * The number of transport packets written.
     */
    private long packetsWritten;

    /**
     * The last arrival time stamp of an M2TS packet, or {@code -1}.
     */
    private long lastArrival = -1;

    /**
     * The decoding time of the last program table repetition, in 90 kHz PES ticks.
     */
    private long lastPsi = Long.MIN_VALUE;

    /**
     * Whether the program tables must be written before the next packet: at the start of the
     * stream and of every segment.
     */
    private boolean tablesDue;

    /**
     * The continuity counter of the program association table.
     */
    private int patCounter;

    /**
     * The continuity counter of the service description table.
     */
    private int sdtCounter;

    /**
     * The decoding time of the newest queued packet, in microseconds.
     */
    private long newestMicros = Long.MIN_VALUE;

    /**
     * The number of queued packet bytes.
     */
    private long queuedBytes;

    /**
     * The number of the current segment.
     */
    private int sequence = 1;

    /**
     * The start of the current segment on the reference track, in microseconds, or
     * {@link Long#MIN_VALUE}.
     */
    private long segmentStart = Long.MIN_VALUE;

    /**
     * The end of the reference track's packets written so far, in microseconds.
     */
    private long segmentEnd = Long.MIN_VALUE;

    /**
     * Whether the current segment starts with a key frame of the reference track.
     */
    private boolean segmentIndependent;

    /**
     * Whether {@link #startSegment()} asked for a segment to start at the next packet of the reference track.
     */
    private boolean cutNext;

    /**
     * The positions among the reference track's packets, counted from 0 in the order written, of the packets before
     * which {@link #startSegment()} asked for a segment to start and that are not yet queued, in order.
     */
    private final ArrayDeque<Long> cuts = new ArrayDeque<>();

    /**
     * Whether a packet was accepted.
     */
    private boolean started;

    /**
     * The tags of {@link #setTags(MediaTags)}, whose track tags go in the program map tables and whose title and
     * publisher name the services of the programs without tags of their own.
     */
    private MediaTags tags = MediaTags.empty();

    /**
     * Whether {@link #finish()} or {@link #close()} ran.
     */
    private boolean finished;

    /**
     * Constructs a muxer writing a transport stream to a sink with {@link TsMuxerOptions#defaults()}.
     *
     * @param output the sink, written from its position; not closed by this muxer
     */
    public TsMuxer(MediaSink output) {
        this(output, TsMuxerOptions.defaults());
    }

    /**
     * Constructs a muxer writing a transport stream to a sink.
     *
     * @param output the sink, written from its position; not closed by this muxer
     * @param options the configuration; its segment duration is ignored
     */
    public TsMuxer(MediaSink output, TsMuxerOptions options) {
        this.output = new CallOutput(output);
        this.segments = null;
        this.options = Objects.requireNonNull(options, "options");
    }

    /**
     * Constructs a muxer writing key-frame-aligned segments to sinks of their own.
     *
     * @param segments the provider of the segment sinks
     * @param options the configuration
     */
    public TsMuxer(SegmentSink segments, TsMuxerOptions options) {
        this.output = new CallOutput(MediaSink.memory());
        this.segments = Objects.requireNonNull(segments, "segments");
        this.options = Objects.requireNonNull(options, "options");
    }

    /**
     * Returns whether transport streams written by this muxer can carry a codec.
     *
     * @param codec the codec of a track to add
     * @return {@code true} for H.264, HEVC, VVC, AV1, MPEG-4 Part 2, MPEG-1 and MPEG-2 video, AAC, MP3, MP2, AC-3,
     * E-AC-3, Opus, 16-bit and 24-bit PCM, TTML (as DVB TTML subtitles) and data
     */
    public static boolean supports(Codec codec) {
        return switch (Objects.requireNonNull(codec, "codec")) {
            case H264, HEVC, VVC, AV1, MPEG4_PART2, MPEG1_VIDEO, MPEG2_VIDEO, AAC, MP3, MP2, AC3, EAC3, OPUS, PCM_S16LE,
                 PCM_S16BE, PCM_S24LE, PCM_S24BE, TTML, DATA -> true;
            default -> false;
        };
    }

    /**
     * Returns whether transport streams written by this muxer can carry a track's codec and audio format.
     *
     * <p>A PCM track is carried when it has a layout of one to eight channels at 48, 96 or 192 kHz; any other
     * track when {@link #supports(Codec)} accepts its codec. A track this method accepts may still be refused by
     * {@link #addTrack} for a configuration that is missing or does not parse.
     *
     * @param track the track to add
     * @return {@code true} when the track's codec and, for PCM, its rate and channel count can be carried
     */
    public static boolean supports(Track track) {
        var codec = Objects.requireNonNull(track, "track").codec();
        if (!supports(codec)) {
            return false;
        }
        if (!codec.isPcm()) {
            return true;
        }
        if (!(track instanceof AudioTrack audio)) {
            return false;
        }
        var channels = audio.layout().map(layout -> layout.channels()).orElse(0);
        var rate = audio.sampleRate();
        return channels >= 1 && channels <= 8 && (rate == 48_000 || rate == 96_000 || rate == 192_000);
    }

    /**
     * {@inheritDoc}
     *
     * <p>The track joins the program of {@link TsMuxerOptions#programNumber()}, as
     * {@link #addTrack(Track, int)} with that number does.
     *
     * @throws IllegalArgumentException if the id is already used, the codec is not supported, the
     * configuration an H.264, HEVC, MPEG-4 Part 2, AAC or Opus track needs is missing, a PCM track has a rate,
     * channel count or layout no PCM carriage of a transport stream supports, or Blu-ray linear PCM and SCTE 35
     * would share the program
     * @throws IllegalStateException if a packet was already written or the muxer is finished
     * @throws MediaException.Malformed if the track's codec configuration, which the muxer reads to write it, is
     * corrupt, such as an AV1 configuration that is not an {@code av1C} record or a truncated
     * {@code AudioSpecificConfig}
     * @throws MediaException.Unsupported if an AAC configuration cannot be expressed in ADTS or LATM, or the
     * {@code OpusHead} of an Opus track has a version the muxer does not read, or a channel mapping that has no
     * transport stream code
     */
    @Override
    public void addTrack(Track track) throws MediaException.Malformed, MediaException.Unsupported {
        addTrack(track, options.programNumber());
    }

    /**
     * Declares a track of a program, creating the program the first time its number is given.
     *
     * <p>Programs are listed in the program association table in the order they are created. The first program's map
     * table goes on {@link TsMuxerOptions#pmtPid()} and the map table of each later one on the next PID; elementary
     * streams take the PIDs from {@link TsMuxerOptions#firstPid()} in declaration order, whatever their program. The
     * clock reference of a program rides on its first video track, or its first track when it has no video; the
     * segments of a segmented output are cut on the first video track of any program (the first track when there is
     * none).
     *
     * @param track the track to add to the program
     * @param programNumber the {@code program_number} of its program, from 1 to 65535
     * @throws IllegalArgumentException for the reasons {@link #addTrack(Track)} gives, if the program number is out of
     * range, if a new program's map table PID is taken by an elementary stream or outside the PID range, or the
     * track's PID by a map table, if the program association table cannot list another program, or if a PID would
     * be {@code 0x11} while the tags name a service, which the DVB service description table takes
     * @throws IllegalStateException if a packet was already written or the muxer is finished
     * @throws MediaException.Malformed if the track's codec configuration, which the muxer reads to write it, is
     * corrupt, such as an AV1 configuration that is not an {@code av1C} record
     * @throws MediaException.Unsupported if the {@code OpusHead} of an Opus track has a version the muxer does not
     * read, or a channel mapping that has no transport stream code
     */
    public void addTrack(Track track, int programNumber) throws MediaException.Malformed, MediaException.Unsupported {
        Objects.requireNonNull(track, "track");
        if (finished || started) {
            throw new IllegalStateException("tracks must be declared before the first packet");
        }
        if (programNumber < 1 || programNumber > 0xFFFF) {
            throw new IllegalArgumentException("program number " + programNumber + " is outside 1 to 65535");
        }
        if (!supports(track.codec())) {
            throw new IllegalArgumentException("transport streams written here cannot carry " + track.codec().displayName());
        }
        for (var stream : streams) {
            if (stream.track.id() == track.id()) {
                throw new IllegalArgumentException("track id " + track.id() + " is already declared");
            }
        }
        if (streams.size() >= 0x1FFE - options.firstPid()) {
            throw new IllegalArgumentException("too many tracks for the PID range");
        }
        var program = programOf(programNumber);
        var created = program == null;
        if (created) {
            if (programs.size() >= MAX_PROGRAMS) {
                throw new IllegalArgumentException("a program association table lists at most " + MAX_PROGRAMS
                        + " programs");
            }
            var pmtPid = options.pmtPid() + programs.size();
            if (pmtPid > 0x1FFE) {
                throw new IllegalArgumentException("the map table PID of program " + programNumber
                        + " is outside the PID range");
            }
            for (var other : streams) {
                if (other.pid == pmtPid) {
                    throw new IllegalArgumentException("the map table PID " + pmtPid + " of program " + programNumber
                            + " is taken by the elementary stream of track " + other.track.id());
                }
            }
            program = new Program(programNumber, pmtPid);
        }
        var pid = options.firstPid() + streams.size();
        for (var other : programs) {
            if (other.pmtPid == pid) {
                throw new IllegalArgumentException("the PID " + pid + " of track " + track.id()
                        + " is taken by the map table of program " + other.number);
            }
        }
        if (describesServices(tags, programs) && (pid == TsDescriptors.SDT_PID
                || created && program.pmtPid == TsDescriptors.SDT_PID)) {
            throw new IllegalArgumentException("PID 0x11 carries the service description table of the named services");
        }
        var stream = new Stream(track, pid, program);
        configure(stream);
        var hdmv = blurayType(stream) || program.streams.stream().anyMatch(TsMuxer::blurayType);
        var cue = stream.splice || program.streams.stream().anyMatch(other -> other.splice);
        if (hdmv && cue) {
            throw new IllegalArgumentException("Blu-ray linear PCM makes stream type 0x86 DTS-HD audio, not SCTE 35");
        }
        if (created) {
            programs.add(program);
        }
        streams.add(stream);
        program.streams.add(stream);
        if (program.pcrStream == null
                || (track.kind() == TrackKind.VIDEO && program.pcrStream.track.kind() != TrackKind.VIDEO)) {
            program.pcrStream = stream;
        }
        if (reference == null || (track.kind() == TrackKind.VIDEO && reference.track.kind() != TrackKind.VIDEO)) {
            reference = stream;
        }
    }

    /**
     * Returns a declared program.
     *
     * @param number the program number
     * @return the program, or {@code null}
     */
    private Program programOf(int number) {
        for (var program : programs) {
            if (program.number == number) {
                return program;
            }
        }
        return null;
    }

    /**
     * {@inheritDoc}
     *
     * @return {@code true}
     */
    @Override
    public boolean supportsTags() {
        return true;
    }

    /**
     * {@inheritDoc}
     *
     * <p>A transport stream stores the track tags and the name of each program: the name of a track becomes an ATSC
     * component name descriptor and the {@link TrackDisposition#CLEAN_EFFECTS},
     * {@link TrackDisposition#HEARING_IMPAIRED} or {@link TrackDisposition#VISUAL_IMPAIRED} disposition of an audio
     * track the {@code audio_type} of its language descriptor; the {@link StandardTag#TITLE title} and
     * {@link StandardTag#PUBLISHER publisher} become the {@code service_name} and {@code service_provider_name} of the
     * DVB service descriptor (ETSI EN 300 468 clause 6.2.33) of every program without tags of its own (see
     * {@link #setProgramTags(int, MediaTags)}). When a program is named so, a service description table (clause
     * 5.2.3) on PID {@code 0x11} lists every named program as a running service whose {@code service_id} is its
     * program number and whose {@code service_type} is digital television ({@code 0x01}) for a program with video,
     * digital radio sound ({@code 0x02}) for one with audio and no video and data broadcast ({@code 0x0C})
     * otherwise, under {@code transport_stream_id} 1 and the private {@code original_network_id} {@code 0xFF01}; it
     * repeats with the program tables. Strings of printable ASCII but {@code $} are written as they are, others in
     * UTF-8 after the selection byte {@code 0x15} of EN 300 468 Annex A. The other tags, pictures and chapters are not
     * stored. The program map and service description tables of the tracks declared before are built here, so tags
     * they cannot hold are rejected before any packet is written.
     *
     * @throws IllegalArgumentException if the tags name a service while a declared PID is {@code 0x11}
     * @throws MediaException.CapacityExceeded if a program map table of the declared tracks or the service description
     * table outgrows the 1021 bytes a section holds, or a title and publisher the 252 bytes of a service descriptor
     */
    @Override
    public void setTags(MediaTags tags) throws MediaException.Unsupported, MediaException.CapacityExceeded {
        Objects.requireNonNull(tags, "tags");
        if (started || finished) {
            throw new IllegalStateException("tags must be set before the first packet");
        }
        var previous = this.tags;
        this.tags = tags;
        try {
            checkTables();
        } catch (Throwable exception) {
            this.tags = previous;
            throw exception;
        }
    }

    /**
     * Sets the tags of one program, which name its service in place of the tags of {@link #setTags(MediaTags)}: their
     * {@link StandardTag#TITLE title} and {@link StandardTag#PUBLISHER publisher} become the {@code service_name} and
     * {@code service_provider_name} of its DVB service descriptor, as {@link #setTags(MediaTags)} describes. Their
     * other tags and their track tags are not stored.
     *
     * @param programNumber the number of a declared program
     * @param tags the program's tags; empty tags name no service
     * @throws IllegalArgumentException if no track of the program was declared, or the tags name a service while a
     * declared PID is {@code 0x11}
     * @throws IllegalStateException if a packet was already written or the muxer is finished
     * @throws MediaException.CapacityExceeded if the service description table outgrows the 1021 bytes a section holds,
     * or the title and publisher the 252 bytes of a service descriptor
     */
    public void setProgramTags(int programNumber, MediaTags tags) throws MediaException.CapacityExceeded {
        Objects.requireNonNull(tags, "tags");
        if (started || finished) {
            throw new IllegalStateException("tags must be set before the first packet");
        }
        var program = programOf(programNumber);
        if (program == null) {
            throw new IllegalArgumentException("program " + programNumber + " has no declared track");
        }
        var previous = program.tags;
        program.tags = tags;
        try {
            checkTables();
        } catch (Throwable exception) {
            program.tags = previous;
            throw exception;
        }
    }

    /**
     * Builds the tables of the declared tracks and tags, so that what they cannot hold is rejected.
     *
     * @throws IllegalArgumentException if a service is named while a declared PID is {@code 0x11}
     * @throws MediaException.CapacityExceeded if a table outgrows its section
     */
    private void checkTables() throws MediaException.CapacityExceeded {
        for (var program : programs) {
            checkSection(programMapBody(program).length);
        }
        if (describesServices(tags, programs)) {
            for (var stream : streams) {
                if (stream.pid == TsDescriptors.SDT_PID) {
                    throw new IllegalArgumentException("PID 0x11 of track " + stream.track.id()
                            + " is taken by the service description table of the named services");
                }
            }
            for (var program : programs) {
                if (program.pmtPid == TsDescriptors.SDT_PID) {
                    throw new IllegalArgumentException("PID 0x11 of the map table of program " + program.number
                            + " is taken by the service description table of the named services");
                }
            }
        }
        serviceDescription();
    }

    /**
     * Returns whether tags name the service of a program: a title or a publisher among the program's own tags, or
     * among the global tags for a program without tags of its own.
     *
     * @param global the tags of {@link #setTags(MediaTags)}
     * @param programs the declared programs, empty when no track was added
     * @return {@code true} when a service description table is written
     */
    private static boolean describesServices(MediaTags global, List<Program> programs) {
        if (programs.isEmpty()) {
            return names(global);
        }
        for (var program : programs) {
            if (names(program.tags != null ? program.tags : global)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns whether tags hold a title or a publisher.
     *
     * @param tags the tags of a program or the global ones
     * @return {@code true} when they name a service
     */
    private static boolean names(MediaTags tags) {
        return tags.get(StandardTag.TITLE).isPresent() || tags.get(StandardTag.PUBLISHER).isPresent();
    }

    /**
     * Builds the service description section of the named programs.
     *
     * @return the whole section, or {@code null} when no program is named
     * @throws MediaException.CapacityExceeded if the section or a service descriptor outgrows its length
     */
    private byte[] serviceDescription() throws MediaException.CapacityExceeded {
        var named = new ArrayList<Program>();
        for (var program : programs) {
            if (names(program.tags != null ? program.tags : tags)) {
                named.add(program);
            }
        }
        if (named.isEmpty()) {
            return null;
        }
        var services = new int[named.size()];
        var descriptors = new byte[named.size()][];
        for (var index = 0; index < services.length; index++) {
            var program = named.get(index);
            var described = program.tags != null ? program.tags : tags;
            var type = program.streams.stream().anyMatch(stream -> stream.track.kind() == TrackKind.VIDEO)
                    ? TsDescriptors.TELEVISION_SERVICE
                    : program.streams.stream().anyMatch(stream -> stream.track.kind() == TrackKind.AUDIO)
                    ? TsDescriptors.RADIO_SERVICE : TsDescriptors.DATA_SERVICE;
            services[index] = program.number;
            descriptors[index] = TsDescriptors.serviceDescriptor(type,
                    described.get(StandardTag.PUBLISHER).orElse(""), described.get(StandardTag.TITLE).orElse(""));
        }
        return TsDescriptors.sdt(TRANSPORT_STREAM_ID, ORIGINAL_NETWORK_ID, services, descriptors);
    }

    /**
     * Fills in the stream type, stream id, descriptors and codec state of a stream.
     *
     * @param stream the stream to configure from its track
     * @throws IllegalArgumentException if the track's configuration is missing or unusable
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.Unsupported if the input uses a feature that is not supported
     */
    private void configure(Stream stream) throws MediaException.Malformed, MediaException.Unsupported {
        var track = stream.track;
        var config = track.codecConfig().orElse(null);
        var video = 0;
        var audio = 0;
        for (var other : streams) {
            if (other.streamId >= 0xE0 && other.streamId <= 0xEF) {
                video++;
            } else if (other.streamId >= 0xC0 && other.streamId <= 0xDF) {
                audio++;
            }
        }
        var descriptors = new ByteWriter(32);
        switch (track.codec()) {
            case AV1 -> {
                if (config != null && (config.length < 4 || (config[0] & 0x80) == 0)) {
                    throw new MediaException.Malformed("the configuration of an AV1 track must be an av1C record");
                }
                stream.streamType = 0x06;
                stream.streamId = 0xBD;
                registration(descriptors, "AV01");
                if (config != null) {
                    configureAv1(stream, config);
                    descriptors.u8(0x80);
                    descriptors.u8(4);
                    descriptors.u8(config[0] & 0xFF);
                    descriptors.u8(config[1] & 0xFF);
                    descriptors.u8(config[2] & 0xFF);
                    descriptors.u8(hdrWcg(track, config) << 6 | (config[3] & 0x1F));
                }
            }
            case MPEG4_PART2 -> {
                if (config == null || config.length == 0) {
                    throw new IllegalArgumentException("an MPEG-4 Part 2 track needs its decoder configuration");
                }
                stream.parameterSets = config;
                stream.streamType = 0x10;
                stream.streamId = 0xE0 + Math.min(video, 15);
            }
            case MPEG1_VIDEO, MPEG2_VIDEO -> {
                stream.parameterSets = config == null ? new byte[0] : config;
                stream.streamType = track.codec() == Codec.MPEG1_VIDEO ? 0x01 : 0x02;
                stream.streamId = 0xE0 + Math.min(video, 15);
            }
            case PCM_S16LE, PCM_S16BE, PCM_S24LE, PCM_S24BE -> {
                configurePcm(stream);
                stream.streamId = 0xBD;
                if (stream.lpcm) {
                    stream.streamType = 0x80;
                } else {
                    stream.streamType = 0x06;
                    registration(descriptors, "BSSD");
                }
            }
            case H264, HEVC, VVC -> {
                var codec = track.codec();
                var parsed = parseNalConfig(codec, config);
                var record = codec == Codec.VVC ? "vvcC" : codec == Codec.HEVC ? "hvcC" : "avcC";
                if (config == null) {
                    throw new IllegalArgumentException("a " + codec.displayName() + " track needs its " + record
                            + " configuration");
                }
                if (parsed == null) {
                    throw new MediaException.Malformed("the " + record + " configuration of " + codec.displayName()
                            + " track " + track.id() + " cannot be parsed");
                }
                stream.lengthSize = parsed.lengthSize();
                stream.parameterSets = NalUnits.annexBParameterSets(parsed.parameterSets());
                stream.hevc = codec == Codec.HEVC;
                stream.streamType = switch (codec) {
                    case HEVC -> 0x24;
                    case VVC -> 0x33;
                    default -> 0x1B;
                };
                stream.streamId = 0xE0 + Math.min(video, 15);
            }
            case AAC -> {
                configureAac(stream, config);
                stream.streamType = stream.latm != null ? 0x11 : 0x0F;
                stream.streamId = 0xC0 + Math.min(audio, 31);
            }
            case MP3, MP2 -> {
                var rate = track instanceof AudioTrack audioTrack ? audioTrack.sampleRate() : 0;
                stream.streamType = rate > 0 && rate < 32_000 ? 0x04 : 0x03;
                stream.streamId = 0xC0 + Math.min(audio, 31);
            }
            case AC3, EAC3 -> {
                stream.streamType = track.codec() == Codec.AC3 ? 0x81 : 0x87;
                stream.streamId = 0xBD;
                registration(descriptors, track.codec() == Codec.AC3 ? "AC-3" : "EAC3");
            }
            case OPUS -> {
                configureOpus(stream, config);
                stream.streamType = 0x06;
                stream.streamId = 0xBD;
                registration(descriptors, "Opus");
                descriptors.u8(0x7F);
                descriptors.u8(2);
                descriptors.u8(0x80);
                descriptors.u8(stream.opusCode);
            }
            case TTML -> {
                stream.streamType = 0x06;
                stream.streamId = 0xBD;
                stream.ttmlProfile = options.ttmlProfile();
            }
            case DATA -> {
                stream.streamId = 0xBD;
                var handler = track instanceof DataTrack data ? data.handler().orElse("") : "";
                if (handler.toLowerCase(Locale.ROOT).equals(Scte35Parser.HANDLER)) {
                    stream.streamType = 0x86;
                    stream.splice = true;
                    descriptors.u8(0x8A);
                    descriptors.u8(1);
                    descriptors.u8(0x01);
                } else if (handler.toLowerCase(Locale.ROOT).equals(PesParser.ID3_HANDLER)
                        || handler.toLowerCase(Locale.ROOT).equals(PesParser.KLV_HANDLER)) {
                    stream.streamType = 0x15;
                    stream.klv = handler.toLowerCase(Locale.ROOT).equals(PesParser.KLV_HANDLER);
                    stream.id3 = !stream.klv;
                    stream.metadataServiceId = (int) stream.program.streams.stream()
                            .filter(other -> other.id3 || other.klv).count();
                    if (stream.metadataServiceId > 0xFF) {
                        throw new IllegalArgumentException("a program carries at most 256 metadata streams");
                    }
                    if (stream.klv) {
                        stream.streamId = 0xFC;
                    }
                    descriptors.u8(0x26);
                    descriptors.u8(13);
                    descriptors.u16be(0xFFFF);
                    descriptors.fourCc(stream.metadataFormat());
                    descriptors.u8(0xFF);
                    descriptors.fourCc(stream.metadataFormat());
                    descriptors.u8(stream.metadataServiceId);
                    descriptors.u8(0x0F);
                } else {
                    stream.streamType = 0x06;
                }
            }
            default -> throw new IllegalArgumentException("transport streams written here cannot carry "
                    + track.codec().displayName());
        }
        if (track instanceof VideoTrack videoTrack && videoTrack.dolbyVision().isPresent()
                && (track.codec() == Codec.H264 || track.codec() == Codec.HEVC || track.codec() == Codec.AV1)) {
            var configuration = videoTrack.dolbyVision().get();
            var dependency = DolbyVisionConfigs.NO_PID;
            var plain = DolbyVisionConfigs.NO_PID;
            for (var other : stream.program.streams) {
                if (!(other.track instanceof VideoTrack base) || base.codec() != track.codec()) {
                    continue;
                }
                var declared = base.dolbyVision().orElse(null);
                if (declared != null && declared.baseLayerPresent()) {
                    dependency = other.pid;
                    break;
                }
                if (declared == null && plain == DolbyVisionConfigs.NO_PID) {
                    plain = other.pid;
                }
            }
            if (dependency == DolbyVisionConfigs.NO_PID) {
                dependency = plain;
            }
            var body = DolbyVisionConfigs.descriptor(configuration, dependency);
            registration(descriptors, "DOVI");
            descriptors.u8(DolbyVisionConfigs.DESCRIPTOR_TAG);
            descriptors.u8(body.length);
            descriptors.bytes(body);
        }
        var key = options.sampleAesKey().orElse(null);
        if (key != null) {
            var encrypted = SampleAesEncryptor.streamType(track.codec());
            if (stream.latm != null) {
                throw new IllegalArgumentException("SAMPLE-AES transport streams carry AAC in ADTS, not in LATM");
            }
            if (encrypted < 0) {
                throw new IllegalArgumentException("SAMPLE-AES transport streams carry H.264, AAC, AC-3 and E-AC-3, not "
                        + track.codec().displayName());
            }
            stream.streamType = encrypted;
            descriptors = new ByteWriter(64);
            var setup = config;
            if (setup == null && (track.codec() == Codec.AC3 || track.codec() == Codec.EAC3)) {
                var audioTrack = (AudioTrack) track;
                setup = Ac3Configs.declared(track.codec() == Codec.EAC3, audioTrack.sampleRate(),
                        audioTrack.layout().orElse(null));
            }
            SampleAesEncryptor.descriptors(descriptors, track.codec(), setup,
                    track instanceof AudioTrack sound ? SampleAesEncryptor.priming(sound, setup) : 0);
            stream.sampleAes = new SampleAesEncryptor(key, options.sampleAesInitializationVector().orElseThrow());
        }
        stream.descriptors = descriptors.toByteArray();
    }

    /**
     * Returns the descriptor loop of the program map entry of a stream: the descriptors of its codec (for TTML the
     * TTML subtitling descriptor of its language, dispositions and name), the ISO 639 language descriptor of its
     * language and the {@code audio_type} its dispositions give, and the ATSC component name descriptor of its name.
     *
     * @param stream the stream whose program map entry is written
     * @return the descriptors
     */
    private byte[] entryDescriptors(Stream stream) {
        var track = stream.track;
        var described = tags.track(track.id()).orElse(null);
        var out = new ByteWriter(stream.descriptors.length + 64);
        out.bytes(stream.descriptors);
        var language = track.language().filter(TsDescriptors::isLanguageCode).orElse(null);
        if (stream.ttmlProfile != null) {
            out.bytes(TsDescriptors.ttmlSubtitling(language != null ? language : TsDescriptors.UNDETERMINED,
                    described == null ? Set.of() : described.disposition(),
                    stream.ttmlProfile == TtmlProfile.EBU_TT_D ? 0x02 : 0x01,
                    described == null ? "" : described.name().orElse("")));
        }
        var audioType = described == null || track.kind() != TrackKind.AUDIO ? 0
                : TsDescriptors.audioType(described.disposition());
        if (language != null || audioType != 0) {
            out.u8(TsDescriptors.LANGUAGE);
            out.u8(4);
            out.bytes((language != null ? language : TsDescriptors.UNDETERMINED).getBytes(StandardCharsets.US_ASCII));
            out.u8(audioType);
        }
        var name = described == null ? "" : described.name().orElse("");
        if (!name.isEmpty()) {
            out.bytes(TsDescriptors.componentName(language != null ? language : TsDescriptors.UNDETERMINED, name));
        }
        return out.toByteArray();
    }

    /**
     * Writes a registration descriptor (ISO/IEC 13818-1 clause 2.6.8).
     *
     * @param descriptors the descriptor loop being written
     * @param identifier the four-character {@code format_identifier}
     */
    private static void registration(ByteWriter descriptors, String identifier) {
        descriptors.u8(0x05);
        descriptors.u8(4);
        descriptors.fourCc(identifier);
    }

    /**
     * Derives the framing of an AAC track from its {@code AudioSpecificConfig}: the ADTS header fields, or the LOAS
     * frame writer when the options ask for LATM.
     *
     * @param stream the AAC stream
     * @param config the configuration, or {@code null} when the track has none
     * @throws IllegalArgumentException if the configuration is missing
     * @throws MediaException.Malformed if the configuration is truncated
     * @throws MediaException.Unsupported if the configuration cannot be expressed in ADTS or LATM
     */
    private void configureAac(Stream stream, byte[] config) throws MediaException.Malformed,
            MediaException.Unsupported {
        if (config == null) {
            throw new IllegalArgumentException("an AAC track needs its AudioSpecificConfig");
        }
        if (options.aacFraming() == TsMuxerOptions.AacFraming.LATM) {
            if (stream.latm == null) {
                stream.latm = new LatmWriter(config);
            } else {
                stream.latm.configure(config);
            }
            stream.latmConfigDue = true;
        } else {
            stream.adts = AdtsHeader.fromAudioSpecificConfig(config);
        }
    }

    /**
     * Keeps the sequence header OBU of an AV1 track's {@code av1C} record, which key frames without one get.
     *
     * @param stream the AV1 stream
     * @param config the record
     */
    private static void configureAv1(Stream stream, byte[] config) {
        stream.parameterSets = Arrays.copyOfRange(config, 4, config.length);
    }

    /**
     * Returns the {@code hdr_wcg_idc} of the AV1 video descriptor (AOM "Carriage of AV1 in MPEG-2 TS" section
     * 2.2.2) of a track: 2 for a PQ or HLG transfer, 1 for BT.2020 primaries with another transfer, 0 for
     * BT.709 primaries, and 3 (no indication) when the color description is unknown.
     *
     * @param track the AV1 track
     * @param config its {@code av1C} record
     * @return the value
     */
    private static int hdrWcg(Track track, byte[] config) {
        ColorInfo color = track instanceof VideoTrack video ? video.color().orElse(null) : null;
        if (color == null) {
            var info = VideoConfigs.describe(Codec.AV1, config);
            color = info != null ? info.color() : null;
        }
        if (color == null) {
            return 3;
        }
        var transfer = color.transfer();
        if (transfer == TransferCharacteristics.PQ || transfer == TransferCharacteristics.HLG) {
            return 2;
        }
        return switch (color.primaries()) {
            case BT2020 -> 1;
            case BT709 -> 0;
            default -> 3;
        };
    }

    /**
     * Chooses the PCM carriage of a track: SMPTE ST 302 in a plain transport stream when the track is at
     * 48 kHz with an even number of channels up to eight, Blu-ray linear PCM otherwise and in M2TS, and the
     * channel assignment and word size of each.
     *
     * @param stream the PCM stream
     * @throws IllegalArgumentException if the track's rate, channel count or layout has no carriage
     */
    private void configurePcm(Stream stream) {
        if (!(stream.track instanceof AudioTrack audio)) {
            throw new IllegalArgumentException("a PCM track must be an audio track");
        }
        var rate = audio.sampleRate();
        var layout = audio.layout().orElse(null);
        var channels = layout != null ? layout.channels() : 0;
        if (channels <= 0) {
            throw new IllegalArgumentException("a PCM track needs its channel layout");
        }
        var wide = audio.codec() == Codec.PCM_S24LE || audio.codec() == Codec.PCM_S24BE;
        stream.pcmWidth = wide ? 3 : 2;
        stream.pcmBits = !wide ? 16 : audio.bitsPerSample() == 20 ? 20 : 24;
        stream.pcmLittleEndian = audio.codec() == Codec.PCM_S16LE || audio.codec() == Codec.PCM_S24LE;
        stream.pcmChannels = channels;
        var m2ts = options.packetFormat() == TsMuxerOptions.PacketFormat.M2TS;
        if (!m2ts && rate == 48_000 && channels % 2 == 0 && channels <= 8) {
            stream.pcmFrames = rate / 25;
            return;
        }
        var frequency = switch (rate) {
            case 48_000 -> 1;
            case 96_000 -> 4;
            case 192_000 -> 5;
            default -> throw new IllegalArgumentException("Blu-ray linear PCM cannot carry " + rate + " Hz");
        };
        if (channels > 8) {
            throw new IllegalArgumentException("transport stream PCM carries at most eight channels");
        }
        var assignment = switch (channels) {
            case 1 -> 1;
            case 2 -> 3;
            case 3 -> layout.indexOf(Speaker.BACK_CENTER) >= 0 ? 5 : 4;
            case 4 -> layout.indexOf(Speaker.FRONT_CENTER) >= 0 ? 6 : 7;
            case 5 -> 8;
            case 6 -> 9;
            case 7 -> 10;
            default -> 11;
        };
        stream.lpcm = true;
        stream.lpcmHeader = (assignment << 12) | (frequency << 8) | ((stream.pcmBits == 16 ? 1 : stream.pcmBits == 20 ? 2 : 3) << 6);
        stream.lpcmOrder = PcmParser.lpcmOrder(assignment);
        stream.pcmFrames = rate / 200;
    }

    /**
     * Reads the channel configuration and pre-skip of an Opus track from its {@code OpusHead}.
     *
     * @param stream the Opus stream
     * @param config the {@code OpusHead}
     * @throws IllegalArgumentException if the configuration is missing for more than two channels
     * @throws MediaException.Malformed if the {@code OpusHead} is corrupt
     * @throws MediaException.Unsupported.Feature if its channel mapping has no transport stream code
     */
    private static void configureOpus(Stream stream, byte[] config) throws MediaException.Malformed,
            MediaException.Unsupported.Feature {
        AudioConfigs.OpusConfig head;
        if (config == null) {
            var channels = stream.track instanceof AudioTrack audio ? audio.layout().map(l -> l.channels()).orElse(2) : 2;
            if (channels > 2) {
                throw new IllegalArgumentException("an Opus track of more than two channels needs its OpusHead");
            }
            stream.opusCode = channels;
            return;
        }
        head = AudioConfigs.parseOpusHead(config);
        var channels = head.channels();
        var standard = switch (head.family()) {
            case 0 -> channels <= 2;
            case 1 -> channels <= 8 && Arrays.equals(head.mapping(), standardMapping(channels));
            default -> false;
        };
        if (!standard) {
            throw new MediaException.Unsupported.Feature("MPEG-TS Opus", "Opus channel mapping family " + head.family()
                    + " with " + channels + " channels has no transport stream channel configuration");
        }
        stream.opusCode = channels;
        stream.opusPreSkip = head.preSkip();
    }

    /**
     * Returns the stream counts and Vorbis-order mapping that a transport stream channel
     * configuration code implies, as an {@code OpusHead} stores them.
     *
     * @param channels the channel count, from 1 to 8
     * @return the stream count, coupled count and mapping
     */
    private static byte[] standardMapping(int channels) {
        int[] streams = {1, 1, 2, 2, 3, 4, 4, 5};
        int[] coupled = {0, 1, 1, 2, 2, 2, 3, 3};
        int[][] maps = {{0}, {0, 1}, {0, 2, 1}, {0, 1, 2, 3}, {0, 4, 1, 2, 3}, {0, 4, 1, 2, 3, 5}, {0, 4, 1, 2, 3, 5, 6},
                {0, 6, 1, 2, 3, 4, 5, 7}};
        var mapping = new byte[2 + channels];
        mapping[0] = (byte) streams[channels - 1];
        mapping[1] = (byte) coupled[channels - 1];
        for (var index = 0; index < channels; index++) {
            mapping[2 + index] = (byte) maps[channels - 1][index];
        }
        return mapping;
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException if the packet's track was not declared or it has no timestamp
     * @throws IllegalStateException if no track was declared or the muxer is finished
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if a new codec configuration cannot be parsed, an H.264, HEVC or VVC packet
     * is not made of length-prefixed NAL units, an AV1 OBU overruns its packet, an SCTE 35 packet is not a whole
     * {@code splice_info_section} with its {@code CRC_32}, or a packet of a TTML track is not a TTML document
     * @throws MediaException.Unsupported if the packet changes the codec configuration of a track
     * that is not H.264, HEVC, VVC, AV1, MPEG-4 Part 2, MPEG-1 or MPEG-2 video or AAC, a new AAC configuration
     * cannot be expressed in ADTS or LATM, or a packet of a TTML track holds images
     * @throws MediaException.LimitExceeded if a packet of a TTML track exceeds the default limits
     * @throws MediaException.CapacityExceeded if an AAC frame does not fit an ADTS or LOAS frame, a packet does not
     * fit a PES packet, a KLV packet does not fit a metadata access unit cell, or a segment of a TTML packet does
     * not fit a PES packet even compressed
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    @Override
    public void writePacket(Packet packet) throws IOException, MediaException.Malformed, MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        output.begin();
        try {
            put(packet);
        } finally {
            output.end();
        }
    }

    /**
     * Ends the segment being written at the next packet of the reference track (the first video track, or the
     * first track): the next packet written of that track starts a new segment whatever the segment duration, with
     * the packets of the other tracks interleaved after it. Make that packet a key frame of video for the segment to
     * be independent. With a {@link MediaSink} rather than a {@link SegmentSink}, there are no segments and this has
     * no effect.
     *
     * @throws IllegalStateException if the muxer is finished
     */
    public void startSegment() {
        if (finished) {
            throw new IllegalStateException("the muxer is finished");
        }
        cutNext = true;
    }

    private void put(Packet packet)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                   MediaException.CapacityExceeded {
        Objects.requireNonNull(packet, "packet");
        if (finished) {
            throw new IllegalStateException("the muxer is finished");
        }
        if (streams.isEmpty()) {
            throw new IllegalStateException("no track was declared");
        }
        var stream = streamOf(packet.trackId());
        if (stream == null) {
            throw new IllegalArgumentException("packet for undeclared track " + packet.trackId());
        }
        var time = packet.dts() != Packet.NO_TIMESTAMP ? packet.dts() : packet.pts();
        if (time == Packet.NO_TIMESTAMP) {
            throw new IllegalArgumentException("a transport stream packet needs a timestamp");
        }
        var ttmlSegments = stream.ttmlProfile != null ? ttmlSegments(stream, packet) : null;
        var newConfig = ConfigChanges.changed(packet, stream.acceptedConfig);
        if (newConfig != null) {
            switch (stream.track.codec()) {
                case H264, HEVC, VVC -> {
                    if (parseNalConfig(stream.track.codec(), newConfig) == null) {
                        throw new MediaException.Malformed("the new " + stream.track.codec().displayName()
                                + " configuration of track " + packet.trackId() + " cannot be parsed");
                    }
                }
                case AV1 -> {
                    if (newConfig.length < 4 || (newConfig[0] & 0x80) == 0) {
                        throw new MediaException.Malformed("the new AV1 configuration of track " + packet.trackId()
                                + " is not an av1C record");
                    }
                }
                case MPEG4_PART2 -> {
                    if (newConfig.length == 0) {
                        throw new MediaException.Malformed("the new MPEG-4 Part 2 configuration of track "
                                + packet.trackId() + " is empty");
                    }
                }
                case MPEG1_VIDEO, MPEG2_VIDEO -> {
                    if (MpegVideoHeaders.find(newConfig) == null) {
                        throw new MediaException.Malformed("the new " + stream.track.codec().displayName()
                                + " configuration of track " + packet.trackId() + " holds no sequence header");
                    }
                }
                case AAC -> {
                    if (stream.latm != null) {
                        Latm.carriedConfigBits(newConfig);
                    } else {
                        AdtsHeader.fromAudioSpecificConfig(newConfig);
                    }
                }
                default -> throw ConfigChanges.unsupported("MPEG-TS", packet.trackId());
            }
            stream.acceptedConfig = newConfig;
        }
        started = true;
        if (stream == reference) {
            if (cutNext) {
                cuts.addLast(stream.written);
                cutNext = false;
            }
            stream.written++;
        }
        if (stream.track.kind() == TrackKind.VIDEO && packet.dts() == Packet.NO_TIMESTAMP) {
            stream.window.add(packet);
            stream.pending.add(packet.pts());
            if (stream.window.size() > REORDER_WINDOW) {
                release(stream);
            }
        } else if (ttmlSegments != null) {
            for (var index = 0; index < ttmlSegments.size(); index++) {
                enqueue(stream, ttmlSegments.get(index), index == 0);
            }
        } else {
            enqueue(stream, packet);
        }
        drain(false);
    }

    /**
     * Gives the oldest packet of a track with presentation timestamps only a decoding time and
     * queues it for the interleaving.
     *
     * <p>Decoding times are the presentation times sorted, so that the n-th packet in decoding
     * order decodes at the n-th presentation time, less the reordering delay measured on the
     * first packets; each is kept at or below its packet's presentation time and above the
     * previous decoding time.
     *
     * @param stream the stream whose oldest packet is released
     */
    private void release(Stream stream) {
        if (!stream.delayKnown) {
            var sorted = new long[stream.window.size()];
            for (var index = 0; index < sorted.length; index++) {
                sorted[index] = stream.window.get(index).pts();
            }
            Arrays.sort(sorted);
            var delay = 0L;
            for (var index = 0; index < sorted.length; index++) {
                delay = Math.max(delay, sorted[index] - stream.window.get(index).pts());
            }
            stream.reorderDelay = delay;
            stream.delayKnown = true;
        }
        var packet = stream.window.removeFirst();
        var dts = stream.pending.poll() - stream.reorderDelay;
        if (stream.lastDts != Packet.NO_TIMESTAMP) {
            dts = Math.max(dts, stream.lastDts + 1);
        }
        dts = Math.min(dts, packet.pts());
        stream.lastDts = dts;
        enqueue(stream, packet.withTiming(packet.pts(), dts, packet.duration()));
    }

    /**
     * Queues a packet with a decoding time for the interleaving.
     *
     * @param stream the stream of the packet
     * @param packet the packet, with its decoding time set
     */
    private void enqueue(Stream stream, Packet packet) {
        enqueue(stream, packet, true);
    }

    /**
     * Queues a packet with a decoding time for the interleaving.
     *
     * @param stream the stream of the packet
     * @param packet the packet, with its decoding time set
     * @param advance whether the packet's time counts as the newest time written: {@code false} for the later
     * segments of a TTML packet, which are queued ahead of their time and must not hurry the other tracks; the
     * packet is then not the first queued of the packet written
     */
    private void enqueue(Stream stream, Packet packet, boolean advance) {
        var time = packet.dts() != Packet.NO_TIMESTAMP ? packet.dts() : packet.pts();
        var micros = stream.track.timeBase().toMicros(time);
        var cut = false;
        if (advance && stream == reference) {
            // the packets of a track leave the reordering window in the order they were written
            cut = !cuts.isEmpty() && cuts.peekFirst() == stream.queued;
            if (cut) {
                cuts.removeFirst();
            }
            stream.queued++;
        }
        stream.queue.add(new Queued(packet, micros, cut));
        queuedBytes += packet.size();
        if (advance) {
            newestMicros = Math.max(newestMicros, micros);
        }
    }

    /**
     * Cuts a TTML packet into DVB TTML segments (ETSI EN 303 560 clause 5.2.3), each framed as the PES data field of
     * a packet of its own.
     *
     * <p>A packet that lasts at most the maximum period of activation, or whose duration is unknown, is one segment
     * holding its document. A longer one is cut into segments of {@link #TTML_SEGMENT_MICROS} from its start to its
     * end: each holds the cues of the document that are active during it, written in the stream's profile, so that no
     * element of a segment ends before the segment begins or begins after its period of activation, or the empty
     * document when none is.
     *
     * @param stream the TTML stream
     * @param packet the packet, one TTML document whose times are times of the track
     * @return the segments, in time order
     * @throws MediaException.Malformed if the packet is not a TTML document
     * @throws MediaException.Unsupported if the packet holds images, which the text profiles of DVB TTML do not
     * carry
     * @throws MediaException.LimitExceeded if the document exceeds the default limits
     * @throws MediaException.CapacityExceeded if a segment does not fit a PES packet even compressed
     */
    private static List<Packet> ttmlSegments(Stream stream, Packet packet) throws MediaException.Malformed,
            MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded {
        var timeBase = stream.track.timeBase();
        var pts = packet.pts() != Packet.NO_TIMESTAMP ? packet.pts() : packet.dts();
        var document = TtmlDocument.parse(packet.data(), MediaLimits.DEFAULT);
        if (!document.images().isEmpty()) {
            throw new MediaException.Unsupported.Feature("DVB TTML", "a packet of TTML track " + packet.trackId()
                    + " holds images, but DVB TTML subtitles (ETSI EN 303 560) carry text profiles only");
        }
        var duration = packet.duration() > 0 ? timeBase.toMicros(packet.duration()) : 0;
        if (duration <= TTML_MAX_ACTIVATION_MICROS) {
            return List.of(packet.withData(ttmlDataField(packet, timeBase, pts, packet.data()))
                    .withTiming(pts, pts, packet.duration()));
        }
        var end = pts + packet.duration();
        var segments = new ArrayList<Packet>();
        for (var offset = 0L; ; offset += TTML_SEGMENT_MICROS) {
            var begin = pts + Rational.MICROSECONDS.rescale(offset, timeBase);
            if (begin >= end) {
                break;
            }
            var next = Math.min(end, pts + Rational.MICROSECONDS.rescale(offset + TTML_SEGMENT_MICROS, timeBase));
            var from = timeBase.toMicros(begin);
            var to = timeBase.toMicros(next);
            var active = new ArrayList<TtmlDocument.Cue>();
            for (var cue : document.cues()) {
                if (cue.endMicros() > from && cue.startMicros() < to) {
                    active.add(cue);
                }
            }
            var text = active.isEmpty() ? EMPTY_TTML : TtmlWriter.writeStyled(active, stream.ttmlProfile);
            segments.add(new Packet(packet.trackId(), ttmlDataField(packet, timeBase, begin, text), begin, begin,
                    next - begin, packet.flags(), PacketSideData.NONE));
        }
        return segments;
    }

    /**
     * Builds the PES data field of a DVB TTML segment (ETSI EN 303 560 clause 5.2.2.2, Table 16): the
     * {@code segment_mediatime} of the segment's activation, one TTML segment holding the document (type 1, or type 2
     * gzip compressed when the document does not fit a PES packet) and the {@code CRC_32} of the field.
     *
     * @param packet the packet the segment comes from, named in an error
     * @param timeBase the time base of the track
     * @param time the activation time of the segment, in the track's time base, which is also its media time
     * @param document the TTML document
     * @return the PES data field
     * @throws MediaException.CapacityExceeded if the document does not fit a PES packet even compressed
     */
    private static byte[] ttmlDataField(Packet packet, Rational timeBase, long time, byte[] document)
            throws MediaException.CapacityExceeded {
        var type = 0x01;
        var segment = document;
        if (segment.length > MAX_TTML_SEGMENT) {
            type = 0x02;
            segment = gzip(document);
            if (segment.length > MAX_TTML_SEGMENT) {
                throw new MediaException.CapacityExceeded("a TTML document of " + document.length + " bytes of track "
                        + packet.trackId() + " does not fit a PES packet even gzip compressed");
            }
        }
        var mediaTime = Math.max(0, timeBase.rescale(time, TTML_MEDIA_TIME)) & 0xFFFF_FFFF_FFFFL;
        var out = new ByteWriter(segment.length + 14);
        out.u16be((int) (mediaTime >>> 32));
        out.u32be(mediaTime & 0xFFFF_FFFFL);
        out.u8(1);
        out.u8(type);
        out.u16be(segment.length);
        out.bytes(segment);
        var field = out.toByteArray();
        var crc = Crc32Mpeg.update(Crc32Mpeg.MPEG_INIT, field, 0, field.length);
        var result = Arrays.copyOf(field, field.length + 4);
        for (var index = 0; index < 4; index++) {
            result[field.length + index] = (byte) (crc >>> (24 - 8 * index));
        }
        return result;
    }

    /**
     * Compresses a TTML document with gzip (RFC 1952), as a type 2 TTML segment holds it.
     *
     * @param document the TTML document as UTF-8 bytes
     * @return the gzip stream
     */
    private static byte[] gzip(byte[] document) {
        var out = new ByteArrayOutputStream(document.length / 4 + 64);
        try (var gzip = new GZIPOutputStream(out)) {
            gzip.write(document);
        } catch (IOException exception) {
            // a ByteArrayOutputStream never fails
            throw new AssertionError(exception);
        }
        return out.toByteArray();
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalStateException if the muxer is already finished
     * @throws IOException if writing the output fails
     * @throws MediaException.Malformed if a packet held back for interleaving fails as
     * {@link #writePacket(Packet)} describes
     * @throws MediaException.LimitExceeded {@inheritDoc}
     * @throws MediaException.CapacityExceeded if a packet held back for interleaving, or the last audio PES packet,
     * does not fit its frame or PES packet
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    @Override
    public void finish()
            throws IOException, MediaException.Malformed, MediaException.LimitExceeded, MediaException.CapacityExceeded,
                   InterruptedException {
        output.<MediaException.Malformed, MediaException.LimitExceeded, MediaException.CapacityExceeded>finish(
                this::complete, undoFinish());
    }

    /**
     * Records the state of the muxer between two of its calls, for a package whose finish is taken back: what its
     * packets and its finish change, and its output's position.
     *
     * @return puts the muxer back to this time; the segments it wrote since are the caller's to take back
     */
    private MuxerCheckpoints.Checkpoint checkpoint(boolean hold) throws IOException, InterruptedException {
        var fields = undoFinish();
        var reference = this.reference;
        return MuxerCheckpoints.of(() -> {
            fields.run();
            this.reference = reference;
        }, output, hold);
    }

    /**
     * Saves the state that {@link #complete()} changes.
     *
     * @return puts the muxer back to its state at the time of this call
     */
    private Runnable undoFinish() {
        var shift = this.shift;
        var lastPcr = this.lastPcr;
        var currentPcr = this.currentPcr;
        var packetsWritten = this.packetsWritten;
        var lastArrival = this.lastArrival;
        var lastPsi = this.lastPsi;
        var tablesDue = this.tablesDue;
        var patCounter = this.patCounter;
        var sdtCounter = this.sdtCounter;
        var newestMicros = this.newestMicros;
        var queuedBytes = this.queuedBytes;
        var sequence = this.sequence;
        var segmentStart = this.segmentStart;
        var segmentEnd = this.segmentEnd;
        var segmentIndependent = this.segmentIndependent;
        var cutNext = this.cutNext;
        var cuts = List.copyOf(this.cuts);
        var started = this.started;
        var finished = this.finished;
        var buffer = this.buffer.undo();
        var undone = new ArrayList<Runnable>();
        for (var stream : streams) {
            undone.add(stream.undo());
        }
        for (var program : programs) {
            undone.add(program.undo());
        }
        return () -> {
            this.shift = shift;
            this.lastPcr = lastPcr;
            this.currentPcr = currentPcr;
            this.packetsWritten = packetsWritten;
            this.lastArrival = lastArrival;
            this.lastPsi = lastPsi;
            this.tablesDue = tablesDue;
            this.patCounter = patCounter;
            this.sdtCounter = sdtCounter;
            this.newestMicros = newestMicros;
            this.queuedBytes = queuedBytes;
            this.sequence = sequence;
            this.segmentStart = segmentStart;
            this.segmentEnd = segmentEnd;
            this.segmentIndependent = segmentIndependent;
            this.cutNext = cutNext;
            this.cuts.clear();
            this.cuts.addAll(cuts);
            this.started = started;
            this.finished = finished;
            buffer.run();
            undone.forEach(Runnable::run);
        };
    }

    private void complete()
            throws IOException, MediaException.Malformed, MediaException.LimitExceeded,
                   MediaException.CapacityExceeded {
        if (finished) {
            throw new IllegalStateException("the muxer is already finished");
        }
        for (var stream : streams) {
            while (!stream.window.isEmpty()) {
                release(stream);
            }
        }
        drain(true);
        for (var stream : streams) {
            flushAudio(stream);
        }
        if (shift == Long.MIN_VALUE && !streams.isEmpty()) {
            shift = 0;
            writeTables();
        }
        finished = true;
        if (segments != null) {
            closeSegment(segmentEnd);
        } else if (buffer.size() > 0) {
            buffer.writeTo(output);
            buffer.reset();
        }
    }

    /**
     * Marks the muxer finished without writing what is still queued; the output is not closed.
     */
    @Override
    public void close() {
        finished = true;
        output.close();
    }

    /**
     * Returns the stream of a track.
     *
     * @param trackId the track identifier
     * @return the stream, or {@code null}
     */
    private Stream streamOf(int trackId) {
        for (var stream : streams) {
            if (stream.track.id() == trackId) {
                return stream;
            }
        }
        return null;
    }

    /**
     * Writes queued packets in decoding-time order while the interleaving allows.
     *
     * @param all whether to write every queued packet
     */
    private void drain(boolean all) throws IOException, MediaException.Malformed, MediaException.CapacityExceeded {
        while (true) {
            Stream oldest = null;
            var complete = true;
            for (var stream : streams) {
                var head = stream.queue.peekFirst();
                if (head == null) {
                    if (stream.track.kind() != TrackKind.DATA) {
                        complete = false;
                    }
                } else if (oldest == null || head.micros < oldest.queue.peekFirst().micros) {
                    oldest = stream;
                }
            }
            if (oldest == null) {
                return;
            }
            var head = oldest.queue.peekFirst();
            if (!all && !complete && newestMicros - head.micros <= MAX_INTERLEAVE_MICROS && queuedBytes <= MAX_QUEUED_BYTES) {
                return;
            }
            oldest.queue.removeFirst();
            queuedBytes -= head.packet.size();
            emit(oldest, head.packet, head.cut);
        }
    }

    /**
     * Writes one packet in interleaved order.
     *
     * @param stream the packet's stream
     * @param packet the packet to write
     * @param cut whether {@link #startSegment()} starts a new segment with the packet
     */
    private void emit(Stream stream, Packet packet, boolean cut)
            throws IOException, MediaException.Malformed, MediaException.CapacityExceeded {
        var timeBase = stream.track.timeBase();
        var pts = packet.pts() != Packet.NO_TIMESTAMP ? packet.pts() : packet.dts();
        var dts = packet.dts() != Packet.NO_TIMESTAMP ? packet.dts() : packet.pts();
        var pts90 = timeBase.rescale(pts, TICKS);
        var dts90 = timeBase.rescale(dts, TICKS);
        if (shift == Long.MIN_VALUE) {
            var origin = options.timestampOriginMicros();
            shift = options.delayMicros() * 9 / 100 - (origin.isPresent()
                    ? Rational.MICROSECONDS.rescale(origin.getAsLong(), TICKS) : dts90);
            tablesDue = true;
        }
        var ptsMicros = timeBase.toMicros(pts);
        if (stream == reference) {
            var key = stream.track.kind() != TrackKind.VIDEO || packet.keyframe();
            if (segments != null && segmentStart != Long.MIN_VALUE
                    && (cut || key && ptsMicros - segmentStart >= options.segmentMicros())) {
                for (var other : streams) {
                    flushAudio(other);
                }
                closeSegment(ptsMicros);
                tablesDue = true;
            }
            if (segmentStart == Long.MIN_VALUE) {
                segmentStart = ptsMicros;
                segmentIndependent = key;
            }
            var end = ptsMicros + (packet.duration() > 0 ? timeBase.toMicros(packet.duration()) : 0);
            segmentEnd = Math.max(segmentEnd, end);
        }
        var ptsOut = pts90 + shift;
        var dtsOut = dts90 + shift;
        if (tablesDue || dtsOut - lastPsi >= options.psiIntervalMicros() * 9 / 100) {
            writeTables();
            lastPsi = dtsOut;
            tablesDue = false;
        }
        switch (stream.track.kind()) {
            case VIDEO -> writePes(stream, videoPayload(stream, packet), ptsOut, dtsOut, packet.keyframe());
            case DATA -> {
                if (stream.splice) {
                    writeSplice(stream, packet);
                } else if (stream.klv) {
                    writePes(stream, metadataCell(stream, packet.data()), ptsOut, ptsOut, true);
                } else {
                    writePes(stream, packet.data(), ptsOut, ptsOut, true);
                }
            }
            case AUDIO -> {
                if (stream.pcmFrames > 0) {
                    writePcm(stream, packet, ptsOut);
                } else {
                    gather(stream, packet, ptsOut);
                }
            }
        }
    }

    /**
     * Adds an audio frame to the PES packet being gathered for its stream, writing the gathered
     * packet first when the frame would make it too long. The LATM frame that opens a PES packet carries the
     * {@code StreamMuxConfig}, so that decoding can start at every PES packet.
     *
     * @param stream the audio stream of the frame
     * @param packet the frame
     * @param ptsOut the frame's PES presentation time
     */
    private void gather(Stream stream, Packet packet, long ptsOut) throws IOException, MediaException.CapacityExceeded {
        var frame = audioFrame(stream, packet);
        var limit = stream == stream.program.pcrStream ? Math.min(MAX_AUDIO_TICKS, options.pcrIntervalMicros() * 9 / 100)
                : MAX_AUDIO_TICKS;
        if (stream.gathered.size() > 0
                && (stream.gathered.size() + frame.length > MAX_AUDIO_PES || ptsOut - stream.gatheredPts >= limit)) {
            flushAudio(stream);
            if (stream.latm != null) {
                // the PES packet now opens with this frame, which carries the configuration
                frame = stream.latm.frame(packet.data(), true);
            }
        }
        if (stream.gathered.size() == 0) {
            stream.gatheredPts = ptsOut;
        }
        stream.gathered.bytes(frame);
        if (stream.gathered.size() >= MAX_AUDIO_PES) {
            flushAudio(stream);
        }
    }

    /**
     * Writes the audio PES packet being gathered for a stream, if any.
     *
     * @param stream the audio stream to flush
     */
    private void flushAudio(Stream stream) throws IOException, MediaException.CapacityExceeded {
        if (stream.gathered.size() == 0) {
            return;
        }
        var payload = stream.gathered.toByteArray();
        stream.gathered.reset();
        writePes(stream, payload, stream.gatheredPts, stream.gatheredPts, true);
    }

    /**
     * Frames an audio packet for its stream type.
     *
     * @param stream the audio stream of the packet
     * @param packet the audio packet to frame
     * @return the bytes the PES packet carries for it
     * @throws MediaException.CapacityExceeded if the frame does not fit an ADTS or LOAS frame
     */
    private byte[] audioFrame(Stream stream, Packet packet) throws MediaException.CapacityExceeded {
        var newConfig = ConfigChanges.acceptedChange(packet, stream.appliedConfig);
        if (newConfig != null && stream.track.codec() == Codec.AAC) {
            try {
                configureAac(stream, newConfig);
            } catch (MediaException.Malformed | MediaException.Unsupported exception) {
                throw new AssertionError("writePacket accepted the configuration", exception);
            }
            stream.appliedConfig = newConfig;
        }
        var data = packet.data();
        return switch (stream.track.codec()) {
            case AAC -> {
                if (stream.latm != null) {
                    var withConfig = stream.gathered.size() == 0 || stream.latmConfigDue;
                    stream.latmConfigDue = false;
                    yield stream.latm.frame(data, withConfig);
                }
                var length = AdtsHeader.SIZE + data.length;
                if (length > AdtsHeader.MAX_FRAME_LENGTH) {
                    throw new MediaException.CapacityExceeded("an AAC frame of " + data.length
                            + " bytes does not fit an ADTS frame");
                }
                var frame = new byte[length];
                stream.adts.write(frame, 0, length);
                System.arraycopy(data, 0, frame, AdtsHeader.SIZE, data.length);
                if (stream.sampleAes != null) {
                    stream.sampleAes.audio(frame, Codec.AAC, AdtsHeader.SIZE);
                }
                yield frame;
            }
            case OPUS -> opusFrame(stream, packet);
            case AC3, EAC3 -> {
                if (stream.sampleAes == null) {
                    yield data;
                }
                var frame = data.clone();
                stream.sampleAes.audio(frame, stream.track.codec(), 0);
                yield frame;
            }
            default -> data;
        };
    }

    /**
     * Prefixes an Opus packet with its {@code opus_control_header}.
     *
     * @param stream the Opus stream of the packet
     * @param packet the Opus packet to prefix
     * @return the access unit
     */
    private byte[] opusFrame(Stream stream, Packet packet) {
        var data = packet.data();
        var startTrim = 0;
        if (stream.firstOpus) {
            stream.firstOpus = false;
            startTrim = Math.min(stream.opusPreSkip, 0x1FFF);
        }
        var endTrim = 0;
        if (packet.duration() > 0) {
            var coded = AudioConfigs.opusPacketSamples(data);
            var duration = stream.track.timeBase().rescale(packet.duration(), Rational.timeBaseOf(48_000));
            if (coded > 0 && duration < coded) {
                endTrim = (int) Math.min(0x1FFF, coded - duration);
            }
        }
        var header = new ByteWriter(16 + data.length / 255);
        header.u8(0x7F);
        header.u8(0xE0 | (startTrim > 0 ? 0x10 : 0) | (endTrim > 0 ? 0x08 : 0));
        var size = data.length;
        while (size >= 255) {
            header.u8(0xFF);
            size -= 255;
        }
        header.u8(size);
        if (startTrim > 0) {
            header.u16be(startTrim);
        }
        if (endTrim > 0) {
            header.u16be(endTrim);
        }
        header.bytes(data);
        return header.toByteArray();
    }

    /**
     * Converts a video packet into the PES payload of its stream type.
     *
     * @param stream the video stream
     * @param packet a packet of the stream's track
     * @return the payload
     */
    private static byte[] videoPayload(Stream stream, Packet packet) throws MediaException.Malformed {
        return switch (stream.track.codec()) {
            case AV1 -> av1AccessUnit(stream, packet);
            case MPEG4_PART2 -> mpeg4Frame(stream, packet);
            case MPEG1_VIDEO, MPEG2_VIDEO -> mpegVideoFrame(stream, packet);
            default -> annexB(stream, packet);
        };
    }

    /**
     * Converts an AV1 temporal unit into the start-code format of the AOM "Carriage of AV1 in MPEG-2 TS"
     * section 3.2: every OBU, with its size field, gets the start code {@code 00 00 01} and an emulation
     * prevention byte {@code 03} after every {@code 00 00} that a byte of value 0 to 3 follows. The unit opens
     * with a temporal delimiter, and a key frame without a sequence header gets the one of the track's
     * configuration; the temporal delimiters of the packet are dropped.
     *
     * @param stream the AV1 stream, which holds the sequence header
     * @param packet the temporal unit, OBUs with size fields but possibly the last
     * @return the PES payload
     * @throws IllegalArgumentException if an OBU overruns the packet
     * @throws MediaException.Malformed if the input is corrupt
     */
    private static byte[] av1AccessUnit(Stream stream, Packet packet) throws MediaException.Malformed {
        var newConfig = ConfigChanges.acceptedChange(packet, stream.appliedConfig);
        if (newConfig != null) {
            configureAv1(stream, newConfig);
            stream.appliedConfig = newConfig;
        }
        var data = packet.data();
        var out = new ByteWriter(data.length + data.length / 64 + stream.parameterSets.length + 32);
        out.u24be(1);
        out.u8(0x12);
        out.u8(0);
        var hasSequenceHeader = false;
        for (var offset = 0; offset < data.length; ) {
            var obuEnd = av1ObuEnd(data, offset);
            if (((data[offset] >> 3) & 0x0F) == 1) {
                hasSequenceHeader = true;
            }
            offset = obuEnd;
        }
        if (packet.keyframe() && !hasSequenceHeader && stream.parameterSets.length > 0) {
            for (var offset = 0; offset < stream.parameterSets.length; ) {
                var obuEnd = av1ObuEnd(stream.parameterSets, offset);
                startCodeObu(out, stream.parameterSets, offset, obuEnd);
                offset = obuEnd;
            }
        }
        for (var offset = 0; offset < data.length; ) {
            var obuEnd = av1ObuEnd(data, offset);
            if (((data[offset] >> 3) & 0x0F) != 2) {
                startCodeObu(out, data, offset, obuEnd);
            }
            offset = obuEnd;
        }
        return out.toByteArray();
    }

    /**
     * Returns the end of the OBU starting at an index.
     *
     * <p>An OBU without a size field extends to the end of the data, as the last OBU of an ISOBMFF or Matroska
     * sample may.
     *
     * @param data the OBUs, each with its size field but the last
     * @param offset the index of the OBU header
     * @return the index after the OBU
     * @throws MediaException.Malformed if the OBU overruns the data
     */
    private static int av1ObuEnd(byte[] data, int offset) throws MediaException.Malformed {
        var header = data[offset] & 0xFF;
        if ((header & 0x02) == 0) {
            if (offset + ((header & 0x04) != 0 ? 2 : 1) > data.length) {
                throw new MediaException.Malformed("an AV1 OBU header overruns the packet");
            }
            return data.length;
        }
        var position = offset + ((header & 0x04) != 0 ? 2 : 1);
        var size = 0L;
        for (var shift = 0; ; shift += 7) {
            if (position >= data.length || shift > 49) {
                throw new MediaException.Malformed("an AV1 OBU size overruns the packet");
            }
            var b = data[position++] & 0xFF;
            size |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                break;
            }
        }
        if (size > data.length - position) {
            throw new MediaException.Malformed("an AV1 OBU overruns the packet");
        }
        return position + (int) size;
    }

    /**
     * Writes one OBU behind a start code, with emulation prevention.
     *
     * @param out the payload being written
     * @param data the bytes
     * @param from the index of the OBU header
     * @param to the index after the OBU
     */
    private static void startCodeObu(ByteWriter out, byte[] data, int from, int to) {
        out.u24be(1);
        var zeros = 0;
        for (var index = from; index < to; index++) {
            var value = data[index] & 0xFF;
            if (zeros >= 2 && value <= 3) {
                out.u8(3);
                zeros = 0;
            }
            out.u8(value);
            zeros = value == 0 ? zeros + 1 : 0;
        }
    }

    /**
     * Prepends the decoder configuration (the visual object sequence, visual object and video object layer
     * headers) to an MPEG-4 Part 2 key frame that does not start with it.
     *
     * @param stream the MPEG-4 Part 2 stream, which holds the configuration
     * @param packet the frame
     * @return the PES payload
     */
    private static byte[] mpeg4Frame(Stream stream, Packet packet) {
        var newConfig = ConfigChanges.acceptedChange(packet, stream.appliedConfig);
        if (newConfig != null) {
            stream.parameterSets = newConfig;
            stream.appliedConfig = newConfig;
        }
        var data = packet.data();
        if (!packet.keyframe() || startsWithHeaders(data)) {
            return data;
        }
        var frame = Arrays.copyOf(stream.parameterSets, stream.parameterSets.length + data.length);
        System.arraycopy(data, 0, frame, stream.parameterSets.length, data.length);
        return frame;
    }

    /**
     * Prepends the sequence header of the track's configuration to an MPEG-1 or MPEG-2 video key frame that does
     * not start with one, so that decoding can start at every key frame.
     *
     * @param stream the MPEG video stream, which holds the configuration, empty without one
     * @param packet the frame
     * @return the PES payload
     */
    private static byte[] mpegVideoFrame(Stream stream, Packet packet) {
        var newConfig = ConfigChanges.acceptedChange(packet, stream.appliedConfig);
        if (newConfig != null) {
            stream.parameterSets = newConfig;
            stream.appliedConfig = newConfig;
        }
        var data = packet.data();
        if (!packet.keyframe() || stream.parameterSets.length == 0 || MpegVideoHeaders.startsWithSequenceHeader(data)) {
            return data;
        }
        var frame = Arrays.copyOf(stream.parameterSets, stream.parameterSets.length + data.length);
        System.arraycopy(data, 0, frame, stream.parameterSets.length, data.length);
        return frame;
    }

    /**
     * Returns whether an MPEG-4 Part 2 frame starts with a visual object sequence, visual object or video
     * object layer header.
     *
     * @param data the frame
     * @return {@code true} when its first start code is one of those headers
     */
    private static boolean startsWithHeaders(byte[] data) {
        for (var index = 0; index + 3 < data.length; index++) {
            if (data[index] == 0 && data[index + 1] == 0 && data[index + 2] == 1) {
                var code = data[index + 3] & 0xFF;
                return code == 0xB0 || code == 0xB5 || (code >= 0x00 && code <= 0x2F);
            }
        }
        return false;
    }

    /**
     * Writes a PCM packet as PES packets of at most {@code pcmFrames} sample frames, each with its header:
     * the Blu-ray linear PCM header, with big-endian words in the stream's channel order and an odd channel
     * count padded with a silent channel, or the SMPTE ST 302 header, with every word sent least significant bit
     * first and followed by its validity, user, channel status and framing bits (all zero but the framing bit of
     * the first subframe of every block of 192 frames).
     *
     * @param stream the PCM stream
     * @param packet the interleaved samples
     * @param ptsOut the PES presentation time of the packet
     */
    private void writePcm(Stream stream, Packet packet, long ptsOut)
            throws IOException, MediaException.CapacityExceeded {
        var data = packet.data();
        var frameBytes = stream.pcmChannels * stream.pcmWidth;
        var frames = data.length / frameBytes;
        var rate = ((AudioTrack) stream.track).sampleRate();
        for (var first = 0; first < frames; first += stream.pcmFrames) {
            var count = Math.min(stream.pcmFrames, frames - first);
            var pts = ptsOut + (long) first * 90_000 / rate;
            var payload = stream.lpcm ? lpcmPayload(stream, data, first * frameBytes, count)
                    : aes3Payload(stream, data, first * frameBytes, count);
            writePes(stream, payload, pts, pts, true);
        }
    }

    /**
     * Builds the payload of a Blu-ray linear PCM PES packet.
     *
     * @param stream the PCM stream
     * @param data the interleaved samples
     * @param offset the index of the first frame
     * @param frames the number of frames
     * @return the payload, header included
     */
    private static byte[] lpcmPayload(Stream stream, byte[] data, int offset, int frames) {
        var channels = stream.pcmChannels;
        var stored = channels + (channels & 1);
        var width = stream.pcmWidth;
        var size = frames * stored * width;
        var payload = new byte[4 + size];
        payload[0] = (byte) (size >> 8);
        payload[1] = (byte) size;
        payload[2] = (byte) (stream.lpcmHeader >> 8);
        payload[3] = (byte) stream.lpcmHeader;
        var in = offset;
        var out = 4;
        for (var frame = 0; frame < frames; frame++) {
            for (var channel = 0; channel < channels; channel++) {
                var target = out + stream.lpcmOrder[channel] * width;
                for (var index = 0; index < width; index++) {
                    payload[target + index] = data[in + (stream.pcmLittleEndian ? width - 1 - index : index)];
                }
                in += width;
            }
            out += stored * width;
        }
        return payload;
    }

    /**
     * Builds the payload of a SMPTE ST 302 PES packet.
     *
     * @param stream the PCM stream
     * @param data the interleaved samples
     * @param offset the index of the first frame
     * @param frames the number of frames
     * @return the payload, header included
     */
    private static byte[] aes3Payload(Stream stream, byte[] data, int offset, int frames) {
        var bits = stream.pcmBits;
        var channels = stream.pcmChannels;
        var size = frames * channels * (bits + 4) / 8;
        var payload = new byte[4 + size];
        payload[0] = (byte) (size >> 8);
        payload[1] = (byte) size;
        payload[2] = (byte) ((channels / 2 - 1) << 6);
        payload[3] = (byte) ((bits == 16 ? 0 : bits == 20 ? 1 : 2) << 4);
        var bit = 32L;
        var width = stream.pcmWidth;
        var in = offset;
        for (var frame = 0; frame < frames; frame++) {
            var blockStart = stream.aes3Frame % 192 == 0;
            stream.aes3Frame++;
            for (var channel = 0; channel < channels; channel++) {
                var value = 0;
                for (var index = 0; index < width; index++) {
                    var b = data[in + (stream.pcmLittleEndian ? index : width - 1 - index)] & 0xFF;
                    value |= b << (8 * index);
                }
                in += width;
                if (bits == 20) {
                    value >>>= 4;
                }
                for (var index = 0; index < bits; index++, bit++) {
                    if (((value >>> index) & 1) != 0) {
                        payload[(int) (bit >>> 3)] |= (byte) (0x80 >>> (int) (bit & 7));
                    }
                }
                bit += 3;
                if (blockStart && channel % 2 == 0) {
                    payload[(int) (bit >>> 3)] |= (byte) (0x80 >>> (int) (bit & 7));
                }
                bit++;
            }
        }
        return payload;
    }

    /**
     * Writes an SCTE 35 {@code splice_info_section} on its stream's PID, its {@code pts_adjustment} moved by the
     * offset the muxer adds to every timestamp.
     *
     * @param stream the SCTE 35 stream
     * @param cue the section, its {@code CRC_32} included
     * @throws IllegalArgumentException if the packet is not a {@code splice_info_section} whose length and
     * {@code CRC_32} hold
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if the input is corrupt
     */
    private void writeSplice(Stream stream, Packet cue) throws IOException, MediaException.Malformed {
        var section = cue.data();
        if (section.length < 15 || (section[0] & 0xFF) != Psi.SPLICE_INFO_TABLE
                || 3 + ((section[1] & 0x0F) << 8 | (section[2] & 0xFF)) != section.length
                || Crc32Mpeg.update(Crc32Mpeg.MPEG_INIT, section, 0, section.length) != 0) {
            throw new MediaException.Malformed("an SCTE 35 packet must be a whole splice_info_section with its CRC_32");
        }
        section = Scte35Parser.rebased(section, shift);
        var position = 0;
        var first = true;
        while (position < section.length) {
            startPacket(stream.pid, first, false, true, stream.counter);
            stream.counter = (stream.counter + 1) & 0x0F;
            var cursor = 4;
            if (first) {
                this.packet[cursor++] = 0;
            }
            var take = Math.min(PACKET - cursor, section.length - position);
            System.arraycopy(section, position, this.packet, cursor, take);
            Arrays.fill(this.packet, cursor + take, PACKET, (byte) 0xFF);
            position += take;
            first = false;
            commit(-1, null);
        }
    }

    /**
     * Converts an access unit of length-prefixed NAL units into an Annex B access unit that
     * starts with an access unit delimiter and carries the parameter sets when it is a key frame
     * without them.
     *
     * @param stream the video stream, which holds the NAL length size and parameter sets
     * @param packet the access unit
     * @return the Annex B bytes
     * @throws MediaException.Malformed if a new configuration cannot be parsed or a NAL unit length overruns the
     * packet
     */
    private static byte[] annexB(Stream stream, Packet packet) throws MediaException.Malformed {
        var codec = stream.track.codec();
        var newConfig = ConfigChanges.acceptedChange(packet, stream.appliedConfig);
        if (newConfig != null) {
            var parsed = parseNalConfig(codec, newConfig);
            stream.lengthSize = parsed.lengthSize();
            stream.parameterSets = NalUnits.annexBParameterSets(parsed.parameterSets());
            stream.appliedConfig = newConfig;
        }
        var data = packet.data();
        var lengthSize = stream.lengthSize;
        if (stream.sampleAes != null) {
            data = stream.sampleAes.video(data, lengthSize);
            lengthSize = 4;
        }
        var delimiter = switch (codec) {
            case HEVC -> HEVC_DELIMITER;
            case VVC -> packet.keyframe() ? VVC_KEY_DELIMITER : VVC_DELIMITER;
            default -> AVC_DELIMITER;
        };
        return NalUnits.toAnnexB(data, lengthSize, codec, packet.keyframe() ? stream.parameterSets : null,
                delimiter);
    }

    /**
     * Takes apart the configuration record of an H.264, HEVC or VVC track.
     *
     * @param codec the codec of the track
     * @param config the {@code avcC}, {@code hvcC} or {@code vvcC} record, or {@code null}
     * @return the length prefix size and parameter sets, or {@code null} when the record is missing or truncated
     * @throws MediaException.Malformed if the record is corrupt, holds a slice, which would join every key frame, in
     * the clear where the stream is encrypted, or holds a unit with a start code emulation, which the byte stream
     * would carry as other units, slices among them
     */
    private static NalRecords.Parsed parseNalConfig(Codec codec, byte[] config) throws MediaException.Malformed {
        var parsed = switch (codec) {
            case HEVC -> NalConfigs.parseHevc(config);
            case VVC -> NalConfigs.parseVvc(config);
            default -> NalConfigs.parseAvc(config);
        };
        if (parsed != null) {
            for (var unit : parsed.parameterSets()) {
                if (holdsStartCodeEmulation(unit)) {
                    throw new MediaException.Malformed("the " + codec.displayName() + " configuration holds a "
                            + "parameter set with a start code emulation, which a byte stream cannot carry");
                }
                if (unit.length > 0 && isSlice(NalUnits.type(unit, 0, unit.length, codec), codec)) {
                    throw new MediaException.Malformed("the " + codec.displayName()
                            + " configuration holds a slice among its parameter sets");
                }
            }
        }
        return parsed;
    }

    /**
     * {@return whether a NAL unit holds {@code 00 00 00}, {@code 00 00 01} or {@code 00 00 02}, which no NAL unit may
     * hold (ITU-T H.264 clause 7.4.1, H.265 and H.266 clause 7.4.2.1) and which a byte stream reads as the end of the
     * unit, and with {@code 01} as the start of another}
     *
     * @param unit the whole NAL unit
     */
    private static boolean holdsStartCodeEmulation(byte[] unit) {
        for (var index = 0; index + 2 < unit.length; index++) {
            if (unit[index] == 0 && unit[index + 1] == 0 && (unit[index + 2] & 0xFF) <= 2) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@return whether a NAL unit type is a slice of a codec, reserved VCL types of HEVC and VVC included}
     *
     * @param type the NAL unit type, or -1 for a unit without a whole header
     * @param codec the codec: {@link Codec#H264}, {@link Codec#HEVC} or {@link Codec#VVC}
     */
    private static boolean isSlice(int type, Codec codec) {
        return switch (codec) {
            case HEVC -> type >= 0 && type <= 31;
            case VVC -> type >= 0 && VvcSyntax.isSlice(type);
            default -> type >= 1 && type <= 5;
        };
    }

    /**
     * Writes one PES packet, split into transport packets.
     *
     * @param stream the stream the PES packet belongs to
     * @param payload the PES payload
     * @param ptsOut the PES presentation time, before the 33-bit wrap
     * @param dtsOut the PES decoding time, before the 33-bit wrap
     * @param key whether the payload starts with a random access point
     */
    private void writePes(Stream stream, byte[] payload, long ptsOut, long dtsOut, boolean key)
            throws IOException, MediaException.CapacityExceeded {
        var delay = options.delayMicros() * 9 / 100;
        var due = (dtsOut - delay) * 300;
        if (options.muxRate() > 0) {
            while (pcrAt(packetsWritten) < due) {
                var now = pcrAt(packetsWritten);
                var stalest = stalestClock(false);
                if (now - stalest.lastPcr >= pcrInterval()) {
                    writePcrOnly(stalest, now);
                } else {
                    writeNull();
                }
            }
        } else {
            var target = Math.max(lastPcr + 1, due);
            while (true) {
                var stalest = stalestClock(true);
                if (stalest == null || target - stalest.lastPcr <= pcrInterval()) {
                    break;
                }
                writePcrOnly(stalest, stalest.lastPcr + pcrInterval());
            }
            currentPcr = Math.max(currentPcr, target);
        }
        var withDts = dtsOut != ptsOut;
        var headerLength = withDts ? 10 : 5;
        var length = 3 + headerLength + payload.length;
        if (length > 0xFFFF && stream.track.kind() != TrackKind.VIDEO) {
            throw new MediaException.CapacityExceeded("a " + stream.track.codec().displayName() + " packet of "
                    + payload.length + " bytes does not fit a PES packet");
        }
        var pes = new ByteWriter(payload.length + 9 + headerLength);
        pes.u8(0);
        pes.u8(0);
        pes.u8(1);
        pes.u8(stream.streamId);
        pes.u16be(length > 0xFFFF || (stream.streamId & 0xF0) == 0xE0 ? 0 : length);
        pes.u8(0x84);
        pes.u8(withDts ? 0xC0 : 0x80);
        pes.u8(headerLength);
        writeTimestamp(pes, withDts ? 3 : 2, ptsOut);
        if (withDts) {
            writeTimestamp(pes, 1, dtsOut);
        }
        pes.bytes(payload);
        var bytes = pes.toByteArray();
        var position = 0;
        var first = true;
        var program = stream.program;
        while (position < bytes.length) {
            if (options.muxRate() > 0 && programs.size() > 1) {
                refreshClocks(program);
            }
            var pcr = -1L;
            if (stream == program.pcrStream) {
                var now = options.muxRate() > 0 ? pcrAt(packetsWritten) : currentPcr;
                if (first || now - program.lastPcr >= pcrInterval()) {
                    pcr = now;
                }
            }
            var randomAccess = first && key;
            var fields = pcr >= 0 || randomAccess ? 2 + (pcr >= 0 ? 6 : 0) : 0;
            var remaining = bytes.length - position;
            var adaptation = remaining < PAYLOAD - fields ? PAYLOAD - remaining : fields;
            var take = PAYLOAD - adaptation;
            startPacket(stream.pid, first, adaptation > 0, true, stream.counter);
            stream.counter = (stream.counter + 1) & 0x0F;
            var cursor = 4;
            if (adaptation > 0) {
                cursor = writeAdaptation(cursor, adaptation, pcr, randomAccess,
                        randomAccess && stream.track.codec() == Codec.AV1);
            }
            System.arraycopy(bytes, position, packet, cursor, take);
            position += take;
            first = false;
            commit(pcr, program);
        }
    }

    /**
     * Writes, at a constant rate, a clock reference for every other program whose last one is an interval old, so
     * that the long PES packets of one program do not starve the clocks of the others.
     *
     * @param writing the program whose PES packet is being written, which carries its own clock reference
     */
    private void refreshClocks(Program writing) throws IOException {
        for (var other : programs) {
            var now = pcrAt(packetsWritten);
            if (other != writing && now - other.lastPcr >= pcrInterval()) {
                writePcrOnly(other, now);
            }
        }
    }

    /**
     * Returns the program whose clock reference is the oldest.
     *
     * @param started whether to consider only the programs whose clock reference was written
     * @return the program, or {@code null} when none is considered
     */
    private Program stalestClock(boolean started) {
        Program stalest = null;
        for (var program : programs) {
            if ((!started || program.lastPcr >= 0) && (stalest == null || program.lastPcr < stalest.lastPcr)) {
                stalest = program;
            }
        }
        return stalest;
    }

    /**
     * Returns whether a stream uses a stream type that only Blu-ray programs define, Blu-ray linear PCM
     * ({@code 0x80}), so that the program carries the {@code "HDMV"} registration.
     *
     * @param stream the declared stream to check
     * @return {@code true} for those streams
     */
    private static boolean blurayType(Stream stream) {
        return stream.lpcm;
    }

    /**
     * Wraps a KLV metadata access unit in a metadata access unit cell (ISO/IEC 13818-1 clause 2.12.4, as MISB ST 1402
     * carries synchronous KLV): the stream's {@code metadata_service_id}, a {@code sequence_number} counting the cells
     * of the stream modulo 256, a complete cell ({@code cell_fragment_indication} {@code 11}) that is a random access
     * point, and the 16-bit length of the data.
     *
     * @param stream the KLV stream
     * @param data the access unit: one or more KLV items
     * @return the PES payload
     * @throws IllegalArgumentException if the access unit is longer than a cell holds
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     */
    private static byte[] metadataCell(Stream stream, byte[] data) throws MediaException.CapacityExceeded {
        if (data.length > 0xFFFF) {
            throw new MediaException.CapacityExceeded("a KLV packet of " + data.length + " bytes does not fit a"
                    + " metadata access unit cell");
        }
        var cell = new byte[5 + data.length];
        cell[0] = (byte) stream.metadataServiceId;
        cell[1] = (byte) stream.cellSequence;
        cell[2] = (byte) 0xDF;
        cell[3] = (byte) (data.length >> 8);
        cell[4] = (byte) data.length;
        System.arraycopy(data, 0, cell, 5, data.length);
        stream.cellSequence = (stream.cellSequence + 1) & 0xFF;
        return cell;
    }

    /**
     * Writes a 33-bit PES timestamp with its prefix and marker bits (ISO/IEC 13818-1 clause
     * 2.4.3.7).
     *
     * @param pes the PES header being written
     * @param prefix the four-bit prefix: {@code 2} for a lone PTS, {@code 3} for a PTS followed by
     * a DTS, {@code 1} for a DTS
     * @param value the timestamp, reduced modulo 2^33
     */
    private static void writeTimestamp(ByteWriter pes, int prefix, long value) {
        var time = value & WRAP_MASK;
        pes.u8((prefix << 4) | (int) ((time >>> 29) & 0x0E) | 1);
        pes.u16be((int) ((time >>> 14) & 0xFFFE) | 1);
        pes.u16be((int) ((time << 1) & 0xFFFE) | 1);
    }

    /**
     * {@return the longest clock reference interval in 27 MHz ticks}
     */
    private long pcrInterval() {
        return options.pcrIntervalMicros() * 27;
    }

    /**
     * Returns the clock at a packet of a constant-rate output.
     *
     * @param index the number of packets written before it
     * @return the clock in 27 MHz ticks
     */
    private long pcrAt(long index) {
        var bits = PACKET * 8L * 27_000_000L;
        var rate = options.muxRate();
        if (index < Long.MAX_VALUE / bits) {
            return pcrBase + index * bits / rate;
        }
        return pcrBase + BigInteger.valueOf(index).multiply(BigInteger.valueOf(bits))
                .divide(BigInteger.valueOf(rate)).longValueExact();
    }

    /**
     * Fills the scratch packet's header.
     *
     * @param pid the PID
     * @param unitStart whether the payload unit start indicator is set
     * @param adaptation whether an adaptation field follows
     * @param payload whether a payload follows
     * @param counter the continuity counter
     */
    private void startPacket(int pid, boolean unitStart, boolean adaptation, boolean payload, int counter) {
        packet[0] = (byte) TsScanner.SYNC;
        packet[1] = (byte) ((unitStart ? 0x40 : 0) | (pid >> 8));
        packet[2] = (byte) pid;
        packet[3] = (byte) ((adaptation ? 0x20 : 0) | (payload ? 0x10 : 0) | (counter & 0x0F));
    }

    /**
     * Writes an adaptation field into the scratch packet.
     *
     * @param cursor the index of the adaptation field
     * @param size the size of the whole field, its length byte included
     * @param pcr the clock reference to carry, or {@code -1}
     * @param randomAccess whether to set the random access indicator
     * @param priority whether to set the elementary stream priority indicator, which the AOM "Carriage of AV1 in
     * MPEG-2 TS" section 3.4 requires on the packet that starts an AV1 key frame
     * @return the index after the field
     */
    private int writeAdaptation(int cursor, int size, long pcr, boolean randomAccess, boolean priority) {
        packet[cursor] = (byte) (size - 1);
        if (size == 1) {
            return cursor + 1;
        }
        packet[cursor + 1] = (byte) ((randomAccess ? 0x40 : 0) | (priority ? 0x20 : 0) | (pcr >= 0 ? 0x10 : 0));
        var position = cursor + 2;
        if (pcr >= 0) {
            var base = (pcr / 300) & WRAP_MASK;
            var extension = pcr % 300;
            packet[position] = (byte) (base >>> 25);
            packet[position + 1] = (byte) (base >>> 17);
            packet[position + 2] = (byte) (base >>> 9);
            packet[position + 3] = (byte) (base >>> 1);
            packet[position + 4] = (byte) (((base & 1) << 7) | 0x7E | (extension >>> 8));
            packet[position + 5] = (byte) extension;
            position += 6;
        }
        Arrays.fill(packet, position, cursor + size, (byte) 0xFF);
        return cursor + size;
    }

    /**
     * Writes an adaptation-field-only packet carrying a clock reference on the clock PID of a program.
     *
     * @param program the program whose clock PID carries the packet
     * @param pcr the clock reference in 27 MHz ticks
     */
    private void writePcrOnly(Program program, long pcr) throws IOException {
        var clock = program.pcrStream;
        startPacket(clock.pid, false, true, false, clock.counter == 0 ? 15 : clock.counter - 1);
        writeAdaptation(4, PAYLOAD, pcr, false, false);
        if (options.muxRate() == 0) {
            currentPcr = Math.max(currentPcr, pcr);
        }
        commit(pcr, program);
    }

    /**
     * Writes a null packet.
     */
    private void writeNull() throws IOException {
        startPacket(NULL_PID, false, false, true, 0);
        Arrays.fill(packet, 4, PACKET, (byte) 0xFF);
        commit(-1, null);
    }

    /**
     * Writes the program association table, the map table of every program and, when a program is named, the service
     * description table.
     */
    private void writeTables() throws IOException, MediaException.CapacityExceeded {
        var pat = new ByteWriter(8 + 4 * programs.size());
        pat.u16be(TRANSPORT_STREAM_ID);
        pat.u8(0xC1);
        pat.u8(0);
        pat.u8(0);
        for (var program : programs) {
            pat.u16be(program.number);
            pat.u16be(0xE000 | program.pmtPid);
        }
        patCounter = writeSection(PAT_PID, section(Psi.PAT_TABLE, pat.toByteArray()), patCounter);
        for (var program : programs) {
            program.pmtCounter = writeSection(program.pmtPid, section(Psi.PMT_TABLE, programMapBody(program)),
                    program.pmtCounter);
        }
        var sdt = serviceDescription();
        if (sdt != null) {
            sdtCounter = writeSection(TsDescriptors.SDT_PID, sdt, sdtCounter);
        }
    }

    /**
     * Builds the program map table of the declared tracks of a program.
     *
     * @param program the program whose tracks the table lists
     * @return the section after its {@code section_length} field, CRC excluded
     */
    private byte[] programMapBody(Program program) {
        var pmt = new ByteWriter(64);
        pmt.u16be(program.number);
        pmt.u8(0xC1);
        pmt.u8(0);
        pmt.u8(0);
        pmt.u16be(0xE000 | (program.pcrStream != null ? program.pcrStream.pid : NULL_PID));
        var info = new ByteWriter(32);
        if (program.streams.stream().anyMatch(TsMuxer::blurayType)) {
            registration(info, "HDMV");
        }
        if (program.streams.stream().anyMatch(stream -> stream.splice)) {
            registration(info, "CUEI");
        }
        for (var stream : program.streams) {
            if (stream.id3 || stream.klv) {
                // the metadata pointer descriptor (ISO/IEC 13818-1 clause 2.6.58) of a metadata stream of this program
                info.u8(0x25);
                info.u8(15);
                info.u16be(0xFFFF);
                info.fourCc(stream.metadataFormat());
                info.u8(0xFF);
                info.fourCc(stream.metadataFormat());
                info.u8(stream.metadataServiceId);
                info.u8(0x1F);
                info.u16be(program.number);
            }
        }
        pmt.u16be(0xF000 | info.size());
        pmt.bytes(info.toByteArray());
        for (var stream : program.streams) {
            var descriptors = entryDescriptors(stream);
            pmt.u8(stream.streamType);
            pmt.u16be(0xE000 | stream.pid);
            pmt.u16be(0xF000 | descriptors.length);
            pmt.bytes(descriptors);
        }
        return pmt.toByteArray();
    }

    /**
     * Returns the {@code section_length} of a long-form PSI section.
     *
     * @param bodyLength the length of the section after its {@code section_length} field, CRC excluded
     * @return the section length, the CRC included
     * @throws MediaException.CapacityExceeded if the section exceeds the 1021 bytes a PSI section length allows, which
     * the descriptors of many named tracks can reach
     */
    private static int checkSection(int bodyLength) throws MediaException.CapacityExceeded {
        var length = bodyLength + 4;
        if (length > MAX_SECTION_LENGTH) {
            throw new MediaException.CapacityExceeded("a PSI section of " + length + " bytes exceeds the "
                    + MAX_SECTION_LENGTH + " a section length allows");
        }
        return length;
    }

    /**
     * Frames a long-form PSI section: the {@code table_id}, the section syntax indicator and reserved bits, the
     * {@code section_length}, the body and the {@code CRC_32}.
     *
     * @param table the {@code table_id}
     * @param body the section after its {@code section_length} field, CRC excluded
     * @return the whole section
     * @throws MediaException.CapacityExceeded if the section exceeds the 1021 bytes a PSI section length allows, which
     * the descriptors of many named tracks can reach
     */
    private static byte[] section(int table, byte[] body) throws MediaException.CapacityExceeded {
        var length = checkSection(body.length);
        var section = new byte[3 + body.length + 4];
        section[0] = (byte) table;
        section[1] = (byte) (0xB0 | (length >> 8));
        section[2] = (byte) length;
        System.arraycopy(body, 0, section, 3, body.length);
        var crc = Crc32Mpeg.update(Crc32Mpeg.MPEG_INIT, section, 0, section.length - 4);
        section[section.length - 4] = (byte) (crc >>> 24);
        section[section.length - 3] = (byte) (crc >>> 16);
        section[section.length - 2] = (byte) (crc >>> 8);
        section[section.length - 1] = (byte) crc;
        return section;
    }

    /**
     * Writes one section, split into transport packets, the first starting with a {@code pointer_field} of zero and
     * the last filled with {@code 0xFF} stuffing.
     *
     * @param pid the PID
     * @param section the whole section
     * @param counter the continuity counter of the next packet of the PID
     * @return the continuity counter after the section
     */
    private int writeSection(int pid, byte[] section, int counter) throws IOException {
        var position = 0;
        var first = true;
        while (position < section.length) {
            startPacket(pid, first, false, true, counter);
            counter = (counter + 1) & 0x0F;
            var cursor = 4;
            if (first) {
                packet[cursor++] = 0;
            }
            var take = Math.min(PACKET - cursor, section.length - position);
            System.arraycopy(section, position, packet, cursor, take);
            Arrays.fill(packet, cursor + take, PACKET, (byte) 0xFF);
            position += take;
            first = false;
            commit(-1, null);
        }
        return counter;
    }

    /**
     * Appends the scratch packet to the output, with its M2TS header when the layout has one.
     *
     * @param pcr the clock reference the packet carries, or {@code -1}
     * @param program the program whose clock reference the packet carries, or {@code null} when it carries none
     */
    private void commit(long pcr, Program program) throws IOException {
        if (pcr >= 0) {
            lastPcr = Math.max(lastPcr, pcr);
            program.lastPcr = Math.max(program.lastPcr, pcr);
        }
        if (options.packetFormat() == TsMuxerOptions.PacketFormat.M2TS) {
            var clock = options.muxRate() > 0 ? pcrAt(packetsWritten) : Math.max(currentPcr, lastPcr);
            var arrival = Math.max(lastArrival + 1, clock);
            lastArrival = arrival;
            var stamp = arrival & 0x3FFFFFFF;
            buffer.u32be(stamp);
        }
        buffer.bytes(packet);
        packetsWritten++;
        if (segments == null && buffer.size() >= FLUSH_BYTES) {
            buffer.writeTo(output);
            buffer.reset();
        }
    }

    /**
     * Hands the current segment to its sink and starts the next one.
     *
     * @param end the presentation time at which the segment ends, in microseconds
     */
    private void closeSegment(long end) throws IOException {
        if (buffer.size() == 0) {
            return;
        }
        var start = segmentStart == Long.MIN_VALUE ? 0 : segmentStart;
        var duration = end == Long.MIN_VALUE ? 0 : Math.max(0, end - start);
        var segment = new Segment(Segment.Kind.MEDIA, sequence++, start, duration, segmentIndependent, buffer.size());
        var data = buffer.toByteArray();
        output.step(() -> {
            try (var sink = segments.open(segment)) {
                sink.write(ByteBuffer.wrap(data));
                sink.finish();
            }
        });
        buffer.reset();
        segmentStart = Long.MIN_VALUE;
    }

    /**
     * Holds a queued packet with its decoding time.
     *
     * @param packet the packet waiting for its turn in decoding order
     * @param micros its decoding time in microseconds, the interleaving key
     * @param cut whether {@link #startSegment()} starts a new segment with the packet
     */
    private record Queued(Packet packet, long micros, boolean cut) {
    }

    /**
     * Holds the state of one program.
     */
    private static final class Program {
        /**
         * The {@code program_number}.
         */
        final int number;

        /**
         * The PID of the program map table.
         */
        final int pmtPid;

        /**
         * The streams of the program, in declaration order.
         */
        final List<Stream> streams = new ArrayList<>();

        /**
         * The stream carrying the program clock reference.
         */
        Stream pcrStream;

        /**
         * The last program clock reference written on the program's clock PID, in 27 MHz ticks, or {@code -1}.
         */
        long lastPcr = -1;

        /**
         * The continuity counter of the program map table.
         */
        int pmtCounter;

        /**
         * The tags of {@link #setProgramTags(int, MediaTags)}, or {@code null} for the tags of
         * {@link #setTags(MediaTags)}.
         */
        MediaTags tags;

        /**
         * Constructs the state of a program.
         *
         * @param number the {@code program_number}
         * @param pmtPid the PID of its map table
         */
        Program(int number, int pmtPid) {
            this.number = number;
            this.pmtPid = pmtPid;
        }

        /**
         * Saves the state that writing changes, for a call that may be taken back.
         *
         * @return puts the program back to its state at the time of this call
         */
        Runnable undo() {
            var lastPcr = this.lastPcr;
            var pmtCounter = this.pmtCounter;
            return () -> {
                this.lastPcr = lastPcr;
                this.pmtCounter = pmtCounter;
            };
        }
    }

    /**
     * Holds the state of one elementary stream.
     */
    private static final class Stream {
        /**
         * The track.
         */
        final Track track;

        /**
         * The PID.
         */
        final int pid;

        /**
         * The program the stream belongs to.
         */
        final Program program;

        /**
         * The packets waiting for the interleaving.
         */
        final ArrayDeque<Queued> queue = new ArrayDeque<>();

        /**
         * The audio frames gathered for the next PES packet.
         */
        final ByteWriter gathered = new ByteWriter(MAX_AUDIO_PES + 512);

        /**
         * The presentation time of the first gathered frame.
         */
        long gatheredPts;

        /**
         * The {@code stream_type}.
         */
        int streamType;

        /**
         * The SAMPLE-AES encryptor of the stream's samples, or {@code null} for a clear stream.
         */
        SampleAesEncryptor sampleAes;

        /**
         * The PES {@code stream_id}.
         */
        int streamId;

        /**
         * The profile of the documents a TTML stream writes when it cuts a packet into segments, or {@code null} for
         * a stream that is not DVB TTML.
         */
        TtmlProfile ttmlProfile;

        /**
         * The descriptors of the program map entry.
         */
        byte[] descriptors = new byte[0];

        /**
         * The continuity counter of the next packet.
         */
        int counter;

        /**
         * Whether the stream is HEVC rather than H.264.
         */
        boolean hevc;

        /**
         * The NAL unit length size of an H.264 or HEVC track.
         */
        int lengthSize = 4;

        /**
         * The parameter sets of an H.264 or HEVC track, start-code prefixed, or the headers of an MPEG-1, MPEG-2 or
         * MPEG-4 Part 2 video track, or the sequence header OBU of an AV1 track; empty when the track has none.
         */
        byte[] parameterSets = new byte[0];

        /**
         * The ADTS header fields of an AAC track, or {@code null} for other tracks.
         */
        AdtsHeader adts;

        /**
         * The codec configuration of the last packet accepted by {@code writePacket}, initially
         * the track's.
         */
        byte[] acceptedConfig;

        /**
         * The codec configuration the packets being converted use, initially the track's.
         */
        byte[] appliedConfig;

        /**
         * The {@code channel_config_code} of an Opus track.
         */
        int opusCode;

        /**
         * The pre-skip of an Opus track, written as the first packet's start trim.
         */
        int opusPreSkip;

        /**
         * Whether the next Opus packet is the first.
         */
        boolean firstOpus = true;

        /**
         * Whether the stream is ID3 timed metadata.
         */
        boolean id3;

        /**
         * Whether the stream is synchronous SMPTE KLV metadata, carried in metadata access unit cells.
         */
        boolean klv;

        /**
         * The {@code metadata_service_id} of an ID3 or KLV metadata stream: the number of metadata streams of its
         * program declared before it.
         */
        int metadataServiceId;

        /**
         * The {@code sequence_number} of the next metadata access unit cell of a KLV stream.
         */
        int cellSequence;

        /**
         * The LOAS frame writer of an AAC stream in LATM, or {@code null} for ADTS and other codecs.
         */
        LatmWriter latm;

        /**
         * Whether the next LATM frame must carry the {@code StreamMuxConfig}, after a configuration change.
         */
        boolean latmConfigDue;

        /**
         * Whether the stream is SCTE 35 splice information, carried in sections.
         */
        boolean splice;

        /**
         * Whether the PCM stream is Blu-ray linear PCM rather than SMPTE ST 302.
         */
        boolean lpcm;

        /**
         * The third and fourth bytes of the Blu-ray linear PCM header.
         */
        int lpcmHeader;

        /**
         * The Blu-ray linear PCM stream slot of each channel of the track.
         */
        int[] lpcmOrder;

        /**
         * The largest number of sample frames per PES packet of a PCM stream, or {@code 0} for another stream.
         */
        int pcmFrames;

        /**
         * The number of channels of a PCM stream.
         */
        int pcmChannels;

        /**
         * The bytes per sample of the track's PCM codec.
         */
        int pcmWidth;

        /**
         * The word size written: 16, 20 or 24 bits.
         */
        int pcmBits;

        /**
         * Whether the track's PCM samples are little-endian.
         */
        boolean pcmLittleEndian;

        /**
         * The number of SMPTE ST 302 frames written, which places the framing bit of each block of 192.
         */
        long aes3Frame;

        /**
         * The packets of a track with presentation timestamps only waiting for their decoding
         * times, in decoding order.
         */
        final ArrayList<Packet> window = new ArrayList<>();

        /**
         * The number of packets of the track written.
         */
        long written;

        /**
         * The number of packets of the track queued for the interleaving, counting a packet cut into several once.
         */
        long queued;

        /**
         * The presentation times of the waiting packets not yet given out as decoding times.
         */
        final PriorityQueue<Long> pending = new PriorityQueue<>();

        /**
         * The reordering delay subtracted from the sorted presentation times.
         */
        long reorderDelay;

        /**
         * Whether {@link #reorderDelay} was measured.
         */
        boolean delayKnown;

        /**
         * The last decoding time given out, or {@link Packet#NO_TIMESTAMP}.
         */
        long lastDts = Packet.NO_TIMESTAMP;

        /**
         * Constructs the state of a stream.
         *
         * @param track the track the stream carries
         * @param pid the PID
         * @param program the program the stream belongs to
         */
        Stream(Track track, int pid, Program program) {
            this.track = track;
            this.pid = pid;
            this.program = program;
            this.acceptedConfig = track.codecConfig().orElse(null);
            this.appliedConfig = acceptedConfig;
        }

        /**
         * {@return the {@code metadata_format_identifier} of a metadata stream: {@code "KLVA"} or {@code "ID3 "}}
         */
        String metadataFormat() {
            return klv ? "KLVA" : "ID3 ";
        }

        /**
         * Saves the state that writing changes, for a call that may be taken back.
         *
         * @return puts the stream back to its state at the time of this call
         */
        Runnable undo() {
            var queue = List.copyOf(this.queue);
            var gathered = this.gathered.undo();
            var gatheredPts = this.gatheredPts;
            var counter = this.counter;
            var parameterSets = this.parameterSets;
            var adts = this.adts;
            var appliedConfig = this.appliedConfig;
            var firstOpus = this.firstOpus;
            var cellSequence = this.cellSequence;
            var latmConfigDue = this.latmConfigDue;
            var aes3Frame = this.aes3Frame;
            var window = List.copyOf(this.window);
            var pending = List.copyOf(this.pending);
            var reorderDelay = this.reorderDelay;
            var delayKnown = this.delayKnown;
            var lastDts = this.lastDts;
            var written = this.written;
            var queued = this.queued;
            return () -> {
                this.queue.clear();
                this.queue.addAll(queue);
                gathered.run();
                this.gatheredPts = gatheredPts;
                this.counter = counter;
                this.parameterSets = parameterSets;
                this.adts = adts;
                this.appliedConfig = appliedConfig;
                this.firstOpus = firstOpus;
                this.cellSequence = cellSequence;
                this.latmConfigDue = latmConfigDue;
                this.aes3Frame = aes3Frame;
                this.window.clear();
                this.window.addAll(window);
                this.pending.clear();
                this.pending.addAll(pending);
                this.reorderDelay = reorderDelay;
                this.delayKnown = delayKnown;
                this.lastDts = lastDts;
                this.written = written;
                this.queued = queued;
            };
        }
    }
}

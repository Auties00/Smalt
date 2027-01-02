package com.github.auties00.smalt.container.ogg;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.container.Muxer;
import com.github.auties00.smalt.container.internal.PlayedLength;
import com.github.auties00.smalt.container.internal.ConfigChanges;
import com.github.auties00.smalt.container.internal.MuxerCheckpoints;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.codec.AudioConfigs;
import com.github.auties00.smalt.internal.header.OpusHeader;
import com.github.auties00.smalt.internal.header.XiphLacing;
import com.github.auties00.smalt.internal.io.CallOutput;
import com.github.auties00.smalt.internal.tags.MuxerTags;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.VideoTrack;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Writes Opus audio into an Ogg file following RFC 7845, Vorbis audio following the Vorbis I
 * specification's Ogg encapsulation, FLAC audio following the Ogg FLAC mapping 1.0, and VP8 video
 * following the Xiph Ogg VP8 mapping ({@code OVP80}).
 *
 * <p>Every declared track must be an {@link AudioTrack} with {@link Codec#OPUS},
 * {@link Codec#VORBIS} or {@link Codec#FLAC}, or a {@link VideoTrack} with {@link Codec#VP8}. An Opus track's codec
 * configuration is the {@code OpusHead} header written on the stream's first page; a track without configuration gets
 * a synthesized {@code OpusHead} for channel mapping family 0 (at most two channels) with the track's
 * {@code skipSamples}, converted to 48 kHz, as pre-skip. The second header is an
 * {@code OpusTags} packet carrying the configured vendor string and comments; it may span several
 * pages and always finishes its page. A Vorbis track's configuration holds the three Vorbis
 * headers, Xiph-laced: the identification header is written alone on the first page, then the
 * comment header (rebuilt from the tags when {@link #setTags(MediaTags)} set some) and the setup
 * header, the last finishing its page. A FLAC track's configuration is the {@code fLaC} marker
 * followed by the metadata blocks, {@code STREAMINFO} first: the first page holds the
 * identification packet alone ({@code 0x7F "FLAC"}, mapping version 1.0, the number of header
 * packets that follow, {@code fLaC} and {@code STREAMINFO}), then each further header packet holds
 * one metadata block, the last finishing its page: the {@code VORBIS_COMMENT} block (rebuilt from
 * the tags when {@link #setTags(MediaTags)} set some, otherwise the configuration's own, otherwise
 * one of the configured vendor string and comments), then the other blocks of the configuration
 * except {@code SEEKTABLE}, whose offsets point into a native FLAC file, and {@code PADDING}.
 * Every FLAC data packet is one frame. A VP8 track has
 * no configuration: it needs its frame size and frame rate, and its stream information header
 * ({@code OVP80}, type 1, mapping version 1.0: the frame size, the sample aspect ratio, 1:1 when
 * the track declares none, and the frame rate) is written alone on the first page, then the
 * comment header ({@code OVP80}, type 2, a Vorbis comment block of the tags, or of the configured
 * vendor string and comments) finishing its page; every VP8 data packet is one frame, and the
 * stream starts with a key frame. Several tracks become grouped logical streams with
 * consecutive serial numbers: all beginning-of-stream pages come first, then the remaining
 * headers, then data pages in the order their pages fill up.
 *
 * <p>{@link #startLink()} ends the link written so far (every stream gets its end-of-stream page)
 * and starts a chained one (RFC 3533 section 4): the tracks declared next, with identifiers no
 * earlier track used, form the new link, whose headers precede its first packet and whose
 * streams continue the serial numbers. The tags set so far stay in force for the new link until
 * {@link #setTags(MediaTags)} replaces them before its first packet. With
 * {@link OggMuxerOptions#skeleton()} every link opens with an Ogg Skeleton 4.0 stream that
 * describes its other streams.
 *
 * <p>Opus granule positions count 48 kHz samples decoded from the start of the stream, pre-skip
 * included, using the duration coded in each packet's TOC byte. Vorbis granule positions count
 * samples at the stream's rate: each packet adds a quarter of the previous block size plus a
 * quarter of its own (the first adds nothing), the block size coming from the packet's mode. FLAC
 * granule positions count samples at the stream's rate, each frame adding the block size its
 * header codes. A VP8 granule position
 * holds the number of frames shown up to the end of the page's last frame in its high 32 bits,
 * the value 3 in bits 30 and 31 (as FFmpeg writes it, so that the high bits are the end time of
 * the page), and the frames between the last key frame and that frame in bits 3 to 29; a frame
 * whose {@code show_frame} bit is clear takes no time, and one whose frame type bit is clear is a
 * key frame. Header pages have granule position 0.
 * Packet timestamps are ignored.
 * A page is completed when it holds {@code maxPacketsPerPage} packets, when its packets last
 * {@code maxPageDurationMicros}, or when its 255 lacing values are used up, in which case a
 * packet continues on the next page. Packets whose size is a multiple of 255 end with a zero
 * lacing value. Pages carry the Ogg CRC-32; the first page of every stream has the
 * beginning-of-stream flag and the last page, written by {@link #finish()}, the end-of-stream
 * flag.
 *
 * <p>End trimming, for audio: when a track declares a duration, the last page's granule position is the
 * pre-skip plus that duration converted to 48 kHz samples; otherwise, when the last packet's
 * {@link Packet#duration()} is shorter than its coded duration, the difference is trimmed. The
 * trimmed granule position never drops below the granule position of the previous page nor rises
 * above the samples actually coded. A stream without data packets ends with an empty
 * end-of-stream page.
 *
 * <p>The final {@code STREAMINFO} of a FLAC stream, which its encoder reports once flushed,
 * reaches the file through {@link #updateCodecConfig(int, byte[])}: the identification packet has a
 * fixed size, so on a seekable sink its page is rewritten in place.
 *
 * <p>Instances are not thread-safe.
 */
public final class OggMuxer implements Muxer {
    static {
        MuxerCheckpoints.register(OggMuxer.class,
                (muxer, hold) -> MuxerCheckpoints.of(((OggMuxer) muxer).undoFinish(), ((OggMuxer) muxer).output, hold));
    }

    /**
     * The Opus time base, one 48 kHz sample.
     */
    private static final Rational OPUS_TIME_BASE = Rational.timeBaseOf(48_000);

    /**
     * The vendor string of rebuilt Vorbis comment headers.
     */
    private static final String VORBIS_VENDOR = "Smalt";

    /**
     * The index of a page's body in a page buffer: room for the fixed header and the largest
     * lacing table before it.
     */
    private static final int BODY_OFFSET = OggPageReader.HEADER_SIZE + 255;

    /**
     * The size of a FLAC {@code STREAMINFO} block body.
     */
    private static final int FLAC_STREAMINFO_SIZE = 34;

    /**
     * The index of the {@code STREAMINFO} block header in the Ogg FLAC identification packet,
     * after the mapping header and the {@code fLaC} marker.
     */
    private static final int FLAC_STREAMINFO_OFFSET = 13;

    /**
     * The size of the Ogg FLAC identification packet.
     */
    private static final int FLAC_HEAD_SIZE = FLAC_STREAMINFO_OFFSET + 4 + FLAC_STREAMINFO_SIZE;

    /**
     * The FLAC metadata block type of {@code PADDING}.
     */
    private static final int FLAC_PADDING = 1;

    /**
     * The FLAC metadata block type of {@code SEEKTABLE}.
     */
    private static final int FLAC_SEEKTABLE = 3;

    /**
     * The FLAC metadata block type of {@code VORBIS_COMMENT}.
     */
    private static final int FLAC_VORBIS_COMMENT = 4;

    /**
     * The destination.
     */
    private final CallOutput output;

    /**
     * The configuration.
     */
    private final OggMuxerOptions options;

    /**
     * The granule shift of a VP8 stream: the frame count fills the high 32 bits.
     */
    private static final int VP8_GRANULE_SHIFT = 32;

    /**
     * The size of a Skeleton 4.0 {@code fishead} packet.
     */
    private static final int FISHEAD_SIZE = 80;

    /**
     * The size of a {@code fisbone} packet before its message header fields.
     */
    private static final int FISBONE_SIZE = 52;

    /**
     * The streams of the current link, keyed by track identifier, in declaration order.
     */
    private final Map<Integer, StreamWriter> streams;

    /**
     * The streams of every link, keyed by track identifier.
     */
    private final Map<Integer, StreamWriter> allStreams;

    /**
     * The serial number of the next logical stream, once {@link #serialChosen}.
     */
    private int nextSerial;

    /**
     * Whether {@link #nextSerial} was chosen.
     */
    private boolean serialChosen;

    /**
     * The number of links ended.
     */
    private int links;

    /**
     * The sink position where the current link starts.
     */
    private long linkStart;

    /**
     * The serial number of the current link's Skeleton stream.
     */
    private int skeletonSerial;

    /**
     * The sequence number of the next page of the Skeleton stream.
     */
    private int skeletonSequence;

    /**
     * The sink position of the current link's {@code fishead} page, or {@code -1} when it is not rewritten.
     */
    private long fisheadOffset = -1;

    /**
     * The current link's {@code fishead} page, or {@code null}.
     */
    private byte[] fisheadPage;

    /**
     * The offset of the current link's first data page from the start of the link.
     */
    private long contentOffset;

    /**
     * The page checksum calculator shared by every stream.
     */
    private final OggCrc crc;

    /**
     * The tags set by {@link #setTags(MediaTags)}, or {@code null}.
     */
    private MediaTags tags;

    /**
     * Whether the headers were written.
     */
    private boolean started;

    /**
     * Whether {@link #finish()} ran.
     */
    private boolean finished;

    /**
     * Whether {@link #close()} ran.
     */
    private boolean closed;

    /**
     * Constructs a muxer writing to a sink with {@link OggMuxerOptions#defaults()}.
     *
     * @param output the destination, written from its position; not closed by this muxer
     */
    public OggMuxer(MediaSink output) {
        this(output, OggMuxerOptions.defaults());
    }

    /**
     * Constructs a muxer writing to a sink.
     *
     * <p>Ogg pages are written strictly in order, so any sink works, a streaming one included; only
     * the final {@code STREAMINFO} of a FLAC stream needs a seekable sink to reach the file.
     *
     * @param output the destination, written from its position; not closed by this muxer
     * @param options the configuration
     */
    public OggMuxer(MediaSink output, OggMuxerOptions options) {
        this.output = new CallOutput(output);
        this.options = Objects.requireNonNull(options, "options");
        this.streams = new LinkedHashMap<>();
        this.allStreams = new LinkedHashMap<>();
        this.crc = new OggCrc();
    }

    /**
     * Declares an Opus, Vorbis, FLAC or VP8 track of the current link.
     *
     * @param track the track; an {@link AudioTrack} with {@link Codec#OPUS}, {@link Codec#VORBIS} or
     * {@link Codec#FLAC}, or a {@link VideoTrack} with {@link Codec#VP8}
     * @throws IllegalArgumentException if the track is not one of these, its identifier is already used (by a track
     * of any link), its Vorbis headers or FLAC metadata blocks are missing, an Opus track without an
     * {@code OpusHead} has no layout, more than two channels or a skip beyond 65535 samples at 48 kHz, or a VP8 track
     * has no frame rate, a frame size outside 1 to 65535, a frame rate whose terms exceed 32 bits or a sample aspect
     * ratio whose terms exceed 24 bits
     * @throws IllegalStateException if a packet of the current link was already written or the muxer is finished
     * @throws MediaException.Malformed if the track's {@code OpusHead}, Vorbis headers or FLAC metadata blocks are
     * corrupt, including a {@code STREAMINFO} block that is not 34 bytes long
     * @throws MediaException.Unsupported if the {@code OpusHead} or Vorbis headers use a version or feature this
     * release does not read, or the {@code STREAMINFO} block declares a sample rate of zero
     * @throws MediaException.LimitExceeded if the {@code OpusHead} or Vorbis headers exceed the default limits
     */
    @Override
    public void addTrack(Track track) throws MediaException.Malformed, MediaException.Unsupported,
            MediaException.LimitExceeded {
        Objects.requireNonNull(track, "track");
        checkOpen();
        if (started) {
            throw new IllegalStateException("tracks must be declared before the first packet of their link");
        }
        var video = track.codec() == Codec.VP8;
        if (!supports(track.codec()) || (video ? !(track instanceof VideoTrack) : !(track instanceof AudioTrack))) {
            throw new IllegalArgumentException("Ogg output supports only Opus, Vorbis and FLAC audio and VP8 video, not "
                    + track.codec().displayName());
        }
        if (allStreams.containsKey(track.id())) {
            throw new IllegalArgumentException("duplicate track id " + track.id());
        }
        if (track.codec() == Codec.VP8) {
            declare(new StreamWriter((VideoTrack) track, vp8Head((VideoTrack) track)));
            return;
        }
        var audio = (AudioTrack) track;
        if (audio.codec() == Codec.FLAC) {
            var config = audio.codecConfig().orElseThrow(
                    () -> new IllegalArgumentException("a FLAC track needs its fLaC marker and STREAMINFO block"));
            if (AudioConfigs.parseFlac(config).sampleRate() <= 0) {
                throw new MediaException.Unsupported.Feature("Ogg FLAC",
                        "a FLAC stream in Ogg needs the sample rate of its STREAMINFO");
            }
            var writer = new StreamWriter(audio);
            writer.configureFlac(config);
            declare(writer);
            return;
        }
        if (audio.codec() == Codec.VORBIS) {
            var headers = unlace(audio.codecConfig().orElseThrow(
                    () -> new IllegalArgumentException("a Vorbis track needs its three headers")));
            var mapping = new VorbisMapping();
            for (var i = 0; i < 3; i++) {
                mapping.header(i, headers[i], MediaLimits.DEFAULT, new LinkedHashMap<>());
            }
            declare(new StreamWriter(audio, headers, mapping));
            return;
        }
        var head = audio.codecConfig().map(byte[]::clone).orElseGet(() -> synthesizeHead(audio));
        OpusHeader.parse(head, MediaLimits.DEFAULT);
        declare(new StreamWriter(audio, head));
    }

    /**
     * Adds the writer of a declared track to the current link.
     *
     * @param writer the writer of the track
     */
    private void declare(StreamWriter writer) {
        streams.put(writer.track.id(), writer);
        allStreams.put(writer.track.id(), writer);
    }

    /**
     * Builds the stream information header of a VP8 track.
     *
     * @param track the VP8 track
     * @return the 26-byte header
     * @throws IllegalArgumentException if the track has no frame rate, or a size, frame rate or sample aspect ratio
     * the header cannot hold
     */
    private static byte[] vp8Head(VideoTrack track) {
        var rate = track.frameRate().map(Rational::reduce).orElseThrow(
                () -> new IllegalArgumentException("a VP8 track needs its frame rate"));
        if (rate.numerator() <= 0 || rate.denominator() <= 0 || rate.numerator() > 0xFFFFFFFFL
                || rate.denominator() > 0xFFFFFFFFL) {
            throw new IllegalArgumentException("VP8 frame rate " + rate + " does not fit the Ogg VP8 header");
        }
        if (track.width() <= 0 || track.width() > 0xFFFF || track.height() <= 0 || track.height() > 0xFFFF) {
            throw new IllegalArgumentException("VP8 frame size " + track.width() + "x" + track.height()
                    + " does not fit the Ogg VP8 header");
        }
        var aspect = track.sampleAspectRatio().map(Rational::reduce).orElse(new Rational(1, 1));
        if (aspect.numerator() <= 0 || aspect.denominator() <= 0 || aspect.numerator() > 0xFFFFFF
                || aspect.denominator() > 0xFFFFFF) {
            throw new IllegalArgumentException("VP8 sample aspect ratio " + aspect
                    + " does not fit the Ogg VP8 header");
        }
        var head = new byte[26];
        System.arraycopy("OVP80".getBytes(StandardCharsets.US_ASCII), 0, head, 0, 5);
        head[5] = 1;
        head[6] = 1;
        putBigEndian(head, 8, 2, track.width());
        putBigEndian(head, 10, 2, track.height());
        putBigEndian(head, 12, 3, aspect.numerator());
        putBigEndian(head, 15, 3, aspect.denominator());
        putBigEndian(head, 18, 4, rate.numerator());
        putBigEndian(head, 22, 4, rate.denominator());
        return head;
    }

    /**
     * Writes a big-endian unsigned integer.
     *
     * @param data the destination
     * @param offset the index of the first byte
     * @param size the number of bytes
     * @param value the integer, of which the low {@code size} bytes are written
     */
    private static void putBigEndian(byte[] data, int offset, int size, long value) {
        for (var i = 0; i < size; i++) {
            data[offset + i] = (byte) (value >>> (8 * (size - 1 - i)));
        }
    }

    /**
     * Splits the three Xiph-laced Vorbis header packets of a codec configuration.
     *
     * @param config the laced packets
     * @return the three packets
     * @throws MediaException.Malformed if the lacing is malformed or does not hold three packets
     */
    private static byte[][] unlace(byte[] config) throws MediaException.Malformed {
        var packets = XiphLacing.unlace(config);
        if (packets == null || packets.length != 3) {
            throw new MediaException.Malformed("Vorbis headers must be three Xiph-laced packets");
        }
        return packets;
    }

    /**
     * Builds an {@code OpusHead} for a track that declares none.
     *
     * @param track the Opus track without an {@code OpusHead}
     * @return the header
     * @throws IllegalArgumentException if the track has more than two channels or no layout
     */
    private static byte[] synthesizeHead(AudioTrack track) {
        var channels = track.layout().orElseThrow(() -> new IllegalArgumentException("Opus track without OpusHead or layout"))
                .channels();
        if (channels > 2) {
            throw new IllegalArgumentException("an OpusHead is required for " + channels + " channels");
        }
        var rate = track.sampleRate() > 0 ? track.sampleRate() : 48_000;
        var preSkip = Rational.timeBaseOf(rate).rescale(track.skipSamples(), OPUS_TIME_BASE);
        if (preSkip > 0xFFFF) {
            throw new IllegalArgumentException("pre-skip " + preSkip + " does not fit OpusHead");
        }
        var head = new byte[19];
        System.arraycopy("OpusHead".getBytes(StandardCharsets.US_ASCII), 0, head, 0, 8);
        head[8] = 1;
        head[9] = (byte) channels;
        head[10] = (byte) preSkip;
        head[11] = (byte) (preSkip >>> 8);
        for (var i = 0; i < 4; i++) {
            head[12 + i] = (byte) (rate >>> (8 * i));
        }
        return head;
    }

    /**
     * Returns whether Ogg files written by this muxer can carry a codec.
     *
     * @param codec the codec of the track
     * @return {@code true} for Opus, Vorbis, FLAC and VP8
     */
    public static boolean supports(Codec codec) {
        return switch (Objects.requireNonNull(codec, "codec")) {
            case OPUS, VORBIS, FLAC, VP8 -> true;
            default -> false;
        };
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
     * <p>The tags become fields of the {@code OpusTags} header after the configured comments,
     * which they override for the same name: pictures as {@code METADATA_BLOCK_PICTURE} and
     * chapters as {@code CHAPTERxxx} fields. A Vorbis or VP8 stream's comment header and a
     * FLAC stream's {@code VORBIS_COMMENT} block are rebuilt the same way. The comment block of a FLAC stream
     * declared before is built here, so tags it cannot hold are rejected before any packet is written. The tags
     * apply to the current link and to the links {@link #startLink()} starts after it, until replaced before the
     * first packet of a link.
     *
     * @throws IOException if writing the sink fails
     * @throws MediaException.CapacityExceeded if the {@code VORBIS_COMMENT} block of a declared FLAC stream outgrows
     * the 16 MiB a block holds
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    @Override
    public void setTags(MediaTags tags) throws IOException, MediaException.Unsupported, MediaException.CapacityExceeded,
            InterruptedException {
        output.begin();
        try {
            tag(tags);
        } finally {
            output.end();
        }
    }

    private void tag(MediaTags tags) throws IOException, MediaException.Unsupported, MediaException.CapacityExceeded {
        Objects.requireNonNull(tags, "tags");
        if (started || finished) {
            throw new IllegalStateException("tags must be set before the first packet of a link");
        }
        var previous = this.tags;
        this.tags = tags;
        try {
            for (var stream : streams.values()) {
                if (stream.flacParameters != null) {
                    stream.flacHeaders();
                }
            }
        } catch (MediaException.CapacityExceeded exception) {
            this.tags = previous;
            throw exception;
        }
    }

    /**
     * Writes one Opus, Vorbis, FLAC or VP8 packet.
     *
     * @param packet the next packet of its track
     * @throws IllegalArgumentException if the packet's track was not declared or belongs to an ended link
     * @throws IllegalStateException if the muxer is finished or no track was declared
     * @throws IOException if writing fails
     * @throws MediaException.Malformed if the packet is not a valid Opus or Vorbis audio packet, FLAC frame or VP8
     * frame, or it is a VP8 frame that is not a key frame and opens its stream
     * @throws MediaException.Unsupported if the packet changes the codec configuration, which the
     * headers at the start of the stream fix
     * @throws MediaException.CapacityExceeded if a VP8 frame lies more frames after the last key frame than the
     * granule position counts, or the VP8 stream outgrows its frame count
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    @Override
    public void writePacket(Packet packet)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.CapacityExceeded,
                   InterruptedException {
        output.begin();
        try {
            put(packet);
        } finally {
            output.end();
        }
    }

    private void put(Packet packet)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.CapacityExceeded {
        Objects.requireNonNull(packet, "packet");
        checkOpen();
        var stream = streams.get(packet.trackId());
        if (stream == null) {
            throw new IllegalArgumentException(allStreams.containsKey(packet.trackId())
                    ? "track " + packet.trackId() + " belongs to an ended link"
                    : "packet for undeclared track " + packet.trackId());
        }
        ConfigChanges.reject(packet, stream.track.codecConfig().orElse(null), "Ogg");
        long samples;
        if (stream.vp8) {
            var data = packet.data();
            if (data.length < 3) {
                throw new MediaException.Malformed("invalid VP8 frame of " + data.length + " bytes");
            }
            if ((data[0] & 0x01) != 0) {
                if (!stream.keyframeSeen) {
                    throw new MediaException.Malformed("a VP8 stream must start with a key frame");
                }
                if (stream.granule - stream.lastKeyframe >= 1L << 27) {
                    throw new MediaException.CapacityExceeded("a VP8 frame " + (stream.granule - stream.lastKeyframe)
                            + " frames after its key frame does not fit the granule position");
                }
            }
            if (stream.granule >= 0xFFFFFFFFL) {
                throw new MediaException.CapacityExceeded("a VP8 stream holds at most " + 0xFFFFFFFFL + " frames");
            }
            samples = (data[0] >> 4) & 1;
        } else if (stream.flacParameters != null) {
            samples = AudioConfigs.flacFrameSamples(packet.data());
            if (samples <= 0) {
                throw new MediaException.Malformed("invalid FLAC frame of " + packet.size() + " bytes");
            }
        } else if (stream.vorbis != null) {
            var data = packet.data();
            if (data.length == 0 || (data[0] & 1) != 0) {
                throw new MediaException.Malformed("invalid Vorbis audio packet of " + packet.size() + " bytes");
            }
            samples = stream.vorbis.packetDuration(data);
            if (!stream.audioStarted) {
                stream.audioStarted = true;
                samples = 0;
            }
        } else {
            samples = AudioConfigs.opusPacketSamples(packet.data());
            if (samples <= 0) {
                throw new MediaException.Malformed("invalid Opus packet of " + packet.size() + " bytes");
            }
        }
        start();
        if (!stream.placed) {
            stream.place(PlayedLength.start(packet), streams.size() > 1);
        }
        stream.add(packet, samples);
    }

    /**
     * {@inheritDoc}
     *
     * <p>A FLAC configuration replaces the track's. Before the first packet its blocks replace the
     * initial ones; afterwards its {@code STREAMINFO} replaces the one of the identification packet,
     * whose page is rewritten in place on a seekable sink and left as written first on a stream.
     * Every other codec keeps its configuration.
     *
     * The track may belong to a link that {@link #startLink()} ended.
     *
     * @throws IllegalArgumentException if the track was not declared, or a FLAC configuration's
     * {@code STREAMINFO} block describes another sample rate, channel count or sample size than the track's
     * @throws IllegalStateException if the muxer is finished or closed
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if a FLAC configuration does not start with a valid 34-byte
     * {@code STREAMINFO} block
     * @throws MediaException.CapacityExceeded {@inheritDoc}
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    @Override
    public void updateCodecConfig(int trackId, byte[] config)
            throws IOException, MediaException.Malformed, MediaException.CapacityExceeded, InterruptedException {
        output.begin();
        try {
            configure(trackId, config);
        } finally {
            output.end();
        }
    }

    private void configure(int trackId, byte[] config)
            throws IOException, MediaException.Malformed, MediaException.CapacityExceeded {
        Objects.requireNonNull(config, "config");
        checkOpen();
        var stream = allStreams.get(trackId);
        if (stream == null) {
            throw new IllegalArgumentException("undeclared track " + trackId);
        }
        if (stream.flacParameters == null) {
            return;
        }
        var parsed = AudioConfigs.parseFlac(config);
        checkStreamInfo(config);
        if (!parsed.equals(stream.flacParameters)) {
            throw new IllegalArgumentException("the final FLAC configuration of track " + trackId
                    + " describes another stream than the initial one");
        }
        if (stream.sequence == 0) {
            stream.configureFlac(config);
            return;
        }
        stream.rewriteStreamInfo(config);
    }

    /**
     * Writes the end-of-stream page of every stream of the current link.
     *
     * <p>After {@link #startLink()}, a new link without tracks is not written.
     *
     * @throws IllegalStateException if the muxer is already finished or no track was declared
     * @throws IOException if writing fails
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
     * Returns what takes the muxer back to this time: the state of the muxer and of every stream of the current link,
     * which covers what {@link #finish()}, and the packets and configurations written before a holding checkpoint's
     * finish, change.
     */
    private Runnable undoFinish() {
        var tags = this.tags;
        var started = this.started;
        var finished = this.finished;
        var nextSerial = this.nextSerial;
        var serialChosen = this.serialChosen;
        var links = this.links;
        var linkStart = this.linkStart;
        var skeletonSerial = this.skeletonSerial;
        var skeletonSequence = this.skeletonSequence;
        var fisheadOffset = this.fisheadOffset;
        var fisheadPage = this.fisheadPage;
        var contentOffset = this.contentOffset;
        var fishead = fisheadPage != null ? fisheadPage.clone() : null;
        var open = new LinkedHashMap<>(streams);
        var undone = streams.values().stream().map(StreamWriter::undo).toList();
        return () -> {
            this.tags = tags;
            this.started = started;
            this.finished = finished;
            this.nextSerial = nextSerial;
            this.serialChosen = serialChosen;
            this.links = links;
            this.linkStart = linkStart;
            this.skeletonSerial = skeletonSerial;
            this.skeletonSequence = skeletonSequence;
            this.fisheadOffset = fisheadOffset;
            this.fisheadPage = fisheadPage;
            this.contentOffset = contentOffset;
            if (fishead != null) {
                System.arraycopy(fishead, 0, fisheadPage, 0, fishead.length);
            }
            streams.clear();
            streams.putAll(open);
            undone.forEach(Runnable::run);
        };
    }

    private void complete()
            throws IOException, MediaException.Malformed, MediaException.LimitExceeded,
                   MediaException.CapacityExceeded {
        checkOpen();
        if (!streams.isEmpty() || links == 0) {
            start();
            endLink();
        }
        finished = true;
    }

    /**
     * Ends the current link and starts a chained one.
     *
     * <p>The streams of the current link are completed as {@link #finish()} completes them, its headers being
     * written first when no packet was. The tracks declared next form the new link; their identifiers must differ
     * from those of every earlier track, and their serial numbers follow those of the ended link.
     *
     * @throws IllegalStateException if the current link has no track, or the muxer is finished or closed
     * @throws IOException if writing fails
     * @throws MediaException.CapacityExceeded if the tags of a FLAC stream of the link exceed the 16 MiB a metadata
     * block holds
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    public void startLink() throws IOException, MediaException.CapacityExceeded, InterruptedException {
        output.begin();
        try {
            checkOpen();
            if (streams.isEmpty()) {
                throw new IllegalStateException("the current link has no track");
            }
            start();
            endLink();
        } finally {
            output.end();
        }
    }

    /**
     * Writes the end-of-stream pages of the current link, completes its Skeleton {@code fishead} and makes the next
     * tracks declared start a new link.
     */
    private void endLink() throws IOException {
        for (var stream : streams.values()) {
            stream.end();
        }
        if (fisheadPage != null) {
            var body = OggPageReader.HEADER_SIZE + 1;
            putLittleEndian(fisheadPage, body + 64, output.position() - linkStart);
            putLittleEndian(fisheadPage, body + 72, contentOffset);
            seal(fisheadPage, 0, fisheadPage.length);
            var end = output.position();
            output.position(fisheadOffset);
            write(fisheadPage, 0, fisheadPage.length);
            output.position(end);
            fisheadPage = null;
        }
        streams.clear();
        started = false;
        links++;
    }

    /**
     * Releases the muxer; the output channel is not closed and an unfinished file stays
     * incomplete.
     */
    @Override
    public void close() {
        closed = true;
        output.close();
    }

    /**
     * Fails when the muxer can no longer accept calls.
     *
     * @throws IllegalStateException if the muxer is finished or closed
     */
    private void checkOpen() {
        if (finished || closed) {
            throw new IllegalStateException("the muxer is " + (closed ? "closed" : "finished"));
        }
    }

    /**
     * Writes the header pages of every stream once.
     *
     * @throws IllegalStateException if no track was declared
     * @throws IOException if writing the sink fails
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     */
    private void start() throws IOException, MediaException.CapacityExceeded {
        if (started) {
            return;
        }
        if (streams.isEmpty()) {
            throw new IllegalStateException("no track declared");
        }
        started = true;
        if (!serialChosen) {
            nextSerial = options.serial().orElseGet(() -> ThreadLocalRandom.current().nextInt());
            serialChosen = true;
        }
        linkStart = output.position();
        for (var stream : streams.values()) {
            stream.serial = nextSerial++;
        }
        if (options.skeleton()) {
            skeletonSerial = nextSerial++;
            skeletonSequence = 0;
            var page = skeletonPage(OggPageReader.FLAG_BOS, fishead());
            if (output.isSeekable()) {
                fisheadOffset = output.position();
                fisheadPage = page;
            }
            write(page, 0, page.length);
        }
        for (var stream : streams.values()) {
            stream.writeHead();
        }
        if (options.skeleton()) {
            var audio = 0;
            var video = 0;
            for (var stream : streams.values()) {
                var first = stream.track instanceof VideoTrack ? video++ == 0 : audio++ == 0;
                var page = skeletonPage(0, stream.fisbone(first));
                write(page, 0, page.length);
            }
        }
        for (var stream : streams.values()) {
            stream.writeTags();
        }
        if (options.skeleton()) {
            var page = skeletonPage(OggPageReader.FLAG_EOS, new byte[0]);
            write(page, 0, page.length);
            contentOffset = output.position() - linkStart;
        }
    }

    /**
     * Builds the Skeleton 4.0 {@code fishead} packet: presentation time and base time 0, no UTC time, and a
     * segment length and content offset of 0 that {@link #endLink()} fills in on a seekable sink.
     *
     * @return the packet
     */
    private static byte[] fishead() {
        var packet = new byte[FISHEAD_SIZE];
        System.arraycopy("fishead\0".getBytes(StandardCharsets.US_ASCII), 0, packet, 0, 8);
        packet[8] = 4;
        putLittleEndian(packet, 20, 1000);
        putLittleEndian(packet, 36, 1000);
        return packet;
    }

    /**
     * Builds a page of the Skeleton stream holding one packet, with granule position 0.
     *
     * @param flags the header-type flags
     * @param packet the packet, shorter than 65025 bytes
     * @return the page
     */
    private byte[] skeletonPage(int flags, byte[] packet) {
        var segments = packet.length / 255 + 1;
        var page = new byte[OggPageReader.HEADER_SIZE + segments + packet.length];
        page[0] = 'O';
        page[1] = 'g';
        page[2] = 'g';
        page[3] = 'S';
        page[5] = (byte) flags;
        for (var i = 0; i < 4; i++) {
            page[14 + i] = (byte) (skeletonSerial >>> (8 * i));
            page[18 + i] = (byte) (skeletonSequence >>> (8 * i));
        }
        skeletonSequence++;
        page[26] = (byte) segments;
        for (var i = 0; i < segments; i++) {
            page[OggPageReader.HEADER_SIZE + i] = (byte) (i < segments - 1 ? 255 : packet.length % 255);
        }
        System.arraycopy(packet, 0, page, OggPageReader.HEADER_SIZE + segments, packet.length);
        seal(page, 0, page.length);
        return page;
    }

    /**
     * Computes and stores the CRC of a page.
     *
     * @param page the buffer holding the page, with any previous checksum
     * @param start the index of the page's first byte
     * @param length the page size
     */
    private void seal(byte[] page, int start, int length) {
        var checksum = crc.page(page, start, length);
        for (var i = 0; i < 4; i++) {
            page[start + 22 + i] = (byte) (checksum >>> (8 * i));
        }
    }

    /**
     * Writes a little-endian 64-bit value.
     *
     * @param data the destination
     * @param offset the index of the first byte
     * @param value the 64-bit value to write
     */
    private static void putLittleEndian(byte[] data, int offset, long value) {
        for (var i = 0; i < 8; i++) {
            data[offset + i] = (byte) (value >>> (8 * i));
        }
    }

    /**
     * Writes a range of bytes to the output.
     *
     * @param bytes the array holding the bytes
     * @param offset the index of the first byte
     * @param length the number of bytes
     * @throws IOException if writing fails
     */
    private void write(byte[] bytes, int offset, int length) throws IOException {
        output.write(bytes, offset, length);
    }

    /**
     * Builds the Vorbis comment header: the stream's own one, or one rebuilt from the tags.
     *
     * @param original the stream's comment header
     * @return the header packet
     */
    private byte[] vorbisTags(byte[] original) throws IOException {
        if (tags == null) {
            return original;
        }
        var merged = tags.toBuilder();
        for (var entry : options.comments().entrySet()) {
            if (!tags.contains(entry.getKey())) {
                merged.add(entry.getKey(), entry.getValue());
            }
        }
        var block = MuxerTags.vorbisComment(VORBIS_VENDOR, merged.build());
        var packet = new byte[7 + block.length + 1];
        packet[0] = 3;
        System.arraycopy("vorbis".getBytes(StandardCharsets.US_ASCII), 0, packet, 1, 6);
        System.arraycopy(block, 0, packet, 7, block.length);
        packet[packet.length - 1] = 1;
        return packet;
    }

    /**
     * Builds the {@code OpusTags} header.
     *
     * @return the header packet
     */
    private byte[] tags() throws IOException {
        return prefixed("OpusTags".getBytes(StandardCharsets.US_ASCII), commentBlock(options.vendor()));
    }

    /**
     * Builds a comment header: a prefix followed by a Vorbis comment block.
     *
     * @param prefix the bytes before the block
     * @param block the comment block
     * @return the header packet
     */
    private static byte[] prefixed(byte[] prefix, byte[] block) {
        var packet = new byte[prefix.length + block.length];
        System.arraycopy(prefix, 0, packet, 0, prefix.length);
        System.arraycopy(block, 0, packet, prefix.length, block.length);
        return packet;
    }

    /**
     * Builds a Vorbis comment block, without framing bit: the tags set by
     * {@link #setTags(MediaTags)} merged with the configured comments, or the configured comments
     * alone.
     *
     * @param vendorString the vendor string
     * @return the block
     */
    private byte[] commentBlock(String vendorString) throws IOException {
        if (tags != null) {
            var merged = tags.toBuilder();
            for (var entry : options.comments().entrySet()) {
                if (!tags.contains(entry.getKey())) {
                    merged.add(entry.getKey(), entry.getValue());
                }
            }
            return MuxerTags.vorbisComment(vendorString, merged.build());
        }
        var vendor = vendorString.getBytes(StandardCharsets.UTF_8);
        var comments = new byte[options.comments().size()][];
        var size = 4 + vendor.length + 4;
        var index = 0;
        for (var entry : options.comments().entrySet()) {
            comments[index] = (entry.getKey() + "=" + entry.getValue()).getBytes(StandardCharsets.UTF_8);
            size += 4 + comments[index].length;
            index++;
        }
        var block = new byte[size];
        var offset = putLength(block, 0, vendor.length);
        System.arraycopy(vendor, 0, block, offset, vendor.length);
        offset = putLength(block, offset + vendor.length, comments.length);
        for (var comment : comments) {
            offset = putLength(block, offset, comment.length);
            System.arraycopy(comment, 0, block, offset, comment.length);
            offset += comment.length;
        }
        return block;
    }

    /**
     * Returns the body length coded in a FLAC metadata block header.
     *
     * @param data the bytes
     * @param offset the index of the block header
     * @return the 24-bit length
     */
    private static int blockLength(byte[] data, int offset) {
        return (data[offset + 1] & 0xFF) << 16 | (data[offset + 2] & 0xFF) << 8 | (data[offset + 3] & 0xFF);
    }

    /**
     * Writes a little-endian 32-bit length.
     *
     * @param data the destination
     * @param offset the index of the first byte
     * @param value the length
     * @return the index after the length
     */
    private static int putLength(byte[] data, int offset, int value) {
        for (var i = 0; i < 4; i++) {
            data[offset + i] = (byte) (value >>> (8 * i));
        }
        return offset + 4;
    }

    /**
     * Rejects a FLAC configuration whose {@code STREAMINFO} block is not 34 bytes long, the only length the
     * FLAC format defines for it.
     *
     * @param config the {@code fLaC} marker followed by the metadata blocks, {@code STREAMINFO} first
     * @throws MediaException.Malformed if the block is not 34 bytes long
     */
    private static void checkStreamInfo(byte[] config) throws MediaException.Malformed {
        if (blockLength(config, 4) != FLAC_STREAMINFO_SIZE) {
            throw new MediaException.Malformed("a FLAC STREAMINFO block has " + FLAC_STREAMINFO_SIZE + " bytes, not "
                    + blockLength(config, 4));
        }
    }

    /**
     * Assembles the pages of one logical stream.
     */
    private final class StreamWriter {
        /**
         * The track written.
         */
        private final Track track;

        /**
         * Whether the stream is VP8.
         */
        private boolean vp8;

        /**
         * Whether a VP8 key frame was added.
         */
        private boolean keyframeSeen;

        /**
         * The time of the last VP8 key frame added, in frames.
         */
        private long lastKeyframe;

        /**
         * The granule position written for the packets added so far.
         */
        private long encodedGranule;

        /**
         * Whether the first data packet was placed.
         */
        private boolean placed;

        /**
         * The time of the first data packet in the track's time base.
         */
        private long trackStart;

        /**
         * The samples the granule positions count before the first data packet.
         */
        private long granuleStart;

        /**
         * The identification header.
         */
        private byte[] head;

        /**
         * The pre-skip declared by the identification header, zero for Vorbis.
         */
        private final int preSkip;

        /**
         * The three Vorbis headers, or {@code null} for Opus.
         */
        private final byte[][] vorbisHeaders;

        /**
         * The Vorbis mapping that sizes the packets, or {@code null} for Opus.
         */
        private final VorbisMapping vorbis;

        /**
         * The unit of granule positions: 48 kHz for Opus, the sampling rate for Vorbis and FLAC.
         */
        private Rational timeBase;

        /**
         * The sample rate, channel count and sample size of a FLAC stream, or {@code null} for Opus
         * and Vorbis.
         */
        private AudioConfigs.FlacConfig flacParameters;

        /**
         * The body of the configuration's {@code VORBIS_COMMENT} block, or {@code null} when it has
         * none.
         */
        private byte[] flacComment;

        /**
         * The FLAC metadata blocks written after the {@code VORBIS_COMMENT} block, each with its
         * header and the last-block flag cleared.
         */
        private List<byte[]> flacBlocks;

        /**
         * The absolute offset of the FLAC identification page on a seekable sink, or {@code -1}.
         */
        private long headOffset = -1;

        /**
         * A copy of the FLAC identification page written at {@link #headOffset}, or {@code null}.
         */
        private byte[] headPage;

        /**
         * Whether a Vorbis audio packet was added.
         */
        private boolean audioStarted;

        /**
         * The serial number.
         */
        private int serial;

        /**
         * The sequence number of the next page.
         */
        private int sequence;

        /**
         * The lacing values of the page being filled.
         */
        private final byte[] lacing = new byte[255];

        /**
         * The two page buffers: one holds the page being filled, the other the pending page.
         * A page's body starts at {@link #BODY_OFFSET}; its header and lacing values are placed
         * right before the body when the page is completed.
         */
        private final byte[][] pages = {new byte[BODY_OFFSET + 4096], new byte[BODY_OFFSET + 4096]};

        /**
         * The index in {@link #pages} of the buffer holding the page being filled.
         */
        private int current;

        /**
         * The number of lacing values used.
         */
        private int segments;

        /**
         * The number of body bytes used.
         */
        private int bodyLength;

        /**
         * Whether the page being filled starts with the continuation of a packet.
         */
        private boolean continued;

        /**
         * The number of packets completed on the page being filled.
         */
        private int pagePackets;

        /**
         * The duration of the packets completed on the page being filled, in granule units.
         */
        private long pageSamples;

        /**
         * The granule position after the last completed packet.
         */
        private long granule;

        /**
         * The granule position of the last page flushed, or {@code 0} before the first data page.
         */
        private long previousGranule;

        /**
         * The granule position of the page before {@link #pending}, used to bound end trimming.
         */
        private long granuleBeforePending;

        /**
         * The buffer of the last completed data page, held back so the end-of-stream flag can be
         * set on it, or {@code null}.
         */
        private byte[] pending;

        /**
         * The index of {@link #pending}'s first byte.
         */
        private int pendingStart;

        /**
         * The size of {@link #pending}'s page.
         */
        private int pendingLength;

        /**
         * The index of the first byte of the page {@link #buildPage} completed last.
         */
        private int builtStart;

        /**
         * The size of the page {@link #buildPage} completed last.
         */
        private int builtLength;

        /**
         * The number of granule units the last packet was declared shorter than coded.
         */
        private long lastPacketTrim;

        /**
         * Constructs the writer of a track.
         *
         * @param track the Opus track written
         * @param head the identification header
         */
        private StreamWriter(AudioTrack track, byte[] head) {
            this.track = track;
            this.head = head;
            this.preSkip = AudioConfigs.opusPreSkip(head);
            this.vorbisHeaders = null;
            this.vorbis = null;
            this.timeBase = OPUS_TIME_BASE;
        }

        /**
         * Constructs the writer of a VP8 track.
         *
         * @param track the VP8 track written
         * @param head its stream information header
         */
        private StreamWriter(VideoTrack track, byte[] head) {
            this.track = track;
            this.vp8 = true;
            this.head = head;
            this.preSkip = 0;
            this.vorbisHeaders = null;
            this.vorbis = null;
            this.timeBase = track.frameRate().orElseThrow().reduce().invert();
        }

        /**
         * Constructs the writer of a FLAC track, configured by {@link #configureFlac(byte[])}.
         *
         * @param track the FLAC track written
         */
        private StreamWriter(AudioTrack track) {
            this.track = track;
            this.preSkip = 0;
            this.vorbisHeaders = null;
            this.vorbis = null;
        }

        /**
         * Derives the identification packet and the header blocks of a FLAC stream from its
         * configuration.
         *
         * <p>A truncated block chain ends at the last complete block.
         *
         * @param config the {@code fLaC} marker followed by the metadata blocks
         * @throws MediaException.Malformed if the configuration does not start with a 34-byte {@code STREAMINFO}
         * block
         */
        private void configureFlac(byte[] config) throws MediaException.Malformed {
            var parsed = AudioConfigs.parseFlac(config);
            checkStreamInfo(config);
            var blocks = new ArrayList<byte[]>();
            byte[] comment = null;
            var last = (config[4] & 0x80) != 0;
            var offset = 8 + FLAC_STREAMINFO_SIZE;
            while (!last && offset + 4 <= config.length) {
                var type = config[offset] & 0x7F;
                last = (config[offset] & 0x80) != 0;
                var end = offset + 4 + blockLength(config, offset);
                if (end > config.length) {
                    break;
                }
                if (type == FLAC_VORBIS_COMMENT && comment == null) {
                    comment = Arrays.copyOfRange(config, offset + 4, end);
                } else if (type != FLAC_PADDING && type != FLAC_SEEKTABLE && type != FLAC_VORBIS_COMMENT) {
                    var block = Arrays.copyOfRange(config, offset, end);
                    block[0] &= 0x7F;
                    blocks.add(block);
                }
                offset = end;
            }
            var packet = new byte[FLAC_HEAD_SIZE];
            packet[0] = 0x7F;
            System.arraycopy("FLAC".getBytes(StandardCharsets.US_ASCII), 0, packet, 1, 4);
            packet[5] = 1;
            var headers = 1 + blocks.size();
            packet[7] = (byte) (headers >>> 8);
            packet[8] = (byte) headers;
            System.arraycopy(config, 0, packet, 9, 4);
            System.arraycopy(config, 4, packet, FLAC_STREAMINFO_OFFSET, 4 + FLAC_STREAMINFO_SIZE);
            packet[FLAC_STREAMINFO_OFFSET] = 0;
            this.head = packet;
            this.flacParameters = parsed;
            this.flacComment = comment;
            this.flacBlocks = blocks;
            this.timeBase = Rational.timeBaseOf(parsed.sampleRate());
        }

        /**
         * Replaces the {@code STREAMINFO} of the FLAC identification packet and, on a seekable
         * sink, rewrites its page in place.
         *
         * @param config the final configuration, starting with {@code STREAMINFO}
         * @throws IOException if rewriting the output fails
         */
        private void rewriteStreamInfo(byte[] config) throws IOException {
            var body = FLAC_STREAMINFO_OFFSET + 4;
            System.arraycopy(config, 8, head, body, FLAC_STREAMINFO_SIZE);
            if (headPage == null) {
                return;
            }
            System.arraycopy(config, 8, headPage, OggPageReader.HEADER_SIZE + 1 + body, FLAC_STREAMINFO_SIZE);
            seal(headPage, 0, headPage.length);
            var end = output.position();
            output.position(headOffset);
            write(headPage, 0, headPage.length);
            output.position(end);
        }

        /**
         * Returns the FLAC header packets after the identification packet: the
         * {@code VORBIS_COMMENT} block, then the other kept blocks, the last one flagged.
         *
         * @return the packets
         * @throws IOException if writing the sink fails
         * @throws MediaException.CapacityExceeded if the comment block exceeds the 16 MiB a block holds
         */
        private List<byte[]> flacHeaders() throws IOException, MediaException.CapacityExceeded {
            var body = flacComment;
            if (tags != null || body == null) {
                var opusTags = tags();
                body = Arrays.copyOfRange(opusTags, 8, opusTags.length);
            }
            if (body.length >= 1 << 24) {
                throw new MediaException.CapacityExceeded("FLAC comment block of " + body.length
                        + " bytes exceeds the 16 MiB a block can hold");
            }
            var comment = new byte[4 + body.length];
            comment[0] = FLAC_VORBIS_COMMENT;
            comment[1] = (byte) (body.length >>> 16);
            comment[2] = (byte) (body.length >>> 8);
            comment[3] = (byte) body.length;
            System.arraycopy(body, 0, comment, 4, body.length);
            var packets = new ArrayList<byte[]>(1 + flacBlocks.size());
            packets.add(comment);
            for (var block : flacBlocks) {
                packets.add(block.clone());
            }
            packets.getLast()[0] |= (byte) 0x80;
            return packets;
        }

        /**
         * Constructs the writer of a Vorbis track.
         *
         * @param track the Vorbis track written
         * @param headers the three headers
         * @param mapping the mapping that parsed them
         */
        private StreamWriter(AudioTrack track, byte[][] headers, VorbisMapping mapping) {
            this.track = track;
            this.head = headers[0];
            this.preSkip = 0;
            this.vorbisHeaders = headers;
            this.vorbis = mapping;
            var rate = (head[12] & 0xFF) | (head[13] & 0xFF) << 8 | (head[14] & 0xFF) << 16 | (head[15] & 0xFF) << 24;
            this.timeBase = Rational.timeBaseOf(rate);
        }

        /**
         * Builds the Skeleton {@code fisbone} packet describing the stream.
         *
         * <p>The preroll is 2 packets for Vorbis (the value of the Skeleton specification), 4 for Opus (the 80 ms
         * RFC 7845 section 4.6 asks a decoder to pre-roll, in packets of the default 20 ms), and 0 for FLAC and VP8,
         * whose packets decode alone or from their key frame.
         *
         * @param first whether the stream is the first of its kind in the link, whose role is {@code main}
         * @return the packet
         */
        private byte[] fisbone(boolean first) throws IOException, MediaException.CapacityExceeded {
            var codec = track.codec();
            var kind = track instanceof VideoTrack ? "video" : "audio";
            var fields = new StringBuilder();
            fields.append("Content-Type: ").append(kind).append('/').append(switch (codec) {
                case OPUS -> "opus";
                case VORBIS -> "vorbis";
                case FLAC -> "flac";
                default -> "vp8";
            }).append("\r\n");
            fields.append("Role: ").append(kind).append(first ? "/main" : "/alternate").append("\r\n");
            fields.append("Name: ").append(kind).append('_').append(track.id()).append("\r\n");
            track.language().ifPresent(language -> fields.append("Language: ").append(language).append("\r\n"));
            var text = fields.toString().getBytes(StandardCharsets.UTF_8);
            var packet = new byte[FISBONE_SIZE + text.length];
            System.arraycopy("fisbone\0".getBytes(StandardCharsets.US_ASCII), 0, packet, 0, 8);
            putLength(packet, 8, FISBONE_SIZE - 8);
            putLength(packet, 12, serial);
            var headers = switch (codec) {
                case VORBIS -> 3;
                case FLAC -> 1 + flacHeaders().size();
                default -> 2;
            };
            putLength(packet, 16, headers);
            var rate = timeBase.invert().reduce();
            putLittleEndian(packet, 20, rate.numerator());
            putLittleEndian(packet, 28, rate.denominator());
            putLittleEndian(packet, 36, 0);
            putLength(packet, 44, switch (codec) {
                case VORBIS -> 2;
                case OPUS -> 4;
                default -> 0;
            });
            packet[48] = (byte) (vp8 ? VP8_GRANULE_SHIFT : 0);
            System.arraycopy(text, 0, packet, FISBONE_SIZE, text.length);
            return packet;
        }

        /**
         * Writes the beginning-of-stream page holding the identification header.
         */
        private void writeHead() throws IOException {
            appendPacket(head);
            var page = buildPage(OggPageReader.FLAG_BOS, 0);
            if (flacParameters != null && output.isSeekable()) {
                headOffset = output.position();
                headPage = Arrays.copyOfRange(page, builtStart, builtStart + builtLength);
            }
            writeBuilt(page);
        }

        /**
         * Writes the comment header, finishing its last page.
         */
        private void writeTags() throws IOException, MediaException.CapacityExceeded {
            if (flacParameters != null) {
                var packets = flacHeaders();
                for (var index = 0; index < packets.size(); index++) {
                    writeContinued(packets.get(index), index == packets.size() - 1);
                }
                return;
            }
            if (vorbisHeaders != null) {
                writeContinued(vorbisTags(vorbisHeaders[1]), false);
                writeContinued(vorbisHeaders[2], true);
                return;
            }
            if (vp8) {
                var prefix = new byte[7];
                System.arraycopy("OVP80".getBytes(StandardCharsets.US_ASCII), 0, prefix, 0, 5);
                prefix[5] = 2;
                prefix[6] = 0x20;
                writeContinued(prefixed(prefix, commentBlock(options.vendor())), true);
                return;
            }
            var tags = tags();
            var offset = 0;
            while (true) {
                offset = appendSegments(tags, offset);
                if (offset < 0) {
                    writeBuilt(buildPage(0, 0));
                    return;
                }
                writeBuilt(buildPage(0, -1));
            }
        }

        /**
         * Appends a header packet, completing every page it fills and, when asked, its last page.
         *
         * @param packet the header
         * @param finish whether to complete the page the header ends on
         */
        private void writeContinued(byte[] packet, boolean finish) throws IOException {
            var offset = 0;
            while (true) {
                offset = appendSegments(packet, offset);
                if (offset < 0) {
                    if (finish) {
                        writeBuilt(buildPage(0, 0));
                    }
                    return;
                }
                writeBuilt(buildPage(0, -1));
            }
        }

        /**
         * Places the first data packet: a stream beside others starts as late as its first packet says, one alone at
         * zero.
         *
         * @param start the time of the packet in the track's time base
         * @param kept whether the granule positions carry the start
         */
        private void place(long start, boolean kept) {
            placed = true;
            trackStart = start;
            if (kept && !vp8) {
                granuleStart = track.timeBase().rescale(start, timeBase);
                granule += granuleStart;
                encodedGranule = granule;
            }
        }

        /**
         * Adds a data packet.
         *
         * @param packet the audio packet
         * @param samples its coded duration in granule units
         */
        private void add(Packet packet, long samples) throws IOException {
            var data = packet.data();
            var offset = 0;
            while (true) {
                offset = appendSegments(data, offset);
                if (offset < 0) {
                    break;
                }
                flush(pagePackets > 0 ? encodedGranule : -1);
            }
            if (vp8) {
                if ((data[0] & 0x01) == 0) {
                    lastKeyframe = granule;
                    keyframeSeen = true;
                }
                encodedGranule = (granule + samples) << VP8_GRANULE_SHIFT | 3L << 30 | (granule - lastKeyframe) << 3;
                granule += samples;
                pagePackets++;
                pageSamples += samples;
                if (pagePackets >= options.maxPacketsPerPage() || segments == 255
                        || timeBase.toMicros(pageSamples) >= options.maxPageDurationMicros()) {
                    flush(encodedGranule);
                }
                return;
            }
            granule += samples;
            encodedGranule = granule;
            pagePackets++;
            pageSamples += samples;
            lastPacketTrim = 0;
            if (packet.duration() > 0) {
                var declared = track.timeBase().rescale(packet.duration(), timeBase);
                if (declared < samples) {
                    lastPacketTrim = samples - declared;
                }
            }
            if (pagePackets >= options.maxPacketsPerPage() || segments == 255
                    || timeBase.toMicros(pageSamples) >= options.maxPageDurationMicros()) {
                flush(encodedGranule);
            }
        }

        /**
         * Appends as many lacing values of a packet as the current page holds.
         *
         * @param data the packet
         * @param offset the index of the first byte not yet laced
         * @return {@code -1} when the packet is complete, otherwise the index where the next page must continue
         */
        private int appendSegments(byte[] data, int offset) {
            while (segments < 255) {
                var size = Math.min(255, data.length - offset);
                lacing[segments++] = (byte) size;
                ensureBody(size);
                System.arraycopy(data, offset, pages[current], BODY_OFFSET + bodyLength, size);
                bodyLength += size;
                offset += size;
                if (size < 255) {
                    return -1;
                }
            }
            return offset;
        }

        /**
         * Appends a whole packet to an empty page.
         *
         * @param data the packet, shorter than 65025 bytes
         */
        private void appendPacket(byte[] data) {
            if (appendSegments(data, 0) >= 0) {
                throw new IllegalArgumentException("header packet does not fit one page");
            }
        }

        /**
         * Grows the page body.
         *
         * @param extra the number of bytes about to be added
         */
        private void ensureBody(int extra) {
            var page = pages[current];
            if (BODY_OFFSET + bodyLength + extra > page.length) {
                pages[current] = Arrays.copyOf(page, Math.max(page.length * 2, BODY_OFFSET + bodyLength + extra));
            }
        }

        /**
         * Writes the page {@link #buildPage} completed last.
         *
         * @param page the buffer holding it
         */
        private void writeBuilt(byte[] page) throws IOException {
            write(page, builtStart, builtLength);
        }

        /**
         * Completes the data page being filled and holds it back as the pending page.
         *
         * @param pageGranule the granule position of the page, {@code -1} when no packet completes on it
         */
        private void flush(long pageGranule) throws IOException {
            var page = buildPage(0, pageGranule);
            if (pending != null) {
                write(pending, pendingStart, pendingLength);
                granuleBeforePending = previousGranule;
            }
            pending = page;
            pendingStart = builtStart;
            pendingLength = builtLength;
            current ^= 1;
            if (pageGranule != -1) {
                previousGranule = pageGranule;
            }
            pagePackets = 0;
            pageSamples = 0;
        }

        /**
         * Writes the final page with the end-of-stream flag and the trimmed granule position.
         */
        private void end() throws IOException {
            if (segments > 0 || pagePackets > 0) {
                flush(encodedGranule);
            }
            if (pending == null) {
                writeBuilt(buildPage(OggPageReader.FLAG_EOS, -1));
                return;
            }
            if (vp8) {
                pending[pendingStart + 5] |= OggPageReader.FLAG_EOS;
                seal(pending, pendingStart, pendingLength);
                write(pending, pendingStart, pendingLength);
                pending = null;
                return;
            }
            var target = granule;
            if (PlayedLength.end(track) >= 0) {
                target = preSkip + granuleStart + PlayedLength.of(track, trackStart, timeBase);
            }
            if (lastPacketTrim > 0) {
                target = Math.min(target, granule - lastPacketTrim);
            }
            var finalGranule = Math.max(granuleBeforePending, Math.min(granule, target));
            pending[pendingStart + 5] |= OggPageReader.FLAG_EOS;
            for (var i = 0; i < 8; i++) {
                pending[pendingStart + 6 + i] = (byte) (finalGranule >>> (8 * i));
            }
            seal(pending, pendingStart, pendingLength);
            write(pending, pendingStart, pendingLength);
            pending = null;
        }

        /**
         * Returns what takes the stream back to this time: the pages it seals and where they lie, its granule
         * positions, its FLAC configuration (whose identification packet a final configuration rewrites in place) and
         * the block sizes of its Vorbis mapping.
         */
        private Runnable undo() {
            var vp8 = this.vp8;
            var keyframeSeen = this.keyframeSeen;
            var lastKeyframe = this.lastKeyframe;
            var encodedGranule = this.encodedGranule;
            var granule = this.granule;
            var placed = this.placed;
            var trackStart = this.trackStart;
            var granuleStart = this.granuleStart;
            var head = this.head;
            var headContent = head != null ? head.clone() : null;
            var headPageContent = headPage != null ? headPage.clone() : null;
            var timeBase = this.timeBase;
            var flacParameters = this.flacParameters;
            var flacComment = this.flacComment;
            var flacBlocks = this.flacBlocks;
            var audioStarted = this.audioStarted;
            var lastPacketTrim = this.lastPacketTrim;
            var mapping = vorbis != null ? vorbis.undo() : null;
            var headOffset = this.headOffset;
            var headPage = this.headPage;
            var serial = this.serial;
            var sequence = this.sequence;
            var current = this.current;
            var segments = this.segments;
            var bodyLength = this.bodyLength;
            var continued = this.continued;
            var pagePackets = this.pagePackets;
            var pageSamples = this.pageSamples;
            var previousGranule = this.previousGranule;
            var granuleBeforePending = this.granuleBeforePending;
            var pending = this.pending;
            var pendingStart = this.pendingStart;
            var pendingLength = this.pendingLength;
            var builtStart = this.builtStart;
            var builtLength = this.builtLength;
            var lacing = this.lacing.clone();
            var pages = this.pages.clone();
            var contents = new byte[][]{pages[0].clone(), pages[1].clone()};
            return () -> {
                this.vp8 = vp8;
                this.keyframeSeen = keyframeSeen;
                this.lastKeyframe = lastKeyframe;
                this.encodedGranule = encodedGranule;
                this.granule = granule;
                this.placed = placed;
                this.trackStart = trackStart;
                this.granuleStart = granuleStart;
                this.head = head;
                if (headContent != null) {
                    System.arraycopy(headContent, 0, head, 0, headContent.length);
                }
                this.timeBase = timeBase;
                this.flacParameters = flacParameters;
                this.flacComment = flacComment;
                this.flacBlocks = flacBlocks;
                this.audioStarted = audioStarted;
                this.lastPacketTrim = lastPacketTrim;
                if (mapping != null) {
                    mapping.run();
                }
                this.headOffset = headOffset;
                this.headPage = headPage;
                if (headPageContent != null) {
                    System.arraycopy(headPageContent, 0, headPage, 0, headPageContent.length);
                }
                this.serial = serial;
                this.sequence = sequence;
                this.current = current;
                this.segments = segments;
                this.bodyLength = bodyLength;
                this.continued = continued;
                this.pagePackets = pagePackets;
                this.pageSamples = pageSamples;
                this.previousGranule = previousGranule;
                this.granuleBeforePending = granuleBeforePending;
                this.pending = pending;
                this.pendingStart = pendingStart;
                this.pendingLength = pendingLength;
                this.builtStart = builtStart;
                this.builtLength = builtLength;
                System.arraycopy(lacing, 0, this.lacing, 0, lacing.length);
                System.arraycopy(pages, 0, this.pages, 0, pages.length);
                for (var index = 0; index < pages.length; index++) {
                    System.arraycopy(contents[index], 0, pages[index], 0, contents[index].length);
                }
            };
        }

        /**
         * Completes the page being filled in place and resets the fill state.
         *
         * <p>The header and the lacing values are written right before the body, so the page is
         * the contiguous range {@link #builtStart} to {@link #builtStart} plus
         * {@link #builtLength} of the returned buffer; no byte of the body moves.
         *
         * @param flags the header-type flags besides continuation
         * @param pageGranule the granule position
         * @return the buffer holding the page
         */
        private byte[] buildPage(int flags, long pageGranule) {
            var page = pages[current];
            var start = BODY_OFFSET - OggPageReader.HEADER_SIZE - segments;
            page[start] = 'O';
            page[start + 1] = 'g';
            page[start + 2] = 'g';
            page[start + 3] = 'S';
            page[start + 4] = 0;
            page[start + 5] = (byte) (flags | (continued ? OggPageReader.FLAG_CONTINUED : 0));
            for (var i = 0; i < 8; i++) {
                page[start + 6 + i] = (byte) (pageGranule >>> (8 * i));
            }
            for (var i = 0; i < 4; i++) {
                page[start + 14 + i] = (byte) (serial >>> (8 * i));
                page[start + 18 + i] = (byte) (sequence >>> (8 * i));
            }
            page[start + 26] = (byte) segments;
            System.arraycopy(lacing, 0, page, start + OggPageReader.HEADER_SIZE, segments);
            builtStart = start;
            builtLength = OggPageReader.HEADER_SIZE + segments + bodyLength;
            seal(page, start, builtLength);
            continued = segments > 0 && lacing[segments - 1] == (byte) 255;
            sequence++;
            segments = 0;
            bodyLength = 0;
            return page;
        }
    }
}

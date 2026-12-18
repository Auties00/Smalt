package com.github.auties00.smalt.container.wav;

import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.Speaker;
import com.github.auties00.smalt.container.Muxer;
import com.github.auties00.smalt.container.internal.ConfigChanges;
import com.github.auties00.smalt.container.internal.MuxerCheckpoints;
import com.github.auties00.smalt.container.internal.WaveFormat;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.io.ByteWriter;
import com.github.auties00.smalt.internal.io.CallOutput;
import com.github.auties00.smalt.internal.tags.MuxerTags;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Track;

import java.io.IOException;
import java.util.Objects;

/**
 * Writes RIFF WAVE files, switching to RF64 for files of 4 GiB and more, from the packets of one
 * PCM or coded audio track.
 *
 * <p>The track must be an {@link AudioTrack} that declares its sample rate and channel layout,
 * with one of the codecs {@link #supports(Codec, WavMuxerOptions)} accepts under the muxer's
 * options. PCM is stored little-endian, as the
 * format requires:
 * <ul>
 *   <li>unsigned 8-bit, signed 16, 24, 32 and 64-bit little-endian integers and 32 and 64-bit
 *       little-endian floats ({@code WAVE_FORMAT_IEEE_FLOAT}) are written as they are;</li>
 *   <li>big-endian integers and floats are written with their bytes swapped, and signed 8-bit
 *       samples as unsigned ones (the sign bit flipped), so the file declares
 *       {@link Codec#PCM_S16LE} for a {@link Codec#PCM_S16BE} track and {@link Codec#PCM_U8} for a
 *       {@link Codec#PCM_S8} one, with the same sample values.</li>
 * </ul>
 * The {@code fmt } chunk of PCM uses {@code WAVE_FORMAT_EXTENSIBLE} when the plain format cannot
 * describe the stream: integer samples wider than 16 bits, more than two channels, or a layout
 * other than mono or stereo; its channel mask has one bit per {@link Speaker} of the layout when
 * the speakers are positioned and in mask order, and is zero otherwise. A layout that is exactly
 * the Furse-Malham B-format of {@link com.github.auties00.smalt.audio.Ambisonics#ofFurseMalham(int)}
 * gets the Ambisonic B-format sub-format GUID instead, with a zero mask; other ambisonic layouts,
 * which that sub-format cannot describe, are written as channels without positions. Float files
 * carry a {@code fact} chunk with the sample count. Each PCM packet must hold whole frames.
 *
 * <p>Coded audio is stored as {@link WavDemuxer} reads it back, packet for packet:
 * <table class="striped">
 * <caption>Coded payloads</caption>
 * <thead><tr><th scope="col">Codec</th><th scope="col">Format</th><th scope="col">Data chunk</th></tr></thead>
 * <tbody>
 * <tr><td>{@link Codec#MP3}</td><td>{@code 0x0055}, {@code MPEGLAYER3WAVEFORMAT}</td><td>the frames</td></tr>
 * <tr><td>{@link Codec#AC3}</td><td>{@code 0x2000}</td><td>the sync frames</td></tr>
 * <tr><td>{@link Codec#EAC3}</td><td>{@code WAVE_FORMAT_EXTENSIBLE} with the {@code MEDIASUBTYPE_DOLBY_DDPLUS}
 * sub-format and the layout's channel mask</td><td>the sync frames</td></tr>
 * <tr><td>{@link Codec#AAC} whose {@code AudioSpecificConfig} an ADTS header can express</td><td>{@code 0x1600}
 * ({@code WAVE_FORMAT_MPEG_ADTS_AAC})</td><td>one ADTS frame without CRC per packet</td></tr>
 * <tr><td>other {@link Codec#AAC}</td><td>{@code 0x1610}, an {@code HEAACWAVEINFO} of payload type 0 followed by
 * the {@code AudioSpecificConfig}, with the sampling rate and channel count of the core stream and a block alignment
 * of 1</td><td>the raw data blocks</td></tr>
 * <tr><td>{@link Codec#FLAC}</td><td>{@code 0xF1AC} with the {@code STREAMINFO} block as extra bytes</td>
 * <td>the frames</td></tr>
 * <tr><td>{@link Codec#OPUS}</td><td>{@code 0x704F} with the {@code OpusHead} as extra bytes</td>
 * <td>the packets in the self-delimiting framing of RFC 6716 Appendix B</td></tr>
 * <tr><td>{@link Codec#AMR_NB}, {@link Codec#AMR_WB}</td><td>{@code 0x0057}, {@code 0x0058}</td>
 * <td>the storage-format frames of RFC 4867 without the magic; with two or more channels, the multichannel magic and
 * channel description, then the frame-blocks</td></tr>
 * </tbody>
 * </table>
 * A coded file carries a {@code fact} chunk with the number of samples per channel its packets
 * code, counted from their frame headers at the sampling rate the format declares. Each packet
 * must start with a frame of its codec: an MP3 frame, a sync frame, a FLAC frame header, whole AMR
 * frame-blocks, or a valid Opus packet. The {@code fmt } fields that describe the whole stream
 * follow the Microsoft structures: the block alignment is the size of the frames (MP3) or packets
 * when they all have one size and 1 otherwise, and the average byte rate is the bit rate of
 * constant-bitrate MP3 and the average of the stream otherwise. These fields are written with the
 * header from the first packet, stating only what one packet shows (a block alignment of 1, an
 * unknown bit rate), and rewritten from every packet by {@link #finish()} on a seekable sink.
 *
 * <p>Under the IEC 61937 {@linkplain WavMuxerOptions#encapsulation() encapsulations}, coded audio is
 * stored as IEC 61937 data bursts in 16-bit stereo PCM samples instead, the stream a S/PDIF or HDMI
 * receiver decodes, which {@link WavDemuxer} also reads back packet for packet. The file declares
 * {@code WAVE_FORMAT_PCM}, or, under
 * {@link WavMuxerOptions.Encapsulation#IEC61937_EXTENSIBLE}, a {@code WAVEFORMATEXTENSIBLE_IEC61937}
 * structure with the sub-format of the codec and the sampling rate, channel count and average byte
 * rate of the coded audio:
 * <table class="striped">
 * <caption>IEC 61937 bursts</caption>
 * <thead><tr><th scope="col">Codec</th><th scope="col">Data types</th><th scope="col">Sub-format</th>
 * <th scope="col">Samples of the file</th></tr></thead>
 * <tbody>
 * <tr><td>{@link Codec#AC3}</td><td>1, one sync frame per burst (IEC 61937-3)</td>
 * <td>{@code 0x0092} ({@code KSDATAFORMAT_SUBTYPE_IEC61937_DOLBY_DIGITAL})</td><td>2 channels at the sampling
 * rate</td></tr>
 * <tr><td>{@link Codec#EAC3}</td><td>21, the access units of six audio blocks per burst (IEC 61937-3)</td>
 * <td>CEA-861 type 10</td><td>2 channels at four times the sampling rate</td></tr>
 * <tr><td>{@link Codec#MP3}</td><td>5 for MPEG-1, 10 for MPEG-2 at half rate, one frame per burst
 * (IEC 61937-4)</td><td>CEA-861 type 4</td><td>2 channels at the sampling rate, twice it for MPEG-2 at half
 * rate</td></tr>
 * <tr><td>{@link Codec#AAC} of 1024-sample frames whose {@code AudioSpecificConfig} an ADTS header can
 * express</td><td>7, one ADTS frame per burst (IEC 61937-6)</td><td>CEA-861 type 6</td><td>2 channels at the
 * ADTS sampling rate</td></tr>
 * </tbody>
 * </table>
 * Zeros fill each burst up to its repetition period, and a packet flagged
 * {@link com.github.auties00.smalt.track.PacketFlag#CORRUPT} sets the error flag of its burst. The
 * last E-AC-3 group is written, padded, by {@link #finish()}. Other coded audio cannot be carried in
 * bursts, and PCM is stored as it is.
 *
 * <p>Packets are appended to the {@code data} chunk in the order they arrive; their timestamps
 * are ignored, so a gap between packets is not filled. On a seekable sink the header is written
 * with the first packet and its sizes are patched by {@link #finish()}; under
 * {@link WavMuxerOptions.Rf64#AUTO} a {@code JUNK} chunk reserves the room of the {@code ds64}
 * chunk, which replaces it, together with an {@code RF64} form, when the file reaches 4 GiB. On a
 * streaming sink the RIFF and {@code data} sizes are {@code 0xFFFFFFFF}, the value readers take as
 * "until the end of the file", and the {@code fact} count is zero; such a file can be read but its
 * sizes are never corrected. On a seekable sink an odd-sized chunk is followed by a pad byte; a streaming
 * {@code data} chunk is not, since its size is unknown and a reader takes every byte up to the end of the file as
 * data. The sink is written from its position at construction and is never closed by the muxer.
 *
 * <p>Instances are not thread-safe.
 */
public final class WavMuxer implements Muxer {
    static {
        MuxerCheckpoints.register(WavMuxer.class, (muxer, hold) -> ((WavMuxer) muxer).checkpoint(hold));
    }

    /**
     * The largest RIFF size a 32-bit field holds.
     */
    private static final long U32_MAX = 0xFFFFFFFFL;

    /**
     * The size of the {@code ds64} chunk body, without its table.
     */
    private static final int DS64_SIZE = 28;

    /**
     * The output sink.
     */
    private final CallOutput output;

    /**
     * The configuration.
     */
    private final WavMuxerOptions options;

    /**
     * The sink position at construction, where the file starts.
     */
    private final long base;

    /**
     * The largest RIFF size written without RF64; {@link #U32_MAX} outside tests.
     */
    private final long riffLimit;

    /**
     * The declared track, or {@code null}.
     */
    private AudioTrack track;

    /**
     * The format structure of a track of {@link Codec#UNKNOWN_AUDIO}, stored as it is, or {@code null}.
     */
    private byte[] opaqueFormat;

    /**
     * The PCM codec the file declares, or {@code null} for coded audio.
     */
    private Codec storedCodec;

    /**
     * The writer of coded audio, or {@code null} for PCM and IEC 61937 bursts.
     */
    private WavCodedWriter coded;

    /**
     * The writer of IEC 61937 bursts, or {@code null} for PCM and the native coded payloads.
     */
    private Iec61937Writer bursts;

    /**
     * The size of one interleaved PCM frame in bytes.
     */
    private int blockAlign;

    /**
     * The PCM samples of the last packet converted to the stored byte order.
     */
    private byte[] converted = new byte[0];

    /**
     * The size of the header up to the first sample.
     */
    private int headerSize;

    /**
     * The file offset of the {@code fmt } chunk body.
     */
    private int formatOffset;

    /**
     * The file offset of the {@code fact} sample count, or {@code -1}.
     */
    private int factOffset = -1;

    /**
     * The file offset of the {@code JUNK} or {@code ds64} chunk, or {@code -1}.
     */
    private int reservedOffset = -1;

    /**
     * The number of bytes written to the {@code data} chunk.
     */
    private long dataSize;

    /**
     * The tags of {@link #setTags(MediaTags)}, encoded into chunks before {@code data} when the header is written.
     */
    private MediaTags tags = MediaTags.empty();

    /**
     * Whether the header was written.
     */
    private boolean started;

    /**
     * Whether {@link #finish()} or {@link #close()} ran.
     */
    private boolean finished;

    /**
     * Constructs a muxer writing to a sink with {@link WavMuxerOptions#defaults()}.
     *
     * @param output the sink, written from its position; not closed by this muxer
     * @throws IOException if the sink position cannot be read
     */
    public WavMuxer(MediaSink output) throws IOException {
        this(output, WavMuxerOptions.defaults());
    }

    /**
     * Constructs a muxer writing to a sink.
     *
     * @param output the sink, written from its position; not closed by this muxer
     * @param options the configuration
     * @throws IllegalArgumentException if the options always ask for RF64 and the sink is not
     * {@linkplain MediaSink#isSeekable() seekable}, since the RF64 header is patched after the samples
     * @throws IOException if the sink position cannot be read
     */
    public WavMuxer(MediaSink output, WavMuxerOptions options) throws IOException {
        this(output, options, U32_MAX);
    }

    /**
     * Constructs a muxer with a lowered RF64 threshold, so tests reach the RF64 path with small
     * files.
     *
     * @param output the sink
     * @param options the configuration
     * @param riffLimit the largest RIFF size written without RF64
     */
    WavMuxer(MediaSink output, WavMuxerOptions options, long riffLimit) throws IOException {
        this.output = new CallOutput(output);
        this.options = Objects.requireNonNull(options, "options");
        if (options.rf64Policy() == WavMuxerOptions.Rf64.ALWAYS && !output.isSeekable()) {
            throw new IllegalArgumentException("an RF64 header is patched after the samples are written, so it needs a"
                    + " seekable sink");
        }
        this.riffLimit = riffLimit;
        this.base = this.output.start();
    }

    /**
     * Returns whether WAV files can carry a codec.
     *
     * @param codec the codec of the track to write
     * @return {@code true} for every integer and float PCM codec, {@link Codec#MP3}, {@link Codec#AC3},
     * {@link Codec#EAC3}, {@link Codec#AAC}, {@link Codec#FLAC}, {@link Codec#OPUS},
     * {@link Codec#AMR_NB} and {@link Codec#AMR_WB}, and {@link Codec#UNKNOWN_AUDIO} and the Windows
     * Media Audio codecs when the track is configured with its format structure, as {@link WavDemuxer} reads a format
     * it passes through
     */
    public static boolean supports(Codec codec) {
        Objects.requireNonNull(codec, "codec");
        return storedPcm(codec) != null || WavCodedWriter.supports(codec) || codec == Codec.UNKNOWN_AUDIO
                || WaveFormat.isWma(codec);
    }

    /**
     * Returns whether WAV files written with some options can carry a codec.
     *
     * @param codec the codec of the track to write
     * @param options the configuration
     * @return what {@link #supports(Codec)} returns under {@link WavMuxerOptions.Encapsulation#NATIVE}; under the IEC
     * 61937 encapsulations, {@code true} for every integer and float PCM codec, {@link Codec#AC3}, {@link Codec#EAC3},
     * {@link Codec#MP3} and {@link Codec#AAC}
     */
    public static boolean supports(Codec codec, WavMuxerOptions options) {
        Objects.requireNonNull(codec, "codec");
        Objects.requireNonNull(options, "options");
        if (options.encapsulation() == WavMuxerOptions.Encapsulation.NATIVE) {
            return supports(codec);
        }
        return storedPcm(codec) != null || Iec61937Writer.supports(codec);
    }

    /**
     * Returns the PCM codec a file declares for a track's PCM codec.
     *
     * @param codec the track's codec
     * @return the little-endian (or unsigned 8-bit) codec of the same samples, or {@code null} when the codec is not
     * PCM
     */
    private static Codec storedPcm(Codec codec) {
        return switch (codec) {
            case PCM_U8, PCM_S16LE, PCM_S24LE, PCM_S32LE, PCM_S64LE, PCM_F32LE, PCM_F64LE -> codec;
            case PCM_S8 -> Codec.PCM_U8;
            case PCM_S16BE -> Codec.PCM_S16LE;
            case PCM_S24BE -> Codec.PCM_S24LE;
            case PCM_S32BE -> Codec.PCM_S32LE;
            case PCM_S64BE -> Codec.PCM_S64LE;
            case PCM_F32BE -> Codec.PCM_F32LE;
            case PCM_F64BE -> Codec.PCM_F64LE;
            default -> null;
        };
    }

    /**
     * {@inheritDoc}
     *
     * <p>A track of {@link Codec#UNKNOWN_AUDIO} or of a Windows Media Audio codec is written as it was read: its
     * configuration, a {@code WAVEFORMATEX} or {@code WAVEFORMATEXTENSIBLE} structure in little-endian order (the
     * configuration of the Windows Media Audio codecs), becomes the {@code fmt } chunk and its packets the
     * {@code data} chunk, without a {@code fact} chunk.
     *
     * @throws IllegalArgumentException if the track is not an audio track of a codec
     * {@link #supports(Codec, WavMuxerOptions)} accepts under the options, declares no sample rate or layout, has
     * more than 65535 channels, or lacks what its codec needs: an {@code AudioSpecificConfig}, the {@code STREAMINFO}
     * of FLAC, the {@code OpusHead} of Opus with more than two
     * channels, and for AMR the rate of its codec (8 or 16 kHz) and at most 15 channels; in IEC 61937 bursts, AAC needs
     * its configuration and MP3 a rate of MPEG-1 or of MPEG-2 at half rate; a track of {@link Codec#UNKNOWN_AUDIO} or
     * Windows Media Audio needs its format structure of at least 16 bytes as its configuration
     * @throws IllegalStateException if a track was already declared or the muxer is finished
     * @throws MediaException.Malformed if the codec configuration the muxer reads is corrupt
     * @throws MediaException.Unsupported if an AAC configuration is not of AAC Main, LC, SSR or LTP, alone or under
     * SBR and PS, or, in IEC 61937 bursts, not of 1024-sample frames an ADTS header can express
     */
    @Override
    public void addTrack(Track track) throws MediaException.Malformed, MediaException.Unsupported {
        Objects.requireNonNull(track, "track");
        if (finished || started) {
            throw new IllegalStateException("tracks must be declared before the first packet");
        }
        if (this.track != null) {
            throw new IllegalStateException("a WAV file carries one track");
        }
        if (!(track instanceof AudioTrack audio) || !supports(track.codec(), options)) {
            throw new IllegalArgumentException("WAV cannot carry " + track.codec().displayName());
        }
        if (audio.sampleRate() <= 0 || audio.layout().isEmpty()) {
            throw new IllegalArgumentException("a WAV track needs its sample rate and channel layout");
        }
        var channels = audio.layout().get().channels();
        if (channels > 0xFFFF) {
            throw new IllegalArgumentException(channels + " channels do not fit a WAV header");
        }
        var stored = storedPcm(audio.codec());
        if (audio.codec() == Codec.UNKNOWN_AUDIO || WaveFormat.isWma(audio.codec())) {
            var format = audio.codecConfig().orElse(null);
            if (format == null || format.length < 16) {
                throw new IllegalArgumentException("a track of an unknown codec needs its WAVEFORMATEX structure as "
                        + "its configuration");
            }
            this.opaqueFormat = format.clone();
            this.blockAlign = Math.max(1, WaveFormat.parse(format, format.length).blockAlign());
        } else if (stored != null) {
            this.blockAlign = stored.pcmBitsPerSample().orElseThrow() / 8 * channels;
        } else if (options.encapsulation() != WavMuxerOptions.Encapsulation.NATIVE) {
            this.bursts = new Iec61937Writer(audio,
                    options.encapsulation() == WavMuxerOptions.Encapsulation.IEC61937_EXTENSIBLE);
        } else {
            this.coded = new WavCodedWriter(audio);
        }
        this.storedCodec = stored;
        this.track = audio;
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
     * <p>The tags become a {@code LIST/INFO} chunk for the values it can hold and, when pictures
     * or other keys need it, an {@code id3 } chunk with every tag, and the Broadcast Wave,
     * {@code iXML}, {@code axml}, {@code chna} and {@code smpl} keys their own chunks, the XMP packet a {@code _PMX}
     * chunk, as
     * {@link com.github.auties00.smalt.metadata.TagEditor} writes them. The chapters become cue points:
     * a {@code cue } chunk and a {@code LIST adtl} chunk holding a {@code labl} title and an {@code ltxt}
     * length per chapter. Every chunk is written before {@code data}.
     *
     * @throws IllegalArgumentException if the value of a {@code chna}, {@code smpl}, {@code umid}, loudness or
     * {@code time_reference} key is malformed
     */
    @Override
    public void setTags(MediaTags tags) throws MediaException.Unsupported, MediaException.CapacityExceeded {
        Objects.requireNonNull(tags, "tags");
        if (started || finished) {
            throw new IllegalStateException("tags must be set before the first packet");
        }
        MuxerTags.riffChunks(tags, false, 0);
        this.tags = tags;
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException if the packet belongs to another track
     * @throws IllegalStateException if no track was declared or the muxer is finished
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if the packet does not hold whole frames of PCM, does not start with a frame
     * of its codec, or, in IEC 61937 bursts, does not hold whole frames
     * @throws MediaException.Unsupported if the packet changes the codec configuration, or holds a free-format MP3
     * frame for IEC 61937 bursts
     * @throws MediaException.CapacityExceeded if the {@link WavMuxerOptions.Rf64#NEVER} policy forbids the size the
     * packet would reach, or the packet does not fit an ADTS frame or an IEC 61937 burst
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
        if (finished) {
            throw new IllegalStateException("the muxer is finished");
        }
        if (track == null) {
            throw new IllegalStateException("no track was declared");
        }
        if (packet.trackId() != track.id()) {
            throw new IllegalArgumentException("packet for undeclared track " + packet.trackId());
        }
        ConfigChanges.reject(packet, track.codecConfig().orElse(null), "WAV");
        int stored;
        if (coded != null) {
            stored = coded.prepare(packet);
        } else if (bursts != null) {
            stored = bursts.prepare(packet);
        } else if (opaqueFormat != null) {
            stored = packet.size();
        } else if (packet.size() % blockAlign != 0) {
            throw new MediaException.Malformed("a packet of " + packet.size() + " bytes does not hold whole frames of "
                    + blockAlign + " bytes");
        } else {
            stored = packet.size();
        }
        if (!started) {
            writeHeader(packet, stored);
        }
        var end = dataSize + stored;
        checkSize(end);
        if (coded != null) {
            coded.write(packet, stored, output);
        } else if (bursts != null) {
            bursts.write(output);
        } else {
            writePcm(packet);
        }
        dataSize = end;
    }

    /**
     * Checks that the {@link WavMuxerOptions.Rf64#NEVER} policy allows a {@code data} chunk size.
     *
     * @param end the size the chunk would reach
     * @throws MediaException.CapacityExceeded if the file would reach 4 GiB under the policy
     */
    private void checkSize(long end) throws MediaException.CapacityExceeded {
        if (options.rf64Policy() == WavMuxerOptions.Rf64.NEVER && headerSize - 8L + end + (end & 1) > riffLimit) {
            throw new MediaException.CapacityExceeded("the WAV file would exceed 4 GiB; use an RF64 policy other"
                    + " than NEVER");
        }
    }

    /**
     * Writes the samples of a PCM packet in the stored byte order.
     *
     * @param packet the packet, of whole frames
     */
    private void writePcm(Packet packet) throws IOException {
        var data = packet.data();
        var codec = track.codec();
        if (codec == storedCodec || opaqueFormat != null) {
            output.write(data);
            return;
        }
        if (converted.length < data.length) {
            converted = new byte[Math.max(data.length, converted.length * 2)];
        }
        if (codec == Codec.PCM_S8) {
            for (var index = 0; index < data.length; index++) {
                converted[index] = (byte) (data[index] ^ 0x80);
            }
        } else {
            var width = codec.pcmBitsPerSample().orElseThrow() / 8;
            for (var sample = 0; sample < data.length; sample += width) {
                for (var index = 0; index < width; index++) {
                    converted[sample + index] = data[sample + width - 1 - index];
                }
            }
        }
        output.write(converted, 0, data.length);
    }

    /**
     * Saves the whole state of the muxer and the position of its output between two calls, for a writer that takes
     * its calls back (see {@link MuxerCheckpoints}).
     *
     * @param hold whether the output gathers what the next calls write until the muxer's finish
     * @return the checkpoint
     * @throws IOException if writing the sink fails
     * @throws InterruptedException if the thread is interrupted while the output writes what earlier calls owe
     */
    private MuxerCheckpoints.Checkpoint checkpoint(boolean hold) throws IOException, InterruptedException {
        var track = this.track;
        var opaqueFormat = this.opaqueFormat;
        var storedCodec = this.storedCodec;
        var coded = this.coded;
        var bursts = this.bursts;
        var blockAlign = this.blockAlign;
        var headerSize = this.headerSize;
        var formatOffset = this.formatOffset;
        var factOffset = this.factOffset;
        var reservedOffset = this.reservedOffset;
        var dataSize = this.dataSize;
        var tags = this.tags;
        var started = this.started;
        var finished = this.finished;
        var codedState = coded != null ? coded.checkpoint() : null;
        var burstState = bursts != null ? bursts.checkpoint() : null;
        return MuxerCheckpoints.of(() -> {
            this.track = track;
            this.opaqueFormat = opaqueFormat;
            this.storedCodec = storedCodec;
            this.coded = coded;
            this.bursts = bursts;
            this.blockAlign = blockAlign;
            this.headerSize = headerSize;
            this.formatOffset = formatOffset;
            this.factOffset = factOffset;
            this.reservedOffset = reservedOffset;
            this.dataSize = dataSize;
            this.tags = tags;
            this.started = started;
            this.finished = finished;
            if (codedState != null) {
                codedState.run();
            }
            if (burstState != null) {
                burstState.run();
            }
        }, output, hold);
    }

    /**
     * {@inheritDoc}
     *
     * <p>A muxer without packets writes a header with an empty {@code data} chunk. IEC 61937 bursts end with the
     * burst of the last E-AC-3 group, padded.
     *
     * @throws IllegalStateException if no track was declared or the muxer is finished
     * @throws IOException if writing the sink fails
     * @throws MediaException.CapacityExceeded if the {@link WavMuxerOptions.Rf64#NEVER} policy forbids the size the
     * last burst would reach
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    @Override
    public void finish()
            throws IOException, MediaException.Malformed, MediaException.LimitExceeded, MediaException.CapacityExceeded,
                   InterruptedException {
        output.<MediaException.Malformed, MediaException.LimitExceeded, MediaException.CapacityExceeded>finish(
                this::complete, undoFinish());
    }

    private Runnable undoFinish() {
        var started = this.started;
        var finished = this.finished;
        var headerSize = this.headerSize;
        var formatOffset = this.formatOffset;
        var factOffset = this.factOffset;
        var reservedOffset = this.reservedOffset;
        var blockAlign = this.blockAlign;
        var dataSize = this.dataSize;
        var bursts = this.bursts != null ? this.bursts.undoFlush() : null;
        return () -> {
            this.started = started;
            this.finished = finished;
            this.headerSize = headerSize;
            this.formatOffset = formatOffset;
            this.factOffset = factOffset;
            this.reservedOffset = reservedOffset;
            this.blockAlign = blockAlign;
            this.dataSize = dataSize;
            if (bursts != null) {
                bursts.run();
            }
        };
    }

    private void complete()
            throws IOException, MediaException.Malformed, MediaException.LimitExceeded,
                   MediaException.CapacityExceeded {
        if (finished) {
            throw new IllegalStateException("the muxer is already finished");
        }
        if (track == null) {
            throw new IllegalStateException("no track was declared");
        }
        if (!started) {
            writeHeader(null, 0);
        }
        if (bursts != null) {
            var pending = bursts.flush();
            checkSize(dataSize + pending);
            bursts.write(output);
            dataSize += pending;
        }
        finished = true;
        if (!output.isSeekable()) {
            return;
        }
        if ((dataSize & 1) != 0) {
            output.write(new byte[1]);
        }
        var end = output.position();
        var riffSize = headerSize - 8L + dataSize + (dataSize & 1);
        var frames = coded != null ? coded.samples() : opaqueFormat != null ? 0 : dataSize / blockAlign;
        if (coded != null) {
            writeAt(formatOffset, coded.format());
        } else if (bursts != null) {
            writeAt(formatOffset, bursts.format(true));
        }
        var policy = options.rf64Policy();
        var large = riffSize > riffLimit || dataSize > riffLimit;
        if (policy == WavMuxerOptions.Rf64.ALWAYS || policy == WavMuxerOptions.Rf64.AUTO && large) {
            var form = new ByteWriter(8);
            form.fourCc("RF64");
            form.u32le(U32_MAX);
            writeAt(0, form);
            var ds64 = new ByteWriter(8 + DS64_SIZE);
            ds64.fourCc("ds64");
            ds64.u32le(DS64_SIZE);
            ds64.u64le(riffSize);
            ds64.u64le(dataSize);
            ds64.u64le(frames);
            ds64.u32le(0);
            writeAt(reservedOffset, ds64);
            patch32(headerSize - 4, U32_MAX);
            if (factOffset >= 0) {
                patch32(factOffset, Math.min(frames, U32_MAX));
            }
        } else {
            patch32(4, riffSize);
            patch32(headerSize - 4, dataSize);
            if (factOffset >= 0) {
                patch32(factOffset, Math.min(frames, U32_MAX));
            }
        }
        output.position(end);
    }

    /**
     * Marks the muxer finished; an unfinished file keeps the sizes of its header as written.
     */
    @Override
    public void close() {
        finished = true;
        output.close();
    }

    /**
     * Writes the header up to the {@code data} chunk's samples, and the bytes coded audio stores before its first
     * packet.
     *
     * @param first the first packet, or {@code null} for a file without packets
     * @param stored the stored size of {@code first}
     */
    private void writeHeader(Packet first, int stored) throws IOException, MediaException.CapacityExceeded {
        started = true;
        var seekable = output.isSeekable();
        var policy = options.rf64Policy();
        var header = new ByteWriter(128);
        if (policy == WavMuxerOptions.Rf64.ALWAYS) {
            header.fourCc("RF64");
            header.u32le(U32_MAX);
            header.fourCc("WAVE");
            reservedOffset = header.size();
            header.fourCc("ds64");
            header.u32le(DS64_SIZE);
            header.zeros(DS64_SIZE);
        } else {
            header.fourCc("RIFF");
            header.u32le(seekable ? 0 : U32_MAX);
            header.fourCc("WAVE");
            if (policy == WavMuxerOptions.Rf64.AUTO && seekable) {
                reservedOffset = header.size();
                header.fourCc("JUNK");
                header.u32le(DS64_SIZE);
                header.zeros(DS64_SIZE);
            }
        }
        byte[] format;
        if (coded != null) {
            format = coded.format(first, stored);
        } else if (bursts != null) {
            format = bursts.format(false);
            blockAlign = bursts.blockAlign();
        } else if (opaqueFormat != null) {
            format = opaqueFormat;
        } else {
            format = pcmFormat();
        }
        header.fourCc("fmt ");
        header.u32le(format.length);
        formatOffset = header.size();
        header.bytes(format);
        if ((format.length & 1) != 0) {
            header.u8(0);
        }
        if (coded != null || storedCodec == Codec.PCM_F32LE || storedCodec == Codec.PCM_F64LE) {
            header.fourCc("fact");
            header.u32le(4);
            factOffset = header.size();
            header.u32le(0);
        }
        var tagRate = bursts != null ? (int) Math.min(bursts.rate(), Integer.MAX_VALUE) : track.sampleRate();
        for (var chunk : MuxerTags.riffChunks(tags, false, tagRate)) {
            header.bytes(chunk);
        }
        header.fourCc("data");
        header.u32le(seekable || policy == WavMuxerOptions.Rf64.ALWAYS ? 0 : U32_MAX);
        headerSize = header.size();
        output.position(base);
        header.writeTo(output);
        if (coded != null) {
            var prefix = coded.prefix();
            if (prefix.length > 0) {
                output.write(prefix);
                dataSize += prefix.length;
            }
        }
    }

    /**
     * Returns the {@code fmt } chunk body of PCM.
     *
     * @return the body
     */
    private byte[] pcmFormat() {
        var layout = track.layout().orElseThrow();
        var channels = layout.channels();
        var bits = storedCodec.pcmBitsPerSample().orElseThrow();
        var tag = switch (storedCodec) {
            case PCM_F32LE, PCM_F64LE -> WaveFormat.FLOAT;
            default -> WaveFormat.PCM;
        };
        var standardLayout = channels <= 2 && layout.equals(ChannelLayout.defaultFor(channels));
        var bFormat = WaveFormat.isAmbisonicBFormat(layout);
        var extensible = channels > 2 || !standardLayout || tag == WaveFormat.PCM && bits > 16;
        var subFormat = bFormat ? WaveFormat.SubFormat.AMBISONIC
                : extensible ? WaveFormat.SubFormat.STANDARD : WaveFormat.SubFormat.NONE;
        var format = new WaveFormat(tag, channels, track.sampleRate(), (long) track.sampleRate() * blockAlign, blockAlign,
                bits, bits, extensible && !bFormat ? WaveFormat.channelMask(layout) : 0, subFormat, new byte[0]);
        var out = new ByteWriter(format.size(tag != WaveFormat.PCM));
        format.write(out, tag != WaveFormat.PCM);
        return out.toByteArray();
    }

    /**
     * Rewrites a 32-bit little-endian field of the header.
     *
     * @param offset the field offset relative to the start of the file
     * @param value the field value, an unsigned 32-bit integer
     */
    private void patch32(int offset, long value) throws IOException {
        var field = new ByteWriter(4);
        field.u32le(value);
        writeAt(offset, field);
    }

    /**
     * Writes assembled bytes at an offset relative to the start of the file.
     *
     * @param offset the offset relative to the start of the file
     * @param bytes the bytes to write, from their first
     */
    private void writeAt(long offset, ByteWriter bytes) throws IOException {
        output.position(base + offset);
        bytes.writeTo(output);
    }

    /**
     * Writes bytes at an offset relative to the start of the file.
     *
     * @param offset the offset relative to the start of the file
     * @param bytes the bytes to write
     */
    private void writeAt(long offset, byte[] bytes) throws IOException {
        output.position(base + offset);
        output.write(bytes);
    }
}

package com.github.auties00.smalt.container.caf;

import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.container.Chapter;
import com.github.auties00.smalt.container.Muxer;
import com.github.auties00.smalt.container.internal.PlayedLength;
import com.github.auties00.smalt.container.internal.ConfigChanges;
import com.github.auties00.smalt.container.internal.MuxerCheckpoints;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.codec.Ac3Configs;
import com.github.auties00.smalt.internal.codec.AmrConfigs;
import com.github.auties00.smalt.internal.codec.AudioConfigs;
import com.github.auties00.smalt.internal.io.ByteWriter;
import com.github.auties00.smalt.internal.io.CallOutput;
import com.github.auties00.smalt.internal.tags.CafMarkers;
import com.github.auties00.smalt.internal.tags.MuxerTags;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Writes Apple Core Audio Format files from the packets of one audio track.
 *
 * <p>The track must be an {@link AudioTrack} that declares its sample rate and channel layout, with one of the codecs
 * {@link #supports(Codec)} accepts. The file holds a {@code desc} chunk, a {@code chan} chunk with the channel layout
 * (a layout tag when one describes it, else a channel bitmap or a description of every channel), a {@code kuki}
 * chunk with the configuration of a codec that needs one, an {@code info} chunk with the tags, the {@code data}
 * chunk, and, for packets of variable size, the {@code pakt} chunk after the data:
 * <table class="striped">
 * <caption>Formats</caption>
 * <thead><tr><th scope="col">Codec</th><th scope="col">Format</th><th scope="col">Packets</th></tr></thead>
 * <tbody>
 * <tr><td>the PCM codecs</td><td>{@code lpcm}, with the integer or float and the byte order of the codec;
 * {@link Codec#PCM_U8} is written as signed 8-bit samples (the sign bit flipped), the only 8-bit samples of
 * CAF</td><td>frames of constant size</td></tr>
 * <tr><td>{@link Codec#AAC}</td><td>{@code aac } at the rate, frame length and channels of the core coder, as
 * Core Audio writes it: no format flags, the {@code AudioSpecificConfig} in an elementary stream descriptor as the
 * magic cookie (with the largest packet as its buffer size and the peak and average bit rates of the packets), and,
 * for HE-AAC, an {@code ldsc} chunk listing the {@code aacp} (when parametric stereo adds channels), {@code aach}
 * and {@code aac } layers</td><td>variable</td></tr>
 * <tr><td>{@link Codec#ALAC}</td><td>{@code alac}, the source bit depth as the format flags, the
 * {@code ALACSpecificConfig} as the magic cookie</td><td>variable</td></tr>
 * <tr><td>{@link Codec#OPUS}</td><td>{@code opus}, the {@code OpusHead} as the magic cookie</td><td>variable</td></tr>
 * <tr><td>{@link Codec#MP3}</td><td>{@code .mp3}</td><td>variable</td></tr>
 * <tr><td>{@link Codec#AC3}, {@link Codec#EAC3}</td><td>{@code ac-3}, {@code ec-3}</td><td>variable</td></tr>
 * <tr><td>{@link Codec#FLAC}</td><td>{@code flac}, the source bit depth as the format flags (as for ALAC), the
 * configuration's metadata blocks other than {@code SEEKTABLE} and {@code PADDING} in a {@code dfLa} box as the
 * magic cookie</td><td>variable</td></tr>
 * <tr><td>{@link Codec#AMR_NB}, {@link Codec#AMR_WB}</td><td>{@code samr} (8 kHz), {@code sawb} (16 kHz), one
 * channel, no magic cookie</td><td>variable</td></tr>
 * </tbody>
 * </table>
 * Each packet becomes one CAF packet; PCM packets must hold whole frames and are stored back to back. The frames of
 * a packet of variable size are those its codec defines (the frame length of an AAC configuration, the samples of an
 * Opus packet, of an MP3, AC-3 or FLAC frame or of the AMR frames of the
 * packet; for ALAC the frame length of its
 * configuration, or the packet's duration when shorter), or, for a packet whose codec defines none, its duration
 * rescaled to the sampling rate. When every packet but the last has the frames of the first and the last no more,
 * the {@code desc} chunk declares those frames per packet; otherwise the packet table holds the frames of every
 * packet. The packet table states the track's {@link AudioTrack#skipSamples()} (for Opus, the pre-skip of its
 * {@code OpusHead}) as priming frames and, as the valid frames, what the packets code after them, cut to the track's
 * duration and, when the track counts time in frames, to the packets' durations; the frames after them are the
 * remainder; the priming frames of an AAC track are rescaled from its sample rate to the rate of the core coder.
 * Timestamps are ignored.
 *
 * <p>The tags become the {@code info} chunk, under the CAF keys {@code title}, {@code artist}, {@code album},
 * {@code track number}, {@code year}, {@code composer}, {@code lyricist}, {@code genre}, {@code comments},
 * {@code copyright}, {@code encoding application} and {@code tempo} for those standard tags and under their own keys
 * for the others; a key that repeats keeps its first value. The top-level chapters become the regions of a
 * {@code regn} chunk, each spanning a region start and a region end marker, and their titles the strings of a
 * {@code strg} chunk.
 *
 * <p>Packets of variable size need a seekable sink, since their packet table is written after the data; on a
 * streaming sink only PCM can be written, with a {@code data} chunk of size {@code -1} that
 * readers read to the end of the file. On a seekable sink {@link #finish()} writes the data size. The sink is
 * written from its position at construction and is never closed by the muxer.
 *
 * <p>Instances are not thread-safe.
 */
public final class CafMuxer implements Muxer {
    static {
        MuxerCheckpoints.register(CafMuxer.class, (muxer, hold) -> ((CafMuxer) muxer).checkpoint(hold));
    }

    /**
     * The file offset of the frames per packet of the {@code desc} chunk.
     */
    private static final int DESC_FRAMES_OFFSET = 40;

    /**
     * The output sink.
     */
    private final CallOutput output;

    /**
     * The sink position at construction, where the file starts.
     */
    private final long base;

    /**
     * The declared track, or {@code null}.
     */
    private AudioTrack track;

    /**
     * The sampling rate the file declares.
     */
    private int rate;

    /**
     * The channel layout the file declares: the track's, or for AAC whose parametric stereo adds channels to the
     * core coder, the core's.
     */
    private ChannelLayout layout;

    /**
     * The file offset of the magic cookie, or -1 when there is none.
     */
    private long cookieOffset = -1;

    /**
     * The time base of one frame at {@link #rate}.
     */
    private Rational frameTimeBase;

    /**
     * The frame length of an AAC or ALAC configuration, or 0 for the other codecs.
     */
    private long configFrames;

    /**
     * The size of a packet of constant size, or 0 for packets of variable size.
     */
    private int packetBytes;

    /**
     * The frames of a packet of constant size.
     */
    private int packetFrames;

    /**
     * The tags of {@link #setTags(MediaTags)}, or {@code null}.
     */
    private MediaTags tags;

    /**
     * The byte size of every packet of variable size written.
     */
    private int[] sizes = new int[256];

    /**
     * The frames of every packet of variable size written.
     */
    private long[] durations = new long[256];

    /**
     * The number of packets of variable size written.
     */
    private int packets;

    /**
     * The frames the packets code.
     */
    private long totalFrames;

    /**
     * The frames the durations of the packets of variable size present, or -1 when a packet has none or the track
     * counts time in other units than frames.
     */
    private long presentedFrames;

    /**
     * The time the track starts, in its time base, which the file does not store.
     */
    private long start;

    /**
     * The number of bytes of audio data written.
     */
    private long dataSize;

    /**
     * The file offset of the size field of the {@code data} chunk.
     */
    private long dataSizeOffset;

    /**
     * The converted samples of the current packet.
     */
    private byte[] converted = new byte[0];

    /**
     * Whether the header was written.
     */
    private boolean started;

    /**
     * Whether {@link #finish()} or {@link #close()} ran.
     */
    private boolean finished;

    /**
     * Constructs a muxer writing to a sink.
     *
     * @param output the sink, written from its position; not closed by this muxer
     * @throws IOException if the sink position cannot be read
     */
    public CafMuxer(MediaSink output) throws IOException {
        this.output = new CallOutput(output);
        this.base = this.output.start();
    }

    /**
     * Returns whether CAF files can carry a codec.
     *
     * @param codec the codec of the track to write
     * @return {@code true} for the integer and float PCM codecs, AAC, ALAC, Opus, MP3, AC-3, E-AC-3, FLAC, AMR-NB and
     * AMR-WB
     */
    public static boolean supports(Codec codec) {
        Objects.requireNonNull(codec, "codec");
        return switch (codec) {
            case PCM_ALAW, PCM_MULAW -> false;
            case AAC, ALAC, OPUS, MP3, AC3, EAC3, FLAC, AMR_NB, AMR_WB -> true;
            default -> codec.isPcm();
        };
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException if the track is not an audio track of a codec {@link #supports(Codec)} accepts,
     * declares no sample rate or layout, lacks the configuration of AAC, ALAC, Opus or FLAC, or is an AMR track of
     * more than one channel or (AMR-NB at 8 kHz, AMR-WB at 16 kHz) of another rate, or is not PCM, whose packets
     * have variable size and need a packet table after the data, while the sink is not
     * {@linkplain MediaSink#isSeekable() seekable}
     * @throws IllegalStateException if a track was already declared or the muxer is finished
     */
    @Override
    public void addTrack(Track track) throws MediaException.Malformed, MediaException.Unsupported {
        Objects.requireNonNull(track, "track");
        if (finished || started) {
            throw new IllegalStateException("tracks must be declared before the first packet");
        }
        if (this.track != null) {
            throw new IllegalStateException("a CAF file carries one track");
        }
        if (!(track instanceof AudioTrack audio) || !supports(track.codec())) {
            throw new IllegalArgumentException("CAF cannot carry " + track.codec().displayName());
        }
        if (audio.sampleRate() <= 0 || audio.layout().isEmpty()) {
            throw new IllegalArgumentException("a CAF track needs its sample rate and channel layout");
        }
        var codec = audio.codec();
        var channels = audio.layout().get().channels();
        switch (codec) {
            case AAC, ALAC, OPUS, FLAC -> {
                var config = audio.codecConfig().orElseThrow(() -> new IllegalArgumentException("a CAF "
                        + codec.displayName() + " track needs its codec configuration"));
                switch (codec) {
                    case AAC -> AudioConfigs.parseAac(config);
                    case ALAC -> AudioConfigs.parseAlac(config);
                    case FLAC -> AudioConfigs.flacContainerConfig(config);
                    default -> AudioConfigs.parseOpusHead(config);
                }
            }
            case AMR_NB, AMR_WB -> {
                var required = codec == Codec.AMR_NB ? 8_000 : 16_000;
                if (channels != 1 || audio.sampleRate() != required) {
                    throw new IllegalArgumentException("CAF " + codec.displayName() + " needs one channel at "
                            + required + " Hz, not " + channels + " at " + audio.sampleRate() + " Hz");
                }
            }
            default -> {
            }
        }
        if (!codec.isPcm() && !output.isSeekable()) {
            throw new IllegalArgumentException("a CAF file of " + codec.displayName()
                    + " needs a seekable sink: its packet table follows the audio data");
        }
        this.rate = codec == Codec.OPUS ? 48_000 : audio.sampleRate();
        var declared = audio.layout().get();
        if (codec == Codec.AAC) {
            var aac = AudioConfigs.parseAac(audio.codecConfig().orElseThrow());
            this.rate = aac.sampleRate();
            this.configFrames = aac.frameLength();
            var core = aac.layout();
            if (core != null && core.channels() != channels) {
                declared = core;
            }
        } else if (codec == Codec.ALAC) {
            this.configFrames = AudioConfigs.parseAlac(audio.codecConfig().orElseThrow()).frameLength();
        }
        this.layout = declared;
        this.frameTimeBase = Rational.timeBaseOf(rate);
        if (codec.isPcm()) {
            this.packetBytes = codec.pcmBitsPerSample().orElseThrow() / 8 * channels;
            this.packetFrames = 1;
        }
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
     * <p>The tags become the {@code info} chunk and the chapters the {@code regn} and {@code strg} chunks, as the
     * class description states; pictures and the XMP packet are not stored.
     *
     * @throws IllegalStateException if a packet was already written or the muxer is finished
     */
    @Override
    public void setTags(MediaTags tags) throws MediaException.Unsupported, MediaException.CapacityExceeded {
        Objects.requireNonNull(tags, "tags");
        if (started || finished) {
            throw new IllegalStateException("tags must be set before the first packet");
        }
        this.tags = tags;
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException if the packet belongs to another track
     * @throws IllegalStateException if no track was declared or the muxer is finished
     * @throws IOException {@inheritDoc}
     * @throws MediaException.Malformed if the packet does not hold whole PCM frames
     * @throws MediaException.Unsupported if the packet changes the codec configuration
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
        ConfigChanges.reject(packet, track.codecConfig().orElse(null), "CAF");
        var data = packet.data();
        long frames;
        if (packetBytes > 0) {
            if (data.length % packetBytes != 0) {
                throw new MediaException.Malformed("a packet of " + data.length + " bytes does not hold whole frames"
                        + " of " + packetBytes + " bytes");
            }
            frames = (long) data.length / packetBytes * packetFrames;
        } else {
            frames = frames(packet);
            if (packets == 0) {
                start = PlayedLength.start(packet);
            }
            if (presentedFrames >= 0) {
                presentedFrames = packet.duration() > 0 && track.timeBase().equals(frameTimeBase)
                        ? presentedFrames + packet.duration() : -1;
            }
            if (packets == sizes.length) {
                sizes = Arrays.copyOf(sizes, 2 * packets);
                durations = Arrays.copyOf(durations, 2 * packets);
            }
            sizes[packets] = data.length;
            durations[packets] = frames;
            packets++;
        }
        if (!started) {
            writeHeader();
        }
        if (track.codec() == Codec.PCM_U8) {
            if (converted.length < data.length) {
                converted = new byte[Math.max(data.length, 2 * converted.length)];
            }
            for (var index = 0; index < data.length; index++) {
                converted[index] = (byte) (data[index] ^ 0x80);
            }
            output.write(converted, 0, data.length);
        } else {
            output.write(data);
        }
        dataSize += data.length;
        totalFrames += frames;
    }

    /**
     * Returns the frames a packet of variable size codes, at the sampling rate of the file: the frames its codec
     * defines (the frame length of the AAC core coder; for ALAC, at most its duration), else its duration.
     *
     * @param packet the packet of variable size
     * @return the frames, at least 0
     */
    private long frames(Packet packet) {
        var duration = packet.duration() > 0 ? track.timeBase().rescale(packet.duration(), frameTimeBase) : -1;
        var data = packet.data();
        var coded = switch (track.codec()) {
            case AAC -> configFrames;
            // the last ALAC packet may code fewer frames than the configuration's frame length
            case ALAC -> duration > 0 ? Math.min(duration, configFrames) : configFrames;
            case OPUS -> Math.max(0, AudioConfigs.opusPacketSamples(data));
            case MP3 -> {
                var header = AudioConfigs.parseMpegHeader(data, 0, data.length);
                yield header == null ? 0 : header.samplesPerFrame();
            }
            case FLAC -> Math.max(0, AudioConfigs.flacFrameSamples(data));
            case AMR_NB, AMR_WB -> {
                var wideband = track.codec() == Codec.AMR_WB;
                var count = 0L;
                for (var position = 0; position < data.length; count++) {
                    position += 1 + AmrConfigs.payloadSize(wideband, (data[position] >> 3) & 0x0F);
                }
                yield count * (wideband ? 320 : 160);
            }
            default -> {
                var frame = data.length >= 6 ? Ac3Configs.parse(data, 0, data.length) : null;
                yield frame == null ? 0 : 256L * frame.blocks();
            }
        };
        return coded > 0 ? coded : Math.max(0, duration);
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
        var rate = this.rate;
        var layout = this.layout;
        var cookieOffset = this.cookieOffset;
        var frameTimeBase = this.frameTimeBase;
        var configFrames = this.configFrames;
        var packetBytes = this.packetBytes;
        var packetFrames = this.packetFrames;
        var tags = this.tags;
        var sizes = this.sizes;
        var durations = this.durations;
        var packets = this.packets;
        var totalFrames = this.totalFrames;
        var presentedFrames = this.presentedFrames;
        var start = this.start;
        var dataSize = this.dataSize;
        var dataSizeOffset = this.dataSizeOffset;
        var started = this.started;
        var finished = this.finished;
        return MuxerCheckpoints.of(() -> {
            this.track = track;
            this.rate = rate;
            this.layout = layout;
            this.cookieOffset = cookieOffset;
            this.frameTimeBase = frameTimeBase;
            this.configFrames = configFrames;
            this.packetBytes = packetBytes;
            this.packetFrames = packetFrames;
            this.tags = tags;
            this.sizes = sizes;
            this.durations = durations;
            // later packets only append past the saved count, which was zero before
            if (sizes != null) {
                Arrays.fill(sizes, packets, sizes.length, 0);
                Arrays.fill(durations, packets, durations.length, 0);
            }
            this.packets = packets;
            this.totalFrames = totalFrames;
            this.presentedFrames = presentedFrames;
            this.start = start;
            this.dataSize = dataSize;
            this.dataSizeOffset = dataSizeOffset;
            this.started = started;
            this.finished = finished;
        }, output, hold);
    }

    /**
     * {@inheritDoc}
     *
     * <p>A muxer without packets writes a header with an empty {@code data} chunk.
     *
     * @throws IllegalStateException if no track was declared or the muxer is finished
     * @throws IOException {@inheritDoc}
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
        var cookieOffset = this.cookieOffset;
        var dataSizeOffset = this.dataSizeOffset;
        return () -> {
            this.started = started;
            this.finished = finished;
            this.cookieOffset = cookieOffset;
            this.dataSizeOffset = dataSizeOffset;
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
            writeHeader();
        }
        finished = true;
        if (!output.isSeekable()) {
            return;
        }
        var priming = priming();
        var valid = Math.max(0, totalFrames - priming);
        if (packetBytes == 0 && packets > 0 && presentedFrames >= 0) {
            valid = Math.min(valid, Math.max(0, presentedFrames - priming));
        }
        if (PlayedLength.end(track) >= 0) {
            var declared = PlayedLength.of(track, start, Rational.timeBaseOf(rate));
            valid = Math.min(valid, declared);
        }
        var constant = packetBytes > 0 ? packetFrames : constantFrames();
        if (packetBytes == 0 || priming > 0 || valid < totalFrames - priming) {
            writePacketTable(constant, priming, valid);
        }
        var end = output.position();
        var field = new ByteWriter(8);
        field.u64be(4 + dataSize);
        output.position(base + dataSizeOffset);
        field.writeTo(output);
        if (packetBytes == 0 && constant > 0) {
            var frames = new ByteWriter(4);
            frames.u32be(constant);
            output.position(base + DESC_FRAMES_OFFSET);
            frames.writeTo(output);
        }
        if (track.codec() == Codec.AAC && cookieOffset >= 0 && packets > 0 && totalFrames > 0) {
            writeBitrates();
        }
        output.position(end);
    }

    /**
     * Writes the buffer size and the peak and average bit rates of the packets into the AAC magic cookie: the largest
     * packet, the most bits of the packets within any second (at least the average), and the bits of all packets
     * over their frames.
     */
    private void writeBitrates() throws IOException {
        var largest = 0;
        var peak = 0L;
        var windowBytes = 0L;
        var windowFrames = 0L;
        var first = 0;
        for (var index = 0; index < packets; index++) {
            largest = Math.max(largest, sizes[index]);
            windowBytes += sizes[index];
            windowFrames += durations[index];
            while (windowFrames > rate && first < index) {
                windowBytes -= sizes[first];
                windowFrames -= durations[first];
                first++;
            }
            peak = Math.max(peak, windowBytes);
        }
        var average = dataSize * 8 * rate / totalFrames;
        var fields = new ByteWriter(11);
        fields.u24be(Math.min(largest, 0xFFFFFF));
        fields.u32be(Math.min(Math.max(8 * peak, average), 0xFFFFFFFFL));
        fields.u32be(Math.min(average, 0xFFFFFFFFL));
        output.position(base + cookieOffset + CafCookies.AAC_BUFFER_SIZE_OFFSET);
        fields.writeTo(output);
    }

    /**
     * Returns the priming frames of the track: its skip, rescaled from its sample rate to the rate of the file, or
     * the pre-skip of an Opus header.
     *
     * @return the frames, at the sampling rate of the file
     */
    private long priming() {
        if (track.codec() == Codec.OPUS) {
            return Math.max(0, AudioConfigs.opusPreSkip(track.codecConfig().orElse(null)));
        }
        var skip = track.skipSamples();
        return track.sampleRate() == rate ? skip : skip * rate / track.sampleRate();
    }

    /**
     * Writes the {@code pakt} chunk after the audio data.
     *
     * @param constant the frames of every packet, or 0 when the table holds them
     * @param priming the priming frames
     * @param valid the valid frames
     */
    private void writePacketTable(long constant, long priming, long valid) throws IOException {
        var coded = constant > 0 && packetBytes == 0 ? (long) packets * constant : totalFrames;
        var remainder = Math.max(0, coded - priming - valid);
        var table = new ByteWriter(24 + 10 * packets);
        if (packetBytes == 0) {
            for (var index = 0; index < packets; index++) {
                variableInteger(table, sizes[index]);
                if (constant == 0) {
                    variableInteger(table, durations[index]);
                }
            }
        }
        var chunk = new ByteWriter(12 + 24);
        chunk.fourCc("pakt");
        chunk.u64be(24 + table.size());
        // the table of packets of constant size describes none, as Core Audio writes it
        chunk.u64be(packetBytes == 0 ? packets : 0);
        chunk.u64be(valid);
        chunk.u32be(Math.min(priming, Integer.MAX_VALUE));
        chunk.u32be(Math.min(remainder, Integer.MAX_VALUE));
        chunk.writeTo(output);
        table.writeTo(output);
    }

    /**
     * Returns the frames every packet but the last has when the last has no more.
     *
     * @return the frames of the first packet, or 0 when the packets differ
     */
    private long constantFrames() {
        if (packets == 0) {
            return 0;
        }
        var first = durations[0];
        for (var index = 1; index < packets; index++) {
            if (durations[index] != first && (index != packets - 1 || durations[index] > first)) {
                return 0;
            }
        }
        return first > 0xFFFFFFFFL ? 0 : first;
    }

    /**
     * Writes a packet table integer: seven bits per byte, most significant first, the high bit set on every byte but
     * the last.
     *
     * @param writer the table being built
     * @param value the value, non-negative
     */
    private static void variableInteger(ByteWriter writer, long value) {
        for (var shift = (63 - Long.numberOfLeadingZeros(Math.max(1, value))) / 7 * 7; shift > 0; shift -= 7) {
            writer.u8((int) (0x80 | value >>> shift & 0x7F));
        }
        writer.u8((int) (value & 0x7F));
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
     * Writes the header up to the first byte of audio data.
     */
    private void writeHeader() throws IOException, MediaException.Malformed {
        started = true;
        var codec = track.codec();
        var channels = layout.channels();
        var header = new ByteWriter(256);
        header.fourCc("caff");
        header.u16be(1);
        header.u16be(0);
        header.fourCc("desc");
        header.u64be(32);
        header.u64be(Double.doubleToLongBits(rate));
        header.fourCc(formatId(codec));
        header.u32be(formatFlags(codec));
        header.u32be(packetBytes);
        header.u32be(packetFrames);
        header.u32be(channels);
        header.u32be(bitsPerChannel(codec));
        var chan = CafChannelLayouts.write(layout);
        header.fourCc("chan");
        header.u64be(chan.length);
        header.bytes(chan);
        var cookie = cookie(codec);
        if (cookie != null) {
            header.fourCc("kuki");
            header.u64be(cookie.length);
            cookieOffset = header.size();
            header.bytes(cookie);
        }
        var formats = formatList();
        if (formats != null) {
            header.fourCc("ldsc");
            header.u64be(formats.length);
            header.bytes(formats);
        }
        var info = info();
        if (info != null) {
            header.fourCc("info");
            header.u64be(info.length);
            header.bytes(info);
        }
        var chapters = tags == null ? List.<Chapter>of() : tags.chapters();
        if (!chapters.isEmpty()) {
            var regions = CafMarkers.regionsBody(chapters, rate);
            header.fourCc("regn");
            header.u64be(regions.length);
            header.bytes(regions);
            var strings = CafMarkers.stringsBody(chapters);
            if (strings != null) {
                header.fourCc("strg");
                header.u64be(strings.length);
                header.bytes(strings);
            }
        }
        header.fourCc("data");
        dataSizeOffset = header.size();
        header.u64be(output.isSeekable() ? 4 : -1);
        header.u32be(0);
        output.position(base);
        header.writeTo(output);
    }

    /**
     * Returns the format identifier of a codec.
     *
     * @param codec the codec of the track
     * @return the four-character code
     */
    private static String formatId(Codec codec) {
        if (codec.isPcm()) {
            return "lpcm";
        }
        return switch (codec) {
            case AAC -> "aac ";
            case ALAC -> "alac";
            case OPUS -> "opus";
            case MP3 -> ".mp3";
            case AC3 -> "ac-3";
            case FLAC -> "flac";
            case AMR_NB -> "samr";
            case AMR_WB -> "sawb";
            default -> "ec-3";
        };
    }

    /**
     * Returns the format flags of a codec.
     *
     * @param codec the codec of the track
     * @return the flags
     */
    private long formatFlags(Codec codec) throws MediaException.Malformed {
        return switch (codec) {
            case PCM_S16LE, PCM_S24LE, PCM_S32LE, PCM_S64LE -> 2;
            case PCM_F32BE, PCM_F64BE -> 1;
            case PCM_F32LE, PCM_F64LE -> 3;
            case ALAC, FLAC -> switch (codec == Codec.ALAC
                    ? AudioConfigs.parseAlac(track.codecConfig().orElseThrow()).bitDepth()
                    : AudioConfigs.parseFlac(track.codecConfig().orElseThrow()).bitDepth()) {
                case 16 -> 1;
                case 20 -> 2;
                case 24 -> 3;
                case 32 -> 4;
                default -> 0;
            };
            default -> 0;
        };
    }

    /**
     * Returns the bits per channel the {@code desc} chunk declares for a codec.
     *
     * @param codec the codec of the track
     * @return the bits, 0 for the compressed codecs
     */
    private static int bitsPerChannel(Codec codec) {
        return codec.isPcm() ? codec.pcmBitsPerSample().orElseThrow() : 0;
    }

    /**
     * Returns the magic cookie of a codec.
     *
     * @param codec the codec of the track
     * @return the cookie, or {@code null} for a codec that has none
     */
    private byte[] cookie(Codec codec) throws MediaException.Malformed {
        var config = track.codecConfig().orElse(null);
        return switch (codec) {
            case AAC -> CafCookies.aacCookie(config, 0, 0, 0);
            case ALAC -> AudioConfigs.alacConfig(config);
            case OPUS -> config;
            case FLAC -> CafCookies.flacCookie(config);
            default -> null;
        };
    }

    /**
     * Returns the body of the {@code ldsc} chunk of an HE-AAC track: the layers it decodes to, richest first, each a
     * {@code desc} body followed by a channel layout tag.
     *
     * @return the body, or {@code null} for a track that is not HE-AAC
     */
    private byte[] formatList() throws MediaException.Malformed {
        if (track.codec() != Codec.AAC) {
            return null;
        }
        var aac = AudioConfigs.parseAac(track.codecConfig().orElseThrow());
        var outputRate = Math.max(track.sampleRate(), aac.outputRate());
        if (outputRate <= rate) {
            return null;
        }
        var full = track.layout().orElseThrow();
        var writer = new ByteWriter(3 * 36);
        if (full.channels() > layout.channels()) {
            formatListItem(writer, outputRate, "aacp", 2L * aac.frameLength(), full);
        }
        formatListItem(writer, outputRate, "aach", 2L * aac.frameLength(), layout);
        formatListItem(writer, rate, "aac ", aac.frameLength(), layout);
        return writer.toByteArray();
    }

    /**
     * Writes one entry of an {@code ldsc} chunk.
     *
     * @param writer the chunk body being built
     * @param rate the sampling rate of the layer
     * @param format the format identifier of the layer
     * @param frames the frames of a packet of the layer
     * @param layout the channels of the layer
     */
    private static void formatListItem(ByteWriter writer, int rate, String format, long frames, ChannelLayout layout) {
        writer.u64be(Double.doubleToLongBits(rate));
        writer.fourCc(format);
        writer.u32be(0);
        writer.u32be(0);
        writer.u32be(frames);
        writer.u32be(layout.channels());
        writer.u32be(0);
        var chan = CafChannelLayouts.write(layout);
        var tag = (chan[0] & 0xFFL) << 24 | (chan[1] & 0xFF) << 16 | (chan[2] & 0xFF) << 8 | chan[3] & 0xFF;
        // a layout without a tag of its own is named by its channel count, as kAudioChannelLayoutTag_Unknown does
        writer.u32be(tag == 0 || tag == 0x10000 ? 0xFFFF0000L | layout.channels() : tag);
    }

    /**
     * Encodes the tags as the body of an {@code info} chunk.
     *
     * @return the body, or {@code null} without tags
     */
    private byte[] info() {
        return tags == null ? null : MuxerTags.cafInfo(tags);
    }
}

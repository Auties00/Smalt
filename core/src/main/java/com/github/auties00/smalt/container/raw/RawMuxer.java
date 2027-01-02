package com.github.auties00.smalt.container.raw;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Muxer;
import com.github.auties00.smalt.container.internal.PlayedLength;
import com.github.auties00.smalt.container.internal.ConfigChanges;
import com.github.auties00.smalt.container.internal.MuxerCheckpoints;
import com.github.auties00.smalt.internal.io.ByteWriter;
import com.github.auties00.smalt.internal.header.MpegAudioHeader;
import com.github.auties00.smalt.internal.io.CallOutput;
import com.github.auties00.smalt.internal.tags.MuxerTags;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;

/**
 * Writes the packets of one audio track as a stream without a container: an MP3, FLAC or AMR file.
 *
 * <p>The output form depends on the codec:
 * <ul>
 *   <li>MP3: the frames, back to back (an {@code .mp3} file);</li>
 *   <li>FLAC: the {@code fLaC} marker and metadata blocks of the track configuration, then the
 *       frames (a native {@code .flac} file);</li>
 *   <li>AMR-NB and AMR-WB: the {@code #!AMR} or {@code #!AMR-WB} magic, then the storage-format
 *       frames (an {@code .amr} file, RFC 4867 section 5); a track of 2 to 15 channels gets the
 *       multichannel magic {@code #!AMR_MC1.0} or {@code #!AMR-WB_MC1.0} and its channel count,
 *       and each of its packets must hold one frame-block, the frames of every channel in the
 *       channel order of RFC 3551 section 4.1.</li>
 * </ul>
 * AAC needs ADTS framing ({@link com.github.auties00.smalt.container.adts.AdtsMuxer}); every other
 * codec has no raw form and is rejected.
 *
 * <p>Timestamps are ignored. The output is written in order; on a seekable sink a FLAC stream is
 * revisited to store the final configuration {@link #updateCodecConfig(int, byte[])} passes (an
 * encoder's {@code STREAMINFO} with its MD5 signature and seek table) and to fill in a
 * {@code STREAMINFO} total sample count and frame size bounds still declared as unknown, and an
 * MP3 stream gets a Xing tag frame (see {@link RawMuxerOptions#xingTag()}) whose frame count,
 * byte count, seek table and LAME tag (the encoder delay and padding of gapless playback) are filled
 * in by {@link #finish()}. The sink is written from its position at construction and is never closed
 * by the muxer. Instances are not thread-safe.
 */
public final class RawMuxer implements Muxer {
    static {
        MuxerCheckpoints.register(RawMuxer.class, (muxer, hold) -> ((RawMuxer) muxer).checkpoint(hold));
    }


    /**
     * The size of the Xing payload after the side information: the tag word, the flags, the frame
     * and byte counts, the 100-entry seek table, the quality indicator and the LAME tag.
     */
    private static final int XING_PAYLOAD = 4 + 4 + 4 + 4 + 100 + 4 + LameTag.SIZE;

    /**
     * The output sink.
     */
    private final CallOutput output;

    /**
     * The configuration.
     */
    private final RawMuxerOptions options;

    /**
     * The sink position of the reserved Xing tag frame, or {@code -1} when none was written.
     */
    private long xingPosition = -1;

    /**
     * The header of the reserved Xing tag frame.
     */
    private int xingHeader;

    /**
     * The size of the reserved Xing tag frame in bytes.
     */
    private int xingSize;

    /**
     * The sampling rate of the first MP3 frame, which the tag frame shares.
     */
    private int xingRate;

    /**
     * The byte offset of each MP3 frame after the tag frame, relative to the tag frame.
     */
    private long[] frameOffsets = new long[0];

    /**
     * The number of MP3 frames written after the tag frame.
     */
    private int frameCount;

    /**
     * The bytes written from the tag frame on.
     */
    private long streamBytes;

    /**
     * The bitrate index shared by every MP3 frame so far, {@code -1} once frames differ, or
     * {@code -2} before the first frame.
     */
    private int commonBitrate = -2;

    /**
     * The smallest bitrate of the MP3 frames after the tag frame, in kilobits per second.
     */
    private int minimumKbps = Integer.MAX_VALUE;

    /**
     * The samples per channel the MP3 frames after the tag frame decode to, or {@code -1} once a
     * frame without a valid header is written.
     */
    private long frameSamples;

    /**
     * The sum of the durations of the MP3 packets, in the track time base, or {@code -1} once a
     * packet without a duration is written.
     */
    private long packetDurations;

    /**
     * The time the track starts, in its time base, which the file does not store.
     */
    private long start;

    /**
     * The CRC-16 of the MP3 frames after the tag frame, as the LAME tag records it.
     */
    private int musicCrc;

    /**
     * The sink position at construction, where the stream starts.
     */
    private final long base;

    /**
     * The declared track, or {@code null}.
     */
    private Track track;

    /**
     * The codec configuration of the packets being written, initially the track's.
     */
    private byte[] config;

    /**
     * The configuration of a FLAC track: the declared one, or the one
     * {@link #updateCodecConfig(int, byte[])} last stored.
     */
    private byte[] flacConfig;

    /**
     * The FLAC samples written, or {@code -1} once a packet without a duration is seen.
     */
    private long flacSamples;

    /**
     * The smallest FLAC frame written.
     */
    private int flacMinFrame = Integer.MAX_VALUE;

    /**
     * The largest FLAC frame written.
     */
    private int flacMaxFrame;

    /**
     * The tags written before the stream, or {@code null}.
     */
    private MediaTags tags;

    /**
     * The ID3v2 tag written before an MPEG audio, AC-3 or AMR stream, or {@code null} for none.
     */
    private byte[] id3;

    /**
     * Whether the stream header was written.
     */
    private boolean started;

    /**
     * The channel count of an AMR track.
     */
    private int amrChannels;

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
    public RawMuxer(MediaSink output) throws IOException {
        this(output, RawMuxerOptions.defaults());
    }

    /**
     * Constructs a muxer writing to a sink with options.
     *
     * @param output the sink, written from its position; not closed by this muxer
     * @param options the configuration
     * @throws IOException if the sink position cannot be read
     */
    public RawMuxer(MediaSink output, RawMuxerOptions options) throws IOException {
        this.output = new CallOutput(output);
        this.options = Objects.requireNonNull(options, "options");
        this.base = this.output.start();
    }

    /**
     * Returns whether a codec has a raw stream form this muxer writes.
     *
     * @param codec the codec of the track
     * @return {@code true} for MP3, FLAC, AMR-NB and AMR-WB
     */
    public static boolean supports(Codec codec) {
        return switch (Objects.requireNonNull(codec, "codec")) {
            case MP3, FLAC, AMR_NB, AMR_WB -> true;
            default -> false;
        };
    }

    /**
     * Returns whether a raw stream file format can carry a codec.
     *
     * <p>{@link ContainerFormat#MPEG_AUDIO} carries MP3, {@link ContainerFormat#FLAC} FLAC and
     * {@link ContainerFormat#AMR} AMR-NB and AMR-WB; every other format is not a raw stream this muxer writes.
     *
     * @param format the file format
     * @param codec the codec of the track
     * @return {@code true} when a file of {@code format} can carry {@code codec}
     */
    public static boolean supports(ContainerFormat format, Codec codec) {
        Objects.requireNonNull(format, "format");
        Objects.requireNonNull(codec, "codec");
        return switch (format) {
            case MPEG_AUDIO -> codec == Codec.MP3;
            case FLAC -> codec == Codec.FLAC;
            case AMR -> codec == Codec.AMR_NB || codec == Codec.AMR_WB;
            default -> false;
        };
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException if the codec has no raw form, the configuration a FLAC track needs is
     * missing, or an AMR track has more than 15 channels
     * @throws IllegalStateException if a track was already declared or the muxer is finished
     * @throws MediaException.Malformed if the configuration of a FLAC track does not start with a well-formed
     * {@code STREAMINFO} block, or a metadata block runs past its end
     */
    @Override
    public void addTrack(Track track) throws MediaException.Malformed, MediaException.Unsupported {
        Objects.requireNonNull(track, "track");
        if (finished || started) {
            throw new IllegalStateException("tracks must be declared before the first packet");
        }
        if (this.track != null) {
            throw new IllegalStateException("a raw stream carries one track");
        }
        if (!supports(track.codec())) {
            throw new IllegalArgumentException(track.codec().displayName() + " has no raw stream form");
        }
        var config = track.codecConfig().orElse(null);
        switch (track.codec()) {
            case FLAC -> {
                MuxerTags.checkFlacComment(flacHeader(config));
                flacConfig = config;
            }
            case AMR_NB, AMR_WB -> {
                amrChannels = track instanceof AudioTrack audio
                        ? audio.layout().map(ChannelLayout::channels).orElse(1) : 1;
                if (amrChannels > 15) {
                    throw new IllegalArgumentException("an AMR storage file holds at most 15 channels, not "
                            + amrChannels);
                }
            }
            default -> {
            }
        }
        this.config = config;
        this.track = track;
    }

    /**
     * {@inheritDoc}
     *
     * @return {@code true} once a track is declared
     */
    @Override
    public boolean supportsTags() {
        return track != null;
    }

    /**
     * {@inheritDoc}
     *
     * <p>An MP3 or AMR stream gets an ID3v2.4 tag before its first frame (before the AMR
     * magic); a FLAC stream gets a
     * {@code VORBIS_COMMENT} block (with the chapters) and one {@code PICTURE} block per picture,
     * replacing those of the track configuration and placed before its padding, and a {@code CUESHEET} built from
     * the chapters (none without chapters) in place of the configuration's. The track must be declared first.
     * The tags are encoded here, so a tag the stream cannot hold is rejected before any packet is written.
     *
     * @throws IOException if writing the sink fails
     * @throws MediaException.Unsupported if no track is declared
     * @throws MediaException.CapacityExceeded if a FLAC metadata block outgrows the 16 MiB its length holds, or the
     * ID3v2 tag or one of its frames outgrows the 256 MiB its size holds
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
            throw new IllegalStateException("tags must be set before the first packet");
        }
        if (!supportsTags()) {
            throw new MediaException.Unsupported.Feature("raw", "no track is declared");
        }
        if (track.codec() == Codec.FLAC) {
            try {
                MuxerTags.flacMetadata(flacHeader(flacConfig), tags);
            } catch (MediaException.Malformed exception) {
                throw new AssertionError("addTrack and updateCodecConfig checked the comment block", exception);
            }
            this.id3 = null;
        } else {
            this.id3 = MuxerTags.isId3Empty(tags) ? null : MuxerTags.id3v2(tags);
        }
        this.tags = tags;
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException if the packet belongs to another track
     * @throws IllegalStateException if no track was declared or the muxer is finished
     * @throws IOException if writing the sink fails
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
        if (ConfigChanges.changed(packet, config) != null) {
            throw ConfigChanges.unsupported("a raw " + track.codec().displayName() + " stream", packet.trackId());
        }
        if (!started) {
            writeHeader();
        }
        switch (track.codec()) {
            case FLAC -> {
                output.write(packet.data());
                flacMinFrame = Math.min(flacMinFrame, packet.size());
                flacMaxFrame = Math.max(flacMaxFrame, packet.size());
                if (flacSamples >= 0) {
                    flacSamples = packet.duration() > 0 ? flacSamples + flacDuration(packet.duration()) : -1;
                }
            }
            case MP3 -> {
                if (commonBitrate == -2) {
                    reserveXing(packet.data());
                }
                if (xingPosition >= 0) {
                    if (frameCount == 0) {
                        start = PlayedLength.start(packet);
                    }
                    recordFrame(packet.data());
                    packetDurations = packet.duration() > 0 && packetDurations >= 0
                            ? packetDurations + packet.duration() : -1;
                }
                output.write(packet.data());
            }
            default -> output.write(packet.data());
        }
    }

    /**
     * Writes a placeholder Xing tag frame before the first MP3 frame, when the options ask for it,
     * the sink is seekable and the first frame has a valid Layer III header with a bitrate.
     *
     * @param first the first frame
     */
    private void reserveXing(byte[] first) throws IOException {
        commonBitrate = -1;
        if (!options.xingTag() || !output.isSeekable() || first.length < MpegAudioHeader.SIZE) {
            return;
        }
        var header = MpegAudioHeader.read(first, 0);
        if (!MpegAudioHeader.isValid(header) || MpegAudioHeader.layer(header) != 3 || MpegAudioHeader.isFreeFormat(header)) {
            return;
        }
        commonBitrate = MpegAudioHeader.bitrateIndex(header);
        xingRate = MpegAudioHeader.sampleRate(header);
        var template = (header & 0xFFFE0C00) | 0x00010000 | (header & 0xC0) | (header & 0x0F);
        var needed = MpegAudioHeader.SIZE + MpegAudioHeader.sideInfoBytes(template) + XING_PAYLOAD;
        for (var index = commonBitrate; index < 15; index++) {
            var candidate = (template & ~0xF000) | index << 12;
            var size = MpegAudioHeader.frameBytes(candidate, 0);
            if (size >= needed) {
                xingHeader = candidate;
                xingSize = size;
                xingPosition = output.position();
                output.write(xingFrame(new byte[100], 0, 0, null));
                streamBytes = size;
                return;
            }
        }
    }

    /**
     * Records the offset of an MP3 frame for the Xing seek table.
     *
     * @param frame the MPEG audio frame written
     */
    private void recordFrame(byte[] frame) {
        if (frameCount == frameOffsets.length) {
            frameOffsets = Arrays.copyOf(frameOffsets, Math.max(1024, frameCount * 2));
        }
        frameOffsets[frameCount++] = streamBytes;
        streamBytes += frame.length;
        musicCrc = LameTag.crc(musicCrc, frame, 0, frame.length);
        var header = frame.length >= MpegAudioHeader.SIZE ? MpegAudioHeader.read(frame, 0) : 0;
        if (!MpegAudioHeader.isValid(header)) {
            frameSamples = -1;
            commonBitrate = -1;
            return;
        }
        if (frameSamples >= 0) {
            frameSamples += MpegAudioHeader.samplesPerFrame(header);
        }
        if (!MpegAudioHeader.isFreeFormat(header)) {
            minimumKbps = Math.min(minimumKbps, MpegAudioHeader.bitrateKbps(header));
        }
        if (commonBitrate >= 0 && MpegAudioHeader.bitrateIndex(header) != commonBitrate) {
            commonBitrate = -1;
        }
    }

    /**
     * Returns the Xing tag frame: the reserved header, silent side information, then the
     * {@code Xing} word ({@code Info} when every frame has the same bitrate), the flags (frame
     * count, byte count, seek table and quality present), the counts, the seek table, a zero
     * quality and the LAME tag, or zeros in its place.
     *
     * @param toc the seek table
     * @param frames the number of audio frames after the tag frame
     * @param bytes the number of bytes from the tag frame on
     * @param gapless the encoder delay and padding in samples, or {@code null} to leave the LAME tag
     * out
     * @return the frame
     */
    private byte[] xingFrame(byte[] toc, int frames, long bytes, int[] gapless) {
        var frame = new ByteWriter(xingSize);
        frame.u32be(xingHeader & 0xFFFFFFFFL);
        frame.bytes(new byte[MpegAudioHeader.sideInfoBytes(xingHeader)]);
        frame.bytes((commonBitrate >= 0 ? "Info" : "Xing").getBytes(StandardCharsets.ISO_8859_1));
        frame.u32be(15);
        frame.u32be(frames);
        frame.u32be(Math.min(bytes, 0xFFFFFFFFL));
        frame.bytes(toc);
        frame.u32be(0);
        var tagged = Arrays.copyOf(frame.toByteArray(), xingSize);
        if (gapless != null) {
            var kbps = commonBitrate >= 0 ? MpegAudioHeader.bitrateKbps(xingHeader & ~0xF000 | commonBitrate << 12)
                    : minimumKbps == Integer.MAX_VALUE ? 0 : minimumKbps;
            LameTag.write(tagged, MpegAudioHeader.SIZE + MpegAudioHeader.sideInfoBytes(xingHeader) + 120,
                    commonBitrate >= 0, kbps, gapless[0], gapless[1], bytes, musicCrc);
        }
        return tagged;
    }

    /**
     * Returns the encoder delay and padding the LAME tag records for the stream written, from the
     * track's {@link AudioTrack#skipSamples()} and its duration, or, when the track declares no
     * duration, the sum of the packet durations.
     *
     * <p>The LAME tag counts the delay after the 529 samples of decoder delay of the synthesis
     * filterbank and the padding from the end of the signal to 529 samples past the end of the
     * decoded frames, so that a reader drops {@code delay + 529} decoded samples and keeps
     * {@code frames * samplesPerFrame - delay - padding}.
     *
     * @return the delay and padding, or {@code null} when the track carries no gapless information
     * or a value does not fit the tag's 12-bit fields
     */
    private int[] gapless() {
        if (!(track instanceof AudioTrack audio) || frameSamples <= 0 || xingRate <= 0) {
            return null;
        }
        var skip = audio.skipSamples();
        long content;
        var sampleBase = Rational.timeBaseOf(xingRate);
        if (PlayedLength.end(track) >= 0) {
            content = PlayedLength.of(track, start, sampleBase);
        } else if (packetDurations > 0) {
            content = track.timeBase().rescale(packetDurations, sampleBase) - skip;
        } else {
            return null;
        }
        var delay = skip - LameTag.DECODER_DELAY;
        var padding = frameSamples - skip - content + LameTag.DECODER_DELAY;
        if (delay < 0 || delay > LameTag.MAX_FIELD || content < 0 || padding < 0 || padding > LameTag.MAX_FIELD) {
            return null;
        }
        return new int[]{(int) delay, (int) padding};
    }

    /**
     * Fills in the Xing tag frame with the final counts and the seek table: entry {@code i} is
     * the position, in 256ths of the stream size, of the frame that starts {@code i} percent of
     * the way through the stream.
     */
    private void patchXing() throws IOException {
        var toc = new byte[100];
        for (var i = 0; i < 100; i++) {
            var offset = frameCount == 0 ? 0 : frameOffsets[(int) ((long) i * frameCount / 100)];
            toc[i] = (byte) Math.min(255, offset * 256 / Math.max(1, streamBytes));
        }
        var end = output.position();
        output.position(xingPosition);
        output.write(xingFrame(toc, frameCount, streamBytes, gapless()));
        output.position(end);
    }

    /**
     * {@inheritDoc}
     *
     * <p>Only a FLAC configuration is stored: before the first packet it replaces the declared
     * one, afterwards it is written over the stream header when the sink is seekable and the new
     * header has the same length as the one written; other codecs have no configuration in their
     * raw form.
     *
     * @throws IllegalArgumentException if the track was not declared
     * @throws IllegalStateException if the muxer is finished
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if a FLAC configuration does not start with a well-formed {@code STREAMINFO}
     * block, or a metadata block runs past its end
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
        if (finished) {
            throw new IllegalStateException("the muxer is finished");
        }
        if (track == null || track.id() != trackId) {
            throw new IllegalArgumentException("undeclared track " + trackId);
        }
        if (track.codec() != Codec.FLAC) {
            return;
        }
        MuxerTags.checkFlacComment(flacHeader(config));
        var header = writtenFlacHeader(config);
        if (!started) {
            flacConfig = config.clone();
            return;
        }
        if (output.isSeekable() && header.length == writtenFlacHeader(flacConfig).length) {
            var end = output.position();
            output.position(base);
            output.write(header);
            output.position(end);
            flacConfig = config.clone();
        }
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
        var xingPosition = this.xingPosition;
        var xingHeader = this.xingHeader;
        var xingSize = this.xingSize;
        var xingRate = this.xingRate;
        var frameOffsets = this.frameOffsets;
        var frameCount = this.frameCount;
        var streamBytes = this.streamBytes;
        var commonBitrate = this.commonBitrate;
        var minimumKbps = this.minimumKbps;
        var frameSamples = this.frameSamples;
        var packetDurations = this.packetDurations;
        var start = this.start;
        var musicCrc = this.musicCrc;
        var track = this.track;
        var config = this.config;
        var flacConfig = this.flacConfig;
        var flacSamples = this.flacSamples;
        var flacMinFrame = this.flacMinFrame;
        var flacMaxFrame = this.flacMaxFrame;
        var tags = this.tags;
        var id3 = this.id3;
        var started = this.started;
        var amrChannels = this.amrChannels;
        var finished = this.finished;
        return MuxerCheckpoints.of(() -> {
            this.xingPosition = xingPosition;
            this.xingHeader = xingHeader;
            this.xingSize = xingSize;
            this.xingRate = xingRate;
            this.frameOffsets = frameOffsets;
            this.frameCount = frameCount;
            // later frames only append offsets past the saved count, which were zero before
            Arrays.fill(frameOffsets, frameCount, frameOffsets.length, 0);
            this.streamBytes = streamBytes;
            this.commonBitrate = commonBitrate;
            this.minimumKbps = minimumKbps;
            this.frameSamples = frameSamples;
            this.packetDurations = packetDurations;
            this.start = start;
            this.musicCrc = musicCrc;
            this.track = track;
            this.config = config;
            this.flacConfig = flacConfig;
            this.flacSamples = flacSamples;
            this.flacMinFrame = flacMinFrame;
            this.flacMaxFrame = flacMaxFrame;
            this.tags = tags;
            this.id3 = id3;
            this.started = started;
            this.amrChannels = amrChannels;
            this.finished = finished;
        }, output, hold);
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalStateException if no track was declared or the muxer is already finished
     * @throws IOException if writing the sink fails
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
        return () -> {
            this.started = started;
            this.finished = finished;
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
        if (track.codec() == Codec.FLAC && output.isSeekable()) {
            patchStreamInfo();
        }
        if (xingPosition >= 0) {
            patchXing();
        }
    }

    /**
     * Marks the muxer finished.
     */
    @Override
    public void close() {
        finished = true;
        output.close();
    }

    /**
     * Writes what precedes the first packet: the FLAC marker and metadata, the ID3v2 tag of an MP3 or AMR stream,
     * and the AMR magic and, for a multichannel track, the channel description.
     */
    private void writeHeader() throws IOException, MediaException.Malformed, MediaException.CapacityExceeded {
        started = true;
        switch (track.codec()) {
            case FLAC -> output.write(writtenFlacHeader(flacConfig));
            case MP3 -> {
                if (id3 != null) {
                    output.write(id3);
                }
            }
            case AMR_NB, AMR_WB -> {
                if (id3 != null) {
                    output.write(id3);
                }
                var wideband = track.codec() == Codec.AMR_WB;
                if (amrChannels > 1) {
                    var magic = (wideband ? "#!AMR-WB_MC1.0\n" : "#!AMR_MC1.0\n")
                            .getBytes(StandardCharsets.ISO_8859_1);
                    var header = Arrays.copyOf(magic, magic.length + 4);
                    header[header.length - 1] = (byte) amrChannels;
                    output.write(header);
                } else {
                    var magic = wideband ? "#!AMR-WB\n" : "#!AMR\n";
                    output.write(magic.getBytes(StandardCharsets.ISO_8859_1));
                }
            }
            default -> {
            }
        }
    }

    /**
     * Returns the native FLAC header written for a configuration: the header itself, or, when tags
     * were set, the header with its tag and picture blocks rebuilt before its padding.
     *
     * @param config the {@code STREAMINFO} configuration and any following metadata blocks
     * @return the header bytes the output starts with
     * @throws MediaException.Malformed if the configuration does not start with a well-formed {@code STREAMINFO}
     * block
     * @throws IOException if writing the sink fails
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     */
    private byte[] writtenFlacHeader(byte[] config)
            throws IOException, MediaException.Malformed, MediaException.CapacityExceeded {
        var header = flacHeader(config);
        return tags != null ? MuxerTags.flacMetadata(header, tags) : header;
    }

    /**
     * Validates a FLAC configuration and returns it with the last-block flag set on its final
     * metadata block only.
     *
     * @param config the {@code fLaC} marker followed by the metadata blocks
     * @return the stream header
     * @throws IllegalArgumentException if the configuration is missing
     * @throws MediaException.Malformed if the configuration does not start with a well-formed {@code STREAMINFO}
     * block, or a metadata block runs past its end
     */
    private static byte[] flacHeader(byte[] config) throws MediaException.Malformed {
        if (config == null) {
            throw new IllegalArgumentException("a FLAC track needs its fLaC marker and STREAMINFO block");
        }
        if (config.length < 42 || config[0] != 'f' || config[1] != 'L' || config[2] != 'a' || config[3] != 'C'
                || (config[4] & 0x7F) != 0 || blockLength(config, 4) != 34) {
            throw new MediaException.Malformed("a FLAC configuration must start with its fLaC marker and a 34-byte"
                    + " STREAMINFO block");
        }
        var header = config.clone();
        var offset = 4;
        while (offset + 4 <= header.length) {
            var end = offset + 4 + blockLength(header, offset);
            if (end > header.length) {
                throw new MediaException.Malformed("truncated FLAC metadata block");
            }
            if (end + 4 > header.length) {
                header[offset] |= (byte) 0x80;
                return end == header.length ? header : Arrays.copyOf(header, end);
            }
            header[offset] &= 0x7F;
            offset = end;
        }
        throw new MediaException.Malformed("truncated FLAC metadata block");
    }

    /**
     * Returns the length of a FLAC metadata block.
     *
     * @param data the metadata
     * @param offset the index of the block header
     * @return the block length, header excluded
     */
    private static int blockLength(byte[] data, int offset) {
        return (data[offset + 1] & 0xFF) << 16 | (data[offset + 2] & 0xFF) << 8 | (data[offset + 3] & 0xFF);
    }

    /**
     * Converts a FLAC packet duration to samples.
     *
     * @param duration the duration in the track time base
     * @return the duration in samples
     */
    private long flacDuration(long duration) {
        var rate = track instanceof AudioTrack audio && audio.sampleRate() > 0 ? audio.sampleRate() : 0;
        if (rate == 0) {
            var config = track.codecConfig().orElseThrow();
            rate = (config[18] & 0xFF) << 12 | (config[19] & 0xFF) << 4 | (config[20] & 0xF0) >> 4;
        }
        return rate == 0 ? duration : track.timeBase().rescale(duration, Rational.timeBaseOf(rate));
    }

    /**
     * Fills in the {@code STREAMINFO} fields the configuration declared as unknown: the frame
     * size bounds and the total sample count.
     */
    private void patchStreamInfo() throws IOException {
        var config = flacConfig;
        var end = output.position();
        if (flacMaxFrame > 0 && (config[12] | config[13] | config[14] | config[15] | config[16] | config[17]) == 0) {
            var bounds = new ByteWriter(6);
            bounds.u24be(Math.min(flacMinFrame, 0xFFFFFF));
            bounds.u24be(Math.min(flacMaxFrame, 0xFFFFFF));
            output.position(base + 12);
            bounds.writeTo(output);
        }
        var declared = (config[21] & 0x0FL) << 32 | (config[22] & 0xFFL) << 24 | (config[23] & 0xFFL) << 16
                | (config[24] & 0xFFL) << 8 | (config[25] & 0xFFL);
        if (declared == 0 && flacSamples > 0 && flacSamples < 1L << 36) {
            var total = new ByteWriter(5);
            total.u8((config[21] & 0xF0) | (int) (flacSamples >>> 32));
            total.u32be(flacSamples);
            output.position(base + 21);
            total.writeTo(output);
        }
        output.position(end);
    }
}

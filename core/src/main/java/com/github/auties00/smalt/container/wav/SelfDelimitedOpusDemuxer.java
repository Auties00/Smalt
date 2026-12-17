package com.github.auties00.smalt.container.wav;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.container.internal.SeekIndex;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.codec.AudioConfigs;
import com.github.auties00.smalt.internal.io.ForwardOnlySource;
import com.github.auties00.smalt.internal.io.ReadAheadCache;
import com.github.auties00.smalt.internal.io.ReaderCalls;
import com.github.auties00.smalt.internal.io.ReaderState;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;

import java.io.EOFException;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * Reads Opus packets stored back to back in the self-delimiting framing of RFC 6716 Appendix B, the
 * layout of a WAVE {@code data} chunk of format tag {@code 0x704F}.
 *
 * <p>A self-delimited packet repeats the length of the frame a standard packet leaves implicit: the
 * single frame of code 0, the two equal frames of code 1, the second frame of code 2, the frames of a
 * constant-bitrate code 3 packet, and the last frame of a variable-bitrate one. Each packet is returned
 * in the standard framing of RFC 6716 section 3, without that length, and is checked against the
 * packet rules of section 3.4: frames of at most 1275 bytes, at least one frame and at most 120 ms per
 * packet. A packet that breaks them raises {@link MediaException.Malformed}, since the framing carries no
 * sync word to recover on; a packet cut short by the end of the data is dropped.
 *
 * <p>The track's {@code OpusHead} is the format's extra bytes when they hold one, and is otherwise
 * built from the channel count with a pre-skip of zero (one or two channels with mapping family 0,
 * three to eight with the Vorbis mapping of family 1). Timestamps count 48 kHz samples from
 * {@code -preSkip}, so the decoder's own pre-skip removal starts the output at zero, as Ogg Opus does.
 * The duration is exact when the data is at most 64 MiB, from a walk over the packet headers that
 * also indexes every sixteenth packet, and counts the packets before the first one that breaks the
 * rules; a larger stream is walked on its first seek.
 *
 * <p>Instances are not thread-safe.
 */
final class SelfDelimitedOpusDemuxer implements Demuxer {
    /**
     * The largest data walked at construction for an exact duration and seek index.
     */
    private static final long MAX_WALK = 64L << 20;

    /**
     * The largest frame, in bytes (RFC 6716 section 3.4, rule R2).
     */
    private static final int MAX_FRAME = 1275;

    /**
     * The longest packet, in 48 kHz samples (120 ms).
     */
    private static final int MAX_SAMPLES = 5760;

    /**
     * The largest packet header: TOC, frame count, padding length and 48 two-byte frame lengths.
     */
    private static final int MAX_HEADER = 2 + 64 + 2 * 48;

    /**
     * The source read.
     */
    private final MediaSource source;

    /**
     * The offset of the first packet.
     */
    private final long dataStart;

    /**
     * The offset of the end of the packets, or {@link Long#MAX_VALUE} when unknown.
     */
    private final long dataEnd;

    /**
     * The window over the packets.
     */
    private final ReadAheadCache cache;

    /**
     * The pre-skip, in 48 kHz samples.
     */
    private final int preSkip;

    /**
     * The single audio track.
     */
    private final AudioTrack track;

    /**
     * The track list exposed by {@link #tracks()}.
     */
    private final List<Track> tracks;

    /**
     * The header bytes of the packet being parsed.
     */
    private final byte[] header = new byte[MAX_HEADER];

    /**
     * What changes while the demuxer reads.
     */
    private static final class State implements ReaderState<State> {
        /**
         * The index of every sixteenth packet, or {@code null} before the walk.
         */
        private SeekIndex index;

        /**
         * The number of samples of every packet, counted by the walk, or {@code -1} before it.
         */
        private long walkedSamples = -1;

        /**
         * The offset of the next packet.
         */
        private long position;

        /**
         * The timestamp of the next packet.
         */
        private long timestamp;

        /**
         * The timestamp before which packets are dropped after a seek.
         */
        private long skipBefore = Long.MIN_VALUE;

        /**
         * The length of the packet {@link #parse} parsed, in the self-delimiting framing.
         */
        private int storedLength;

        /**
         * The length of the packet {@link #parse} parsed, in the standard framing.
         */
        private int standardLength;

        /**
         * The index of the self-delimiting length field the standard framing drops.
         */
        private int droppedAt;

        /**
         * The size of the dropped length field, 1 or 2.
         */
        private int droppedSize;

        /**
         * The number of samples of the packet {@link #parse} parsed.
         */
        private int samples;

        @Override
        public void copyFrom(State from) {
            index = from.index;
            walkedSamples = from.walkedSamples;
            position = from.position;
            timestamp = from.timestamp;
            skipBefore = from.skipBefore;
            storedLength = from.storedLength;
            standardLength = from.standardLength;
            droppedAt = from.droppedAt;
            droppedSize = from.droppedSize;
            samples = from.samples;
        }
    }

    /**
     * Runs the calls of this demuxer, which an interrupt leaves as it was.
     */
    private final ReaderCalls<State> calls = new ReaderCalls<>(State::new);

    /**
     * The state {@link #calls} saves.
     */
    private final State state = calls.state();

    /**
     * Constructs a demuxer over the packets of a data chunk.
     *
     * @param source the input, not closed by this demuxer
     * @param dataStart the offset of the first packet
     * @param dataEnd the offset of the end of the packets, or {@code -1} when unknown
     * @param channels the channel count of the format
     * @param inputRate the sampling rate of the format, informational
     * @param extra the extra bytes of the format
     * @param limits the resource bounds
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the first packet is invalid or the {@code OpusHead} is malformed
     * @throws MediaException.Unsupported.Feature if the channel count is above 8 and the format holds no {@code
     * OpusHead}
     * @throws MediaException.LimitExceeded if the channel count exceeds the limits
     * @throws InterruptedException if the thread is interrupted
     */
    SelfDelimitedOpusDemuxer(MediaSource source, long dataStart, long dataEnd, int channels, long inputRate,
                             byte[] extra, MediaLimits limits) throws IOException, MediaException.Malformed,
            MediaException.Unsupported.Feature, MediaException.LimitExceeded, InterruptedException {
        this.source = source;
        this.dataStart = dataStart;
        this.dataEnd = dataEnd < 0 ? Long.MAX_VALUE : dataEnd;
        this.cache = new ReadAheadCache(source, 64 * 1024, MAX_HEADER, this.dataEnd);
        byte[] head;
        if (extra.length >= 19 && extra[0] == 'O' && extra[1] == 'p' && extra[2] == 'u' && extra[3] == 's'
                && extra[4] == 'H' && extra[5] == 'e' && extra[6] == 'a' && extra[7] == 'd') {
            head = extra;
        } else if (channels <= 8) {
            head = AudioConfigs.opusHead(channels, 0, inputRate, false);
        } else {
            throw new MediaException.Unsupported.Feature("opus " + channels + "ch",
                    channels + "-channel Opus in WAVE without an OpusHead has no channel mapping");
        }
        var config = AudioConfigs.parseOpusHead(head);
        LimitChecks.checkChannels(limits, config.channels());
        this.preSkip = config.preSkip();
        if (!parse(dataStart)) {
            throw new MediaException.Malformed("WAVE Opus data without a self-delimited packet");
        }
        var size = dataEnd - dataStart;
        if (dataEnd >= 0 && size <= MAX_WALK && ForwardOnlySource.isCheapToReach(source, dataEnd)) {
            walk();
        }
        this.track = AudioTrack.builder()
                .codec(Codec.OPUS)
                .timeBase(Rational.timeBaseOf(48_000))
                .duration(state.walkedSamples < 0 ? -1 : Math.max(0, state.walkedSamples - preSkip))
                .codecConfig(head)
                .sampleRate(48_000)
                .layout(ChannelLayout.defaultFor(config.channels()))
                .build();
        this.tracks = List.of(track);
        state.position = dataStart;
        state.timestamp = -preSkip;
    }

    /**
     * Reads a self-delimiting length field.
     *
     * @param offset the index of the field in {@link #header}
     * @param available the number of header bytes read
     * @return the length in its low 16 bits and the field size above them, or {@code -1} when the header is short
     */
    private int length(int offset, int available) {
        if (offset >= available) {
            return -1;
        }
        var first = header[offset] & 0xFF;
        if (first < 252) {
            return 1 << 16 | first;
        }
        if (offset + 1 >= available) {
            return -1;
        }
        return 2 << 16 | (first + 4 * (header[offset + 1] & 0xFF));
    }

    /**
     * Parses the header of the packet at an offset into {@link State#storedLength}, {@link State#standardLength},
     * {@link State#droppedAt}, {@link State#droppedSize} and {@link State#samples}.
     *
     * @param at the offset of the packet
     * @return {@code false} at the end of the data, or when the packet is cut short by it
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the packet breaks the framing rules
     * @throws InterruptedException if the thread is interrupted
     */
    private boolean parse(long at) throws IOException, MediaException.Malformed, InterruptedException {
        var available = cache.readUpTo(at, header, 0, MAX_HEADER);
        if (available <= 0) {
            return false;
        }
        var toc = header[0] & 0xFF;
        var code = toc & 3;
        int position;
        long body;
        int frames;
        switch (code) {
            case 0, 1 -> {
                var field = length(1, available);
                if (field < 0) {
                    return false;
                }
                var frame = field & 0xFFFF;
                frames = code == 0 ? 1 : 2;
                state.droppedAt = 1;
                state.droppedSize = field >>> 16;
                position = 1 + state.droppedSize;
                body = (long) frame * frames;
                checkFrame(frame);
            }
            case 2 -> {
                var first = length(1, available);
                var second = first < 0 ? -1 : length(1 + (first >>> 16), available);
                if (second < 0) {
                    return false;
                }
                frames = 2;
                state.droppedAt = 1 + (first >>> 16);
                state.droppedSize = second >>> 16;
                position = state.droppedAt + state.droppedSize;
                checkFrame(first & 0xFFFF);
                checkFrame(second & 0xFFFF);
                body = (first & 0xFFFF) + (second & 0xFFFF);
            }
            default -> {
                if (available < 2) {
                    return false;
                }
                var count = header[1] & 0xFF;
                frames = count & 0x3F;
                if (frames == 0) {
                    throw new MediaException.Malformed("self-delimited Opus packet of zero frames");
                }
                position = 2;
                long padding = 0;
                if ((count & 0x40) != 0) {
                    while (true) {
                        if (position >= 2 + 64) {
                            throw new MediaException.Malformed("invalid self-delimited Opus padding");
                        }
                        if (position >= available) {
                            return false;
                        }
                        var value = header[position++] & 0xFF;
                        padding += value == 255 ? 254 : value;
                        if (value != 255) {
                            break;
                        }
                    }
                }
                body = padding;
                if ((count & 0x80) == 0) {
                    var field = length(position, available);
                    if (field < 0) {
                        return false;
                    }
                    checkFrame(field & 0xFFFF);
                    state.droppedAt = position;
                    state.droppedSize = field >>> 16;
                    body += (long) (field & 0xFFFF) * frames;
                    position += state.droppedSize;
                } else {
                    for (var frame = 0; frame < frames; frame++) {
                        var field = length(position, available);
                        if (field < 0) {
                            return false;
                        }
                        checkFrame(field & 0xFFFF);
                        if (frame == frames - 1) {
                            state.droppedAt = position;
                            state.droppedSize = field >>> 16;
                        }
                        body += field & 0xFFFF;
                        position += field >>> 16;
                    }
                }
            }
        }
        var duration = frameSamples(toc) * frames;
        if (duration > MAX_SAMPLES) {
            throw new MediaException.Malformed("self-delimited Opus packet longer than 120 ms");
        }
        var total = position + body;
        if (total > dataEnd - at) {
            return false;
        }
        state.storedLength = (int) total;
        state.standardLength = state.storedLength - state.droppedSize;
        state.samples = duration;
        return true;
    }

    /**
     * Checks a frame length against RFC 6716 rule R2.
     *
     * @param length the frame length
     * @throws MediaException.Malformed if it exceeds 1275 bytes
     */
    private static void checkFrame(int length) throws MediaException.Malformed {
        if (length > MAX_FRAME) {
            throw new MediaException.Malformed("Opus frame of " + length + " bytes");
        }
    }

    /**
     * Returns the duration of one frame of a TOC byte's configuration (RFC 6716 section 3.1).
     *
     * @param toc the TOC byte
     * @return the duration in 48 kHz samples
     */
    private static int frameSamples(int toc) {
        var config = toc >> 3;
        if (config < 12) {
            return (config & 3) == 3 ? 2880 : 480 << (config & 3);
        }
        if (config < 16) {
            return (config & 1) == 0 ? 480 : 960;
        }
        return 120 << (config & 3);
    }

    /**
     * Walks the packet headers of the data, counting the samples and indexing every sixteenth packet.
     */
    private void walk() throws IOException, InterruptedException {
        var walkIndex = new SeekIndex();
        var at = dataStart;
        var time = (long) -preSkip;
        var count = 0L;
        try {
            while (at < dataEnd && parse(at)) {
                if (count % 16 == 0) {
                    walkIndex.add(time, at, 0, 0);
                }
                time += state.samples;
                at += state.storedLength;
                count++;
            }
        } catch (MediaException.Malformed | EOFException exception) {
            // the packets before the damage stay readable; read() reports it when it gets there
        }
        state.index = walkIndex;
        state.walkedSamples = time + preSkip;
    }

    @Override
    public ContainerFormat format() {
        return ContainerFormat.WAV;
    }

    @Override
    public List<Track> tracks() {
        return tracks;
    }

    @Override
    public Map<String, String> metadata() {
        return Map.of();
    }

    @Override
    public long durationMicros() {
        return track.duration() < 0 ? -1 : track.timeBase().toMicros(track.duration());
    }

    /**
     * {@inheritDoc}
     *
     * @return {@code true} when the end of the data is known
     */
    @Override
    public boolean isSeekable() {
        return dataEnd != Long.MAX_VALUE;
    }

    /**
     * {@inheritDoc}
     *
     * <p>Every packet is a key frame for this demuxer; the next packet is the one that holds the sample
     * presented at {@code micros}, with its exact timestamp.
     *
     * @throws IOException if reading the source fails
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public void seek(long micros) throws IOException, MediaException, InterruptedException {
        calls.seek(() -> seekTo(micros));
    }

    private void seekTo(long micros) throws IOException, InterruptedException {
        if (!isSeekable()) {
            throw new UnsupportedOperationException("Opus in a WAVE file of unknown size cannot seek");
        }
        if (state.index == null) {
            walk();
        }
        var target = micros <= 0 ? -preSkip : micros / 1_000_000 * 48_000 + micros % 1_000_000 * 48_000 / 1_000_000;
        var entry = state.index.size() == 0 ? -1 : Math.max(0, state.index.floor(target));
        if (entry < 0) {
            state.position = dataEnd;
            state.timestamp = state.walkedSamples - preSkip;
        } else {
            state.position = state.index.offset(entry);
            state.timestamp = state.index.timestamp(entry);
        }
        state.skipBefore = target;
    }

    @Override
    public Packet read() throws IOException, MediaException, InterruptedException {
        return calls.call(this::nextPacket);
    }

    private Packet nextPacket() throws IOException, MediaException.Malformed, InterruptedException {
        while (state.position < dataEnd && parse(state.position)) {
            var at = state.position;
            var time = state.timestamp;
            state.position += state.storedLength;
            state.timestamp += state.samples;
            if (time + state.samples <= state.skipBefore) {
                continue;
            }
            var data = new byte[state.standardLength];
            cache.readUpTo(at, data, 0, state.droppedAt);
            cache.readUpTo(at + state.droppedAt + state.droppedSize, data, state.droppedAt,
                    state.standardLength - state.droppedAt);
            calls.release(source, state.position);
            return new Packet(track.id(), data, time, time, state.samples, true);
        }
        return null;
    }
}

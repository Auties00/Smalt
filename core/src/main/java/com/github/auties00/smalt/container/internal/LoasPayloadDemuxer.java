package com.github.auties00.smalt.container.internal;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.bits.MsbBitReader;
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
import com.github.auties00.smalt.track.PacketFlag;
import com.github.auties00.smalt.track.PacketSideData;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads AAC in LOAS framing, {@code AudioSyncStream} frames back to back as ISO/IEC 14496-3 clause
 * 1.7 defines them: a LOAS file, or the payload of a WAVE {@code data} chunk of format tag {@code 0x1602} or of an
 * {@code HEAACWAVEINFO} of payload type 3.
 *
 * <p>Each frame holds one {@code AudioMuxElement} in the layouts {@link Latm} reads; each of its
 * subframes becomes one packet, the raw data block of 1024 samples, timestamped in samples of the
 * track's rate. The track is described by the first {@code StreamMuxConfig} and refined for HE-AAC
 * from its first payload, as players do; a later configuration that differs is announced on the next
 * packet as its {@link PacketSideData#newCodecConfig() new codec configuration}, and the durations of
 * frames at another core rate are converted to the track's. Elements that reuse a configuration
 * before one was seen, and damaged elements, are skipped; bytes that do not start a frame are
 * skipped up to the next frame whose length leads to another frame or to the end of the data.
 *
 * <p>When the data is at most 64 MiB, a walk over the frames at construction gives an exact duration
 * and indexes every sixteenth frame for {@link #seek(long)}; a larger stream is walked on its first
 * seek.
 *
 * <p>Instances are not thread-safe.
 */
public final class LoasPayloadDemuxer implements Demuxer {
    /**
     * The largest data walked at construction for an exact duration and seek index.
     */
    private static final long MAX_WALK = 64L << 20;

    /**
     * The largest number of bytes searched for the first frame and for a configuration.
     */
    private static final int MAX_LEADING = 1 << 20;

    /**
     * The largest frame, header included: 3 bytes and a 13-bit length.
     */
    private static final int MAX_FRAME = 3 + 8191;

    /**
     * The flags of a raw data block.
     */
    private static final Set<PacketFlag> KEY = Set.of(PacketFlag.KEY);

    /**
     * The payloads of a frame that yields none.
     */
    private static final byte[][] NO_PAYLOADS = new byte[0][];

    /**
     * The format {@link #format()} reports.
     */
    private final ContainerFormat format;

    /**
     * The source read.
     */
    private final MediaSource source;

    /**
     * The offset of the first byte of the data.
     */
    private final long dataStart;

    /**
     * The offset of the end of the data, or {@link Long#MAX_VALUE} when unknown.
     */
    private final long dataEnd;

    /**
     * The window over the frames.
     */
    private final ReadAheadCache cache;

    /**
     * The single audio track.
     */
    private final AudioTrack track;

    /**
     * The track list exposed by {@link #tracks()}.
     */
    private final List<Track> tracks;

    /**
     * The rate of the track's timestamps, the core rate of the first configuration.
     */
    private final int trackRate;

    /**
     * The bytes of the frame being read.
     */
    private final byte[] frame = new byte[MAX_FRAME];

    /**
     * The header of the frame that follows a candidate frame.
     */
    private final byte[] probe = new byte[3];

    /**
     * The reader of the frame being parsed.
     */
    private final MsbBitReader reader = new MsbBitReader(frame, 0, 0);

    /**
     * The in-band {@code AudioSpecificConfig} of the first configuration, which the track describes before
     * its HE-AAC refinement.
     */
    private final byte[] baseConfig;

    /**
     * The distinct configurations the walk met, by their index in {@link State#index}.
     */
    private final List<Latm.Config> configs = new ArrayList<>();

    /**
     * What changes while the demuxer reads.
     */
    private static final class State implements ReaderState<State> {
        /**
         * The index of every sixteenth frame with the index of its configuration in {@link #configs}, or
         * {@code null} before the walk.
         */
        private SeekIndex index;

        /**
         * The number of samples the walk counted, or {@code -1}.
         */
        private long walkedSamples = -1;

        /**
         * The offset of the next frame.
         */
        private long position;

        /**
         * The timestamp of the next packet.
         */
        private long timestamp;

        /**
         * The remainder of converting durations at another core rate, in units of one over that rate times the track's.
         */
        private long remainder;

        /**
         * The configuration in force, or {@code null} before the first.
         */
        private Latm.Config config;

        /**
         * The {@code AudioSpecificConfig} the track or the last announced configuration carries.
         */
        private byte[] reported;

        /**
         * The configuration to announce with the next packet, or {@code null}.
         */
        private Latm.Config pending;

        /**
         * The payloads of the current frame.
         */
        private byte[][] payloads = NO_PAYLOADS;

        /**
         * The index of the next payload of the current frame to return.
         */
        private int payloadIndex;

        /**
         * The timestamp before which packets are dropped after a seek.
         */
        private long skipBefore = Long.MIN_VALUE;

        @Override
        public void copyFrom(State from) {
            index = from.index;
            walkedSamples = from.walkedSamples;
            position = from.position;
            timestamp = from.timestamp;
            remainder = from.remainder;
            config = from.config;
            reported = from.reported;
            pending = from.pending;
            payloads = from.payloads;
            payloadIndex = from.payloadIndex;
            skipBefore = from.skipBefore;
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
     * Constructs a demuxer over the frames of a range of a source.
     *
     * @param format the format {@link #format()} reports: of the file whose data the frames are
     * @param source the input, not closed by this demuxer
     * @param dataStart the offset of the first byte of the data
     * @param dataEnd the offset of the end of the data, or {@code -1} when unknown
     * @param limits the resource bounds
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if no frame with a supported configuration starts the data
     * @throws MediaException.LimitExceeded if the channel count exceeds the limits
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public LoasPayloadDemuxer(ContainerFormat format, MediaSource source, long dataStart, long dataEnd,
                              MediaLimits limits) throws IOException, MediaException.Malformed,
            MediaException.LimitExceeded, InterruptedException {
        this.format = format;
        this.source = source;
        this.dataStart = dataStart;
        this.dataEnd = dataEnd < 0 ? Long.MAX_VALUE : dataEnd;
        this.cache = new ReadAheadCache(source, 64 * 1024, MAX_FRAME, this.dataEnd);
        var first = findFrame(dataStart, MAX_LEADING);
        if (first < 0) {
            throw new MediaException.Malformed("no LOAS frame found");
        }
        state.position = first;
        while (state.config == null || state.payloads.length == 0) {
            if (state.position - first > MAX_LEADING || !nextFrame()) {
                throw new MediaException.Malformed("LOAS stream without a supported StreamMuxConfig");
            }
        }
        var layout = state.config.codec() != Codec.AAC ? ChannelLayout.MONO
                : AudioConfigs.aacLayout(state.config.channels());
        var count = layout != null ? layout.channels() : state.config.declaredChannels();
        LimitChecks.checkChannels(limits, count);
        this.trackRate = state.config.coreRate();
        this.baseConfig = state.config.audioSpecificConfig();
        var described = AudioTrack.builder()
                .codec(state.config.codec())
                .timeBase(Rational.timeBaseOf(trackRate))
                .codecConfig(state.config.audioSpecificConfig())
                .sampleRate(trackRate)
                .layout(layout)
                .build();
        if (state.config.codec() == Codec.AAC) {
            described = AacExtensions.refine(described, state.payloads[0]);
        }
        var size = this.dataEnd - dataStart;
        if (dataEnd >= 0 && size <= MAX_WALK && ForwardOnlySource.isCheapToReach(source, dataEnd)) {
            walk(first);
            described = described.toBuilder().duration(state.walkedSamples).build();
        }
        this.track = described;
        this.tracks = List.of(track);
        restart(first, 0, null);
    }

    /**
     * Positions the reader at a frame, with no configuration change pending.
     *
     * @param at the offset of the frame
     * @param time the timestamp of its first packet
     * @param current the configuration in force there, or {@code null}
     */
    private void restart(long at, long time, Latm.Config current) {
        state.position = at;
        state.timestamp = time;
        state.remainder = 0;
        state.config = current;
        state.reported = baseConfig;
        state.pending = current != null && !Arrays.equals(current.audioSpecificConfig(), baseConfig) ? current : null;
        state.payloads = NO_PAYLOADS;
        state.payloadIndex = 0;
    }

    /**
     * Returns the length of the frame at an offset, when another frame or the end of the data follows it.
     *
     * @param at the offset
     * @param confirm whether the frame must be followed by another frame or by the end of the data
     * @return the length, or {@code -1} when no frame starts there
     */
    private int frameAt(long at, boolean confirm) throws IOException, InterruptedException {
        if (cache.readUpTo(at, frame, 0, 3) < 3) {
            return -1;
        }
        var length = Latm.frameLength(frame, 0, 3);
        if (length <= 0 || length > dataEnd - at) {
            return -1;
        }
        if (!confirm || dataEnd - at == length) {
            return length;
        }
        if (cache.readUpTo(at + length, probe, 0, 3) < 3) {
            return dataEnd == Long.MAX_VALUE ? length : -1;
        }
        return Latm.frameLength(probe, 0, 3) > 0 ? length : -1;
    }

    /**
     * Searches for a frame confirmed by its successor.
     *
     * @param from the first offset searched
     * @param limit the largest number of bytes searched
     * @return the offset, or {@code -1} when none is found
     */
    private long findFrame(long from, long limit) throws IOException, InterruptedException {
        for (var at = from; at < dataEnd && at - from < limit; at++) {
            if (frameAt(at, true) > 0) {
                return at;
            }
        }
        return -1;
    }

    /**
     * Reads the frame at {@link State#position} into {@link State#payloads}, resynchronizing past bytes that do not
     * start one.
     *
     * @return {@code false} at the end of the data
     */
    private boolean nextFrame() throws IOException, InterruptedException {
        state.payloads = NO_PAYLOADS;
        state.payloadIndex = 0;
        var length = frameAt(state.position, false);
        if (length < 0) {
            var found = findFrame(state.position + 1, MAX_LEADING);
            if (found < 0) {
                state.position = dataEnd;
                return false;
            }
            state.position = found;
            length = frameAt(state.position, false);
        }
        if (cache.readUpTo(state.position, frame, 0, length) < length) {
            state.position = dataEnd;
            return false;
        }
        state.position += length;
        calls.release(source, state.position);
        parse(length);
        return true;
    }

    /**
     * Parses the {@code AudioMuxElement} of the frame in {@link #frame}.
     *
     * @param length the frame length
     */
    private void parse(int length) {
        var bits = reader;
        bits.reset(frame, 3, length - 3);
        if (!bits.readFlag()) {
            var parsed = Latm.readStreamMuxConfig(bits);
            if (parsed == null || (state.config != null && parsed.codec() != state.config.codec())) {
                return;
            }
            if (state.reported != null && !Arrays.equals(parsed.audioSpecificConfig(), state.reported)) {
                state.pending = parsed;
            }
            state.config = parsed;
        } else if (state.config == null) {
            return;
        }
        var read = Latm.readPayloads(bits, state.config, length);
        if (read != null) {
            state.payloads = read;
        }
    }

    /**
     * Walks the frames of the data, counting the samples and indexing every sixteenth frame.
     *
     * @param first the offset of the first frame
     */
    private void walk(long first) throws IOException, InterruptedException {
        var walkIndex = new SeekIndex();
        configs.clear();
        state.position = first;
        state.config = null;
        state.reported = baseConfig;
        var time = 0L;
        var frames = 0L;
        var carried = 0L;
        while (true) {
            var at = state.position;
            var before = state.config;
            if (!nextFrame()) {
                break;
            }
            if (frames % 16 == 0) {
                walkIndex.add(time, at, configIndex(before), 0);
            }
            frames++;
            if (state.config == null) {
                continue;
            }
            configIndex(state.config);
            for (var unused = 0; unused < state.payloads.length; unused++) {
                var scaled = (long) state.config.frameSamples() * trackRate + carried;
                carried = scaled % state.config.coreRate();
                time += scaled / state.config.coreRate();
            }
        }
        state.index = walkIndex;
        state.walkedSamples = time;
    }

    /**
     * Returns the index of a configuration in {@link #configs}, adding it when it is new.
     *
     * @param value the configuration, or {@code null}
     * @return the index, or {@code -1} for {@code null}
     */
    private int configIndex(Latm.Config value) {
        if (value == null) {
            return -1;
        }
        for (var candidate = 0; candidate < configs.size(); candidate++) {
            var known = configs.get(candidate);
            if (Arrays.equals(known.audioSpecificConfig(), value.audioSpecificConfig())
                    && known.subframes() == value.subframes()) {
                return candidate;
            }
        }
        configs.add(value);
        return configs.size() - 1;
    }

    @Override
    public ContainerFormat format() {
        return format;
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
     * <p>Every raw data block is a key frame for this demuxer; the next packet is the one that holds the
     * sample presented at {@code micros}, with its exact timestamp.
     *
     * @throws IOException if reading the source fails
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    @Override
    public void seek(long micros) throws IOException, MediaException, InterruptedException {
        calls.seek(() -> seekTo(micros));
    }

    private void seekTo(long micros) throws IOException, InterruptedException {
        if (!isSeekable()) {
            throw new UnsupportedOperationException("a LOAS stream of unknown size cannot seek");
        }
        if (state.index == null) {
            walk(dataStart);
        }
        var target = micros <= 0 ? 0 : micros / 1_000_000 * trackRate + micros % 1_000_000 * trackRate / 1_000_000;
        var entry = state.index.size() == 0 ? -1 : Math.max(0, state.index.floor(target));
        if (entry < 0) {
            restart(dataEnd, state.walkedSamples, null);
        } else {
            var configured = state.index.state(entry);
            restart(state.index.offset(entry), state.index.timestamp(entry),
                    configured < 0 ? null : configs.get(configured));
        }
        state.skipBefore = target;
    }

    @Override
    public Packet read() throws IOException, MediaException, InterruptedException {
        return calls.call(this::nextPacket);
    }

    private Packet nextPacket() throws IOException, InterruptedException {
        while (true) {
            while (state.payloadIndex < state.payloads.length) {
                var payload = state.payloads[state.payloadIndex++];
                var scaled = (long) state.config.frameSamples() * trackRate + state.remainder;
                state.remainder = scaled % state.config.coreRate();
                var samples = scaled / state.config.coreRate();
                var time = state.timestamp;
                state.timestamp += samples;
                if (time + samples <= state.skipBefore) {
                    continue;
                }
                var sideData = PacketSideData.NONE;
                if (state.pending != null) {
                    var announced = state.pending.codec() != Codec.AAC ? track.toBuilder()
                            .codecConfig(state.pending.audioSpecificConfig())
                            .sampleRate(state.pending.coreRate())
                            .build() : AacExtensions.refine(track.toBuilder()
                            .codecConfig(state.pending.audioSpecificConfig())
                            .sampleRate(state.pending.coreRate())
                            .layout(AudioConfigs.aacLayout(state.pending.channels()))
                            .build(), payload);
                    sideData = PacketSideData.builder().newCodecConfig(announced.codecConfig().orElseThrow()).build();
                    state.reported = state.pending.audioSpecificConfig();
                    state.pending = null;
                }
                return new Packet(track.id(), payload, time, time, samples, KEY, sideData);
            }
            if (state.position >= dataEnd || !nextFrame()) {
                return null;
            }
        }
    }
}

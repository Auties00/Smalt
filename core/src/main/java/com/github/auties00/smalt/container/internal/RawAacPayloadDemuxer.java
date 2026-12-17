package com.github.auties00.smalt.container.internal;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.Speaker;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.codec.AudioConfigs;
import com.github.auties00.smalt.internal.header.AacRates;
import com.github.auties00.smalt.internal.io.ForwardOnlySource;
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

import java.io.EOFException;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads unframed AAC, raw data blocks back to back, optionally after an ADIF header: an ADIF file, or the
 * payload of a WAVE {@code data} chunk of an AAC format tag whose data is neither ADTS nor LOAS.
 *
 * <p>The blocks carry no lengths, so each one's end is found by walking its syntax with
 * {@link AacRawBlocks}; each block becomes one packet of one frame (1024 or 960 samples at the core
 * rate, the track's rate), timestamped in samples. The track's configuration is the
 * {@code AudioSpecificConfig} of the format's extra bytes, the one built from the ADIF header's first
 * program configuration, or, without either, a Low Complexity configuration built from the format's
 * rate and channel count; it is refined for HE-AAC from the first block, as players do. A block cut
 * short by the end of the data, and bytes after the last block that do not start one, end the stream.
 *
 * <p>When the data is at most {@value #MAX_WALK} bytes, a walk over the blocks at construction gives an
 * exact duration and indexes every sixteenth block for {@link #seek(long)}; a larger stream is walked on
 * its first seek, and its duration is left to the container that holds it (the {@code fact} chunk of a WAVE file),
 * or unknown.
 *
 * <p>Instances are not thread-safe.
 */
public final class RawAacPayloadDemuxer implements Demuxer {
    /**
     * The largest raw data block read, in bytes, above the 6144 bits per channel of ISO/IEC 14496-3 for the most
     * channels a program can have.
     */
    private static final int MAX_BLOCK = 1 << 16;

    /**
     * The largest data walked at construction for an exact duration and seek index.
     */
    public static final long MAX_WALK = 16L << 20;

    /**
     * The flags of a raw data block.
     */
    private static final Set<PacketFlag> KEY = Set.of(PacketFlag.KEY);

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
     * The offset of the first raw data block, after the ADIF header when there is one.
     */
    private final long firstBlock;

    /**
     * The walker of the blocks.
     */
    private final AacRawBlocks blocks;

    /**
     * The number of samples of a block at the core rate.
     */
    private final int frameLength;

    /**
     * The single audio track.
     */
    private final AudioTrack track;

    /**
     * The track list exposed by {@link #tracks()}.
     */
    private final List<Track> tracks;

    /**
     * The bytes read from the data, from {@link #bufferStart}.
     */
    private final byte[] buffer = new byte[2 * MAX_BLOCK];

    /**
     * The source offset of the first byte of {@link #buffer}.
     */
    private long bufferStart;

    /**
     * The number of valid bytes in {@link #buffer}.
     */
    private int bufferLength;

    /**
     * What changes while the demuxer reads.
     */
    private static final class State implements ReaderState<State> {
        /**
         * The offset where the data was found to end, at or before {@link #dataEnd}.
         */
        private long end;

        /**
         * The index of every sixteenth block, or {@code null} before the walk.
         */
        private SeekIndex index;

        /**
         * The number of samples the walk counted, or {@code -1}.
         */
        private long walkedSamples = -1;

        /**
         * The offset of the next block.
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

        @Override
        public void copyFrom(State from) {
            end = from.end;
            index = from.index;
            walkedSamples = from.walkedSamples;
            position = from.position;
            timestamp = from.timestamp;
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
     * Constructs a demuxer over the blocks of a range of a source.
     *
     * @param format the format {@link #format()} reports: of the file whose data the blocks are
     * @param source the input, not closed by this demuxer
     * @param dataStart the offset of the first byte of the data
     * @param dataEnd the offset of the end of the data, or {@code -1} when unknown
     * @param limits the resource bounds
     * @param config the {@code AudioSpecificConfig} the format declares, or {@code null} for none
     * @param sampleRate the rate the format declares
     * @param channels the channel count the format declares
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the data does not start with a valid raw data block or ADIF header
     * @throws MediaException.Unsupported.Feature if the object type has no raw data block element syntax
     * @throws MediaException.LimitExceeded if the channel count exceeds the limits
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public RawAacPayloadDemuxer(ContainerFormat format, MediaSource source, long dataStart, long dataEnd,
                                MediaLimits limits, byte[] config, int sampleRate, int channels) throws IOException,
            MediaException.Malformed, MediaException.Unsupported.Feature, MediaException.LimitExceeded,
            InterruptedException {
        this.format = format;
        this.source = source;
        this.dataStart = dataStart;
        this.dataEnd = dataEnd < 0 ? Long.MAX_VALUE : dataEnd;
        state.end = this.dataEnd;
        var available = fill(dataStart);
        var start = (int) (dataStart - bufferStart);
        var declaredChannels = 0;
        if (AacRawBlocks.isAdif(buffer, start, available)) {
            var adif = AacRawBlocks.readAdif(buffer, start, available);
            config = adif.audioSpecificConfig();
            declaredChannels = adif.channels();
            this.firstBlock = dataStart + adif.length();
        } else {
            this.firstBlock = dataStart;
            if (config == null) {
                config = synthesizedConfig(sampleRate, channels);
            }
        }
        var parsed = AudioConfigs.parseAac(config);
        if (!AacRawBlocks.supports(parsed.objectType())) {
            // TODO: an er_raw_data_block (object types 17, 19, 20, 23, 39) ends with extension payloads that fill
            //  its access unit, so its length comes from the transport; WAVE_FORMAT_MPEG_HEAAC defines its raw
            //  payload over raw_data_block only, and no specification delimits unframed error resilient blocks.
            throw new MediaException.Unsupported.Feature("aac raw object type " + parsed.objectType(),
                    "raw data blocks of AAC object type " + parsed.objectType() + " are not supported");
        }
        var coreRate = parsed.sampleRate();
        var samplingIndex = AacRates.index(coreRate);
        this.blocks = new AacRawBlocks(parsed.objectType(),
                samplingIndex >= 0 ? samplingIndex : AacRawBlocks.samplingIndexFor(coreRate), parsed.frameLength());
        this.frameLength = parsed.frameLength();
        var configuration = AacRawBlocks.equivalentConfiguration(config);
        var layout = AudioConfigs.aacLayout(configuration);
        var count = layout != null ? layout.channels() : Math.max(parsed.channels(), declaredChannels);
        if (layout == null && count > 0) {
            layout = new ChannelLayout(Collections.nCopies(count, Speaker.UNKNOWN));
        }
        if (count > 0) {
            LimitChecks.checkChannels(limits, count);
        }
        state.position = firstBlock;
        var first = nextBlock();
        if (first == null) {
            throw new MediaException.Malformed("raw AAC data without a complete raw data block");
        }
        var described = AudioTrack.builder()
                .codec(Codec.AAC)
                .timeBase(Rational.timeBaseOf(coreRate))
                .codecConfig(config)
                .sampleRate(coreRate)
                .layout(layout)
                .build();
        if (AacExtensions.mayRefine(described)) {
            described = AacExtensions.refine(described, first);
        }
        if (dataEnd >= 0 && dataEnd - dataStart <= MAX_WALK && ForwardOnlySource.isCheapToReach(source, dataEnd)) {
            walk();
            described = described.toBuilder().duration(state.walkedSamples).build();
        }
        this.track = described;
        this.tracks = List.of(track);
        restart(firstBlock, 0);
    }

    /**
     * Returns the {@code AudioSpecificConfig} of a Low Complexity stream of a rate and channel count.
     *
     * @param sampleRate the rate
     * @param channels the channel count
     * @return the configuration
     * @throws MediaException.Malformed if the rate or channel count names no configuration
     */
    private static byte[] synthesizedConfig(int sampleRate, int channels) throws MediaException.Malformed {
        var configuration = channels >= 1 && channels <= 6 ? channels : channels == 8 ? 7 : -1;
        if (configuration < 0 || sampleRate <= 0 || sampleRate > 0xFFFFFF) {
            throw new MediaException.Malformed("raw AAC of " + channels + " channels at " + sampleRate
                    + " Hz without an AudioSpecificConfig");
        }
        return AudioConfigs.audioSpecificConfig(AacRawBlocks.AOT_LC, sampleRate, configuration, 0, false);
    }

    /**
     * Makes the bytes from an offset available in {@link #buffer}, up to {@value #MAX_BLOCK} of them or the end of
     * the data.
     *
     * @param at the offset, at or after {@link #bufferStart} when the buffer is to be kept
     * @return the number of bytes available from {@code at}
     */
    private int fill(long at) throws IOException, InterruptedException {
        var held = bufferStart + bufferLength - at;
        if (at < bufferStart || held < 0) {
            bufferStart = at;
            bufferLength = 0;
            held = 0;
        }
        if (held >= MAX_BLOCK || bufferStart + bufferLength >= state.end) {
            return (int) Math.min(held, MAX_BLOCK);
        }
        var keep = (int) held;
        System.arraycopy(buffer, (int) (at - bufferStart), buffer, 0, keep);
        bufferStart = at;
        bufferLength = keep;
        while (bufferLength < buffer.length && bufferStart + bufferLength < state.end) {
            var want = (int) Math.min(buffer.length - bufferLength, state.end - (bufferStart + bufferLength));
            var read = source.read(bufferStart + bufferLength, buffer, bufferLength, want);
            if (read <= 0) {
                state.end = bufferStart + bufferLength;
                break;
            }
            bufferLength += read;
        }
        return Math.min(bufferLength, MAX_BLOCK);
    }

    /**
     * Measures the block at {@link State#position}, advancing past it.
     *
     * @return the length of the block, or {@code -1} at the end of the stream
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the block is invalid or longer than {@value #MAX_BLOCK} bytes
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    private int measure() throws IOException, MediaException.Malformed, InterruptedException {
        if (state.position >= state.end) {
            return -1;
        }
        var available = fill(state.position);
        var length = blocks.measure(buffer, (int) (state.position - bufferStart), available);
        if (length < 0) {
            if (state.position + available < state.end) {
                throw new MediaException.Malformed("AAC raw data block longer than " + MAX_BLOCK + " bytes");
            }
            state.position = state.end;
            return -1;
        }
        return length;
    }

    /**
     * Reads the block at {@link State#position}.
     *
     * @return the block, or {@code null} at the end of the stream
     */
    private byte[] nextBlock() throws IOException, MediaException.Malformed, InterruptedException {
        var length = measure();
        if (length < 0) {
            return null;
        }
        var offset = (int) (state.position - bufferStart);
        state.position += length;
        return Arrays.copyOfRange(buffer, offset, offset + length);
    }

    /**
     * Walks the blocks of the data, counting the samples and indexing every sixteenth block; a block that is not
     * valid ends the walk.
     */
    private void walk() throws IOException, InterruptedException {
        var walkIndex = new SeekIndex();
        state.position = firstBlock;
        var count = 0L;
        try {
            while (true) {
                var at = state.position;
                var length = measure();
                if (length < 0) {
                    break;
                }
                if (count % 16 == 0) {
                    walkIndex.add(count * frameLength, at, 0, 0);
                }
                state.position += length;
                count++;
            }
        } catch (MediaException.Malformed | EOFException exception) {
            state.position = state.end;
        }
        state.index = walkIndex;
        state.walkedSamples = count * frameLength;
    }

    /**
     * Positions the reader at a block.
     *
     * @param at the offset of the block
     * @param time its timestamp
     */
    private void restart(long at, long time) {
        state.position = at;
        state.timestamp = time;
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
            throw new UnsupportedOperationException("raw AAC of unknown size cannot seek");
        }
        if (state.index == null) {
            walk();
        }
        // the time base counts samples of the core rate, which an HE-AAC refinement does not change
        var rate = track.timeBase().denominator();
        var target = micros <= 0 ? 0 : micros / 1_000_000 * rate + micros % 1_000_000 * rate / 1_000_000;
        var entry = state.index.size() == 0 ? -1 : Math.max(0, state.index.floor(target));
        if (entry < 0) {
            restart(state.end, state.walkedSamples);
        } else {
            restart(state.index.offset(entry), state.index.timestamp(entry));
        }
        state.skipBefore = target;
    }

    @Override
    public Packet read() throws IOException, MediaException, InterruptedException {
        return calls.call(this::nextPacket);
    }

    private Packet nextPacket() throws IOException, MediaException.Malformed, InterruptedException {
        while (true) {
            var block = nextBlock();
            if (block == null) {
                return null;
            }
            calls.release(source, state.position);
            var time = state.timestamp;
            state.timestamp += frameLength;
            if (time + frameLength <= state.skipBefore) {
                continue;
            }
            return new Packet(track.id(), block, time, time, frameLength, KEY, PacketSideData.NONE);
        }
    }
}

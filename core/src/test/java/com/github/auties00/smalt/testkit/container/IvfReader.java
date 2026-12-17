package com.github.auties00.smalt.testkit.container;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.container.internal.SeekTimes;
import com.github.auties00.smalt.internal.io.ReaderCalls;
import com.github.auties00.smalt.internal.io.ReaderState;
import com.github.auties00.smalt.internal.io.SourceReader;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.VideoTrack;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Reads IVF files, the frames of VP8, VP9 and AV1 streams with a 32-byte file header and a 12-byte header per frame,
 * as the conformance vectors of libvpx and libaom store them. Smalt reads no IVF file: this test-only demuxer feeds
 * the packets of those vectors to the tests of the containers and codecs that carry them.
 */
public final class IvfReader implements Demuxer {
    /**
     * The size of the file header.
     */
    private static final int HEADER_SIZE = 32;

    /**
     * The size of a frame header.
     */
    private static final int FRAME_HEADER_SIZE = 12;

    /**
     * The resource limits.
     */
    private final MediaLimits limits;

    /**
     * The reader positioned at the next frame header.
     */
    private final SourceReader<IOException, InterruptedException> reader;

    /**
     * The video track.
     */
    private final VideoTrack track;

    /**
     * The track list.
     */
    private final List<Track> tracks;

    /**
     * What changes while the demuxer reads.
     */
    private static final class State implements ReaderState<State> {
        /**
         * Whether the end of the stream was reached.
         */
        private boolean finished;

        @Override
        public void copyFrom(State from) {
            finished = from.finished;
        }
    }

    /**
     * Runs the calls of this demuxer, which an interrupt leaves as it was.
     */
    private final ReaderCalls<State> calls;

    /**
     * The state {@link #calls} saves.
     */
    private final State state;

    /**
     * The offset of the first frame header.
     */
    private long firstFrame;

    /**
     * The frame count of the file header.
     */
    private long declaredFrames;

    /**
     * The offsets of the frame headers, filled on the first seek, or {@code null}.
     */
    private long[] frameOffsets;

    /**
     * The timestamps matching {@link #frameOffsets}.
     */
    private long[] frameTimes;

    /**
     * Whether each frame of {@link #frameOffsets} is a key frame.
     */
    private boolean[] frameKeys;

    /**
     * The number of frames indexed.
     */
    private int frameCount;

    /**
     * Constructs a demuxer over {@code source} with {@link DemuxerOptions#defaults()}.
     *
     * @param source the input, not closed by this demuxer
     * @throws MediaException.Malformed if the input is not an IVF file
     * @throws IOException if reading fails
     */
    public IvfReader(MediaSource source) throws IOException, MediaException.Malformed, InterruptedException {
        this(source, DemuxerOptions.defaults());
    }

    /**
     * Constructs a demuxer over {@code source} that enforces the limits of {@code options}.
     *
     * @param source the input, not closed by this demuxer
     * @param options the demuxing options
     * @throws MediaException.Malformed if the input is not an IVF file
     * @throws IOException if reading fails
     */
    public IvfReader(MediaSource source, DemuxerOptions options) throws IOException, MediaException.Malformed,
            InterruptedException {
        this(source, options.limits());
    }

    private IvfReader(MediaSource source, MediaLimits limits) throws IOException, MediaException.Malformed,
            InterruptedException {
        Objects.requireNonNull(source, "source");
        this.limits = Objects.requireNonNull(limits, "limits");
        try {
            this.reader = SourceReader.of(source, 64 * 1024);
            this.calls = new ReaderCalls<>(State::new, reader);
            this.state = calls.state();
            if (reader.remaining(HEADER_SIZE) < HEADER_SIZE) {
                throw new MediaException.Malformed("truncated IVF header");
            }
            var magic = reader.fourCc();
            if (magic != fourCc("DKIF")) {
                throw new MediaException.Malformed("not an IVF file");
            }
            reader.u16le();
            var headerSize = reader.u16le();
            var codecTag = reader.fourCc();
            var width = reader.u16le();
            var height = reader.u16le();
            var rate = reader.u32le();
            var scale = reader.u32le();
            var frames = reader.u32le();
            reader.u32le();
            if (headerSize > HEADER_SIZE) {
                reader.skip(headerSize - HEADER_SIZE);
            }
            Codec codec;
            if (codecTag == fourCc("AV01")) {
                codec = Codec.AV1;
            } else if (codecTag == fourCc("VP90")) {
                codec = Codec.VP9;
            } else if (codecTag == fourCc("VP80")) {
                codec = Codec.VP8;
            } else {
                codec = Codec.UNKNOWN_VIDEO;
            }
            var timeBase = rate > 0 && scale > 0 ? new Rational(scale, rate) : new Rational(1, 1000);
            var firstFrame = reader.position();
            var step = rate > 1000L * scale ? firstStep() : 1;
            reader.seek(firstFrame);
            Optional<Rational> frameRate = rate > 0 && scale > 0
                    ? Optional.of(new Rational(rate, (long) scale * step))
                    : Optional.empty();
            this.track = VideoTrack.builder().codec(codec).timeBase(timeBase).width(width).height(height)
                    .frameRate(frameRate.orElse(null))
                    .build();
            this.tracks = List.of(track);
            if (frames < 0) {
                throw new MediaException.Malformed("invalid IVF frame count");
            }
            this.firstFrame = firstFrame;
            this.declaredFrames = frames;
        } catch (RuntimeException exception) {
            throw new MediaException.Malformed("invalid IVF file", exception);
        }
    }

    /**
     * Reads the timestamps of the first two frame headers from the reader's position and returns
     * their difference.
     *
     * @return the step, in time base units, or 1 when the file has fewer than two frames or their
     * timestamps do not increase
     */
    private long firstStep() throws IOException, MediaException.Malformed, InterruptedException {
        if (reader.remaining(FRAME_HEADER_SIZE) < FRAME_HEADER_SIZE) {
            return 1;
        }
        var size = reader.u32le();
        var first = reader.u64le();
        if (reader.remaining(size + FRAME_HEADER_SIZE) < size + FRAME_HEADER_SIZE) {
            return 1;
        }
        reader.skip(size);
        reader.u32le();
        var second = reader.u64le();
        var step = second - first;
        return step > 0 && step <= Integer.MAX_VALUE ? step : 1;
    }

    /**
     * Returns the big-endian integer value of a FourCC, as {@link SourceReader#fourCc()} reads it.
     *
     * @param tag the four characters
     * @return the value
     */
    private static int fourCc(String tag) {
        return (tag.charAt(0) << 24) | (tag.charAt(1) << 16) | (tag.charAt(2) << 8) | tag.charAt(3);
    }

    /**
     * Returns whether a stream starts with the IVF signature.
     *
     * @param header the first bytes of the stream
     * @return {@code true} for an IVF file
     */
    public static boolean matches(byte[] header) {
        return header.length >= 4 && header[0] == 'D' && header[1] == 'K' && header[2] == 'I' && header[3] == 'F';
    }

    @Override
    public ContainerFormat format() {
        return ContainerFormat.OTHER;
    }

    @Override
    public String formatName() {
        return "ivf";
    }

    @Override
    public List<Track> tracks() {
        return tracks;
    }

    @Override
    public Map<String, String> metadata() {
        return Map.of();
    }

    /**
     * {@inheritDoc}
     *
     * <p>The duration is the frame count of the file header times the frame period the header's
     * rate and scale give, which assumes a constant frame rate.
     *
     * @return the duration in microseconds, or {@code -1} when the header declares no frame count
     *         or rate
     */
    @Override
    public long durationMicros() {
        if (declaredFrames <= 0 || track.frameRate().isEmpty()) {
            return -1;
        }
        var rate = track.frameRate().get();
        return Math.round(declaredFrames * 1_000_000.0 * rate.denominator() / rate.numerator());
    }

    /**
     * {@inheritDoc}
     *
     * @return {@code true}: the frame headers are indexed on the first seek
     */
    @Override
    public boolean isSeekable() {
        return true;
    }

    /**
     * {@inheritDoc}
     *
     * <p>The first seek walks every frame header, reading the start of each frame to tell key
     * frames apart, and keeps the offsets, timestamps and key frame flags; the demuxer then moves
     * to the last key frame whose timestamp is at or before the target. A target after the last
     * frame's timestamp plus the last frame interval ends the input.
     */
    @Override
    public void seek(long micros) throws IOException, MediaException, InterruptedException {
        calls.seek(() -> seekTo(micros));
    }

    private void seekTo(long micros) throws IOException, MediaException.Malformed, MediaException.LimitExceeded,
            InterruptedException {
        try {
            if (frameOffsets == null) {
                indexFrames();
            }
            var target = SeekTimes.floor(micros, track.timeBase());
            if (frameCount == 0) {
                state.finished = true;
                return;
            }
            var last = frameTimes[frameCount - 1];
            var interval = frameCount > 1 ? Math.max(1, last - frameTimes[frameCount - 2]) : 1;
            if (target >= last + interval) {
                state.finished = true;
                return;
            }
            var chosen = -1;
            for (var index = 0; index < frameCount; index++) {
                if (frameTimes[index] > target) {
                    break;
                }
                if (frameKeys[index]) {
                    chosen = index;
                }
            }
            if (chosen < 0) {
                chosen = 0;
                while (chosen < frameCount - 1 && !frameKeys[chosen]) {
                    chosen++;
                }
            }
            reader.seek(frameOffsets[chosen]);
            state.finished = false;
        } catch (RuntimeException exception) {
            throw new MediaException.Malformed("invalid IVF frame", exception);
        }
    }

    /**
     * Walks the frame headers from the first frame and records every frame.
     */
    private void indexFrames() throws IOException, MediaException.Malformed, MediaException.LimitExceeded,
            InterruptedException {
        var scan = SourceReader.of(reader.source(), 64 * 1024);
        scan.seek(firstFrame);
        var offsets = new long[256];
        var times = new long[256];
        var keys = new boolean[256];
        var count = 0;
        var probe = new byte[64];
        while (scan.remaining(FRAME_HEADER_SIZE) >= FRAME_HEADER_SIZE) {
            var start = scan.position();
            var size = scan.u32le();
            var pts = scan.u64le();
            if (size > scan.remaining(size)) {
                break;
            }
            LimitChecks.checkFrames(limits, count + 1L);
            var head = (int) Math.min(size, track.codec() == Codec.AV1 ? Math.min(size, 1 << 16) : probe.length);
            var bytes = head <= probe.length ? probe : new byte[head];
            scan.readFully(bytes, 0, head);
            var keyframe = keyframe(track.codec(), head == bytes.length ? bytes : java.util.Arrays.copyOf(bytes, head));
            scan.seek(scan.position() + (size - head));
            if (count == offsets.length) {
                offsets = java.util.Arrays.copyOf(offsets, count * 2);
                times = java.util.Arrays.copyOf(times, count * 2);
                keys = java.util.Arrays.copyOf(keys, count * 2);
            }
            offsets[count] = start;
            times[count] = pts;
            keys[count] = keyframe;
            count++;
        }
        frameOffsets = offsets;
        frameTimes = times;
        frameKeys = keys;
        frameCount = count;
    }

    @Override
    public Packet read() throws IOException, MediaException, InterruptedException {
        return calls.call(this::readNext);
    }

    private Packet readNext() throws IOException, MediaException.Malformed, MediaException.LimitExceeded,
            InterruptedException {
        try {
            if (state.finished || reader.remaining(FRAME_HEADER_SIZE) < FRAME_HEADER_SIZE) {
                state.finished = true;
                return null;
            }
            var size = reader.u32le();
            var pts = reader.u64le();
            if (size > Integer.MAX_VALUE - 16 || size > reader.remaining(size)) {
                state.finished = true;
                return null;
            }
            LimitChecks.checkAllocation(limits, size);
            var data = new byte[(int) size];
            reader.readFully(data, 0, data.length);
            calls.release(reader.source(), reader.position());
            return new Packet(track.id(), data, pts, pts, Packet.UNKNOWN_DURATION, keyframe(track.codec(), data));
        } catch (RuntimeException exception) {
            throw new MediaException.Malformed("invalid IVF frame", exception);
        }
    }

    /**
     * Returns whether a frame's data starts a key frame.
     *
     * @param codec the codec of the stream
     * @param data  the frame data
     * @return {@code true} for a key frame
     */
    private static boolean keyframe(Codec codec, byte[] data) {
        if (data.length == 0) {
            return false;
        }
        return switch (codec) {
            case VP8 -> (data[0] & 1) == 0;
            case VP9 -> vp9Keyframe(data[0] & 0xFF);
            case AV1 -> av1HasSequenceHeader(data);
            default -> false;
        };
    }

    /**
     * Returns whether the first byte of a VP9 frame starts a key frame.
     *
     * @param b the first byte
     * @return {@code true} for a key frame
     */
    private static boolean vp9Keyframe(int b) {
        if ((b >> 6) != 2) {
            return false;
        }
        var profile = ((b >> 5) & 1) | ((b >> 3) & 2);
        var showExistingBit = profile == 3 ? 2 : 3;
        if (((b >> showExistingBit) & 1) != 0) {
            return false;
        }
        return ((b >> (showExistingBit - 1)) & 1) == 0;
    }

    /**
     * Returns whether an AV1 temporal unit carries a sequence header OBU, in the format of Annex B
     * when it is a well-formed length-delimited unit (every size field consistent with the unit's
     * length), in the low-overhead format otherwise.
     *
     * @param data the temporal unit
     * @return {@code true} when one of its OBUs is a sequence header
     */
    private static boolean av1HasSequenceHeader(byte[] data) {
        var annexB = annexBSequenceHeader(data);
        return annexB < 0 ? lowOverheadSequenceHeader(data) : annexB == 1;
    }

    /**
     * Returns whether a temporal unit of low-overhead OBUs carries a sequence header OBU.
     *
     * @param data the temporal unit
     * @return {@code true} when one of its OBUs is a sequence header
     */
    private static boolean lowOverheadSequenceHeader(byte[] data) {
        var pos = 0;
        while (pos < data.length) {
            var header = data[pos] & 0xFF;
            var type = (header >> 3) & 15;
            var extension = (header & 4) != 0;
            var hasSize = (header & 2) != 0;
            if (type == 1) {
                return true;
            }
            pos += extension ? 2 : 1;
            if (!hasSize) {
                return false;
            }
            long size = 0;
            for (var shift = 0; pos < data.length && shift < 56; shift += 7) {
                var b = data[pos++] & 0xFF;
                size |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) {
                    break;
                }
            }
            if (size > data.length - pos) {
                return false;
            }
            pos += (int) size;
        }
        return false;
    }

    /**
     * Returns whether a length-delimited temporal unit ({@code temporal_unit_size}, then frame units
     * of OBUs, each preceded by its size) carries a sequence header OBU; data whose size fields do not
     * add up to its length is not such a unit.
     *
     * @param data the temporal unit
     * @return 1 when the data is a length-delimited unit with a sequence header OBU, 0 when it is one
     * without, or -1 when it is not such a unit
     */
    private static int annexBSequenceHeader(byte[] data) {
        var field = leb128(data, 0, data.length);
        if (field < 0 || field >>> 4 != data.length - (field & 15)) {
            return -1;
        }
        var found = false;
        var pos = (int) (field & 15);
        while (pos < data.length) {
            field = leb128(data, pos, data.length);
            if (field < 0) {
                return -1;
            }
            pos += (int) (field & 15);
            if (field >>> 4 > data.length - pos) {
                return -1;
            }
            var frameEnd = pos + (int) (field >>> 4);
            while (pos < frameEnd) {
                field = leb128(data, pos, frameEnd);
                if (field < 0) {
                    return -1;
                }
                pos += (int) (field & 15);
                if (field >>> 4 == 0 || field >>> 4 > frameEnd - pos) {
                    return -1;
                }
                found |= ((data[pos] >> 3) & 15) == 1;
                pos += (int) (field >>> 4);
            }
        }
        return found ? 1 : 0;
    }

    /**
     * Reads a {@code leb128()} value of at most 8 bytes.
     *
     * @param data the buffer
     * @param pos the first byte of the value
     * @param end the end of the readable bytes
     * @return the value shifted left by 4 bits with the number of bytes it took in the low 4 bits, or
     * {@code -1} when it runs past {@code end} or past 8 bytes
     */
    private static long leb128(byte[] data, int pos, int end) {
        long value = 0;
        for (var i = 0; i < 8 && pos + i < end; i++) {
            var b = data[pos + i] & 0xFF;
            value |= (long) (b & 0x7F) << (7 * i);
            if ((b & 0x80) == 0) {
                return value << 4 | (i + 1);
            }
        }
        return -1;
    }
}

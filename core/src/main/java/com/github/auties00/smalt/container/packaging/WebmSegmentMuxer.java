package com.github.auties00.smalt.container.packaging;

import com.github.auties00.smalt.container.Muxer;
import com.github.auties00.smalt.container.internal.MuxerCheckpoints;
import com.github.auties00.smalt.container.matroska.MatroskaMuxer;
import com.github.auties00.smalt.container.matroska.MatroskaMuxerOptions;
import com.github.auties00.smalt.container.matroska.WebmEncryption;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.io.CallOutput;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.internal.task.Uninterruptible;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.VideoTrack;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Writes the WebM segments of one track for DASH, as the WebM Project's DASH guidelines lay them out: an
 * initialization segment holding the EBML header and the segment, of unknown size, up to its first cluster
 * ({@code SeekHead}, {@code Info}, {@code Tracks}, and the tags), then media segments of whole clusters, each
 * opening with a key frame. A segment ends before the first key frame (any frame of audio) that starts at least the
 * segment duration after it. The clusters are written by a {@link MatroskaMuxer} in WebM mode, cut with
 * {@link MatroskaMuxer#startCluster()}, at the millisecond timestamp scale.
 *
 * <p>When the stream is one indexed file, the {@code Cues} element written after its last segment holds one cue
 * point per segment, at the cluster it opens with, so that the {@code SegmentBase} of the DASH manifest names it as
 * the file's index (the WebM on-demand profile).
 *
 * <p>The Matroska muxer writes to memory, shielded from interrupts; each segment file is a step of the muxer's
 * output, written again whole when it is interrupted, and an interrupted {@link #finish()} takes back the Matroska
 * muxer too.
 *
 * <p>Instances are not thread-safe.
 */
final class WebmSegmentMuxer implements Muxer {
    static {
        // a segment muxer of a package is never driven by a writer that holds its output
        MuxerCheckpoints.register(WebmSegmentMuxer.class, (muxer, hold) -> hold ? null : ((WebmSegmentMuxer) muxer).checkpoint()::run);
    }

    /**
     * The ticks per second of the timestamps of the clusters: the default timestamp scale of a millisecond.
     */
    static final long TIMESCALE = 1000;

    /**
     * The longest cluster within a segment: about the most a cluster's 16-bit relative block timestamps reach at
     * the millisecond scale, so that segments of up to that length are one cluster.
     */
    private static final long MAX_CLUSTER_MICROS = 30_000_000;

    /**
     * The identifier of the {@code Cues} element.
     */
    private static final int CUES = 0x1C53BB6B;

    private static final int CUE_POINT = 0xBB;
    private static final int CUE_TIME = 0xB3;
    private static final int CUE_TRACK_POSITIONS = 0xB7;
    private static final int CUE_TRACK = 0xF7;
    private static final int CUE_CLUSTER_POSITION = 0xF1;

    private final SegmentedStream stream;
    private final long segmentMicros;
    private final boolean indexed;

    /**
     * Carries the segment files as steps; it never writes to its sink.
     */
    private final CallOutput output = new CallOutput(MediaSink.memory());

    /**
     * The bytes the Matroska muxer wrote since the last cut.
     */
    private final Pending pending = new Pending();

    private final MatroskaMuxer muxer;

    /**
     * The packet {@link #writeInner} writes.
     */
    private Packet current;

    /**
     * Writes {@link #current} to the Matroska muxer; kept, so that a packet allocates nothing.
     */
    private final ParallelBands.InterruptibleAction<Exception> writeInner = () -> muxer().writePacket(current);

    /**
     * The start of each segment written, in milliseconds, and its offset from the segment data of the file.
     */
    private final List<long[]> cuePoints = new ArrayList<>();

    private Track track;
    private boolean video;

    /**
     * Whether a segment has frames that are not written yet.
     */
    private boolean open;

    private int sequence;
    private long segmentStart;
    private long segmentEnd;

    /**
     * The size of the initialization segment: the offset of the segment data's first cluster, less the segment
     * header.
     */
    private long headerSize;

    /**
     * The offset of the segment data in the file: the size of the EBML header and the segment's element header.
     */
    private long segmentData = -1;

    /**
     * The bytes of media segments written, from the end of the initialization segment.
     */
    private long written;

    /**
     * The duration of the last packet, in microseconds, which a packet of unknown duration lasts too.
     */
    private long lastDuration;

    private boolean finished;

    /**
     * Constructs a muxer.
     *
     * @param stream the stream whose segments it writes
     * @param segmentMicros the shortest segment, in microseconds
     * @param indexed whether the stream is one file that ends with {@code Cues}
     * @param encryption the WebM encryption of the frames, or {@code null} for clear frames
     */
    WebmSegmentMuxer(SegmentedStream stream, long segmentMicros, boolean indexed, WebmEncryption encryption) {
        this.stream = Objects.requireNonNull(stream, "stream");
        this.segmentMicros = segmentMicros;
        this.indexed = indexed;
        var options = MatroskaMuxerOptions.webm().toBuilder().maxClusterMicros(MAX_CLUSTER_MICROS).cues(false);
        if (encryption != null) {
            options.encryption(encryption);
        }
        this.muxer = new MatroskaMuxer(pending, options.build());
    }

    private MatroskaMuxer muxer() {
        return muxer;
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException if WebM cannot carry the track
     * @throws IllegalStateException if a track was already declared
     */
    @Override
    public void addTrack(Track track) throws MediaException.Malformed, MediaException.Unsupported {
        Objects.requireNonNull(track, "track");
        if (this.track != null) {
            throw new IllegalStateException("a WebM segment stream carries one track");
        }
        muxer.addTrack(track);
        this.track = track;
        this.video = track instanceof VideoTrack;
    }

    @Override
    public boolean supportsTags() {
        return muxer.supportsTags();
    }

    @Override
    public void setTags(MediaTags tags) throws MediaException.Unsupported, MediaException.CapacityExceeded {
        muxer.setTags(tags);
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException if the packet belongs to another track, has no timestamp, or the Matroska
     * muxer rejects it
     * @throws IllegalStateException if no track was declared or the muxer is finished
     * @throws IOException if writing the sink fails
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    @Override
    public void writePacket(Packet packet) throws IOException, MediaException.Malformed, MediaException.Unsupported,
            MediaException.CapacityExceeded, InterruptedException {
        output.begin();
        try {
            put(packet);
        } finally {
            output.end();
        }
    }

    private void put(Packet packet) throws IOException, MediaException.Malformed, MediaException.Unsupported,
            MediaException.CapacityExceeded {
        Objects.requireNonNull(packet, "packet");
        if (finished) {
            throw new IllegalStateException("the muxer is finished");
        }
        if (track == null) {
            throw new IllegalStateException("no track was declared");
        }
        var time = packet.pts() != Packet.NO_TIMESTAMP ? packet.pts() : packet.dts();
        if (time == Packet.NO_TIMESTAMP) {
            throw new IllegalArgumentException("a WebM segment frame needs a timestamp");
        }
        var micros = track.timeBase().toMicros(time);
        if (open && (!video || packet.keyframe()) && micros - segmentStart >= segmentMicros) {
            cut(micros);
        }
        if (!open) {
            open = true;
            segmentStart = micros;
            segmentEnd = micros;
        }
        current = packet;
        try {
            Uninterruptible.run(writeInner);
        } catch (MediaException.Malformed | MediaException.Unsupported | MediaException.CapacityExceeded
                 | RuntimeException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new AssertionError("a Matroska muxer writing to memory failed", exception);
        } finally {
            current = null;
        }
        if (segmentData < 0) {
            // the first packet writes the header, which describes the track from it, and starts a cluster that is
            // written when it ends
            writeInit(null);
        }
        if (packet.duration() > 0) {
            lastDuration = track.timeBase().toMicros(packet.duration());
        }
        segmentEnd = Math.max(segmentEnd, micros + lastDuration);
    }

    /**
     * Ends the open segment, so that the next packet starts a new one, as a period boundary asks.
     */
    void startSegment() throws IOException, MediaException.Malformed, InterruptedException {
        output.begin();
        try {
            if (open) {
                cut(segmentEnd);
            }
        } finally {
            output.end();
        }
    }

    /**
     * Writes the initialization segment: the bytes the Matroska muxer wrote before its first cluster.
     */
    private void writeInit(byte[][] index) throws IOException {
        var header = pending.take();
        segmentData = segmentDataOffset(header);
        headerSize = header.length;
        output.step(() -> {
            try (var sink = index == null ? stream.openInit() : stream.openInit(index)) {
                sink.write(ByteBuffer.wrap(header));
                sink.finish();
            }
        });
    }

    /**
     * Cuts the cluster of the Matroska muxer, shielded from interrupts: it writes to memory.
     */
    private void startCluster() throws MediaException.Malformed {
        try {
            Uninterruptible.run(muxer::startCluster);
        } catch (MediaException.Malformed | RuntimeException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new AssertionError("a Matroska muxer writing to memory failed", exception);
        }
    }

    /**
     * Returns the offset of the segment data in a header: past the EBML header element and the identifier and
     * size of the segment element.
     *
     * @param header the header the Matroska muxer wrote
     * @return the offset
     * @throws IllegalStateException if the header does not open with those elements
     */
    private static long segmentDataOffset(byte[] header) {
        var position = 4;
        var ebmlSize = vintLength(header, position);
        var size = 0L;
        for (var index = 0; index < ebmlSize; index++) {
            size = size << 8 | header[position + index] & 0xFF;
        }
        size &= (1L << (7 * ebmlSize)) - 1;
        position += ebmlSize + (int) size;
        if (position + 4 >= header.length || (header[position] & 0xFF) != 0x18 || (header[position + 1] & 0xFF) != 0x53
                || (header[position + 2] & 0xFF) != 0x80 || (header[position + 3] & 0xFF) != 0x67) {
            throw new IllegalStateException("the WebM header does not hold the segment element");
        }
        position += 4;
        return position + vintLength(header, position);
    }

    /**
     * Returns the length of an EBML variable-length integer.
     *
     * @param data the bytes
     * @param offset the index of its first byte
     * @return its length, 1 to 8 bytes
     */
    private static int vintLength(byte[] data, int offset) {
        var first = data[offset] & 0xFF;
        if (first == 0) {
            throw new IllegalStateException("an EBML size of more than eight bytes");
        }
        return Integer.numberOfLeadingZeros(first) - 23;
    }

    /**
     * Writes the open segment: the clusters of the frames written since the last cut.
     *
     * @param end the time the segment lasts until, in microseconds
     */
    private void cut(long end) throws IOException, MediaException.Malformed {
        startCluster();
        writeSegment(Math.max(end, segmentStart), null);
    }

    /**
     * Writes the bytes of the open segment to its sink.
     *
     * @param end the time the segment lasts until, in microseconds
     * @param index holds the index of the single file that follows the segment, or {@code null}
     */
    private void writeSegment(long end, byte[][] index) throws IOException {
        var bytes = pending.take();
        open = false;
        cuePoints.add(new long[]{Math.floorDiv(segmentStart, 1000), headerSize - segmentData + written});
        written += bytes.length;
        var number = ++sequence;
        var start = segmentStart;
        var duration = end - segmentStart;
        output.step(() -> {
            try (var sink = index == null ? stream.openSegment(number, start, duration, true)
                    : stream.openLastSegment(number, start, duration, index)) {
                sink.write(ByteBuffer.wrap(bytes));
                sink.finish();
            }
        });
    }

    /**
     * {@inheritDoc}
     *
     * <p>Writes the last segment and, for an indexed file, its {@code Cues}.
     *
     * @throws IllegalStateException if the muxer is already finished
     * @throws IOException if writing the sink fails
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    @Override
    public void finish() throws IOException, MediaException.Malformed, MediaException.LimitExceeded,
            MediaException.CapacityExceeded, InterruptedException {
        output.<MediaException.Malformed, MediaException.LimitExceeded, MediaException.CapacityExceeded>finish(
                this::complete, undoFinish());
    }

    /**
     * Records the state of the muxer between two of its calls, for a package whose finish is taken back.
     *
     * @return puts the muxer back to this time; the segments it wrote since are the caller's to take back
     */
    private Runnable checkpoint() {
        var fields = undoFinish();
        var position = output.checkpoint();
        var current = this.current;
        var track = this.track;
        var video = this.video;
        var segmentStart = this.segmentStart;
        var segmentEnd = this.segmentEnd;
        var lastDuration = this.lastDuration;
        return () -> {
            fields.run();
            position.run();
            this.current = current;
            this.track = track;
            this.video = video;
            this.segmentStart = segmentStart;
            this.segmentEnd = segmentEnd;
            this.lastDuration = lastDuration;
        };
    }

    /**
     * Records what {@link #finish()} changes: the segments it writes again are replaced in the stream when they are
     * opened again.
     *
     * @return puts it back
     */
    private Runnable undoFinish() {
        var finished = this.finished;
        var open = this.open;
        var sequence = this.sequence;
        var headerSize = this.headerSize;
        var segmentData = this.segmentData;
        var written = this.written;
        var cueCount = cuePoints.size();
        var held = pending.save();
        var inner = finished ? null : MuxerCheckpoints.checkpoint(muxer);
        return () -> {
            this.finished = finished;
            this.open = open;
            this.sequence = sequence;
            this.headerSize = headerSize;
            this.segmentData = segmentData;
            this.written = written;
            cuePoints.subList(cueCount, cuePoints.size()).clear();
            pending.restore(held);
            if (inner != null) {
                inner.restore();
            }
        };
    }

    private void complete() throws IOException, MediaException.Malformed, MediaException.LimitExceeded,
            MediaException.CapacityExceeded {
        if (finished) {
            throw new IllegalStateException("the muxer is already finished");
        }
        finished = true;
        // the cues follow the last file of the finish in the same write, so that a file that cannot seek never takes
        // back a completed segment
        var index = indexed ? new byte[1][] : null;
        var carried = false;
        if (segmentData < 0) {
            startCluster();
            writeInit(index);
            carried = true;
        }
        try {
            Uninterruptible.run(muxer::finish);
        } catch (MediaException.Malformed | MediaException.LimitExceeded | MediaException.CapacityExceeded
                 | RuntimeException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new AssertionError("a Matroska muxer writing to memory failed", exception);
        }
        if (open) {
            writeSegment(segmentEnd, carried ? null : index);
            carried = true;
        }
        if (indexed) {
            index[0] = cues();
            if (!carried) {
                writeCues(index[0]);
            }
        }
    }

    /**
     * Returns the {@code Cues} of the segments.
     *
     * @return the element
     */
    private byte[] cues() {
        var points = new ByteArrayOutputStream();
        for (var point : cuePoints) {
            var positions = new ByteArrayOutputStream();
            element(positions, CUE_TRACK, unsigned(1));
            element(positions, CUE_CLUSTER_POSITION, unsigned(point[1]));
            var cue = new ByteArrayOutputStream();
            element(cue, CUE_TIME, unsigned(Math.max(0, point[0])));
            element(cue, CUE_TRACK_POSITIONS, positions.toByteArray());
            element(points, CUE_POINT, cue.toByteArray());
        }
        var element = new ByteArrayOutputStream();
        element(element, CUES, points.toByteArray());
        return element.toByteArray();
    }

    /**
     * Appends the {@code Cues} of the segments to the stream's file and records them as its index.
     *
     * @param cues the element
     */
    private void writeCues(byte[] cues) throws IOException {
        output.step(() -> {
            // the offset follows the segments written before, which a step taken back writes again
            var offset = stream.singleSize();
            try (var sink = stream.openTrailer()) {
                sink.write(ByteBuffer.wrap(cues));
                sink.finish();
            }
            stream.cues(offset, cues.length);
        });
    }

    /**
     * Writes an EBML element.
     *
     * @param out the bytes being written
     * @param id the element identifier, with its length marker
     * @param body the element data
     */
    private static void element(ByteArrayOutputStream out, int id, byte[] body) {
        var idLength = id > 0xFFFFFF ? 4 : id > 0xFFFF ? 3 : id > 0xFF ? 2 : 1;
        for (var index = idLength - 1; index >= 0; index--) {
            out.write(id >>> (8 * index));
        }
        // an 8-byte size: 0x01 then seven bytes
        out.write(1);
        for (var index = 6; index >= 0; index--) {
            out.write((int) ((long) body.length >>> (8 * index)));
        }
        out.writeBytes(body);
    }

    /**
     * Returns the shortest big-endian bytes of an unsigned integer, at least one.
     *
     * @param value the unsigned integer
     * @return the bytes
     */
    private static byte[] unsigned(long value) {
        var length = Math.max(1, (64 - Long.numberOfLeadingZeros(value) + 7) / 8);
        var bytes = new byte[length];
        for (var index = 0; index < length; index++) {
            bytes[length - 1 - index] = (byte) (value >>> (8 * index));
        }
        return bytes;
    }

    @Override
    public void close() {
        finished = true;
        output.close();
        muxer.close();
    }

    /**
     * The sink of the Matroska muxer: bytes in memory that the segments take, which never waits and never answers an
     * interrupt. It cannot seek, so the muxer writes each cluster whole when it ends.
     */
    private static final class Pending implements MediaSink {
        private byte[] bytes = new byte[8192];

        /**
         * The number of bytes held.
         */
        private int size;

        /**
         * The number of bytes written since the sink was created: its position.
         */
        private long total;

        @Override
        public long position() {
            return total;
        }

        /**
         * {@inheritDoc}
         *
         * @throws UnsupportedOperationException if {@code position} is not the current position
         */
        @Override
        public void position(long position) {
            if (position != total) {
                throw new UnsupportedOperationException("the sink is at offset " + total + " and cannot seek");
            }
        }

        @Override
        public boolean isSeekable() {
            return false;
        }

        @Override
        public void write(ByteBuffer data) {
            var length = data.remaining();
            if (length > bytes.length - size) {
                if (length > Integer.MAX_VALUE - 8 - size) {
                    throw new OutOfMemoryError("a WebM segment of more than 2 GiB");
                }
                bytes = Arrays.copyOf(bytes, (int) Math.min(Integer.MAX_VALUE - 8,
                        Math.max((long) size + length, 2L * bytes.length)));
            }
            data.get(bytes, size, length);
            size += length;
            total += length;
        }

        @Override
        public void finish() {
        }

        @Override
        public void close() {
        }

        /**
         * Returns the bytes held and lets them go.
         *
         * @return the bytes
         */
        byte[] take() {
            var taken = Arrays.copyOf(bytes, size);
            size = 0;
            return taken;
        }

        /**
         * {@return a copy of the state of the sink}
         */
        Pending save() {
            var saved = new Pending();
            saved.bytes = bytes.clone();
            saved.size = size;
            saved.total = total;
            return saved;
        }

        /**
         * Puts back a state that {@link #save()} copied.
         *
         * @param saved the state
         */
        void restore(Pending saved) {
            bytes = saved.bytes.clone();
            size = saved.size;
            total = saved.total;
        }
    }
}

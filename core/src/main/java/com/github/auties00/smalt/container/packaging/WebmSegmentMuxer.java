package com.github.auties00.smalt.container.packaging;

import com.github.auties00.smalt.container.Muxer;
import com.github.auties00.smalt.container.matroska.MatroskaMuxer;
import com.github.auties00.smalt.container.matroska.MatroskaMuxerOptions;
import com.github.auties00.smalt.container.matroska.WebmEncryption;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.VideoTrack;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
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
 * <p>Instances are not thread-safe.
 */
final class WebmSegmentMuxer implements Muxer {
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
     * The bytes the Matroska muxer wrote since the last cut.
     */
    private final ByteArrayOutputStream pending = new ByteArrayOutputStream();

    private final MatroskaMuxer muxer;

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
        this.muxer = new MatroskaMuxer(MediaSink.of(pending), options.build());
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
        muxer.writePacket(packet);
        if (segmentData < 0) {
            // the first packet writes the header, which describes the track from it, and starts a cluster that is
            // written when it ends
            writeInit();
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
        if (open) {
            cut(segmentEnd);
        }
    }

    /**
     * Writes the initialization segment: the bytes the Matroska muxer wrote before its first cluster.
     */
    private void writeInit() throws IOException, InterruptedException {
        var header = pending.toByteArray();
        pending.reset();
        segmentData = segmentDataOffset(header);
        headerSize = header.length;
        var sink = stream.openInit();
        try {
            sink.write(ByteBuffer.wrap(header));
            sink.finish();
        } finally {
            sink.close();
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
    private void cut(long end) throws IOException, MediaException.Malformed, InterruptedException {
        muxer.startCluster();
        writeSegment(Math.max(end, segmentStart));
    }

    /**
     * Writes the bytes of the open segment to its sink.
     *
     * @param end the time the segment lasts until, in microseconds
     */
    private void writeSegment(long end) throws IOException, InterruptedException {
        var bytes = pending.toByteArray();
        pending.reset();
        open = false;
        cuePoints.add(new long[]{Math.floorDiv(segmentStart, 1000), headerSize - segmentData + written});
        written += bytes.length;
        var sink = stream.openSegment(++sequence, segmentStart, end - segmentStart, true);
        try {
            sink.write(ByteBuffer.wrap(bytes));
            sink.finish();
        } finally {
            sink.close();
        }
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
        if (finished) {
            throw new IllegalStateException("the muxer is already finished");
        }
        finished = true;
        if (segmentData < 0) {
            muxer.startCluster();
            writeInit();
        }
        muxer.finish();
        if (open) {
            writeSegment(segmentEnd);
        }
        if (indexed) {
            writeCues();
        }
    }

    /**
     * Appends the {@code Cues} of the segments to the stream's file and records them as its index.
     */
    private void writeCues() throws IOException, InterruptedException {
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
        var cues = new ByteArrayOutputStream();
        element(cues, CUES, points.toByteArray());
        var offset = stream.singleSize();
        var sink = stream.openTrailer();
        try {
            sink.write(ByteBuffer.wrap(cues.toByteArray()));
            sink.finish();
        } finally {
            sink.close();
        }
        stream.cues(offset, cues.size());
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
        muxer.close();
    }
}

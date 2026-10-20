package com.github.auties00.smalt.testkit.validate;

import java.util.ArrayList;
import java.util.List;

/**
 * Validates the segments of a WebM DASH representation, written here from the WebM Project's DASH guidelines and
 * RFC 8794 (EBML) and RFC 9559 (Matroska): the initialization segment holds the EBML header and the segment's
 * elements up to its first cluster, and no cluster; every media segment is whole clusters, the first opening with a
 * key frame of the track; a {@code Cues} index points every cue at a cluster.
 */
public final class WebmSegmentValidator {
    private static final int EBML = 0x1A45DFA3;
    private static final int SEGMENT = 0x18538067;
    private static final int INFO = 0x1549A966;
    private static final int TIMESTAMP_SCALE = 0x2AD7B1;
    private static final int TRACKS = 0x1654AE6B;
    private static final int TRACK_ENTRY = 0xAE;
    private static final int CODEC_ID = 0x86;
    private static final int CODEC_DELAY = 0x56AA;
    private static final int CLUSTER = 0x1F43B675;
    private static final int CLUSTER_TIMESTAMP = 0xE7;
    private static final int SIMPLE_BLOCK = 0xA3;
    private static final int BLOCK_GROUP = 0xA0;
    private static final int REFERENCE_BLOCK = 0xFB;
    private static final int CUES = 0x1C53BB6B;
    private static final int CUE_POINT = 0xBB;
    private static final int CUE_TIME = 0xB3;
    private static final int CUE_TRACK_POSITIONS = 0xB7;
    private static final int CUE_CLUSTER_POSITION = 0xF1;

    private WebmSegmentValidator() {
    }

    /**
     * What an initialization segment declares.
     *
     * @param size the size of the initialization segment: the offset of the first cluster
     * @param segmentData the offset of the segment's data
     * @param timestampScale the nanoseconds of one timestamp tick
     * @param codecId the codec identifier of the track, or empty
     * @param codecDelay the {@code CodecDelay} of the track in nanoseconds, which its block timestamps lie after
     * the times their samples play
     * @param tracks the number of tracks
     */
    public record Init(long size, long segmentData, long timestampScale, String codecId, long codecDelay,
                       int tracks) {
    }

    /**
     * One element.
     *
     * @param id the identifier, with its length marker
     * @param offset the offset of the element
     * @param data the offset of its data
     * @param end the offset past its data, or the end of the bytes for an unknown size
     */
    private record Element(int id, long offset, long data, long end) {
    }

    /**
     * Validates an initialization segment, the start of a file of WebM segments.
     *
     * @param data the bytes, the initialization segment alone or followed by the media segments
     * @param size the size of the initialization segment, or -1 to find it as the offset of the first cluster
     * @param findings receives the problems
     * @return what it declares
     */
    public static Init init(byte[] data, long size, Findings findings) {
        var header = element(data, 0, data.length, findings);
        if (header == null || header.id() != EBML) {
            findings.add("@0", "the initialization segment does not open with an EBML header");
            return new Init(0, 0, 1_000_000, "", 0, 0);
        }
        var segment = element(data, header.end(), data.length, findings);
        if (segment == null || segment.id() != SEGMENT) {
            findings.add("@" + header.end(), "no Segment after the EBML header");
            return new Init(0, 0, 1_000_000, "", 0, 0);
        }
        var scale = 1_000_000L;
        var codec = "";
        var delay = 0L;
        var tracks = 0;
        var end = size >= 0 ? size : data.length;
        var position = segment.data();
        while (position < end) {
            var child = element(data, position, segment.end(), findings);
            if (child == null) {
                break;
            }
            if (child.id() == CLUSTER) {
                if (size >= 0) {
                    findings.add("@" + position, "a Cluster in the initialization segment");
                }
                end = position;
                break;
            }
            if (child.id() == INFO) {
                for (var entry : children(data, child, findings)) {
                    if (entry.id() == TIMESTAMP_SCALE) {
                        scale = unsigned(data, entry);
                    }
                }
            } else if (child.id() == TRACKS) {
                for (var entry : children(data, child, findings)) {
                    if (entry.id() != TRACK_ENTRY) {
                        continue;
                    }
                    tracks++;
                    for (var field : children(data, entry, findings)) {
                        if (field.id() == CODEC_ID) {
                            codec = new String(data, (int) field.data(), (int) (field.end() - field.data()),
                                    java.nio.charset.StandardCharsets.US_ASCII);
                        } else if (field.id() == CODEC_DELAY) {
                            delay = unsigned(data, field);
                        }
                    }
                }
            }
            position = child.end();
        }
        findings.require(tracks == 1, "Tracks", tracks + " tracks, a WebM representation carries one");
        return new Init(end, segment.data(), scale, codec, delay, tracks);
    }

    /**
     * Validates a media segment: whole clusters, the first opening with a key frame.
     *
     * @param data the segment
     * @param findings receives the problems
     * @return the timestamp of its first cluster, in ticks of the timestamp scale, or -1
     */
    public static long media(byte[] data, Findings findings) {
        var position = 0L;
        var first = -1L;
        while (position < data.length) {
            var cluster = element(data, position, data.length, findings);
            if (cluster == null) {
                break;
            }
            if (cluster.id() != CLUSTER) {
                findings.add("@" + position, String.format("an element 0x%X among the clusters", cluster.id()));
                break;
            }
            var blockSeen = false;
            for (var child : children(data, cluster, findings)) {
                if (child.id() == CLUSTER_TIMESTAMP && first < 0) {
                    first = unsigned(data, child);
                }
                if (position == 0 && !blockSeen && (child.id() == SIMPLE_BLOCK || child.id() == BLOCK_GROUP)) {
                    blockSeen = true;
                    findings.require(keyFrame(data, child, findings), "@" + child.offset(),
                            "a media segment whose first block is not a key frame");
                }
            }
            findings.require(position != 0 || blockSeen, "@0", "a media segment without a block");
            position = cluster.end();
        }
        findings.require(first >= 0, "@0", "a media segment without a cluster timestamp");
        return first;
    }

    /**
     * Validates the {@code Cues} a file's index range names: the element fills the range, and every cue points at a
     * cluster.
     *
     * @param file the file
     * @param index the first and last byte of the index range
     * @param segmentData the offset of the segment's data, which cluster positions count from
     * @param findings receives the problems
     * @return the time, in ticks of the timestamp scale, and the file offset of the cluster of each cue point
     */
    public static List<long[]> cues(byte[] file, long[] index, long segmentData, Findings findings) {
        var cues = element(file, index[0], file.length, findings);
        var result = new ArrayList<long[]>();
        if (cues == null || cues.id() != CUES || cues.end() != index[1] + 1) {
            findings.add("@" + index[0], "the index range is not one Cues element");
            return result;
        }
        for (var point : children(file, cues, findings)) {
            if (point.id() != CUE_POINT) {
                continue;
            }
            var time = -1L;
            var cluster = -1L;
            for (var field : children(file, point, findings)) {
                if (field.id() == CUE_TIME) {
                    time = unsigned(file, field);
                }
            }
            for (var positions : children(file, point, findings)) {
                if (positions.id() != CUE_TRACK_POSITIONS) {
                    continue;
                }
                for (var field : children(file, positions, findings)) {
                    if (field.id() == CUE_CLUSTER_POSITION) {
                        cluster = segmentData + unsigned(file, field);
                        var target = cluster < file.length ? element(file, cluster, file.length, findings) : null;
                        findings.require(target != null && target.id() == CLUSTER, "Cues @" + field.offset(),
                                "a cue at " + cluster + ", which is no Cluster");
                    }
                }
            }
            findings.require(time >= 0 && cluster >= 0, "Cues @" + point.offset(), "a cue point without a time or a "
                    + "cluster position");
            result.add(new long[]{time, cluster});
        }
        findings.require(!result.isEmpty(), "Cues", "no cue point");
        return result;
    }

    /**
     * Returns the time the blocks of a file's clusters span: from the first block to the last, and one mean block
     * interval more for the last block's own duration.
     *
     * @param file the file
     * @param segmentData the offset of the segment's data
     * @param timestampScale the nanoseconds of one timestamp tick
     * @param findings receives the problems
     * @return the span in seconds
     */
    public static double span(byte[] file, long segmentData, long timestampScale, Findings findings) {
        var first = Long.MAX_VALUE;
        var last = Long.MIN_VALUE;
        var count = 0;
        var position = segmentData;
        while (position < file.length) {
            var element = element(file, position, file.length, findings);
            if (element == null) {
                break;
            }
            if (element.id() == CLUSTER) {
                var base = 0L;
                for (var child : children(file, element, findings)) {
                    if (child.id() == CLUSTER_TIMESTAMP) {
                        base = unsigned(file, child);
                    } else if (child.id() == SIMPLE_BLOCK) {
                        var at = (int) (child.data() + vintLength(file[(int) child.data()]));
                        var time = base + (short) ((file[at] & 0xFF) << 8 | file[at + 1] & 0xFF);
                        first = Math.min(first, time);
                        last = Math.max(last, time);
                        count++;
                    }
                }
            }
            position = element.end();
        }
        if (count < 2) {
            return 0;
        }
        return (double) (last - first) * count / (count - 1) * timestampScale / 1e9;
    }

    private static boolean keyFrame(byte[] data, Element block, Findings findings) {
        if (block.id() == SIMPLE_BLOCK) {
            var track = vintLength(data[(int) block.data()]);
            var flags = block.data() + track + 2;
            return flags < block.end() && (data[(int) flags] & 0x80) != 0;
        }
        for (var child : children(data, block, findings)) {
            if (child.id() == REFERENCE_BLOCK) {
                return false;
            }
        }
        return true;
    }

    private static List<Element> children(byte[] data, Element parent, Findings findings) {
        var result = new ArrayList<Element>();
        var position = parent.data();
        while (position < parent.end()) {
            var child = element(data, position, parent.end(), findings);
            if (child == null) {
                break;
            }
            result.add(child);
            position = child.end();
        }
        return result;
    }

    private static Element element(byte[] data, long offset, long limit, Findings findings) {
        if (offset >= limit || offset >= data.length) {
            return null;
        }
        var idLength = vintLength(data[(int) offset]);
        if (idLength > 4 || offset + idLength >= limit) {
            findings.add("@" + offset, "an invalid element identifier");
            return null;
        }
        var id = 0;
        for (var index = 0; index < idLength; index++) {
            id = id << 8 | data[(int) offset + index] & 0xFF;
        }
        var sizeAt = offset + idLength;
        var sizeLength = vintLength(data[(int) sizeAt]);
        if (sizeLength > 8 || sizeAt + sizeLength > limit) {
            findings.add("@" + offset, "an invalid element size");
            return null;
        }
        var size = data[(int) sizeAt] & 0xFFL & (0xFF >>> sizeLength);
        var unknown = size == (0xFF >>> sizeLength);
        for (var index = 1; index < sizeLength; index++) {
            var octet = data[(int) sizeAt + index] & 0xFFL;
            size = size << 8 | octet;
            unknown &= octet == 0xFF;
        }
        var start = sizeAt + sizeLength;
        if (unknown) {
            return new Element(id, offset, start, limit);
        }
        if (start + size > limit) {
            findings.add("@" + offset, String.format("an element 0x%X of %d bytes past its parent", id, size));
            return null;
        }
        return new Element(id, offset, start, start + size);
    }

    private static int vintLength(byte first) {
        var value = first & 0xFF;
        return value == 0 ? 9 : Integer.numberOfLeadingZeros(value) - 23;
    }

    private static long unsigned(byte[] data, Element element) {
        var value = 0L;
        for (var index = element.data(); index < element.end(); index++) {
            value = value << 8 | data[(int) index] & 0xFF;
        }
        return value;
    }
}

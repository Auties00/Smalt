package com.github.auties00.smalt.harness.cost;

import com.github.auties00.smalt.testkit.harness.PacketTable;

/**
 * What an operation on a file may read, derived from what the containers store and from ffprobe's list of the packets.
 */
final class Budgets {
    /**
     * The media around a target that a seek may touch, in seconds: up to 5 s back to an index point (the longest a
     * Matroska cluster is meant to last, RFC 9559 section 25.1, and what ffmpeg writes for audio), and as much again
     * for the pre-roll of the codec (80 ms for Opus, RFC 7845 section 4.6; a second of frames at most for the others),
     * the packets that show how the timestamps map to samples, and the block returned.
     */
    static final double SEEK_SECONDS = 10;

    /** Where {@link #SEEK_SECONDS} comes from, for a message. */
    static final String SEEK_REASON = "10 s of media: 5 s to an index point and 5 s of pre-roll, plus the index";

    /**
     * The bytes read around what is needed: a window at the head, at the tail and at each step of a bisection, of which
     * a file of 100 MB takes at most eleven down to 64 KiB.
     */
    static final long WINDOWS = 1L << 20;

    /**
     * The largest index entry of a packet: in an MP4 sample table the size (4 bytes), a time run (8), a composition
     * offset run (8), a chunk run (12) and a 64-bit chunk offset (8); the entries of the other containers are smaller.
     */
    private static final long INDEX_ENTRY = 40;

    /**
     * The packets a reader may look at whatever their length, to learn how the timestamps map to samples: a number that
     * does not grow with the file. It matters for long packets, such as the 186 ms of ALAC at 22 kHz.
     */
    private static final long LEAST_PACKETS = 100;

    /** The largest Ogg page (RFC 3533 section 6): a step of a bisection reads up to two to find a whole one. */
    private static final long OGG_PAGE = 65_307;

    /**
     * What may be read of a transport stream to find its programs and their codecs, since it has no header and a stream
     * may start late: ffmpeg's default {@code -probesize}.
     */
    private static final long TS_PROBE = 5_000_000;

    /**
     * What a parser may allocate for each packet: the index entry read (up to 40 bytes) and three columns of 8 bytes,
     * the offset, the time and the size, grown by doubling, which allocates each up to three times.
     */
    private static final long ALLOCATED_PER_PACKET = INDEX_ENTRY + 3 * 8 * 3;

    /** Where {@link #growth} comes from, for a message. */
    static final String GROWTH_REASON = "more than the short file needs: the longer index, and a tenth of the file";

    private Budgets() {
        throw new AssertionError();
    }

    /** {@return the container of a {@code <container>/<codec>} format} */
    static String container(String format) {
        return format.substring(0, format.indexOf('/'));
    }

    /** {@return the most bytes the index and the headers of a file take, never more than its bytes outside packets} */
    static long index(PacketTable table) {
        return Math.min(table.overhead(), INDEX_ENTRY * table.packets().size());
    }

    /** {@return the bytes a parser may allocate for the index of a file} */
    static long indexAllocation(PacketTable table) {
        return ALLOCATED_PER_PACKET * table.packets().size();
    }

    /**
     * Returns how much more an operation may allocate on a long file than on a short one of the same content. An
     * operation that holds the file goes beyond it by the bytes of the file.
     *
     * @param brief the packets of the short file
     * @param extended the packets of the long file
     * @param indexes how often the operation reads or writes the index
     * @return the bytes, at most half of the file: an index larger than the media around it must not hide a held file
     */
    static long growth(PacketTable brief, PacketTable extended, int indexes) {
        return Math.min(indexes * (indexAllocation(extended) - indexAllocation(brief)) + extended.fileSize() / 10,
                extended.fileSize() / 2);
    }

    /** {@return the packets of a stream a seek may decode, for a stretch of media} */
    static long seekPackets(PacketTable table, int stream, double seconds) {
        return Math.max(LEAST_PACKETS, table.mostPackets(stream, seconds));
    }

    /**
     * Returns the bytes read to find a place in a file without an index by its timestamps.
     *
     * @param container the container
     * @param table the packets
     * @return the bytes, 0 for a container with an index
     */
    private static long bisection(String container, PacketTable table) {
        if (!container.equals("ogg")) {
            return 0;
        }
        var steps = Math.ceil(Math.log((double) table.fileSize() / OGG_PAGE) / Math.log(2));
        return (long) steps * 2 * OGG_PAGE;
    }

    /** {@return the bytes a seek may read, for a stretch of media} */
    static long seekBytes(String container, PacketTable table, double seconds) {
        // the framing of the containers (page, transport packet and frame headers) grows with the packets it carries
        var framing = (double) table.fileSize() / (table.fileSize() - table.overhead());
        return Math.round(table.mostBytes(seconds) * framing) + index(table) + WINDOWS
                + bisection(container, table);
    }

    /** {@return the bytes that opening or describing a file may read: its index, and windows at its head and tail} */
    static long openBytes(String container, PacketTable table) {
        return index(table) + WINDOWS + (container.equals("mpegts") ? TS_PROBE : 0);
    }
}

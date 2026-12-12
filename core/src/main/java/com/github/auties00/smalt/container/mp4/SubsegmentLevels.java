package com.github.auties00.smalt.container.mp4;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.heif.BoxCursor;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Describes how the bytes of one subsegment divide into levels, as one entry of a subsegment index box
 * ({@code ssix}, ISO/IEC 14496-12 clause 8.16.4): consecutive byte ranges from the start of the subsegment, each
 * holding the data of one level of the {@link LevelAssignment level assignment}. A client that decodes up to a level
 * fetches the ranges up to the last one of that level. {@link Mp4Demuxer#subsegmentLevels()} reads them.
 *
 * <p>Instances are immutable and thread-safe.
 *
 * @param ranges the byte ranges, in file order
 */
public record SubsegmentLevels(List<Range> ranges) {
    /**
     * Describes one byte range of a subsegment.
     *
     * @param level the level of the data in the range, as numbered by the level assignment; 0 to 255
     * @param size the size of the range in bytes; an unsigned 24-bit value
     */
    public record Range(int level, int size) {
        /**
         * Validates the range.
         *
         * @throws IllegalArgumentException if a field does not fit its width
         */
        public Range {
            if ((level & ~0xFF) != 0 || (size & ~0xFFFFFF) != 0) {
                throw new IllegalArgumentException("invalid subsegment range " + level + "/" + size);
            }
        }
    }

    /**
     * Copies the ranges.
     *
     * @throws NullPointerException if the ranges are {@code null}
     */
    public SubsegmentLevels {
        ranges = List.copyOf(Objects.requireNonNull(ranges, "ranges"));
    }

    /**
     * Parses the payload of an {@code ssix} box, up to the subsegments a truncated box holds whole.
     *
     * @param ssix the payload
     * @param limit the largest number of ranges to read, which bounds the memory a damaged count takes
     * @return the subsegments, in box order
     */
    static List<SubsegmentLevels> parseAll(BoxCursor ssix, long limit) throws MediaException.Malformed {
        var subsegments = new ArrayList<SubsegmentLevels>();
        if (ssix.remaining() < 8) {
            return subsegments;
        }
        ssix.fullBoxHeader();
        var count = ssix.u32();
        var read = 0L;
        for (var subsegment = 0L; subsegment < count && ssix.remaining() >= 4; subsegment++) {
            var rangeCount = ssix.u32();
            if (rangeCount * 4 > ssix.remaining() || read + rangeCount > limit) {
                break;
            }
            var ranges = new ArrayList<Range>((int) rangeCount);
            for (var range = 0; range < rangeCount; range++) {
                ranges.add(new Range(ssix.u8(), ssix.u24()));
            }
            read += rangeCount;
            subsegments.add(new SubsegmentLevels(ranges));
        }
        return subsegments;
    }
}

package com.github.auties00.smalt.container.mp4;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.heif.BoxCursor;
import com.github.auties00.smalt.internal.io.FourCc;

import java.util.ArrayList;
import java.util.List;

/**
 * Describes how the samples of a fragmented file are assigned to one level, as one entry of the level assignment
 * box ({@code leva}, ISO/IEC 14496-12 clause 8.8.13) of the movie extends box. The levels partition the data of a
 * subsegment so that a client can fetch a prefix of it, such as the temporal sub-layers it decodes; the subsegment
 * index boxes ({@link SubsegmentLevels}) give the byte ranges of each level. {@link Mp4Demuxer#levelAssignments()}
 * reads them.
 *
 * <p>Instances are immutable and thread-safe.
 *
 * @param level the level the entry describes, numbered from one in box order
 * @param trackId the identifier of the track the level is made of, as the file numbers it
 * @param padding whether the data of the level may be followed by padding that is not part of it
 * @param assignmentType how the samples are assigned: {@code 0} by the sample group of {@link #groupingType()},
 * {@code 1} by that sample group with its {@link #groupingTypeParameter()}, {@code 2} and {@code 3} by track
 * (every sample of the track, or of the track and the tracks whose level follows), {@code 4} by the sub-track of
 * {@link #subTrackId()}
 * @param groupingType the four-character grouping type of assignment types {@code 0} and {@code 1}, or {@code null}
 * @param groupingTypeParameter the grouping type parameter of assignment type {@code 1}, or {@code 0}
 * @param subTrackId the sub-track identifier of assignment type {@code 4}, or {@code 0}
 */
public record LevelAssignment(int level, long trackId, boolean padding, int assignmentType, String groupingType,
                              long groupingTypeParameter, long subTrackId) {
    /**
     * Parses the payload of a {@code leva} box, up to the entries a truncated box holds whole.
     *
     * @param leva the payload
     * @return the entries, in box order
     */
    static List<LevelAssignment> parseAll(BoxCursor leva) throws MediaException.Malformed {
        var levels = new ArrayList<LevelAssignment>();
        if (leva.remaining() < 5) {
            return levels;
        }
        leva.fullBoxHeader();
        var count = leva.u8();
        for (var level = 1; level <= count && leva.remaining() >= 5; level++) {
            var trackId = leva.u32();
            var packed = leva.u8();
            var type = packed & 0x7F;
            String grouping = null;
            var parameter = 0L;
            var subTrack = 0L;
            var needed = switch (type) {
                case 0, 4 -> 4;
                case 1 -> 8;
                default -> 0;
            };
            if (leva.remaining() < needed) {
                break;
            }
            switch (type) {
                case 0 -> grouping = FourCc.toString(leva.s32());
                case 1 -> {
                    grouping = FourCc.toString(leva.s32());
                    parameter = leva.u32();
                }
                case 4 -> subTrack = leva.u32();
                default -> {
                }
            }
            levels.add(new LevelAssignment(level, trackId, (packed & 0x80) != 0, type, grouping, parameter,
                    subTrack));
        }
        return levels;
    }
}

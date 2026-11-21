package com.github.auties00.smalt.video.av1;

import java.util.OptionalInt;

/**
 * Holds the data of one timecode metadata OBU of an AV1 stream ({@code METADATA_TYPE_TIMECODE},
 * AV1 specification sections 5.8.7 and 6.7.7): the clock timestamp of a frame, in the form of the
 * clock timestamps of the picture timing SEI messages of H.264 and HEVC.
 *
 * <p>The fields are those the OBU codes; a timecode without the full timestamp may leave out the
 * hours, the hours and minutes, or all three, which then carry over from an earlier timecode. The
 * decoder hands them out as coded and derives no clock time from them.
 *
 * <p>Instances are immutable and thread-safe.
 *
 * @param countingType the {@code counting_type}, from 0 to 31: how {@code frames} counts (0 without
 * dropping and offset, 1 without dropping, 2 dropping the zero values, 3 dropping the values
 * {@code maxFps - 1}, 4 dropping the values 0 and 1 in the first second of each minute but every
 * tenth, 5 and 6 dropping unspecified values; 7 to 31 are reserved)
 * @param fullTimestamp the {@code full_timestamp_flag}: whether the seconds, minutes and hours are
 * all present
 * @param discontinuity the {@code discontinuity_flag}: whether the time does not follow on from the
 * previous timecode's
 * @param countDropped the {@code cnt_dropped_flag}: whether frame values were skipped by the
 * counting type
 * @param frames the {@code n_frames}, from 0 to 511
 * @param seconds the {@code seconds_value}, from 0 to 63 (59 in a conforming stream), when present
 * @param minutes the {@code minutes_value}, from 0 to 63 (59 in a conforming stream), when present
 * @param hours the {@code hours_value}, from 0 to 31 (23 in a conforming stream), when present
 * @param timeOffsetLength the {@code time_offset_length}, the bits of the offset, from 0 to 31
 * @param timeOffset the {@code time_offset_value}, from 0 to {@code 2^timeOffsetLength - 1}
 */
public record Av1Timecode(int countingType, boolean fullTimestamp, boolean discontinuity, boolean countDropped,
                          int frames, OptionalInt seconds, OptionalInt minutes, OptionalInt hours,
                          int timeOffsetLength, long timeOffset) {
    /**
     * Validates the timecode.
     *
     * @throws IllegalArgumentException if a field is outside the range of its syntax element, the
     * minutes are present without the seconds or the hours without the minutes, or a full timestamp
     * lacks a field
     */
    public Av1Timecode {
        field("counting type", countingType, 31);
        field("frames", frames, 511);
        seconds.ifPresent(value -> field("seconds", value, 63));
        minutes.ifPresent(value -> field("minutes", value, 63));
        hours.ifPresent(value -> field("hours", value, 31));
        if ((minutes.isPresent() && seconds.isEmpty()) || (hours.isPresent() && minutes.isEmpty())) {
            throw new IllegalArgumentException("timecode fields present without the coarser ones");
        }
        if (fullTimestamp && hours.isEmpty()) {
            throw new IllegalArgumentException("full timestamp without hours, minutes and seconds");
        }
        field("time offset length", timeOffsetLength, 31);
        if (timeOffset < 0 || timeOffset >>> timeOffsetLength != 0) {
            throw new IllegalArgumentException("time offset " + timeOffset + " does not fit " + timeOffsetLength
                    + " bits");
        }
    }

    /**
     * Checks that a field is from 0 to its largest value.
     *
     * @param name the field name, for the message
     * @param value the field value to check
     * @param max the largest value
     */
    private static void field(String name, int value, int max) {
        if (value < 0 || value > max) {
            throw new IllegalArgumentException(name + " outside 0 to " + max + ": " + value);
        }
    }
}

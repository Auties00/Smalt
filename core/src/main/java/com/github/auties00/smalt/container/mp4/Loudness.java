package com.github.auties00.smalt.container.mp4;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.heif.BoxCursor;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.OptionalDouble;

/**
 * Describes the loudness of an audio track, or of the album it belongs to, as one entry of a track loudness box
 * ({@code tlou}) or album loudness box ({@code alou}) of the loudness box ({@code ludt}) in the track's user data
 * (ISO/IEC 14496-12 clause 12.2.7). The fields are those of the {@code loudnessInfo()} structure of ISO/IEC 23003-4
 * (MPEG-D DRC) clause 7.3, which defines their codes. {@link Mp4Demuxer#loudness(int)} reads them, and
 * {@link Mp4Muxer#setLoudness(int, List)} writes them.
 *
 * <p>Instances are immutable and thread-safe.
 *
 * @param album whether the entry describes the album ({@code alou}) rather than the track ({@code tlou})
 * @param eqSetId the {@code EQ_set_ID} of the equalization the values apply after, {@code 0} for none; 6 bits
 * @param downmixId the {@code downmix_ID} of the downmix the values apply to, {@code 0} for the base layout; 7 bits
 * @param drcSetId the {@code DRC_set_ID} of the dynamic range control the values apply after, {@code 0} for none;
 * 6 bits
 * @param samplePeakLevel the {@code bs_sample_peak_level} code, {@code 0} when the sample peak is not present;
 * 12 bits
 * @param truePeakLevel the {@code bs_true_peak_level} code, {@code 0} when the true peak is not present; 12 bits
 * @param truePeakMeasurementSystem the {@code measurement_system_for_TP} code; 4 bits
 * @param truePeakReliability the {@code reliability_for_TP} code; 4 bits
 * @param measurements the loudness measurements
 */
public record Loudness(boolean album, int eqSetId, int downmixId, int drcSetId, int samplePeakLevel,
                       int truePeakLevel, int truePeakMeasurementSystem, int truePeakReliability,
                       List<Measurement> measurements) {
    /**
     * Describes one loudness measurement, as ISO/IEC 23003-4 clause 7.3 defines it.
     *
     * @param methodDefinition the {@code methodDefinition} code (for example {@code 1} for program loudness,
     * {@code 2} for anchor loudness); 8 bits
     * @param methodValue the {@code methodValue} code, which the method definition gives a meaning; 8 bits
     * @param measurementSystem the {@code measurementSystem} code; 4 bits
     * @param reliability the {@code reliability} code ({@code 3} for an accurate measurement); 4 bits
     */
    public record Measurement(int methodDefinition, int methodValue, int measurementSystem, int reliability) {
        /**
         * Validates the fields.
         *
         * @throws IllegalArgumentException if a field does not fit its width
         */
        public Measurement {
            if ((methodDefinition & ~0xFF) != 0 || (methodValue & ~0xFF) != 0 || (measurementSystem & ~0xF) != 0
                    || (reliability & ~0xF) != 0) {
                throw new IllegalArgumentException("invalid loudness measurement " + methodDefinition + "/"
                        + methodValue + "/" + measurementSystem + "/" + reliability);
            }
        }

        /**
         * Returns the loudness the measurement states, for the methods whose value is a loudness (definitions 1
         * and 2, program and anchor loudness, and 3 to 6, the maxima and the short-term loudness).
         *
         * @return the loudness in LKFS, {@code -57.75 + methodValue / 4}, or empty for another method
         */
        public OptionalDouble loudness() {
            return methodDefinition >= 1 && methodDefinition <= 6 ? OptionalDouble.of(-57.75 + methodValue / 4.0)
                    : OptionalDouble.empty();
        }
    }

    /**
     * Validates the fields and copies the measurements.
     *
     * @throws NullPointerException if the measurements are {@code null}
     * @throws IllegalArgumentException if a field does not fit its width, or there are more than 255 measurements
     */
    public Loudness {
        measurements = List.copyOf(Objects.requireNonNull(measurements, "measurements"));
        if ((eqSetId & ~0x3F) != 0 || (downmixId & ~0x7F) != 0 || (drcSetId & ~0x3F) != 0
                || (samplePeakLevel & ~0xFFF) != 0 || (truePeakLevel & ~0xFFF) != 0
                || (truePeakMeasurementSystem & ~0xF) != 0 || (truePeakReliability & ~0xF) != 0
                || measurements.size() > 0xFF) {
            throw new IllegalArgumentException("invalid loudness information");
        }
    }

    /**
     * Returns the sample peak level, {@code 20 - samplePeakLevel / 32} (ISO/IEC 23003-4 clause 7.3).
     *
     * @return the level in dBFS, or empty when the sample peak is not present
     */
    public OptionalDouble samplePeakDb() {
        return samplePeakLevel == 0 ? OptionalDouble.empty() : OptionalDouble.of(20 - samplePeakLevel / 32.0);
    }

    /**
     * Returns the true peak level, {@code 20 - truePeakLevel / 32} (ISO/IEC 23003-4 clause 7.3).
     *
     * @return the level in dBTP, or empty when the true peak is not present
     */
    public OptionalDouble truePeakDb() {
        return truePeakLevel == 0 ? OptionalDouble.empty() : OptionalDouble.of(20 - truePeakLevel / 32.0);
    }

    /**
     * Parses the payload of a {@code ludt} box: the entries of its {@code tlou} and {@code alou} boxes, in box
     * order. A child box that is truncated is skipped.
     *
     * @param ludt the payload
     * @return the entries
     */
    static List<Loudness> parseAll(BoxCursor ludt) throws MediaException.Malformed {
        var entries = new ArrayList<Loudness>();
        while (ludt.hasBox()) {
            var box = ludt.nextBox();
            if (box.type() != BoxTypes.TLOU && box.type() != BoxTypes.ALOU) {
                continue;
            }
            var parsed = new ArrayList<Loudness>();
            try {
                parseBase(box, box.type() == BoxTypes.ALOU, parsed);
            } catch (MediaException.Malformed exception) {
                continue;
            }
            entries.addAll(parsed);
        }
        return entries;
    }

    /**
     * Parses a {@code LoudnessBaseBox}: one entry in version 0, {@code loudness_base_count} entries, each with
     * its {@code EQ_set_ID}, in version 1.
     *
     * @param box the payload
     * @param album whether the box is an {@code alou} box
     * @param entries the list the entries are added to
     * @throws MediaException.Malformed if the box is truncated
     */
    private static void parseBase(BoxCursor box, boolean album, List<Loudness> entries)
            throws MediaException.Malformed {
        var version = box.fullBoxHeader() >>> 24;
        var count = version >= 1 ? box.u8() & 0x3F : 1;
        for (var index = 0; index < count; index++) {
            var eqSet = version >= 1 ? box.u8() & 0x3F : 0;
            var ids = box.u16();
            var peaks = box.u24();
            var truePeakInfo = box.u8();
            var measurementCount = box.u8();
            var measurements = new ArrayList<Measurement>(measurementCount);
            for (var measurement = 0; measurement < measurementCount; measurement++) {
                var definition = box.u8();
                var value = box.u8();
                var system = box.u8();
                measurements.add(new Measurement(definition, value, system >>> 4, system & 0xF));
            }
            entries.add(new Loudness(album, eqSet, (ids >>> 6) & 0x7F, ids & 0x3F, peaks >>> 12, peaks & 0xFFF,
                    truePeakInfo >>> 4, truePeakInfo & 0xF, measurements));
        }
    }

    /**
     * Writes entries as a {@code ludt} box: the track entries in a {@code tlou} box and the album entries in an
     * {@code alou} box, each version 0 when it holds one entry without an equalization set and version 1
     * otherwise; nothing when there are no entries.
     *
     * @param writer the box writer
     * @param entries the entries, at most 63 of each kind
     */
    static void writeAll(BoxWriter writer, List<Loudness> entries) {
        if (entries.isEmpty()) {
            return;
        }
        writer.begin(BoxTypes.LUDT);
        writeBase(writer, BoxTypes.TLOU, entries.stream().filter(entry -> !entry.album).toList());
        writeBase(writer, BoxTypes.ALOU, entries.stream().filter(Loudness::album).toList());
        writer.end();
    }

    /**
     * Checks that entries fit a {@code ludt} box.
     *
     * @param entries the track and album loudness entries of one {@code ludt} box
     * @throws IllegalArgumentException if more than 63 track or album entries are given
     */
    static void checkAll(List<Loudness> entries) {
        var albums = entries.stream().filter(Loudness::album).count();
        if (albums > 0x3F || entries.size() - albums > 0x3F) {
            throw new IllegalArgumentException("more than 63 track or album loudness entries");
        }
    }

    /**
     * Writes one {@code LoudnessBaseBox}, or nothing for no entries.
     *
     * @param writer the box writer
     * @param type {@link BoxTypes#TLOU} or {@link BoxTypes#ALOU}
     * @param entries the entries of the box, at most 63
     */
    private static void writeBase(BoxWriter writer, int type, List<Loudness> entries) {
        if (entries.isEmpty()) {
            return;
        }
        var version = entries.size() == 1 && entries.getFirst().eqSetId == 0 ? 0 : 1;
        writer.beginFull(type, version, 0);
        if (version == 1) {
            writer.u8(entries.size());
        }
        for (var entry : entries) {
            if (version == 1) {
                writer.u8(entry.eqSetId);
            }
            writer.u16(entry.downmixId << 6 | entry.drcSetId);
            writer.u24(entry.samplePeakLevel << 12 | entry.truePeakLevel);
            writer.u8(entry.truePeakMeasurementSystem << 4 | entry.truePeakReliability);
            writer.u8(entry.measurements.size());
            for (var measurement : entry.measurements) {
                writer.u8(measurement.methodDefinition);
                writer.u8(measurement.methodValue);
                writer.u8(measurement.measurementSystem << 4 | measurement.reliability);
            }
        }
        writer.end();
    }
}

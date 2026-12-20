package com.github.auties00.smalt.internal.nal;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * The merge of an {@code avcC} record with the {@code svcC} and {@code mvcC} records of scalable and multiview
 * layers (ISO/IEC 14496-15 clauses 7 and 8) into one record that holds every parameter set once.
 */
@DisplayName("AVC configuration records merged with their layers")
final class NalRecordsMergeTest {
    private static final byte[] SPS = {0x67, 0x64, 0x00, 0x1F, (byte) 0xAC};

    private static final byte[] PPS = {0x68, (byte) 0xEE, 0x3C, (byte) 0x80};

    private static final byte[] SUBSET_SPS = {0x6F, 0x76, 0x00, 0x1F, 0x11};

    private static final byte[] LAYER_PPS = {0x68, (byte) 0xCE, 0x01};

    private static final byte[] TRAILER = {(byte) 0xFD, (byte) 0xF8, (byte) 0xF8, 0x00};

    /**
     * {@return a record: the version, profile, compatibility, level and length size, the sequence parameter sets
     * with their count in the low bits of {@code countByte}, the picture parameter sets, and a trailer}
     */
    private static byte[] record(int countByte, List<byte[]> sequence, List<byte[]> picture, byte[] trailer) {
        var out = new ByteArrayOutputStream();
        out.writeBytes(new byte[]{1, 0x64, 0x00, 0x1F, (byte) 0xFF});
        out.write(countByte);
        for (var unit : sequence) {
            out.write(unit.length >> 8);
            out.write(unit.length);
            out.writeBytes(unit);
        }
        out.write(picture.size());
        for (var unit : picture) {
            out.write(unit.length >> 8);
            out.write(unit.length);
            out.writeBytes(unit);
        }
        out.writeBytes(trailer);
        return out.toByteArray();
    }

    private static byte[] avc(List<byte[]> sequence, List<byte[]> picture, byte[] trailer) {
        return record(0xE0 | sequence.size(), sequence, picture, trailer);
    }

    @Test
    @DisplayName("adds the subset sequence parameter sets and the layer picture parameter sets, in record order")
    void merged() {
        var avc = avc(List.of(SPS), List.of(PPS), TRAILER);
        var mvc = record(1, List.of(SUBSET_SPS), List.of(LAYER_PPS), new byte[0]);
        assertArrayEquals(avc(List.of(SPS, SUBSET_SPS), List.of(PPS, LAYER_PPS), TRAILER),
                NalRecords.mergeAvc(avc, List.of(mvc)));
    }

    @Test
    @DisplayName("keeps each parameter set once, and returns the record itself when no layer adds one")
    void duplicates() {
        var avc = avc(List.of(SPS), List.of(PPS), TRAILER);
        var same = record(1, List.of(SPS), List.of(PPS), new byte[0]);
        assertSame(avc, NalRecords.mergeAvc(avc, List.of(same)));
        assertSame(avc, NalRecords.mergeAvc(avc, List.of()));
        var empty = record(1, List.of(new byte[0]), List.of(), new byte[0]);
        assertSame(avc, NalRecords.mergeAvc(avc, List.of(empty)), "an empty parameter set adds nothing");
    }

    @Test
    @DisplayName("takes the header from the first layer record when the track has no avcC")
    void withoutAvc() {
        var svc = record(1, List.of(SUBSET_SPS), List.of(LAYER_PPS), new byte[0]);
        var merged = NalRecords.mergeAvc(null, List.of(svc));
        assertArrayEquals(avc(List.of(SUBSET_SPS), List.of(LAYER_PPS), new byte[0]), merged);
    }

    @Test
    @DisplayName("reads 5 bits of count when a layer record sets the reserved bits of an avcC header")
    void reservedBits() {
        var avc = avc(List.of(SPS), List.of(PPS), new byte[0]);
        var styled = record(0xE1, List.of(SUBSET_SPS), List.of(), new byte[0]);
        assertArrayEquals(avc(List.of(SPS, SUBSET_SPS), List.of(PPS), new byte[0]),
                NalRecords.mergeAvc(avc, List.of(styled)));
    }

    @Test
    @DisplayName("skips records of another version or too short, and keeps what a truncated record held before its"
            + " end")
    void damaged() {
        var avc = avc(List.of(SPS), List.of(PPS), TRAILER);
        var version = record(1, List.of(SUBSET_SPS), List.of(), new byte[0]);
        version[0] = 2;
        assertSame(avc, NalRecords.mergeAvc(avc, Arrays.asList(version, new byte[3], null)));
        var mvc = record(1, List.of(SUBSET_SPS), List.of(), new byte[0]);
        var otherAvc = avc.clone();
        otherAvc[0] = 2;
        assertArrayEquals(record(0xE1, List.of(SUBSET_SPS), List.of(), new byte[0]),
                NalRecords.mergeAvc(otherAvc, List.of(mvc)), "an avcC of another version counts as none");
        assertArrayEquals(record(0xE1, List.of(SUBSET_SPS), List.of(), new byte[0]),
                NalRecords.mergeAvc(new byte[4], List.of(mvc)), "nor does an avcC too short");
        var full = record(1, List.of(SUBSET_SPS), List.of(LAYER_PPS), new byte[0]);
        // cut inside the length of the picture parameter set, then inside the set itself, then before its count
        for (var cut : new int[]{full.length - LAYER_PPS.length - 1, full.length - 1,
                full.length - LAYER_PPS.length - 3}) {
            var truncated = Arrays.copyOf(full, cut);
            assertArrayEquals(avc(List.of(SPS, SUBSET_SPS), List.of(PPS), TRAILER),
                    NalRecords.mergeAvc(avc, List.of(truncated)), "cut at " + cut);
        }
        var cutSequence = Arrays.copyOf(full, 6 + 2 + 2);
        assertSame(avc, NalRecords.mergeAvc(avc, List.of(cutSequence)), "a sequence parameter set cut short");
    }

    @Test
    @DisplayName("keeps the parameter sets of a truncated avcC and drops its trailer")
    void truncatedAvc() {
        var avc = avc(List.of(SPS), List.of(PPS), TRAILER);
        var cut = Arrays.copyOf(avc, 6 + 2 + SPS.length + 1 + 2 + 1);
        var mvc = record(1, List.of(SUBSET_SPS), List.of(), new byte[0]);
        assertArrayEquals(avc(List.of(SPS, SUBSET_SPS), List.of(), new byte[0]), NalRecords.mergeAvc(cut, List.of(mvc)));
    }
}

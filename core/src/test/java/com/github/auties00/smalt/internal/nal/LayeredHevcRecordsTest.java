package com.github.auties00.smalt.internal.nal;

import com.github.auties00.smalt.exception.MediaException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The records of multi-layer HEVC (MV-HEVC spatial video): an {@code lhvC} record (ISO/IEC 14496-15 clause
 * 9.6.3) appended to the track's {@code hvcC} so that a decoder loads every layer's parameter sets, the merged
 * record split by {@code nuh_layer_id} again, and the strict parse of an {@code lhvC}.
 */
@DisplayName("layered HEVC configuration records")
final class LayeredHevcRecordsTest {
    /**
     * A VPS, SPS and PPS of the base layer and an SPS and PPS of layer 1, with their two-byte NAL unit headers.
     */
    private static final byte[] VPS = {0x40, 0x01, 0x0C};

    private static final byte[] SPS = {0x42, 0x01, 0x01, 0x60};

    private static final byte[] PPS = {0x44, 0x01, (byte) 0xC1};

    private static final byte[] LAYER_SPS = {0x42, 0x09, 0x02};

    private static final byte[] LAYER_PPS = {0x44, 0x09, (byte) 0xC2, 0x05};

    /**
     * {@return arrays of NAL units, each array its type in the head byte, then its count and its units}
     */
    private static byte[] arrays(byte[]... units) {
        var out = new ByteArrayOutputStream();
        for (var unit : units) {
            out.write(0x80 | (unit[0] >> 1 & 0x3F));
            out.write(0);
            out.write(1);
            out.write(unit.length >> 8);
            out.write(unit.length);
            out.writeBytes(unit);
        }
        return out.toByteArray();
    }

    private static byte[] hvcC(int count, byte[] arrays) {
        var header = new byte[23];
        header[0] = 1;
        header[1] = 1;
        header[13] = (byte) 0xF0;
        header[15] = (byte) 0xFC;
        header[16] = (byte) 0xFD;
        header[17] = (byte) 0xF8;
        header[18] = (byte) 0xF8;
        header[21] = 0x0F;
        header[22] = (byte) count;
        var out = new ByteArrayOutputStream();
        out.writeBytes(header);
        out.writeBytes(arrays);
        return out.toByteArray();
    }

    /**
     * {@return an lhvC whose header carries the fields the split copies from the hvcC of {@link #hvcC}}
     */
    private static byte[] lhvC(int count, byte[] arrays) {
        var out = new ByteArrayOutputStream();
        out.writeBytes(new byte[]{1, (byte) 0xF0, 0, (byte) 0xFC, (byte) (0xC0 | 0x0F), (byte) count});
        out.writeBytes(arrays);
        return out.toByteArray();
    }

    @Test
    @DisplayName("an appended lhvC follows the base arrays, and the split gives both records back")
    void roundTrip() throws Exception {
        var base = hvcC(3, arrays(VPS, SPS, PPS));
        var layered = lhvC(2, arrays(LAYER_SPS, LAYER_PPS));
        var merged = NalRecords.appendLayeredHevc(base, layered);
        assertEquals(5, merged[22]);
        assertArrayEquals(hvcC(5, arrays(VPS, SPS, PPS, LAYER_SPS, LAYER_PPS)), merged);
        var split = NalRecords.splitLayeredHevc(merged);
        assertArrayEquals(base, split[0]);
        assertArrayEquals(layered, split[1]);
        var parsed = NalRecords.parseLayeredHevcStrict(split[1]);
        assertEquals(2, parsed.parameterSets().size(), "the parameter sets of the layer");
        assertEquals(4, parsed.lengthSize());
    }

    @Test
    @DisplayName("an array holding units of both layers is split unit by unit, and one of layer 1 alone leaves the"
            + " base")
    void mixedArrays() {
        var out = new ByteArrayOutputStream();
        // one array of two SPSs, base and layer 1, then one array of a layer 1 PPS alone
        out.writeBytes(new byte[]{(byte) 0xA1, 0, 2, 0, (byte) SPS.length});
        out.writeBytes(SPS);
        out.writeBytes(new byte[]{0, (byte) LAYER_SPS.length});
        out.writeBytes(LAYER_SPS);
        out.writeBytes(new byte[]{(byte) 0xA2, 0, 1, 0, (byte) LAYER_PPS.length});
        out.writeBytes(LAYER_PPS);
        var split = NalRecords.splitLayeredHevc(hvcC(2, out.toByteArray()));
        var base = new ByteArrayOutputStream();
        base.writeBytes(new byte[]{(byte) 0xA1, 0, 1, 0, (byte) SPS.length});
        base.writeBytes(SPS);
        assertArrayEquals(hvcC(1, base.toByteArray()), split[0]);
        var layered = new ByteArrayOutputStream();
        layered.writeBytes(new byte[]{(byte) 0xA1, 0, 1, 0, (byte) LAYER_SPS.length});
        layered.writeBytes(LAYER_SPS);
        layered.writeBytes(new byte[]{(byte) 0xA2, 0, 1, 0, (byte) LAYER_PPS.length});
        layered.writeBytes(LAYER_PPS);
        assertArrayEquals(lhvC(2, layered.toByteArray()), split[1]);
    }

    @Test
    @DisplayName("a record of the base layer alone, or with a unit too short for a header, is not split")
    void baseOnly() {
        var base = hvcC(3, arrays(VPS, SPS, PPS));
        var split = NalRecords.splitLayeredHevc(base);
        assertSame(base, split[0]);
        assertNull(split[1]);
        var stub = hvcC(1, new byte[]{(byte) 0xA0, 0, 1, 0, 1, 0x40});
        assertNull(NalRecords.splitLayeredHevc(stub)[1], "a one-byte unit belongs to the base layer");
    }

    @Test
    @DisplayName("truncated records and arrays past 255 leave the base record as it is")
    void damaged() {
        var base = hvcC(3, arrays(VPS, SPS, PPS));
        var layered = lhvC(2, arrays(LAYER_SPS, LAYER_PPS));
        assertSame(base, NalRecords.appendLayeredHevc(base, Arrays.copyOf(layered, 5)), "a short lhvC header");
        var shortBase = Arrays.copyOf(base, 20);
        assertSame(shortBase, NalRecords.appendLayeredHevc(shortBase, layered), "a short hvcC header");
        // an array whose head stops short, a unit length cut off, and a unit running past the end
        for (var cut : new int[]{layered.length - LAYER_PPS.length - 4, layered.length - LAYER_PPS.length - 1,
                layered.length - 1}) {
            assertSame(base, NalRecords.appendLayeredHevc(base, Arrays.copyOf(layered, cut)), "lhvC cut at " + cut);
        }
        assertSame(base, NalRecords.appendLayeredHevc(base, lhvC(253, arrays(LAYER_SPS, LAYER_PPS))),
                "a declared array count that runs past the record");
        var many = new byte[253 * 3];
        for (var array = 0; array < 253; array++) {
            many[array * 3] = (byte) 0xA1;
        }
        var full = hvcC(3, arrays(VPS, SPS, PPS));
        assertSame(full, NalRecords.appendLayeredHevc(full, lhvC(253, many)), "256 arrays do not fit");
        var truncated = Arrays.copyOf(base, base.length - 2);
        assertSame(truncated, NalRecords.splitLayeredHevc(truncated)[0]);
        assertNull(NalRecords.splitLayeredHevc(Arrays.copyOf(base, 10))[1]);
    }

    @Test
    @DisplayName("the strict parse of an lhvC refuses a truncated header and a length size of 3")
    void strict() {
        assertThrows(MediaException.Malformed.class, () -> NalRecords.parseLayeredHevcStrict(new byte[5]));
        var three = lhvC(2, arrays(LAYER_SPS, LAYER_PPS));
        three[4] = (byte) (0xC0 | 0x0E);
        assertThrows(MediaException.Malformed.class, () -> NalRecords.parseLayeredHevcStrict(three));
    }
}

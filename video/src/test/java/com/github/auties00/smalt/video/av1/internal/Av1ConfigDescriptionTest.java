package com.github.auties00.smalt.video.av1.internal;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.internal.codec.VideoConfigs;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.track.Packet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Holds the AV1 sequence header core's probe reads ({@code VideoConfigs.parseSequenceHeader}) to the decoder's own
 * parse of the same OBU, over every sequence header of the conformance streams.
 */
@DisplayName("AV1 sequence header description")
class Av1ConfigDescriptionTest {
    private static final int OBU_SEQUENCE_HEADER = 1;

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.github.auties00.smalt.video.av1.internal.Av1ConformanceTest#vectors")
    @DisplayName("describes the sequence as the decoder parses it")
    void agrees(Av1ConformanceTest.Vector vector) throws Exception {
        var headers = 0;
        for (var unit : units(vector)) {
            var offset = 0;
            while (offset < unit.length) {
                var header = unit[offset] & 0xFF;
                var type = (header >> 3) & 0xF;
                var start = offset + 1 + ((header & 4) != 0 ? 1 : 0);
                long size = 0;
                var shift = 0;
                if ((header & 2) != 0) {
                    int value;
                    do {
                        value = unit[start++] & 0xFF;
                        size |= (long) (value & 0x7F) << shift;
                        shift += 7;
                    } while ((value & 0x80) != 0);
                } else {
                    size = unit.length - start;
                }
                if (type == OBU_SEQUENCE_HEADER) {
                    headers++;
                    assertAgrees(unit, start, (int) size);
                }
                offset = start + (int) size;
            }
        }
        assertTrue(headers > 0, "the stream holds a sequence header");
    }

    private static void assertAgrees(byte[] unit, int start, int size) {
        var reader = new BitReader();
        reader.init(Arrays.copyOf(Arrays.copyOfRange(unit, start, start + size), size + 64), 0, size);
        var expected = new SequenceHeader();
        assertTrue(expected.parse(reader, false), "the decoder reads the sequence header");
        var actual = VideoConfigs.parseSequenceHeader(unit, start, size);
        assertNotNull(actual, "description of a sequence header the decoder reads");
        assertEquals(expected.profile, actual.profile(), "profile");
        assertEquals(expected.maxWidth, actual.maxWidth(), "maximum width");
        assertEquals(expected.maxHeight, actual.maxHeight(), "maximum height");
        assertEquals(8 + 2 * expected.hbd, actual.bitDepth(), "bit depth");
        assertEquals(expected.layout == SequenceHeader.LAYOUT_I400, actual.monochrome(), "monochrome");
        var subsampling = switch (expected.layout) {
            case SequenceHeader.LAYOUT_I444 -> "0,0";
            case SequenceHeader.LAYOUT_I422 -> "1,0";
            default -> "1,1";
        };
        assertEquals(subsampling, actual.subsamplingX() + "," + actual.subsamplingY(), "chroma subsampling");
        assertEquals(expected.pri, actual.primaries(), "color primaries");
        assertEquals(expected.trc, actual.transfer(), "transfer characteristics");
        assertEquals(expected.mtrx, actual.matrix(), "matrix coefficients");
        assertEquals(expected.colorRange, actual.fullRange(), "range");
    }

    private static List<byte[]> units(Av1ConformanceTest.Vector vector) throws Exception {
        var file = Conformance.vector("av1-" + vector.name());
        var units = new ArrayList<byte[]>();
        if (vector.name().endsWith(".mkv")) {
            try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
                demuxer.tracks().getFirst().codecConfig().ifPresent(config -> {
                    if (config.length > 4) {
                        units.add(Arrays.copyOfRange(config, 4, config.length));
                    }
                });
                for (Packet packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                    units.add(packet.data());
                }
            }
            return units;
        }
        var data = Files.readAllBytes(file);
        var pos = (data[6] & 0xFF) | (data[7] & 0xFF) << 8;
        while (pos + 12 <= data.length) {
            var size = (data[pos] & 0xFF) | (data[pos + 1] & 0xFF) << 8 | (data[pos + 2] & 0xFF) << 16
                    | (data[pos + 3] & 0xFF) << 24;
            pos += 12;
            units.add(Arrays.copyOfRange(data, pos, pos + size));
            pos += size;
        }
        return units;
    }
}

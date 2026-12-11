package com.github.auties00.smalt.capture.internal.convert;

import com.github.auties00.smalt.capture.CameraPixelFormat;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Oracle;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks the key-frame detection of passed-through camera frames against FFmpeg's parsers, frame by frame
 * over conformance streams split into the access units ffprobe reports, and the rewriting of
 * length-prefixed NAL units to the Annex B byte stream.
 */
@DisplayName("compressed camera frames")
class CompressedFramesTest {
    /**
     * An access unit of a stream and whether FFmpeg flags it as a key frame.
     */
    private record Unit(byte[] data, boolean key) {
    }

    /**
     * Splits a raw stream into the access units ffprobe reports, with their key flags.
     */
    private static List<Unit> units(byte[] stream, String vector) throws IOException {
        var csv = new String(Oracle.run(Oracle.Tool.FFPROBE, Duration.ofMinutes(1), List.of("-v", "error",
                "-select_streams", "v:0", "-show_entries", "packet=pos,size,flags", "-of", "csv=p=0",
                Conformance.vector(vector).toString())), StandardCharsets.US_ASCII);
        var units = new ArrayList<Unit>();
        for (var line : csv.strip().split("\\R")) {
            var fields = line.split(",");
            var size = Integer.parseInt(fields[0]);
            var position = Integer.parseInt(fields[1]);
            units.add(new Unit(Arrays.copyOfRange(stream, position, position + size), fields[2].startsWith("K")));
        }
        return units;
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "h264-netflix-Sintel_Weapon_1920x816_QP32.264, H264",
            "hevc-netflix-Sintel_Weapon_1920x816_QP32.265, HEVC"
    })
    @DisplayName("finds the key frames FFmpeg's parser flags, access unit by access unit")
    void keyFrames(String vector, CameraPixelFormat format) throws IOException {
        Oracle.assume(Oracle.Tool.FFPROBE);
        var stream = Files.readAllBytes(Conformance.vector(vector));
        var units = units(stream, vector);
        assertEquals(stream.length, units.stream().mapToInt(unit -> unit.data().length).sum(), "the units tile the stream");
        var keys = 0;
        for (var index = 0; index < units.size(); index++) {
            var unit = units.get(index);
            assertEquals(unit.key(), CompressedFrames.keyFrame(format, unit.data(), unit.data().length), "unit " + index);
            keys += unit.key() ? 1 : 0;
        }
        assertTrue(keys > 0 && keys < units.size(), "the stream mixes key and other frames");
    }

    /**
     * Splits an Annex B access unit into its NAL units.
     */
    private static List<byte[]> nalUnits(byte[] unit) {
        var starts = new ArrayList<int[]>();
        for (var index = 2; index < unit.length; index++) {
            if (unit[index] == 1 && unit[index - 1] == 0 && unit[index - 2] == 0) {
                var codeStart = index >= 3 && unit[index - 3] == 0 ? index - 3 : index - 2;
                starts.add(new int[]{codeStart, index + 1});
            }
        }
        var nals = new ArrayList<byte[]>();
        for (var index = 0; index < starts.size(); index++) {
            var end = index + 1 < starts.size() ? starts.get(index + 1)[0] : unit.length;
            nals.add(Arrays.copyOfRange(unit, starts.get(index)[1], end));
        }
        return nals;
    }

    private static byte[] lengthPrefixed(List<byte[]> nals, int lengthSize) {
        var out = new ByteArrayOutputStream();
        for (var nal : nals) {
            for (var shift = 8 * (lengthSize - 1); shift >= 0; shift -= 8) {
                out.write(nal.length >>> shift);
            }
            out.writeBytes(nal);
        }
        return out.toByteArray();
    }

    private static byte[] annexB(List<byte[]> nals) {
        var out = new ByteArrayOutputStream();
        for (var nal : nals) {
            out.writeBytes(new byte[]{0, 0, 0, 1});
            out.writeBytes(nal);
        }
        return out.toByteArray();
    }

    @Test
    @DisplayName("rewrites length-prefixed NAL units of every length size to Annex B, parameter sets first")
    void toAnnexB() throws IOException {
        Oracle.assume(Oracle.Tool.FFPROBE);
        var vector = "h264-netflix-Sintel_Weapon_1920x816_QP32.264";
        var units = units(Files.readAllBytes(Conformance.vector(vector)), vector);
        var first = nalUnits(units.getFirst().data());
        var parameterSets = first.stream().filter(nal -> (nal[0] & 0x1F) == 7 || (nal[0] & 0x1F) == 8).toList();
        assertEquals(2, parameterSets.size(), "the first access unit carries an SPS and a PPS");
        for (var unit : units.subList(0, 12)) {
            var nals = nalUnits(unit.data());
            for (var lengthSize : new int[]{2, 4}) {
                var prefixed = lengthPrefixed(nals, lengthSize);
                assertArrayEquals(annexB(nals), CompressedFrames.toAnnexB(prefixed, prefixed.length, lengthSize, List.of()));
                var withSets = new ArrayList<>(parameterSets);
                withSets.addAll(nals);
                assertArrayEquals(annexB(withSets), CompressedFrames.toAnnexB(prefixed, prefixed.length, lengthSize, parameterSets));
            }
        }
        var tiny = lengthPrefixed(List.of(new byte[]{0x65, 1, 2}), 1);
        assertArrayEquals(new byte[]{0, 0, 0, 1, 0x65, 1, 2}, CompressedFrames.toAnnexB(tiny, tiny.length, 1, List.of()));
    }

    @Test
    @DisplayName("stops at a truncated or empty NAL unit and refuses other length sizes")
    void malformed() {
        var prefixed = lengthPrefixed(List.of(new byte[]{0x65, 9}, new byte[]{0x41, 7, 7}), 4);
        var truncated = Arrays.copyOf(prefixed, prefixed.length - 1);
        assertArrayEquals(new byte[]{0, 0, 0, 1, 0x65, 9}, CompressedFrames.toAnnexB(truncated, truncated.length, 4, List.of()));
        var zero = new byte[]{0, 0, 0, 0, 0, 0, 0, 2, 0x65, 1};
        assertArrayEquals(new byte[0], CompressedFrames.toAnnexB(zero, zero.length, 4, List.of()));
        assertArrayEquals(new byte[0], CompressedFrames.toAnnexB(prefixed, 3, 4, List.of()));
        assertThrows(IllegalArgumentException.class, () -> CompressedFrames.toAnnexB(prefixed, prefixed.length, 3, List.of()));
    }

    @Test
    @DisplayName("every Motion-JPEG frame is a key frame; a start code without a NAL header is not")
    void edges() {
        assertTrue(CompressedFrames.keyFrame(CameraPixelFormat.MJPEG, new byte[0], 0));
        assertTrue(CompressedFrames.keyFrame(CameraPixelFormat.H264, new byte[]{0, 0, 1, 0x65}, 4));
        assertFalse(CompressedFrames.keyFrame(CameraPixelFormat.H264, new byte[]{0, 0, 1, 0x65}, 3));
        assertFalse(CompressedFrames.keyFrame(CameraPixelFormat.H264, new byte[]{0, 1, 0x65}, 3));
        assertFalse(CompressedFrames.keyFrame(CameraPixelFormat.H264, new byte[]{0, 0, 1, 0x41}, 4));
        assertTrue(CompressedFrames.keyFrame(CameraPixelFormat.HEVC, new byte[]{0, 0, 0, 1, 0x26, 1}, 6));
        assertFalse(CompressedFrames.keyFrame(CameraPixelFormat.HEVC, new byte[]{0, 0, 0, 1, 0x02, 1}, 6));
        assertThrows(IllegalArgumentException.class, () -> CompressedFrames.keyFrame(CameraPixelFormat.YUV420, new byte[0], 0));
    }
}

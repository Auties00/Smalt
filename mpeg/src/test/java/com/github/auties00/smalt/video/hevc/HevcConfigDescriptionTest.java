package com.github.auties00.smalt.video.hevc;

import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.internal.codec.VideoConfigs;
import com.github.auties00.smalt.internal.nal.NalUnits;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.video.h264.internal.H264BitReader;
import com.github.auties00.smalt.video.hevc.internal.HevcSps;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Holds the description core's probe reads from an HEVC sequence parameter set ({@code VideoConfigs.hevcSps}) to the
 * decoder's own parse of the same set, over every base-layer set of the conformance streams.
 */
@DisplayName("HEVC sequence parameter set description")
class HevcConfigDescriptionTest {
    @Nested
    @DisplayName("version 1 streams")
    class Version1 {
        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.smalt.video.hevc.HevcConformanceTest#all")
        @DisplayName("describe the picture as the decoder parses it")
        void agrees(HevcConformanceTest.Vector vector) throws Exception {
            assertAgrees(HevcConformanceTest.bitstream(vector));
        }
    }

    @Nested
    @DisplayName("range extension streams")
    class RangeExtensions {
        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.smalt.video.hevc.HevcRextConformanceTest#all")
        @DisplayName("describe the picture as the decoder parses it")
        void agrees(HevcRextConformanceTest.Vector vector) throws Exception {
            assertAgrees(HevcRextConformanceTest.bitstream(vector));
        }
    }

    private static void assertAgrees(byte[] stream) throws Exception {
        var sets = 0;
        for (var unit : NalUnits.splitAnnexB(stream)) {
            if (unit.length < 3 || ((unit[0] >> 1) & 0x3F) != 33 || (((unit[0] & 1) << 5) | ((unit[1] >> 3) & 0x1F)) != 0) {
                continue;
            }
            sets++;
            var rbsp = NalUnits.unescape(unit, 2, unit.length - 2);
            var reader = new H264BitReader();
            reader.init(Arrays.copyOf(rbsp, rbsp.length + H264BitReader.PADDING), 0, rbsp.length);
            var expected = HevcSps.parse(reader);
            var info = VideoConfigs.hevcSps(unit);
            assertNotNull(info, "description of a set the decoder reads");
            assertEquals(expected.width - expected.cropLeft - expected.cropRight, info.width(), "width");
            assertEquals(expected.height - expected.cropTop - expected.cropBottom, info.height(), "height");
            assertEquals(expected.bitDepthLuma, info.bitDepth(), "bit depth");
            assertEquals(chroma(expected.chromaFormatIdc), info.chroma(), "chroma format");
            assertEquals(expected.levelIdc, info.level(), "level");
            if (expected.sarWidth > 0 && expected.sarHeight > 0) {
                assertEquals(new Rational(expected.sarWidth, expected.sarHeight).reduce(), info.sampleAspect(),
                        "sample aspect ratio");
            }
            if (expected.timingInfoPresent && expected.numUnitsInTick > 0 && expected.timeScale > 0) {
                assertNotNull(info.frameRate(), "frame rate of the timing information");
            }
        }
        assertTrue(sets > 0, "the stream holds a sequence parameter set");
    }

    private static ChromaFormat chroma(int idc) {
        return switch (idc) {
            case 0 -> ChromaFormat.MONOCHROME;
            case 2 -> ChromaFormat.YUV422;
            case 3 -> ChromaFormat.YUV444;
            default -> ChromaFormat.YUV420;
        };
    }
}

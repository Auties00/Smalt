package com.github.auties00.smalt.video.h264;

import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.internal.codec.VideoConfigs;
import com.github.auties00.smalt.internal.nal.NalUnits;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.video.h264.internal.H264BitReader;
import com.github.auties00.smalt.video.h264.internal.H264Sps;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Holds the description core's probe reads from an H.264 sequence parameter set ({@code VideoConfigs.avcSps}) to the
 * decoder's own parse of the same set, over every set of the conformance streams.
 */
@DisplayName("H.264 sequence parameter set description")
class H264ConfigDescriptionTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("com.github.auties00.smalt.video.h264.H264ConformanceTest#decodable")
    @DisplayName("describes the picture as the decoder parses it")
    void agrees(H264ConformanceTest.Vector vector) throws Exception {
        var sets = 0;
        for (var unit : NalUnits.splitAnnexB(H264ConformanceTest.bitstream(vector))) {
            if (unit.length < 2 || (unit[0] & 0x1F) != 7) {
                continue;
            }
            sets++;
            var rbsp = NalUnits.unescape(unit, 1, unit.length - 1);
            var expected = H264Sps.parse(Arrays.copyOf(rbsp, rbsp.length + H264BitReader.PADDING), 0, rbsp.length);
            var info = VideoConfigs.avcSps(unit);
            assertNotNull(info, "description of a set the decoder reads");
            assertEquals(expected.croppedWidth(), info.width(), "width");
            assertEquals(expected.croppedHeight(), info.height(), "height");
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

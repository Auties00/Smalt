package com.github.auties00.smalt.image.heic.internal;

import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.heic.HeicCodec;
import com.github.auties00.smalt.video.h264.encoder.H264Profile;
import com.github.auties00.smalt.video.hevc.encoder.HevcProfile;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the coding choices of HEIC images and sequences: every HEVC and AVC profile can code the depth and chroma
 * format it is chosen for, the still picture profiles are used where they exist, and the brands follow the codec.
 */
@DisplayName("HEIC coding choices")
class HeicCodingTest {
    @ParameterizedTest(name = "{0} {1}-bit still {2}: {3}")
    @CsvSource({
            "MONOCHROME, 8, true, MONOCHROME", "MONOCHROME, 10, false, MONOCHROME_10",
            "MONOCHROME, 12, true, MONOCHROME_12",
            "YUV420, 8, true, MAIN_STILL_PICTURE", "YUV420, 8, false, MAIN",
            "YUV420, 10, true, MAIN_10_STILL_PICTURE", "YUV420, 10, false, MAIN_10",
            "YUV420, 12, true, MAIN_12", "YUV420, 12, false, MAIN_12",
            "YUV422, 8, true, MAIN_444_STILL_PICTURE", "YUV422, 8, false, MAIN_422_10",
            "YUV422, 10, true, MAIN_444_10", "YUV422, 10, false, MAIN_422_10",
            "YUV422, 12, true, MAIN_422_12",
            "YUV444, 8, true, MAIN_444_STILL_PICTURE", "YUV444, 8, false, MAIN_444",
            "YUV444, 10, true, MAIN_444_10", "YUV444, 12, false, MAIN_444_12"
    })
    @DisplayName("the HEVC profile is the tightest of the depth and chroma format, a still picture one where it exists")
    void hevc(ChromaFormat format, int depth, boolean still, HevcProfile expected) {
        var profile = HeicCoding.hevcProfile(depth, format, still);
        assertEquals(expected, profile);
        assertTrue(profile.supportsChromaFormat(format));
        assertTrue(profile.maxBitDepth() >= depth);
        if (profile.stillPicture()) {
            assertTrue(still, "a still picture profile codes still images only");
        }
    }

    @ParameterizedTest(name = "{0} {1}-bit lossless {2}: {3}")
    @CsvSource({
            "MONOCHROME, 8, false, HIGH", "MONOCHROME, 10, false, HIGH_10", "MONOCHROME, 12, false, HIGH_444_PREDICTIVE",
            "YUV420, 8, false, HIGH", "YUV420, 10, false, HIGH_10", "YUV420, 12, false, HIGH_444_PREDICTIVE",
            "YUV420, 8, true, HIGH_444_PREDICTIVE", "YUV422, 8, false, HIGH_422", "YUV422, 10, false, HIGH_422",
            "YUV422, 12, false, HIGH_444_PREDICTIVE", "YUV444, 8, false, HIGH_444_PREDICTIVE"
    })
    @DisplayName("the AVC profile is the smallest of the High family that codes the format, depth and losslessness")
    void avc(ChromaFormat format, int depth, boolean lossless, H264Profile expected) {
        assertEquals(expected, HeicCoding.avcProfile(depth, format, lossless));
    }

    @Test
    @DisplayName("the brands follow the codec, heix for the HEVC images that are not 8-bit 4:2:0")
    void brands() {
        assertEquals(List.of("mif1", "heic", "miaf"), HeicCoding.stillBrands(HeicCodec.HEVC, false));
        assertEquals(List.of("mif1", "heix", "miaf"), HeicCoding.stillBrands(HeicCodec.HEVC, true));
        assertEquals(List.of("mif1", "avci", "miaf"), HeicCoding.stillBrands(HeicCodec.AVC, true));
        assertEquals(List.of("avci", "mif1", "miaf", "msf1", "avcs", "iso8"),
                HeicCoding.sequenceBrands(HeicCodec.AVC, false));
        assertEquals(List.of("heix", "mif1", "miaf", "msf1", "hevx", "iso8"),
                HeicCoding.sequenceBrands(HeicCodec.HEVC, true));
        assertTrue(HeicCoding.extended(8, ChromaFormat.MONOCHROME));
        assertTrue(HeicCoding.extended(12, ChromaFormat.YUV420));
        assertFalse(HeicCoding.extended(8, ChromaFormat.YUV420));
        assertEquals("avc1", HeicCoding.itemType(HeicCodec.AVC));
        assertEquals("hvcC", HeicCoding.configurationType(HeicCodec.HEVC));
    }
}

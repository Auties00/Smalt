package com.github.auties00.smalt.video.behavior;

import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.video.VideoEncoderOptions;
import com.github.auties00.smalt.video.VideoEncoders;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The profile the registry's H.264 and HEVC encoders take when the options name a chroma format and a bit depth
 * but no profile: the least capable profile that codes them, as the configuration record declares it.
 */
@DisplayName("profiles of the mpeg video encoders")
final class MpegVideoEncoderProfilesTest {
    private static VideoEncoderOptions options(ChromaFormat chroma, int depth) {
        return VideoEncoderOptions.of(64, 48, new Rational(25, 1), 400_000).toBuilder().chromaFormat(chroma)
                .bitDepth(depth).build();
    }

    private static int chromaFormatIdc(ChromaFormat chroma) {
        return switch (chroma) {
            case MONOCHROME -> 0;
            case YUV420 -> 1;
            case YUV422 -> 2;
            default -> 3;
        };
    }

    private static byte[] record(Codec codec, VideoEncoderOptions options) throws Exception {
        try (var encoder = VideoEncoders.create(codec, options)) {
            return encoder.codecConfig().orElseThrow();
        }
    }

    @ParameterizedTest(name = "{0} at {1} bits: profile_idc {2}")
    @CsvSource({"YUV420, 10, 110", "YUV420, 12, 244", "MONOCHROME, 8, 100", "MONOCHROME, 10, 110",
            "MONOCHROME, 12, 244", "YUV422, 10, 122", "YUV422, 12, 244", "YUV444, 8, 244"})
    @DisplayName("H.264 takes the least capable profile of the chroma format and the bit depth above 8-bit 4:2:0")
    void h264(ChromaFormat chroma, int depth, int profile) throws Exception {
        var avcC = record(Codec.H264, options(chroma, depth));
        assertEquals(profile, avcC[1] & 0xFF, "AVCProfileIndication");
        if (profile >= 100) {
            // the chroma format and the bit depths of the High profiles' extension of the record
            var end = avcC.length;
            assertEquals(chromaFormatIdc(chroma), avcC[end - 4] & 3, "chroma_format");
            assertEquals(depth - 8, avcC[end - 3] & 7, "bit_depth_luma_minus8");
        }
    }

    /**
     * The flags of the format range extensions profiles in the record's general constraint flags, from
     * {@code general_max_12bit_constraint_flag} to {@code general_max_monochrome_constraint_flag} (H.265 A.3.5).
     */
    @ParameterizedTest(name = "{0} at {1} bits: profile_idc {2}, flags {3}")
    @CsvSource({"YUV420, 8, 1, ''", "MONOCHROME, 8, 4, 111111", "MONOCHROME, 10, 4, 110111",
            "MONOCHROME, 12, 4, 100111", "YUV422, 10, 4, 110100", "YUV422, 12, 4, 100100", "YUV444, 8, 4, 111000",
            "YUV444, 10, 4, 110000", "YUV444, 12, 4, 100000"})
    @DisplayName("HEVC takes the least capable profile of the chroma format and the bit depth")
    void hevc(ChromaFormat chroma, int depth, int profile, String flags) throws Exception {
        var hvcC = record(Codec.HEVC, options(chroma, depth));
        assertEquals(profile, hvcC[1] & 0x1F, "general_profile_idc");
        if (!flags.isEmpty()) {
            // bits 3 to 0 of the first constraint byte, then bits 7 and 6 of the second
            var bits = (hvcC[6] & 0x0F) << 2 | (hvcC[7] & 0xC0) >>> 6;
            assertEquals(flags, String.format("%6s", Integer.toBinaryString(bits)).replace(' ', '0'),
                    "max_12bit, max_10bit, max_8bit, max_422chroma, max_420chroma, max_monochrome");
        }
        assertEquals(chromaFormatIdc(chroma), hvcC[16] & 3, "chromaFormat");
        assertEquals(depth - 8, hvcC[17] & 7, "bitDepthLumaMinus8");
    }

    @Test
    @DisplayName("an HEVC encoder without periodic key frames codes one key frame and keeps its profile")
    void hevcWithoutPeriodicKeyframes() throws Exception {
        var options = options(ChromaFormat.YUV420, 8).toBuilder().noPeriodicKeyframes().build();
        var hvcC = record(Codec.HEVC, options);
        assertEquals(1, hvcC[1] & 0x1F);
    }
}

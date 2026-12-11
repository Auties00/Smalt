package com.github.auties00.smalt.video.av1.internal.encoder;

import com.github.auties00.smalt.video.av1.internal.SequenceHeader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers intra block copy in the still encoder: on a list view with repeated items the frame allows
 * it and its blocks use it, every stream decodes with the module's decoder to exactly the encoder's
 * reconstruction at every speed that searches it, in every picture format, tile layout and at the
 * lossless quantizer, the list costs fewer bits at the same quality than without the tool, and a
 * frame whose blocks cannot use it drops the allowance and keeps its in-loop filters.
 */
class IntraBlockCopyTest {
    private record Result(byte[] obus, boolean allowIntrabc, int loopFilterLevel, double psnr) {
    }

    private static Result encode(StillTesting.Planes planes, StillSettings settings) throws Exception {
        var holder = new StillFrameEncoder[1];
        var obus = StillTesting.encode(planes, settings, holder);
        try (var encoder = holder[0]) {
            var decoded = StillTesting.decode(obus, planes.width(), planes.height());
            assertNull(StillTesting.firstDifference(decoded, encoder.reconstruction(), planes));
            var header = encoder.header();
            return new Result(obus, header.allowIntrabc, header.loopfilterLevelY[0] + header.loopfilterLevelY[1],
                    StillTesting.psnr(planes, decoded));
        }
    }

    private static StillSettings screenSettings(int q, int speed) {
        return StillSettings.of(q, speed).screenContent(true).threads(1).reducedHeader(true);
    }

    @ParameterizedTest(name = "layout {0} depth {1} q{2} speed {3}")
    @DisplayName("a list of repeated items uses intra block copy and decodes to the reconstruction")
    @CsvSource({"1, 8, 100, 6", "1, 8, 40, 6", "1, 8, 180, 6", "1, 8, 100, 0", "1, 8, 100, 8", "3, 8, 100, 6",
            "2, 10, 100, 6", "0, 12, 100, 6", "1, 10, 60, 4", "1, 8, 0, 6", "3, 8, 0, 6"})
    void textPage(int layout, int depth, int q, int speed) throws Exception {
        var planes = StillTesting.textPage(448, 256, layout, depth, 5);
        var result = encode(planes, screenSettings(q, speed));
        System.out.printf("list layout %d %d-bit q%d s%d: %d bytes, %.2f dB%n", layout, depth, q, speed,
                result.obus().length, result.psnr());
        assertTrue(result.allowIntrabc(), "the frame allows intra block copy");
        assertEquals(0, result.loopFilterLevel(), "a frame that allows intra block copy has no deblocking");
        assertTrue(result.psnr() >= (q == 0 ? 99 : 30), "psnr " + result.psnr());
    }

    @ParameterizedTest(name = "{0}x{1} tiles")
    @DisplayName("tiles copy from their own area only and decode to the reconstruction")
    @CsvSource({"1, 0", "0, 1", "1, 1", "2, 2"})
    void tiles(int colsLog2, int rowsLog2) throws Exception {
        var planes = StillTesting.textPage(640, 384, SequenceHeader.LAYOUT_I420, 8, 9);
        var settings = screenSettings(100, 6).tiles(colsLog2, rowsLog2).threads(0);
        var result = encode(planes, settings);
        assertTrue(result.allowIntrabc());
        assertTrue(result.psnr() >= 30, "psnr " + result.psnr());
    }

    @Test
    @DisplayName("the list costs fewer bits at the same quality with intra block copy than without it")
    void gain() throws Exception {
        var planes = StillTesting.textPage(448, 256, SequenceHeader.LAYOUT_I420, 8, 5);
        int[] quantizers = {40, 100, 180};
        var with = new Result[quantizers.length];
        var without = new Result[quantizers.length];
        for (var i = 0; i < quantizers.length; i++) {
            with[i] = encode(planes, screenSettings(quantizers[i], 6));
            var settings = screenSettings(quantizers[i], 6);
            settings.intrabc = false;
            without[i] = encode(planes, settings);
            assertTrue(with[i].allowIntrabc());
            assertFalse(without[i].allowIntrabc());
            System.out.printf("q%d: with intra block copy %d bytes at %.2f dB, without %d bytes at %.2f dB%n",
                    quantizers[i], with[i].obus().length, with[i].psnr(), without[i].obus().length,
                    without[i].psnr());
        }
        // each point of the curve with the tool against the curve without it at the same quality,
        // interpolated linearly between its quantizers (from the finest down)
        for (var point : with) {
            var bytes = (double) without[0].obus().length;
            if (point.psnr() <= without[without.length - 1].psnr()) {
                bytes = without[without.length - 1].obus().length;
            } else {
                for (var i = 0; i + 1 < without.length; i++) {
                    var hi = without[i];
                    var lo = without[i + 1];
                    if (point.psnr() <= hi.psnr() && point.psnr() >= lo.psnr()) {
                        var fraction = (point.psnr() - lo.psnr()) / (hi.psnr() - lo.psnr());
                        bytes = lo.obus().length + fraction * (hi.obus().length - lo.obus().length);
                        break;
                    }
                }
            }
            assertTrue(point.obus().length <= 0.95 * bytes, point.obus().length + " bytes at " + point.psnr()
                    + " dB, " + bytes + " without the tool");
        }
    }

    @Test
    @DisplayName("a frame whose blocks use no intra block copy drops the allowance and keeps its filters")
    void unused() throws Exception {
        // one row of four superblocks: no source lies four superblocks before any block
        var planes = StillTesting.textPage(256, 64, SequenceHeader.LAYOUT_I420, 8, 5);
        var result = encode(planes, screenSettings(140, 6));
        assertFalse(result.allowIntrabc(), "no block can use intra block copy");
        assertTrue(result.loopFilterLevel() > 0, "the deblocking filter stays on");
        assertTrue(result.psnr() >= 30, "psnr " + result.psnr());
    }

    @Test
    @DisplayName("the speeds that search no palette search no intra block copy")
    void fastestSpeeds() throws Exception {
        var planes = StillTesting.textPage(448, 256, SequenceHeader.LAYOUT_I420, 8, 5);
        assertFalse(encode(planes, screenSettings(100, 9)).allowIntrabc());
    }
}

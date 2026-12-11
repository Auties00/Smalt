package com.github.auties00.smalt.video.hevc.encoder;

import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.video.hevc.internal.ScalingList;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the coding tools of the HEVC encoder beyond the defaults (G248): asymmetric motion partitions, scaling
 * lists, explicit weighted prediction and tiles. Every stream is decoded by Smalt's decoder, ffmpeg and the HM
 * reference decoder, which must verify the MD5 hash of every picture and agree sample for sample; the signaling is
 * read back with Smalt's parameter set and slice header parsers, and each tool is checked to do what it is for.
 */
@DisplayName("HEVC encoder coding tools")
class HevcEncoderCodingToolsTest {
    private static HevcEncoderOptions.Builder base() {
        return HevcEncoderOptions.builder().rateControl(HevcRateControl.CONSTANT_QUALITY).quality(30)
                .pictureHash(HevcPictureHash.MD5).packetFormat(HevcPacketFormat.ANNEX_B);
    }

    /**
     * Returns a sequence of textured pictures whose bands of four rows at the top of every 16 rows move right
     * while the other rows move left: the motion of every 16x16 block changes a quarter of the way down, which the
     * asymmetric partitioning 2NxnU fits exactly.
     */
    static List<Picture> quarterMotion(int width, int height, int frames) {
        var random = new Random(7);
        var texture = new int[(width + 64) * height];
        for (var i = 0; i < texture.length; i++) {
            texture[i] = 40 + random.nextInt(170);
        }
        var stride = width + 64;
        var pictures = new ArrayList<Picture>();
        for (var f = 0; f < frames; f++) {
            var luma = new int[width * height];
            for (var y = 0; y < height; y++) {
                var shift = (y & 15) < 4 ? 32 - 3 * f : 32 + 3 * f;
                for (var x = 0; x < width; x++) {
                    luma[y * width + x] = texture[y * stride + Math.clamp(x + shift, 0, stride - 1)];
                }
            }
            var chroma = new int[width * height / 2];
            Arrays.fill(chroma, 128);
            pictures.add(HevcEncoderHarness.planar(width, height, 8, luma, chroma));
        }
        return pictures;
    }

    @Nested
    @DisplayName("asymmetric motion partitions")
    class Asymmetric {
        @ParameterizedTest(name = "{0}")
        @EnumSource(value = HevcEncoderSpeed.class, names = {"BALANCED", "SLOW"})
        @DisplayName("amp_enabled_flag is set and every decoder reconstructs the encoder's pictures")
        void decodes(HevcEncoderSpeed speed) throws Exception {
            var options = base().asymmetricPartitions(true).speed(speed).bFrames(2).keyframeInterval(8).build();
            var pictures = quarterMotion(96, 64, 6);
            var encoded = HevcEncoderHarness.encode(96, 64, options, pictures);
            assertTrue(HevcToolsHarness.parse(encoded.annexB()).sps().ampEnabled, "amp_enabled_flag");
            HevcToolsHarness.decodeEverywhere("amp-" + speed, encoded, "yuv420p", pictures.size());
        }

        @Test
        @DisplayName("they code motion that changes a quarter of the way into a block in fewer bits")
        void compresses() throws Exception {
            var pictures = quarterMotion(128, 64, 3);
            var options = base().speed(HevcEncoderSpeed.BALANCED).bFrames(0).build();
            var symmetric = HevcEncoderHarness.encode(128, 64, options, pictures);
            var asymmetric = HevcEncoderHarness.encode(128, 64,
                    options.toBuilder().asymmetricPartitions(true).build(), pictures);
            var symmetricBytes = symmetric.packets().stream().skip(1).mapToLong(p -> p.size()).sum();
            var asymmetricBytes = asymmetric.packets().stream().skip(1).mapToLong(p -> p.size()).sum();
            assertTrue(asymmetricBytes < 0.97 * symmetricBytes, "P pictures with asymmetric partitions take "
                    + asymmetricBytes + " bytes, without " + symmetricBytes);
            HevcToolsHarness.decodeEverywhere("amp-compress", asymmetric, "yuv420p", pictures.size());
        }

        @Test
        @DisplayName("the flag is off by default")
        void off() throws Exception {
            var encoded = HevcEncoderHarness.encode(64, 64, base().build(), HevcEncoderHarness.sequence(64, 64, 2, 1));
            assertFalse(HevcToolsHarness.parse(encoded.annexB()).sps().ampEnabled);
            assertFalse(HevcEncoderOptions.defaults().asymmetricPartitions());
        }
    }

    @Nested
    @DisplayName("scaling lists")
    class Scaling {
        /** Lists that differ from the defaults: steep luma lists, one list copied from another, flat chroma. */
        static HevcScalingLists customLists() {
            var steep4 = new int[16];
            for (var i = 0; i < 16; i++) {
                steep4[i] = 12 + 4 * ((i % 4) + (i / 4));
            }
            var steep8 = new int[64];
            for (var i = 0; i < 64; i++) {
                steep8[i] = Math.min(255, 14 + 3 * ((i % 8) + (i / 8)) * ((i % 8) + (i / 8)));
            }
            var flat = new int[64];
            Arrays.fill(flat, 16);
            return HevcScalingLists.defaults()
                    .withList(4, true, 0, steep4)
                    .withList(4, false, 0, steep4)
                    .withList(8, true, 0, steep8)
                    .withList(16, true, 0, steep8, 9)
                    .withList(16, false, 0, steep8, 9)
                    .withList(32, true, 0, steep8, 200)
                    .withList(8, true, 1, flat)
                    .withList(8, true, 2, flat);
        }

        @Test
        @DisplayName("the default lists are signaled by the flag alone and every decoder reconstructs the pictures")
        void defaults() throws Exception {
            var options = base().scalingLists(HevcScalingLists.defaults()).bFrames(1).keyframeInterval(4).build();
            var pictures = HevcEncoderHarness.sequence(96, 64, 5, 3);
            var encoded = HevcEncoderHarness.encode(96, 64, options, pictures);
            var sps = HevcToolsHarness.parse(encoded.annexB()).sps();
            assertTrue(sps.scalingListEnabled, "scaling_list_enabled_flag");
            assertSameFactors(HevcScalingLists.defaults(), sps.scalingList);
            HevcToolsHarness.decodeEverywhere("scaling-default", encoded, "yuv420p", pictures.size());
        }

        @Test
        @DisplayName("custom lists are coded in scaling_list_data, parse back to their factors and decode everywhere")
        void custom() throws Exception {
            var lists = customLists();
            var options = base().scalingLists(lists).bFrames(1).keyframeInterval(4).build();
            var pictures = HevcEncoderHarness.sequence(96, 64, 5, 4);
            var encoded = HevcEncoderHarness.encode(96, 64, options, pictures);
            var sps = HevcToolsHarness.parse(encoded.annexB()).sps();
            assertTrue(sps.scalingListEnabled, "scaling_list_enabled_flag");
            assertSameFactors(lists, sps.scalingList);
            HevcToolsHarness.decodeEverywhere("scaling-custom", encoded, "yuv420p", pictures.size());
        }

        @Test
        @DisplayName("4:4:4 video takes its 32x32 chroma lists from the 16x16 ones")
        void chroma444() throws Exception {
            var options = base().profile(HevcProfile.MAIN_444).chromaFormat(ChromaFormat.YUV444)
                    .scalingLists(customLists()).bFrames(0).keyframeInterval(4).build();
            var pictures = HevcEncoderRangeExtensionTest.sequence(64, 64, 3, 5, 8, ChromaFormat.YUV444);
            var encoded = HevcEncoderHarness.encode(64, 64, options, pictures);
            HevcToolsHarness.decodeEverywhere("scaling-444", encoded, "yuv444p", pictures.size());
        }

        @Test
        @DisplayName("the default lists, which weigh the high frequencies up, cost fewer bits than flat quantization")
        void coarser() throws Exception {
            var pictures = HevcEncoderHarness.sequence(128, 64, 3, 6);
            var flat = HevcEncoderHarness.encode(128, 64, base().bFrames(0).build(), pictures);
            var weighted = HevcEncoderHarness.encode(128, 64,
                    base().bFrames(0).scalingLists(HevcScalingLists.defaults()).build(), pictures);
            assertTrue(weighted.bytes() < flat.bytes(), weighted.bytes() + " bytes with the default lists, "
                    + flat.bytes() + " without");
        }

        @Test
        @DisplayName("lists are validated, copied and compared by value")
        void api() {
            var lists = HevcScalingLists.defaults();
            assertThrows(IllegalArgumentException.class, () -> lists.withList(2, true, 0, new int[16]));
            assertThrows(IllegalArgumentException.class, () -> lists.withList(32, true, 1, new int[64]));
            assertThrows(IllegalArgumentException.class, () -> lists.withList(8, true, 0, new int[16]));
            var zero = new int[64];
            assertThrows(IllegalArgumentException.class, () -> lists.withList(8, true, 0, zero));
            var weights = new int[64];
            Arrays.fill(weights, 20);
            assertThrows(IllegalArgumentException.class, () -> lists.withList(8, true, 0, weights, 30));
            assertThrows(IllegalArgumentException.class, () -> lists.withList(16, true, 0, weights, 256));
            var changed = lists.withList(16, false, 2, weights, 30);
            assertEquals(30, changed.dcWeight(16, false, 2));
            assertEquals(16, lists.dcWeight(16, false, 2), "the original is unchanged");
            assertArrayEquals(weights, changed.list(16, false, 2));
            assertNotEquals(lists, changed);
            assertEquals(changed, lists.withList(16, false, 2, weights.clone(), 30));
            assertEquals(changed.hashCode(), lists.withList(16, false, 2, weights.clone(), 30).hashCode());
            changed.list(16, false, 2)[0] = 99;
            assertEquals(20, changed.list(16, false, 2)[0], "lists are returned as copies");
            assertEquals(16, lists.list(4, true, 1)[5]);
            assertEquals(115, lists.list(8, true, 0)[63], "Table 7-6");
            assertEquals(91, lists.list(32, false, 0)[63], "Table 7-6");
            assertTrue(HevcEncoderOptions.defaults().scalingLists().isEmpty());
            assertTrue(HevcEncoderOptions.builder().scalingLists(lists).flatQuantization().build().scalingLists()
                    .isEmpty());
        }

        /** Checks that the factors a decoder derives from the lists equal those the lists define (7.4.5). */
        private static void assertSameFactors(HevcScalingLists expected, ScalingList actual) {
            for (var sizeId = 0; sizeId < 4; sizeId++) {
                var size = 4 << sizeId;
                for (var matrixId = 0; matrixId < 6; matrixId++) {
                    var intra = matrixId < 3;
                    var component = matrixId % 3;
                    // the 32x32 chroma lists are those of 16x16
                    var listSize = sizeId == 3 && component != 0 ? 16 : size;
                    var list = expected.list(listSize, intra, component);
                    var grid = sizeId == 0 ? 4 : 8;
                    var ratio = size / grid;
                    var factors = actual.factors(sizeId, matrixId);
                    for (var y = 0; y < size; y++) {
                        for (var x = 0; x < size; x++) {
                            var want = list[(y / ratio) * grid + x / ratio];
                            if (x == 0 && y == 0 && sizeId >= 2) {
                                want = expected.dcWeight(listSize, intra, component);
                            }
                            assertEquals(want, factors[y * size + x], "factor " + x + "," + y + " of size " + size
                                    + " matrix " + matrixId);
                        }
                    }
                }
            }
        }
    }

    @Nested
    @DisplayName("weighted prediction")
    class Weighted {
        /** Returns a sequence that fades to dark: the luma and chroma move towards black and grey frame by frame. */
        static List<Picture> fade(int width, int height, int frames) {
            var pictures = new ArrayList<Picture>();
            var source = HevcEncoderHarness.sequence(width, height, frames, 9);
            for (var f = 0; f < frames; f++) {
                var picture = (YuvPicture) HevcEncoderHarness.copy(source.get(f));
                var gain = 1.0 - 0.09 * f;
                for (var i = 0; i < picture.y().length; i++) {
                    picture.y()[i] = (byte) Math.clamp(Math.round(16 + ((picture.y()[i] & 0xFF) - 16) * gain), 0, 255);
                }
                for (var plane : new byte[][]{picture.u(), picture.v()}) {
                    for (var i = 0; i < plane.length; i++) {
                        plane[i] = (byte) Math.clamp(Math.round(128 + ((plane[i] & 0xFF) - 128) * gain), 0, 255);
                    }
                }
                pictures.add(picture);
            }
            return pictures;
        }

        @Test
        @DisplayName("a fade is coded with explicit weights in fewer bits by P pictures")
        void fade() throws Exception {
            var pictures = fade(128, 64, 8);
            var options = base().bFrames(0).keyframeInterval(16).build();
            var plain = HevcEncoderHarness.encode(128, 64, options, pictures);
            var weighted = HevcEncoderHarness.encode(128, 64, options.toBuilder().weightedPrediction(true).build(),
                    pictures);
            var parsed = HevcToolsHarness.parse(weighted.annexB());
            assertTrue(parsed.pps().weightedPred, "weighted_pred_flag");
            assertTrue(parsed.pps().weightedBipred, "weighted_bipred_flag");
            // the motion of the content makes the statistics of a few pictures inconsistent from region to region
            var weightedPictures = parsed.slices().stream().filter(header -> header.sliceType == 1
                    && header.weights[0][0][0] != 1 << header.lumaLog2WeightDenom).count();
            assertTrue(weightedPictures >= pictures.size() - 3, weightedPictures + " P pictures weight their nearest "
                    + "reference");
            assertTrue(weighted.bytes() < 0.9 * plain.bytes(), weighted.bytes() + " bytes with weighted prediction, "
                    + plain.bytes() + " without");
            HevcToolsHarness.decodeEverywhere("weighted-fade", weighted, "yuv420p", pictures.size());
        }

        @Test
        @DisplayName("B pictures weight both lists, and every decoder reconstructs them")
        void bipredicted() throws Exception {
            var pictures = fade(128, 64, 9);
            var options = base().weightedPrediction(true).bFrames(3).keyframeInterval(16).build();
            var encoded = HevcEncoderHarness.encode(128, 64, options, pictures);
            var parsed = HevcToolsHarness.parse(encoded.annexB());
            var both = parsed.slices().stream().filter(header -> header.sliceType == 0
                    && header.weights[0][0][0] != 1 << header.lumaLog2WeightDenom
                    && header.weights[1][0][0] != 1 << header.lumaLog2WeightDenom).count();
            assertTrue(both > 0, "a B picture weights a reference of each list");
            HevcToolsHarness.decodeEverywhere("weighted-bi", encoded, "yuv420p", pictures.size());
        }

        @Test
        @DisplayName("content of constant brightness keeps the default weights")
        void steady() throws Exception {
            var pictures = HevcEncoderHarness.sequence(96, 64, 6, 10);
            var options = base().weightedPrediction(true).bFrames(2).keyframeInterval(8).build();
            var encoded = HevcEncoderHarness.encode(96, 64, options, pictures);
            for (var header : HevcToolsHarness.parse(encoded.annexB()).slices()) {
                for (var list = 0; list < 2; list++) {
                    for (var i = 0; i < header.numRefIdx[list]; i++) {
                        for (var c = 0; c < 3; c++) {
                            var denominator = c == 0 ? header.lumaLog2WeightDenom : header.chromaLog2WeightDenom;
                            assertEquals(1 << denominator, header.weights[list][i][c], "list " + list + " reference "
                                    + i + " component " + c + " of POC " + header.pocLsb);
                            assertEquals(0, header.offsets[list][i][c]);
                        }
                    }
                }
            }
            HevcToolsHarness.decodeEverywhere("weighted-steady", encoded, "yuv420p", pictures.size());
        }

        @Test
        @DisplayName("10-bit fades scale the offsets to the bit depth")
        void tenBit() throws Exception {
            var pictures = new ArrayList<Picture>();
            for (var picture : fade(64, 64, 5)) {
                var source = (YuvPicture) picture;
                var luma = new int[64 * 64];
                var chroma = new int[2 * 32 * 32];
                for (var i = 0; i < luma.length; i++) {
                    luma[i] = (source.y()[i] & 0xFF) * 4;
                }
                for (var i = 0; i < 32 * 32; i++) {
                    chroma[i] = (source.u()[(i / 32) * source.uvStride() + i % 32] & 0xFF) * 4;
                    chroma[32 * 32 + i] = (source.v()[(i / 32) * source.uvStride() + i % 32] & 0xFF) * 4;
                }
                pictures.add(HevcEncoderHarness.planar(64, 64, 10, luma, chroma));
            }
            var options = base().profile(HevcProfile.MAIN_10).bitDepth(10).weightedPrediction(true).bFrames(0)
                    .keyframeInterval(8).build();
            var encoded = HevcEncoderHarness.encode(64, 64, options, pictures);
            HevcToolsHarness.decodeEverywhere("weighted-10bit", encoded, "yuv420p10le", pictures.size());
        }
    }

    @Nested
    @DisplayName("tiles")
    class Tiles {
        @Test
        @DisplayName("a 2x2 grid is signaled, its substreams carry entry points and every decoder reconstructs it")
        void grid() throws Exception {
            var options = base().tiles(2, 2).bFrames(1).keyframeInterval(4).threads(4).build();
            var pictures = HevcEncoderHarness.sequence(512, 128, 4, 11);
            var encoded = HevcEncoderHarness.encode(512, 128, options, pictures);
            var parsed = HevcToolsHarness.parse(encoded.annexB());
            assertTrue(parsed.pps().tilesEnabled, "tiles_enabled_flag");
            assertFalse(parsed.pps().entropyCodingSync, "tiles replace the wavefront substreams");
            assertEquals(2, parsed.pps().numTileColumns);
            assertEquals(2, parsed.pps().numTileRows);
            assertTrue(parsed.pps().loopFilterAcrossTiles, "loop_filter_across_tiles_enabled_flag");
            for (var header : parsed.slices()) {
                assertEquals(3, header.numEntryPoints, "one entry point per tile after the first");
            }
            HevcToolsHarness.decodeEverywhere("tiles-2x2", encoded, "yuv420p", pictures.size());
        }

        @Test
        @DisplayName("the stream does not depend on the thread count")
        void threads() throws Exception {
            var pictures = HevcEncoderHarness.sequence(512, 192, 3, 12);
            var options = base().tiles(2, 3).bFrames(0).keyframeInterval(4);
            var one = HevcEncoderHarness.encode(512, 192, options.threads(1).build(), pictures);
            var many = HevcEncoderHarness.encode(512, 192, options.threads(6).build(), pictures);
            assertArrayEquals(one.annexB(), many.annexB());
            HevcToolsHarness.decodeEverywhere("tiles-2x3", many, "yuv420p", pictures.size());
        }

        @Test
        @DisplayName("tiles combine with slices of whole tiles, lossless coding and 4:2:2 video")
        void combined() throws Exception {
            var pictures = HevcEncoderHarness.sequence(512, 128, 3, 13);
            var sliced = HevcEncoderHarness.encode(512, 128, base().tiles(2, 2).slices(2).bFrames(0).build(),
                    pictures);
            var parsed = HevcToolsHarness.parse(sliced.annexB());
            assertEquals(2 * pictures.size(), parsed.slices().size(), "two slices per picture");
            for (var i = 0; i < parsed.slices().size(); i++) {
                var header = parsed.slices().get(i);
                // the second slice starts with the third tile: its first coding tree block is that of row 1
                assertEquals(i % 2 == 0 ? 0 : 8, header.sliceAddressRs);
                assertEquals(1, header.numEntryPoints);
            }
            HevcToolsHarness.decodeEverywhere("tiles-slices", sliced, "yuv420p", pictures.size());
            var lossless = HevcEncoderHarness.encode(512, 128, base().tiles(2, 1).lossless(true).bFrames(0).build(),
                    pictures);
            var decoded = HevcToolsHarness.decodeEverywhere("tiles-lossless", lossless, "yuv420p", pictures.size());
            for (var i = 0; i < pictures.size(); i++) {
                assertArrayEquals(HevcEncoderHarness.raw(pictures.get(i)), HevcEncoderHarness.raw(decoded.get(i)
                        .picture()), "lossless picture " + i);
            }
        }

        @Test
        @DisplayName("columns narrower than 256 samples and grids the level does not allow are rejected")
        void limits() throws Exception {
            var narrow = base().tiles(3, 1).build();
            assertThrows(IllegalArgumentException.class, () -> new HevcEncoder(640, 128, narrow));
            var rows = base().tiles(1, 3).build();
            assertThrows(IllegalArgumentException.class, () -> new HevcEncoder(512, 128, rows));
            var level = base().tiles(2, 1).level(HevcLevel.LEVEL_2_1).build();
            assertThrows(IllegalArgumentException.class, () -> new HevcEncoder(512, 128, level));
            assertThrows(IllegalArgumentException.class, () -> base().tiles(21, 1).build());
            assertThrows(IllegalArgumentException.class, () -> base().tiles(1, 0).build());
            // the lowest level of two tile columns is level 3
            var automatic = HevcEncoderHarness.encode(512, 128, base().tiles(2, 1).build(),
                    HevcEncoderHarness.sequence(512, 128, 1, 14));
            assertEquals(HevcLevel.LEVEL_3.levelIdc(), HevcToolsHarness.parse(automatic.annexB()).sps().levelIdc);
        }
    }
}

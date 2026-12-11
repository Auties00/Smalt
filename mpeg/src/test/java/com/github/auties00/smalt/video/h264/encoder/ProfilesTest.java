package com.github.auties00.smalt.video.h264.encoder;

import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.video.FieldOrder;
import com.github.auties00.smalt.video.h264.H264StreamInfo;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static com.github.auties00.smalt.video.h264.encoder.ExtendedFormatsTest.assertSame;
import static com.github.auties00.smalt.video.h264.encoder.ExtendedFormatsTest.decodeFfmpeg;
import static com.github.auties00.smalt.video.h264.encoder.ExtendedFormatsTest.decodeSmalt;
import static com.github.auties00.smalt.video.h264.encoder.ExtendedFormatsTest.planes;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Intra profiles (High 10 Intra, High 4:2:2 Intra, High 4:4:4 Intra, CAVLC 4:4:4 Intra) and the Extended
 * profile: their parameter sets as ffmpeg's {@code trace_headers} and Smalt's stream probe read them, their
 * picture structure, and exact decoding by Smalt and ffmpeg.
 */
@DisplayName("H264Encoder Intra and Extended profiles")
class ProfilesTest {
    /** The NAL unit types of the slices of a packet, in Annex B or with 4-byte length prefixes, in order. */
    static List<Integer> sliceNalTypes(Packet packet) {
        var types = new ArrayList<Integer>();
        var data = packet.data();
        var annexB = data.length > 3 && data[0] == 0 && data[1] == 0 && (data[2] == 1 || data[2] == 0 && data[3] == 1);
        if (annexB) {
            for (var i = 0; i + 3 < data.length; i++) {
                if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
                    addSlice(types, data[i + 3] & 0x1F);
                }
            }
        } else {
            for (var i = 0; i + 4 < data.length; ) {
                var length = ((data[i] & 0xFF) << 24) | ((data[i + 1] & 0xFF) << 16) | ((data[i + 2] & 0xFF) << 8)
                        | (data[i + 3] & 0xFF);
                addSlice(types, data[i + 4] & 0x1F);
                i += 4 + length;
            }
        }
        return types;
    }

    private static void addSlice(List<Integer> types, int type) {
        if (type >= 1 && type <= 5) {
            types.add(type);
        }
    }

    /** Returns an Annex B stream whose sequence parameter sets carry another {@code profile_idc}. */
    static byte[] relabel(byte[] stream, int profileIdc) {
        var copy = stream.clone();
        for (var i = 0; i + 4 < copy.length; i++) {
            if (copy[i] == 0 && copy[i + 1] == 0 && copy[i + 2] == 1 && (copy[i + 3] & 0x1F) == 7) {
                copy[i + 4] = (byte) profileIdc;
            }
        }
        return copy;
    }

    static byte[] stream(List<Packet> packets) {
        var out = new ByteArrayOutputStream();
        packets.forEach(packet -> out.writeBytes(packet.data()));
        return out.toByteArray();
    }

    /** Asserts that every packet is a key frame made of IDR slices only. */
    static void assertAllIdr(List<Packet> packets, int frames) {
        assertEquals(frames, packets.size());
        for (var packet : packets) {
            assertTrue(packet.keyframe(), "every packet is a key frame");
            var types = sliceNalTypes(packet);
            assertTrue(!types.isEmpty() && types.stream().allMatch(type -> type == 5), "IDR slices only: " + types);
            assertEquals(packet.pts(), packet.dts(), "no reordering");
        }
    }

    static Stream<Arguments> intraCases() {
        return Stream.of(
                Arguments.of(H264Profile.HIGH_10_INTRA, ChromaFormat.YUV420, 10, FieldOrder.PROGRESSIVE, false, false,
                        "High 10 Intra"),
                Arguments.of(H264Profile.HIGH_10_INTRA, ChromaFormat.MONOCHROME, 9, FieldOrder.PROGRESSIVE, false,
                        false, "High 10 Intra"),
                Arguments.of(H264Profile.HIGH_422_INTRA, ChromaFormat.YUV422, 10, FieldOrder.PROGRESSIVE, false, false,
                        "High 4:2:2 Intra"),
                Arguments.of(H264Profile.HIGH_422_INTRA, ChromaFormat.YUV422, 8, FieldOrder.TOP_FIRST, false, false,
                        "High 4:2:2 Intra"),
                Arguments.of(H264Profile.HIGH_444_INTRA, ChromaFormat.YUV444, 12, FieldOrder.PROGRESSIVE, false, false,
                        "High 4:4:4 Intra"),
                Arguments.of(H264Profile.HIGH_444_INTRA, ChromaFormat.YUV444, 8, FieldOrder.PROGRESSIVE, true, false,
                        "High 4:4:4 Intra"),
                Arguments.of(H264Profile.HIGH_444_INTRA, ChromaFormat.YUV444, 10, FieldOrder.PROGRESSIVE, false, true,
                        "High 4:4:4 Intra"),
                Arguments.of(H264Profile.CAVLC_444_INTRA, ChromaFormat.YUV444, 10, FieldOrder.PROGRESSIVE, false,
                        false, "CAVLC 4:4:4 Intra"),
                Arguments.of(H264Profile.CAVLC_444_INTRA, ChromaFormat.YUV420, 14, FieldOrder.BOTTOM_FIRST, true,
                        false, "CAVLC 4:4:4 Intra"),
                Arguments.of(H264Profile.CAVLC_444_INTRA, ChromaFormat.YUV444, 8, FieldOrder.PROGRESSIVE, false, true,
                        "CAVLC 4:4:4 Intra"),
                Arguments.of(H264Profile.CAVLC_444_INTRA, ChromaFormat.YUV444, 8, FieldOrder.BOTTOM_FIRST, true, false,
                        "CAVLC 4:4:4 Intra"),
                Arguments.of(H264Profile.HIGH_444_INTRA, ChromaFormat.YUV420, 14, FieldOrder.BOTTOM_FIRST, true, false,
                        "High 4:4:4 Intra"));
    }

    @Nested
    @DisplayName("Intra profiles")
    class Intra {
        @ParameterizedTest(name = "{0} {1} {2}-bit {3} lossless {4} separate planes {5}")
        @MethodSource("com.github.auties00.smalt.video.h264.encoder.ProfilesTest#intraCases")
        @DisplayName("streams of IDR pictures without reference frames decode exactly in Smalt and ffmpeg")
        void extendedEngine(H264Profile profile, ChromaFormat format, int depth, FieldOrder order, boolean lossless,
                            boolean separate, String name) throws Exception {
            var width = 64;
            var height = 48;
            // B pictures, a look-ahead and a key frame interval are asked for and must have no effect
            var options = ExtendedFormatsTest.options(profile, format, depth).lossless(lossless)
                    .separateColorPlanes(separate).fieldOrder(order).lookahead(6).bFrames(3).keyframeInterval(30)
                    .build();
            List<Picture> sources = ExtendedBPicturesTest.motion(width, height, format, depth, 6, depth,
                    order.isInterlaced(), 0.004);
            var run = ExtendedFormatsTest.run(width, height, options, sources, false);
            assertAllIdr(run.packets(), 6);
            var info = H264StreamInfo.probe(run.packets().getFirst().data());
            assertEquals(name, info.profileName().orElseThrow());
            assertEquals(profile.profileIdc(), info.profileIdc());
            assertEquals(0, info.maxNumRefFrames());
            assertEquals(lossless, info.transformBypass());
            List<short[][]> expected;
            if (lossless) {
                expected = new ArrayList<>();
                for (var source : sources) {
                    expected.add(planes(source));
                }
            } else {
                expected = run.encoderRecon();
            }
            assertSame(expected, decodeSmalt(run.packets()), "Smalt");
            if (Oracle.find(Oracle.Tool.FFMPEG).isPresent()) {
                // ffmpeg does not decode separate color planes (see ExtendedSeparatePlanesTest), and applies the
                // horizontal and vertical prediction of lossless Intra_NxN macroblocks (clause 8.5.15) to
                // profile_idc 244 only: a lossless CAVLC 4:4:4 Intra stream is checked with its profile_idc
                // relabeled 244, whose sequence parameter set has the same syntax
                if (!separate) {
                    var bytes = lossless && profile == H264Profile.CAVLC_444_INTRA
                            ? relabel(run.stream(), H264Profile.HIGH_444_INTRA.profileIdc()) : run.stream();
                    assertSame(expected, decodeFfmpeg("intra-" + profile + "-" + format + "-" + depth + "-" + order
                            + "-" + lossless, bytes, format, depth, width, height), "ffmpeg");
                }
                var headers = EncoderHarness.traceHeaders(EncoderHarness.write("intra-headers-" + profile + "-" + format
                        + "-" + depth + "-" + order + "-" + lossless + "-" + separate + ".264", run.stream()));
                assertIntraHeaders(headers, profile);
            }
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.smalt.video.h264.encoder.ProfilesTest#eightBitIntra")
        @DisplayName("8-bit 4:2:0 progressive streams of the 8-bit engine are IDR pictures that decode exactly")
        void eightBitEngine(H264Profile profile, H264EncoderSpeed speed, int threads) throws Exception {
            var width = 96;
            var height = 64;
            var options = CodingToolsTest.options(profile, speed, 3, threads).build();
            var encoded = CodingToolsTest.encode(new H264Setup(width, height, options),
                    EncoderHarness.sequence(width, height, 8, 3, 2.0));
            assertAllIdr(encoded.packets(), 8);
            var info = H264StreamInfo.probe(encoded.avcC());
            assertEquals(profile.profileIdc(), info.profileIdc());
            assertEquals(0, info.maxNumRefFrames());
            assertTrue(info.profileName().orElseThrow().endsWith("Intra"), info.profileName().orElseThrow());
            CodingToolsTest.assertDecodesExactly("intra8-" + profile + "-" + speed + "-t" + threads, encoded, width,
                    height);
            if (Oracle.find(Oracle.Tool.FFMPEG).isPresent()) {
                assertIntraHeaders(EncoderHarness.traceHeaders(EncoderHarness.write("intra8-headers-" + profile + "-"
                        + speed + "-t" + threads + ".264", encoded.annexB())), profile);
            }
        }

        @Test
        @DisplayName("Intra profiles refuse field pictures, intra refresh and temporal layers")
        void validation() {
            var base = H264EncoderOptions.builder().profile(H264Profile.HIGH_10_INTRA);
            assertThrows(IllegalArgumentException.class, () -> base.build().toBuilder()
                    .fieldOrder(FieldOrder.TOP_FIRST).fieldCoding(H264FieldCoding.FIELD_PICTURES).build());
            assertThrows(IllegalArgumentException.class, () -> base.build().toBuilder().intraRefresh(8).build());
            assertThrows(IllegalArgumentException.class, () -> base.build().toBuilder().temporalLayers(2).build());
            assertEquals(H264FieldCoding.MBAFF, base.build().toBuilder().fieldOrder(FieldOrder.TOP_FIRST)
                    .fieldCoding(H264FieldCoding.MBAFF).build().fieldCoding());
            assertThrows(IllegalArgumentException.class, () -> H264EncoderOptions.builder()
                    .profile(H264Profile.HIGH_10_INTRA).chromaFormat(ChromaFormat.YUV422).build());
            assertThrows(IllegalArgumentException.class, () -> H264EncoderOptions.builder()
                    .profile(H264Profile.HIGH_422_INTRA).chromaFormat(ChromaFormat.YUV444).build());
            assertThrows(IllegalArgumentException.class, () -> H264EncoderOptions.builder()
                    .profile(H264Profile.HIGH_422_INTRA).lossless(true).build());
            assertTrue(H264Profile.CAVLC_444_INTRA.intraOnly());
            assertTrue(!H264Profile.HIGH_444_PREDICTIVE.intraOnly());
        }
    }

    static Stream<Arguments> eightBitIntra() {
        return Stream.of(
                Arguments.of(H264Profile.HIGH_10_INTRA, H264EncoderSpeed.FASTEST, 1),
                Arguments.of(H264Profile.HIGH_10_INTRA, H264EncoderSpeed.SLOW, 3),
                Arguments.of(H264Profile.HIGH_422_INTRA, H264EncoderSpeed.BALANCED, 1),
                Arguments.of(H264Profile.HIGH_444_INTRA, H264EncoderSpeed.FAST, 2),
                Arguments.of(H264Profile.CAVLC_444_INTRA, H264EncoderSpeed.SLOW, 1),
                Arguments.of(H264Profile.CAVLC_444_INTRA, H264EncoderSpeed.FASTEST, 2));
    }

    /** Asserts the Intra profile signaling ffmpeg's {@code trace_headers} read from the stream. */
    static void assertIntraHeaders(Map<String, Long> headers, H264Profile profile) {
        assertEquals(profile.profileIdc(), headers.get("profile_idc"));
        assertEquals(1L, headers.get("constraint_set3_flag"));
        assertEquals(0L, headers.get("max_num_ref_frames"));
        assertEquals(0L, headers.get("max_num_reorder_frames"));
        assertEquals(0L, headers.get("max_dec_frame_buffering"));
        assertEquals(profile == H264Profile.CAVLC_444_INTRA ? 0L : 1L, headers.get("entropy_coding_mode_flag"));
    }

    @Nested
    @DisplayName("Extended profile")
    class Extended {
        static Stream<Arguments> eightBit() {
            return Stream.of(
                    Arguments.of(H264EncoderSpeed.FASTEST, 0, 1, false),
                    Arguments.of(H264EncoderSpeed.BALANCED, 3, 1, false),
                    Arguments.of(H264EncoderSpeed.SLOW, 3, 3, true),
                    Arguments.of(H264EncoderSpeed.SLOW, 5, 1, false));
        }

        @ParameterizedTest(name = "{0} bFrames={1} threads={2} weighted {3}")
        @MethodSource("eightBit")
        @DisplayName("CAVLC streams with B pictures and without the 8x8 transform decode exactly in Smalt and ffmpeg")
        void eightBitEngine(H264EncoderSpeed speed, int bFrames, int threads, boolean weighted) throws Exception {
            var width = 112;
            var height = 80;
            var options = CodingToolsTest.options(H264Profile.EXTENDED, speed, bFrames, threads)
                    .weightedPrediction(weighted).build();
            var encoded = CodingToolsTest.encode(new H264Setup(width, height, options),
                    CodingToolsTest.splitMotion(width, height, 14, 6));
            var counts = encoded.typeCounts();
            assertEquals(0, counts[CodingToolsTest.MbTypes.TRANSFORM_8x8]);
            if (bFrames > 0) {
                var b = 0;
                for (var type = CodingToolsTest.MbTypes.B_DIRECT; type <= CodingToolsTest.MbTypes.B_8x8; type++) {
                    b += counts[type];
                }
                assertTrue(b > 0, "B macroblocks");
            }
            var info = H264StreamInfo.probe(encoded.avcC());
            assertEquals("Extended", info.profileName().orElseThrow());
            CodingToolsTest.assertDecodesExactly("extended-" + speed + "-b" + bFrames + "-t" + threads + "-"
                    + weighted, encoded, width, height);
            if (Oracle.find(Oracle.Tool.FFMPEG).isPresent()) {
                var headers = EncoderHarness.traceHeaders(EncoderHarness.write("extended-headers-" + speed + "-b"
                        + bFrames + "-t" + threads + "-" + weighted + ".264", encoded.annexB()));
                assertEquals(88L, headers.get("profile_idc"));
                assertEquals(0L, headers.get("entropy_coding_mode_flag"));
                assertEquals(1L, headers.get("direct_8x8_inference_flag"));
            }
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.smalt.video.h264.encoder.ExtendedBPicturesTest#codings")
        @DisplayName("interlaced CAVLC streams with B pictures decode exactly in Smalt and ffmpeg")
        void interlaced(H264FieldCoding coding) throws Exception {
            var width = 96;
            var height = 64;
            var options = ExtendedBPicturesTest.options(H264Profile.EXTENDED, ChromaFormat.YUV420, 8, 3)
                    .fieldOrder(FieldOrder.TOP_FIRST).fieldCoding(coding).build();
            var run = ExtendedBPicturesTest.run(width, height, options,
                    ExtendedBPicturesTest.motion(width, height, ChromaFormat.YUV420, 8, 13, 4, true, 0.004), false);
            ExtendedBPicturesTest.assertReordered(run, 13);
            assertEquals("Extended", H264StreamInfo.probe(run.packets().getFirst().data()).profileName()
                    .orElseThrow());
            assertSame(run.encoderRecon(), decodeSmalt(run.packets()), "Smalt");
            if (Oracle.find(Oracle.Tool.FFMPEG).isPresent()) {
                assertSame(run.encoderRecon(), decodeFfmpeg("extended-" + coding, stream(run.packets()),
                        ChromaFormat.YUV420, 8, width, height), "ffmpeg");
            }
        }

        @Test
        @DisplayName("the Extended profile codes 8-bit 4:2:0 only, and always with CAVLC")
        void validation() {
            assertThrows(IllegalArgumentException.class, () -> H264EncoderOptions.builder()
                    .profile(H264Profile.EXTENDED).chromaFormat(ChromaFormat.MONOCHROME).build());
            assertThrows(IllegalArgumentException.class, () -> H264EncoderOptions.builder()
                    .profile(H264Profile.EXTENDED).bitDepth(10).build());
            assertThrows(IllegalArgumentException.class, () -> H264EncoderOptions.builder()
                    .profile(H264Profile.EXTENDED).scalingMatrices(H264ScalingMatrices.defaults()).build());
        }
    }
}

package com.github.auties00.smalt.video.h264.encoder;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.FieldOrder;
import com.github.auties00.smalt.video.h264.H264Decoder;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the coding tools an encoder may choose beyond the defaults: scaling matrices, weighted prediction,
 * B macroblock partitions and temporal direct prediction. Every stream must decode, with ffmpeg and with Smalt,
 * to exactly the encoder's reconstruction of every picture.
 */
@DisplayName("H.264 encoder coding tools")
class CodingToolsTest {
    /**
     * Encodes pictures through the core, capturing the reconstruction of every coded picture by display index.
     */
    static EncoderHarness.Encoded encode(H264Setup setup, List<? extends Picture> pictures)
            throws MediaException.Unsupported, MediaException.LimitExceeded, InterruptedException {
        var packets = new ArrayList<Packet>();
        var byDisplay = new TreeMap<Long, byte[]>();
        try (var encoder = setup.encoder()) {
            var core = encoder.core();
            core.setReconstructUnreferenced(true);
            long pts = 0;
            for (var picture : pictures) {
                var packet = core.encode(picture, pts++, 0, null);
                if (packet != null) {
                    packets.add(packet);
                    byDisplay.put(core.lastDisplayIndex(), core.lastReconstructionI420());
                }
            }
            for (var packet = core.flush(); packet != null; packet = core.flush()) {
                packets.add(packet);
                byDisplay.put(core.lastDisplayIndex(), core.lastReconstructionI420());
            }
            return new EncoderHarness.Encoded(setup, packets, new ArrayList<>(byDisplay.values()),
                    core.sequenceParameterSet(), core.pictureParameterSet(), core.configurationRecord(),
                    core.typeCounts());
        }
    }

    /**
     * Returns the options of a core stream: constant quality, a key frame every 30 pictures, with B pictures
     * when {@code bFrames} is positive.
     */
    static H264EncoderOptions.Builder options(H264Profile profile, H264EncoderSpeed speed, int bFrames,
                                              int threads) {
        return H264EncoderOptions.builder().profile(profile).speed(speed)
                .rateControl(H264RateControl.CONSTANT_QUALITY).quality(26).keyframeInterval(30).threads(threads)
                .frameRate(new Rational(30, 1)).timeBase(new Rational(1, 30))
                .lookahead(bFrames > 0 ? bFrames + 6 : 0).bFrames(bFrames);
    }

    /** Asserts that ffmpeg and Smalt decode a core stream to exactly the encoder's reconstruction. */
    static void assertDecodesExactly(String name, EncoderHarness.Encoded encoded, int width, int height)
            throws Exception {
        assertDecodesExactly(name, encoded, width, height, false);
    }

    /**
     * Asserts that ffmpeg and Smalt decode a core stream to exactly the encoder's reconstruction; a stream with
     * scaling matrices is checked against ffmpeg's C functions ({@link EncoderHarness#EXACT_DECODING}).
     */
    static void assertDecodesExactly(String name, EncoderHarness.Encoded encoded, int width, int height,
                                     boolean matrices) throws Exception {
        var track = VideoTrack.builder().id(1).codec(Codec.H264).timeBase(new Rational(1, 30)).width(width)
                .height(height).codecConfig(encoded.avcC()).build();
        var decoded = new ArrayList<byte[]>();
        try (var decoder = new H264Decoder(track)) {
            for (var packet : encoded.packets()) {
                Codecs.decode(decoder, packet, frame -> decoded.add(i420((YuvPicture) frame.picture())));
            }
            Codecs.finish(decoder, frame -> decoded.add(i420((YuvPicture) frame.picture())));
        }
        assertEquals(encoded.reconstructions().size(), decoded.size(), name + ": Smalt frame count");
        for (var i = 0; i < decoded.size(); i++) {
            assertArrayEquals(encoded.reconstructions().get(i), decoded.get(i), name + ": Smalt picture " + i);
        }
        EncoderHarness.assertBitExact(name, encoded, matrices ? EncoderHarness.EXACT_DECODING : List.of());
    }

    static byte[] i420(YuvPicture picture) {
        var w = picture.width();
        var h = picture.height();
        var samples = new byte[w * h * 3 / 2];
        for (var y = 0; y < h; y++) {
            System.arraycopy(picture.y(), y * picture.yStride(), samples, y * w, w);
        }
        for (var y = 0; y < h / 2; y++) {
            System.arraycopy(picture.u(), y * picture.uvStride(), samples, w * h + y * w / 2, w / 2);
            System.arraycopy(picture.v(), y * picture.uvStride(), samples, w * h * 5 / 4 + y * w / 2, w / 2);
        }
        return samples;
    }

    /** Returns matrices whose every weight is drawn from [4, 80], each matrix different. */
    static H264ScalingMatrices randomMatrices(long seed) {
        var random = new Random(seed);
        var matrices = H264ScalingMatrices.flat();
        for (var size : new int[]{4, 8}) {
            for (var intra : new boolean[]{true, false}) {
                for (var component = 0; component < 3; component++) {
                    var weights = new int[size * size];
                    for (var i = 0; i < weights.length; i++) {
                        weights[i] = 4 + random.nextInt(77);
                    }
                    matrices = matrices.withMatrix(size, intra, component, weights);
                }
            }
        }
        return matrices;
    }

    /**
     * Returns a sequence that fades: the moving synthetic pictures scaled toward black over the first half and
     * back up over the second, chroma toward neutral grey, with a brightness offset that drifts.
     */
    static List<YuvPicture> fade(int width, int height, int frames, long seed) {
        var list = new ArrayList<YuvPicture>(frames);
        for (var i = 0; i < frames; i++) {
            var picture = EncoderHarness.synthetic(width, height, i, seed, 2.0);
            var half = frames / 2.0;
            var gain = i < half ? 1 - 0.8 * i / half : 0.2 + 0.8 * (i - half) / half;
            var lift = 6 * Math.sin(i * 0.4);
            var y = picture.y();
            for (var k = 0; k < y.length; k++) {
                y[k] = (byte) Math.clamp(Math.round((y[k] & 0xFF) * gain + lift), 0, 255);
            }
            for (var plane : new byte[][]{picture.u(), picture.v()}) {
                for (var k = 0; k < plane.length; k++) {
                    plane[k] = (byte) Math.clamp(Math.round(128 + ((plane[k] & 0xFF) - 128) * gain), 0, 255);
                }
            }
            list.add(picture);
        }
        return list;
    }

    @Nested
    @DisplayName("weighted prediction")
    class WeightedPrediction {
        static Stream<Arguments> streams() {
            var arguments = new ArrayList<Arguments>();
            for (var speed : H264EncoderSpeed.values()) {
                arguments.add(Arguments.of(H264Profile.MAIN, speed, 0, false, 1));
                arguments.add(Arguments.of(H264Profile.HIGH, speed, 3, false, 1));
            }
            arguments.add(Arguments.of(H264Profile.MAIN, H264EncoderSpeed.BALANCED, 0, true, 1));
            arguments.add(Arguments.of(H264Profile.HIGH, H264EncoderSpeed.SLOW, 0, true, 1));
            arguments.add(Arguments.of(H264Profile.HIGH, H264EncoderSpeed.BALANCED, 5, false, 3));
            arguments.add(Arguments.of(H264Profile.MAIN, H264EncoderSpeed.SLOW, 7, false, 2));
            return arguments.stream();
        }

        @ParameterizedTest(name = "{0} {1} bFrames={2} CAVLC {3} threads={4}")
        @MethodSource("streams")
        @DisplayName("fades decode to exactly the encoder's reconstruction")
        void fades(H264Profile profile, H264EncoderSpeed speed, int bFrames, boolean cavlc, int threads)
                throws Exception {
            var width = 96;
            var height = 64;
            var options = options(profile, speed, bFrames, threads).cavlc(cavlc).weightedPrediction(true).build();
            var encoded = encode(new H264Setup(width, height, options), fade(width, height, 20, 9));
            assertDecodesExactly("wp-" + profile + "-" + speed + "-b" + bFrames + "-" + cavlc + "-t" + threads,
                    encoded, width, height);
        }

        @Test
        @DisplayName("ordinary motion without a change of brightness decodes exactly too")
        void motion() throws Exception {
            var width = 96;
            var height = 64;
            var options = options(H264Profile.HIGH, H264EncoderSpeed.SLOW, 3, 1).weightedPrediction(true).build();
            var encoded = encode(new H264Setup(width, height, options),
                    EncoderHarness.sequence(width, height, 16, 3, 3.0));
            assertDecodesExactly("wp-motion", encoded, width, height);
        }

        @Test
        @DisplayName("a fade costs fewer bits with weighted prediction at the same quantizer")
        void savesBits() throws MediaException.Unsupported, MediaException.LimitExceeded, InterruptedException {
            var width = 128;
            var height = 96;
            var pictures = fade(width, height, 24, 11);
            var plain = encode(new H264Setup(width, height, options(H264Profile.MAIN, H264EncoderSpeed.BALANCED, 0, 1)
                    .build()), pictures);
            var weighted = encode(new H264Setup(width, height,
                    options(H264Profile.MAIN, H264EncoderSpeed.BALANCED, 0, 1).weightedPrediction(true).build()),
                    pictures);
            assertTrue(weighted.totalBytes() * 10 < plain.totalBytes() * 9,
                    weighted.totalBytes() + " vs " + plain.totalBytes());
        }

        @Test
        @DisplayName("ffmpeg reads the weighting flags and the weights of the slice headers")
        void signaling()
            throws IOException, MediaException.Unsupported, MediaException.LimitExceeded, InterruptedException {
            Oracle.assume(Oracle.Tool.FFMPEG);
            var width = 64;
            var height = 48;
            var encoded = encode(new H264Setup(width, height, options(H264Profile.MAIN, H264EncoderSpeed.FAST, 0, 1)
                    .weightedPrediction(true).build()), fade(width, height, 6, 2));
            var headers = EncoderHarness.traceHeaders(EncoderHarness.write("wp-signaling.264", encoded.annexB()));
            assertEquals(1L, headers.get("weighted_pred_flag"));
            assertEquals(2L, headers.get("weighted_bipred_idc"));
            assertEquals(6L, headers.get("luma_log2_weight_denom"));
            assertEquals(1L, headers.get("luma_weight_l0_flag[0]"));
        }

        @Test
        @DisplayName("the Constrained Baseline profile refuses weighted prediction")
        void validation() {
            assertThrows(IllegalArgumentException.class, () -> H264EncoderOptions.builder()
                    .profile(H264Profile.CONSTRAINED_BASELINE).weightedPrediction(true).build());
        }
    }

    /** The macroblock type slots of the core's type counts. */
    static final class MbTypes {
        static final int TRANSFORM_8x8 = 9;
        static final int B_DIRECT = 10;
        static final int B_SKIP = 11;
        static final int B_16x8 = 15;
        static final int B_8x16 = 16;
        static final int B_8x8 = 17;
    }

    /**
     * Returns pictures whose halves move apart: the upper half of each picture pans left and the lower half
     * pans right, and a square crosses them, so B macroblocks on the boundaries split.
     */
    static List<YuvPicture> splitMotion(int width, int height, int frames, long seed) {
        var list = new ArrayList<YuvPicture>(frames);
        for (var i = 0; i < frames; i++) {
            var upper = EncoderHarness.synthetic(width, height, i, seed, 1.5);
            var lower = EncoderHarness.synthetic(width, height, -i, seed + 1, 1.5);
            var picture = YuvPicture.allocate(width, height, ChromaFormat.YUV420, false, upper.color());
            for (var y = 0; y < height; y++) {
                var from = (y / 8) % 2 == 0 ? upper : lower;
                System.arraycopy(from.y(), y * width, picture.y(), y * width, width);
            }
            for (var y = 0; y < height / 2; y++) {
                var from = (y / 4) % 2 == 0 ? upper : lower;
                System.arraycopy(from.u(), y * (width / 2), picture.u(), y * (width / 2), width / 2);
                System.arraycopy(from.v(), y * (width / 2), picture.v(), y * (width / 2), width / 2);
            }
            list.add(picture);
        }
        return list;
    }

    @Nested
    @DisplayName("B macroblock partitions")
    class BPartitions {
        static Stream<Arguments> streams() {
            var arguments = new ArrayList<Arguments>();
            for (var bFrames : List.of(1, 2, 3, 5, 7)) {
                arguments.add(Arguments.of(H264Profile.HIGH, bFrames, 1, false, false));
            }
            arguments.add(Arguments.of(H264Profile.MAIN, 3, 1, false, false));
            arguments.add(Arguments.of(H264Profile.HIGH, 3, 3, false, false));
            arguments.add(Arguments.of(H264Profile.HIGH, 4, 2, true, false));
            arguments.add(Arguments.of(H264Profile.HIGH, 3, 1, false, true));
            arguments.add(Arguments.of(H264Profile.HIGH, 5, 3, true, true));
            return arguments.stream();
        }

        @ParameterizedTest(name = "{0} bFrames={1} threads={2} weighted {3} matrices {4}")
        @MethodSource("streams")
        @DisplayName("16x8, 8x16 and 8x8 B macroblocks decode to exactly the encoder's reconstruction")
        void partitions(H264Profile profile, int bFrames, int threads, boolean weighted, boolean matrices)
                throws Exception {
            var width = 112;
            var height = 80;
            var builder = options(profile, H264EncoderSpeed.SLOW, bFrames, threads).weightedPrediction(weighted);
            if (matrices) {
                builder.scalingMatrices(randomMatrices(bFrames));
            }
            var encoded = encode(new H264Setup(width, height, builder.build()), splitMotion(width, height, 18, 4));
            var counts = encoded.typeCounts();
            assertTrue(counts[MbTypes.B_16x8] + counts[MbTypes.B_8x16] > 0, "16x8 or 8x16 B macroblocks");
            assertTrue(counts[MbTypes.B_8x8] > 0, "8x8 B macroblocks");
            assertDecodesExactly("bpart-" + profile + "-b" + bFrames + "-t" + threads + "-" + weighted + "-" + matrices,
                    encoded, width, height, matrices);
        }

        @Test
        @DisplayName("faster speeds code 16x16 B macroblocks only")
        void fasterSpeeds() throws MediaException.Unsupported, MediaException.LimitExceeded, InterruptedException {
            var width = 112;
            var height = 80;
            var encoded = encode(new H264Setup(width, height, options(H264Profile.HIGH, H264EncoderSpeed.BALANCED, 3, 1)
                    .build()), splitMotion(width, height, 10, 4));
            var counts = encoded.typeCounts();
            assertEquals(0, counts[MbTypes.B_16x8] + counts[MbTypes.B_8x16] + counts[MbTypes.B_8x8]);
        }
    }

    @Nested
    @DisplayName("CAVLC with B pictures and the 8x8 transform")
    class CavlcTools {
        static Stream<Arguments> streams() {
            var arguments = new ArrayList<Arguments>();
            for (var speed : H264EncoderSpeed.values()) {
                arguments.add(Arguments.of(H264Profile.MAIN, speed, 3, 1, H264DirectPrediction.SPATIAL, false));
                arguments.add(Arguments.of(H264Profile.HIGH, speed, 3, 1, H264DirectPrediction.SPATIAL, false));
                arguments.add(Arguments.of(H264Profile.HIGH, speed, 0, 1, H264DirectPrediction.SPATIAL, false));
            }
            arguments.add(Arguments.of(H264Profile.HIGH, H264EncoderSpeed.SLOW, 5, 3, H264DirectPrediction.SPATIAL,
                    false));
            arguments.add(Arguments.of(H264Profile.HIGH, H264EncoderSpeed.SLOW, 2, 1, H264DirectPrediction.TEMPORAL,
                    false));
            arguments.add(Arguments.of(H264Profile.HIGH, H264EncoderSpeed.BALANCED, 3, 2, H264DirectPrediction.SPATIAL,
                    true));
            return arguments.stream();
        }

        @ParameterizedTest(name = "{0} {1} bFrames={2} threads={3} {4} matrices {5}")
        @MethodSource("streams")
        @DisplayName("CAVLC streams with B pictures and 8x8 transforms decode to exactly the encoder's reconstruction")
        void exact(H264Profile profile, H264EncoderSpeed speed, int bFrames, int threads, H264DirectPrediction direct,
                   boolean matrices) throws Exception {
            var width = 112;
            var height = 80;
            var builder = options(profile, speed, bFrames, threads).cavlc(true).directPrediction(direct);
            if (matrices) {
                builder.scalingMatrices(randomMatrices(bFrames + 11));
            }
            var encoded = encode(new H264Setup(width, height, builder.build()), splitMotion(width, height, 18, 5));
            var counts = encoded.typeCounts();
            if (bFrames > 0) {
                var b = 0;
                for (var type = MbTypes.B_DIRECT; type <= MbTypes.B_8x8; type++) {
                    b += counts[type];
                }
                assertTrue(b > 0, "B macroblocks");
                if (speed == H264EncoderSpeed.SLOW) {
                    assertTrue(counts[MbTypes.B_16x8] + counts[MbTypes.B_8x16] + counts[MbTypes.B_8x8] > 0,
                            "partitioned B macroblocks");
                }
            }
            if (profile == H264Profile.HIGH) {
                if (speed != H264EncoderSpeed.FASTEST) {
                    assertTrue(counts[MbTypes.TRANSFORM_8x8] > 0, "8x8 transforms");
                }
            } else {
                assertEquals(0, counts[MbTypes.TRANSFORM_8x8]);
            }
            assertDecodesExactly("cavlc-" + profile + "-" + speed + "-b" + bFrames + "-t" + threads + "-" + direct
                    + "-" + matrices, encoded, width, height, matrices);
        }

        @Test
        @DisplayName("ffmpeg reads CAVLC, B slices and the 8x8 transform from the parameter sets and slice headers")
        void signaling()
            throws IOException, MediaException.Unsupported, MediaException.LimitExceeded, InterruptedException {
            Oracle.assume(Oracle.Tool.FFMPEG);
            var width = 64;
            var height = 48;
            var encoded = encode(new H264Setup(width, height, options(H264Profile.HIGH, H264EncoderSpeed.BALANCED, 2, 1)
                    .cavlc(true).build()), EncoderHarness.sequence(width, height, 8, 3, 2.0));
            var headers = EncoderHarness.traceHeaders(EncoderHarness.write("cavlc-signaling.264", encoded.annexB()));
            assertEquals(0L, headers.get("entropy_coding_mode_flag"));
            assertEquals(1L, headers.get("transform_8x8_mode_flag"));
        }
    }

    @Nested
    @DisplayName("temporal direct prediction")
    class TemporalDirect {
        static Stream<Arguments> streams() {
            var arguments = new ArrayList<Arguments>();
            for (var speed : H264EncoderSpeed.values()) {
                for (var bFrames : List.of(1, 3, 7)) {
                    arguments.add(Arguments.of(speed, bFrames, 1, false));
                }
            }
            arguments.add(Arguments.of(H264EncoderSpeed.BALANCED, 2, 3, false));
            arguments.add(Arguments.of(H264EncoderSpeed.SLOW, 5, 2, true));
            arguments.add(Arguments.of(H264EncoderSpeed.FAST, 4, 1, true));
            return arguments.stream();
        }

        @ParameterizedTest(name = "{0} bFrames={1} threads={2} weighted {3}")
        @MethodSource("streams")
        @DisplayName("direct and skipped B macroblocks decode to exactly the encoder's reconstruction")
        void direct(H264EncoderSpeed speed, int bFrames, int threads, boolean weighted) throws Exception {
            var width = 112;
            var height = 80;
            var options = options(H264Profile.HIGH, speed, bFrames, threads).weightedPrediction(weighted)
                    .directPrediction(H264DirectPrediction.TEMPORAL).build();
            var encoded = encode(new H264Setup(width, height, options),
                    EncoderHarness.sequence(width, height, 18, 6, 1.0));
            var counts = encoded.typeCounts();
            assertTrue(counts[MbTypes.B_DIRECT] + counts[MbTypes.B_SKIP] > 0, "direct or skipped B macroblocks");
            assertDecodesExactly("temporal-" + speed + "-b" + bFrames + "-t" + threads + "-" + weighted, encoded,
                    width, height);
        }

        @Test
        @DisplayName("the slice headers of B pictures clear direct_spatial_mv_pred_flag")
        void signaling()
            throws IOException, MediaException.Unsupported, MediaException.LimitExceeded, InterruptedException {
            Oracle.assume(Oracle.Tool.FFMPEG);
            var width = 64;
            var height = 48;
            var encoded = encode(new H264Setup(width, height, options(H264Profile.MAIN, H264EncoderSpeed.FAST, 2, 1)
                    .directPrediction(H264DirectPrediction.TEMPORAL).build()),
                    EncoderHarness.sequence(width, height, 6, 1, 1.0));
            var headers = EncoderHarness.traceHeaders(EncoderHarness.write("temporal-signaling.264", encoded.annexB()));
            assertEquals(0L, headers.get("direct_spatial_mv_pred_flag"));
        }
    }

    @Nested
    @DisplayName("look-ahead and macroblock tree of other formats")
    class WideLookahead {
        static Stream<Arguments> streams() {
            return Stream.of(
                    Arguments.of(H264Profile.HIGH_10, ChromaFormat.YUV420, 10, FieldOrder.PROGRESSIVE,
                            H264FieldCoding.MBAFF, 0, false),
                    Arguments.of(H264Profile.HIGH_10, ChromaFormat.YUV420, 10, FieldOrder.PROGRESSIVE,
                            H264FieldCoding.MBAFF, 2, true),
                    Arguments.of(H264Profile.HIGH_422, ChromaFormat.YUV422, 10, FieldOrder.PROGRESSIVE,
                            H264FieldCoding.MBAFF, 3, false),
                    Arguments.of(H264Profile.HIGH_444_PREDICTIVE, ChromaFormat.YUV444, 12, FieldOrder.PROGRESSIVE,
                            H264FieldCoding.MBAFF, 1, false),
                    Arguments.of(H264Profile.HIGH, ChromaFormat.MONOCHROME, 8, FieldOrder.PROGRESSIVE,
                            H264FieldCoding.MBAFF, 2, false),
                    Arguments.of(H264Profile.HIGH, ChromaFormat.YUV420, 8, FieldOrder.TOP_FIRST,
                            H264FieldCoding.MBAFF, 0, false),
                    Arguments.of(H264Profile.HIGH_10, ChromaFormat.YUV420, 10, FieldOrder.TOP_FIRST,
                            H264FieldCoding.MBAFF, 2, true),
                    Arguments.of(H264Profile.MAIN, ChromaFormat.YUV420, 8, FieldOrder.BOTTOM_FIRST,
                            H264FieldCoding.FIELD_PICTURES, 0, false),
                    Arguments.of(H264Profile.HIGH_10, ChromaFormat.YUV420, 10, FieldOrder.TOP_FIRST,
                            H264FieldCoding.FIELD_PICTURES, 2, false));
        }

        @ParameterizedTest(name = "{0} {1} {2}-bit {3} {4} bFrames={5} CAVLC {6}")
        @MethodSource("streams")
        @DisplayName("streams with a look-ahead decode to exactly the encoder's reconstruction")
        void reconstruction(H264Profile profile, ChromaFormat format, int depth, FieldOrder order,
                            H264FieldCoding coding, int bFrames, boolean cavlc) throws Exception {
            var width = 96;
            var height = 64;
            var frames = 14;
            var options = ExtendedFormatsTest.options(profile, format, depth).fieldOrder(order).fieldCoding(coding)
                    .cavlc(cavlc).lookahead(8).bFrames(bFrames).keyframeInterval(30).build();
            var run = ExtendedBPicturesTest.run(width, height, options,
                    ExtendedFormatsTest.frames(width, height, format, depth, frames, depth, order.isInterlaced()),
                    false);
            assertEquals(frames, run.packets().size());
            var smalt = ExtendedFormatsTest.decodeSmalt(run.packets());
            ExtendedFormatsTest.assertSame(run.encoderRecon(), smalt, "Smalt");
            if (Oracle.find(Oracle.Tool.FFMPEG).isPresent()) {
                ExtendedFormatsTest.assertSame(run.encoderRecon(), ExtendedFormatsTest.decodeFfmpeg("lookahead-"
                        + profile + "-" + format + "-" + depth + "-" + order + "-" + coding + "-b" + bFrames + "-"
                        + cavlc, run.stream(), format, depth, width, height), "ffmpeg");
            }
        }

        @Test
        @DisplayName("the encoder holds the look-ahead's frames before its first packet")
        void delay() throws Exception {
            var width = 64;
            var height = 48;
            var options = ExtendedFormatsTest.options(H264Profile.HIGH_10, ChromaFormat.YUV420, 10).lookahead(6)
                    .bFrames(0).build();
            var pictures = ExtendedFormatsTest.frames(width, height, ChromaFormat.YUV420, 10, 10, 1, false);
            var packets = new ArrayList<Packet>();
            try (var encoder = new H264Encoder(width, height, options)) {
                for (var i = 0; i < pictures.size(); i++) {
                    Codecs.encode(encoder,
                            new com.github.auties00.smalt.video.VideoFrame(pictures.get(i), i * 3000L, 3000,
                            false), packets::add);
                    assertEquals(Math.max(0, i - 5), packets.size(), "packets after frame " + i);
                }
                Codecs.finish(encoder, packets::add);
            }
            assertEquals(pictures.size(), packets.size());
        }

        @Test
        @DisplayName("the macroblock tree quantizes the static area later frames reuse finer than the moving area")
        void staticAreaFiner() throws Exception {
            var width = 128;
            var height = 64;
            var depth = 10;
            var max = (1 << depth) - 1;
            var pictures = new ArrayList<Picture>();
            for (var f = 0; f < 16; f++) {
                var random = new Random(f);
                var picture = com.github.auties00.smalt.image.Yuv16Picture.allocate(width, height,
                        ChromaFormat.YUV420, depth, false, com.github.auties00.smalt.image.ColorInfo.BT709_LIMITED);
                for (var y = 0; y < height; y++) {
                    for (var x = 0; x < width; x++) {
                        // the left half is a fixed texture, the right half fresh noise in every frame
                        var value = x < width / 2 ? 300 + 200 * ((x / 4 + y / 4) & 1) : 100 + random.nextInt(700);
                        picture.y()[y * picture.yStride() + x] = (short) Math.clamp(value, 0, max);
                    }
                }
                java.util.Arrays.fill(picture.u(), (short) 512);
                java.util.Arrays.fill(picture.v(), (short) 512);
                pictures.add(picture);
            }
            var options = ExtendedFormatsTest.options(H264Profile.HIGH_10, ChromaFormat.YUV420, depth).lookahead(10)
                    .bFrames(0).keyframeInterval(60).adaptiveQuantization(H264AdaptiveQuantization.NONE).build();
            try (var encoder = new H264Encoder(width, height, options)) {
                var offsets = new ArrayList<int[]>();
                for (var i = 0; i < pictures.size(); i++) {
                    Codecs.encode(encoder,
                            new com.github.auties00.smalt.video.VideoFrame(pictures.get(i), i * 3000L, 3000,
                            false), packet -> offsets.add(encoder.wide().adaptiveOffsets()));
                }
                var first = offsets.getFirst();
                var mbWidth = width / 16;
                long left = 0;
                long right = 0;
                for (var address = 0; address < first.length; address++) {
                    if (address % mbWidth < mbWidth / 2) {
                        left += first[address];
                    } else {
                        right += first[address];
                    }
                }
                assertTrue(left < right, "static area offsets " + left + ", moving area offsets " + right);
                var none = ExtendedFormatsTest.options(H264Profile.HIGH_10, ChromaFormat.YUV420, depth).lookahead(10)
                        .bFrames(0).adaptiveQuantization(H264AdaptiveQuantization.NONE).macroblockTreeStrength(0)
                        .build();
                try (var plain = new H264Encoder(width, height, none)) {
                    var flat = new ArrayList<int[]>();
                    for (var i = 0; i < pictures.size(); i++) {
                        Codecs.encode(plain,
                                new com.github.auties00.smalt.video.VideoFrame(pictures.get(i), i * 3000L, 3000,
                                false), packet -> flat.add(plain.wide().adaptiveOffsets()));
                    }
                    assertEquals(0, flat.getFirst().length, "no offsets without the tree and adaptive quantization");
                }
            }
        }
    }

    @Nested
    @DisplayName("scaling matrices")
    class ScalingMatrices {
        static Stream<Arguments> coreStreams() {
            var arguments = new ArrayList<Arguments>();
            for (var speed : H264EncoderSpeed.values()) {
                arguments.add(Arguments.of("default", speed, 0, false, 1));
                arguments.add(Arguments.of("random", speed, 0, false, 1));
                arguments.add(Arguments.of("random", speed, 3, false, 1));
            }
            arguments.add(Arguments.of("default", H264EncoderSpeed.BALANCED, 0, true, 1));
            arguments.add(Arguments.of("random", H264EncoderSpeed.SLOW, 0, true, 1));
            arguments.add(Arguments.of("random", H264EncoderSpeed.BALANCED, 3, false, 3));
            arguments.add(Arguments.of("flat", H264EncoderSpeed.BALANCED, 2, false, 1));
            return arguments.stream();
        }

        static H264ScalingMatrices matrices(String kind) {
            return switch (kind) {
                case "default" -> H264ScalingMatrices.defaults();
                case "flat" -> H264ScalingMatrices.flat();
                default -> randomMatrices(7);
            };
        }

        @ParameterizedTest(name = "{0} {1} bFrames={2} CAVLC {3} threads={4}")
        @MethodSource("coreStreams")
        @DisplayName("8-bit 4:2:0 streams decode to exactly the encoder's reconstruction")
        void core(String kind, H264EncoderSpeed speed, int bFrames, boolean cavlc, int threads) throws Exception {
            var width = 96;
            var height = 64;
            var options = options(H264Profile.HIGH, speed, bFrames, threads).cavlc(cavlc)
                    .scalingMatrices(matrices(kind)).build();
            var encoded = encode(new H264Setup(width, height, options),
                    EncoderHarness.sequence(width, height, 12, 5, 3.0));
            assertDecodesExactly("cqm-" + kind + "-" + speed + "-b" + bFrames + "-" + cavlc + "-t" + threads, encoded,
                    width, height, true);
        }

        @ParameterizedTest(name = "DC weight {0}")
        @org.junit.jupiter.params.provider.ValueSource(ints = {1, 4, 57, 65, 255})
        @DisplayName("the DC weight of the intra luma matrix scales the Intra_16x16 DC exactly as 8.5.10 does")
        void dcWeights(int weight) throws Exception {
            var width = 112;
            var height = 80;
            var weights = new int[16];
            java.util.Arrays.fill(weights, 16);
            weights[0] = weight;
            var options = options(H264Profile.HIGH, H264EncoderSpeed.FAST, 0, 1)
                    .scalingMatrices(H264ScalingMatrices.flat().withMatrix(4, true, 0, weights)).build();
            var encoded = encode(new H264Setup(width, height, options), splitMotion(width, height, 3, 4));
            assertDecodesExactly("cqm-dc-" + weight, encoded, width, height, true);
        }

        @Test
        @DisplayName("flat matrices code exactly the stream without matrices, apart from the parameter set")
        void flatEqualsNone() throws MediaException.Unsupported, MediaException.LimitExceeded, InterruptedException {
            var width = 64;
            var height = 48;
            var pictures = EncoderHarness.sequence(width, height, 6, 2, 2.0);
            var none = encode(new H264Setup(width, height, options(H264Profile.HIGH, H264EncoderSpeed.SLOW, 0, 1)
                    .build()), pictures);
            var flat = encode(new H264Setup(width, height, options(H264Profile.HIGH, H264EncoderSpeed.SLOW, 0, 1)
                    .scalingMatrices(H264ScalingMatrices.flat()).build()), pictures);
            assertEquals(none.packets().size(), flat.packets().size());
            for (var i = 0; i < none.packets().size(); i++) {
                assertArrayEquals(none.packets().get(i).data(), flat.packets().get(i).data(), "packet " + i);
            }
            assertNotEquals(none.sps().length, 0);
        }

        @Test
        @DisplayName("the default matrices quantize the high frequencies coarser, which saves bits")
        void defaultsSaveBits() throws MediaException.Unsupported, MediaException.LimitExceeded, InterruptedException {
            var width = 96;
            var height = 64;
            var pictures = EncoderHarness.sequence(width, height, 6, 4, 6.0);
            var none = encode(new H264Setup(width, height, options(H264Profile.HIGH, H264EncoderSpeed.BALANCED, 0, 1)
                    .build()), pictures);
            var weighted = encode(new H264Setup(width, height,
                    options(H264Profile.HIGH, H264EncoderSpeed.BALANCED, 0, 1)
                            .scalingMatrices(H264ScalingMatrices.defaults()).build()), pictures);
            assertTrue(weighted.totalBytes() < none.totalBytes(), weighted.totalBytes() + " vs " + none.totalBytes());
        }

        @Test
        @DisplayName("ffmpeg reads seq_scaling_matrix_present_flag from the sequence parameter set")
        void signaling()
            throws IOException, MediaException.Unsupported, MediaException.LimitExceeded, InterruptedException {
            Oracle.assume(Oracle.Tool.FFMPEG);
            var width = 64;
            var height = 32;
            var encoded = encode(new H264Setup(width, height, options(H264Profile.HIGH, H264EncoderSpeed.FAST, 0, 1)
                    .scalingMatrices(randomMatrices(3)).build()), EncoderHarness.sequence(width, height, 2, 1, 1.0));
            var file = EncoderHarness.write("cqm-signaling.264", encoded.annexB());
            var headers = EncoderHarness.traceHeaders(file);
            assertEquals(1L, headers.get("seq_scaling_matrix_present_flag"));
        }

        static Stream<Arguments> wideFormats() {
            return Stream.of(
                    Arguments.of(H264Profile.HIGH, ChromaFormat.MONOCHROME, 8, false, false),
                    Arguments.of(H264Profile.HIGH_10, ChromaFormat.YUV420, 10, false, false),
                    Arguments.of(H264Profile.HIGH_10, ChromaFormat.YUV420, 10, true, false),
                    Arguments.of(H264Profile.HIGH_422, ChromaFormat.YUV422, 10, false, false),
                    Arguments.of(H264Profile.HIGH_444_PREDICTIVE, ChromaFormat.YUV444, 8, false, false),
                    Arguments.of(H264Profile.HIGH_444_PREDICTIVE, ChromaFormat.YUV444, 12, true, false),
                    Arguments.of(H264Profile.HIGH_444_PREDICTIVE, ChromaFormat.YUV444, 8, false, true),
                    Arguments.of(H264Profile.HIGH_444_PREDICTIVE, ChromaFormat.YUV444, 10, true, true));
        }

        @ParameterizedTest(name = "{0} {1} {2}-bit, CAVLC {3}, separate planes {4}")
        @MethodSource("wideFormats")
        @DisplayName("streams of other formats decode to exactly the encoder's reconstruction")
        void wide(H264Profile profile, ChromaFormat format, int depth, boolean cavlc, boolean separate)
                throws Exception {
            var width = 80;
            var height = 48;
            var options = ExtendedFormatsTest.options(profile, format, depth).cavlc(cavlc)
                    .separateColorPlanes(separate).scalingMatrices(randomMatrices(depth)).build();
            var run = ExtendedFormatsTest.run(width, height, options,
                    ExtendedFormatsTest.frames(width, height, format, depth, 6, depth, false), false);
            var smalt = ExtendedFormatsTest.decodeSmalt(run.packets());
            ExtendedFormatsTest.assertSame(run.encoderRecon(), smalt, "Smalt");
            if (Oracle.find(Oracle.Tool.FFMPEG).isEmpty()) {
                return;
            }
            var name = "cqm-ext-" + profile + "-" + format + "-" + depth + "-" + cavlc + "-" + separate;
            if (separate) {
                // ffmpeg decodes no separate planes: each plane decodes as the monochrome stream it is
                ExtendedSeparatePlanesTest.assertPlanesMatchFfmpeg(name, run.stream(), run.encoderRecon(), depth, width,
                        height, EncoderHarness.EXACT_DECODING);
            } else {
                ExtendedFormatsTest.assertSame(run.encoderRecon(), ExtendedFormatsTest.decodeFfmpeg(name, run.stream(),
                        format, depth, width, height, EncoderHarness.EXACT_DECODING), "ffmpeg");
            }
        }

        @Test
        @DisplayName("a Main profile stream refuses scaling matrices, and matrices refuse invalid weights")
        void validation() {
            assertThrows(IllegalArgumentException.class, () -> H264EncoderOptions.builder().profile(H264Profile.MAIN)
                    .scalingMatrices(H264ScalingMatrices.defaults()).build());
            var flat = H264ScalingMatrices.flat();
            assertThrows(IllegalArgumentException.class, () -> flat.withMatrix(16, true, 0, new int[256]));
            assertThrows(IllegalArgumentException.class, () -> flat.withMatrix(4, true, 3, new int[16]));
            assertThrows(IllegalArgumentException.class, () -> flat.withMatrix(4, true, 0, new int[64]));
            assertThrows(IllegalArgumentException.class, () -> flat.withMatrix(4, true, 0, new int[16]));
            var weights = new int[16];
            java.util.Arrays.fill(weights, 256);
            assertThrows(IllegalArgumentException.class, () -> flat.withMatrix(4, false, 1, weights));
            assertTrue(flat.isFlat());
            assertEquals(6, H264ScalingMatrices.defaults().matrix(4, true, 2)[0]);
            assertEquals(42, H264ScalingMatrices.defaults().matrix(4, true, 2)[15]);
            assertEquals(35, H264ScalingMatrices.defaults().matrix(8, false, 0)[63]);
            assertEquals(H264ScalingMatrices.defaults(), H264ScalingMatrices.flat()
                    .withMatrix(4, true, 0, H264ScalingMatrices.defaults().matrix(4, true, 0))
                    .withMatrix(4, true, 1, H264ScalingMatrices.defaults().matrix(4, true, 1))
                    .withMatrix(4, true, 2, H264ScalingMatrices.defaults().matrix(4, true, 2))
                    .withMatrix(4, false, 0, H264ScalingMatrices.defaults().matrix(4, false, 0))
                    .withMatrix(4, false, 1, H264ScalingMatrices.defaults().matrix(4, false, 1))
                    .withMatrix(4, false, 2, H264ScalingMatrices.defaults().matrix(4, false, 2))
                    .withMatrix(8, true, 0, H264ScalingMatrices.defaults().matrix(8, true, 0))
                    .withMatrix(8, true, 1, H264ScalingMatrices.defaults().matrix(8, true, 1))
                    .withMatrix(8, true, 2, H264ScalingMatrices.defaults().matrix(8, true, 2))
                    .withMatrix(8, false, 0, H264ScalingMatrices.defaults().matrix(8, false, 0))
                    .withMatrix(8, false, 1, H264ScalingMatrices.defaults().matrix(8, false, 1))
                    .withMatrix(8, false, 2, H264ScalingMatrices.defaults().matrix(8, false, 2)));
        }
    }
}

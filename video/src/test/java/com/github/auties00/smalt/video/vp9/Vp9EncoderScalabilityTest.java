package com.github.auties00.smalt.video.vp9;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Quality;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.video.VideoFrame;
import com.github.auties00.smalt.video.vp9.Vp9VideoEncoderTest.Run;
import com.github.auties00.smalt.video.vp9.internal.Vp9TestVideo;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests the scalability features of the VP9 encoder: tile rows in every usage, the constant
 * bitrate, adaptive quantization, frame dropping, temporal layers and error resilience of the
 * good-quality usage, and spatial layers. Every stream must decode, with the module's decoder and
 * with ffmpeg's two VP9 decoders, to the encoder's own reconstruction or to the module's decode,
 * and the headers ffmpeg's {@code trace_headers} reads must signal what the options asked for.
 */
@DisplayName("VP9 encoder tile rows, layers and good-quality constant bitrate")
class Vp9EncoderScalabilityTest {
    /**
     * The real-time options of a test: 30 frames per second in a 1/30 time base.
     */
    static Vp9EncoderOptions.Builder realtime(int bitrate) {
        return Vp9EncoderOptions.forRealtime().toBuilder().frameRate(new Rational(30, 1)).timeBase(new Rational(1, 30))
                .bitrate(bitrate);
    }

    /**
     * The good-quality constant bitrate options of a test, with the buffer model of
     * {@link Vp9EncoderOptions#forRealtime()}.
     */
    static Vp9EncoderOptions.Builder goodCbr(int bitrate, Vp9EncoderSpeed speed) {
        return realtime(bitrate).usage(Vp9EncoderUsage.GOOD_QUALITY).speed(speed).errorResilient(false)
                .adaptiveQuantization(false).dropFrames(false);
    }

    /**
     * Returns the values of one syntax element of every frame header of a stream, as ffmpeg's
     * {@code trace_headers} bitstream filter reads them.
     */
    static List<Integer> trace(Run run, String element) throws IOException {
        Oracle.assume(Oracle.Tool.FFMPEG);
        var ivf = Files.createTempFile("vp9trace", ".ivf");
        try {
            Files.write(ivf, Vp9VideoEncoderTest.ivf(run.width(), run.height(), run.packets()));
            var output = Oracle.runMerged(Oracle.Tool.FFMPEG, Duration.ofMinutes(2), List.of("-hide_banner", "-i",
                    ivf.toString(), "-c", "copy", "-bsf:v", "trace_headers", "-f", "null", "-"));
            var pattern = Pattern.compile("\\s" + element + "\\s+[01]+ = (\\d+)");
            var values = new ArrayList<Integer>();
            for (var line : output.split("\\R")) {
                var matcher = pattern.matcher(line);
                if (matcher.find()) {
                    values.add(Integer.parseInt(matcher.group(1)));
                }
            }
            return values;
        } finally {
            Files.deleteIfExists(ivf);
        }
    }

    /**
     * Encodes pictures with the good-quality lookahead loop and returns the run of the packets
     * with the MD5 of the module's decode of them.
     */
    static Run encodeAndDecode(int width, int height, Vp9EncoderOptions options, List<YuvPicture> pictures,
                               List<byte[]> decoded) throws Exception {
        var packets = new ArrayList<Packet>();
        try (var encoder = new Vp9Encoder(width, height, options)) {
            for (var i = 0; i < pictures.size(); i++) {
                Codecs.encode(encoder, new VideoFrame(pictures.get(i), i, 1, false), packets::add);
            }
            Codecs.finish(encoder, packets::add);
        }
        var digest = Vp9VideoEncoderTest.md5();
        try (var decoder = new Vp9Decoder(Vp9VideoEncoderTest.track(width, height))) {
            for (var packet : packets) {
                Codecs.decode(decoder, packet, frame -> {
                    var data = Vp9VideoEncoderTest.i420((YuvPicture) frame.picture());
                    digest.update(data);
                    decoded.add(data);
                });
            }
        }
        return new Run(packets, HexFormat.of().formatHex(digest.digest()), List.of(), width, height);
    }

    /** Returns the frames of a packet, splitting a superframe. */
    static List<byte[]> frames(Packet packet) {
        var data = packet.data();
        var marker = data[data.length - 1] & 0xFF;
        if ((marker & 0xE0) == 0xC0) {
            var count = (marker & 7) + 1;
            var mag = ((marker >> 3) & 3) + 1;
            var indexSize = 2 + mag * count;
            if (data.length >= indexSize && (data[data.length - indexSize] & 0xFF) == marker) {
                var frames = new ArrayList<byte[]>();
                var position = 0;
                for (var i = 0; i < count; i++) {
                    var size = 0;
                    for (var b = 0; b < mag; b++) {
                        size |= (data[data.length - indexSize + 1 + i * mag + b] & 0xFF) << (8 * b);
                    }
                    frames.add(Arrays.copyOfRange(data, position, position + size));
                    position += size;
                }
                return frames;
            }
        }
        return List.of(data);
    }

    /** Returns whether a profile 0 frame header sets {@code error_resilient_mode}. */
    static boolean errorResilient(byte[] frame) {
        return (frame[0] & 1) != 0;
    }

    /** Returns the mean luma PSNR of a run's reconstructions against their sources. */
    static double psnr(Throwing.IntFunction<YuvPicture> source, Run run) throws Exception {
        var total = 0.0;
        for (var i = 0; i < run.recon().size(); i++) {
            total += Quality.psnr(Vp9VideoEncoderTest.i420(source.apply(i)), run.recon().get(i));
        }
        return total / run.recon().size();
    }

    @Nested
    @DisplayName("tile rows")
    class TileRows {
        static Stream<Arguments> configurations() {
            return Stream.of(
                    Arguments.of("real time, four tile rows", 176, 288, realtime(250_000).tileRowsLog2(2)
                            .tileColumnsLog2(0).build(), 2),
                    Arguments.of("real time, 2x2 tiles on four threads", 640, 360, realtime(600_000).tileRowsLog2(1)
                            .tileColumnsLog2(1).threads(4).build(), 1),
                    Arguments.of("real time, 4x2 tiles on three threads", 1100, 130, realtime(600_000).tileRowsLog2(1)
                            .tileColumnsLog2(2).threads(3).build(), 1),
                    Arguments.of("good-quality constant bitrate, two tile rows", 176, 144,
                            goodCbr(250_000, Vp9EncoderSpeed.SPEED_4).tileRowsLog2(1).build(), 1),
                    Arguments.of("tile rows lowered to the superblock rows", 64, 64, realtime(100_000).tileRowsLog2(2)
                            .build(), 0),
                    Arguments.of("tile rows lowered to three superblock rows", 176, 144, realtime(150_000)
                            .tileRowsLog2(2).build(), 1),
                    Arguments.of("two tile rows of a 65-pixel picture", 96, 65, realtime(100_000).tileRowsLog2(2)
                            .build(), 1));
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("configurations")
        @DisplayName("frames coded in tile rows decode to the reconstruction and signal the tile rows")
        void decodes(String name, int width, int height, Vp9EncoderOptions options, int rowsLog2) throws Exception {
            var run = Vp9VideoEncoderTest.encode(new Vp9Setup(width, height, options),
                    Vp9TestVideo.synthesize(width, height, 20));
            assertEquals(20, run.packets().size());
            Vp9VideoEncoderTest.assertFfmpegMatches(run);
            var rows = trace(run, "tile_rows_log2");
            assertEquals(20, rows.size());
            assertTrue(rows.stream().allMatch(value -> value == rowsLog2), "tile_rows_log2 " + rows);
        }

        @Test
        @DisplayName("the stream coded in tile rows does not depend on the threads")
        void threads() throws Exception {
            var frames = Vp9TestVideo.synthesize(640, 360, 8);
            var options = realtime(600_000).tileRowsLog2(2).tileColumnsLog2(1);
            var one = Vp9VideoEncoderTest.encode(new Vp9Setup(640, 360, options.threads(1).build()), frames);
            var four = Vp9VideoEncoderTest.encode(new Vp9Setup(640, 360, options.threads(4).build()), frames);
            assertEquals(one.packets().size(), four.packets().size());
            for (var i = 0; i < one.packets().size(); i++) {
                assertArrayEquals(one.packets().get(i).data(), four.packets().get(i).data(), "packet " + i);
            }
        }

        @Test
        @DisplayName("the good-quality lookahead loop codes tile rows")
        void goodQuality() throws Exception {
            var pictures = Vp9TestVideo.synthesize(176, 144, 24);
            var decoded = new ArrayList<byte[]>();
            var options = Vp9EncoderOptions.ofQuality(32).toBuilder().speed(Vp9EncoderSpeed.SPEED_4).tileRowsLog2(1)
                    .build();
            var run = encodeAndDecode(176, 144, options, pictures, decoded);
            assertEquals(24, decoded.size());
            Vp9VideoEncoderTest.assertFfmpegMatches(run);
            assertTrue(trace(run, "tile_rows_log2").stream().allMatch(value -> value == 1));
        }

        @Test
        @DisplayName("the tile row logarithm is checked")
        void validation() {
            assertThrows(IllegalArgumentException.class, () -> realtime(100_000).tileRowsLog2(3).build());
            assertThrows(IllegalArgumentException.class, () -> realtime(100_000).tileRowsLog2(-1).build());
            assertEquals(0, Vp9EncoderOptions.defaults().tileRowsLog2());
        }
    }

    @Nested
    @DisplayName("good quality at a constant bitrate")
    class GoodCbr {
        static Stream<Arguments> configurations() {
            return Stream.of(
                    Arguments.of("speed 0", goodCbr(300_000, Vp9EncoderSpeed.SPEED_0).build()),
                    Arguments.of("speed 1", goodCbr(300_000, Vp9EncoderSpeed.SPEED_1).build()),
                    Arguments.of("speed 2, adaptive quantization", goodCbr(300_000, Vp9EncoderSpeed.SPEED_2)
                            .adaptiveQuantization(true).build()),
                    Arguments.of("speed 3, error resilient", goodCbr(300_000, Vp9EncoderSpeed.SPEED_3)
                            .errorResilient(true).build()),
                    Arguments.of("speed 4, adaptive quantization, error resilient", goodCbr(300_000,
                            Vp9EncoderSpeed.SPEED_4).adaptiveQuantization(true).errorResilient(true).build()),
                    Arguments.of("best quality", goodCbr(300_000, Vp9EncoderSpeed.SPEED_2)
                            .usage(Vp9EncoderUsage.BEST_QUALITY).build()),
                    Arguments.of("two temporal layers", goodCbr(300_000, Vp9EncoderSpeed.SPEED_4).temporalLayers(2)
                            .build()),
                    Arguments.of("three temporal layers, adaptive quantization", goodCbr(300_000,
                            Vp9EncoderSpeed.SPEED_4).temporalLayers(3).adaptiveQuantization(true).build()),
                    Arguments.of("two threads, two tile columns", goodCbr(600_000, Vp9EncoderSpeed.SPEED_4)
                            .threads(2).tileColumnsLog2(1).build()));
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("configurations")
        @DisplayName("every frame is coded at once and decodes to the reconstruction")
        void decodes(String name, Vp9EncoderOptions options) throws Exception {
            var width = options.threads() > 1 ? 640 : 176;
            var height = options.threads() > 1 ? 144 : 144;
            var run = Vp9VideoEncoderTest.encode(new Vp9Setup(width, height, options),
                    Vp9TestVideo.synthesize(width, height, 24));
            assertEquals(24, run.packets().size());
            assertTrue(run.packets().getFirst().keyframe());
            Vp9VideoEncoderTest.assertFfmpegMatches(run);
            var resilient = trace(run, "error_resilient_mode");
            var expected = options.errorResilient() || options.temporalLayers() > 1 ? 1 : 0;
            assertTrue(resilient.stream().allMatch(value -> value == expected), "error_resilient_mode " + resilient);
            if (options.adaptiveQuantization()) {
                assertTrue(trace(run, "segmentation_enabled").contains(1), "no frame refreshes a segment");
            }
        }

        @Test
        @DisplayName("temporal layers follow the real-time layer pattern")
        void temporalLayers() throws MediaException.LimitExceeded, InterruptedException {
            var frames = Vp9TestVideo.synthesize(176, 144, 12);
            try (var encoder = new Vp9Encoder(176, 144, goodCbr(300_000, Vp9EncoderSpeed.SPEED_4).temporalLayers(3)
                    .build())) {
                var layers = new int[frames.size()];
                for (var i = 0; i < frames.size(); i++) {
                    encoder.encodeFrame(new VideoFrame(frames.get(i), i, 1, false)).orElseThrow();
                    layers[i] = encoder.stats().lastTemporalLayer();
                }
                assertArrayEquals(new int[]{0, 2, 1, 2, 0, 2, 1, 2, 0, 2, 1, 2}, layers);
            }
        }

        @Test
        @DisplayName("a natural clip meets its bitrate with a higher quality than real-time coding")
        void natural() throws Exception {
            var frames = Vp9VideoEncoderTest.clip("johnny480.yuv", 640, 480, 45);
            var good = Vp9VideoEncoderTest.encode(new Vp9Setup(640, 480, goodCbr(500_000, Vp9EncoderSpeed.SPEED_4)
                    .threads(4).build()), frames, 45, true, i -> false, null);
            var rt = Vp9VideoEncoderTest.encode(new Vp9Setup(640, 480, realtime(500_000).errorResilient(false)
                    .adaptiveQuantization(false).dropFrames(false).threads(4).build()), frames, 45, true, i -> false,
                    null);
            Vp9VideoEncoderTest.assertFfmpegMatches(good);
            var bytes = good.packets().stream().mapToLong(Packet::size).sum();
            var kbps = bytes * 8.0 * 30 / 45 / 1000;
            assertTrue(kbps > 500 * 0.7 && kbps < 500 * 1.3, "bitrate " + kbps + " kbit/s");
            var goodPsnr = psnr(frames, good);
            var rtPsnr = psnr(frames, rt);
            assertTrue(goodPsnr > rtPsnr, "good " + goodPsnr + " dB, real time " + rtPsnr + " dB");
        }

        @Test
        @DisplayName("the alpha stream comes with every packet")
        void alpha() throws MediaException.LimitExceeded, InterruptedException {
            var pictures = Vp9TestVideo.synthesize(64, 64, 6);
            try (var encoder = new Vp9Encoder(64, 64, goodCbr(150_000, Vp9EncoderSpeed.SPEED_4).alpha(true).build())) {
                for (var i = 0; i < pictures.size(); i++) {
                    var packet = encoder.encodeFrame(new VideoFrame(pictures.get(i), i, 1, false)).orElseThrow();
                    assertTrue(packet.sideData().alphaFrame().isPresent(), "packet " + i);
                }
            }
        }

        @Test
        @DisplayName("frames are dropped when the buffer runs dry, and the stream still decodes")
        void drops() throws Exception {
            var frames = Vp9TestVideo.synthesize(320, 240, 60);
            var kept = Vp9VideoEncoderTest.encode(new Vp9Setup(320, 240, goodCbr(8_000, Vp9EncoderSpeed.SPEED_4)
                    .build()), frames);
            assertEquals(60, kept.packets().size());
            var run = Vp9VideoEncoderTest.encode(new Vp9Setup(320, 240, goodCbr(8_000, Vp9EncoderSpeed.SPEED_4)
                    .dropFrames(true).build()), frames);
            assertTrue(run.packets().size() < 60, "no frame was dropped");
            Vp9VideoEncoderTest.assertFfmpegMatches(run);
        }

        @Test
        @DisplayName("the settings of the lookahead loop and of real time are told apart")
        void validation() throws MediaException.LimitExceeded, InterruptedException {
            var stats = Vp9GoodQualityTest.firstPass(Vp9EncoderOptions.ofBitrate(300_000),
                    Vp9GoodQualityTest.clip(3));
            assertThrows(IllegalArgumentException.class, () -> goodCbr(300_000, Vp9EncoderSpeed.SPEED_2)
                    .firstPassStats(stats).build());
            assertThrows(IllegalArgumentException.class, () -> goodCbr(300_000, Vp9EncoderSpeed.SPEED_2)
                    .spatialLayers(2).build());
            assertThrows(IllegalArgumentException.class, () -> Vp9EncoderOptions.ofBitrate(300_000).toBuilder()
                    .adaptiveQuantization(true).build());
            assertThrows(IllegalArgumentException.class, () -> Vp9EncoderOptions.ofBitrate(300_000).toBuilder()
                    .dropFrames(true).build());
            assertThrows(IllegalArgumentException.class, () -> Vp9EncoderOptions.ofBitrate(300_000).toBuilder()
                    .temporalLayers(2).build());
            assertEquals(Vp9RateControl.CONSTANT_BITRATE, goodCbr(300_000, Vp9EncoderSpeed.SPEED_2).build()
                    .rateControl());
            assertTrue(Vp9EncoderOptions.ofBitrate(300_000).toBuilder().errorResilient(true).build()
                    .errorResilient());
        }
    }

    @Nested
    @DisplayName("error resilience in the lookahead loop")
    class GoodErrorResilience {
        @Test
        @DisplayName("every frame, hidden alternate references included, is error resilient and decodes alike")
        void decodes() throws Exception {
            var pictures = Vp9TestVideo.synthesize(176, 144, 30);
            var decoded = new ArrayList<byte[]>();
            var options = Vp9EncoderOptions.ofQuality(32).toBuilder().speed(Vp9EncoderSpeed.SPEED_3)
                    .errorResilient(true).build();
            var run = encodeAndDecode(176, 144, options, pictures, decoded);
            assertEquals(30, decoded.size());
            var hidden = 0;
            for (var packet : run.packets()) {
                var frames = frames(packet);
                hidden += frames.size() - 1;
                for (var frame : frames) {
                    assertTrue(errorResilient(frame), "a frame is not error resilient");
                }
            }
            assertTrue(hidden > 0, "no alternate reference");
            Vp9VideoEncoderTest.assertFfmpegMatches(run);
            var psnr = 0.0;
            for (var i = 0; i < decoded.size(); i++) {
                psnr += Quality.psnr(Vp9VideoEncoderTest.i420(pictures.get(i)), decoded.get(i));
            }
            assertTrue(psnr / decoded.size() > 32, "psnr " + psnr / decoded.size());
        }

        @Test
        @DisplayName("without error resilience no frame sets it")
        void off() throws Exception {
            var pictures = Vp9TestVideo.synthesize(176, 144, 12);
            var run = encodeAndDecode(176, 144, Vp9EncoderOptions.ofQuality(32).toBuilder()
                    .speed(Vp9EncoderSpeed.SPEED_4).build(), pictures, new ArrayList<>());
            for (var packet : run.packets()) {
                for (var frame : frames(packet)) {
                    assertFalse(errorResilient(frame));
                }
            }
        }
    }

    @Nested
    @DisplayName("spatial layers")
    class SpatialLayers {
        /**
         * The superframes of a spatially scalable run and the reconstruction of every layer of
         * every coded superframe, as packed I420.
         */
        record Layered(List<Packet> packets, List<List<byte[]>> recon, int width, int height, int layers) {
            /** Returns the run of the frames of the layers up to one, with the MD5 of their reconstructions. */
            Run upTo(int layer) {
                var packets = new ArrayList<Packet>();
                var digest = Vp9VideoEncoderTest.md5();
                for (var i = 0; i < this.packets.size(); i++) {
                    var packet = this.packets.get(i);
                    var frames = frames(packet);
                    assertEquals(layers, frames.size(), "superframe " + i);
                    var data = frames.get(0);
                    if (layer > 0) {
                        var kept = new byte[layer + 1][];
                        for (var k = 0; k <= layer; k++) {
                            kept[k] = frames.get(k);
                        }
                        data = superframe(kept);
                    }
                    packets.add(new Packet(1, data, packet.pts(), packet.dts(), packet.duration(), packet.keyframe()));
                    digest.update(recon.get(i).get(layer));
                }
                var shift = layers - 1 - layer;
                return new Run(packets, HexFormat.of().formatHex(digest.digest()), recon.stream()
                        .map(frames -> frames.get(layer)).toList(), width >> shift, height >> shift);
            }
        }

        /** Packs frames into a superframe whose index has 4-byte sizes. */
        static byte[] superframe(byte[][] frames) {
            var total = 0;
            for (var frame : frames) {
                total += frame.length;
            }
            var marker = 0xC0 | (3 << 3) | (frames.length - 1);
            var out = new byte[total + 2 + 4 * frames.length];
            var position = 0;
            for (var frame : frames) {
                System.arraycopy(frame, 0, out, position, frame.length);
                position += frame.length;
            }
            out[position++] = (byte) marker;
            for (var frame : frames) {
                for (var b = 0; b < 4; b++) {
                    out[position++] = (byte) (frame.length >>> (8 * b));
                }
            }
            out[position] = (byte) marker;
            return out;
        }

        /**
         * Encodes pictures, checking that the module's decoder shows the top layer's
         * reconstruction of every superframe, and keeps every layer's reconstruction.
         */
        static Layered encode(int width, int height, Vp9EncoderOptions options, Throwing.IntFunction<YuvPicture> pictures,
                              int count) throws Exception {
            var layers = options.spatialLayers();
            var packets = new ArrayList<Packet>();
            var recon = new ArrayList<List<byte[]>>();
            try (var encoder = new Vp9Encoder(width, height, options);
                 var decoder = new Vp9Decoder(Vp9VideoEncoderTest.track(width, height))) {
                for (var i = 0; i < count; i++) {
                    var packet = encoder.encodeFrame(new VideoFrame(pictures.apply(i), i, 1, false)).orElse(null);
                    if (packet == null) {
                        continue;
                    }
                    packets.add(packet);
                    var frames = new ArrayList<byte[]>();
                    for (var k = 0; k < layers; k++) {
                        var shift = layers - 1 - k;
                        var picture = YuvPicture.allocate(width >> shift, height >> shift, ChromaFormat.YUV420, false,
                                ColorInfo.BT601_LIMITED);
                        encoder.svc().layer(k).copyReconstruction(picture);
                        frames.add(Vp9VideoEncoderTest.i420(picture));
                    }
                    recon.add(frames);
                    var index = i;
                    var shown = new int[1];
                    Codecs.decode(decoder, packet, frame -> {
                        shown[0]++;
                        assertEquals(width, frame.picture().width());
                        assertArrayEquals(frames.get(layers - 1), Vp9VideoEncoderTest.i420((YuvPicture) frame.picture()),
                                "superframe " + index);
                    });
                    assertEquals(1, shown[0], "superframe " + index + " showed no frame");
                }
            }
            return new Layered(packets, recon, width, height, layers);
        }

        /**
         * Checks that the frames of every layer, with the frames of the layers below them, decode
         * to that layer's reconstruction with the module's decoder and with ffmpeg's decoders.
         */
        static void assertLayersDecode(Layered run) throws Exception {
            for (var layer = 0; layer < run.layers(); layer++) {
                var sub = run.upTo(layer);
                var index = new int[1];
                var name = "layer " + layer;
                try (var decoder = new Vp9Decoder(Vp9VideoEncoderTest.track(sub.width(), sub.height()))) {
                    for (var packet : sub.packets()) {
                        Codecs.decode(decoder, packet, frame -> {
                            assertArrayEquals(sub.recon().get(index[0]),
                                    Vp9VideoEncoderTest.i420((YuvPicture) frame.picture()), name + " frame " + index[0]);
                            index[0]++;
                        });
                    }
                }
                assertEquals(sub.packets().size(), index[0]);
                assertFfmpegDecodes(run, layer);
            }
        }

        /**
         * Checks that ffmpeg decodes the frames of the layers up to one as the encoder
         * reconstructed them: libvpx shows the last frame of each superframe, ffmpeg's own
         * decoder every frame.
         */
        static void assertFfmpegDecodes(Layered run, int layer) throws IOException {
            Oracle.assume(Oracle.Tool.FFMPEG);
            var sub = run.upTo(layer);
            var ivf = Files.createTempFile("vp9svc", ".ivf");
            try {
                Files.write(ivf, Vp9VideoEncoderTest.ivf(sub.width(), sub.height(), sub.packets()));
                var shown = new ArrayList<String>();
                var every = new ArrayList<String>();
                for (var frames : run.recon()) {
                    for (var k = 0; k <= layer; k++) {
                        var md5 = HexFormat.of().formatHex(Vp9VideoEncoderTest.md5().digest(frames.get(k)));
                        every.add(md5);
                        if (k == layer) {
                            shown.add(md5);
                        }
                    }
                }
                assertEquals(shown, frameMd5s(ivf, "libvpx-vp9"), "libvpx's decode of layer " + layer + " differs");
                assertEquals(every, frameMd5s(ivf, "vp9"), "ffmpeg's decode of layer " + layer + " differs");
            } finally {
                Files.deleteIfExists(ivf);
            }
        }

        /** Returns the MD5 of every frame a decoder of ffmpeg outputs, in their own sizes. */
        static List<String> frameMd5s(java.nio.file.Path ivf, String decoder) throws IOException {
            var output = new String(Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(5), List.of("-v", "error", "-c:v",
                    decoder, "-i", ivf.toString(), "-noautoscale", "-fps_mode", "passthrough", "-pix_fmt", "yuv420p",
                    "-f", "framemd5", "-")), java.nio.charset.StandardCharsets.US_ASCII);
            var md5s = new ArrayList<String>();
            for (var line : output.split("\\R")) {
                if (!line.isBlank() && !line.startsWith("#")) {
                    var fields = line.split(",");
                    md5s.add(fields[fields.length - 1].strip());
                }
            }
            return md5s;
        }

        /** The real-time options of a spatially scalable test that keeps every superframe. */
        static Vp9EncoderOptions.Builder layered(int bitrate, int layers) {
            return realtime(bitrate).spatialLayers(layers).dropFrames(false);
        }

        static Stream<Arguments> configurations() {
            return Stream.of(
                    Arguments.of("two layers, speed 6", 176, 144, layered(300_000, 2).build()),
                    Arguments.of("three layers, speed 7", 320, 240, layered(500_000, 3)
                            .speed(Vp9EncoderSpeed.SPEED_7).build()),
                    Arguments.of("three layers, speed 5, no cyclic refresh", 176, 144, layered(300_000, 3)
                            .speed(Vp9EncoderSpeed.SPEED_5).adaptiveQuantization(false).build()),
                    Arguments.of("two layers, speed 9", 352, 288, layered(400_000, 2)
                            .speed(Vp9EncoderSpeed.SPEED_9).build()),
                    Arguments.of("three layers, tiles and four threads", 1280, 360, layered(1_200_000, 3)
                            .tileColumnsLog2(2).tileRowsLog2(1).threads(4).build()),
                    Arguments.of("two layers of an unaligned size", 182, 98, layered(200_000, 2).build()));
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("configurations")
        @DisplayName("every layer decodes to its reconstruction, alone with the layers below or with all")
        void decodes(String name, int width, int height, Vp9EncoderOptions options) throws Exception {
            var pictures = Vp9TestVideo.synthesize(width, height, 24);
            var run = encode(width, height, options, pictures::get, pictures.size());
            assertEquals(24, run.packets().size());
            assertTrue(run.packets().getFirst().keyframe());
            assertLayersDecode(run);
            var full = run.upTo(run.layers() - 1);
            var resilient = trace(full, "error_resilient_mode");
            assertEquals(24 * run.layers(), resilient.size());
            assertTrue(resilient.stream().allMatch(value -> value == 1), "error_resilient_mode " + resilient);
            var types = trace(full, "frame_type");
            for (var k = 0; k < run.layers(); k++) {
                assertEquals(k == 0 ? 0 : 1, types.get(k), "frame type of layer " + k + " of the key superframe");
            }
            var refresh = trace(full, "refresh_frame_flags");
            for (var i = 0; i < refresh.size(); i++) {
                var layer = (i + 1) % run.layers();
                assertEquals(1 << layer, refresh.get(i), "refresh_frame_flags of frame " + i + " " + refresh);
            }
        }

        @Test
        @DisplayName("the stream does not depend on the threads")
        void threads() throws Exception {
            var pictures = Vp9TestVideo.synthesize(640, 360, 6);
            var options = layered(800_000, 3);
            var one = encode(640, 360, options.threads(1).build(), pictures::get, 6);
            var four = encode(640, 360, options.threads(4).build(), pictures::get, 6);
            for (var i = 0; i < 6; i++) {
                assertArrayEquals(one.packets().get(i).data(), four.packets().get(i).data(), "superframe " + i);
            }
        }

        @Test
        @DisplayName("a natural clip meets its bitrate with every layer decodable")
        void natural() throws Exception {
            var frames = Vp9VideoEncoderTest.clip("johnny480.yuv", 640, 480, 45);
            var run = encode(640, 480, realtime(900_000).spatialLayers(3).threads(4).build(), frames, 45);
            assertEquals(45, run.packets().size());
            assertLayersDecode(run);
            var kbps = run.packets().stream().mapToLong(Packet::size).sum() * 8.0 * 30 / 45 / 1000;
            assertTrue(kbps > 900 * 0.7 && kbps < 900 * 1.3, "bitrate " + kbps + " kbit/s");
            var psnr = 0.0;
            for (var i = 0; i < 45; i++) {
                psnr += Quality.psnr(Vp9VideoEncoderTest.i420(frames.apply(i)), run.recon().get(i).get(2));
            }
            assertTrue(psnr / 45 > 32, "psnr " + psnr / 45);
        }

        @Test
        @DisplayName("an empty buffer drops whole superframes, and the stream still decodes")
        void drops() throws Exception {
            var pictures = Vp9TestVideo.synthesize(320, 240, 60);
            var run = encode(320, 240, realtime(12_000).spatialLayers(2).build(), pictures::get, 60);
            assertTrue(run.packets().size() < 60, "no superframe was dropped");
            assertLayersDecode(run);
        }

        @Test
        @DisplayName("forced and periodic key frames start superframes whose upper layers predict from the base")
        void keyFrames() throws MediaException.Unsupported, MediaException.LimitExceeded, InterruptedException {
            var pictures = Vp9TestVideo.synthesize(176, 144, 20);
            var options = layered(300_000, 2).keyframeInterval(8).build();
            var packets = new ArrayList<Packet>();
            try (var encoder = new Vp9Encoder(176, 144, options)) {
                for (var i = 0; i < 20; i++) {
                    if (i == 5) {
                        encoder.requestKeyframe();
                    }
                    packets.add(encoder.encodeFrame(new VideoFrame(pictures.get(i), i, 1, false)).orElseThrow());
                }
            }
            for (var i = 0; i < 20; i++) {
                var key = i == 0 || i == 5 || i == 13;
                var frames = frames(packets.get(i));
                assertEquals(key, packets.get(i).keyframe(), "superframe " + i);
                assertEquals(key, Vp9VideoEncoderTest.isKey(new Packet(1, frames.get(0), i, i, 1, false)));
                assertFalse(Vp9VideoEncoderTest.isKey(new Packet(1, frames.get(1), i, i, 1, false)));
            }
        }

        @Test
        @DisplayName("the layer settings are checked")
        void validation() throws MediaException.Unsupported, MediaException.LimitExceeded {
            assertThrows(IllegalArgumentException.class, () -> realtime(300_000).spatialLayers(4).build());
            assertThrows(IllegalArgumentException.class, () -> realtime(300_000).spatialLayers(0).build());
            assertThrows(IllegalArgumentException.class, () -> realtime(300_000).spatialLayers(2).temporalLayers(2)
                    .build());
            assertThrows(IllegalArgumentException.class, () -> realtime(300_000).spatialLayers(2).alpha(true)
                    .build());
            assertThrows(IllegalArgumentException.class, () -> realtime(300_000).spatialLayers(2)
                    .pictureFormat(Vp9Subsampling.YUV420, 10).build());
            assertThrows(IllegalArgumentException.class, () -> realtime(300_000).spatialLayers(2)
                    .pictureFormat(Vp9Subsampling.YUV444, 8).build());
            var options = realtime(300_000).spatialLayers(3).build();
            assertThrows(IllegalArgumentException.class, () -> new Vp9Encoder(178, 144, options));
            assertThrows(IllegalArgumentException.class, () -> new Vp9Encoder(176, 146, options));
            try (var encoder = new Vp9Encoder(176, 144, options)) {
                assertThrows(IllegalArgumentException.class,
                        () -> encoder.reconfigure(options.toBuilder().spatialLayers(2).build()));
                encoder.setTargetBitrate(200_000);
                assertEquals(200_000, encoder.options().bitrate());
            }
        }
    }
}

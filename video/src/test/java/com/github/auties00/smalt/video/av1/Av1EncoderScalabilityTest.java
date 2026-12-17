package com.github.auties00.smalt.video.av1;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.image.ops.ResizeFilter;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.VideoFrame;
import com.github.auties00.smalt.video.av1.internal.FrameHeader;
import com.github.auties00.smalt.video.av1.internal.Obu;
import com.github.auties00.smalt.video.av1.internal.encoder.Av1EncTesting;
import com.github.auties00.smalt.video.vp9.internal.Vp9TestVideo;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the scalability tools of the AV1 encoder: spatial layers (AV1 specification 7.5 and 7.18,
 * operating points) and switch frames ({@code SWITCH_FRAME}, 5.9.2 and 7.20). The streams must have
 * the layer structure and frame types the options ask for, decode with the module's decoder close to
 * the sources at every operating point, and decode with dav1d (through ffmpeg, at the same operating
 * points) exactly as with the module's decoder; spliced streams must decode across their switch
 * frame.
 */
class Av1EncoderScalabilityTest {
    private static final Rational TIME_BASE = new Rational(1, 90_000);

    private static final int WIDTH = 192;

    private static final int HEIGHT = 128;

    @ParameterizedTest(name = "{0} spatial x {1} temporal layers")
    @CsvSource({"2, 1", "3, 1", "2, 2", "3, 3"})
    @DisplayName("spatial layers code one frame per layer and every operating point decodes, as dav1d does")
    void spatialLayers(int spatial, int temporal) throws Exception {
        var frames = 16;
        var pictures = Vp9TestVideo.synthesize(WIDTH, HEIGHT, frames);
        var options = Av1EncoderOptions.forRealtime().toBuilder().bitrate(600_000).dropFrames(false)
                .spatialLayers(spatial).temporalLayers(temporal).timeBase(TIME_BASE).build();
        var packets = new ArrayList<Packet>();
        byte[] config;
        try (var encoder = new Av1Encoder(WIDTH, HEIGHT, options)) {
            for (var i = 0; i < frames; i++) {
                if (i == 8) {
                    encoder.requestKeyframe();
                }
                packets.add(encoder.encodeFrame(new VideoFrame(pictures.get(i), i * 3000L, 3000, false))
                        .orElseThrow());
            }
            config = encoder.codecConfig().orElseThrow();
        }
        var widths = new int[spatial];
        var heights = new int[spatial];
        for (var s = 0; s < spatial; s++) {
            widths[s] = layerSize(WIDTH, spatial - 1 - s);
            heights[s] = layerSize(HEIGHT, spatial - 1 - s);
        }
        var headers = new Av1StreamHeaders();
        var temporalIds = new int[frames];
        for (var i = 0; i < frames; i++) {
            var units = headers.parse(packets.get(i).data());
            assertEquals(Obu.OBU_TD, units.getFirst().type(), "packet " + i + " starts with a temporal delimiter");
            var layerFrames = units.stream().filter(u -> u.frame() != null).toList();
            assertEquals(spatial, layerFrames.size(), "frames of packet " + i);
            for (var s = 0; s < spatial; s++) {
                var unit = layerFrames.get(s);
                var hdr = unit.frame();
                assertTrue(unit.extension(), "extension header");
                assertEquals(s, unit.spatialId(), "spatial id");
                assertEquals(layerFrames.getFirst().temporalId(), unit.temporalId(), "temporal id of the unit");
                assertEquals(widths[s], hdr.upscaledWidth, "width of layer " + s);
                assertEquals(heights[s], hdr.height, "height of layer " + s);
                assertTrue(hdr.showFrame, "every layer frame is shown");
                var key = (i == 0 || i == 8) && s == 0;
                assertEquals(key ? FrameHeader.KEY : FrameHeader.INTER, hdr.frameType, "frame type of " + i
                        + " layer " + s);
                assertEquals(layerFrames.getFirst().frame().frameOffset, hdr.frameOffset, "shared order hint");
            }
            temporalIds[i] = layerFrames.getFirst().temporalId();
            assertEquals(i == 0 || i == 8, packets.get(i).keyframe(), "key packet " + i);
        }
        var seq = headers.seq;
        assertEquals(spatial * temporal, seq.numOperatingPoints, "operating points");
        assertEquals(WIDTH, seq.maxWidth);
        assertEquals(HEIGHT, seq.maxHeight);
        var file = Scratch.directory("av1-svc").resolve("svc-" + spatial + "x" + temporal + ".ivf");
        Files.write(file, Av1EncTesting.ivf(WIDTH, HEIGHT, packets.stream().map(Packet::data).toList()));
        var ffmpeg = Oracle.find(Oracle.Tool.FFMPEG).isPresent();
        for (var s = 0; s < spatial; s++) {
            for (var t = 0; t < temporal; t++) {
                var op = s * temporal + t;
                var topSpatial = spatial - 1 - s;
                var topTemporal = temporal - 1 - t;
                var decoded = decode(config, packets, Av1DecoderOptions.builder().operatingPoint(op).build());
                var expected = new ArrayList<Integer>();
                for (var i = 0; i < frames; i++) {
                    if (temporalIds[i] <= topTemporal) {
                        expected.add(i);
                    }
                }
                assertEquals(expected.size(), decoded.size(), "pictures of operating point " + op);
                for (var k = 0; k < decoded.size(); k++) {
                    var picture = decoded.get(k);
                    assertEquals(widths[topSpatial], picture.width(), "width at operating point " + op);
                    assertEquals(heights[topSpatial], picture.height(), "height at operating point " + op);
                    var source = scaled(pictures.get(expected.get(k)), widths[topSpatial], heights[topSpatial]);
                    var psnr = Av1EncoderPictureFormatTest.psnr(source, picture, 8);
                    assertTrue(psnr > 26, "operating point " + op + " picture " + k + " psnr " + psnr);
                }
                if (ffmpeg) {
                    var reference = Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(2), List.of("-v", "error",
                            "-c:v", "libdav1d", "-oppoint", Integer.toString(op), "-i", file.toString(), "-map",
                            "0:v:0", "-noautoscale", "-fps_mode", "passthrough", "-f", "rawvideo", "-pix_fmt",
                            "yuv420p", "-"));
                    assertArrayEquals(reference, raw(decoded), "dav1d output at operating point " + op);
                }
            }
        }
        var all = decode(config, packets, Av1DecoderOptions.builder().allLayers(true).build());
        assertEquals(frames * spatial, all.size(), "every layer frame is output with all layers");
        if (ffmpeg) {
            var reference = Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(2), List.of("-v", "error", "-c:v",
                    "libdav1d", "-alllayers", "1", "-i", file.toString(), "-map", "0:v:0", "-noautoscale", "-fps_mode",
                    "passthrough", "-f", "rawvideo", "-pix_fmt", "yuv420p", "-"));
            assertArrayEquals(reference, raw(all), "dav1d output of every layer");
        }
    }

    @Test
    @DisplayName("switch frames come at their interval, refresh every slot and decode as dav1d and libaom do")
    void switchFrames() throws Exception {
        var frames = 14;
        var pictures = Vp9TestVideo.synthesize(WIDTH, HEIGHT, frames);
        var packets = encode(pictures, 0, frames, 500_000, 4, 1);
        var headers = new Av1StreamHeaders();
        for (var i = 0; i < frames; i++) {
            var hdr = headers.frames(packets.get(i).data()).getFirst().frame();
            var expected = i == 0 ? FrameHeader.KEY : i % 4 == 0 ? FrameHeader.SWITCH : FrameHeader.INTER;
            assertEquals(expected, hdr.frameType, "frame type of " + i);
            if (expected == FrameHeader.SWITCH) {
                assertEquals(0xFF, hdr.refreshFrameFlags, "a switch frame refreshes every slot");
                assertTrue(hdr.errorResilientMode, "a switch frame is error resilient");
                assertEquals(FrameHeader.PRIMARY_REF_NONE, hdr.primaryRefFrame);
                assertTrue(hdr.frameSizeOverride, "a switch frame signals its size");
            }
            assertEquals(i == 0, packets.get(i).keyframe(), "key packet " + i);
        }
        var decoded = decode(null, packets, Av1DecoderOptions.builder().build());
        assertEquals(frames, decoded.size());
        for (var i = 0; i < frames; i++) {
            var psnr = Av1EncoderPictureFormatTest.psnr(pictures.get(i), decoded.get(i), 8);
            assertTrue(psnr > 28, "frame " + i + " psnr " + psnr);
        }
        compareWithOracles("switch", packets, decoded);
    }

    @ParameterizedTest(name = "{0} temporal layers")
    @CsvSource({"1", "3"})
    @DisplayName("a stream spliced at a switch frame of another bitrate decodes across it, as dav1d and libaom do")
    void switchBetweenStreams(int temporal) throws Exception {
        var frames = 16;
        var pictures = Vp9TestVideo.synthesize(WIDTH, HEIGHT, frames);
        var low = encode(pictures, 0, frames, 250_000, 8, temporal);
        var high = encode(pictures, 0, frames, 1_200_000, 8, temporal);
        var spliced = new ArrayList<Packet>(low.subList(0, 8));
        spliced.addAll(high.subList(8, frames));
        var decoded = decode(null, spliced, Av1DecoderOptions.builder().build());
        assertEquals(frames, decoded.size());
        for (var i = 0; i < frames; i++) {
            var psnr = Av1EncoderPictureFormatTest.psnr(pictures.get(i), decoded.get(i), 8);
            assertTrue(psnr > 26, "frame " + i + " psnr " + psnr);
        }
        compareWithOracles("splice-" + temporal, spliced, decoded);
    }

    @Test
    @DisplayName("the options reject spatial layers and switch frames the usage cannot code")
    void rejectsUnsupportedCombinations() throws MediaException.LimitExceeded {
        assertThrows(IllegalArgumentException.class,
                () -> Av1EncoderOptions.ofQuality(60).toBuilder().spatialLayers(2).build());
        assertThrows(IllegalArgumentException.class,
                () -> Av1EncoderOptions.forRealtime().toBuilder().spatialLayers(4).build());
        assertThrows(IllegalArgumentException.class,
                () -> Av1EncoderOptions.forRealtime().toBuilder().spatialLayers(2).superResolution(12).build());
        assertThrows(IllegalArgumentException.class,
                () -> Av1EncoderOptions.forRealtime().toBuilder().spatialLayers(2)
                        .timingInfo(Av1TimingInfo.CONSTANT_FRAME_RATE).build());
        assertThrows(IllegalArgumentException.class,
                () -> Av1EncoderOptions.ofQuality(60).toBuilder().switchFrameInterval(4).build());
        assertThrows(IllegalArgumentException.class,
                () -> Av1EncoderOptions.forRealtime().toBuilder().switchFrameInterval(0).build());
        var options = Av1EncoderOptions.forRealtime().toBuilder().spatialLayers(2).switchFrameInterval(30).build();
        assertEquals(2, options.spatialLayers());
        assertEquals(30, options.switchFrameInterval().orElseThrow());
        assertFalse(options.toBuilder().noSwitchFrames().build().switchFrameInterval().isPresent());
        try (var encoder = new Av1Encoder(64, 64, options)) {
            assertThrows(IllegalArgumentException.class,
                    () -> encoder.reconfigure(options.toBuilder().spatialLayers(1).build()));
        }
    }

    @Test
    @DisplayName("a size change of a spatial stream restarts it with a key frame and new layer sizes")
    void spatialResize() throws Exception {
        var options = Av1EncoderOptions.forRealtime().toBuilder().bitrate(400_000).dropFrames(false)
                .spatialLayers(2).timeBase(TIME_BASE).build();
        var first = Vp9TestVideo.synthesize(WIDTH, HEIGHT, 3);
        var second = Vp9TestVideo.synthesize(128, 96, 3);
        var packets = new ArrayList<Packet>();
        try (var encoder = new Av1Encoder(WIDTH, HEIGHT, options)) {
            for (var i = 0; i < 3; i++) {
                packets.add(encoder.encodeFrame(new VideoFrame(first.get(i), i * 3000L, 3000, false)).orElseThrow());
            }
            encoder.reconfigure(128, 96);
            for (var i = 0; i < 3; i++) {
                packets.add(encoder.encodeFrame(new VideoFrame(second.get(i), (i + 3) * 3000L, 3000, false))
                        .orElseThrow());
            }
        }
        assertTrue(packets.get(3).keyframe(), "the first frame of the new size is a key frame");
        var headers = new Av1StreamHeaders();
        for (var i = 0; i < packets.size(); i++) {
            var layers = headers.frames(packets.get(i).data());
            assertEquals(i < 3 ? WIDTH / 2 : 64, layers.getFirst().frame().upscaledWidth, "base width of " + i);
            assertEquals(i < 3 ? WIDTH : 128, layers.getLast().frame().upscaledWidth, "top width of " + i);
        }
        var decoded = decode(null, packets, Av1DecoderOptions.builder().build());
        assertEquals(6, decoded.size());
        assertEquals(128, decoded.getLast().width());
    }

    /**
     * Encodes pictures in the real-time usage.
     *
     * @param pictures the pictures
     * @param from the first picture
     * @param to the end of the pictures
     * @param bitrate the target bitrate
     * @param switchInterval the switch frame interval
     * @param temporal the number of temporal layers
     * @return the packets
     * @throws MediaException.Unsupported if the picture has no form the encoder codes
     * @throws MediaException.CapacityExceeded if the coded frame exceeds a size the format can hold
     */
    private static List<Packet> encode(List<? extends Picture> pictures, int from, int to, long bitrate, int switchInterval,
                                       int temporal) throws Exception {
        var options = Av1EncoderOptions.forRealtime().toBuilder().bitrate(bitrate).dropFrames(false)
                .switchFrameInterval(switchInterval).temporalLayers(temporal).timeBase(TIME_BASE).build();
        var packets = new ArrayList<Packet>();
        try (var encoder = new Av1Encoder(WIDTH, HEIGHT, options)) {
            for (var i = from; i < to; i++) {
                packets.add(encoder.encodeFrame(new VideoFrame(pictures.get(i), i * 3000L, 3000, false))
                        .orElseThrow());
            }
        }
        return packets;
    }

    /**
     * Requires dav1d and libaom (through ffmpeg) to decode packets to the module decoder's pictures.
     *
     * @param name the scratch file name
     * @param packets the packets
     * @param decoded the module decoder's pictures
     * @throws IOException if the scratch file cannot be written
     */
    private static void compareWithOracles(String name, List<Packet> packets, List<Picture> decoded)
            throws IOException {
        if (Oracle.find(Oracle.Tool.FFMPEG).isEmpty()) {
            return;
        }
        var file = Scratch.directory("av1-svc").resolve(name + ".ivf");
        Files.write(file, Av1EncTesting.ivf(WIDTH, HEIGHT, packets.stream().map(Packet::data).toList()));
        var ours = raw(decoded);
        var dav1d = Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(2), List.of("-v", "error", "-c:v", "libdav1d",
                "-i", file.toString(), "-f", "rawvideo", "-pix_fmt", "yuv420p", "-"));
        assertArrayEquals(dav1d, ours, "dav1d output");
        assertArrayEquals(Av1EncTesting.ffmpegDecode(file), ours, "libaom output");
    }

    /**
     * Returns the size of a spatial layer: the size halved {@code shift} times, rounded down and
     * then made even, as the class documentation of the encoder's options states.
     *
     * @param size the picture size
     * @param shift the number of halvings
     * @return the layer size
     */
    private static int layerSize(int size, int shift) {
        if (shift == 0) {
            return size;
        }
        var scaled = size >> shift;
        return scaled + (scaled & 1);
    }

    /**
     * Returns a source picture at a layer size, for the quality check.
     *
     * @param picture the source
     * @param width the layer width
     * @param height the layer height
     * @return the picture at that size
     */
    private static Picture scaled(Picture picture, int width, int height) throws MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded {
        return ImageOps.resize(picture, width, height, ResizeFilter.LANCZOS3);
    }

    /**
     * Decodes packets with the module's decoder.
     *
     * @param config the codec configuration, or {@code null}
     * @param packets the packets
     * @param options the decoder options
     * @return copies of the output pictures
     */
    private static List<Picture> decode(byte[] config, List<Packet> packets, Av1DecoderOptions options)
            throws Exception {
        var builder = VideoTrack.builder().id(1).codec(Codec.AV1).timeBase(TIME_BASE).width(WIDTH).height(HEIGHT);
        if (config != null) {
            builder.codecConfig(config);
        }
        var out = new ArrayList<Picture>();
        try (var decoder = new Av1Decoder(builder.build(), options)) {
            for (var p : packets) {
                Codecs.decode(decoder, p, frame -> out.add(Av1EncTesting.copy((YuvPicture) frame.picture())));
            }
        }
        return out;
    }

    /**
     * Concatenates pictures as raw planar frames.
     *
     * @param pictures the pictures
     * @return the bytes
     */
    private static byte[] raw(List<Picture> pictures) {
        var out = new ByteArrayOutputStream();
        for (var p : pictures) {
            out.writeBytes(Av1EncoderPictureFormatTest.raw(p));
        }
        return out.toByteArray();
    }
}

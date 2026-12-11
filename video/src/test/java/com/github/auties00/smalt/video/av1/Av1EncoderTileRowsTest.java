package com.github.auties00.smalt.video.av1;

import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.video.VideoFrame;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers tile rows ({@code tile_info()}, AV1 specification 5.9.15) in every usage of the AV1 encoder:
 * the frames must carry the requested uniform tile rows, the stream must not depend on the thread
 * count (the rows of several tile rows run in one wavefront), and it must decode with the module's
 * decoder close to the source and with dav1d and libaom (through ffmpeg) exactly as with the module's
 * decoder.
 */
class Av1EncoderTileRowsTest {
    private static final Rational TIME_BASE = new Rational(1, 90_000);

    private static final int WIDTH = 320;

    private static final int HEIGHT = 256;

    @ParameterizedTest(name = "{0}, {1} tile rows log2, {2} tile columns log2")
    @CsvSource({"REALTIME, 1, 0", "REALTIME, 2, 1", "GOOD_QUALITY, 2, 0", "GOOD_QUALITY, 0, 1", "GOOD_QUALITY, 1, 1",
            "ALL_INTRA, 2, 1"})
    @DisplayName("frames carry the tile rows, independently of the thread count, and decode as dav1d and libaom do")
    void tileRows(Av1EncoderUsage usage, int rowsLog2, int colsLog2) throws Exception {
        var frames = usage == Av1EncoderUsage.ALL_INTRA ? 3 : 10;
        var pictures = Vp9TestVideo.synthesize(WIDTH, HEIGHT, frames);
        var single = encode(usage, rowsLog2, colsLog2, 1, pictures);
        var threaded = encode(usage, rowsLog2, colsLog2, 4, pictures);
        assertEquals(frames, single.size());
        for (var i = 0; i < frames; i++) {
            assertArrayEquals(single.get(i).data(), threaded.get(i).data(), "packet " + i + " with 4 threads");
        }
        var headers = new Av1StreamHeaders();
        for (var i = 0; i < frames; i++) {
            for (var unit : headers.frames(single.get(i).data())) {
                var hdr = unit.frame();
                if (hdr.showExistingFrame) {
                    continue;
                }
                assertEquals(1 << rowsLog2, hdr.tilingRows, "tile rows of packet " + i);
                assertEquals(1 << colsLog2, hdr.tilingCols, "tile columns of packet " + i);
            }
        }
        var units = single.stream().map(Packet::data).toList();
        var decoded = Av1EncTesting.decode(WIDTH, HEIGHT, units);
        assertEquals(frames, decoded.size());
        for (var i = 0; i < frames; i++) {
            var psnr = Av1EncoderPictureFormatTest.psnr(pictures.get(i), decoded.get(i), 8);
            assertTrue(psnr > 28, "frame " + i + " psnr " + psnr);
        }
        if (Oracle.find(Oracle.Tool.FFMPEG).isEmpty()) {
            return;
        }
        var file = Scratch.directory("av1-tiles").resolve(usage + "-" + rowsLog2 + "-" + colsLog2 + ".ivf");
        Files.write(file, Av1EncTesting.ivf(WIDTH, HEIGHT, units));
        var ours = new ByteArrayOutputStream();
        for (var picture : decoded) {
            ours.writeBytes(Av1EncTesting.raw(picture));
        }
        var dav1d = Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(2), List.of("-v", "error", "-c:v", "libdav1d",
                "-i", file.toString(), "-f", "rawvideo", "-pix_fmt", "yuv420p", "-"));
        assertArrayEquals(dav1d, ours.toByteArray(), "dav1d output");
        assertArrayEquals(Av1EncTesting.ffmpegDecode(file), ours.toByteArray(), "libaom output");
    }

    @Test
    @DisplayName("the tile row logarithm is checked and kept by the builder")
    void options() {
        assertEquals(0, Av1EncoderOptions.defaults().tileRowsLog2());
        assertEquals(3, Av1EncoderOptions.builder().tileRowsLog2(3).build().tileRowsLog2());
        assertThrows(IllegalArgumentException.class, () -> Av1EncoderOptions.builder().tileRowsLog2(7).build());
        assertThrows(IllegalArgumentException.class, () -> Av1EncoderOptions.builder().tileRowsLog2(-1).build());
    }

    /**
     * Encodes pictures with tile rows.
     *
     * @param usage the usage
     * @param rowsLog2 the tile row logarithm
     * @param colsLog2 the tile column logarithm
     * @param threads the thread count
     * @param pictures the pictures
     * @return the packets
     */
    private static List<Packet> encode(Av1EncoderUsage usage, int rowsLog2, int colsLog2, int threads,
                                       List<YuvPicture> pictures) throws Exception {
        var base = switch (usage) {
            case REALTIME -> Av1EncoderOptions.forRealtime().toBuilder().bitrate(800_000).dropFrames(false);
            case GOOD_QUALITY -> Av1EncoderOptions.ofQuality(60).toBuilder().lookahead(8);
            case ALL_INTRA -> Av1EncoderOptions.forIntraOnly(70).toBuilder();
        };
        var options = base.tileRowsLog2(rowsLog2).tileColumnsLog2(colsLog2).threads(threads).timeBase(TIME_BASE)
                .build();
        var packets = new ArrayList<Packet>();
        try (var encoder = new Av1Encoder(WIDTH, HEIGHT, options)) {
            for (var i = 0; i < pictures.size(); i++) {
                Picture picture = pictures.get(i);
                Codecs.encode(encoder, new VideoFrame(picture, i * 3000L, 3000, false), packets::add);
            }
            Codecs.finish(encoder, packets::add);
        }
        return packets;
    }
}

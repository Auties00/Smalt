package com.github.auties00.smalt.video.av1;

import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.video.av1.internal.SequenceHeader;
import com.github.auties00.smalt.video.av1.internal.encoder.Av1EncTesting;
import com.github.auties00.smalt.video.av1.internal.encoder.StillTesting;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers intra block copy through the public encoder: the key frames of the intra-only and
 * good-quality usages code a list view of repeated items with it when the screen content tools are
 * on, and dav1d and libaom, through ffmpeg, decode every stream to exactly the module decoder's
 * output, in every chroma format and at 8 and 10 bits.
 */
class Av1EncoderIntraBlockCopyTest {
    private static final int WIDTH = 448;

    private static final int HEIGHT = 256;

    private static final Rational TIME_BASE = new Rational(1, 90_000);

    static Stream<Arguments> streams() {
        return Stream.of(
                Arguments.of(Av1EncoderUsage.ALL_INTRA, ChromaFormat.YUV420, 8),
                Arguments.of(Av1EncoderUsage.ALL_INTRA, ChromaFormat.YUV444, 8),
                Arguments.of(Av1EncoderUsage.ALL_INTRA, ChromaFormat.YUV422, 10),
                Arguments.of(Av1EncoderUsage.ALL_INTRA, ChromaFormat.MONOCHROME, 8),
                Arguments.of(Av1EncoderUsage.GOOD_QUALITY, ChromaFormat.YUV420, 8),
                Arguments.of(Av1EncoderUsage.GOOD_QUALITY, ChromaFormat.YUV444, 10));
    }

    /** The list view as a picture of a format: the page's planes, scrolled down by a few rows per frame. */
    private static Picture frame(ChromaFormat format, int depth, int index) {
        var layout = switch (format) {
            case MONOCHROME -> SequenceHeader.LAYOUT_I400;
            case YUV420 -> SequenceHeader.LAYOUT_I420;
            case YUV422 -> SequenceHeader.LAYOUT_I422;
            default -> SequenceHeader.LAYOUT_I444;
        };
        var page = StillTesting.textPage(WIDTH, HEIGHT + 64, layout, depth, 5);
        var scroll = 4 * index;
        Picture picture = depth == 8
                ? YuvPicture.allocate(WIDTH, HEIGHT, format, false, ColorInfo.BT709_LIMITED)
                : Yuv16Picture.allocate(WIDTH, HEIGHT, format, depth, false, ColorInfo.BT709_LIMITED);
        for (var p = 0; p < page.planeCount(); p++) {
            var ssy = p == 0 || layout != SequenceHeader.LAYOUT_I420 ? 0 : 1;
            var w = page.planeWidth(p);
            var h = (HEIGHT + ssy) >> ssy;
            var offset = (scroll >> ssy) * page.strides()[p];
            for (var y = 0; y < h; y++) {
                for (var x = 0; x < w; x++) {
                    var v = page.data()[p][offset + y * page.strides()[p] + x];
                    switch (picture) {
                        case YuvPicture yuv -> {
                            var plane = p == 0 ? yuv.y() : p == 1 ? yuv.u() : yuv.v();
                            plane[y * (p == 0 ? yuv.yStride() : yuv.uvStride()) + x] = (byte) v;
                        }
                        case Yuv16Picture yuv -> {
                            var plane = p == 0 ? yuv.y() : p == 1 ? yuv.u() : yuv.v();
                            plane[y * (p == 0 ? yuv.yStride() : yuv.uvStride()) + x] = v;
                        }
                        default -> throw new AssertionError();
                    }
                }
            }
        }
        return picture;
    }

    @ParameterizedTest(name = "{0} {1} {2}-bit")
    @MethodSource("streams")
    @DisplayName("key frames use intra block copy and decode to dav1d's and libaom's output exactly")
    void codes(Av1EncoderUsage usage, ChromaFormat format, int depth) throws IOException {
        var frames = usage == Av1EncoderUsage.ALL_INTRA ? 2 : 4;
        var sources = new ArrayList<Picture>();
        for (var i = 0; i < frames; i++) {
            sources.add(frame(format, depth, i));
        }
        var base = usage == Av1EncoderUsage.ALL_INTRA ? Av1EncoderOptions.forIntraOnly(70).toBuilder()
                : Av1EncoderOptions.ofQuality(70).toBuilder().speed(Av1EncoderSpeed.FAST).lookahead(4);
        var options = base.timeBase(TIME_BASE).screenContent(Av1ScreenContent.ALWAYS).pictureFormat(format, depth)
                .build();
        List<Packet> packets;
        List<Picture> decoded;
        try (var encoder = new Av1Encoder(WIDTH, HEIGHT, options)) {
            packets = Av1EncoderPictureFormatTest.encode(encoder, sources);
            decoded = Av1EncoderPictureFormatTest.decode(encoder, packets);
        }
        assertEquals(frames, decoded.size(), "decoded frames");
        var headers = new Av1StreamHeaders();
        var intrabc = 0;
        for (var packet : packets) {
            for (var unit : headers.parse(packet.data())) {
                if (unit.frame() != null && unit.frame().allowIntrabc) {
                    intrabc++;
                }
            }
        }
        assertTrue(intrabc > 0, "a key frame allows intra block copy");
        for (var i = 0; i < frames; i++) {
            var psnr = Av1EncoderPictureFormatTest.psnr(sources.get(i), decoded.get(i), depth);
            assertTrue(psnr > 35, "frame " + i + " psnr " + psnr);
        }
        Skip.unless(Oracle.find(Oracle.Tool.FFMPEG).isPresent(), "oracle:ffmpeg", "ffmpeg not available");
        var units = new ArrayList<byte[]>();
        for (var p : packets) {
            units.add(p.data());
        }
        var file = Scratch.directory("av1-intrabc").resolve(usage + "-" + format + "-" + depth + ".ivf");
        Files.write(file, Av1EncTesting.ivf(WIDTH, HEIGHT, units));
        var ours = new ByteArrayOutputStream();
        for (var p : decoded) {
            ours.writeBytes(Av1EncoderPictureFormatTest.raw(p));
        }
        var pixelFormat = Av1EncoderPictureFormatTest.pixelFormat(format, depth);
        for (var decoder : List.of("libdav1d", "libaom-av1")) {
            var reference = Oracle.decodeVideo(file, List.of("-c:v", decoder), pixelFormat, 0);
            assertArrayEquals(reference, ours.toByteArray(), decoder + " output");
        }
    }
}

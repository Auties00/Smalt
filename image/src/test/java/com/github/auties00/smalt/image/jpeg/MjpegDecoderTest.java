package com.github.auties00.smalt.image.jpeg;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.image.support.ImageMagick;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.VideoDecoderOptions;
import com.github.auties00.smalt.video.VideoDecoders;
import com.github.auties00.smalt.video.VideoFrame;
import com.github.auties00.smalt.testkit.Oracle;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers {@link MjpegDecoder}: frames decode to the planes {@link JpegDecoder} produces, packets
 * become key frames with their timestamps, the registry serves Motion-JPEG tracks, and the limits
 * and the track codec are checked.
 */
@DisplayName("MjpegDecoder")
class MjpegDecoderTest {
    private static byte[] jpeg(ChromaFormat format) throws MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException {
        var picture = RgbaPicture.allocate(48, 32, false);
        var pixels = picture.pixels();
        for (var i = 0; i < pixels.length; i += 4) {
            pixels[i] = (byte) (i * 7);
            pixels[i + 1] = (byte) (i >> 2);
            pixels[i + 2] = (byte) (i >> 4);
            pixels[i + 3] = (byte) 255;
        }
        return JpegEncoder.encode(picture, JpegEncoderOptions.ofQuality(85).toBuilder().chromaFormat(format).build());
    }

    private static VideoTrack track(Codec codec) {
        return VideoTrack.builder().id(1).codec(codec).timeBase(new Rational(1, 1000)).width(48).height(32).build();
    }

    private static byte[] planes(YuvPicture picture) {
        var out = new ArrayList<Byte>();
        for (var y = 0; y < picture.height(); y++) {
            for (var x = 0; x < picture.width(); x++) {
                out.add(picture.y()[y * picture.yStride() + x]);
            }
        }
        if (picture.u() != null) {
            for (var y = 0; y < picture.chromaHeight(); y++) {
                for (var x = 0; x < picture.chromaWidth(); x++) {
                    out.add(picture.u()[y * picture.uvStride() + x]);
                    out.add(picture.v()[y * picture.uvStride() + x]);
                }
            }
        }
        var bytes = new byte[out.size()];
        for (var i = 0; i < bytes.length; i++) {
            bytes[i] = out.get(i);
        }
        return bytes;
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ChromaFormat.class)
    @DisplayName("decodes a frame to the planes of the still decoder, also at an offset")
    void sameAsStill(ChromaFormat format) throws IOException, MediaException, InterruptedException {
        var jpeg = jpeg(format);
        var still = (YuvPicture) JpegDecoder.decode(MediaSource.of(jpeg)).picture();
        var decoder = new MjpegDecoder();
        var frame = (YuvPicture) decoder.decodeFrame(jpeg, 0, jpeg.length);
        assertEquals(format, frame.chromaFormat());
        assertArrayEquals(planes(still), planes(frame));
        var padded = new byte[jpeg.length + 9];
        System.arraycopy(jpeg, 0, padded, 5, jpeg.length);
        assertArrayEquals(planes(still), planes((YuvPicture) decoder.decodeFrame(padded, 5, jpeg.length)));
    }

    @Test
    @DisplayName("turns every packet into one key frame with the packet's timestamps")
    void packets() throws Exception {
        var jpeg = jpeg(ChromaFormat.YUV422);
        var frames = new ArrayList<VideoFrame>();
        try (var decoder = new MjpegDecoder(track(Codec.MJPEG))) {
            Codecs.decode(decoder, new Packet(1, jpeg, 40, 40, 20, false), frames::add);
            Codecs.decode(decoder, new Packet(1, jpeg, 60, 60, 20, false), frames::add);
            Codecs.finish(decoder, frames::add);
        }
        assertEquals(2, frames.size());
        assertEquals(40, frames.get(0).pts());
        assertEquals(60, frames.get(1).pts());
        assertEquals(20, frames.get(1).duration());
        assertTrue(frames.get(0).keyframe() && frames.get(1).keyframe());
        assertArrayEquals(planes((YuvPicture) new MjpegDecoder().decodeFrame(jpeg, 0, jpeg.length)),
                planes((YuvPicture) frames.get(0).picture()));
    }

    @Test
    @DisplayName("serves Motion-JPEG tracks through VideoDecoders")
    void registry() throws MediaException, InterruptedException {
        assertTrue(VideoDecoders.isSupported(Codec.MJPEG));
        try (var decoder = VideoDecoders.create(track(Codec.MJPEG))) {
            var typed = assertInstanceOf(MjpegDecoder.class, decoder);
            assertEquals(Codec.MJPEG, typed.track().codec());
        }
        assertNull(new MjpegDecoder().track());
    }

    private static byte[] resource(String name) throws IOException {
        try (var input = MjpegDecoderTest.class.getResourceAsStream(name)) {
            return input.readAllBytes();
        }
    }

    private static int[] planes(Yuv16Picture picture) {
        var out = new ArrayList<Integer>();
        for (var y = 0; y < picture.height(); y++) {
            for (var x = 0; x < picture.width(); x++) {
                out.add((int) picture.y()[y * picture.yStride() + x]);
            }
        }
        if (picture.u() != null) {
            for (var y = 0; y < picture.chromaHeight(); y++) {
                for (var x = 0; x < picture.chromaWidth(); x++) {
                    out.add((int) picture.u()[y * picture.uvStride() + x]);
                    out.add((int) picture.v()[y * picture.uvStride() + x]);
                }
            }
        }
        return out.stream().mapToInt(Integer::intValue).toArray();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"227x149-yuv420-baseline.jpg", "227x149-yuv422-progressive.jpg",
            "227x149-monochrome-arithmetic.jpg", "227x149-yuv440-progressive-arithmetic.jpg", "64x48-yuv444-baseline-q100.jpg"})
    @DisplayName("decodes a 12-bit frame like the still decoder: rounded to 8 bits, or at 12 bits with highBitDepth")
    void twelveBit(String file) throws IOException, MediaException, InterruptedException {
        var jpeg = resource("cjpeg12/" + file);
        var narrow = new MjpegDecoder().decodeFrame(jpeg, 0, jpeg.length);
        assertArrayEquals(planes((YuvPicture) JpegDecoder.decode(MediaSource.of(jpeg)).picture()),
                planes(assertInstanceOf(YuvPicture.class, narrow)));
        var deep = VideoDecoderOptions.builder().highBitDepth(true).build();
        var wide = assertInstanceOf(Yuv16Picture.class, new MjpegDecoder(deep).decodeFrame(jpeg, 0, jpeg.length));
        assertEquals(12, wide.bitDepth());
        assertEquals(ColorInfo.JPEG, wide.color());
        var still = (Yuv16Picture) JpegDecoder.decode(MediaSource.of(jpeg),
                ImageDecoderOptions.builder().highBitDepth(true).build()).picture();
        assertEquals(still.chromaFormat(), wide.chromaFormat());
        assertArrayEquals(planes(still), planes(wide));
    }

    /**
     * Motion-JPEG written by other encoders (ffmpeg's FATE and samples archive): camera streams (Canon, Fuji without
     * Huffman tables), Avid AVRn, QuickTime formats A and B and a stream of two fields per frame.
     * The streams that come in AVI files, a container Smalt does not read, are copied packet for packet into
     * Matroska by ffmpeg first. The first frames are held to ffmpeg's decode of the original file in the stream's own
     * sampling, within ffmpeg's IDCT tolerance (its 8-bit IDCT is not libjpeg's: at most 3 apart, under 0.6 on
     * average).
     */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mjpeg-samples-AVID_CODEC_encoded.06.AVI", "mjpeg-samples-Minolta-MJPEG.mov",
            "mjpeg-samples-canon-ixus-MVI_0005.AVI", "mjpeg-samples-fuji-s602-mjpeg.avi", "mjpeg-samples-mjpa.mov",
            "mjpeg-fate-mjpeg_field_order.avi", "mjpeg-fate-mjpegb_part.mov"})
    @DisplayName("decodes third-party Motion-JPEG as ffmpeg does")
    void thirdParty(String name, @TempDir Path directory) throws Exception {
        Oracle.assume(Oracle.Tool.FFMPEG);
        var path = com.github.auties00.smalt.testkit.Conformance.vector(name);
        var demuxed = path;
        if (name.toLowerCase(Locale.ROOT).endsWith(".avi")) {
            demuxed = directory.resolve("copy.mkv");
            Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(5), List.of("-v", "error", "-i", path.toString(),
                    "-map", "0:v:0", "-c", "copy", demuxed.toString()));
        }
        var limit = 6;
        var decoded = new ArrayList<YuvPicture>();
        try (var demuxer = com.github.auties00.smalt.container.Containers.openDemuxer(MediaSource.of(
                Files.readAllBytes(demuxed)))) {
            var track = (VideoTrack) demuxer.tracks().stream().filter(VideoTrack.class::isInstance).findFirst()
                    .orElseThrow();
            try (var decoder = VideoDecoders.create(track, VideoDecoderOptions.defaults())) {
                for (var packet = demuxer.read(); packet != null && decoded.size() < limit; packet = demuxer.read()) {
                    if (packet.trackId() == track.id()) {
                        Codecs.decode(decoder, packet, frame -> decoded.add((YuvPicture) frame.picture()));
                    }
                }
            }
        }
        assertTrue(!decoded.isEmpty(), "frames decoded");
        var first = decoded.getFirst();
        var format = switch (first.chromaFormat()) {
            case YUV420 -> "yuvj420p";
            case YUV422 -> "yuvj422p";
            case YUV444 -> "yuvj444p";
            case MONOCHROME -> "gray";
            default -> throw new AssertionError(first.chromaFormat());
        };
        // every decoded frame once: mjpeg_field_order.avi skips frame numbers (pts 0, 6, 8), which ffmpeg's default
        // constant-rate output for rawvideo would fill with copies of the earlier frame
        var raw = Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(5), List.of("-v", "error", "-i",
                path.toString(), "-map", "0:v:0", "-frames:v", Integer.toString(decoded.size()), "-f", "rawvideo",
                "-pix_fmt", format, "-fps_mode", "passthrough", "-"));
        var width = first.width();
        var height = first.height();
        var chromaWidth = first.chromaFormat() == ChromaFormat.YUV444 ? width : (width + 1) / 2;
        var chromaHeight = first.chromaFormat() == ChromaFormat.YUV420 ? (height + 1) / 2 : height;
        var planes = first.chromaFormat() == ChromaFormat.MONOCHROME ? 0 : 2;
        var frameSamples = width * height + planes * chromaWidth * chromaHeight;
        assertEquals(decoded.size() * frameSamples, raw.length, "ffmpeg's frames have the same size");
        for (var f = 0; f < decoded.size(); f++) {
            var picture = decoded.get(f);
            var base = f * frameSamples;
            var largest = 0;
            var total = 0L;
            for (var y = 0; y < height; y++) {
                for (var x = 0; x < width; x++) {
                    var difference = Math.abs((raw[base + y * width + x] & 0xFF)
                            - (picture.y()[y * picture.yStride() + x] & 0xFF));
                    largest = Math.max(largest, difference);
                    total += difference;
                }
            }
            for (var plane = 0; plane < planes; plane++) {
                var samples = plane == 0 ? picture.u() : picture.v();
                var at = base + width * height + plane * chromaWidth * chromaHeight;
                for (var y = 0; y < chromaHeight; y++) {
                    for (var x = 0; x < chromaWidth; x++) {
                        var difference = Math.abs((raw[at + y * chromaWidth + x] & 0xFF)
                                - (samples[y * picture.uvStride() + x] & 0xFF));
                        largest = Math.max(largest, difference);
                        total += difference;
                    }
                }
            }
            assertTrue(largest <= 3, name + " frame " + f + " differs from ffmpeg by " + largest);
            assertTrue(total < 0.6 * frameSamples, name + " frame " + f + " differs from ffmpeg by " + total
                    + " in all");
        }
    }

    /** {@return a frame coded in a color space by Smalt's encoder} */
    private static byte[] coded(JpegEncoderOptions.ColorSpace colorSpace, long seed) throws MediaException.Unsupported,
            MediaException.CapacityExceeded, InterruptedException {
        var picture = RgbaPicture.allocate(48, 32, false);
        var random = new java.util.Random(seed);
        var pixels = picture.pixels();
        for (var i = 0; i < pixels.length; i += 4) {
            var x = i / 4 % 48;
            var y = i / 4 / 48;
            pixels[i] = (byte) (x * 5 + random.nextInt(8));
            pixels[i + 1] = (byte) (y * 7);
            pixels[i + 2] = (byte) ((x ^ y) * 9);
            pixels[i + 3] = (byte) 255;
        }
        return JpegEncoder.encode(picture, JpegEncoderOptions.ofQuality(90).toBuilder().colorSpace(colorSpace)
                .build());
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = JpegEncoderOptions.ColorSpace.class, names = {"RGB", "CMYK", "YCCK"})
    @DisplayName("decodes RGB, CMYK and YCCK frames to the RGBA the still decoder gives")
    void colorSpaces(JpegEncoderOptions.ColorSpace colorSpace) throws IOException, MediaException,
            InterruptedException {
        var jpeg = coded(colorSpace, colorSpace.ordinal());
        var still = assertInstanceOf(RgbaPicture.class, JpegDecoder.decode(MediaSource.of(jpeg)).picture());
        var frame = assertInstanceOf(RgbaPicture.class, new MjpegDecoder().decodeFrame(jpeg, 0, jpeg.length));
        assertArrayEquals(com.github.auties00.smalt.testkit.image.RasterTesting.tight(still),
                com.github.auties00.smalt.testkit.image.RasterTesting.tight(frame));
        assertTrue(!frame.hasAlpha());
        var lossless = JpegEncoder.encode(still, JpegEncoderOptions.ofLossless());
        var exact = assertInstanceOf(RgbaPicture.class, new MjpegDecoder().decodeFrame(lossless, 0,
                lossless.length));
        assertArrayEquals(com.github.auties00.smalt.testkit.image.RasterTesting.tight(still),
                com.github.auties00.smalt.testkit.image.RasterTesting.tight(exact));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = JpegEncoderOptions.ColorSpace.class, names = {"RGB", "CMYK", "YCCK"})
    @DisplayName("decodes RGB, CMYK and YCCK Motion-JPEG in Matroska as ImageMagick and ffmpeg do")
    void colorSpacesFfmpeg(JpegEncoderOptions.ColorSpace colorSpace) throws Exception {
        Oracle.assume(Oracle.Tool.FFMPEG);
        var frames = List.of(coded(colorSpace, 1), coded(colorSpace, 2), coded(colorSpace, 3));
        var track = VideoTrack.builder().id(1).codec(Codec.MJPEG).timeBase(new Rational(1, 1000)).width(48)
                .height(32).frameRate(new Rational(25, 1)).build();
        var sink = com.github.auties00.smalt.io.MediaSink.memory();
        var muxer = new com.github.auties00.smalt.container.matroska.MatroskaMuxer(sink);
        muxer.addTrack(track);
        for (var i = 0; i < frames.size(); i++) {
            muxer.writePacket(new Packet(1, frames.get(i), i * 40L, i * 40L, 40, true));
        }
        muxer.finish();
        var file = com.github.auties00.smalt.testkit.Scratch.directory("mjpeg").resolve("mjpeg-"
                + colorSpace.name().toLowerCase() + ".mkv");
        Files.write(file, sink.toByteArray());
        var theirs = Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), List.of("-v", "error", "-i",
                file.toString(), "-f", "rawvideo", "-pix_fmt", "rgba", "-fps_mode", "passthrough", "-"));
        var decoder = VideoDecoders.create(track, VideoDecoderOptions.defaults());
        var frameSamples = 48 * 32 * 4;
        assertEquals(frames.size() * frameSamples, theirs.length);
        for (var f = 0; f < frames.size(); f++) {
            var picture = new RgbaPicture[1];
            Codecs.decode(decoder, new Packet(1, frames.get(f), f * 40L, f * 40L, 40, true),
                    frame -> picture[0] = (RgbaPicture) frame.picture());
            var ours = com.github.auties00.smalt.testkit.image.RasterTesting.tight(picture[0]);
            // ImageMagick decodes each frame with libjpeg-turbo's accurate IDCT and converts CMYK to RGB without color
            // management, as Smalt does
            var jpeg = ImageMagick.write("jpg", frames.get(f));
            assertArrayEquals(ImageMagick.run(jpeg.toString(), "-depth", "8", "rgba:-"), ours, colorSpace + " frame " + f + " against ImageMagick");
            if (colorSpace == JpegEncoderOptions.ColorSpace.YCCK) {
                // ffmpeg 8 converts YCCK frames to other colors than libjpeg-turbo (through ImageMagick, above) and
                // Smalt, two independent decoders that agree exactly: measured on these frames, its samples differ
                // from both by up to 84, so it is no reference for YCCK
                continue;
            }
            // ffmpeg's 8-bit IDCT is not libjpeg's accurate one, so samples differ by a little after the color
            // conversion, as for the third-party frames below
            var largest = 0;
            var total = 0L;
            for (var i = 0; i < frameSamples; i++) {
                var difference = Math.abs((ours[i] & 0xFF) - (theirs[f * frameSamples + i] & 0xFF));
                largest = Math.max(largest, difference);
                total += difference;
            }
            assertTrue(largest <= 3, colorSpace + " frame " + f + " differs from ffmpeg by " + largest);
            assertTrue(total < 0.6 * frameSamples, colorSpace + " frame " + f + " differs from ffmpeg by " + total
                    + " in all");
        }
    }

    @Test
    @DisplayName("rejects other codecs, corrupt frames and frames over the limits")
    void rejects() throws MediaException, InterruptedException {
        assertThrows(IllegalArgumentException.class, () -> new MjpegDecoder(track(Codec.VP8)));
        var jpeg = jpeg(ChromaFormat.YUV420);
        var decoder = new MjpegDecoder();
        assertThrows(MediaException.Malformed.class, () -> decoder.decodeFrame(Arrays.copyOf(jpeg, 20), 0, 20));
        assertThrows(IndexOutOfBoundsException.class, () -> decoder.decodeFrame(jpeg, 1, jpeg.length));
        var small = new MjpegDecoder(VideoDecoderOptions.builder().limits(MediaLimits.builder().maxDimension(16)
                .build()).build());
        assertThrows(MediaException.LimitExceeded.class, () -> small.decodeFrame(jpeg, 0, jpeg.length));
        assertEquals(48, decoder.decodeFrame(jpeg, 0, jpeg.length).width());
    }
}

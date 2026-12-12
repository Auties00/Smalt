package com.github.auties00.smalt.mpeg;

import com.github.auties00.smalt.container.matroska.MatroskaMuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.Tolerance;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.VideoEncoderOptions;
import com.github.auties00.smalt.video.VideoEncoders;
import com.github.auties00.smalt.video.VideoFrame;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks the codec-independent capability options of {@link VideoEncoderOptions} for the H.264 and HEVC encoders
 * through {@link VideoEncoders}, against ffmpeg and ffprobe: the chroma format a stream codes (ffprobe's pixel format
 * and profile, ffmpeg decoding it close to the source), the constant quality (finer and larger at a higher quality,
 * independent of the bitrate), the profiles by libx264's and libx265's names, and the rejection of a profile that
 * cannot code the requested chroma format.
 */
@DisplayName("codec-independent encoder options of H.264 and HEVC")
class GenericEncoderOptionsTest {
    private static final int WIDTH = 128;

    private static final int HEIGHT = 96;

    private static final int FRAMES = 6;

    private static final Rational RATE = new Rational(25, 1);

    /** The lossy streams at a high quality, against the source: at least 30 dB. */
    private static final Tolerance LOSSY = Tolerance.psnr(30);

    private static VideoEncoderOptions.Builder options() {
        return VideoEncoderOptions.builder().size(WIDTH, HEIGHT).frameRate(RATE).bitrate(20_000_000);
    }

    /** {@return the planar 8-bit ffmpeg pixel format of a chroma format} */
    private static String pixelFormat(ChromaFormat chroma) {
        return switch (chroma) {
            case MONOCHROME -> "gray";
            case YUV420 -> "yuv420p";
            case YUV422 -> "yuv422p";
            case YUV440 -> "yuv440p";
            default -> "yuv444p";
        };
    }

    /** {@return frames of ffmpeg's testsrc2 pattern as raw video of a planar 8-bit pixel format} */
    private static byte[] sourceRaw(String pixelFormat) throws IOException {
        return Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(2), List.of("-v", "error", "-f", "lavfi", "-i",
                "testsrc2=size=" + WIDTH + "x" + HEIGHT + ":rate=25", "-frames:v", Integer.toString(FRAMES),
                "-f", "rawvideo", "-pix_fmt", pixelFormat, "-"));
    }

    /** {@return the pictures of raw planar 8-bit Y'CbCr video of a chroma format other than monochrome} */
    private static List<Picture> pictures(byte[] raw, ChromaFormat chroma) {
        var chromaWidth = WIDTH >> chroma.shiftX();
        var chromaHeight = HEIGHT >> chroma.shiftY();
        var frameSize = WIDTH * HEIGHT + 2 * chromaWidth * chromaHeight;
        var pictures = new ArrayList<Picture>();
        for (var frame = 0; frame < raw.length / frameSize; frame++) {
            var at = frame * frameSize;
            var y = Arrays.copyOfRange(raw, at, at + WIDTH * HEIGHT);
            at += WIDTH * HEIGHT;
            var u = Arrays.copyOfRange(raw, at, at + chromaWidth * chromaHeight);
            at += chromaWidth * chromaHeight;
            var v = Arrays.copyOfRange(raw, at, at + chromaWidth * chromaHeight);
            pictures.add(YuvPicture.builder().size(WIDTH, HEIGHT).chromaFormat(chroma).color(ColorInfo.BT601_LIMITED)
                    .luma(y, WIDTH).chroma(u, v, chromaWidth).build());
        }
        return pictures;
    }

    /** {@return the luma planes of raw planar 8-bit Y'CbCr video of a chroma format, one after the other} */
    private static byte[] luma(byte[] raw, ChromaFormat chroma) {
        var frameSize = WIDTH * HEIGHT + 2 * (WIDTH >> chroma.shiftX()) * (HEIGHT >> chroma.shiftY());
        var out = new ByteArrayOutputStream();
        for (var at = 0; at < raw.length; at += frameSize) {
            out.write(raw, at, WIDTH * HEIGHT);
        }
        return out.toByteArray();
    }

    /** An encoded stream: its track and its packets. */
    private record Encoded(VideoTrack track, List<Packet> packets) {
        int bytes() {
            return packets.stream().mapToInt(packet -> packet.data().length).sum();
        }
    }

    private static Encoded encode(Codec codec, VideoEncoderOptions options, List<? extends Picture> pictures)
            throws Exception {
        var packets = new ArrayList<Packet>();
        try (var encoder = VideoEncoders.create(codec, options)) {
            // one frame period in the encoder's time base
            var period = Math.round(1 / (RATE.toDouble() * encoder.timeBase().toDouble()));
            for (var index = 0; index < pictures.size(); index++) {
                Codecs.encode(encoder, new VideoFrame(pictures.get(index), index * period, period, index == 0),
                        packet -> packets.add(packet.withTrackId(1)));
            }
            Codecs.finish(encoder, packet -> packets.add(packet.withTrackId(1)));
            var track = VideoTrack.builder().id(1).codec(codec).timeBase(encoder.timeBase()).width(WIDTH)
                    .height(HEIGHT).frameRate(RATE).codecConfig(encoder.codecConfig().orElse(null)).build();
            return new Encoded(track, packets);
        }
    }

    /** Writes a stream to a Matroska file. */
    private static Path write(String name, Encoded stream) throws IOException, MediaException.Malformed,
            MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
            InterruptedException {
        var sink = MediaSink.memory();
        try (var muxer = new MatroskaMuxer(sink)) {
            muxer.addTrack(stream.track());
            for (var element : stream.packets()) {
                muxer.writePacket(element);
            }
            muxer.finish();
        }
        var file = Scratch.directory("mpeg-generic-options").resolve(name + ".mkv");
        Files.write(file, sink.toByteArray());
        return file;
    }

    /** {@return ffprobe's value of one entry of the first video stream} */
    private static String probe(Path file, String entry) throws IOException {
        return new String(Oracle.run(Oracle.Tool.FFPROBE, Duration.ofMinutes(1), List.of("-v", "error",
                "-select_streams", "v:0", "-show_entries", "stream=" + entry, "-of", "csv=p=0", file.toString())),
                StandardCharsets.US_ASCII).strip();
    }

    /**
     * {@return the {@code chroma_format_idc} of the first sequence parameter set, as ffmpeg's trace_headers reads it;
     * an H.264 SPS below the High profiles does not code it, which infers 4:2:0 (ITU-T H.264 7.4.2.1.1)}
     */
    private static int chromaFormatIdc(Path file) throws IOException {
        var trace = Oracle.runMerged(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), List.of("-hide_banner", "-i",
                file.toString(), "-c", "copy", "-bsf:v", "trace_headers", "-f", "null", "-"));
        var matcher = java.util.regex.Pattern.compile("chroma_format_idc\\s+[01]+ = (\\d+)").matcher(trace);
        if (!matcher.find()) {
            assertTrue(trace.contains("profile_idc"), "no sequence parameter set in the trace of " + file);
            return 1;
        }
        return Integer.parseInt(matcher.group(1));
    }

    @Test
    @DisplayName("the registry lists the chroma formats, the constant quality and the profiles")
    void capabilities() {
        var formats = Set.of(ChromaFormat.MONOCHROME, ChromaFormat.YUV420, ChromaFormat.YUV422, ChromaFormat.YUV444);
        for (var codec : List.of(Codec.H264, Codec.HEVC)) {
            assertEquals(formats, VideoEncoders.chromaFormats(codec), codec.toString());
            assertTrue(VideoEncoders.encodesQuality(codec), codec.toString());
        }
        assertEquals(Set.of("baseline", "main", "high", "high10", "high422", "high444"),
                VideoEncoders.profiles(Codec.H264));
        assertEquals(Set.of("main", "main10", "main12", "main422-10", "main422-12", "main444-8", "main444-10",
                "main444-12", "monochrome", "monochrome10", "monochrome12"), VideoEncoders.profiles(Codec.HEVC));
    }

    static Stream<Arguments> chromaCases() {
        return Stream.of(
                Arguments.of(Codec.H264, ChromaFormat.MONOCHROME, "High"),
                Arguments.of(Codec.H264, ChromaFormat.YUV420, "Main"),
                Arguments.of(Codec.H264, ChromaFormat.YUV422, "High 4:2:2"),
                Arguments.of(Codec.H264, ChromaFormat.YUV444, "High 4:4:4 Predictive"),
                Arguments.of(Codec.HEVC, ChromaFormat.MONOCHROME, "Rext"),
                Arguments.of(Codec.HEVC, ChromaFormat.YUV420, "Main"),
                Arguments.of(Codec.HEVC, ChromaFormat.YUV422, "Rext"),
                Arguments.of(Codec.HEVC, ChromaFormat.YUV444, "Rext"));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("chromaCases")
    @DisplayName("a stream codes the requested chroma format in the least capable profile, close to the source")
    void chromaFormat(Codec codec, ChromaFormat chroma, String profile) throws Exception {
        // monochrome is coded from 4:2:0 pictures, whose chroma the encoder drops
        var input = chroma == ChromaFormat.MONOCHROME ? ChromaFormat.YUV420 : chroma;
        var raw = sourceRaw(pixelFormat(input));
        var label = codec + " " + chroma;
        var file = write(codec.name().toLowerCase() + "-chroma-" + chroma.name().toLowerCase(),
                encode(codec, options().chromaFormat(chroma).quality(95).build(), pictures(raw, input)));
        Oracle.assertFfmpegDecodes(file);
        var format = pixelFormat(chroma);
        assertEquals(switch (chroma) {
            case MONOCHROME -> 0;
            case YUV420 -> 1;
            case YUV422 -> 2;
            default -> 3;
        }, chromaFormatIdc(file), label);
        // ffmpeg's H.264 decoder outputs 8-bit 4:0:0 as yuv420p with neutral chroma, whose luma is the picture
        var grayAs420 = codec == Codec.H264 && chroma == ChromaFormat.MONOCHROME;
        var decodedFormat = grayAs420 ? "yuv420p" : format;
        assertEquals(decodedFormat, probe(file, "pix_fmt"), label);
        assertEquals(profile, probe(file, "profile"), label);
        var expected = chroma == ChromaFormat.MONOCHROME ? luma(raw, input) : raw;
        var decoded = Oracle.decodeVideo(file, decodedFormat, 0);
        LOSSY.check(label, Tolerance.Difference.of(expected, grayAs420 ? luma(decoded, ChromaFormat.YUV420) : decoded));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({"H264", "HEVC"})
    @DisplayName("a higher quality codes finer and larger, whatever the bitrate")
    void quality(Codec codec) throws Exception {
        var format = pixelFormat(ChromaFormat.YUV420);
        var expected = sourceRaw(format);
        var pictures = pictures(expected, ChromaFormat.YUV420);
        var low = encode(codec, options().quality(20).build(), pictures);
        var high = encode(codec, options().quality(90).build(), pictures);
        var otherRate = encode(codec, options().quality(90).bitrate(50_000).build(), pictures);
        assertEquals(high.packets().size(), otherRate.packets().size(), codec + " packets");
        for (var index = 0; index < high.packets().size(); index++) {
            assertArrayEquals(high.packets().get(index).data(), otherRate.packets().get(index).data(),
                    codec + " packet " + index + " depends on the bitrate");
        }
        assertTrue(high.bytes() > low.bytes(), codec + ": " + high.bytes() + " bytes at 90, " + low.bytes()
                + " at 20");
        var name = codec.name().toLowerCase() + "-quality-";
        var lowPsnr = Tolerance.Difference.of(expected,
                Oracle.decodeVideo(write(name + 20, low), format, 0)).psnr();
        var highPsnr = Tolerance.Difference.of(expected,
                Oracle.decodeVideo(write(name + 90, high), format, 0)).psnr();
        assertTrue(highPsnr > lowPsnr, codec + ": " + highPsnr + " dB at 90, " + lowPsnr + " dB at 20");
        assertTrue(highPsnr >= 30, codec + ": " + highPsnr + " dB at 90");
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
            "H264, baseline, yuv420p, Constrained Baseline",
            "H264, main, yuv420p, Main",
            "H264, high, yuv420p, High",
            "H264, high10, yuv420p, High 10",
            "H264, high422, yuv420p, High 4:2:2",
            "H264, high444, yuv420p, High 4:4:4 Predictive",
            "HEVC, main, yuv420p, Main",
            "HEVC, main10, yuv420p, Main 10",
            "HEVC, main12, yuv420p, Rext",
            "HEVC, main422-10, yuv420p, Rext",
            "HEVC, main422-12, yuv420p, Rext",
            "HEVC, main444-8, yuv420p, Rext",
            "HEVC, main444-10, yuv420p, Rext",
            "HEVC, main444-12, yuv420p, Rext",
            "HEVC, monochrome, gray, Rext",
            "HEVC, monochrome10, gray, Rext",
            "HEVC, monochrome12, gray, Rext"
    })
    @DisplayName("a profile name codes that profile, which ffmpeg decodes")
    void profile(Codec codec, String name, String pixelFormat, String ffprobeName) throws Exception {
        var raw = sourceRaw(pixelFormat(ChromaFormat.YUV420));
        var options = options().profile(name);
        if (pixelFormat.equals("gray")) {
            options.chromaFormat(ChromaFormat.MONOCHROME);
        }
        var file = write(codec.name().toLowerCase() + "-profile-" + name, encode(codec, options.build(),
                pictures(raw, ChromaFormat.YUV420)));
        Oracle.assertFfmpegDecodes(file);
        var label = codec + " " + name;
        assertEquals(ffprobeName, probe(file, "profile"), label);
        assertEquals(pixelFormat.equals("gray") ? 0 : 1, chromaFormatIdc(file), label);
    }

    @Test
    @DisplayName("a profile that cannot code the chroma format is rejected, an unknown profile is unsupported")
    void rejections() {
        assertThrows(IllegalArgumentException.class, () -> VideoEncoders.create(Codec.H264,
                options().profile("high").chromaFormat(ChromaFormat.YUV444).build()));
        assertThrows(IllegalArgumentException.class, () -> VideoEncoders.create(Codec.H264,
                options().profile("baseline").chromaFormat(ChromaFormat.MONOCHROME).build()));
        assertThrows(IllegalArgumentException.class, () -> VideoEncoders.create(Codec.HEVC,
                options().profile("main10").chromaFormat(ChromaFormat.YUV422).build()));
        assertThrows(IllegalArgumentException.class, () -> VideoEncoders.create(Codec.HEVC,
                options().profile("monochrome").chromaFormat(ChromaFormat.YUV420).build()));
        for (var codec : List.of(Codec.H264, Codec.HEVC)) {
            assertThrows(MediaException.Unsupported.class, () -> VideoEncoders.create(codec,
                    options().profile("extended").build()), codec.toString());
            assertThrows(MediaException.Unsupported.class, () -> VideoEncoders.create(codec,
                    options().chromaFormat(ChromaFormat.YUV440).build()), codec.toString());
        }
    }
}

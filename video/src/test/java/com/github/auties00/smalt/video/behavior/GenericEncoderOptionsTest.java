package com.github.auties00.smalt.video.behavior;

import com.github.auties00.smalt.container.matroska.MatroskaMuxer;
import com.github.auties00.smalt.container.mp4.Mp4Muxer;
import com.github.auties00.smalt.container.mp4.Mp4MuxerOptions;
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
import com.github.auties00.smalt.testkit.image.AlphaClips;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.transcode.TranscodeOptions;
import com.github.auties00.smalt.transcode.Transcoder;
import com.github.auties00.smalt.transcode.VideoTranscodeOptions;
import com.github.auties00.smalt.video.VideoEncoderOptions;
import com.github.auties00.smalt.video.VideoEncoders;
import com.github.auties00.smalt.video.VideoFrame;
import com.github.auties00.smalt.video.VideoWriter;
import com.github.auties00.smalt.video.VideoWriterOptions;
import com.github.auties00.smalt.video.support.RawVideo;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks the codec-independent capability options of {@link VideoEncoderOptions} through {@link VideoEncoders} with
 * the encoders of this artifact, against ffmpeg and ffprobe: the chroma format a stream codes (ffprobe's pixel format,
 * ffmpeg decoding it close to the source), the constant quality (finer and larger at a higher quality, independent of
 * the bitrate), and the rejection of the profiles and alpha the codecs do not take.
 */
@DisplayName("codec-independent encoder options")
class GenericEncoderOptionsTest {
    private static final int WIDTH = 128;

    private static final int HEIGHT = 96;

    private static final int FRAMES = 6;

    private static final Rational RATE = new Rational(25, 1);

    /** The lossy streams at their highest quality or a generous fixed rate, against the source: at least 30 dB. */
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
            for (var index = 0; index < pictures.size(); index++) {
                Codecs.encode(encoder, new VideoFrame(pictures.get(index), index * 3600L, 3600, index == 0),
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
        var file = Scratch.directory("video-generic-options").resolve(name + ".mkv");
        Files.write(file, sink.toByteArray());
        return file;
    }

    /** {@return ffprobe's value of one entry of the first video stream} */
    private static String probe(Path file, String entry) throws IOException {
        return new String(Oracle.run(Oracle.Tool.FFPROBE, Duration.ofMinutes(1), List.of("-v", "error",
                "-select_streams", "v:0", "-show_entries", "stream=" + entry, "-of", "csv=p=0", file.toString())),
                StandardCharsets.US_ASCII).strip();
    }

    @Test
    @DisplayName("the registry lists what each encoder of this artifact codes")
    void capabilities() {
        assertEquals(Set.of(ChromaFormat.YUV420, ChromaFormat.YUV422, ChromaFormat.YUV440, ChromaFormat.YUV444),
                VideoEncoders.chromaFormats(Codec.VP9));
        assertEquals(Set.of(ChromaFormat.MONOCHROME, ChromaFormat.YUV420, ChromaFormat.YUV422, ChromaFormat.YUV444),
                VideoEncoders.chromaFormats(Codec.AV1));
        for (var codec : List.of(Codec.VP9, Codec.AV1)) {
            assertTrue(VideoEncoders.encodesQuality(codec), codec.toString());
            assertEquals(Set.of(), VideoEncoders.profiles(codec), codec.toString());
        }
        assertTrue(VideoEncoders.encodesAlpha(Codec.VP9));
        assertFalse(VideoEncoders.encodesAlphaInBand(Codec.VP9));
        assertFalse(VideoEncoders.encodesAlpha(Codec.AV1));
    }

    static Stream<Arguments> chromaCases() {
        var cases = new ArrayList<Arguments>();
        for (var codec : List.of(Codec.VP9, Codec.AV1)) {
            for (var chroma : ChromaFormat.values()) {
                if (VideoEncoders.chromaFormats(codec).contains(chroma)) {
                    cases.add(Arguments.of(codec, chroma));
                }
            }
        }
        return cases.stream();
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("chromaCases")
    @DisplayName("a stream codes the requested chroma format, which ffmpeg decodes close to the source")
    void chromaFormat(Codec codec, ChromaFormat chroma) throws Exception {
        // monochrome is coded from 4:2:0 pictures, whose chroma the encoder drops
        var input = chroma == ChromaFormat.MONOCHROME ? ChromaFormat.YUV420 : chroma;
        var raw = sourceRaw(pixelFormat(input));
        var options = options().chromaFormat(chroma);
        if (VideoEncoders.encodesQuality(codec)) {
            options.quality(95);
        }
        var label = codec + " " + chroma;
        var file = write(codec.name().toLowerCase() + "-" + chroma.name().toLowerCase(),
                encode(codec, options.build(), pictures(raw, input)));
        Oracle.assertFfmpegDecodes(file);
        var format = pixelFormat(chroma);
        var coded = probe(file, "pix_fmt");
        assertTrue(coded.equals(format) || coded.startsWith(format.replace("p", "p1")), label + ": " + coded);
        var expected = chroma == ChromaFormat.MONOCHROME ? luma(raw, input) : raw;
        var decoded = RawVideo.ffmpegDecode(file, format, 0);
        var difference = RawVideo.difference(expected, decoded, false, 255);
        LOSSY.check(label, difference);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({"VP9", "AV1"})
    @DisplayName("a higher quality codes finer and larger, whatever the bitrate")
    void quality(Codec codec) throws Exception {
        var input = ChromaFormat.YUV420;
        var format = pixelFormat(input);
        var expected = sourceRaw(format);
        var pictures = pictures(expected, input);
        var low = encode(codec, options().quality(20).build(), pictures);
        var high = encode(codec, options().quality(90).build(), pictures);
        var otherRate = encode(codec, options().quality(90).bitrate(50_000).build(), pictures);
        assertEquals(high.packets().size(), otherRate.packets().size(), codec + " packets");
        for (var index = 0; index < high.packets().size(); index++) {
            assertArrayEquals(high.packets().get(index).data(), otherRate.packets().get(index).data(),
                    codec + " packet " + index + " depends on the bitrate");
        }
        assertTrue(high.bytes() > low.bytes(), codec + ": " + high.bytes() + " bytes at 90, " + low.bytes() + " at 20");
        var name = codec.name().toLowerCase() + "-quality-";
        var lowPsnr = RawVideo.psnr(expected, RawVideo.ffmpegDecode(write(name + 20, low), format, 0),
                false, 255);
        var highPsnr = RawVideo.psnr(expected, RawVideo.ffmpegDecode(write(name + 90, high), format, 0),
                false, 255);
        assertTrue(highPsnr > lowPsnr, codec + ": " + highPsnr + " dB at 90, " + lowPsnr + " dB at 20");
        assertTrue(highPsnr >= 30, codec + ": " + highPsnr + " dB at 90");
    }

    @Nested
    @DisplayName("rejections")
    class Rejections {
        @Test
        @DisplayName("a profile or alpha the codec lacks is unsupported")
        void unsupported() {
            assertThrows(MediaException.Unsupported.class, () -> VideoEncoders.create(Codec.VP9,
                    options().profile("0").build()));
            assertThrows(MediaException.Unsupported.class, () -> VideoEncoders.create(Codec.AV1,
                    options().alpha(true).build()));
        }
    }

    /** Writes the transparent synthetic clip with {@link VideoWriter}, alpha coded by the codec. */
    private static Path writeAlpha(String name, Codec codec, OutputContainer container, boolean alpha)
            throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
                   MediaException.CapacityExceeded, InterruptedException {
        var file = Scratch.directory("video-generic-options").resolve(name + "." + container.extension());
        try (var sink = MediaSink.of(file);
             var writer = VideoWriter.open(sink, container, VideoWriterOptions.builder().codec(codec).alpha(alpha)
                     .frameRate(RATE).build())) {
            for (var index = 0; index < FRAMES; index++) {
                writer.write(AlphaClips.frame(index, WIDTH, HEIGHT));
            }
            writer.finish();
        }
        return file;
    }

    @Test
    @DisplayName("a file without an alpha stream takes alpha only from a codec that codes it in band")
    void writerRejections() throws IOException {
        var options = VideoWriterOptions.builder().alpha(true).frameRate(RATE);
        assertThrows(IllegalArgumentException.class, () -> VideoWriter.open(MediaSink.memory(), OutputContainer.MOV,
                options.build()));
        assertThrows(IllegalArgumentException.class, () -> VideoWriter.open(MediaSink.memory(), OutputContainer.MP4,
                options.codec(Codec.VP9).build()));
        try (var muxer = new Mp4Muxer(MediaSink.memory(), Mp4MuxerOptions.quickTime())) {
            assertThrows(IllegalArgumentException.class, () -> VideoWriter.open(muxer, options.codec(Codec.VP9)
                    .build()));
        }
    }

    @Test
    @DisplayName("a transcode to a chroma format codes that format when the codec codes it")
    void transcodeChromaFormat() throws Exception {
        var input = writeAlpha("vp9-alpha-source-flatten", Codec.VP9, OutputContainer.WEBM, true);
        var output = Scratch.directory("video-generic-options").resolve("vp9-to-vp9-444.webm");
        Transcoder.transcode(input, output, TranscodeOptions.builder().container(OutputContainer.WEBM)
                .video(VideoTranscodeOptions.builder().codec(Codec.VP9).flatten(true)
                        .chromaFormat(ChromaFormat.YUV444).build()).build());
        Oracle.assertDecodesCleanly(output);
        assertEquals("yuv444p", probe(output, "pix_fmt"));
    }
}

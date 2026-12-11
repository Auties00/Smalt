package com.github.auties00.smalt.mpeg;

import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.transcode.SampleAspectMode;
import com.github.auties00.smalt.transcode.TranscodeOptions;
import com.github.auties00.smalt.transcode.Transcoder;
import com.github.auties00.smalt.transcode.VideoTranscodeOptions;
import com.github.auties00.smalt.video.VideoDecoders;
import com.github.auties00.smalt.video.VideoEncoder;
import com.github.auties00.smalt.video.VideoEncoderOptions;
import com.github.auties00.smalt.video.VideoEncoders;
import com.github.auties00.smalt.video.VideoFrame;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the sample aspect ratio the H.264 and HEVC encoders signal in band from
 * {@link VideoEncoderOptions#sampleAspectRatio()}: each stream is written to an MPEG transport stream, which
 * records no ratio, and read back by Smalt's demuxer and by ffprobe, which must both find the requested ratio.
 */
@DisplayName("Sample aspect ratio signaled in band by the MPEG encoders")
class SampleAspectSignalingTest {
    /**
     * An encoder under test.
     */
    enum Target {
        H264(Codec.H264),
        HEVC(Codec.HEVC);

        final Codec codec;

        Target(Codec codec) {
            this.codec = codec;
        }
    }

    /**
     * The ffmpeg name of the transport stream format the streams are written to.
     */
    static final String FFMPEG_FORMAT = "mpegts";

    static final int WIDTH = 176;
    static final int HEIGHT = 144;
    static final int FRAMES = 4;

    /**
     * Encodes a short clip with an optional sample aspect ratio and writes it to a transport stream through a track
     * that declares no ratio.
     */
    static byte[] encode(Target target, Rational aspect) throws Exception {
        var options = VideoEncoderOptions.of(WIDTH, HEIGHT, new Rational(25, 1), 400_000).toBuilder().threads(1);
        if (aspect != null) {
            options.sampleAspectRatio(aspect);
        }
        try (var encoder = VideoEncoders.create(target.codec, options.build())) {
            return mux(target, encoder);
        }
    }

    /**
     * Encodes a short clip with an encoder and writes it to a transport stream through a track
     * that declares no ratio.
     */
    static byte[] mux(Target target, VideoEncoder encoder) throws Exception {
        var packets = new ArrayList<Packet>();
        for (var i = 0; i < FRAMES; i++) {
            Codecs.encode(encoder, new VideoFrame(picture(i), i, 1, false), packets::add);
        }
        Codecs.finish(encoder, packets::add);
        var track = VideoTrack.builder().id(1).codec(target.codec).timeBase(encoder.timeBase())
                .codecConfig(encoder.codecConfig().orElse(null)).width(WIDTH).height(HEIGHT)
                .frameRate(new Rational(25, 1)).build();
        var sink = MediaSink.memory();
        try (var muxer = Containers.openMuxer(ContainerFormat.MPEG_TS, sink)) {
            muxer.addTrack(track);
            for (var packet : packets) {
                muxer.writePacket(new Packet(1, packet.data(), packet.pts(), packet.dts(), packet.duration(),
                        packet.flags(), packet.sideData()));
            }
            muxer.finish();
        }
        return sink.toByteArray();
    }

    /**
     * Returns picture {@code index} of a clip: a diagonal luma ramp that moves two samples per picture over flat
     * chroma.
     */
    static YuvPicture picture(int index) {
        var picture = YuvPicture.allocate(WIDTH, HEIGHT, ChromaFormat.YUV420, false, ColorInfo.BT709_LIMITED);
        var luma = picture.y();
        for (var y = 0; y < HEIGHT; y++) {
            for (var x = 0; x < WIDTH; x++) {
                luma[y * WIDTH + x] = (byte) (16 + (x + y + 2 * index) % 200);
            }
        }
        return picture;
    }

    static Optional<Rational> declared(byte[] stream) throws IOException, InterruptedException {
        try (var source = MediaSource.of(stream); var demuxer = Containers.openDemuxer(source)) {
            return ((VideoTrack) demuxer.tracks().getFirst()).sampleAspectRatio();
        }
    }

    /**
     * Demuxes a stream and decodes it with Smalt's decoder, returning the number of frames.
     */
    static int decodedFrames(byte[] stream) throws Exception {
        try (var source = MediaSource.of(stream); var demuxer = Containers.openDemuxer(source);
             var decoder = VideoDecoders.create((VideoTrack) demuxer.tracks().getFirst())) {
            var frames = new int[1];
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                Codecs.decode(decoder, packet, frame -> frames[0]++);
            }
            Codecs.finish(decoder, frame -> frames[0]++);
            return frames[0];
        }
    }

    static Optional<Rational> declared(Path file) throws IOException, InterruptedException {
        try (var source = MediaSource.of(file); var demuxer = Containers.openDemuxer(source)) {
            return demuxer.tracks().stream().filter(VideoTrack.class::isInstance).map(VideoTrack.class::cast)
                    .findFirst().orElseThrow().sampleAspectRatio();
        }
    }

    static Path write(String name, byte[] data) {
        try {
            var file = Scratch.directory("sample-aspect-signaling").resolve(name);
            Files.write(file, data);
            return file;
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    /**
     * Returns ffprobe's {@code sample_aspect_ratio} of the first video stream, read with an explicit input format
     * where one is given.
     */
    static String probe(Path file, String format) {
        Oracle.assume(Oracle.Tool.FFPROBE);
        var arguments = new ArrayList<String>(List.of("-v", "error"));
        if (format != null) {
            arguments.addAll(List.of("-f", format));
        }
        arguments.addAll(List.of("-select_streams", "v:0", "-show_entries", "stream=sample_aspect_ratio", "-of",
                "default=noprint_wrappers=1:nokey=1", file.toString()));
        // A transport stream lists the stream under its program too, so the first line is the stream's.
        return new String(Oracle.run(Oracle.Tool.FFPROBE, Duration.ofMinutes(1), arguments), StandardCharsets.UTF_8)
                .strip().lines().findFirst().orElse("").strip();
    }

    static String text(Rational ratio) {
        return ratio.numerator() + ":" + ratio.denominator();
    }

    static Stream<Arguments> ratios() {
        var cases = new ArrayList<Arguments>();
        for (var target : Target.values()) {
            cases.add(Arguments.of(target, new Rational(4, 3), new Rational(4, 3)));
            cases.add(Arguments.of(target, new Rational(40, 33), new Rational(40, 33)));
            cases.add(Arguments.of(target, new Rational(64, 45), new Rational(64, 45)));
            cases.add(Arguments.of(target, new Rational(24, 22), new Rational(12, 11)));
        }
        return cases.stream();
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("ratios")
    @DisplayName("signals the requested ratio, in lowest terms, to Smalt's demuxer and to ffprobe")
    void signaled(Target target, Rational requested, Rational expected) throws Exception {
        var stream = encode(target, requested);
        assertEquals(Optional.of(expected), declared(stream));
        assertEquals(FRAMES, decodedFrames(stream));
        if (Oracle.find(Oracle.Tool.FFPROBE).isPresent()) {
            var file = write(target.name() + "-" + expected.numerator() + "x" + expected.denominator() + ".ts",
                    stream);
            assertEquals(text(expected), probe(file, FFMPEG_FORMAT));
            Oracle.assertFfmpegDecodes(file);
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Target.class)
    @DisplayName("signals square samples on request")
    void square(Target target) throws Exception {
        var stream = encode(target, new Rational(1, 1));
        if (target == Target.HEVC) {
            // A square ratio leaves aspect_ratio_info_present_flag clear, which reads as unspecified.
            assertEquals(Optional.empty(), declared(stream));
        } else {
            assertEquals(Optional.of(new Rational(1, 1)), declared(stream));
        }
        if (Oracle.find(Oracle.Tool.FFPROBE).isPresent()) {
            var probed = probe(write(target.name() + "-square.ts", stream), FFMPEG_FORMAT);
            if (target == Target.HEVC) {
                assertTrue(probed.equals("1:1") || probed.equals("N/A") || probed.equals("0:1"), probed);
            } else {
                assertEquals("1:1", probed);
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Target.class)
    @DisplayName("writes the same bytes without a ratio as with the ratio the encoder signals by default")
    void defaultUnchanged(Target target) throws Exception {
        var implied = new Rational(1, 1);
        var plain = encode(target, null);
        assertArrayEquals(plain, encode(target, implied));
        assertArrayEquals(plain, encode(target, new Rational(1, 1)));
        assertFalse(Arrays.equals(plain, encode(target, new Rational(4, 3))));
        var read = declared(plain);
        if (target == Target.HEVC) {
            assertEquals(Optional.empty(), read);
        } else {
            assertEquals(Optional.of(implied), read);
        }
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("oversized")
    @DisplayName("signals the closest ratio whose terms fit the field when the requested terms are too large")
    void oversized(Target target, Rational requested) throws Exception {
        var max = 65535;
        var read = declared(encode(target, requested))
                .orElseThrow(() -> new AssertionError(target + " " + requested + " declares no ratio"));
        assertTrue(read.numerator() <= max && read.denominator() <= max, read.toString());
        var exact = (double) requested.numerator() / requested.denominator();
        var error = Math.abs((double) read.numerator() / read.denominator() - exact);
        // No fraction with terms up to max is closer than the one signaled.
        for (long q = 1; q <= Math.min(max, 4096); q++) {
            var p = Math.max(1, Math.min(max, Math.round(exact * q)));
            assertTrue(error <= Math.abs((double) p / q - exact) + 1e-15, p + "/" + q + " beats " + read);
        }
        if (Oracle.find(Oracle.Tool.FFPROBE).isPresent()) {
            var file = write(target.name() + "-oversized.ts", encode(target, requested));
            assertEquals(text(read), probe(file, FFMPEG_FORMAT));
        }
    }

    static Stream<Arguments> oversized() {
        return Stream.of(Arguments.of(Target.H264, new Rational(1_000_003, 700_001)),
                Arguments.of(Target.HEVC, new Rational(1_000_003, 700_001)));
    }

    @Nested
    @DisplayName("through a remux and a transcode")
    class Remux {
        @ParameterizedTest(name = "{0}")
        @EnumSource(Target.class)
        @DisplayName("keeps the ratio when an MP4 with a pasp box is copied into a container without one")
        void copy(Target target) throws Exception {
            var aspect = new Rational(40, 33);
            var mp4 = Scratch.directory("sample-aspect-signaling").resolve(target.name() + "-pasp.mp4");
            try (var source = MediaSource.of(encode(target, aspect)); var sink = MediaSink.of(mp4)) {
                Transcoder.transcode(source, sink, TranscodeOptions.of(OutputContainer.MP4).toBuilder()
                        .video(VideoTranscodeOptions.copy()).build());
            }
            assertEquals(Optional.of(aspect), declared(mp4));
            var ts = Scratch.directory("sample-aspect-signaling").resolve(target.name() + "-copy.ts");
            try (var source = MediaSource.of(mp4); var sink = MediaSink.of(ts)) {
                Transcoder.transcode(source, sink, TranscodeOptions.of(OutputContainer.MPEG_TS).toBuilder()
                        .video(VideoTranscodeOptions.copy()).build());
            }
            assertEquals(Optional.of(aspect), declared(ts));
            if (Oracle.find(Oracle.Tool.FFPROBE).isPresent()) {
                assertEquals("40:33", probe(ts, null));
            }
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(Target.class)
        @DisplayName("signals the ratio a transcode keeps in a container that records none")
        void transcode(Target target) throws Exception {
            var aspect = new Rational(16, 11);
            var input = Scratch.directory("sample-aspect-signaling").resolve(target.name() + "-input.mp4");
            try (var source = MediaSource.of(encode(Target.H264, aspect)); var sink = MediaSink.of(input)) {
                Transcoder.transcode(source, sink, TranscodeOptions.of(OutputContainer.MP4).toBuilder()
                        .video(VideoTranscodeOptions.copy()).build());
            }
            var output = Scratch.directory("sample-aspect-signaling").resolve(target.name() + "-encoded.ts");
            try (var source = MediaSource.of(input); var sink = MediaSink.of(output)) {
                Transcoder.transcode(source, sink, TranscodeOptions.of(OutputContainer.MPEG_TS).toBuilder()
                        .video(VideoTranscodeOptions.encode(target.codec).toBuilder()
                                .sampleAspect(SampleAspectMode.PRESERVE).build())
                        .build());
            }
            assertEquals(Optional.of(aspect), declared(output));
            if (Oracle.find(Oracle.Tool.FFPROBE).isPresent()) {
                assertEquals("16:11", probe(output, null));
            }
        }
    }
}

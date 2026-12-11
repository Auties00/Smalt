package com.github.auties00.smalt.container;

import com.github.auties00.smalt.container.matroska.MatroskaDocType;
import com.github.auties00.smalt.container.matroska.MatroskaMuxer;
import com.github.auties00.smalt.container.mp4.Mp4Muxer;
import com.github.auties00.smalt.container.mp4.Mp4MuxerOptions;
import com.github.auties00.smalt.container.ts.TsMuxer;
import com.github.auties00.smalt.internal.codec.Vc1Configs;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.validate.Validators;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.RawPixelFormat;
import com.github.auties00.smalt.video.RawVideoFormat;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the codec matrix of the muxers beyond their common codecs: DTS and Dolby TrueHD in Matroska, VC-1 in
 * Matroska, MP4 and MPEG-TS, and uncompressed video in Matroska and QuickTime. Each input is made by ffmpeg
 * (or is a conformance vector ffmpeg copies into a container), demuxed by Smalt and muxed; Smalt must read the output
 * back with the same codec and payloads, ffprobe must name the codec, and ffmpeg must decode the output to exactly
 * what it decodes from the input.
 */
@DisplayName("muxer codec matrix")
class MuxCodecMatrixTest {
    /**
     * A muxer target: its name, file extension and factory.
     */
    record Target(String name, String extension, Throwing.Function<MediaSink, Muxer> factory) {
        @Override
        public String toString() {
            return name;
        }
    }

    static final Target MATROSKA = new Target("Matroska", "mkv", MatroskaMuxer::new);
    static final Target MP4 = new Target("MP4", "mp4", sink -> new Mp4Muxer(sink, Mp4MuxerOptions.mp4()));
    static final Target QUICKTIME = new Target("QuickTime", "mov", sink -> new Mp4Muxer(sink, Mp4MuxerOptions.quickTime()));
    static final Target TS = new Target("MPEG-TS", "ts", TsMuxer::new);

    /**
     * What a remux case expects of the output.
     */
    enum Outcome {
        /**
         * ffmpeg decodes the output to what it decodes from the input.
         */
        DECODES,

        /**
         * Smalt reads the output back; ffmpeg cannot check it (the reason is at the case).
         */
        SMALT_ONLY,

        /**
         * The target cannot store the track and refuses it.
         */
        REFUSED
    }

    /**
     * An input and a target to remux it into.
     *
     * @param name the case name
     * @param input the input file
     * @param codec the codec of the track to remux
     * @param target the muxer
     * @param probeName the codec name ffprobe reports for the output
     * @param samePayloads whether the output packets must equal the input packets byte for byte
     * @param pixelFormat the ffmpeg pixel format both are decoded to, or {@code null} for audio
     * @param outcome what the case expects
     */
    record Case(String name, Throwing.Supplier<Path> input, Codec codec, Target target, String probeName, boolean samePayloads,
                String pixelFormat, Outcome outcome) {
        @Override
        public String toString() {
            return name;
        }
    }

    static Path copied(String vector, String extension, String map) throws IOException {
        return Fixtures.ffmpeg(extension, List.of("-i", Conformance.vector(vector).toString()),
                List.of("-map", map, "-c", "copy"));
    }

    static Path rawVideo(String extension, String pixelFormat, String codec) throws IOException {
        return Fixtures.ffmpeg(extension, List.of("-f", "lavfi", "-i", "testsrc2=size=66x30:rate=10:duration=0.5"),
                extension.equals("mkv") ? List.of("-c:v", codec, "-pix_fmt", pixelFormat, "-allow_raw_vfw", "1")
                        : List.of("-c:v", codec, "-pix_fmt", pixelFormat));
    }

    static List<Case> cases() {
        var cases = new ArrayList<Case>();
        Throwing.Supplier<Path> dts = () -> Fixtures.ffmpeg("mka", List.of("-f", "lavfi", "-i",
                "sine=frequency=440:sample_rate=48000:duration=1"), List.of("-ac", "2", "-strict", "-2", "-c:a", "dca"));
        cases.add(new Case("DTS to Matroska", dts, Codec.DTS, MATROSKA, "dts", true, null, Outcome.DECODES));
        // Smalt has no TrueHD elementary stream demuxer: the Atmos vector goes in through ffmpeg's Matroska muxer
        cases.add(new Case("TrueHD to Matroska", () -> copied("fate-truehd-atmos.thd", "mka", "0:a:0"), Codec.TRUEHD,
                MATROSKA, "truehd", true, null, Outcome.DECODES));


        record Raw(String pixelFormat, String codec, String extension, List<Target> stored, Target smaltOnly) {
        }
        var all = List.of(MATROSKA, QUICKTIME);
        // a Windows bitmap padded to 4 bytes with its rows bottom to top has no QuickTime entry; RGB in red, green,
        // blue order and alpha, red, green, blue order have no Windows bitmap or registered FourCC
        for (var raw : List.of(new Raw("yuv420p", "rawvideo", "mkv", List.of(MATROSKA), null),
                new Raw("uyvy422", "rawvideo", "mkv", all, null),
                new Raw("yuyv422", "rawvideo", "mkv", all, null),
                new Raw("bgr24", "rawvideo", "mkv", List.of(MATROSKA), null),
                // ffmpeg's Matroska demuxer passes no palette to the decoder, so it decodes the frames black
                new Raw("pal8", "rawvideo", "mkv", List.of(MATROSKA), MATROSKA),
                new Raw("uyvy422", "rawvideo", "mov", all, null),
                new Raw("yuv422p10le", "v210", "mov", all, null),
                new Raw("rgb24", "rawvideo", "mov", List.of(QUICKTIME), null),
                new Raw("argb", "rawvideo", "mov", List.of(MATROSKA, QUICKTIME), null),
                // layouts with a QuickTime sample entry but no FourCC or bitmap go to Matroska as V_QUICKTIME
                new Raw("rgb48be", "rawvideo", "mov", List.of(MATROSKA, QUICKTIME), null),
                new Raw("gray16be", "rawvideo", "mov", List.of(MATROSKA, QUICKTIME), null))) {
            Throwing.Supplier<Path> input = () -> rawVideo(raw.extension(), raw.pixelFormat(), raw.codec());
            var probe = raw.codec().equals("v210") ? "v210" : "rawvideo";
            for (var target : all) {
                var outcome = !raw.stored().contains(target) ? Outcome.REFUSED
                        : target == raw.smaltOnly() ? Outcome.SMALT_ONLY : Outcome.DECODES;
                cases.add(new Case("raw " + raw.pixelFormat() + " " + raw.extension() + " to " + target, input,
                        Codec.RAW_VIDEO, target, probe, true, "rgb48le", outcome));
            }
        }
        return cases;
    }

    static byte[] decodeFrames(Path file, String pixelFormat) throws IOException {
        return Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(5), List.of("-v", "error", "-i", file.toString(),
                "-map", "0:v:0", "-fps_mode", "passthrough", "-f", "rawvideo", "-pix_fmt", pixelFormat, "-"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    @DisplayName("remuxes the stream so that Smalt reads the same packets and ffmpeg decodes the same output")
    void remux(Case fixture) throws Exception {
        var input = fixture.input().get();
        var source = MuxSupport.demux(Fixtures.read(input));
        var track = source.tracks().stream().filter(candidate -> candidate.codec() == fixture.codec()).findFirst()
                .orElseThrow(() -> new AssertionError("the input has no " + fixture.codec() + " track: "
                        + source.tracks()));
        var packets = source.packetsOf(track);
        assertFalse(packets.isEmpty());
        if (fixture.outcome() == Outcome.REFUSED) {
            try (var muxer = fixture.target().factory().apply(MediaSink.memory())) {
                assertThrows(IllegalArgumentException.class, () -> muxer.addTrack(track));
            }
            return;
        }
        var output = MuxSupport.toMemory(List.of(track), packets, fixture.target().factory());

        var result = MuxSupport.demux(output);
        var read = result.tracks().getFirst();
        assertEquals(fixture.codec(), read.codec());
        var after = result.packetsOf(read);
        if (fixture.samePayloads()) {
            assertEquals(packets.size(), after.size(), "packet count");
            for (var index = 0; index < packets.size(); index++) {
                assertArrayEquals(packets.get(index).data(), after.get(index).data(), "payload " + index);
                assertEquals(packets.get(index).keyframe(), after.get(index).keyframe(), "key flag " + index);
            }
        }
        if (track instanceof VideoTrack video) {
            assertEquals(video.width(), ((VideoTrack) read).width());
            assertEquals(video.height(), ((VideoTrack) read).height());
            if (track.codec() == Codec.RAW_VIDEO) {
                var expected = RawVideoFormat.fromCodecConfig(track.codecConfig().orElseThrow());
                var actual = RawVideoFormat.fromCodecConfig(read.codecConfig().orElseThrow());
                assertEquals(expected.pixelFormat(), actual.pixelFormat());
                assertEquals(expected.bottomUp(), actual.bottomUp());
                assertEquals(expected.bitDepth(), actual.bitDepth());
                assertEquals(expected.bigEndian(), actual.bigEndian());
                assertArrayEquals(expected.palette().orElse(null), actual.palette().orElse(null));
                for (var plane = 0; plane < expected.planes(); plane++) {
                    assertEquals(expected.stride(plane, video.width()), actual.stride(plane, video.width()));
                }
            }
        }
        var name = fixture.name().replace(' ', '-') + "." + fixture.target().extension();
        var path = MuxSupport.save(name, output);
        if (fixture.outcome() == Outcome.SMALT_ONLY) {
            if (fixture.target() == TS) {
                Validators.assertValid(path);
            }
            return;
        }
        var probe = ContainerProbe.probe(path);
        assertEquals(fixture.probeName(), probe.streams().getFirst().codecName());
        MuxSupport.assertFfmpegClean("clean-" + name, output);
        if (fixture.pixelFormat() == null) {
            assertArrayEquals(Oracle.decodeAudio(input), Oracle.decodeAudio(path), "decoded samples");
        } else {
            var expected = decodeFrames(input, fixture.pixelFormat());
            assertTrue(expected.length > 0);
            assertArrayEquals(expected, decodeFrames(path, fixture.pixelFormat()), "decoded frames");
        }
    }

    @Nested
    @DisplayName("VC-1")
    class Vc1 {
        @Test
        @DisplayName("an RCV sequence layer configuration yields its STRUCT_C and profile")
        void annexL() {
            var structC = new byte[]{0x4D, (byte) 0xF1, 0x0A, 0x11};
            var layer = new byte[36];
            layer[0] = (byte) 0xC5;
            layer[4] = 4;
            System.arraycopy(structC, 0, layer, 8, 4);
            assertArrayEquals(structC, Vc1Configs.structC(layer));
            assertEquals(4, Vc1Configs.profile(layer));
        }

        @Test
        @DisplayName("an I frame of the simple and main profiles is told by its PTYPE after the fields STRUCT_C enables")
        void simpleMainIntra() {
            // no B frames: FRMCNT (2 bits) then PTYPE 0 = I, 1 = P (SMPTE ST 421 Table 33)
            var plain = new byte[]{0x40, 0, 0, 0x01};
            assertTrue(Vc1Configs.simpleMainIntra(plain, new byte[]{(byte) 0xC0, 0}));
            assertFalse(Vc1Configs.simpleMainIntra(plain, new byte[]{(byte) 0x20, 0}));
            // B frames: 1 = P, 01 = I, 00 = B or BI (Table 34)
            var bFrames = new byte[]{0x40, 0, 0, 0x11};
            assertTrue(Vc1Configs.simpleMainIntra(bFrames, new byte[]{0x10, 0}));
            assertFalse(Vc1Configs.simpleMainIntra(bFrames, new byte[]{0x20, 0}));
            assertFalse(Vc1Configs.simpleMainIntra(bFrames, new byte[]{0x00, 0}));
            // INTERPFRM (FINTERPFLAG) and RANGEREDFRM (RANGERED) come before PTYPE
            var both = new byte[]{0x40, 0, 0, (byte) 0x83};
            assertTrue(Vc1Configs.simpleMainIntra(both, new byte[]{(byte) 0xF0, 0}));
            assertFalse(Vc1Configs.simpleMainIntra(both, new byte[]{(byte) 0xF8, 0}));
            // a frame of one byte or less is skipped
            assertFalse(Vc1Configs.simpleMainIntra(plain, new byte[]{0}));
        }

        /**
         * A PES packet of the transport stream's first elementary stream: its stream_id, data_alignment_indicator,
         * stream_id_extension (or -1) and payload.
         */
        record Pes(int streamId, boolean aligned, int extension, byte[] payload) {
        }

        /**
         * Joins the TS packets of the first PID that carries PES packets into its PES packets (ISO/IEC 13818-1 2.4.3.2,
         * 2.4.3.6).
         */
        static List<Pes> pesPayloads(byte[] ts) {
            var pid = -1;
            var buffers = new ArrayList<java.io.ByteArrayOutputStream>();
            for (var at = 0; at + 188 <= ts.length; at += 188) {
                var start = (ts[at + 1] & 0x40) != 0;
                var packetPid = (ts[at + 1] & 0x1F) << 8 | ts[at + 2] & 0xFF;
                var payload = at + 4;
                if ((ts[at + 3] & 0x20) != 0) {
                    payload += 1 + (ts[at + 4] & 0xFF);
                }
                if ((ts[at + 3] & 0x10) == 0 || payload >= at + 188) {
                    continue;
                }
                if (pid < 0 && start && ts[payload] == 0 && ts[payload + 1] == 0 && ts[payload + 2] == 1) {
                    pid = packetPid;
                }
                if (packetPid != pid) {
                    continue;
                }
                if (start) {
                    buffers.add(new java.io.ByteArrayOutputStream());
                }
                buffers.getLast().write(ts, payload, at + 188 - payload);
            }
            var result = new ArrayList<Pes>();
            for (var buffer : buffers) {
                var pes = buffer.toByteArray();
                var headerEnd = 9 + (pes[8] & 0xFF);
                var extension = -1;
                if ((pes[7] & 0x01) != 0) {
                    var field = 9 + ((pes[7] & 0xC0) == 0xC0 ? 10 : (pes[7] & 0x80) != 0 ? 5 : 0);
                    // PES_extension_flag_2 alone: PES_extension_field_length, then stream_id_extension
                    assertEquals(0x0F, pes[field] & 0xFF, "PES extension flags");
                    assertEquals(0x81, pes[field + 1] & 0xFF, "PES extension field length");
                    extension = pes[field + 2] & 0x7F;
                }
                result.add(new Pes(pes[3] & 0xFF, (pes[6] & 0x04) != 0, extension,
                        Arrays.copyOfRange(pes, headerEnd, pes.length)));
            }
            return result;
        }

        /**
         * Applies the emulation prevention of SMPTE ST 421 Table 255.
         */
        static byte[] escape(byte[] data) {
            var out = new java.io.ByteArrayOutputStream();
            var zeros = 0;
            for (var value : data) {
                if (zeros == 2 && (value & 0xFF) <= 3) {
                    out.write(3);
                    zeros = 0;
                }
                out.write(value);
                zeros = value == 0 ? Math.min(zeros + 1, 2) : 0;
            }
            return out.toByteArray();
        }

        /**
         * Returns whether a byte string follows another one in a buffer, with anything between.
         */
        static boolean indexOf(byte[] data, byte[] first, byte[] then) {
            for (var at = 0; at + first.length <= data.length; at++) {
                if (Arrays.equals(data, at, at + first.length, first, 0, first.length)) {
                    for (var next = at + first.length; next + then.length <= data.length && next < at + 16; next++) {
                        if (Arrays.equals(data, next, next + then.length, then, 0, then.length)) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }
    }

    @Nested
    @DisplayName("uncompressed video")
    class Raw {
        static VideoTrack track(RawVideoFormat format, int width) {
            return VideoTrack.builder().id(1).codec(Codec.RAW_VIDEO).timeBase(Rational.MILLISECONDS)
                    .codecConfig(format.toCodecConfig()).width(width).height(4).build();
        }

        @Test
        @DisplayName("a layout padded beyond what any identifier names is refused, not stored misread")
        void unstorableLayout() throws Exception {
            var padded = track(RawVideoFormat.of(RawPixelFormat.YUV420P).withRowAlignment(64), 10);
            for (var target : List.of(MATROSKA, QUICKTIME)) {
                try (var muxer = target.factory().apply(MediaSink.memory())) {
                    assertThrows(IllegalArgumentException.class, () -> muxer.addTrack(padded), target.name());
                }
            }
        }

        @Test
        @DisplayName("Matroska stores a bitmap layout no FourCC names as V_MS/VFW/FOURCC with its BITMAPINFOHEADER")
        void bitmapInMatroska() throws Exception {
            var format = RawVideoFormat.of(RawPixelFormat.BGR24).withRowAlignment(4).withBottomUp(true);
            var track = track(format, 5);
            var frame = new byte[(int) format.frameSize(5, 4)];
            for (var index = 0; index < frame.length; index++) {
                frame[index] = (byte) (index * 7);
            }
            var output = MuxSupport.toMemory(List.of(track), List.of(new Packet(1, frame, 0, 0, 40, true)),
                    MatroskaMuxer::new);
            var result = MuxSupport.demux(output);
            var read = result.tracks().getFirst();
            assertEquals(Codec.RAW_VIDEO, read.codec());
            assertEquals(format, RawVideoFormat.fromCodecConfig(read.codecConfig().orElseThrow()));
            assertArrayEquals(frame, result.order().getFirst().data());
        }

        @Test
        @DisplayName("QuickTime stores a palette other than the Macintosh default as the color table of a raw entry")
        void colorTable() throws Exception {
            var palette = new int[]{0xFF102030, 0xFF405060, 0xFFFFFFFF, 0xFF000000};
            var format = RawVideoFormat.of(RawPixelFormat.PAL2).withPalette(palette).withRowAlignment(2);
            var track = track(format, 8);
            var frame = new byte[(int) format.frameSize(8, 4)];
            Arrays.fill(frame, (byte) 0x1B);
            var output = MuxSupport.toMemory(List.of(track), List.of(new Packet(1, frame, 0, 0, 40, true)),
                    QUICKTIME.factory());
            var result = MuxSupport.demux(output);
            var read = result.tracks().getFirst();
            assertEquals(format, RawVideoFormat.fromCodecConfig(read.codecConfig().orElseThrow()));
            assertArrayEquals(frame, result.order().getFirst().data());
        }
    }

    @Test
    @DisplayName("only Matroska documents take DTS and TrueHD, WebM does not")
    void dtsSupport() {
        for (var codec : List.of(Codec.DTS, Codec.TRUEHD)) {
            assertTrue(MatroskaMuxer.supports(MatroskaDocType.MATROSKA, codec));
            assertFalse(MatroskaMuxer.supports(MatroskaDocType.WEBM, codec));
        }
    }
}

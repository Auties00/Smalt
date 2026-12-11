package com.github.auties00.smalt.subtitle;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.matroska.MatroskaMuxer;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.Tolerance;
import com.github.auties00.smalt.testkit.subtitle.CaptionScript;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Compares the CEA-608 captions Smalt reads from H.264 video with those of ffmpeg's {@code cc_dec} (black box, its
 * {@code subcc} output of the {@code movie} source written as SubRip). The video is made by libx264, with and
 * without B pictures, and gets ATSC caption SEI messages in display order from the test kit's
 * {@link CaptionScript}: a pop-on caption with italics, a roll-up caption with a color, a paint-on caption with
 * special and extended characters.
 *
 * <p>Tolerance: the cues must carry the same text without markup, in the same order, and end within one frame
 * ({@link Tolerance#maxAbs(double)} of 34 ms); a cue may start later than ffmpeg's, as ffmpeg starts a roll-up or
 * paint-on caption at the end of the previous one, but never before it.
 */
@DisplayName("closed captions against ffmpeg")
class ClosedCaptionDifferentialTest {
    private static final Tolerance FRAME = Tolerance.maxAbs(34);
    private static final Pattern TIMING = Pattern.compile("(\\d+):(\\d+):(\\d+),(\\d+) --> (\\d+):(\\d+):(\\d+),(\\d+)");

    static CaptionScript script() {
        return new CaptionScript()
                .command(28, 1, 0x20).command(30, 1, 0x2E).preamble(32, 1, 15, 0x10 | 1 << 1)
                .text(34, 1, "Hello pop-on").control(42, 1, 0x11, 0x2E).text(44, 1, "italic").command(62, 1, 0x2F)
                .command(120, 1, 0x2C)
                .command(150, 1, 0x25).preamble(152, 1, 15, 0).text(154, 1, "Roll one").command(170, 1, 0x2D)
                .text(172, 1, "Roll two").control(180, 1, 0x11, 0x28).text(182, 1, "red").command(200, 1, 0x2D)
                .command(240, 1, 0x2C)
                .command(260, 1, 0x29).preamble(262, 1, 2, 0x10 | 2 << 1).text(264, 1, "Paint ")
                .control(268, 1, 0x11, 0x37).text(270, 1, "e").control(271, 1, 0x12, 0x30).command(300, 1, 0x2C);
    }

    record Cue(long start, long end, String text) {
    }

    static Path directory() {
        return Scratch.directory("caption-differential");
    }

    /**
     * Copies the video of a file Smalt does not read (an MPEG-2 elementary stream or program stream) into an MPEG
     * transport stream, leaving the coded pictures and their caption user data as they are.
     */
    static Path transportStream(Path file) {
        var ts = directory().resolve(file.getFileName() + ".ts");
        Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(2), List.of("-hide_banner", "-loglevel", "error", "-y",
                "-fflags", "+genpts", "-i", file.toString(), "-map", "0:v:0", "-c", "copy", "-f", "mpegts",
                ts.toString()));
        return ts;
    }

    /**
     * Encodes ten seconds of video at 29.97 Hz, adds the captions of the script to every access unit in display
     * order, and writes it to Matroska.
     */
    static Path captioned(int bFrames) throws IOException, InterruptedException {
        var raw = directory().resolve("raw-" + bFrames + ".mkv");
        Oracle.assumeEncoder("libx264");
        Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(2), List.of("-hide_banner", "-loglevel", "error", "-y",
                "-f", "lavfi", "-i", "testsrc=s=96x64:r=30000/1001:d=11", "-c:v", "libx264", "-preset", "ultrafast",
                "-bf", Integer.toString(bFrames), "-pix_fmt", "yuv420p", raw.toString()));
        var frames = script().build(330, 2);
        var output = MediaSink.memory();
        try (var demuxer = Containers.openDemuxer(MediaSource.of(raw));
             var muxer = new MatroskaMuxer(output)) {
            var video = demuxer.tracks().getFirst();
            muxer.addTrack(video);
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                var index = (int) Math.round(video.timeBase().toMicros(packet.pts()) * 30_000.0 / 1001 / 1_000_000);
                var data = index >= 0 && index < frames.length
                        ? CaptionScript.withSei(packet.data(), frames[index], false) : packet.data();
                muxer.writePacket(packet.withData(data));
            }
            muxer.finish();
        }
        var file = directory().resolve("captioned-" + bFrames + ".mkv");
        try {
            Files.write(file, output.toByteArray());
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
        return file;
    }

    static List<Cue> ffmpeg(Path video) {
        return ffmpeg(video, List.of());
    }

    /**
     * Returns the captions ffmpeg's {@code cc_dec} reads from a video, with options of the caption decoder (such as
     * {@code -data_field second} for the channels of field 2).
     */
    static List<Cue> ffmpeg(Path video, List<String> decoderOptions) {
        var srt = directory().resolve(video.getFileName() + String.join("", decoderOptions) + ".srt");
        var movie = video.toAbsolutePath().toString().replace('\\', '/').replace(":", "\\\\:");
        var arguments = new ArrayList<>(List.of("-hide_banner", "-loglevel", "error", "-y"));
        arguments.addAll(decoderOptions);
        arguments.addAll(List.of("-f", "lavfi", "-i", "movie=" + movie + "[out0+subcc]", "-map", "0:1",
                srt.toString()));
        Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(2), arguments);
        String text;
        try {
            text = Files.readString(srt, StandardCharsets.UTF_8);
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
        var cues = new ArrayList<Cue>();
        for (var block : text.replace("\r\n", "\n").split("\n\n")) {
            var lines = block.strip().split("\n", 3);
            if (lines.length < 3) {
                continue;
            }
            var matcher = TIMING.matcher(lines[1]);
            assertTrue(matcher.matches(), lines[1]);
            cues.add(new Cue(millis(matcher, 1), millis(matcher, 5), Subtitles.plainText(lines[2],
                    SubtitleMarkup.SUBRIP)));
        }
        return cues;
    }

    static long millis(java.util.regex.Matcher matcher, int group) {
        return ((Long.parseLong(matcher.group(group)) * 60 + Long.parseLong(matcher.group(group + 1))) * 60
                + Long.parseLong(matcher.group(group + 2))) * 1000 + Long.parseLong(matcher.group(group + 3));
    }

    static List<Cue> smalt(Path video) throws IOException, InterruptedException {
        var cues = new ArrayList<Cue>();
        var options = SubtitleReaderOptions.builder().embeddedCaptions(true).build();
        try (var reader = SubtitleReader.open(MediaSource.of(video), options)) {
            assertEquals(com.github.auties00.smalt.track.Codec.CEA_708, reader.track().codec());
            for (var cue = reader.read(); cue != null; cue = reader.read()) {
                cues.add(new Cue(cue.startMicros() / 1000, cue.endMicros() / 1000,
                        Subtitles.plainText(cue.text(), SubtitleMarkup.SUBRIP)));
            }
        }
        return cues;
    }

    @ParameterizedTest(name = "{0} B pictures")
    @ValueSource(ints = {0, 2})
    @DisplayName("read the same captions as ffmpeg from H.264 caption SEI messages")
    void h264(int bFrames) throws IOException, InterruptedException {
        Oracle.assume(Oracle.Tool.FFMPEG);
        var video = captioned(bFrames);
        var actual = smalt(video);
        assertSameCaptions(ffmpeg(video), actual);
        assertEquals(5, actual.size(), actual.toString());
    }

    /**
     * Asserts that the cues of ours carry the text of ffmpeg's, in order, end within one frame of them and start no
     * earlier than one frame before them.
     */
    static void assertSameCaptions(List<Cue> expected, List<Cue> actual) {
        assertEquals(expected.stream().map(Cue::text).map(String::strip).toList(),
                actual.stream().map(Cue::text).map(String::strip).toList());
        var expectedEnds = expected.stream().mapToInt(cue -> (int) cue.end()).toArray();
        var actualEnds = actual.stream().mapToInt(cue -> (int) cue.end()).toArray();
        FRAME.assertWithin("cue ends", expectedEnds, actualEnds);
        for (var index = 0; index < expected.size(); index++) {
            assertTrue(actual.get(index).start() >= expected.get(index).start() - 34,
                    "cue " + index + " starts at " + actual.get(index).start() + " before ffmpeg's "
                            + expected.get(index).start());
            assertTrue(actual.get(index).start() < actual.get(index).end());
        }
    }

    /**
     * Captions of VVC caption SEI messages (ITU-T H.266 prefix SEI NAL units, type 23, holding the ATSC
     * {@code user_data_registered_itu_t_t35} message in the SEI syntax HEVC shares) against ffmpeg, whose VVC decoder
     * exports no captions: the same {@code cc_data} constructs on the same 60 pictures at 50 Hz are carried once in
     * the VVC pictures of an MPEG file format conformance file, read by Smalt, and once in libx265 HEVC pictures,
     * read by ffmpeg's {@code cc_dec}. ffmpeg decodes the VVC file with the SEI units added without an error.
     */
    @org.junit.jupiter.api.Test
    @DisplayName("read the captions of VVC caption SEI messages as ffmpeg reads the same captions from HEVC")
    void vvc() throws IOException, InterruptedException {
        Oracle.assume(Oracle.Tool.FFMPEG);
        Oracle.assumeEncoder("libx265");
        var frames = new CaptionScript()
                .command(2, 1, 0x20).preamble(4, 1, 15, 0).text(6, 1, "VVC caption").command(20, 1, 0x2F)
                .command(36, 1, 0x2C).command(40, 1, 0x29).preamble(42, 1, 14, 0).text(44, 1, "paint")
                .command(56, 1, 0x2C).build(60, 2);
        var hevcRaw = directory().resolve("hevc-raw.mkv");
        Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(2), List.of("-hide_banner", "-loglevel", "error", "-y",
                "-f", "lavfi", "-i", "testsrc=s=96x64:r=50:d=1.2", "-c:v", "libx265", "-x265-params",
                "log-level=none", "-pix_fmt", "yuv420p", hevcRaw.toString()));
        var hevc = directory().resolve("hevc-captioned.mkv");
        Files.write(hevc, withCaptions(hevcRaw, frames, com.github.auties00.smalt.track.Codec.HEVC, false));
        var vvc = directory().resolve("vvc-captioned.mp4");
        Files.write(vvc, withCaptions(com.github.auties00.smalt.testkit.Conformance.vector(
                "mpegff-vvc_basic_track.mp4"), frames, com.github.auties00.smalt.track.Codec.VVC, true));
        Oracle.assertFfmpegDecodes(vvc);
        var expected = ffmpeg(hevc);
        var actual = smalt(vvc);
        if (actual.size() == expected.size() + 1) {
            actual = actual.subList(0, expected.size());
        }
        assertSameCaptions(expected, actual);
        assertEquals(2, actual.size(), actual.toString());
    }

    /**
     * Returns a video file with the constructs of each picture of a script added to it, in display order, as SEI
     * messages of its codec.
     */
    static byte[] withCaptions(Path video, byte[][] frames, com.github.auties00.smalt.track.Codec codec,
                               boolean mp4) throws IOException, InterruptedException {
        var output = MediaSink.memory();
        try (var demuxer = Containers.openDemuxer(MediaSource.of(video));
             var muxer = mp4 ? new com.github.auties00.smalt.container.mp4.Mp4Muxer(output)
                     : new MatroskaMuxer(output)) {
            var track = demuxer.tracks().getFirst();
            assertEquals(codec, track.codec());
            muxer.addTrack(track);
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                var index = (int) Math.round(track.timeBase().toMicros(packet.pts()) * 50 / 1_000_000.0);
                assertTrue(index >= 0 && index < frames.length, "picture " + index);
                muxer.writePacket(packet.withData(CaptionScript.withSei(packet.data(), frames[index], codec)));
            }
            muxer.finish();
        }
        return output.toByteArray();
    }

    /**
     * The captions of Comcast's caption-inspector test assets, checked against its own decodes: the {@code .608}
     * and {@code .708} files log every command and the text it writes, the {@code .ccd} file every cc_data
     * construct of every frame of the transport stream. The text fragments a log writes must be shown by the cues
     * of ours, in order; the cc_data constructs Smalt extracts from the video must be the dump's, in order.
     */
    @org.junit.jupiter.api.Nested
    @DisplayName("caption-inspector assets")
    class CaptionInspector {
        private static Path vector(String name) {
            return com.github.auties00.smalt.testkit.Conformance.vector("caption-inspector-" + name);
        }

        /** Returns the quoted text fragments of a caption-inspector decode log, in order. */
        static List<String> fragments(Path log) {
            try {
                return fragments(Files.readString(log, StandardCharsets.UTF_8));
            } catch (IOException exception) {
                throw new UncheckedIOException(exception);
            }
        }

        /** Returns the quoted text fragments of the text of a caption-inspector decode log, in order. */
        static List<String> fragments(String text) {
            var result = new ArrayList<String>();
            var matcher = Pattern.compile("\"([^\"]*)\"").matcher(text);
            while (matcher.find()) {
                var fragment = normalize(matcher.group(1));
                // a quotation mark in the caption text pairs the quotes otherwise: the span is then a command list
                if (!fragment.isEmpty() && !fragment.contains("{")) {
                    result.add(fragment);
                }
            }
            return result;
        }

        /**
         * Normalizes a text for comparison: the logs print CEA-608's apostrophe (0x27, a right single quotation mark
         * in its character set) as ASCII, and the 708 logs, like ffmpeg's SubRip, keep markup and ASS hard spaces.
         */
        static String normalize(String text) {
            return text.replace('\u2019', '\'').replace("\\h", " ").replace('\u00a0', ' ').replaceAll("<[^>]*>", "").replaceAll("\\s+", " ")
                    .strip();
        }

        /** Asserts that every fragment of a log is shown by the cues, in order. */
        static void assertShown(List<String> fragments, List<Cue> cues, String label) {
            assertShown(fragments, cues, label, 0);
        }

        /**
         * Asserts that every fragment of a log is shown by the cues, in order. A stream read from the video starts at
         * its first random access point: the fragments before the first one ours shows are skipped, at most
         * {@code skippable} of them.
         */
        static void assertShown(List<String> fragments, List<Cue> cues, String label, int skippable) {
            assertTrue(!fragments.isEmpty(), label + ": the log writes no text");
            assertTrue(!cues.isEmpty(), label + ": no cue");
            var shown = normalize(String.join(" ", cues.stream().map(Cue::text).toList()));
            var first = 0;
            while (first < skippable && first < fragments.size()
                    && !normalize(cues.getFirst().text()).contains(fragments.get(first))) {
                first++;
            }
            if (first == skippable || first == fragments.size()) {
                first = 0;
            }
            fragments = fragments.subList(first, fragments.size());
            var from = 0;
            for (var fragment : fragments) {
                var at = shown.indexOf(fragment, from);
                assertTrue(at >= 0, label + ": \"" + fragment + "\" is not shown after "
                        + shown.substring(Math.max(0, from - 80), from));
                from = at + fragment.length();
            }
        }

        /**
         * Holds the caption track of a closed caption file and its packets.
         *
         * @param track the track
         * @param packets the packets, in order
         */
        record Captions(com.github.auties00.smalt.track.Track track,
                        List<com.github.auties00.smalt.track.Packet> packets) {
        }

        /** Decodes the packets of a caption track for one caption service. */
        static List<Cue> decode(Captions captions, CaptionService service) {
            var decoder = new SubtitleDecoder(captions.track(), service);
            var cues = new ArrayList<SubtitleCue>();
            for (var packet : captions.packets()) {
                cues.addAll(decoder.decodeAll(packet));
            }
            cues.addAll(decoder.flush());
            return cues.stream().map(cue -> new Cue(cue.startMicros() / 1000, cue.endMicros() / 1000,
                    Subtitles.plainText(cue.text(), SubtitleMarkup.SUBRIP))).toList();
        }

        private static Captions captions(com.github.auties00.smalt.container.Demuxer demuxer) throws IOException,
                InterruptedException {
            try (demuxer) {
                var packets = new ArrayList<com.github.auties00.smalt.track.Packet>();
                for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                    packets.add(packet);
                }
                return new Captions(demuxer.tracks().getFirst(), packets);
            }
        }

        /** Returns the captions of a video for one service, read from the video's caption data. */
        static List<Cue> video(Path file, CaptionService service) throws IOException, InterruptedException {
            var cues = new ArrayList<Cue>();
            var options = SubtitleReaderOptions.builder().embeddedCaptions(true).captionService(service).build();
            try (var reader = SubtitleReader.open(MediaSource.of(file), options)) {
                for (var cue = reader.read(); cue != null; cue = reader.read()) {
                    cues.add(new Cue(cue.startMicros() / 1000, cue.endMicros() / 1000,
                            Subtitles.plainText(cue.text(), SubtitleMarkup.SUBRIP)));
                }
            }
            return cues;
        }

        /**
         * The logs of the caption channels and services, CC3 aside: caption-inspector's CC3 log reads the extended
         * character pairs of field 2 ({@code 13 22}, {@code 12 25} and the like: CEA-608 extended characters, which
         * replace the standard character before them) as preamble address and mid-row codes, so its text keeps the
         * replaced characters ("NOS DAMOS AL" {@code {R13:Green}} "." for "NOS DAMOS AÍ."). CC3 is compared
         * with ffmpeg's decode of field 2 instead ({@link #bigBuckBunnyThirdChannel()}). The 708 logs are taken
         * without the text no decoder shows, and the S6 log without the one fragment it writes that service 6 does not
         * carry ({@link #corrected(String, Path)}).
         */
        @ParameterizedTest(name = "{0}")
        @org.junit.jupiter.params.provider.CsvSource({"BigBuckBunny_256x144-24fps-C1.608, CC1",
                "BigBuckBunny_256x144-24fps-S1.708, S1",
                "BigBuckBunny_256x144-24fps-S2.708, S2", "BigBuckBunny_256x144-24fps-S3.708, S3",
                "BigBuckBunny_256x144-24fps-S4.708, S4", "BigBuckBunny_256x144-24fps-S5.708, S5",
                "BigBuckBunny_256x144-24fps-S6.708, S6"})
        @DisplayName("decode every caption channel and service of the transport stream as logged")
        void bigBuckBunny(String log, String service) throws IOException, InterruptedException {
            var selected = service.startsWith("CC") ? CaptionService.cea608(service.charAt(2) - '0')
                    : CaptionService.cea708(service.charAt(1) - '0');
            var expected = corrected(log, vector(log));
            assertShown(expected, video(vector("BigBuckBunny_256x144-24fps.ts"), selected), log + " from the TS", 4);
        }

        /** Returns the longest of the fragments of a log line. */
        static String longest(List<String> fragments) {
            return fragments.stream().max(java.util.Comparator.comparingInt(String::length)).orElseThrow();
        }

        /**
         * Returns the fragments of a log that its service shows, in order.
         *
         * <p>Every 708 log ends with a {@code DefineWindow} of window 1 (after its last {@code ToggleWindows}) and
         * the text written into it: the window is defined hidden (its first parameter byte is 0, the visible bit
         * clear: {@code 99 00 46 37 ...} in every service's last DefineWindow) and the stream ends before a
         * {@code DisplayWindows} or {@code ToggleWindows} shows it, so CEA-708-E (the visible parameter of
         * DefineWindow) leaves that text off the screen. The fragments of the lines after the last display command are
         * dropped (only S6's has one: its Persian text closes a quoted "[" between two characters; the other logs'
         * last fragments have no closing quote and were never read). CCExtractor 0.96.6 leaves service 5's hidden
         * "Bladerunner" off too; it prints service 6's, whose DefineWindow packet the frame's cc_count cuts off.
         *
         * <p>caption-inspector's S6 log also writes {@code {NUL} "F"} between U+0633 and U+062A at 00:00:22,772, but
         * no service 6 block holds it: the service 6 packet of frame 00:00:23:02 ({@code 4b d3 2d 18 06 27 18 06 cc
         * 18 06 46 20 18 06 27 18 06 33 00}) is cut off by the frame's cc_count after 20 of its 22 bytes, the next
         * service 6 packet (00:00:23:06, {@code 8b d3 18 06 2a 20 ...}) starts with U+062A, and the only
         * {@code 46 00} of those frames is service 5's "WAF" ({@code fe 46 00}, packet {@code 0c b5} of the same
         * frame). CCExtractor 0.96.6 ({@code -svc 5,6}), a second CEA-708 decoder (ffmpeg has none), agrees: its
         * service 6 cue of that caption (00:00:24,983) has no "F" before U+062A, while its service 5 cue of the same
         * caption (00:00:24,941) reads "UMA TORRE DE WAFFLE?". (CCExtractor also drops the seven characters of the
         * cut-off packet, "-" to U+0633, which Smalt and the log keep.)
         */
        static List<String> corrected(String log, Path file) {
            if (!log.endsWith(".708")) {
                return fragments(file);
            }
            List<String> lines;
            try {
                lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            } catch (IOException exception) {
                throw new UncheckedIOException(exception);
            }
            var last = lines.size() - 1;
            while (last >= 0 && !lines.get(last).contains("{TGW:") && !lines.get(last).contains("{DSW:")) {
                last--;
            }
            assertTrue(last >= 0, log + ": no display command");
            var result = new ArrayList<>(fragments(String.join("\n", lines.subList(0, last + 1))));
            if (log.endsWith("-S6.708")) {
                assertTrue(result.remove("F"), log + ": the log no longer writes the stray \"F\"");
            }
            return result;
        }

        /**
         * CC3 of the transport stream and of its MCC file against ffmpeg's {@code cc_dec} reading field 2
         * ({@code -data_field second}), whose extended characters follow CEA-608 as Smalt's do (see
         * {@link #bigBuckBunny(String, String)} for why caption-inspector's log is not the reference).
         */
        @org.junit.jupiter.api.Test
        @DisplayName("decode CC3 of the transport stream and of its MCC file as ffmpeg decodes field 2")
        void bigBuckBunnyThirdChannel() throws IOException, InterruptedException {
            Oracle.assume(Oracle.Tool.FFMPEG);
            var file = vector("BigBuckBunny_256x144-24fps.ts");
            var expected = ffmpeg(file, List.of("-data_field", "second")).stream()
                    .map(cue -> normalize(cue.text())).toList();
            assertTrue(expected.size() > 10, expected.size() + " cues");
            var service = CaptionService.cea608(3);
            assertShown(expected, video(file, service), "CC3 from the TS", 4);
        }

        @org.junit.jupiter.api.Test
        @DisplayName("extracts from the transport stream's H.264 every cc_data construct of the CCD dump, in order")
        void ccData() throws IOException, InterruptedException {
            var expected = new ArrayList<String>();
            var token = Pattern.compile("\\b(F1|F2|PS|PD):([0-9A-F]{4})\\b");
            for (var line : Files.readAllLines(vector("BigBuckBunny_256x144-24fps.ccd"), StandardCharsets.ISO_8859_1)) {
                if (line.startsWith(" |") || line.startsWith("/*") || line.contains("=")) {
                    continue;
                }
                var matcher = token.matcher(line);
                while (matcher.find()) {
                    var type = switch (matcher.group(1)) {
                        case "F1" -> 0;
                        case "F2" -> 1;
                        case "PD" -> 2;
                        default -> 3;
                    };
                    expected.add(type + ":" + matcher.group(2));
                }
            }
            var actual = new ArrayList<String>();
            try (var demuxer = Containers.openDemuxer(MediaSource.of(vector("BigBuckBunny_256x144-24fps.ts")))) {
                var videoTrack = demuxer.tracks().stream().filter(track -> track.kind()
                        == com.github.auties00.smalt.track.TrackKind.VIDEO).findFirst().orElseThrow();
                var extractor = new CaptionExtractor(videoTrack);
                var packets = new ArrayList<com.github.auties00.smalt.track.Packet>();
                for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                    if (packet.trackId() == videoTrack.id()) {
                        packets.addAll(extractor.extract(packet));
                    }
                }
                packets.addAll(extractor.flush());
                for (var packet : packets) {
                    var data = packet.data();
                    for (var at = 0; at + 2 < data.length; at += 3) {
                        if ((data[at] & 0x04) != 0) {
                            actual.add((data[at] & 0x03) + ":" + java.util.HexFormat.of().withUpperCase()
                                    .formatHex(data, at + 1, at + 3));
                        }
                    }
                }
            }
            assertTrue(expected.size() > 1000, expected.size() + " constructs");
            // the dump starts at the stream's first picture; ours starts at its first random access point
            var start = java.util.Collections.indexOfSubList(expected, actual.subList(0, Math.min(64, actual.size())));
            assertTrue(start >= 0, "the first constructs of ours are not in the dump");
            var compared = expected.subList(start, Math.min(expected.size(), start + actual.size()));
            assertEquals(compared, actual.subList(0, compared.size()));
            assertTrue(expected.size() - start - compared.size() <= 32, "the dump has constructs past ours");
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"BigBuckBunny_160x90-24fps.mov", "BigBuckBunny_160x90-24fps.mpg"})
        @DisplayName("read the uncaptioned source assets without captions, as ffmpeg finds none")
        void sourceAssets(String name) throws Exception {
            Oracle.assume(Oracle.Tool.FFMPEG);
            var file = vector(name);
            // the assets the MCC captions were authored for: ffmpeg's cc_dec finds no caption in them either
            assertTrue(ffmpeg(file).isEmpty(), "ffmpeg reads captions");
            var readable = name.endsWith(".mpg") ? transportStream(file) : file;
            assertTrue(video(readable, CaptionService.cea608(1)).isEmpty());
            assertTrue(video(readable, CaptionService.cea708(1)).isEmpty());
            if (name.endsWith(".mov")) {
                com.github.auties00.smalt.container.ThirdPartyDemux.assertMatchesFfprobe(file,
                        Containers::openDemuxer, com.github.auties00.smalt.container.ThirdPartyDemux.Options.DEFAULT);
            }
        }

        @org.junit.jupiter.api.Test
        @DisplayName("finds the caption channels and services the MediaInfo report of the transport stream lists")
        void services() throws IOException, InterruptedException {
            var report = Files.readString(vector("BigBuckBunny_256x144-24fps.inf"), StandardCharsets.ISO_8859_1);
            var formats = Pattern.compile("Text_Format_List\\s*:\\s*(.*)").matcher(report);
            assertTrue(formats.find());
            var list = List.of(formats.group(1).strip().split("\\s*/\\s*"));
            var cea608 = list.stream().filter("EIA-608"::equals).count();
            var cea708 = list.stream().filter("EIA-708"::equals).count();
            assertEquals(2, cea608);
            assertEquals(6, cea708);
            var file = vector("BigBuckBunny_256x144-24fps.ts");
            for (var channel : new int[]{1, 3}) {
                assertTrue(!video(file, CaptionService.cea608(channel)).isEmpty(), "CC" + channel);
            }
            for (var service = 1; service <= cea708; service++) {
                assertTrue(!video(file, CaptionService.cea708(service)).isEmpty(), "service " + service);
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"fate-sub-scte20.ts", "fate-sub-Closedcaption_rollup.m2v"})
    @DisplayName("read the same CEA-608 captions as ffmpeg from FATE's SCTE 20 and MPEG-2 roll-up samples")
    void fate(String name) throws IOException, InterruptedException {
        Oracle.assume(Oracle.Tool.FFMPEG);
        var file = com.github.auties00.smalt.testkit.Conformance.vector(name);
        var expected = ffmpeg(file);
        assertTrue(!expected.isEmpty(), "ffmpeg reads captions");
        var actual = CaptionInspector.video(name.endsWith(".m2v") ? transportStream(file) : file,
                CaptionService.cea608(1));
        // ffmpeg's caption decoder outputs a cue only when a carriage return, an erase or an end of caption commits
        // it, so the caption still on screen when the stream ends is not among its cues; Smalt ends it there
        if (actual.size() == expected.size() + 1 && actual.getLast().start() >= expected.getLast().start()) {
            actual = actual.subList(0, expected.size());
        }
        assertEquals(expected.stream().map(Cue::text).map(CaptionInspector::normalize).toList(),
                actual.stream().map(Cue::text).map(CaptionInspector::normalize).toList(), name);
    }
}

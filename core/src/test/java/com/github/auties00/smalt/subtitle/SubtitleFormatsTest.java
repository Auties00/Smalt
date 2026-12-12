package com.github.auties00.smalt.subtitle;

import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.matroska.MatroskaMuxer;
import com.github.auties00.smalt.container.subtitle.AssDemuxer;
import com.github.auties00.smalt.container.subtitle.AssMuxer;
import com.github.auties00.smalt.container.subtitle.AssScriptType;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.transcode.TranscodeOptions;
import com.github.auties00.smalt.transcode.Transcoder;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.ByteArrayInputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks the SSA, ASS and TTML files end to end: recognition, the registry's demuxers and muxers, round trips of
 * every cue, sources of unknown size, the text encoding options, script versions, and the transcoder writing each
 * file.
 */
@DisplayName("Subtitle file formats")
class SubtitleFormatsTest {
    private static final char BS = (char) 92;

    static final List<SubtitleCue> SEQUENTIAL = List.of(
            SubtitleCue.of(500_000, 2_000_000, "<i>Hello</i> world"),
            SubtitleCue.of(2_000_000, 3_000_000, "Line \u00E9\nsecond line"),
            SubtitleCue.of(5_000_000, 6_250_000, "<b>Bold</b> & <u>under</u>"),
            SubtitleCue.of(9_000_000, 10_000_000, "\u3053\u3093\u306B\u3061\u306F"));

    static byte[] write(List<SubtitleCue> cues, ContainerFormat format) throws IOException, MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        var sink = MediaSink.memory();
        Subtitles.write(cues, SubtitleMarkup.SUBRIP, format, sink);
        return sink.toByteArray();
    }

    static List<SubtitleCue> read(byte[] file) throws IOException, MediaException, InterruptedException {
        return Subtitles.read(MediaSource.of(file), SubtitleReaderOptions.builder().markup(SubtitleMarkup.SUBRIP).build());
    }

    static List<String> plain(List<SubtitleCue> cues) {
        var result = new ArrayList<String>();
        for (var cue : cues) {
            result.add(Subtitles.plainText(cue.text(), SubtitleMarkup.SUBRIP));
        }
        return result;
    }

    @Nested
    @DisplayName("files")
    class Files {
        @ParameterizedTest(name = "{0}")
        @EnumSource(value = ContainerFormat.class, names = {"ASS", "TTML"})
        @DisplayName("round-trip every cue with its styles")
        void exact(ContainerFormat format) throws IOException, MediaException.Unsupported, MediaException,
                InterruptedException {
            var file = write(SEQUENTIAL, format);
            assertEquals(format, Containers.detect(MediaSource.of(file)).orElseThrow());
            assertEquals(SEQUENTIAL, read(file));
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = ContainerFormat.class, names = {"ASS", "TTML"})
        @DisplayName("read from sources of unknown size, through the registry")
        void sizeless(ContainerFormat format) throws IOException, MediaException, InterruptedException {
            var file = write(SEQUENTIAL, format);
            var sized = read(file);
            var source = MediaSource.of(new ByteArrayInputStream(file), -1);
            assertEquals(sized, Subtitles.read(source, SubtitleReaderOptions.builder().markup(SubtitleMarkup.SUBRIP).build()));
            try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
                assertEquals(format, demuxer.format());
                assertTrue(demuxer.isSeekable());
            }
        }
    }

    @Nested
    @DisplayName("text encodings")
    class Encodings {
        @Test
        @DisplayName("read Windows-1251 and Shift_JIS SubRip files exactly, detected or named")
        void legacy() throws IOException, MediaException, InterruptedException {
            var russian = List.of(SubtitleCue.of(1_000_000, 2_000_000, "\u041F\u0440\u0438\u0432\u0435\u0442, \u043C\u0438\u0440!"),
                    SubtitleCue.of(3_000_000, 4_000_000, "<i>\u0414\u043E \u0441\u0432\u0438\u0434\u0430\u043D\u0438\u044F</i>"));
            var japanese = List.of(SubtitleCue.of(1_000_000, 2_000_000, "\u3053\u3093\u306B\u3061\u306F\u4E16\u754C"),
                    SubtitleCue.of(3_000_000, 4_000_000, "\u3055\u3088\u3046\u306A\u3089"));
            for (var entry : List.of(new Object[]{"windows-1251", russian}, new Object[]{"Shift_JIS", japanese})) {
                var charset = Charset.forName((String) entry[0]);
                @SuppressWarnings("unchecked")
                var cues = (List<SubtitleCue>) entry[1];
                var file = new String(write(cues, ContainerFormat.SUBRIP), StandardCharsets.UTF_8).getBytes(charset);
                var options = SubtitleReaderOptions.builder().markup(SubtitleMarkup.SUBRIP).charset(charset).build();
                assertEquals(cues, Subtitles.read(MediaSource.of(file), options), charset.name());
                assertEquals(cues, read(file), charset.name() + " detected");
            }
        }
    }

    @Nested
    @DisplayName("script versions")
    class Versions {
        private static final String SSA = """
                [Script Info]
                ScriptType: v4.00

                [V4 Styles]
                Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, TertiaryColour, BackColour, Bold, \
                Italic, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, AlphaLevel, Encoding
                Style: Default,Arial,20,16777215,255,0,0,0,0,1,2,0,6,10,10,10,0,0

                [Events]
                Format: Marked, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
                Dialogue: Marked=0,0:00:01.00,0:00:02.00,Default,,0000,0000,0000,,top line
                """;

        @Test
        @DisplayName("write SSA scripts as SSA, convert them on request and carry them in Matroska as S_TEXT/SSA")
        void ssa() throws IOException, MediaException, MediaException.Unsupported, MediaException.Malformed,
                InterruptedException {
            var file = SSA.getBytes(StandardCharsets.UTF_8);
            var demuxer = new AssDemuxer(MediaSource.of(file));
            var track = demuxer.tracks().getFirst();
            var packets = new ArrayList<Packet>();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                packets.add(packet);
            }
            assertEquals("0,0,Default,,0000,0000,0000,,top line", new String(packets.getFirst().data(), StandardCharsets.UTF_8));
            var same = MediaSink.memory();
            try (var muxer = Containers.openMuxer(ContainerFormat.ASS, same)) {
                muxer.addTrack(track);
                for (var element : packets) {
                    muxer.writePacket(element);
                }
                muxer.finish();
            }
            assertEquals(SSA, new String(same.toByteArray(), StandardCharsets.UTF_8));
            var upgraded = MediaSink.memory();
            try (var muxer = new AssMuxer(upgraded, AssScriptType.V4_PLUS)) {
                muxer.addTrack(track);
                for (var element : packets) {
                    muxer.writePacket(element);
                }
                muxer.finish();
            }
            var ass = new String(upgraded.toByteArray(), StandardCharsets.UTF_8);
            assertTrue(ass.contains("ScriptType: v4.00+"), ass);
            assertTrue(ass.contains("Style: Default,Arial,20,&H00FFFFFF,&H000000FF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,"
                    + "1,2,0,8,10,10,10,0"), ass);
            assertTrue(ass.contains("Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0000,0000,0000,,top line"), ass);
            var cue = Subtitles.read(MediaSource.of(upgraded.toByteArray()), SubtitleReaderOptions.builder()
                    .markup(SubtitleMarkup.SUBRIP).build()).getFirst();
            assertEquals("{" + BS + "an8}top line", cue.text());
            var mkv = MediaSink.memory();
            try (var muxer = new MatroskaMuxer(mkv)) {
                muxer.addTrack(track);
                for (var element : packets) {
                    muxer.writePacket(element);
                }
                muxer.finish();
            }
            assertTrue(new String(mkv.toByteArray(), StandardCharsets.ISO_8859_1).contains("S_TEXT/SSA"));
            try (var back = Containers.openDemuxer(MediaSource.of(mkv.toByteArray()))) {
                assertEquals(SSA.replace("Dialogue: Marked=0,0:00:01.00,0:00:02.00,Default,,0000,0000,0000,,top line\n", ""),
                        new String(back.tracks().getFirst().codecConfig().orElseThrow(), StandardCharsets.UTF_8));
            }
        }
    }

    @Nested
    @DisplayName("transcoding")
    class Transcoding {
        @ParameterizedTest(name = "{0}")
        @EnumSource(value = OutputContainer.class, names = {"ASS", "SSA", "TTML"})
        @DisplayName("writes each subtitle file from a SubRip file")
        void fromSubRip(OutputContainer container) throws Exception {
            var sink = MediaSink.memory();
            Transcoder.transcode(MediaSource.of(write(SEQUENTIAL, ContainerFormat.SUBRIP)), sink, TranscodeOptions.of(container));
            var cues = read(sink.toByteArray());
            assertEquals(plain(SEQUENTIAL), plain(cues), container.name());
            assertEquals(container.format(), Containers.detect(MediaSource.of(sink.toByteArray())).orElseThrow());
        }

        @Test
        @DisplayName("carries a TTML file into MP4 as an stpp document and converts its styles to 3GPP text")
        void ttmlToMp4() throws Exception {
            var ttml = write(SEQUENTIAL, ContainerFormat.TTML);
            var sink = MediaSink.memory();
            Transcoder.transcode(MediaSource.of(ttml), sink, TranscodeOptions.of(OutputContainer.MP4));
            try (var demuxer = Containers.openDemuxer(MediaSource.of(sink.toByteArray()))) {
                assertEquals(Codec.TTML, demuxer.tracks().getFirst().codec());
                assertTrue(java.util.Arrays.equals(ttml, demuxer.read().data()));
            }
            assertEquals(SEQUENTIAL, read(sink.toByteArray()));
            var trimmed = MediaSink.memory();
            Transcoder.transcode(MediaSource.of(ttml), trimmed, TranscodeOptions.of(OutputContainer.MP4).toBuilder()
                    .start(1_000_000).build());
            try (var demuxer = Containers.openDemuxer(MediaSource.of(trimmed.toByteArray()))) {
                assertEquals(Codec.MOV_TEXT, demuxer.tracks().getFirst().codec());
            }
            var cues = read(trimmed.toByteArray());
            assertEquals(SubtitleCue.of(0, 1_000_000, "<i>Hello</i> world"), cues.getFirst());
        }

        @Test
        @DisplayName("gives the 3GPP text of an ASS track the look of its styles")
        void assStyles() throws Exception {
            var script = """
                    [Script Info]
                    ScriptType: v4.00+

                    [V4+ Styles]
                    Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, \
                    Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, \
                    Alignment, MarginL, MarginR, MarginV, Encoding
                    Style: Thought,Arial,20,&H00FFFFFF,&H000000FF,&H00000000,&H00000000,0,-1,0,0,100,100,0,0,1,2,0,2,10,10,10,1

                    [Events]
                    Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
                    Dialogue: 0,0:00:01.00,0:00:02.00,Thought,,0,0,0,,in my head
                    """;
            var sink = MediaSink.memory();
            Transcoder.transcode(MediaSource.of(script.getBytes(StandardCharsets.UTF_8)), sink,
                    TranscodeOptions.of(OutputContainer.MP4));
            try (var demuxer = Containers.openDemuxer(MediaSource.of(sink.toByteArray()))) {
                assertEquals(Codec.MOV_TEXT, demuxer.tracks().getFirst().codec());
            }
            assertEquals(List.of(SubtitleCue.of(1_000_000, 2_000_000, "<i>in my head</i>")), read(sink.toByteArray()));
        }
    }

    @Nested
    @DisplayName("third-party files")
    class ThirdParty {
        /** One cue: its times in milliseconds and its text without markup. */
        record Cue(long start, long end, String text) {
        }

        /** Removes the markup ffmpeg's SubRip writer and ours leave in a cue, and normalizes the spaces. */
        static String normalize(String text) {
            // ffmpeg's SubRip writer escapes a brace after an empty override block and writes ASS hard spaces
            var unescaped = text.replace("\\{{}", "{").replace("\\{", "{").replace("\\h", " ");
            // only tags: the text of FATE's capability tester keeps "2<3,5>1,4<6" between its <u> tags
            var plain = unescaped.replaceAll("</?[A-Za-z][^<>]*>", "").replaceAll("\\{\\\\[^}]*}", "").replace(' ', ' ')
                    .replaceAll("[ \\t]+", " ").replaceAll(" *\\n *", "\n").strip();
            return java.text.Normalizer.normalize(plain, java.text.Normalizer.Form.NFC);
        }

        /** Removes every override block, for the formats whose braces are always override blocks. */
        static String overrides(String text) {
            return text.replaceAll("\\{[^}]*}", "").strip();
        }

        static List<Cue> ffmpeg(java.nio.file.Path file, String charset) throws IOException {
            var arguments = new ArrayList<String>(List.of("-v", "error"));
            if (charset != null) {
                arguments.addAll(List.of("-sub_charenc", charset));
            }
            arguments.addAll(List.of("-i", file.toString(), "-map", "0:s:0", "-f", "srt", "-"));
            var srt = new String(com.github.auties00.smalt.testkit.Oracle.run(
                    com.github.auties00.smalt.testkit.Oracle.Tool.FFMPEG, java.time.Duration.ofMinutes(1), arguments),
                    StandardCharsets.UTF_8).replace("\r", "");
            var cues = new ArrayList<Cue>();
            // a cue starts at a counter line followed by a timing line: the text of a cue holds a blank line where
            // the source forces an empty line (\N at the start of a line)
            var all = srt.split("\n", -1);
            var starts = new ArrayList<Integer>();
            for (var line = 0; line + 1 < all.length; line++) {
                if (all[line].strip().matches("\\d+") && all[line + 1].contains("-->")
                        && (line == 0 || all[line - 1].isBlank())) {
                    starts.add(line);
                }
            }
            for (var cue = 0; cue < starts.size(); cue++) {
                var from = starts.get(cue);
                var to = cue + 1 < starts.size() ? starts.get(cue + 1) : all.length;
                var lines = String.join("\n", java.util.Arrays.copyOfRange(all, from, to)).strip().split("\n");
                var times = lines[1].split("-->");
                var text = String.join("\n", java.util.Arrays.copyOfRange(lines, 2, lines.length));
                var normalized = normalize(text);
                if (!normalized.isEmpty()) {
                    cues.add(new Cue(millis(times[0]), millis(times[1]), normalized));
                }
            }
            return cues;
        }

        static long millis(String time) {
            var parts = time.strip().split("[:,]");
            return ((Long.parseLong(parts[0]) * 60 + Long.parseLong(parts[1])) * 60 + Long.parseLong(parts[2])) * 1000
                    + Long.parseLong(parts[3]);
        }

        static List<Cue> ours(java.nio.file.Path file, java.nio.charset.Charset charset) throws IOException,
                MediaException, InterruptedException {
            var options = SubtitleReaderOptions.builder().markup(SubtitleMarkup.SUBRIP);
            if (charset != null) {
                options.charset(charset);
            }
            var cues = new ArrayList<Cue>();
            for (var cue : Subtitles.read(MediaSource.of(file), options.build())) {
                var text = normalize(Subtitles.plainText(cue.text(), SubtitleMarkup.SUBRIP));
                if (!text.isEmpty()) {
                    cues.add(new Cue(cue.startMicros() / 1000, cue.endMicros() / 1000, text));
                }
            }
            return cues;
        }

        static void assertSameCues(List<Cue> expected, List<Cue> actual, long toleranceMillis, String name) {
            assertTrue(!expected.isEmpty(), name + ": ffmpeg reads no cue");
            assertEquals(expected.size(), actual.size(), name + ": " + actual);
            var assSyntax = name.endsWith(".ass") || name.endsWith(".ssa");
            for (var index = 0; index < expected.size(); index++) {
                var want = expected.get(index);
                var got = actual.get(index);
                assertEquals(assSyntax ? overrides(want.text()) : want.text(),
                        assSyntax ? overrides(got.text()) : got.text(), name + " cue " + index);
                assertEquals(want.start(), got.start(), toleranceMillis, name + " cue " + index + " start");
                if (want.end() > 1_000_000_000L || want.end() < want.start()) {
                    // ffmpeg leaves the end of a last cue without one, or of one ending before its start, unbounded
                    assertTrue(got.end() >= got.start(), name + " cue " + index + " end");
                } else {
                    assertEquals(want.end(), got.end(), toleranceMillis, name + " cue " + index + " end");
                }
            }
        }

        @ParameterizedTest(name = "{0}")
        @CsvSource({"fate-sub-SubRip_capability_tester.srt, 0", "fate-sub-WebVTT_capability_tester.vtt, 0",
                "fate-sub-WebVTT_extended_tester.vtt, 0", "fate-sub-WebVTT_timestamp_map.vtt, 0",
                "fate-sub-a9-misc.ssa, 0", "fate-sub-1ededcbd7b.ass, 0"})
        @DisplayName("read FATE's capability testers to the cues ffmpeg reads")
        void fate(String name, long tolerance) throws IOException, MediaException, InterruptedException {
            var file = com.github.auties00.smalt.testkit.Conformance.vector(name);
            assertSameCues(ffmpeg(file, null), ours(file, null), tolerance, name);
        }

        @ParameterizedTest(name = "{0}")
        @CsvSource({"blender-TOS-JP.srt, ''", "blender-TOS-ru.srt, ''", "blender-sintel_vi.srt, ''",
                "blender-TOS-en.srt, ''", "blender-sintel_ml.srt, ''", "blender-TOS-HE.srt, ''",
                "blender-sintel_ko.srt, ''", "blender-sintel_cn.srt, ''", "blender-sintel_fa.srt, ''",
                "blender-sintel_swe.srt, windows-1252", "blender-sintel_ar.srt, windows-1256",
                "blender-sintel_bg.srt, windows-1251", "blender-sintel_chs.srt, GBK", "blender-sintel_th.srt, x-windows-874",
                "blender-sintel_hu.srt, windows-1250", "blender-sintel_he.srt, windows-1255",
                "blender-sintel_lv.srt, windows-1257"})
        @DisplayName("read the Blender films' SubRip files, UTF-8, UTF-16 and legacy code pages, as ffmpeg does")
        void blender(String name, String charset) throws IOException, MediaException, InterruptedException {
            var file = com.github.auties00.smalt.testkit.Conformance.vector(name);
            var decoded = charset.isEmpty() ? null : java.nio.charset.Charset.forName(charset);
            var iconv = charset.isEmpty() ? null : switch (charset) {
                case "x-windows-874" -> "CP874";
                default -> charset.replace("windows-", "CP");
            };
            assertSameCues(ffmpeg(file, iconv), ours(file, decoded), 0, name);
        }
    }
}

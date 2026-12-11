package com.github.auties00.smalt.container.subtitle;

import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.container.Muxer;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.StandardTag;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Throwing;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Covers the tags the SSA/ASS and TTML muxers store: the descriptive {@code [Script Info]} fields of the SubStation
 * Alpha v4.00+ Script Format and the {@code ttm:title}, {@code ttm:desc} and {@code ttm:copyright} elements of TTML 1
 * section 12.1, read back by Smalt's demuxers, with the rest of the file unchanged; ffmpeg, which reads ASS scripts,
 * converts a tagged script with the same events as the untagged one.
 */
@DisplayName("subtitle muxer tags")
class SubtitleMuxerTagsTest {
    static final String SCRIPT = """
            [Script Info]
            ; a comment line
            Title: Old Title
            ScriptType: v4.00+
            Original Script: Old Author
            PlayResX: 384
            PlayResY: 288
            Title: Duplicate Title

            [V4+ Styles]
            Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, \
            Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, \
            MarginR, MarginV, Encoding
            Style: Default,Arial,20,&H00FFFFFF,&H000000FF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,2,2,2,10,10,10,1

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:01.00,0:00:02.50,Default,,0,0,0,,First line
            Dialogue: 0,0:00:03.00,0:00:04.00,Default,,0,0,0,,Second line
            """;

    /** Demuxes a file and writes it again through a muxer given the tags. */
    static byte[] remux(Demuxer demuxer, Throwing.Function<MediaSink, Muxer> factory, MediaTags tags)
            throws Exception {
        var sink = MediaSink.memory();
        try (demuxer; var muxer = factory.apply(sink)) {
            muxer.addTrack(demuxer.tracks().getFirst());
            assertTrue(muxer.supportsTags());
            muxer.setTags(tags);
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                muxer.writePacket(packet);
            }
            muxer.finish();
        }
        return sink.toByteArray();
    }

    static Map<String, String> metadata(Demuxer demuxer) {
        try (demuxer) {
            return demuxer.metadata();
        }
    }

    @Nested
    @DisplayName("SSA and ASS")
    class Ass {
        @Test
        @DisplayName("replaces the descriptive Script Info fields and keeps the other lines")
        void replaces() throws Exception {
            var tags = MediaTags.builder().set(StandardTag.TITLE, "New Title").set("Update Details", "retimed")
                    .set(StandardTag.ARTIST, "not stored").build();
            var script = new String(remux(new AssDemuxer(MediaSource.of(SCRIPT.getBytes(StandardCharsets.UTF_8))),
                    AssMuxer::new, tags), StandardCharsets.UTF_8);
            assertTrue(script.startsWith("[Script Info]\n; a comment line\nUpdate Details: retimed\nTitle: New Title\n"
                    + "ScriptType: v4.00+\nPlayResX: 384\nPlayResY: 288\n"), script);
            assertFalse(script.contains("Old Author"), "a field without a tag is removed");
            assertFalse(script.contains("Duplicate Title"));
            assertTrue(script.contains("Dialogue: 0,0:00:03.00,0:00:04.00,Default,,0,0,0,,Second line"));
            var read = metadata(new AssDemuxer(MediaSource.of(script.getBytes(StandardCharsets.UTF_8))));
            assertEquals(Map.of("title", "New Title", "Update Details", "retimed"), read);
        }

        @Test
        @DisplayName("reads every descriptive field and writes them back unchanged")
        void roundTrip() throws Exception {
            var read = metadata(new AssDemuxer(MediaSource.of(SCRIPT.getBytes(StandardCharsets.UTF_8))));
            assertEquals(Map.of("title", "Old Title", "Original Script", "Old Author"), read);
            var tags = MediaTags.builder();
            for (var element : read.entrySet()) {
                tags.add(element.getKey(), element.getValue());
            }
            var script = remux(new AssDemuxer(MediaSource.of(SCRIPT.getBytes(StandardCharsets.UTF_8))), AssMuxer::new,
                    tags.build());
            assertEquals(read, metadata(new AssDemuxer(MediaSource.of(script))));
        }

        @Test
        @DisplayName("ffmpeg converts the tagged script to the same subtitles as the untagged one")
        void ffmpegReads(@TempDir Path directory) throws Exception {
            Oracle.assume(Oracle.Tool.FFMPEG);
            var tagged = remux(new AssDemuxer(MediaSource.of(SCRIPT.getBytes(StandardCharsets.UTF_8))), AssMuxer::new,
                    MediaTags.builder().set(StandardTag.TITLE, "Tagged").build());
            var original = directory.resolve("original.ass");
            var edited = directory.resolve("edited.ass");
            Files.write(original, SCRIPT.getBytes(StandardCharsets.UTF_8));
            Files.write(edited, tagged);
            assertEquals(srt(original), srt(edited));
        }

        static String srt(Path file) throws IOException {
            return new String(Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), List.of("-v", "error", "-i",
                    file.toString(), "-f", "srt", "-")), StandardCharsets.UTF_8);
        }
    }

    @Nested
    @DisplayName("TTML")
    class Ttml {
        static final String DOCUMENT = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<tt xmlns=\"http://www.w3.org/ns/ttml\" xmlns:ttm=\"http://www.w3.org/ns/ttml#metadata\">\n"
                + "  <head>\n    <metadata><ttm:title>Old</ttm:title><ttm:agent xml:id=\"a\" type=\"person\"/>"
                + "</metadata>\n    <ttm:copyright>Old Copyright</ttm:copyright>\n  </head>\n"
                + "  <body><div><p begin=\"0s\" end=\"1s\">line</p></div></body>\n</tt>\n";

        static byte[] mux(String document, MediaTags tags) throws Exception {
            return remux(new TtmlDemuxer(MediaSource.of(document.getBytes(StandardCharsets.UTF_8))), TtmlMuxer::new,
                    tags);
        }

        static final MediaTags TAGS = MediaTags.builder().set(StandardTag.TITLE, "New <Title> & more")
                .set(StandardTag.DESCRIPTION, "A description").build();

        @Test
        @DisplayName("replaces the head metadata and keeps the rest of the document byte for byte")
        void replaces() throws Exception {
            var written = new String(mux(DOCUMENT, TAGS), StandardCharsets.UTF_8);
            var expected = DOCUMENT.replace("<head>\n    <metadata><ttm:title>Old</ttm:title>",
                            "<head><metadata xmlns:ttm=\"http://www.w3.org/ns/ttml#metadata\"><ttm:title>New &lt;Title&gt;"
                                    + " &amp; more</ttm:title><ttm:desc>A description</ttm:desc></metadata>\n    <metadata>")
                    .replace("<ttm:copyright>Old Copyright</ttm:copyright>", "");
            assertEquals(expected, written);
            var read = metadata(new TtmlDemuxer(MediaSource.of(written.getBytes(StandardCharsets.UTF_8))));
            assertEquals(Map.of("title", "New <Title> & more", "description", "A description"), read);
        }

        @Test
        @DisplayName("reads the title, description and copyright, and adds a head where there is none or it is empty")
        void heads() throws Exception {
            var read = metadata(new TtmlDemuxer(MediaSource.of(DOCUMENT.getBytes(StandardCharsets.UTF_8))));
            assertEquals(Map.of("title", "Old", "copyright", "Old Copyright"), read);
            var copyright = MediaTags.builder().set(StandardTag.COPYRIGHT, "© 2026").build();
            for (var document : List.of(
                    "<tt:tt xmlns:tt=\"http://www.w3.org/ns/ttml\"><tt:body><tt:div><tt:p begin=\"0s\" end=\"1s\">x"
                            + "</tt:p></tt:div></tt:body></tt:tt>",
                    "<tt xmlns=\"http://www.w3.org/ns/ttml\"><head /><body><div><p begin=\"0s\" end=\"1s\">x</p></div>"
                            + "</body></tt>")) {
                var written = mux(document, copyright);
                assertEquals(Map.of("copyright", "© 2026"), metadata(new TtmlDemuxer(MediaSource.of(written))),
                        new String(written, StandardCharsets.UTF_8));
            }
        }

        @Test
        @DisplayName("writes a UTF-16 document as UTF-8, naming that encoding")
        void encoding() throws Exception {
            var document = "<?xml version=\"1.0\" encoding=\"UTF-16\"?><tt xmlns=\"http://www.w3.org/ns/ttml\">"
                    + "<body><div><p begin=\"0s\" end=\"1s\">è</p></div></body></tt>";
            var sink = remux(new TtmlDemuxer(MediaSource.of(document.getBytes(StandardCharsets.UTF_16))),
                    TtmlMuxer::new, TAGS);
            var written = new String(sink, StandardCharsets.UTF_8);
            assertTrue(written.startsWith("<?xml version=\"1.0\" encoding=\"UTF-8\"?><tt"), written);
            assertTrue(written.contains("è</p>"));
            assertEquals("New <Title> & more", metadata(new TtmlDemuxer(MediaSource.of(sink))).get("title"));
        }
    }
}

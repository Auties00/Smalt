package com.github.auties00.smalt.container.subtitle;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.StandardTag;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the edges of the subtitle file demuxers and muxers: the media types of the fonts an ASS script embeds, scripts
 * without events or with blank descriptive fields, packets without timestamps or with times that overflow the
 * microsecond range, tags set too late, ASS blocks without a read order, the cue merging window of the TTML muxer,
 * blank SubRip packets and seeks onto a cue of no duration.
 */
@DisplayName("subtitle file edge cases")
class SubtitleFileEdgeCasesTest {
    private static final Rational MILLIS = Rational.timeBaseOf(1000);

    /** A time base in which the largest packet times overflow the microsecond range. */
    private static final Rational KILOSECONDS = new Rational(1000, 1);

    private static final String HEADER = """
            [Script Info]
            ScriptType: v4.00+
            Original Script:\s\s\s

            [V4+ Styles]
            Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, \
            Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, \
            MarginR, MarginV, Encoding
            Style: Default,Arial,20,&H00FFFFFF,&H000000FF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,2,2,2,10,10,10,1

            """;

    /** Encodes bytes as the SSA v4.00+ specification's Appendix B does. */
    static String uuencode(byte[] data) {
        var text = new StringBuilder();
        for (var index = 0; index < data.length; index += 3) {
            var count = Math.min(3, data.length - index);
            var group = 0;
            for (var offset = 0; offset < 3; offset++) {
                group = group << 8 | (offset < count ? data[index + offset] & 0xFF : 0);
            }
            for (var offset = 0; offset < count + 1; offset++) {
                text.append((char) ((group >>> 18 - 6 * offset & 0x3F) + 33));
            }
        }
        return text.toString();
    }

    static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    static String finish(MuxerRun run) throws Exception {
        var sink = MediaSink.memory();
        try (var muxer = run.muxer(sink)) {
            run.accept(muxer);
            muxer.finish();
        }
        return new String(sink.toByteArray(), StandardCharsets.UTF_8);
    }

    interface MuxerRun {
        com.github.auties00.smalt.container.Muxer muxer(MediaSink sink) throws Exception;

        void accept(com.github.auties00.smalt.container.Muxer muxer) throws Exception;
    }

    @Nested
    @DisplayName("ASS demuxer")
    class Demuxer {
        @Test
        @DisplayName("types embedded fonts by their extension, case ignored, and skips nameless ones")
        void fontTypes() throws Exception {
            var data = uuencode(new byte[]{1, 2, 3, 4, 5});
            var fonts = new StringBuilder("[Fonts]\n");
            for (var name : List.of("a_0.TTF", "b_0.otf", "c_0.ttc", "d_0.woff", "e_0.WOFF2", "f_0.bin", "noextension")) {
                fonts.append("fontname: ").append(name).append('\n').append(data).append('\n');
            }
            fonts.append("fontname:\n").append(data).append('\n');
            var script = HEADER + fonts + "\n[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, "
                    + "MarginV, Effect, Text\nDialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,x\n";
            try (var demuxer = new AssDemuxer(MediaSource.of(bytes(script)))) {
                var attachments = demuxer.attachments();
                assertEquals(List.of("font/ttf", "font/otf", "font/collection", "font/woff", "font/woff2",
                        "application/octet-stream", "application/octet-stream"),
                        attachments.stream().map(attachment -> attachment.mediaType()).toList());
                for (var attachment : attachments) {
                    assertArrayEquals(new byte[]{1, 2, 3, 4, 5}, attachment.data());
                }
            }
        }

        @Test
        @DisplayName("reads a script without events as an empty track and drops blank descriptive fields")
        void noEvents() throws Exception {
            try (var demuxer = new AssDemuxer(MediaSource.of(bytes(HEADER)))) {
                assertEquals(0, demuxer.tracks().getFirst().duration());
                assertEquals(0, demuxer.durationMicros());
                assertEquals(Map.of(), demuxer.metadata(), "a blank Original Script is not a tag");
                assertEquals(null, demuxer.read());
            }
        }

        @Test
        @DisplayName("rejects a file that does not start with [Script Info]")
        void signature() {
            assertThrows(MediaException.Malformed.class,
                    () -> new AssDemuxer(MediaSource.of(bytes("[Events]\nDialogue: 0,0:00:01.00,0:00:02.00,,x\n"))));
        }

        @Test
        @DisplayName("seeks onto a cue that has no duration")
        void seekZeroLength() throws Exception {
            var srt = "1\n00:00:01,000 --> 00:00:01,000\nflash\n\n2\n00:00:02,000 --> 00:00:03,000\nnext\n";
            try (var demuxer = new SubRipDemuxer(MediaSource.of(bytes(srt)))) {
                demuxer.seek(1_000_000);
                var packet = demuxer.read();
                assertEquals("flash", new String(packet.data(), StandardCharsets.UTF_8).strip());
                demuxer.seek(1_000_001);
                assertEquals("next", new String(demuxer.read().data(), StandardCharsets.UTF_8).strip());
            }
        }
    }

    @Nested
    @DisplayName("ASS muxer")
    class Ass {
        static DataTrack track(Rational timeBase) {
            return DataTrack.builder().id(1).codec(Codec.ASS).timeBase(timeBase).codecConfig(bytes(HEADER)).build();
        }

        @Test
        @DisplayName("places a packet without timestamps at zero, saturates overflowing times and trims trailing"
                + " line feeds")
        void times() throws Exception {
            var script = finish(new MuxerRun() {
                @Override
                public com.github.auties00.smalt.container.Muxer muxer(MediaSink sink) {
                    return new AssMuxer(sink);
                }

                @Override
                public void accept(com.github.auties00.smalt.container.Muxer muxer) throws Exception {
                    muxer.addTrack(track(KILOSECONDS));
                    muxer.writePacket(new Packet(1, bytes("0,0,Default,,0,0,0,,untimed\n\n"), Packet.NO_TIMESTAMP,
                            Packet.NO_TIMESTAMP, 1, true));
                    muxer.writePacket(new Packet(1, bytes("1,0,Default,,0,0,0,,before"), -(1L << 50), -(1L << 50), 1,
                            true));
                }
            });
            assertTrue(script.contains("Dialogue: 0,0:00:00.00,0:16:40.00,Default,,0,0,0,,untimed\n"), script);
            assertFalse(script.contains("untimed\n\n"), script);
            assertTrue(script.contains("Dialogue: 0,0:00:00.00,0:16:40.00,Default,,0,0,0,,before\n"), script);
        }

        @Test
        @DisplayName("saturates the end of an event whose duration overflows")
        void longDuration() throws Exception {
            var script = finish(new MuxerRun() {
                @Override
                public com.github.auties00.smalt.container.Muxer muxer(MediaSink sink) {
                    return new AssMuxer(sink);
                }

                @Override
                public void accept(com.github.auties00.smalt.container.Muxer muxer) throws Exception {
                    muxer.addTrack(track(KILOSECONDS));
                    muxer.writePacket(new Packet(1, bytes("0,0,Default,,0,0,0,,long"), 1, 1, 1L << 50, true));
                }
            });
            var line = script.lines().filter(text -> text.startsWith("Dialogue:")).findFirst().orElseThrow();
            assertTrue(line.startsWith("Dialogue: 0,0:16:40.00,"), line);
            assertTrue(line.endsWith(",Default,,0,0,0,,long"), line);
        }

        @Test
        @DisplayName("writes events with a read order in that order, then those without one in packet order")
        void readOrder() throws Exception {
            var script = finish(new MuxerRun() {
                @Override
                public com.github.auties00.smalt.container.Muxer muxer(MediaSink sink) {
                    return new AssMuxer(sink);
                }

                @Override
                public void accept(com.github.auties00.smalt.container.Muxer muxer) throws Exception {
                    muxer.addTrack(track(MILLIS));
                    muxer.writePacket(new Packet(1, bytes("x,0,Default,,0,0,0,,unordered"), 0, 0, 1000, true));
                    muxer.writePacket(new Packet(1, bytes("5,0,Default,,0,0,0,,fifth"), 1000, 1000, 1000, true));
                    muxer.writePacket(new Packet(1, bytes("2,0,Default,,0,0,0,,second"), 2000, 2000, 1000, true));
                }
            });
            var events = script.lines().filter(text -> text.startsWith("Dialogue:"))
                    .map(text -> text.substring(text.lastIndexOf(',') + 1)).toList();
            assertEquals(List.of("second", "fifth", "unordered"), events);
        }

        @Test
        @DisplayName("refuses tags after the first packet and after finish")
        void lateTags() throws Exception {
            var tags = MediaTags.builder().set(StandardTag.TITLE, "late").build();
            try (var muxer = new AssMuxer(MediaSink.memory())) {
                muxer.addTrack(track(MILLIS));
                muxer.writePacket(new Packet(1, bytes("0,0,Default,,0,0,0,,x"), 0, 0, 1000, true));
                assertThrows(IllegalStateException.class, () -> muxer.setTags(tags));
                muxer.finish();
                assertThrows(IllegalStateException.class, () -> muxer.setTags(tags));
            }
            try (var muxer = new AssMuxer(MediaSink.memory())) {
                muxer.addTrack(track(MILLIS));
                muxer.finish();
                assertThrows(IllegalStateException.class, () -> muxer.setTags(tags));
            }
        }

        @Test
        @DisplayName("ignores a blank title and blank fields, and matches field names case-insensitively")
        void blankTags() throws Exception {
            var tags = MediaTags.builder().set(StandardTag.TITLE, "  ").set("original timing", "Timer")
                    .set("Update Details", " ").set("Original Script", "").build();
            var script = finish(new MuxerRun() {
                @Override
                public com.github.auties00.smalt.container.Muxer muxer(MediaSink sink) throws Exception {
                    var muxer = new AssMuxer(sink);
                    muxer.addTrack(track(MILLIS));
                    muxer.setTags(tags);
                    return muxer;
                }

                @Override
                public void accept(com.github.auties00.smalt.container.Muxer muxer) {
                }
            });
            assertTrue(script.contains("Original Timing: Timer\n"), script);
            assertFalse(script.contains("Title:"), script);
            assertFalse(script.contains("Update Details"), script);
            assertFalse(script.contains("Original Script"), script);
        }
    }

    @Nested
    @DisplayName("TTML muxer")
    class Ttml {
        static DataTrack track(Rational timeBase) {
            return DataTrack.builder().id(1).codec(Codec.TTML).timeBase(timeBase).build();
        }

        static byte[] document(int first, int count, String prefix) {
            var text = new StringBuilder("<tt xmlns=\"http://www.w3.org/ns/ttml\"><body><div>");
            for (var index = first; index < first + count; index++) {
                text.append("<p begin=\"").append(index).append("s\" end=\"").append(index + 1).append("s\">")
                        .append(prefix).append(index).append("</p>");
            }
            return bytes(text.append("</div></body></tt>").toString());
        }

        @Test
        @DisplayName("joins a cue only with one of the last 16 it wrote")
        void mergeWindow() throws Exception {
            var document = finish(new MuxerRun() {
                @Override
                public com.github.auties00.smalt.container.Muxer muxer(MediaSink sink) {
                    return new TtmlMuxer(sink);
                }

                @Override
                public void accept(com.github.auties00.smalt.container.Muxer muxer) throws Exception {
                    muxer.addTrack(track(MILLIS));
                    muxer.writePacket(new Packet(1, document(0, 20, "line "), 0, 0, 20_000, true));
                    // the same text again right after the end of the first cue of the second document: joined
                    muxer.writePacket(new Packet(1, bytes("<tt xmlns=\"http://www.w3.org/ns/ttml\"><body><div>"
                            + "<p begin=\"20s\" end=\"21s\">line 19</p><p begin=\"21s\" end=\"22s\">line 20</p>"
                            + "</div></body></tt>"), 20_000, 20_000, 2_000, true));
                }
            });
            assertEquals(21, document.split("<p ", -1).length - 1, document);
            assertTrue(document.contains(">line 19</p>"), document);
            assertTrue(document.contains(">line 20</p>"), document);
            assertEquals(1, document.split(">line 19<", -1).length - 1, "the repeated cue is joined: " + document);
            assertTrue(document.contains("<p begin=\"00:00:19.000\" end=\"00:00:21.000\""), document);
        }

        @Test
        @DisplayName("places a document without timestamps at zero and saturates overflowing times")
        void times() throws Exception {
            var document = finish(new MuxerRun() {
                @Override
                public com.github.auties00.smalt.container.Muxer muxer(MediaSink sink) {
                    return new TtmlMuxer(sink);
                }

                @Override
                public void accept(com.github.auties00.smalt.container.Muxer muxer) throws Exception {
                    muxer.addTrack(track(KILOSECONDS));
                    muxer.writePacket(new Packet(1, document(0, 1, "a"), Packet.NO_TIMESTAMP, Packet.NO_TIMESTAMP, 0,
                            true));
                    muxer.writePacket(new Packet(1, document(1, 1, "b"), -(1L << 50), -(1L << 50), 0, true));
                    muxer.writePacket(new Packet(1, document(2, 1, "c"), 1L << 50, 1L << 50, 0, true));
                }
            });
            assertTrue(document.contains(">a0</p>"), document);
            assertTrue(document.contains(">b1</p>"), document);
            assertFalse(document.contains(">c2</p>"), "a document that starts past the end of time shows nothing");
        }

        @Test
        @DisplayName("refuses tags after the first packet and after finish")
        void lateTags() throws Exception {
            var tags = MediaTags.builder().set(StandardTag.TITLE, "late").build();
            try (var muxer = new TtmlMuxer(MediaSink.memory())) {
                muxer.addTrack(track(MILLIS));
                muxer.writePacket(new Packet(1, document(0, 1, "x"), 0, 0, 1000, true));
                assertThrows(IllegalStateException.class, () -> muxer.setTags(tags));
            }
            try (var muxer = new TtmlMuxer(MediaSink.memory())) {
                muxer.addTrack(track(MILLIS));
                muxer.finish();
                assertThrows(IllegalStateException.class, () -> muxer.setTags(tags));
            }
        }
    }

    @Nested
    @DisplayName("SubRip muxer")
    class SubRip {
        @Test
        @DisplayName("skips a blank packet and closes a cue of unknown duration at the next one")
        void blankAndOpen() throws Exception {
            var file = finish(new MuxerRun() {
                @Override
                public com.github.auties00.smalt.container.Muxer muxer(MediaSink sink) {
                    return new SubRipMuxer(sink);
                }

                @Override
                public void accept(com.github.auties00.smalt.container.Muxer muxer) throws Exception {
                    muxer.addTrack(DataTrack.builder().id(1).codec(Codec.SUBRIP).timeBase(MILLIS).build());
                    muxer.writePacket(new Packet(1, bytes(" \n"), 0, 0, 1000, true));
                    muxer.writePacket(new Packet(1, bytes("open"), 1000, 1000, Packet.UNKNOWN_DURATION, true));
                    muxer.writePacket(new Packet(1, bytes("closed"), 3000, 3000, 1000, true));
                }
            });
            var cues = new ArrayList<String>();
            for (var block : file.replace("\r\n", "\n").split("\n\n")) {
                if (!block.isBlank()) {
                    cues.add(block.strip());
                }
            }
            assertEquals(List.of("1\n00:00:01,000 --> 00:00:03,000\nopen", "2\n00:00:03,000 --> 00:00:04,000\nclosed"),
                    cues);
        }
    }
}

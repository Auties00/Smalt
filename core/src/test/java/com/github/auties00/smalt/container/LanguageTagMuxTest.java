package com.github.auties00.smalt.container;

import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.container.matroska.MatroskaMuxer;
import com.github.auties00.smalt.container.matroska.MatroskaMuxerOptions;
import com.github.auties00.smalt.container.mp4.Mp4Muxer;
import com.github.auties00.smalt.container.mp4.Mp4MuxerOptions;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers BCP 47 language tags (RFC 5646) on tracks: the Matroska {@code LanguageBCP47} element (RFC 9559) and the
 * {@code elng} box of ISO base media files (ISO/IEC 14496-12 clause 8.4.6), written by Smalt and read back by Smalt,
 * mkvinfo and exiftool, and written by mkvmerge and read by Smalt.
 */
@DisplayName("BCP 47 language tags")
class LanguageTagMuxTest {
    static AudioTrack pcm(String language, String tag) {
        return AudioTrack.builder().id(1).codec(Codec.PCM_S16LE).timeBase(Rational.timeBaseOf(8000)).sampleRate(8000)
                .layout(ChannelLayout.MONO).bitsPerSample(16).language(language).languageTag(tag).build();
    }

    static byte[] mux(Track track, Throwing.Function<MediaSink, Muxer> factory) throws Exception {
        var packets = new ArrayList<Packet>();
        for (var index = 0; index < 4; index++) {
            packets.add(new Packet(1, new byte[320], index * 160L, index * 160L, 160, true));
        }
        return MuxSupport.toMemory(List.of(track), packets, factory);
    }

    static boolean contains(byte[] data, byte[] pattern) {
        outer:
        for (var index = 0; index + pattern.length <= data.length; index++) {
            for (var offset = 0; offset < pattern.length; offset++) {
                if (data[index + offset] != pattern[offset]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }

    /**
     * The element ID of {@code LanguageBCP47}.
     */
    static final byte[] LANGUAGE_BCP47 = {0x22, (byte) 0xB5, (byte) 0x9D};

    @Nested
    @DisplayName("tracks")
    class Tracks {
        @Test
        @DisplayName("a tag alone declares the ISO 639-2 code of its language")
        void codeFromTag() {
            var track = pcm(null, "pt-BR");
            assertEquals(Optional.of("por"), track.language());
            assertEquals(Optional.of("pt-BR"), track.languageTag());
            assertEquals(Optional.of("chi"), pcm(null, "zh-Hant-TW").language());
        }

        @Test
        @DisplayName("a code alone reports its shortest tag")
        void tagFromCode() {
            assertEquals(Optional.of("fr"), pcm("fre", null).languageTag());
            assertEquals(Optional.of("tlh"), pcm("tlh", null).languageTag());
            assertEquals(Optional.empty(), pcm(null, null).languageTag());
        }

        @Test
        @DisplayName("a malformed tag is refused")
        void malformed() {
            assertThrows(IllegalArgumentException.class, () -> AudioTrack.builder().languageTag("en_US"));
            assertThrows(IllegalArgumentException.class, () -> AudioTrack.builder().languageTag("toolongsubtag"));
        }

        @Test
        @DisplayName("the tag takes part in equality and survives toBuilder")
        void equality() {
            var tagged = pcm("eng", "en-GB");
            assertFalse(tagged.equals(pcm("eng", null)));
            assertEquals(tagged, tagged.toBuilder().build());
        }
    }

    @Nested
    @DisplayName("Matroska")
    class Matroska {
        @Test
        @DisplayName("writes LanguageBCP47 next to Language, which mkvinfo and Smalt read back")
        void written() throws Exception {
            var output = mux(pcm(null, "en-US"), MatroskaMuxer::new);
            assertTrue(contains(output, LANGUAGE_BCP47));
            var read = MuxSupport.demux(output).tracks().getFirst();
            assertEquals(Optional.of("en-US"), read.languageTag());
            assertEquals(Optional.of("eng"), read.language());
            var path = MuxSupport.save("bcp47-en-US.mka", output);
            Oracle.assume(Oracle.Tool.MKVINFO);
            var info = new String(Oracle.run(Oracle.Tool.MKVINFO, Duration.ofMinutes(1), List.of(path.toString())),
                    StandardCharsets.UTF_8);
            assertTrue(info.contains("Language (IETF BCP 47): en-US"), info);
            assertTrue(info.contains("Language: eng"), info);
        }

        @Test
        @DisplayName("writes no LanguageBCP47 for a bare ISO 639-2 code, nor any in WebM")
        void notWritten() throws Exception {
            assertFalse(contains(mux(pcm("fre", null), MatroskaMuxer::new), LANGUAGE_BCP47));
            var opus = AudioTrack.builder().id(1).codec(Codec.OPUS).timeBase(Rational.timeBaseOf(48_000))
                    .sampleRate(48_000).layout(ChannelLayout.STEREO).languageTag("en-US").build();
            var packets = List.of(new Packet(1, new byte[]{(byte) 0xFC, 0, 0}, 0, 0, 960, true));
            var output = MuxSupport.toMemory(List.of(opus), packets,
                    sink -> new MatroskaMuxer(sink, MatroskaMuxerOptions.webm()));
            assertFalse(contains(output, LANGUAGE_BCP47));
        }

        @Test
        @DisplayName("reads the LanguageBCP47 mkvmerge writes")
        void readsMkvmerge(@TempDir Path directory) throws Exception {
            Oracle.assume(Oracle.Tool.MKVMERGE);
            var source = Fixtures.tone("wav", 440, 8000, 1, 0.2, List.of());
            var output = directory.resolve("pt-BR.mka");
            Oracle.run(Oracle.Tool.MKVMERGE, Duration.ofMinutes(1), List.of("-q", "-o", output.toString(),
                    "--language", "0:pt-BR", source.toString()));
            var read = MuxSupport.demux(Files.readAllBytes(output)).tracks().getFirst();
            assertEquals(Optional.of("pt-BR"), read.languageTag());
            assertEquals(Optional.of("por"), read.language());
        }
    }

    @Nested
    @DisplayName("MP4")
    class Mp4 {
        static final byte[] ELNG = "elng".getBytes(StandardCharsets.US_ASCII);

        @Test
        @DisplayName("writes an elng box after the handler, which exiftool and Smalt read back")
        void written() throws Exception {
            var output = mux(pcm(null, "zh-Hant-TW"), sink -> new Mp4Muxer(sink, Mp4MuxerOptions.mp4()));
            assertTrue(contains(output, ELNG));
            var read = MuxSupport.demux(output).tracks().getFirst();
            assertEquals(Optional.of("zh-Hant-TW"), read.languageTag());
            assertEquals(Optional.of("chi"), read.language());
            var path = MuxSupport.save("bcp47-zh-Hant-TW.mp4", output);
            Oracle.assume("exiftool");
            var info = new String(Oracle.run("exiftool", Duration.ofMinutes(1), new byte[0],
                    List.of("-a", "-G1", "-s", path.toString())), StandardCharsets.UTF_8);
            assertTrue(info.contains("zh-Hant-TW"), info);
        }

        @Test
        @DisplayName("writes no elng box for a bare ISO 639-2 code")
        void notWritten() throws Exception {
            assertFalse(contains(mux(pcm("ger", null), sink -> new Mp4Muxer(sink, Mp4MuxerOptions.mp4())), ELNG));
        }
    }
}

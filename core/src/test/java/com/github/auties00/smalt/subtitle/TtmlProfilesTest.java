package com.github.auties00.smalt.subtitle;

import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.subtitle.TtmlMuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Writes the same cues in every {@link TtmlProfile} and checks what a reader sees.
 *
 * <p>The documents are regression goldens ({@code src/test/resources/subtitle/ttml-profiles}), and imscJS, the IMSC
 * reference implementation, read each golden: {@code ttml-profiles.tsv}, written by
 * {@code tools/testdata/imsc-oracle/styles.js --all}, records the paragraphs, regions, colors, outlines and shadows
 * it shows between its media time events. Each profile must show what the cues say, as far as the profile carries
 * it: the styled runs, the outline (not in EBU-TT-D), the shadow (only in IMSC 1.1), the karaoke syllables appearing
 * as they are sung, and the placements. Smalt's own reader must read the speaker and styles back.
 */
@DisplayName("TTML output profiles")
class TtmlProfilesTest {
    private static final Path GOLDENS = Path.of("src", "test", "resources", "subtitle", "ttml-profiles");

    private static final Path REFERENCE = Path.of("src", "test", "resources", "subtitle", "ttml-profiles.tsv");

    /** The length tolerance, in pixels of a frame 288 high: the cell lengths are written to three decimals. */
    private static final double LENGTH = 0.01;

    private static final List<SubtitleCue> CUES = List.of(
            new SubtitleCue(0, 2_000_000, "{\\b1}Bold{\\b0}, {\\i1}italic{\\i0}, {\\u1}under{\\u0} and {\\s1}struck{\\s0}",
                    "", "0,Default,Alice,0,0,0,"),
            new SubtitleCue(2_000_000, 4_000_000, "{\\an8}{\\c&H0000FF&\\1a&H80&}Half red{\\r} "
                    + "{\\bord1.5\\3c&H00FF00&}outlined {\\xshad2\\yshad1\\4c&H000000&}shadowed", "", ""),
            new SubtitleCue(4_000_000, 7_000_000, "{\\k100}Sing {\\k100}a {\\k100}song", "", ""),
            new SubtitleCue(7_000_000, 9_000_000, "{\\an7\\pos(38.4,28.8)}Top left", "", ""));

    private static byte[] write(TtmlProfile profile) throws IOException, InterruptedException {
        var sink = MediaSink.memory();
        Subtitles.writeTtml(CUES, SubtitleMarkup.ASS, profile, sink);
        return sink.toByteArray();
    }

    private static String file(TtmlProfile profile) {
        return profile.name().toLowerCase(Locale.ROOT).replace('_', '-') + ".ttml";
    }

    @ParameterizedTest
    @EnumSource(TtmlProfile.class)
    @DisplayName("writes the golden document of the profile")
    void golden(TtmlProfile profile) throws IOException, InterruptedException {
        var actual = new String(write(profile), StandardCharsets.UTF_8);
        var golden = GOLDENS.resolve(file(profile));
        var expected = Files.exists(golden) ? Files.readString(golden, StandardCharsets.UTF_8) : "";
        if (!expected.equals(actual)) {
            Files.writeString(Conformance.cache("ttml-profiles").resolve(file(profile)), actual, StandardCharsets.UTF_8);
        }
        assertEquals(expected, actual, "the document; the one written is in " + Conformance.cache("ttml-profiles"));
    }

    @ParameterizedTest
    @EnumSource(TtmlProfile.class)
    @DisplayName("imscJS shows the cues as the profile carries them")
    void imscJs(TtmlProfile profile) throws IOException {
        var lines = new ArrayList<String[]>();
        for (var line : Files.readAllLines(REFERENCE, StandardCharsets.UTF_8)) {
            var fields = line.split("\t", -1);
            if (!line.startsWith("#") && fields.length > 1 && fields[1].equals(file(profile))) {
                lines.add(fields);
            }
        }
        var outline = profile != TtmlProfile.EBU_TT_D ? "00ff00ff:1.5" : "none";
        var shadow = profile == TtmlProfile.IMSC1_1_TEXT ? "000000ff:2:1:0" : "none";
        var expected = List.of(
                List.of("0", "2000000", "0.03", "0.03", "0.94", "0.94", "center", "after",
                        "Bold|ffffffff|none|none", ", |ffffffff|none|none", "italic|ffffffff|none|none",
                        ", |ffffffff|none|none", "under|ffffffff|none|none", " and |ffffffff|none|none",
                        "struck|ffffffff|none|none"),
                List.of("2000000", "4000000", "0.03", "0.03", "0.94", "0.94", "center", "before",
                        "Half red|ff00007f|none|none", " |ffffffff|none|none", "outlined |ffffffff|" + outline + "|none",
                        "shadowed|ffffffff|" + outline + "|" + shadow),
                List.of("4000000", "5000000", "0.03", "0.03", "0.94", "0.94", "center", "after",
                        "Sing |ffffffff|none|none"),
                List.of("5000000", "6000000", "0.03", "0.03", "0.94", "0.94", "center", "after",
                        "Sing |ffffffff|none|none", "a |ffffffff|none|none"),
                List.of("6000000", "7000000", "0.03", "0.03", "0.94", "0.94", "center", "after",
                        "Sing |ffffffff|none|none", "a |ffffffff|none|none", "song|ffffffff|none|none"),
                List.of("7000000", "9000000", "0.1", "0.1", "0.9", "0.9", "start", "before",
                        "Top left|ffffffff|none|none"));
        assertEquals(expected.size(), lines.size(), "the paragraphs imscJS shows in " + file(profile));
        for (var index = 0; index < expected.size(); index++) {
            var want = expected.get(index);
            var got = lines.get(index);
            var where = String.join(" ", got).replace('\u001f', '|');
            assertEquals("P", got[0]);
            for (var field = 0; field < 8; field++) {
                assertSame(want.get(field), got[field + 2], where);
            }
            var wantCharacters = characters(want.subList(8, want.size()));
            var gotCharacters = characters(List.of(got).subList(10, got.length).stream()
                    .map(run -> run.replace('\u001f', '|')).toList());
            assertEquals(wantCharacters.size(), gotCharacters.size(), where);
            for (var at = 0; at < wantCharacters.size(); at++) {
                assertSame(wantCharacters.get(at), gotCharacters.get(at), where);
            }
        }
    }

    /**
     * Expands runs ({@code text|color|outline|shadow}) into their visible characters, each with the run's effects,
     * so that runs split or merged differently and whitespace compare equal.
     */
    private static List<String> characters(List<String> runs) {
        var result = new ArrayList<String>();
        for (var run : runs) {
            var bar = run.indexOf('|');
            if (bar < 0) {
                continue;
            }
            var effects = run.substring(bar);
            run.substring(0, bar).codePoints().filter(codePoint -> !Character.isWhitespace(codePoint))
                    .forEach(codePoint -> result.add(Character.toString(codePoint) + effects));
        }
        return result;
    }

    /** Compares two fields, the numbers of a field within {@link #LENGTH}. */
    private static void assertSame(String expected, String actual, String where) {
        var a = expected.split("[|:]", -1);
        var b = actual.split("[|:]", -1);
        assertEquals(a.length, b.length, where + ": " + expected + " as " + actual);
        for (var index = 0; index < a.length; index++) {
            if (a[index].matches("-?[0-9]+(\\.[0-9]+)?") && b[index].matches("-?[0-9]+(\\.[0-9]+)?")
                    && !a[index].matches("[0-9a-f]{8}")) {
                assertEquals(Double.parseDouble(a[index]), Double.parseDouble(b[index]),
                        a[index].length() > 6 ? 0 : LENGTH, where + ": " + expected + " as " + actual);
            } else {
                assertEquals(a[index], b[index], where + ": " + expected + " as " + actual);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(TtmlProfile.class)
    @DisplayName("Smalt reads the speaker, styles and placement back")
    void readBack(TtmlProfile profile) throws IOException, MediaException, InterruptedException {
        var cues = Subtitles.read(MediaSource.of(write(profile)), SubtitleReaderOptions.builder()
                .markup(SubtitleMarkup.ASS).build());
        assertEquals(0, cues.getFirst().startMicros());
        assertEquals("0,Default,Alice,0,0,0,", cues.getFirst().settings(), "the speaker");
        var first = cues.getFirst().text();
        assertTrue(first.contains("\\b1") && first.contains("\\i1") && first.contains("\\u1"), first);
        assertEquals(profile != TtmlProfile.EBU_TT_D, first.contains("\\s1"), "strikeout: " + first);
        var second = cues.get(1).text();
        assertTrue(second.startsWith("{\\an8}"), second);
        assertTrue(second.contains("\\1a&H80&") || second.contains("\\1a&H7F&") || second.contains("\\1a&H80"),
                second);
        assertEquals(profile != TtmlProfile.EBU_TT_D, second.contains("\\bord1.5\\3c&H00FF00&"), second);
        assertEquals(profile == TtmlProfile.IMSC1_1_TEXT, second.contains("\\xshad2\\yshad1\\4c&H000000&"), second);
        var texts = cues.stream().map(cue -> Subtitles.plainText(cue.text(), SubtitleMarkup.ASS)).toList();
        assertEquals(List.of("Bold, italic, under and struck", "Half red outlined shadowed", "Sing", "Sing a",
                "Sing a song", "Top left"), texts);
        assertEquals(List.of(4_000_000L, 5_000_000L, 6_000_000L), cues.subList(2, 5).stream()
                .map(SubtitleCue::startMicros).toList(), "the syllables appear as they are sung");
        assertTrue(cues.getLast().text().startsWith("{\\an7\\pos(38.4,28.8)}"), cues.getLast().text());
    }

    @Test
    @DisplayName("WebVTT voices become agents, and the muxer merges documents into its profile")
    void voicesAndMuxer() throws IOException, MediaException, MediaException.Malformed, MediaException.Unsupported,
            InterruptedException {
        var vtt = List.of(new SubtitleCue(0, 1_000_000, "<v Bob>Hi <b>there</b>", "", ""),
                new SubtitleCue(1_000_000, 2_000_000, "<v Bob>Again", "", ""));
        var sink = MediaSink.memory();
        Subtitles.writeTtml(vtt, SubtitleMarkup.WEBVTT, TtmlProfile.EBU_TT_D, sink);
        var document = new String(sink.toByteArray(), StandardCharsets.UTF_8);
        assertEquals(1, document.split("<ttm:agent ", -1).length - 1, "one agent for one speaker: " + document);
        var read = Subtitles.read(MediaSource.of(sink.toByteArray()), SubtitleReaderOptions.builder()
                .markup(SubtitleMarkup.WEBVTT).build());
        assertEquals(List.of("<v Bob>Hi <b>there</b></v>", "<v Bob>Again</v>"),
                read.stream().map(SubtitleCue::text).toList());

        var track = DataTrack.builder().id(1).codec(Codec.TTML).timeBase(Rational.MILLISECONDS).build();
        var out = MediaSink.memory();
        try (var muxer = new TtmlMuxer(out, TtmlProfile.IMSC1_1_TEXT)) {
            muxer.addTrack(track);
            muxer.writePacket(new Packet(1, write(TtmlProfile.IMSC1_TEXT), 0, 0, 5000, true));
            muxer.writePacket(new Packet(1, write(TtmlProfile.EBU_TT_D), 5000, 5000, 4000, true));
            muxer.finish();
        }
        var merged = new String(out.toByteArray(), StandardCharsets.UTF_8);
        assertTrue(merged.contains("ttp:contentProfiles=\"http://www.w3.org/ns/ttml/profile/imsc1.1/text\""), merged);
        var cues = Subtitles.read(MediaSource.of(out.toByteArray()));
        assertEquals(List.of("Bold, italic, under and struck", "Half red outlined shadowed", "Sing", "Sing a",
                "Sing a song", "Top left"), cues.stream().map(cue -> Subtitles.plainText(cue.text(),
                SubtitleMarkup.SUBRIP)).toList());
        assertFalse(Subtitles.read(MediaSource.of(write(TtmlProfile.IMSC1_TEXT))).isEmpty());
        var file = MediaSink.memory();
        Subtitles.write(CUES, SubtitleMarkup.ASS, ContainerFormat.TTML, file);
        assertEquals(new String(write(TtmlProfile.IMSC1_TEXT), StandardCharsets.UTF_8),
                new String(file.toByteArray(), StandardCharsets.UTF_8), "a TTML file is written in IMSC 1.0.1");
    }
}

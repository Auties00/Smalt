package com.github.auties00.smalt.internal.subtitle;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.subtitle.SubtitleMarkup;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the markup that subtitle files borrow from other formats and the WebVTT forms parsers meet less often:
 * ASS override blocks, MicroDVD control codes and the ASS line break and hard space in SubRip text; the attributes of
 * a SubRip {@code font} tag with and without quotes; WebVTT timestamp tags that style the past and the future of a
 * cue (W3C WebVTT 7.4, the {@code :past} and {@code :future} pseudo-classes), character references in annotations,
 * and the ruby and nested elements a style sheet's selectors walk.
 */
@DisplayName("markup sources")
class MarkupSourcesTest {
    private static StyledText.Run run(StyledText styled, String character) {
        for (var run : styled.runs()) {
            if (run.text().contains(character)) {
                return run;
            }
        }
        throw new AssertionError(character + " not in " + styled.runs());
    }

    @Nested
    @DisplayName("SubRip")
    class SubRip {
        private static StyledText subRip(String text) {
            return Markup.parse(text, SubtitleMarkup.SUBRIP, Markup.Context.NONE);
        }

        @Test
        @DisplayName("applies ASS override blocks, hides MicroDVD codes and reads the ASS break and hard space")
        void borrowed() {
            var styled = subRip("{\\b1}a{\\b0}b{y:i}c{c:$0000FF}d{Y:b}e{f:Arial}f{s:20}g{P:1}h{o:1,1}i{y:i");
            assertEquals("abcdefghi{y:i", styled.plain());
            assertEquals(StyledText.BOLD, run(styled, "a").style());
            assertEquals(0, run(styled, "b").style());
            assertEquals("a\nb\u00A0c", subRip("a\\Nb\\hc").plain(), "the hard space is a no-break space");
            assertEquals("a\\nb", subRip("a\\nb").plain());
            assertEquals("{\\b1 unclosed", subRip("{\\b1 unclosed").plain());
            assertEquals("{x:y}", subRip("{x:y}").plain());
            assertEquals("{y", subRip("{y").plain());
        }

        @Test
        @DisplayName("reads font attributes quoted, unquoted, spaced, empty and unterminated")
        void fontAttributes() {
            var styled = subRip("<font color=\"#ff0000\" face='Quoted Face'>a</font>"
                    + "<font  color = #00ff00  size=20 >b</font>"
                    + "<font color>c</font><font =x>d</font><font face=\"Open>e</font>");
            assertEquals(0xFFFF0000L, run(styled, "a").color());
            assertEquals("Quoted Face", run(styled, "a").font());
            assertEquals(0xFF00FF00L, run(styled, "b").color());
            assertEquals(StyledText.NO_COLOR, run(styled, "c").color());
            assertEquals(StyledText.NO_COLOR, run(styled, "d").color());
            assertTrue(styled.plain().contains("e"), styled.plain());
        }
    }

    @Nested
    @DisplayName("WebVTT")
    class WebVtt {
        private static StyledText webVtt(String sheet, String payload, long now) throws MediaException.Malformed {
            var document = WebVttText.parse("WEBVTT\n\nSTYLE\n" + sheet + "\n\n00:00.000 --> 00:10.000\n" + payload
                    + "\n");
            var cue = document.cues().getFirst();
            return Markup.parseCue(cue, SubtitleMarkup.WEBVTT, Markup.Context.of(cue).withWebVtt(document.layout())
                    .withNow(now));
        }

        @Test
        @DisplayName("styles the text before a passed timestamp as past and after a coming one as future")
        void timestamps() throws Exception {
            var sheet = "::cue(:past) { color: red }\n::cue(:future) { color: blue }";
            var styled = webVtt(sheet, "a<00:02.000>b<00:06.000>c<1:00:00.000 trailing", 4_000_000);
            assertEquals(0xFFFF0000L, run(styled, "a").color(), "before a passed timestamp");
            assertEquals(0xFF0000FFL, run(styled, "c").color(), "after a coming timestamp");
            var early = webVtt(sheet, "a<00:02.000>b", 1_000_000);
            assertEquals(0xFF0000FFL, run(early, "b").color());
            var none = webVtt(sheet, "plain <not a time>text<1x>", 1_000_000);
            assertEquals(StyledText.NO_COLOR, run(none, "plain").color());
            var open = webVtt(sheet, "a<00:02.000", 1_000_000);
            assertTrue(open.plain().startsWith("a"), open.plain());
        }

        @Test
        @DisplayName("decodes character references in voice annotations and walks nested and ruby elements")
        void elements() throws Exception {
            var styled = webVtt("::cue(v[voice=\"A&B\"]) { color: red }\n::cue(c c) { font-weight: bold }\n"
                    + "::cue(ruby rt) { font-style: italic }",
                    "<v A&amp;B>a</v><c><c>b</c></c><c>c</c><ruby>d<rt>e</ruby>f<v X&bogus;>g</v>", 0);
            assertEquals(0xFFFF0000L, run(styled, "a").color());
            assertEquals(StyledText.BOLD, run(styled, "b").style() & StyledText.BOLD);
            assertEquals(0, run(styled, "c").style() & StyledText.BOLD);
            assertEquals(StyledText.ITALIC, run(styled, "e").style() & StyledText.ITALIC);
            assertEquals(0, run(styled, "f").style() & StyledText.ITALIC, "the ruby end closes the rt");
            assertTrue(styled.plain().endsWith("g"), styled.plain());
        }

        @Test
        @DisplayName("writes timestamp tags back only inside the cue")
        void writing() throws Exception {
            var styled = Markup.parse("a<00:02.000>b<00:20.000>c", SubtitleMarkup.WEBVTT,
                    new Markup.Context(0, 10_000_000, null, ""));
            var written = Markup.write(styled, SubtitleMarkup.WEBVTT, new Markup.Context(0, 10_000_000, null, ""));
            assertTrue(written.startsWith("a"), written);
            assertTrue(written.contains("b") && written.contains("c"), written);
        }
    }
}

package com.github.auties00.smalt.internal.subtitle;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.subtitle.SubtitleMarkup;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the corners of the WebVTT style sheets and regions: the attribute operators of Selectors Level 3 (6.3.1 and
 * 6.3.2) on the voice and language annotations, the {@code :lang()} ranges, identifier escapes (CSS Syntax 4.3.7),
 * compound selectors that can never match, the values of every supported property, valid and invalid (CSS Color 4,
 * CSS Fonts 3, CSS Backgrounds 3), comments, and the alignment and position settings of a cue in a region. Each
 * expected value is worked out from those rules.
 */
@DisplayName("WebVTT style sheet edge cases")
class WebVttStyleSheetEdgeCasesTest {
    private static StyledText styled(String sheet, String payload) throws MediaException.Malformed {
        var document = WebVttText.parse("WEBVTT\n\nSTYLE\n" + sheet + "\n\n00:00.000 --> 00:01.000\n" + payload + "\n");
        var cue = document.cues().getFirst();
        return Markup.parseCue(cue, SubtitleMarkup.WEBVTT, Markup.Context.of(cue).withWebVtt(document.layout()));
    }

    private static StyledText.Run run(StyledText styled, String text) {
        for (var run : styled.runs()) {
            // runs of the same format are merged, and every test text is one letter
            if (run.text().contains(text)) {
                return run;
            }
        }
        throw new AssertionError("no run " + text + " in " + styled.runs());
    }

    @Nested
    @DisplayName("selectors")
    class Selectors {
        @Test
        @DisplayName("compare voice annotations with every attribute operator")
        void attributeOperators() throws MediaException.Malformed {
            var styled = styled("""
                    ::cue(v[voice~="b"]) { color: red }
                    ::cue(v[voice|="en"]) { font-weight: bold }
                    ::cue(v[voice$="z"]) { font-style: italic }
                    ::cue(v[voice*="mid"]) { text-decoration: underline }
                    ::cue(v[voice^=""]) { color: yellow }
                    ::cue(v[voice$='']) { color: yellow }
                    ::cue(v[voice*=""]) { color: yellow }
                    ::cue(v[voice~=""]) { color: yellow }
                    ::cue(b[voice]) { color: lime }
                    ::cue(lang[lang="fr"]) { color: blue }
                    ::cue(v[ 1bad="x"]) { color: yellow }
                    ::cue(v[voice=]) { color: yellow }
                    ::cue(v[-x]) { color: yellow }
                    ::cue(v[voice) { color: yellow }""",
                    "<v a b c>p</v><v ab>q</v><v en-US>r</v><v enx>s</v><v quiz>t</v><v amidst>u</v>"
                            + "<b>w</b><lang fr>x</lang><lang fr-CA>y</lang>");
            assertEquals(0xFFFF0000L, run(styled, "p").color());
            assertEquals(StyledText.NO_COLOR, run(styled, "q").color());
            assertEquals(StyledText.BOLD, run(styled, "r").style());
            assertEquals(0, run(styled, "s").style());
            assertEquals(StyledText.ITALIC, run(styled, "t").style());
            assertEquals(StyledText.UNDERLINE, run(styled, "u").style());
            assertEquals(StyledText.BOLD, run(styled, "w").style());
            assertEquals(StyledText.NO_COLOR, run(styled, "w").color(), "b has no voice attribute");
            assertEquals(0xFF0000FFL, run(styled, "x").color());
            assertEquals(StyledText.NO_COLOR, run(styled, "y").color());
        }

        @Test
        @DisplayName("match language ranges case-insensitively and by prefix, and drop empty or open ones")
        void languages() throws MediaException.Malformed {
            var styled = styled("""
                    ::cue(:lang("fr")) { color: red }
                    ::cue(:lang(de)) { color: blue }
                    ::cue(:lang()) { color: lime }
                    ::cue(:lang(en) { color: lime }""",
                    "<lang FR-ca>a</lang><lang fry>b</lang><lang de>c</lang>");
            assertEquals(0xFFFF0000L, run(styled, "a").color());
            assertEquals(StyledText.NO_COLOR, run(styled, "b").color());
            assertEquals(0xFF0000FFL, run(styled, "c").color());
        }

        @Test
        @DisplayName("resolve escapes in identifiers, and never match two different identifiers or a type at the root")
        void identifiers() throws MediaException.Malformed {
            var sheet = """
                    ::cue(#\\31 23) { color: red }
                    ::cue(#a#b) { font-weight: bold }
                    ::cue(#\\0) { font-style: italic }
                    ::cue(#) { color: lime }
                    ::cue(.) { color: lime }
                    ::cue(*) { text-decoration: underline }
                    ::cue(*.x) { font-size: 50% }
                    ::cue(:past:future) { color: lime }
                    ::cue(:nth-child(1)) { color: lime }""";
            var document = WebVttText.parse("WEBVTT\n\nSTYLE\n" + sheet + "\n\n123\n00:00.000 --> 00:01.000\n"
                    + "<c.x>a</c>b\n\n\uFFFD\n00:00.000 --> 00:01.000\nc\n");
            var first = document.cues().getFirst();
            var styled = Markup.parseCue(first, SubtitleMarkup.WEBVTT, Markup.Context.of(first)
                    .withWebVtt(document.layout()));
            assertEquals(0xFFFF0000L, run(styled, "b").color());
            assertEquals(StyledText.UNDERLINE, run(styled, "b").style() & StyledText.UNDERLINE);
            assertEquals(0, run(styled, "b").style() & StyledText.BOLD, "#a#b selects nothing");
            assertTrue(run(styled, "a").size() > 0, "*.x selects the c of class x");
            var second = document.cues().get(1);
            var replaced = Markup.parseCue(second, SubtitleMarkup.WEBVTT, Markup.Context.of(second)
                    .withWebVtt(document.layout()));
            assertEquals(StyledText.ITALIC, run(replaced, "c").style() & StyledText.ITALIC,
                    "the escape of code point 0 is U+FFFD");
        }

        @Test
        @DisplayName("style past and future text after a timestamp")
        void timestamps() throws MediaException.Malformed {
            var styled = styled("""
                    ::cue(:past) { color: red }
                    ::cue(:future) { color: blue }
                    ::cue(:future:future) { font-weight: bold }
                    ::cue(b:past) { font-style: italic }""",
                    "a<00:00.500>b<00:00.700><b>c</b>");
            assertNotNull(run(styled, "b"));
            assertNotNull(run(styled, "c"));
        }
    }

    @Nested
    @DisplayName("declarations")
    class Declarations {
        @Test
        @DisplayName("read backgrounds, transparent ones as none, and keep the background on invalid values")
        void backgrounds() throws MediaException.Malformed {
            var styled = styled("""
                    ::cue(.a) { background-color: lime }
                    ::cue(.b) { background-color: lime; background-color: none }
                    ::cue(.c) { background-color: lime; background-color: rgba(0, 0, 0, 0) }
                    ::cue(.d) { background-color: lime; background-color: dotted }
                    ::cue(.e) { background: url(x.png) repeat rgb(100%, 0%, 0%) }
                    ::cue(.f) { background: lime; background: url(x.png) }""",
                    "<c.a>a</c><c.b>b</c><c.c>c</c><c.d>d</c><c.e>e</c><c.f>f</c>");
            assertEquals(0xFF00FF00L, run(styled, "a").background());
            assertEquals(StyledText.NO_COLOR, run(styled, "b").background());
            assertEquals(StyledText.NO_COLOR, run(styled, "c").background());
            assertEquals(0xFF00FF00L, run(styled, "d").background());
            assertEquals(0xFFFF0000L, run(styled, "e").background());
            assertEquals(0xFF00FF00L, run(styled, "f").background());
        }

        @Test
        @DisplayName("read colors in every notation and ignore invalid ones")
        void colors() throws MediaException.Malformed {
            var styled = styled("""
                    ::cue(.a) { color: rgba(255, 0, 0, 50%) }
                    ::cue(.b) { color: rgb(0 128 0 / 0.5) }
                    ::cue(.c) { color: lime; color: rgb(1, 2) }
                    ::cue(.d) { color: lime; color: rgb(x, 2, 3) }
                    ::cue(.e) { color: lime; color: rgb(1, 2, 3 }
                    ::cue(.f) { color: lime; color: rgba(1, 2, 3, y) }
                    ::cue(.g) { color: lime; color: transparent }
                    ::cue(.h) { color: lime; color: #00f }
                    ::cue(.i) { color: lime; color: not-a-color }""",
                    "<c.a>a</c><c.b>b</c><c.c>c</c><c.d>d</c><c.e>e</c><c.f>f</c><c.g>g</c><c.h>h</c><c.i>i</c>");
            assertEquals(0x80FF0000L, run(styled, "a").color());
            assertEquals(0x80008000L, run(styled, "b").color());
            for (var text : List.of("c", "d", "e", "f", "i")) {
                assertEquals(0xFF00FF00L, run(styled, text).color(), text);
            }
            assertEquals(0L, run(styled, "g").color());
            assertEquals(0xFF0000FFL, run(styled, "h").color());
        }

        @Test
        @DisplayName("read weights, styles, decorations and visibility, keywords and numbers")
        void fontStyles() throws MediaException.Malformed {
            var styled = styled("""
                    ::cue(.a) { font-weight: bolder }
                    ::cue(.b) { font-weight: bold; font-weight: lighter }
                    ::cue(.c) { font-weight: 99999 }
                    ::cue(.d) { font-weight: 300 }
                    ::cue(.e) { font-weight: bold; font-weight: heavy }
                    ::cue(.f) { font-style: oblique 10deg }
                    ::cue(.g) { font-style: italic; font-style: normal }
                    ::cue(.h) { font-style: italic; font-style: sideways }
                    ::cue(.i) { text-decoration: underline; text-decoration: overline }
                    ::cue(.j) { text-decoration-line: line-through }
                    ::cue(.k) { visibility: hidden }
                    ::cue(.l) { visibility: collapse; visibility: visible }
                    ::cue(.m) { visibility: hidden; visibility: other }""",
                    "<c.a>a</c><c.b>b</c><c.c>c</c><c.d>d</c><c.e>e</c><c.f>f</c><c.g>g</c><c.h>h</c><c.i>i</c>"
                            + "<c.j>j</c><c.k>k</c><c.l>l</c><c.m>m</c>");
            assertEquals(StyledText.BOLD, run(styled, "a").style());
            assertEquals(0, run(styled, "b").style());
            assertEquals(StyledText.BOLD, run(styled, "c").style());
            assertEquals(0, run(styled, "d").style());
            assertEquals(StyledText.BOLD, run(styled, "e").style());
            assertEquals(StyledText.ITALIC, run(styled, "f").style());
            assertEquals(0, run(styled, "g").style());
            assertEquals(StyledText.ITALIC, run(styled, "h").style());
            assertEquals(StyledText.UNDERLINE, run(styled, "i").style());
            assertEquals(StyledText.STRIKEOUT, run(styled, "j").style());
            assertEquals(StyledText.HIDDEN, run(styled, "k").style());
            assertEquals(0, run(styled, "l").style());
            assertEquals(StyledText.HIDDEN, run(styled, "m").style());
        }

        @Test
        @DisplayName("multiply opacities down the tree, in numbers or percentages, and ignore invalid ones")
        void opacity() throws MediaException.Malformed {
            var styled = styled("""
                    ::cue(.a) { opacity: 50% }
                    ::cue(.b) { opacity: 0.5 }
                    ::cue(.c) { opacity: 0.5; opacity: half }
                    ::cue(.d) { opacity: 7 }""",
                    "<c.a>a<c.b>b</c></c><c.c>c</c><c.d>d</c>");
            assertEquals(0.5, StyledText.opacity(run(styled, "a").style()), 0.01);
            assertEquals(0.25, StyledText.opacity(run(styled, "b").style()), 0.01);
            assertEquals(0.5, StyledText.opacity(run(styled, "c").style()), 0.01);
            assertEquals(1, StyledText.opacity(run(styled, "d").style()), 0.01);
        }

        @Test
        @DisplayName("read families and sizes, quoted and keyword values, and keep the inherited ones on invalid sizes")
        void families() throws MediaException.Malformed {
            var styled = styled("""
                    ::cue(.a) { font-family: 'Quoted Face', serif }
                    ::cue(.b) { font-family: X; font-family: inherit }
                    ::cue(.c) { font-family: X; font-family: "" }
                    ::cue(.d) { font-size: 12px }
                    ::cue(.e) { font-size: abc% }
                    ::cue(.f) { font-size: 0% }
                    ::cue(.g) { font-size: 2em }
                    ::cue(.h) { font: bold }
                    ::cue(.i) { font: italic 200% Face }
                    ::cue(.j) { color: red !important; color: blue }
                    ::cue(.k) { : red; color: }""",
                    "<c.a>a</c><c.b>b</c><c.c>c</c><c.d>d</c><c.e>e</c><c.f>f</c><c.g>g</c><c.h>h</c><c.i>i</c>"
                            + "<c.j>j</c><c.k>k</c>");
            assertEquals("Quoted Face", run(styled, "a").font());
            assertEquals("X", run(styled, "b").font());
            assertEquals("X", run(styled, "c").font());
            for (var text : List.of("d", "e", "f")) {
                assertTrue(Double.isNaN(run(styled, text).size()), text);
            }
            assertEquals(2 * run(styled, "i").size() / 2, run(styled, "i").size());
            assertTrue(run(styled, "g").size() > 0);
            assertEquals(0, run(styled, "h").style(), "a shorthand without a size and a family is invalid");
            assertEquals(StyledText.ITALIC, run(styled, "i").style());
            assertEquals("Face", run(styled, "i").font());
            assertEquals(0xFFFF0000L, run(styled, "j").color());
            assertEquals(StyledText.NO_COLOR, run(styled, "k").color());
        }

        @Test
        @DisplayName("skip comments, escaped characters and unterminated comments")
        void comments() throws MediaException.Malformed {
            var styled = styled("""
                    /* a comment with ::cue { color: lime } inside */
                    ::cue(.a) { color: red } /* closing \\*/ ::cue(.b) { color: blue }
                    ::cue(.c) { color: red } /* never closed""",
                    "<c.a>a</c><c.b>b</c><c.c>c</c>");
            assertEquals(0xFFFF0000L, run(styled, "a").color());
            assertEquals(0xFF0000FFL, run(styled, "b").color());
            assertEquals(0xFFFF0000L, run(styled, "c").color());
        }
    }

    @Nested
    @DisplayName("text shadows")
    class TextShadows {
        @Test
        @DisplayName("apply the first shadow, its color before or after the lengths, and keep it in nested nodes")
        void textShadow() throws MediaException.Malformed {
            var styled = styled("""
                    ::cue(.a) { text-shadow: 2px 1px black }
                    ::cue(.b) { text-shadow: red 3px 0 4px, 9px 9px blue }
                    ::cue(.c) { text-shadow: 0.5em -0.5em }
                    ::cue(.d) { text-shadow: none }
                    ::cue(.e) { text-shadow: 1px }
                    ::cue(.f) { text-shadow: 1px 1px 1px 1px }""",
                    "<c.a>p<b>q</b></c><c.b>r</c><c.c>s</c><c.a><c.d>t</c></c><c.e>u</c><c.f>w</c>");
            assertEquals(new StyledText.Shadow(0xFF000000L, 2, 1, 0), run(styled, "p").shadow());
            assertEquals(new StyledText.Shadow(0xFF000000L, 2, 1, 0), run(styled, "q").shadow(), "inherited");
            assertEquals(new StyledText.Shadow(0xFFFF0000L, 3, 0, 4), run(styled, "r").shadow());
            // half of the default size, 5vh of the 288-pixel reference frame; the text color without one
            assertEquals(new StyledText.Shadow(StyledText.NO_COLOR, 7.2, -7.2, 0), run(styled, "s").shadow());
            assertEquals(StyledText.Shadow.NONE, run(styled, "t").shadow());
            assertEquals(StyledText.Shadow.NONE, run(styled, "u").shadow(), "one length is no shadow");
            assertEquals(StyledText.Shadow.NONE, run(styled, "w").shadow(), "four lengths are no shadow");
        }
    }

    @Nested
    @DisplayName("regions")
    class Regions {
        private static final String REGION = """
                WEBVTT

                REGION
                id:r width:50% lines:2 regionanchor:0%,100% viewportanchor:10%,90%

                """;

        private static StyledText placed(String settings) throws MediaException.Malformed {
            var document = WebVttText.parse(REGION + "00:00.000 --> 00:01.000 region:r " + settings + "\ntext\n");
            var cue = document.cues().getFirst();
            return Markup.parseCue(cue, SubtitleMarkup.WEBVTT, Markup.Context.of(cue).withWebVtt(document.layout()));
        }

        @Test
        @DisplayName("align the cue box by its position alignment and ignore invalid positions")
        void positions() throws MediaException.Malformed {
            assertEquals(0.35, placed("position:50%,center").x(), 1e-12);
            var right = placed("align:right position:40%,line-right");
            assertEquals(3, right.alignment());
            assertEquals(0.10 + 0.5 * 0.4, right.x(), 1e-12);
            var auto = placed("align:start position:30%");
            assertEquals(1, auto.alignment());
            assertEquals(0.10 + 0.5 * 0.3, auto.x(), 1e-12);
            assertEquals(0.35, placed("position:30%,middle").x(), 1e-12);
            assertEquals(0.35, placed("position:x%").x(), 1e-12);
            assertEquals(0.35, placed("align:justify position: : align:").x(), 1e-12);
            assertEquals(0.35, placed("align:center").x(), 1e-12);
        }

        @Test
        @DisplayName("take a cue out of its region for a valid vertical, line or size setting only")
        void leaving() throws MediaException.Malformed {
            var regions = WebVttText.parse(REGION).layout().regions();
            var region = regions.getFirst();
            assertSame(region, WebVttRegion.of(regions, "region:r vertical:up"));
            assertNull(WebVttRegion.of(regions, "region:r vertical:lr"));
            assertSame(region, WebVttRegion.of(regions, "region:r size:100%"));
            assertSame(region, WebVttRegion.of(regions, "region:r size:wide"));
            assertNull(WebVttRegion.of(regions, "region:r line:50%,end"));
            assertSame(region, WebVttRegion.of(regions, "region:r line:50%,middle"));
            assertSame(region, WebVttRegion.of(regions, "region:r line:x%"));
            assertSame(region, WebVttRegion.of(regions, "region:r line:1.5.5"));
            assertNull(WebVttRegion.of(regions, "region:r line:-2"));
            assertNull(WebVttRegion.of(regions, "region:other"));
            assertSame(region, WebVttRegion.of(regions, "region:other region:r region: :x"));
        }

        @Test
        @DisplayName("keep the defaults for invalid region settings")
        void settings() {
            var region = WebVttRegion.parse("id:a width:wide lines:-1 lines:99999999999999999999 regionanchor:5% "
                    + "viewportanchor:x%,10% : scroll:down");
            assertEquals("a", region.id());
            assertEquals(100.0, region.width());
            assertEquals(Long.MAX_VALUE, region.lines(), "a count past the long range saturates");
            assertEquals(3, WebVttRegion.parse("id:b lines:-1 lines:x").lines());
            assertEquals(100.0, region.regionAnchorY());
        }
    }
}

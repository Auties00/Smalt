package com.github.auties00.smalt.internal.subtitle;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.subtitle.SubtitleCue;
import com.github.auties00.smalt.subtitle.SubtitleMarkup;
import com.github.auties00.smalt.subtitle.SubtitleReaderOptions;
import com.github.auties00.smalt.subtitle.Subtitles;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks how the {@code STYLE} and {@code REGION} blocks of a WebVTT header apply to its cues: the {@code ::cue}
 * selectors, the cascade and the properties of W3C WebVTT 7.4 and CSS, and the placement of a cue in its region by
 * the box W3C WebVTT 7.1 (steps 12 to 14) computes. The expected values are worked out here from those rules; the
 * region parsing itself is checked against the web-platform-tests in {@code WebVttConformanceTest}.
 */
@DisplayName("WebVTT style sheets and regions")
class WebVttLayoutTest {
    private static final long BOLD = StyledText.BOLD;

    /** Parses one cue of a file with the layout of the file's header. */
    private static StyledText styled(String file) throws MediaException.Malformed {
        var document = WebVttText.parse(file);
        var cue = document.cues().getFirst();
        return Markup.parseCue(cue, SubtitleMarkup.WEBVTT, Markup.Context.of(cue).withWebVtt(document.layout()));
    }

    /** Returns the run of the styled text that holds a text. */
    private static StyledText.Run run(StyledText styled, String text) {
        for (var run : styled.runs()) {
            if (run.text().equals(text)) {
                return run;
            }
        }
        throw new AssertionError("no run " + text + " in " + styled.runs());
    }

    @Test
    @DisplayName("applies the style sheets of the specification's example to the cue and its b node")
    void specificationExample() throws MediaException.Malformed {
        // W3C WebVTT, 7.4: papayawhip is #ffefd5 and peachpuff #ffdab9 (CSS Color 4, 6.1)
        var styled = styled("""
                WEBVTT

                STYLE
                ::cue {
                  background-image: linear-gradient(to bottom, dimgray, lightgray);
                  color: papayawhip;
                }
                /* Style blocks cannot use blank lines nor "dash dash greater than" */

                NOTE comment blocks can be used between style blocks.

                STYLE
                ::cue(b) {
                  color: peachpuff;
                }

                00:00:00.000 --> 00:00:10.000
                - Hello <b>world</b>.
                """);
        assertEquals(0xFFFFEFD5L, run(styled, "- Hello ").color());
        assertEquals(0xFFFFDAB9L, run(styled, "world").color());
        assertEquals(BOLD, run(styled, "world").style());
        assertEquals(0xFFFFEFD5L, run(styled, ".").color());
    }

    @Test
    @DisplayName("selects the cue by its identifier, resolving CSS escapes")
    void identifier() throws MediaException.Malformed {
        var header = """
                WEBVTT

                STYLE
                ::cue(#\\31 23) { color: lime }
                ::cue(#crédit\\ de\\ transcription) { font-weight: bold }

                """;
        var numbered = styled(header + "123\n00:00.000 --> 00:01.000\ntext\n");
        assertEquals(0xFF00FF00L, run(numbered, "text").color());
        var credit = styled(header + "crédit de transcription\n00:00.000 --> 00:01.000\ntext\n");
        assertEquals(BOLD, run(credit, "text").style());
        assertEquals(StyledText.NO_COLOR, run(credit, "text").color());
        var other = styled(header + "1234\n00:00.000 --> 00:01.000\ntext\n");
        assertEquals(StyledText.Run.of("text", 0), run(other, "text"));
    }

    @Test
    @DisplayName("selects nodes by type, class, voice, language and combinators")
    void selectors() throws MediaException.Malformed {
        var styled = styled("""
                WEBVTT

                STYLE
                ::cue(v[voice="Esme"]) { font-style: italic }
                ::cue(v[voice^="Ma"]) { text-decoration: underline }
                ::cue(c.loud b) { color: red }
                ::cue(i > b) { color: blue }
                ::cue(:lang(en)) { font-family: "Open Sans", sans-serif }
                ::cue(rt) { font-size: 50% }

                00:00.000 --> 00:01.000
                <v Esme>a</v><v.x Mary>b</v><c.loud><i>c<b>d</b></i></c><i><u><b>e</b></u></i>\
                <lang en-GB>f</lang><ruby>g<rt>h</rt></ruby>
                """);
        assertEquals(StyledText.ITALIC, run(styled, "a").style());
        assertEquals(StyledText.UNDERLINE, run(styled, "b").style());
        assertEquals(StyledText.NO_COLOR, run(styled, "c").color());
        // b is a descendant of c.loud and a child of i: the rule with the class is the more specific
        assertEquals(0xFFFF0000L, run(styled, "d").color());
        // b is a descendant but not a child of i, so only the type styles apply
        assertEquals(StyledText.NO_COLOR, run(styled, "e").color());
        assertEquals("Open Sans", run(styled, "f").font());
        assertEquals(0.5 * 0.05 * StyledText.REFERENCE_HEIGHT, run(styled, "h").size(), 1e-9);
        assertTrue(Double.isNaN(run(styled, "g").size()));
    }

    @Test
    @DisplayName("selects nodes by the next-sibling and subsequent-sibling combinators, among the elements of a parent")
    void siblingCombinators() throws MediaException.Malformed {
        // Selectors Level 3, 8.3: E + F is an F immediately after an E element, E ~ F an F after an E element, both
        // children of one parent; the text between them does not count
        var styled = styled("""
                WEBVTT

                STYLE
                ::cue(b + i) { color: red }
                ::cue(b ~ u) { color: lime }
                ::cue(c > b+i) { font-weight: bold }
                ::cue(i ~ i u) { text-decoration: line-through }

                00:00.000 --> 00:01.000
                <b>a</b> <i>b</i><i>c</i><u>d</u><c><b>e</b><i>f</i></c><u>g</u><i><u>h</u></i>
                """);
        // b's next element sibling is the i of "b": the text between them is no element
        assertEquals(0xFFFF0000L, run(styled, "b").color());
        // the second i follows an i, not a b
        assertEquals(StyledText.NO_COLOR, run(styled, "c").color());
        // every u after the first b among the cue's children
        assertEquals(0xFF00FF00L, run(styled, "d").color());
        assertEquals(0xFF00FF00L, run(styled, "g").color());
        // inside c the b + i pair is matched again, with the child combinator before it
        assertEquals(0xFFFF0000L, run(styled, "f").color());
        assertEquals(StyledText.ITALIC | StyledText.BOLD, run(styled, "f").style());
        assertEquals(StyledText.BOLD, run(styled, "e").style());
        // the u of h is a descendant of an i that follows an i: its text-decoration replaces the u's underline
        assertEquals(StyledText.ITALIC | StyledText.STRIKEOUT, run(styled, "h").style());
        // a u inside an i is not a sibling of the cue's first b
        assertEquals(StyledText.NO_COLOR, run(styled, "h").color());
    }

    @Test
    @DisplayName("orders declarations by importance, specificity and source order")
    void cascade() throws MediaException.Malformed {
        var styled = styled("""
                WEBVTT

                STYLE
                ::cue(.x) { color: red }
                ::cue(c) { color: blue; background: rgba(0, 0, 255, 0.5) none }
                ::cue(c.y) { color: green !important }
                ::cue(c.y.z) { color: yellow }
                ::cue(b) { font-weight: 400 }

                00:00.000 --> 00:01.000
                <c.x>a</c><c.y.z>b</c><b>c</b><c.yellow>d</c>
                """);
        assertEquals(0xFFFF0000L, run(styled, "a").color());
        assertEquals(0x800000FFL, run(styled, "a").background());
        assertEquals(0xFF008000L, run(styled, "b").color());
        assertEquals(0, run(styled, "c").style());
        // the default style sheet's color classes rank below every author rule
        assertEquals(0xFF0000FFL, run(styled, "d").color());
    }

    @Test
    @DisplayName("drops rules with invalid or unsupported selectors, at-rules and style blocks after a cue")
    void dropped() throws MediaException.Malformed {
        var styled = styled("""
                WEBVTT

                STYLE
                @import url(other.css);
                @media screen { ::cue { color: red } }
                ::cue(b +), ::cue(i) { color: red }
                ::cue(:hover) { color: red }
                ::cue(:future) { color: red }
                ::cue-region { color: red }
                video::cue { color: red }
                ::cue(i) { font-weight: bold }

                STYLE extra
                ::cue { color: red }

                00:00.000 --> 00:01.000
                <i>a</i>b

                STYLE
                ::cue { color: red }
                """);
        assertEquals(StyledText.ITALIC | StyledText.BOLD, run(styled, "a").style());
        assertEquals(StyledText.NO_COLOR, run(styled, "a").color());
        assertEquals(StyledText.Run.of("b", 0), run(styled, "b"));
    }

    @Test
    @DisplayName("reads the font shorthand, sizes in vh and em, and decorations")
    void properties() throws MediaException.Malformed {
        var styled = styled("""
                WEBVTT

                STYLE
                ::cue { font: italic bold 10vh/1.2 'Noto Sans', serif; text-decoration: underline line-through }
                ::cue(u) { text-decoration: none; font-size: 0.5em }

                00:00.000 --> 00:01.000
                a<u>b</u>
                """);
        var a = run(styled, "a");
        assertEquals(StyledText.ITALIC | StyledText.BOLD | StyledText.UNDERLINE | StyledText.STRIKEOUT, a.style());
        assertEquals("Noto Sans", a.font());
        assertEquals(0.1 * StyledText.REFERENCE_HEIGHT, a.size(), 1e-9);
        var b = run(styled, "b");
        assertEquals(StyledText.ITALIC | StyledText.BOLD, b.style());
        assertEquals(0.05 * StyledText.REFERENCE_HEIGHT, b.size(), 1e-9);
    }

    /** A region 50% wide and 2 lines (12% of the height) high, its bottom-left corner at 10%, 90%. */
    private static final String REGION = """
            WEBVTT

            REGION
            id:r width:50% lines:2 regionanchor:0%,100% viewportanchor:10%,90%

            """;

    @Test
    @DisplayName("places a cue at the bottom of its region, aligned as its align and position settings say")
    void regionPlacement() throws MediaException.Malformed {
        // left edge 10% - 0% * 50%, top 90% - 100% * 12%, bottom 78% + 12% = 90%
        var center = styled(REGION + "00:00.000 --> 00:01.000 region:r\ntext\n");
        assertEquals(2, center.alignment());
        assertEquals(0.35, center.x(), 1e-12);
        assertEquals(0.90, center.y(), 1e-12);
        var left = styled(REGION + "00:00.000 --> 00:01.000 region:r align:left\ntext\n");
        assertEquals(1, left.alignment());
        assertEquals(0.10, left.x(), 1e-12);
        var end = styled(REGION + "00:00.000 --> 00:01.000 region:r align:end\ntext\n");
        assertEquals(3, end.alignment());
        assertEquals(0.60, end.x(), 1e-12);
        // the cue box starts at 20% of the region width
        var positioned = styled(REGION + "00:00.000 --> 00:01.000 region:r align:left position:20%,line-left\ntext\n");
        assertEquals(1, positioned.alignment());
        assertEquals(0.10 + 0.5 * 0.2, positioned.x(), 1e-12);
        // a line setting takes the cue out of the region
        var line = styled(REGION + "00:00.000 --> 00:01.000 region:r line:0\ntext\n");
        assertEquals(8, line.alignment());
        assertTrue(Double.isNaN(line.x()));
        assertNull(WebVttRegion.of(WebVttText.parse(REGION).layout().regions(), "region:r size:50%"));
    }

    @Test
    @DisplayName("applies the header layout when a track is read in another markup")
    void reader() throws IOException, MediaException, InterruptedException {
        var file = REGION + """
                STYLE
                ::cue(.warn) { color: #ff0000 }

                00:00.000 --> 00:01.000 region:r
                <c.warn>Look</c> out
                """;
        List<SubtitleCue> cues = Subtitles.read(MediaSource.of(file.getBytes(StandardCharsets.UTF_8)),
                SubtitleReaderOptions.builder().markup(SubtitleMarkup.ASS).build());
        assertEquals(1, cues.size());
        // 35% and 90% of the 384x288 space of a script without a resolution
        var text = cues.getFirst().text();
        assertTrue(text.startsWith("{\\an2\\pos(134.4,259.2)}"), text);
        assertTrue(text.contains("\\c&H0000FF&") && text.contains("Look"), text);
        var vtt = Subtitles.read(MediaSource.of(file.getBytes(StandardCharsets.UTF_8)),
                SubtitleReaderOptions.builder().sourceMarkup().build());
        assertEquals("<c.warn>Look</c> out", vtt.getFirst().text());
    }

    @Test
    @DisplayName("bounds the rules kept and the nesting styled")
    void bounds() throws MediaException.Malformed {
        var rules = new StringBuilder();
        for (var index = 0; index < 1100; index++) {
            rules.append("::cue(.c").append(index).append(") { color: lime }\n");
        }
        var file = "WEBVTT\n\nSTYLE\n" + rules + "\n00:00.000 --> 00:01.000\n<c.c1023>kept</c><c.c1024>dropped</c>"
                + "<i>".repeat(2000) + "deep" + "</i>".repeat(2000) + "end\n";
        var styled = styled(file);
        assertEquals(0xFF00FF00L, run(styled, "kept").color());
        assertEquals(StyledText.NO_COLOR, run(styled, "dropped").color());
        assertEquals(StyledText.ITALIC, run(styled, "deep").style());
        // the 1024 nodes kept close with the first 1024 end tags
        assertEquals(0, run(styled, "end").style());
    }

    @Test
    @DisplayName("keeps only style sheet and region blocks of the specification's form in the header")
    void header() throws MediaException.Malformed {
        var document = WebVttText.parse("""
                WEBVTT

                STYLE
                ::cue { color: red }

                REGION

                -->
                REGION
                id:x

                REGION
                id:a

                REGION
                id:a lines:1

                00:00.000 --> 00:01.000
                text
                """);
        assertEquals("WEBVTT\n\nSTYLE\n::cue { color: red }\n\nREGION\nid:a\n\nREGION\nid:a lines:1",
                document.header());
        assertEquals(1, document.layout().regions().size());
        assertEquals(1, document.layout().regions().getFirst().lines());
        var again = WebVttText.layout(document.header());
        assertEquals(document.layout().regions(), again.regions());
        assertTrue(!again.styleSheet().isEmpty());
    }
}

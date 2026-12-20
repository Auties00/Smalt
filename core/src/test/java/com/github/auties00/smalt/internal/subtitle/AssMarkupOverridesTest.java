package com.github.auties00.smalt.internal.subtitle;

import com.github.auties00.smalt.subtitle.SubtitleMarkup;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers how the ASS overrides that styled text can carry are read into runs and written back: borders, shadows
 * and their colors and alphas, relative and reset sizes, legacy alignments, positions, karaoke durations, bit
 * resets and nested parentheses, each value worked out from the SubStation Alpha v4.00+ override tags, and the
 * round trip of the runs through the ASS writer.
 */
@DisplayName("ASS markup overrides")
class AssMarkupOverridesTest {
    private static final Markup.Context CONTEXT = new Markup.Context(0, 10_000_000, null, "");

    private static StyledText ass(String text) {
        return Markup.parse(text, SubtitleMarkup.ASS, CONTEXT);
    }

    private static StyledText.Run run(StyledText styled, String character) {
        for (var run : styled.runs()) {
            if (run.text().contains(character)) {
                return run;
            }
        }
        throw new AssertionError(character + " not in " + styled.runs());
    }

    @Nested
    @DisplayName("effects")
    class Effects {
        @Test
        @DisplayName("scale borders by the script height, reset them without an argument and ignore invalid ones")
        void borders() {
            var styled = ass("{\\bord1}a{\\bord3}b{\\bord}c{\\bord-1}d{\\bord1e6}e");
            var one = run(styled, "a").outline().thickness();
            assertTrue(one > 0);
            assertEquals(3 * one, run(styled, "b").outline().thickness(), 1e-9);
            assertEquals(StyledText.Outline.NONE.thickness(), run(styled, "c").outline().thickness());
            assertEquals(0, run(styled, "d").outline().thickness(), "a negative border keeps the reset one");
            assertEquals(0, run(styled, "e").outline().thickness());
        }

        @Test
        @DisplayName("color the border and set its alpha, black when the border has no color yet")
        void borderColors() {
            var styled = ass("{\\3a&H80&}a{\\3c&H0000FF&}b{\\3a&H00&}c{\\3c&Hzz&}d{\\3a&Hzz&}e");
            assertEquals(0x7F000000L, run(styled, "a").outline().color());
            assertEquals(0x7FFF0000L, run(styled, "b").outline().color(), "BGR order, the alpha kept");
            assertEquals(0xFFFF0000L, run(styled, "c").outline().color());
            assertEquals(0xFFFF0000L, run(styled, "d").outline().color(), "an invalid color is ignored");
            assertEquals(0xFFFF0000L, run(styled, "e").outline().color());
        }

        @Test
        @DisplayName("offset shadows on both axes or one, reset them, and color them")
        void shadows() {
            var styled = ass("{\\shad2}a{\\xshad3}b{\\yshad4}c{\\shad}d{\\shad1e6}e{\\4a&H80&}f{\\4c&H00FF00&}g"
                    + "{\\4c&Hqq&\\4a&Hqq&}h");
            var a = run(styled, "a").shadow();
            assertEquals(a.x(), a.y());
            assertTrue(a.x() > 0);
            var b = run(styled, "b").shadow();
            assertEquals(1.5 * a.x(), b.x(), 1e-9);
            assertEquals(a.y(), b.y(), 1e-9);
            var c = run(styled, "c").shadow();
            assertEquals(b.x(), c.x(), 1e-9);
            assertEquals(2 * a.y(), c.y(), 1e-9);
            assertFalse(run(styled, "d").shadow().present());
            assertFalse(run(styled, "e").shadow().present());
            assertEquals(0x7F000000L, run(styled, "f").shadow().color());
            assertEquals(0x7F00FF00L, run(styled, "g").shadow().color());
            assertEquals(0x7F00FF00L, run(styled, "h").shadow().color());
        }

        @Test
        @DisplayName("make text translucent with \\alpha, white when no color is set")
        void alpha() {
            var styled = ass("{\\alpha&H80&}a{\\c&H0000FF&}b{\\1a&Hxx&}c{\\c}d");
            assertEquals(0x7FFFFFFFL, run(styled, "a").color());
            assertEquals(0x7FFF0000L, run(styled, "b").color());
            assertEquals(0x7FFF0000L, run(styled, "c").color());
            assertEquals(StyledText.NO_COLOR, run(styled, "d").color(), "\\c restores the base color");
        }
    }

    @Nested
    @DisplayName("text")
    class Text {
        @Test
        @DisplayName("set sizes absolutely and relatively, and fall back to the base size")
        void sizes() {
            var styled = ass("{\\fs+2}a{\\fs20}b{\\fs+5}c{\\fs-30}d{\\fs40}e{\\fs0}f{\\fsx}g");
            assertTrue(Double.isNaN(run(styled, "a").size()), "a relative size needs a size to scale");
            var b = run(styled, "b").size();
            assertEquals(1.5 * b, run(styled, "c").size(), 1e-9);
            assertTrue(Double.isNaN(run(styled, "d").size()), "a size scaled below zero is the base size");
            assertEquals(2 * b, run(styled, "e").size(), 1e-9);
            assertTrue(Double.isNaN(run(styled, "f").size()));
            assertTrue(Double.isNaN(run(styled, "g").size()));
        }

        @Test
        @DisplayName("turn styles on by value or weight and back to the base without an argument")
        void bits() {
            var styled = ass("{\\b700}a{\\b}b{\\i1\\u1\\s1}c{\\i\\u\\s}d{\\b400}e");
            assertEquals(StyledText.BOLD, run(styled, "a").style());
            assertEquals(0, run(styled, "b").style());
            assertEquals(StyledText.ITALIC | StyledText.UNDERLINE | StyledText.STRIKEOUT, run(styled, "c").style());
            assertEquals(0, run(styled, "d").style());
            assertEquals(0, run(styled, "e").style());
        }

        @Test
        @DisplayName("place text by numpad and legacy alignments and positions, and ignore invalid ones")
        void placement() {
            assertEquals(8, ass("{\\a6}x").alignment(), "legacy 6 is top center");
            assertEquals(4, ass("{\\a9}x").alignment(), "legacy 9 is middle left");
            assertEquals(0, ass("{\\a0}x").alignment());
            assertEquals(0, ass("{\\a12}x").alignment());
            var placed = ass("{\\pos(192,144)}x");
            assertEquals(0.5, placed.x(), 1e-9);
            assertEquals(0.5, placed.y(), 1e-9);
            assertFalse(ass("{\\pos(x,1)}x").hasPosition());
            assertFalse(ass("{\\pos(1)}x").hasPosition());
            assertTrue(ass("{\\move(10,20,30,40)}x").hasPosition());
        }

        @Test
        @DisplayName("count karaoke from the durations, skipping zero and negative ones")
        void karaoke() {
            var styled = ass("{\\k50}a{\\k0}b{\\k-5}c{\\kf25}d");
            assertEquals(0, run(styled, "a").karaoke());
            assertEquals(500_000, run(styled, "b").karaoke());
            assertEquals(500_000, run(styled, "c").karaoke());
            assertEquals(500_000, run(styled, "d").karaoke());
        }

        @Test
        @DisplayName("skip comments in braces, nested parentheses and text after an argument")
        void structure() {
            var styled = ass("{a comment}a{\\t(0,100,\\clip(1,2,3,4))\\b1}b{\\b1 trailing\\i1}c{\\}d");
            assertEquals("abcd", styled.plain());
            assertEquals(StyledText.BOLD, run(styled, "b").style());
            assertEquals(StyledText.BOLD | StyledText.ITALIC, run(styled, "c").style());
        }
    }

    @Nested
    @DisplayName("writing")
    class Writing {
        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"{\\bord2\\3c&H0000FF&}bordered{\\bord0}plain",
                "{\\shad2\\4c&H00FF00&}shadowed{\\shad0}plain",
                "{\\c&H0000FF&}red{\\alpha&H80&}translucent{\\c&H00FF00&}green",
                "{\\fnFace\\fs30}big{\\fs10}small{\\fn}base",
                "{\\b1}bold{\\b0\\i1}italic{\\i0\\u1\\s1}decorated",
                "{\\an8\\k50}one{\\k30}two{\\k20}three",
                "{\\pos(100,200)}placed"})
        @DisplayName("write runs that read back the same")
        void roundTrip(String text) {
            var styled = ass(text);
            var written = Markup.write(styled, SubtitleMarkup.ASS, CONTEXT);
            var again = ass(written);
            assertEquals(styled.plain(), again.plain(), written);
            assertEquals(styled.runs().size(), again.runs().size(), written);
            for (var index = 0; index < styled.runs().size(); index++) {
                var a = styled.runs().get(index);
                var b = again.runs().get(index);
                assertEquals(a.style(), b.style(), written);
                assertEquals(a.color(), b.color(), written);
                assertEquals(a.font(), b.font(), written);
                assertEquals(a.size(), b.size(), 0.01, written);
                assertEquals(a.outline().thickness(), b.outline().thickness(), 0.01, written);
                if (a.outline().thickness() > 0) {
                    // the color of a border of no thickness is not drawn, so it need not be written
                    assertEquals(a.outline().color(), b.outline().color(), written);
                }
                assertEquals(a.shadow().present(), b.shadow().present(), written);
            }
            assertEquals(styled.alignment(), again.alignment(), written);
            assertEquals(styled.hasPosition(), again.hasPosition(), written);
        }
    }
}

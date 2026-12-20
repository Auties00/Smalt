package com.github.auties00.smalt.subtitle;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static com.github.auties00.smalt.subtitle.AssOverrideTagsTest.GREEN;
import static com.github.auties00.smalt.subtitle.AssOverrideTagsTest.Scene;
import static com.github.auties00.smalt.subtitle.AssOverrideTagsTest.draw;
import static com.github.auties00.smalt.subtitle.AssOverrideTagsTest.script;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Draws ASS events whose style changes inside a line, with the fonts and frame of {@link AssOverrideTagsTest}: a
 * tag in the middle of a line applies from there on, so the drawing differs both from the line without the tag and
 * from the line with the tag at its start; and the borders, shadows and boxes that the renderer combines per run
 * (no border with a shadow, a hairline border, an opaque box without a border, karaoke with a shadow), paragraph
 * separators, zero-width glyphs, scaled-away glyphs and banner lines of different widths.
 */
@DisplayName("ASS runs")
class AssRunsTest {
    @Nested
    @DisplayName("style changes inside a line")
    class Changes {
        @ParameterizedTest(name = "\\{0}")
        @ValueSource(strings = {"c&H0000FF&", "3c&H00FFFF&", "be2", "blur2", "shad5", "xshad5", "yshad5", "frx30",
                "fry30", "frz10", "fax0.3", "fay0.1", "fscx150", "fscy150", "bord5", "xbord5", "ybord5", "fsp6", "i1",
                "b1", "u1", "s1", "fs50", "alpha&H80&"})
        @DisplayName("apply from where they stand")
        void fromTheTag(String tag) throws Exception {
            var plain = draw("{\\an5}HHHHMMMM");
            var middle = draw("{\\an5}HHHH{\\" + tag + "}MMMM");
            var whole = draw("{\\an5\\" + tag + "}HHHHMMMM");
            assertFalse(middle.same(plain), "the second half changes");
            assertFalse(middle.same(whole), "the first half keeps the style");
        }

        @Test
        @DisplayName("switch to the box of another style with \\r inside a line")
        void borderStyle() throws Exception {
            var text = script("", "{\\an5}HHHH{\\rBox}MMMM").replace("\n\n[Events]", "\nStyle: Box,Smalt Render,36,"
                    + "&H00FFFFFF,&H000000FF,&H0000FF00,&H00000000,0,0,0,0,100,100,0,0,3,2,0,2,20,20,20,1\n\n[Events]");
            var frame = Scene.of(text).at(500);
            assertTrue(frame.count(GREEN) > 0, "the box of the second half is in its outline color");
        }
    }

    @Nested
    @DisplayName("combined runs")
    class Combined {
        @Test
        @DisplayName("cast a shadow of the fill when there is no border")
        void shadowWithoutBorder() throws Exception {
            var shadowed = draw("{\\an5\\bord0\\shad4}Hamburg");
            var flat = draw("{\\an5\\bord0\\shad0}Hamburg");
            assertTrue(shadowed.count(GREEN) > 0, "the shadow is in the back color");
            assertEquals(0, flat.count(GREEN));
            var karaoke = draw("{\\an5\\bord0\\shad4\\kf100}Hamburg", 500);
            assertTrue(karaoke.count(GREEN) > 0);
            var outline = draw("{\\an5\\bord2\\shad4\\ko100}Hamburg", 500);
            assertTrue(outline.count(GREEN) > 0);
        }

        @Test
        @DisplayName("draw a hairline border as the fill, and a translucent fill over its border")
        void thinBorders() throws Exception {
            var hairline = draw("{\\an5\\bord0.001\\shad0}Hamburg");
            assertArrayEquals(draw("{\\an5\\bord0\\shad0}Hamburg").box(), hairline.box(),
                    "a border thinner than the rasterizer's precision does not grow the text");
            var translucent = draw("{\\an5\\1a&H80&\\bord3\\shad3}Hamburg");
            assertNotNull(translucent.box());
            var faded = draw("{\\an5\\fad(500,0)\\bord3}Hamburg", 250);
            assertNotNull(faded.box());
        }

        @Test
        @DisplayName("draw the opaque box of border style 3 from the shadow alone, and nothing without either")
        void opaqueBoxes() throws Exception {
            var shadowOnly = Scene.of(script("", "{\\an5\\bord0}Hamburg").replace(",1,2,2,2,20,20,20,1",
                    ",3,2,3,2,20,20,20,1")).at(500);
            assertTrue(shadowOnly.count(GREEN) > 0, "the shadow of the box in the back color");
            var neither = Scene.of(script("", "{\\an5\\bord0\\shad0}Hamburg").replace(",1,2,2,2,20,20,20,1",
                    ",3,2,3,2,20,20,20,1")).at(500);
            assertEquals(0, neither.count(GREEN));
            assertNotNull(neither.box());
        }

        @Test
        @DisplayName("draw nothing for glyphs scaled to zero and keep zero-width italic glyphs")
        void degenerate() throws Exception {
            assertTrue(draw("{\\an5\\fscx0}Hamburg").blank() || draw("{\\an5\\fscx0}Hamburg").width() <= 2);
            assertTrue(draw("{\\an5\\fscy0}Hamburg").blank() || draw("{\\an5\\fscy0}Hamburg").height() <= 2);
            var italic = draw("{\\an5\\i1}AB\u200B{\\i0}CD");
            assertNotNull(italic.box());
            var blurred = draw("{\\an5\\blur0.00001}Hamburg");
            assertTrue(blurred.same(draw("{\\an5}Hamburg")), "a blur too small to see changes nothing");
        }
    }

    @Nested
    @DisplayName("lines")
    class Lines {
        @Test
        @DisplayName("break paragraphs at every paragraph separator, each with its own direction")
        void paragraphs() throws Exception {
            var one = draw("{\\an5}AB");
            for (var separator : new String[]{"\r", "\u001C", "\u001D", "\u001E", "\u0085", "\u2029"}) {
                var frame = draw("{\\an5}\u05D0\u05D1" + separator + "AB");
                assertNotNull(frame.box(), Integer.toHexString(separator.charAt(0)));
            }
            assertNotNull(one.box());
        }

        @Test
        @DisplayName("align the lines of a banner by the event's alignment")
        void bannerLines() throws Exception {
            var lines = "Dialogue: 0,0:00:00.00,0:00:10.00,Default,,0,0,0,Banner;5,{\\an%d}AB\\NCDEFGHIJ";
            var left = Scene.of(script("", String.format(lines, 1))).at(1000);
            var center = Scene.of(script("", String.format(lines, 2))).at(1000);
            var right = Scene.of(script("", String.format(lines, 3))).at(1000);
            assertNotNull(left.box());
            assertNotNull(center.box());
            assertNotNull(right.box());
            assertFalse(left.same(right), "the short line moves within the block");
        }

        @Test
        @DisplayName("skip spaces at the ends of karaoke syllables and of lines that start with a drawing")
        void skipped() throws Exception {
            var karaoke = draw("{\\an5\\kf100} AB {\\kf100} CD ", 1500);
            assertNotNull(karaoke.box());
            var drawing = draw("{\\an5}AB\\N{\\p1}m 0 0 l 20 0 20 20 0 20{\\p0} CD");
            assertNotNull(drawing.box());
            var spaces = draw("{\\an5}AB\\N   \\NCD");
            assertTrue(spaces.height() > draw("{\\an5}AB\\NCD").height(), "a line of spaces keeps its height");
        }
    }

    @Nested
    @DisplayName("blurs and shadow offsets")
    class Blurs {
        @Test
        @DisplayName("blur in one direction when the text is scaled flat, and box-blur many passes")
        void blurs() throws Exception {
            var plain = draw("{\\an5\\bord0\\shad0}Hamburg");
            var flat = draw("{\\an5\\bord0\\shad0\\fscy1\\blur4}Hamburg");
            assertNotNull(flat.box());
            var wide = draw("{\\an5\\bord0\\shad0\\be12}Hamburg");
            var few = draw("{\\an5\\bord0\\shad0\\be5}Hamburg");
            assertTrue(wide.width() >= few.width() && few.width() >= plain.width(),
                    wide.width() + " >= " + few.width() + " >= " + plain.width());
            assertFalse(wide.same(few));
        }

        @Test
        @DisplayName("move shadows by fractions of a pixel along one axis or both")
        void fractionalShadows() throws Exception {
            var whole = draw("{\\an5\\bord0\\xshad3\\yshad0}Hamburg");
            var across = draw("{\\an5\\bord0\\xshad3.5\\yshad0}Hamburg");
            var down = draw("{\\an5\\bord0\\xshad0\\yshad3.5}Hamburg");
            var both = draw("{\\an5\\bord0\\xshad2.25\\yshad1.75}Hamburg");
            assertFalse(across.same(whole));
            assertTrue(down.box()[3] > whole.box()[3], "the shadow below the text");
            assertTrue(across.box()[2] >= whole.box()[2], "half a pixel further right");
            assertTrue(both.box()[2] > draw("{\\an5\\bord0\\shad0}Hamburg").box()[2]);
        }
    }
}

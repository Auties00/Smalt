package com.github.auties00.smalt.subtitle;

import com.github.auties00.smalt.image.ColorRange;
import com.github.auties00.smalt.image.MatrixCoefficients;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import static com.github.auties00.smalt.subtitle.AssOverrideTagsTest.Frame;
import static com.github.auties00.smalt.subtitle.AssOverrideTagsTest.STYLE_FORMAT;
import static com.github.auties00.smalt.subtitle.AssOverrideTagsTest.Scene;
import static com.github.auties00.smalt.subtitle.AssOverrideTagsTest.draw;
import static com.github.auties00.smalt.subtitle.AssOverrideTagsTest.fonts;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Draws ASS and SSA scripts whose headers write their values in the forms libass accepts: numbers with signs,
 * exponents and trailing text, integers in hexadecimal after {@code &H} or {@code 0x}, style names with an asterisk,
 * styles without a name or a font, SSA styles with their alignment numbers and alpha level, reordered style formats,
 * kerning, and override tags whose arguments carry signs, blanks and exponents; and reads the {@code YCbCr Matrix}
 * values, each compared with the plainly written equivalent.
 */
@DisplayName("ASS headers")
class AssHeaderTest {
    static final String PLAIN_STYLE = "Style: Default,Smalt Render,36,&H00FFFFFF,&H000000FF,&H00FF0000,&H0000FF00,0,0,"
            + "0,0,100,100,0,0,1,2,2,2,20,20,20,1";

    static String script(String info, String format, String style, String text) {
        return "[Script Info]\nScriptType: v4.00+\nPlayResX: 384\nPlayResY: 288\n" + info + "\n[V4+ Styles]\n"
                + format + "\n" + style + "\n\n[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, "
                + "MarginV, Effect, Text\nDialogue: 0,0:00:00.00,0:00:10.00,Default,,0,0,0,," + text + "\n";
    }

    static Frame frame(String script) throws Exception {
        return Scene.of(script).at(500);
    }

    static Frame styled(String style) throws Exception {
        return frame(script("", STYLE_FORMAT, style, "{\\an5}Hamburg"));
    }

    @Nested
    @DisplayName("values")
    class Values {
        @ParameterizedTest(name = "{0}")
        @CsvSource(delimiter = '|', value = {
                "Style: Default,Smalt Render,3.6e1,&H00FFFFFF,&H000000FF,&H00FF0000,&H0000FF00,0,0,0,0,100,100,0,0,"
                        + "1,2,2,2,20,20,20,1",
                "Style: Default,Smalt Render,+36,&H00FFFFFF,&H000000FF,&H00FF0000,&H0000FF00,0,0,0,0,100,100,0,0,1,2,"
                        + "2,2,20,20,20,1",
                "Style: Default,Smalt Render,36px,&H00FFFFFF,&H000000FF,&H00FF0000,&H0000FF00,0,0,0,0,1E2,100,0,0,1,"
                        + "2,2,2,20,20,20,1",
                "Style: Default,Smalt Render,360e-1,&H00FFFFFF,&H000000FF,&H00FF0000,&H0000FF00,0,0,0,0,100.,100,0,"
                        + "0,1,2,2,2,20,20,20,1",
                "Style: *Default,Smalt Render,36,&HFFFFFF,0x000000FF,&hFF0000,0xFF00,0,0,0,0,100,100,0,0,1,2,2,0x2,"
                        + "20,20,20,1",
                "Style: Default,Smalt Render,36,16777215,255,16711680,65280,0,0,0,0,100,100,0,0,1,2,2,2,20,20,20,1"})
        @DisplayName("read numbers, colors and names in every form libass reads")
        void same(String style) throws Exception {
            assertTrue(styled(PLAIN_STYLE).same(styled(style)), style);
        }

        @Test
        @DisplayName("read invalid numbers as zero and keep VSFilter's -1 as true")
        void invalid() throws Exception {
            var plain = styled(PLAIN_STYLE);
            assertTrue(styled(PLAIN_STYLE.replace(",0,0,0,0,100,100,", ",-1,0,0,0,100,100,")).same(
                    styled(PLAIN_STYLE.replace(",0,0,0,0,100,100,", ",1,0,0,0,100,100,"))), "-1 is bold");
            var noOutline = styled(PLAIN_STYLE.replace(",1,2,2,2,20", ",1,x,2,2,20"));
            assertTrue(noOutline.same(styled(PLAIN_STYLE.replace(",1,2,2,2,20", ",1,0,2,2,20"))));
            assertFalse(noOutline.same(plain));
            var empty = styled(PLAIN_STYLE.replace("Smalt Render,36", "Smalt Render,"));
            assertTrue(empty.blank() || !empty.same(plain), "a size of zero");
            var unnamed = frame(script("", STYLE_FORMAT, PLAIN_STYLE.replace("Style: Default,", "Style: ,"),
                    "{\\an5}Hamburg"));
            assertTrue(unnamed.same(plain), "a style without a name is the default style");
        }

        @Test
        @DisplayName("read reordered and shortened style formats")
        void formats() throws Exception {
            var reordered = script("", "Format: Fontname, Name, Fontsize, PrimaryColour, Alignment, Outline, Shadow",
                    "Style: Smalt Render,Default,36,&H00FFFFFF,2,0,0", "{\\an5}Hamburg");
            var plain = styled(PLAIN_STYLE.replace(",1,2,2,2,20", ",1,0,0,2,20"));
            assertTrue(frame(reordered).box() != null);
            assertEquals(plain.box()[1], frame(reordered).box()[1], 2);
            var noFont = script("", "Format: Name, Fontsize", "Style: Default,36", "{\\an5}Hamburg");
            assertTrue(frame(noFont).box() != null, "a style without a font falls back to the default font");
        }

        @Test
        @DisplayName("kern pairs when the header asks for it")
        void kerning() throws Exception {
            var plain = frame(script("", STYLE_FORMAT, PLAIN_STYLE, "{\\an5}AVAVAV"));
            var kerned = frame(script("Kerning: yes\n", STYLE_FORMAT, PLAIN_STYLE, "{\\an5}AVAVAV"));
            var numeric = frame(script("Kerning: 1\n", STYLE_FORMAT, PLAIN_STYLE, "{\\an5}AVAVAV"));
            var off = frame(script("Kerning: no\n", STYLE_FORMAT, PLAIN_STYLE, "{\\an5}AVAVAV"));
            assertTrue(kerned.width() < plain.width(), kerned.width() + " < " + plain.width());
            assertTrue(numeric.same(kerned));
            assertTrue(off.same(plain));
        }
    }

    @Nested
    @DisplayName("SSA")
    class Ssa {
        static final String FORMAT = "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, "
                + "TertiaryColour, BackColour, Bold, Italic, BorderStyle, Outline, Shadow, Alignment, MarginL, "
                + "MarginR, MarginV, AlphaLevel, Encoding";

        static String ssa(int alignment, int alpha) {
            return "[Script Info]\nScriptType: v4.00\nPlayResX: 384\nPlayResY: 288\n\n[V4 Styles]\n" + FORMAT
                    + "\nStyle: Default,Smalt Render,36,16777215,255,16711680,65280,0,0,1,2,0," + alignment
                    + ",20,20,20," + alpha + ",1\n\n[Events]\nFormat: Marked, Start, End, Style, Name, MarginL, "
                    + "MarginR, MarginV, Effect, Text\nDialogue: Marked=0,0:00:00.00,0:00:10.00,Default,,0,0,0,,"
                    + "Hamburg\n";
        }

        @ParameterizedTest(name = "SSA alignment {0} is \\an{1}")
        @CsvSource({"1,1", "2,2", "3,3", "5,7", "6,8", "7,9", "9,4", "10,5", "11,6"})
        @DisplayName("place text by the SSA alignment numbers")
        void alignments(int alignment, int numpad) throws Exception {
            var drawn = frame(ssa(alignment, 0)).box();
            var expected = frame(script("", STYLE_FORMAT, PLAIN_STYLE.replace(",1,2,2,2,20", ",1,2,0,2,20"),
                    "{\\an" + numpad + "}Hamburg")).box();
            assertEquals(expected[1], drawn[1], 3, "row");
            assertEquals(expected[0], drawn[0], 3, "column");
        }

        @Test
        @DisplayName("apply the alpha level to every color but the shadow")
        void alphaLevel() throws Exception {
            var opaque = frame(ssa(2, 0));
            var translucent = frame(ssa(2, 128));
            assertFalse(opaque.same(translucent));
            assertTrue(frame(ssa(2, 255)).blank() || frame(ssa(2, 255)).count(0xFFFFFF) == 0);
        }
    }

    @Nested
    @DisplayName("tag arguments")
    class Arguments {
        @ParameterizedTest(name = "{0} = {1}")
        @CsvSource(delimiter = '|', value = {"\\fs3.6e1|\\fs36", "\\fs 36|\\fs36", "\\bord+4|\\bord4",
                "\\frz-1e1|\\frz-10", "\\fscx1.5E2|\\fscx150", "\\an +8|\\an8", "\\b +1|\\b1", "\\blur.5|\\blur0.5",
                "\\fsp1e|\\fsp1", "\\fax.2e+0|\\fax0.2", "\\an\t8|\\an8", "\\c&HFF&|\\c&H0000FF&",
                "\\be 2x|\\be2", "\\alpha&H80|\\alpha&H80&"})
        @DisplayName("read signs, blanks, exponents and trailing text")
        void same(String written, String plain) throws Exception {
            assertTrue(draw("{\\an5" + plain + "}Hamburg").same(draw("{\\an5" + written + "}Hamburg")), written);
        }
    }

    @Nested
    @DisplayName("YCbCr matrix")
    class Matrix {
        @ParameterizedTest(name = "{0}")
        @CsvSource({"TV.601,BT601,LIMITED", "PC.601,BT601,FULL", "TV.709,BT709,LIMITED", "PC.709,BT709,FULL",
                "TV.FCC,FCC,LIMITED", "PC.FCC,FCC,FULL", "TV.240M,SMPTE240M,LIMITED", "PC.240M,SMPTE240M,FULL",
                "Unknown,BT601,LIMITED", "PC.709 and more text,BT601,LIMITED"})
        @DisplayName("read the matrix and range of the header")
        void matrices(String value, MatrixCoefficients matrix, ColorRange range) throws Exception {
            var header = script("YCbCr Matrix: " + value + "\n", STYLE_FORMAT, PLAIN_STYLE, "x")
                    .getBytes(StandardCharsets.UTF_8);
            var renderer = SubtitleRenderer.create(SubtitleStyle.of(fonts().getFirst()), SubtitleMarkup.ASS, header,
                    fonts());
            var color = renderer.colorMatrix().orElseThrow();
            assertEquals(matrix, color.matrix());
            assertEquals(range, color.range());
        }

        @Test
        @DisplayName("use the colors as written for None, and give no matrix for another markup")
        void none() throws Exception {
            var header = script("YCbCr Matrix: None\n", STYLE_FORMAT, PLAIN_STYLE, "x")
                    .getBytes(StandardCharsets.UTF_8);
            assertEquals(Optional.empty(), SubtitleRenderer.create(SubtitleStyle.of(fonts().getFirst()),
                    SubtitleMarkup.ASS, header, fonts()).colorMatrix());
            assertEquals(Optional.empty(), SubtitleRenderer.create(SubtitleStyle.of(fonts().getFirst()),
                    SubtitleMarkup.SUBRIP, new byte[0], List.of()).colorMatrix());
        }
    }
}

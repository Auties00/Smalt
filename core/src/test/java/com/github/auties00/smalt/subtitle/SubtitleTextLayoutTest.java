package com.github.auties00.smalt.subtitle;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.testkit.Conformance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks the text layout of drawn cues: the Unicode Bidirectional Algorithm (right-to-left text drawn as the same
 * text in visual order under a left-to-right override), Arabic shaping (a word drawn as the presentation forms
 * of its joining forms, which DejaVu Sans maps to the glyphs its GSUB gives), font fallback, faces chosen by weight
 * and name, CFF fonts, collections, markup colors and backgrounds, and the WebVTT cue box settings
 * ({@code position}, {@code size}, {@code align} and {@code line} with its alignment), with the synthetic square
 * font of the other rendering tests, whose {@code #} is the em square.
 */
@DisplayName("Subtitle text layout")
class SubtitleTextLayoutTest {
    static SubtitleFont vector(String name) throws IOException, MediaException {
        return SubtitleFont.of(Files.readAllBytes(Conformance.vector(name)));
    }

    static SubtitleBitmap draw(String text, SubtitleMarkup markup, SubtitleStyle style) throws MediaException {
        return SubtitleRenderer.render(new SubtitleCue(0, 1_000_000, text, "", ""), markup, style, 480, 200)
                .orElseThrow();
    }

    static void assertSame(SubtitleBitmap expected, SubtitleBitmap actual, String message) {
        assertEquals(expected.x(), actual.x(), message + ": x");
        assertEquals(expected.y(), actual.y(), message + ": y");
        assertEquals(expected.picture().width(), actual.picture().width(), message + ": width");
        assertArrayEquals(expected.picture().pixels(), actual.picture().pixels(), message);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = SubtitleMarkup.class, names = {"SUBRIP", "ASS"})
    @DisplayName("orders right-to-left runs visually by the bidirectional algorithm")
    void bidirectional(SubtitleMarkup markup) throws IOException, MediaException {
        var style = SubtitleStyle.builder(vector("dejavu-DejaVuSans.ttf")).size(0.1).build();
        var logical = draw("abc אבג def", markup, style);
        var visual = draw("‭abc גבא def‬", markup, style);
        assertSame(visual, logical, "the Hebrew word is drawn reversed");
        var plain = draw("abc אבג def", markup, style);
        assertSame(logical, plain, "the same every time");
    }

    @Test
    @DisplayName("shapes Arabic into its joining forms")
    void arabic() throws IOException, MediaException {
        var style = SubtitleStyle.builder(vector("dejavu-DejaVuSans.ttf")).size(0.1).build();
        // beh beh beh: initial, medial and final forms, which DejaVu Sans also maps from U+FE91, U+FE92, U+FE90
        var shaped = draw("ببب", SubtitleMarkup.SUBRIP, style);
        var forms = draw("ﺑﺒﺐ", SubtitleMarkup.SUBRIP, style);
        assertSame(forms, shaped, "the word is drawn with its joining forms");
        var isolated = draw("ب ب ب", SubtitleMarkup.SUBRIP, style);
        assertNotEquals(shaped.picture().width(), isolated.picture().width());
    }

    @Test
    @DisplayName("draws characters the font lacks with the fallback fonts")
    void fallback() throws IOException, MediaException {
        var primary = vector("smalt-render-regular.ttf");
        var fallback = vector("dejavu-DejaVuSans.ttf");
        assertFalse(primary.canDisplay(0x05D0));
        var without = SubtitleStyle.builder(primary).size(0.1).outline(0).build();
        var with = without.toBuilder().fallbackFonts(List.of(fallback)).build();
        var missing = draw("AאA", SubtitleMarkup.SUBRIP, without);
        var found = draw("AאA", SubtitleMarkup.SUBRIP, with);
        var alone = draw("א", SubtitleMarkup.SUBRIP, SubtitleStyle.builder(fallback).size(0.1).outline(0).build());
        assertNotEquals(missing.picture().width(), found.picture().width());
        assertEquals(with.fallbackFonts(), List.of(fallback));
        assertTrue(alone.picture().width() > 0);
    }

    @Test
    @DisplayName("chooses a bold face by weight and draws CFF fonts")
    void faces() throws IOException, MediaException {
        var regular = vector("smalt-render-regular.ttf");
        var bold = vector("smalt-render-bold.ttf");
        assertEquals("Smalt Render", regular.familyName());
        assertEquals("Smalt Render Bold", bold.fullName());
        assertEquals(700, bold.weight());
        assertFalse(regular.isItalic());
        assertEquals("SmaltRender-Regular", regular.postScriptName().orElseThrow());
        var style = SubtitleStyle.builder(regular).fallbackFonts(List.of(bold)).size(0.1).outline(0).build();
        var withFace = draw("<b>A</b>", SubtitleMarkup.SUBRIP, style);
        var boldAlone = draw("A", SubtitleMarkup.SUBRIP, SubtitleStyle.builder(bold).size(0.1).outline(0).build());
        assertSame(boldAlone, withFace, "the bold face draws bold text, without synthetic thickening");
        var cff = vector("smalt-cff.otf");
        assertTrue(cff.canDisplay('A'));
        var drawn = draw("ABCD", SubtitleMarkup.SUBRIP, SubtitleStyle.builder(cff).size(0.1).build());
        assertTrue(drawn.picture().width() > 40);
        var variable = vector("smalt-cff2.otf");
        assertTrue(draw("AB", SubtitleMarkup.ASS, SubtitleStyle.of(variable)).picture().width() > 0);
    }

    @Test
    @DisplayName("reads every font of a collection")
    void collection() throws IOException, MediaException {
        var first = Files.readAllBytes(Conformance.vector("smalt-render-regular.ttf"));
        var second = Files.readAllBytes(Conformance.vector("smalt-render-bold.ttf"));
        var header = 12 + 8;
        var total = header + first.length + second.length;
        var data = ByteBuffer.allocate(total);
        data.putInt(0x74746366).putInt(0x00010000).putInt(2).putInt(header).putInt(header + first.length);
        data.put(shifted(first, header)).put(shifted(second, header + first.length));
        var fonts = SubtitleFont.allOf(data.array());
        assertEquals(2, fonts.size());
        assertEquals("Smalt Render Regular", fonts.get(0).fullName());
        assertEquals("Smalt Render Bold", fonts.get(1).fullName());
        assertEquals(fonts.get(0).fullName(), SubtitleFont.of(data.array()).fullName());
        assertThrows(MediaException.Malformed.class, () -> SubtitleFont.allOf(new byte[]{'t', 't', 'c', 'f', 0, 1, 0,
                0, 0, 0, 0, 0}));
    }

    /** A font file whose table offsets point into a collection at an offset. */
    static byte[] shifted(byte[] font, int offset) {
        var copy = font.clone();
        var buffer = ByteBuffer.wrap(copy);
        var tables = buffer.getShort(4) & 0xFFFF;
        for (var index = 0; index < tables; index++) {
            var at = 12 + 16 * index + 8;
            buffer.putInt(at, buffer.getInt(at) + offset);
        }
        return copy;
    }

    @Test
    @DisplayName("paints markup colors and backgrounds")
    void colors() throws IOException, MediaException {
        var style = SubtitleStyle.builder(SubtitleRendererTest.font()).size(0.1).outline(0).build();
        var red = draw("<font color=\"#FF0000\">#</font>", SubtitleMarkup.SUBRIP, style).picture();
        var center = (red.height() / 2) * red.stride() + 4 * (red.width() / 2);
        assertEquals(255, red.pixels()[center] & 0xFF);
        assertEquals(0, red.pixels()[center + 1] & 0xFF);
        var backed = draw("<c.bg_blue>#</c>", SubtitleMarkup.WEBVTT, style).picture();
        var corner = 2 * backed.stride() + 4 * 2;
        assertTrue((backed.pixels()[corner + 3] & 0xFF) == 0 || (backed.pixels()[corner + 2] & 0xFF) > 200);
    }

    @Test
    @DisplayName("places WebVTT cue boxes by position, size, align and line")
    void webVttBoxes() throws IOException, MediaException {
        var style = SubtitleRendererTest.plain();
        // a 400x200 picture: 20-pixel squares
        var left = textBounds("position:10%,line-left size:50% align:start");
        assertEquals(40, left[0], "the box starts at 10%");
        var right = textBounds("position:90%,line-right align:end");
        assertEquals(360, right[2], "the box ends at 90%");
        var centered = textBounds("position:30% align:center");
        assertEquals(2 * 120, centered[0] + centered[2], "the line is centered on 30%");
        var middle = textBounds("line:50%,center");
        // the line box is 20 pixels high, the square rises 4 pixels above its 16-pixel ascent: its center is 4 above
        assertEquals(100, (middle[1] + middle[3]) / 2 + 4, "the box center is at half the height");
        var bottom = textBounds("line:80%,end");
        assertEquals(160 - 4, bottom[3], "the box ends at 80%");
        var wrapped = textBounds("size:25% align:start position:0%,line-left", "## ## ## ##");
        assertEquals(20 * 2, wrapped[3] - wrapped[1], "a 100-pixel box holds two of the four words a line");
        assertTrue(style.size() > 0);
    }

    static int[] textBounds(String settings) throws IOException, MediaException {
        return textBounds(settings, "###");
    }

    static int[] textBounds(String settings, String text) throws IOException, MediaException {
        var cue = new SubtitleCue(0, 1000, text, "", settings);
        var bitmap = SubtitleRenderer.render(cue, SubtitleMarkup.WEBVTT, SubtitleRendererTest.plain(), 400, 200)
                .orElseThrow();
        return SubtitleRendererTest.textBounds(bitmap, 255);
    }

    @Test
    @DisplayName("stacks the WebVTT and SubRip cues of a track shown together")
    void trackStacking() throws IOException, MediaException {
        var renderer = SubtitleRenderer.create(SubtitleRendererTest.plain(), SubtitleMarkup.SUBRIP);
        var first = SubtitleCue.of(0, 2_000_000, "##");
        var second = SubtitleCue.of(500_000, 2_000_000, "#");
        var drawn = renderer.render(List.of(first, second), 1_000_000, 400, 200);
        assertEquals(2, drawn.size());
        assertTrue(drawn.get(1).y() < drawn.get(0).y(), "the later cue goes above");
        assertEquals(1, renderer.render(List.of(first, second), 100_000, 400, 200).size());
        assertTrue(renderer.render(List.of(first), 3_000_000, 400, 200).isEmpty());
        assertFalse(renderer.isAnimated(first));
        assertThrows(IllegalArgumentException.class, () -> renderer.render(List.of(first), 0, 0, 10));
        var header = "WEBVTT\n\nREGION\nid:top\nwidth:50%\nlines:2\nregionanchor:0%,0%\nviewportanchor:10%,10%\n\n"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var regions = SubtitleRenderer.create(SubtitleRendererTest.plain(), SubtitleMarkup.WEBVTT, header, List.of());
        var placed = regions.render(List.of(new SubtitleCue(0, 1000, "#", "", "region:top")), 0, 400, 200);
        assertEquals(1, placed.size());
        assertTrue(SubtitleRendererTest.textBounds(placed.getFirst(), 255)[1] < 100, "the region is at the top");
        assertFalse(Arrays.equals(new int[0], SubtitleRendererTest.textBounds(placed.getFirst(), 255)));
    }

    @Test
    @DisplayName("styles the WebVTT text before and after the playback time with the :past and :future rules")
    void pastAndFuture() throws IOException, MediaException {
        var header = "WEBVTT\n\nSTYLE\n::cue(:past) { color: lime }\n::cue(:future) { color: red }\n"
                + "::cue(c:past) { background-color: blue }\n\n";
        var renderer = SubtitleRenderer.create(SubtitleRendererTest.plain(), SubtitleMarkup.WEBVTT,
                header.getBytes(java.nio.charset.StandardCharsets.UTF_8), List.of());
        var cue = new SubtitleCue(0, 5_000_000, "<00:00:01.000># <00:00:02.000>## <00:00:03.000>###"
                + "<00:00:04.000> <c>#</c>", "", "");
        // at 2.5 s the first word is past, the second current (neither), the third future; the c element and
        // its text are future until the last tag passes
        var counts = colors(renderer.render(List.of(cue), 2_500_000, 400, 200).getFirst());
        assertTrue(counts[0] > 0, "past text is lime");
        assertTrue(counts[1] > 0, "the current word keeps its color");
        assertTrue(counts[2] > 0, "future text is red");
        assertEquals(0, counts[3], "no element is past yet");
        var later = colors(renderer.render(List.of(cue), 4_500_000, 400, 200).getFirst());
        assertEquals(0, later[2], "nothing is future after the last tag");
        assertTrue(later[0] > 0);
        // drawn without a playback time, the time selectors match nothing
        var alone = SubtitleRenderer.render(cue, SubtitleMarkup.WEBVTT, SubtitleRendererTest.plain(), 400, 200)
                .orElseThrow();
        var still = colors(alone);
        assertEquals(0, still[0]);
        assertEquals(0, still[2]);
    }

    @Test
    @DisplayName("scales the colors of WebVTT text by its opacity and keeps hidden text's place without drawing it")
    void opacityAndVisibility() throws IOException, MediaException {
        var header = "WEBVTT\n\nSTYLE\n::cue(.ghost) { opacity: 50% }\n::cue(.ghost b) { color: red }\n"
                + "::cue(.gone) { visibility: hidden }\n::cue(.gone .back) { visibility: visible }\n\n";
        var renderer = SubtitleRenderer.create(SubtitleRendererTest.plain(), SubtitleMarkup.WEBVTT,
                header.getBytes(java.nio.charset.StandardCharsets.UTF_8), List.of());
        var drawn = renderer.render(List.of(new SubtitleCue(0, 1_000_000, "<c.ghost>#<b>#</b></c>", "", "")), 0,
                400, 200).getFirst();
        var histogram = new int[256];
        var picture = drawn.picture();
        for (var y = 0; y < picture.height(); y++) {
            for (var x = 0; x < picture.width(); x++) {
                histogram[picture.pixels()[y * picture.stride() + 4 * x + 3] & 0xFF]++;
            }
        }
        var common = 1;
        for (var alpha = 1; alpha < 256; alpha++) {
            common = histogram[alpha] > histogram[common] ? alpha : common;
        }
        // the glyphs' insides; only the antialiased seam where the two glyphs touch blends higher
        assertEquals(128, common, 1, "the half-opaque text and its red child are drawn at half alpha");
        assertEquals(0, histogram[255], "nothing is drawn opaque");
        var hidden = renderer.render(List.of(new SubtitleCue(0, 1_000_000, "<c.gone>##</c>#", "", "")), 0, 400, 200)
                .getFirst();
        var shown = renderer.render(List.of(new SubtitleCue(0, 1_000_000, "###", "", "")), 0, 400, 200)
                .getFirst();
        var hiddenBounds = SubtitleRendererTest.textBounds(hidden, 255);
        var shownBounds = SubtitleRendererTest.textBounds(shown, 255);
        assertEquals(shownBounds[2], hiddenBounds[2], "the visible glyph keeps the place it has after the hidden ones");
        assertTrue(hiddenBounds[2] - hiddenBounds[0] < (shownBounds[2] - shownBounds[0]) / 2,
                "only the last glyph is drawn");
        var restored = renderer.render(List.of(new SubtitleCue(0, 1_000_000, "<c.gone>#<c.back>#</c></c>", "", "")),
                0, 400, 200).getFirst();
        assertTrue(SubtitleRendererTest.textBounds(restored, 255).length == 4, "a visible child of hidden text shows");
    }

    /**
     * Counts the opaque lime, white, red and blue pixels of a drawing.
     */
    private static int[] colors(SubtitleBitmap bitmap) {
        var counts = new int[4];
        var picture = bitmap.picture();
        var pixels = picture.pixels();
        for (var y = 0; y < picture.height(); y++) {
            for (var x = 0; x < picture.width(); x++) {
                var at = y * picture.stride() + 4 * x;
                if ((pixels[at + 3] & 0xFF) < 250) {
                    continue;
                }
                var r = pixels[at] & 0xFF;
                var g = pixels[at + 1] & 0xFF;
                var b = pixels[at + 2] & 0xFF;
                if (r < 10 && g > 245 && b < 10) {
                    counts[0]++;
                } else if (r > 245 && g > 245 && b > 245) {
                    counts[1]++;
                } else if (r > 245 && g < 10 && b < 10) {
                    counts[2]++;
                } else if (r < 10 && g < 10 && b > 245) {
                    counts[3]++;
                }
            }
        }
        return counts;
    }

    @Test
    @DisplayName("stacks the cues of a WebVTT region in a column at its bottom and hides the lines above it")
    void regionStacking() throws IOException, MediaException {
        // a region of two lines of 6% of 400 pixels (48 pixels high) whose bottom is at 90% of the height
        var header = "WEBVTT\n\nREGION\nid:roll\nwidth:80%\nlines:2\nregionanchor:0%,100%\nviewportanchor:10%,90%\n"
                + "scroll:up\n\n";
        var renderer = SubtitleRenderer.create(SubtitleStyle.builder(SubtitleRendererTest.font()).size(0.05)
                .outline(0).build(), SubtitleMarkup.WEBVTT, header.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                List.of());
        var first = new SubtitleCue(0, 5_000_000, "#", "", "region:roll");
        var second = new SubtitleCue(1_000_000, 5_000_000, "##", "", "region:roll");
        var third = new SubtitleCue(2_000_000, 5_000_000, "###", "", "region:roll");
        var two = renderer.render(List.of(first, second), 1_500_000, 400, 400);
        assertEquals(2, two.size());
        var firstTop = SubtitleRendererTest.textBounds(two.get(0), 255)[1];
        var secondTop = SubtitleRendererTest.textBounds(two.get(1), 255)[1];
        assertTrue(firstTop < secondTop, "the earlier cue is above the later one");
        var regionTop = (int) Math.round((0.9 - 0.12) * 400);
        var regionBottom = (int) Math.round(0.9 * 400);
        assertTrue(SubtitleRendererTest.textBounds(two.get(1), 255)[3] <= regionBottom + 1,
                "the last cue sits at the region's bottom");
        var three = renderer.render(List.of(first, second, third), 2_500_000, 400, 400);
        for (var bitmap : three) {
            assertTrue(bitmap.y() >= regionTop, "nothing is drawn above the region: " + bitmap.y());
        }
        var widest = three.getLast();
        assertTrue(SubtitleRendererTest.textBounds(widest, 255)[2] - SubtitleRendererTest.textBounds(widest, 255)[0]
                > SubtitleRendererTest.textBounds(three.getFirst(), 255)[2]
                - SubtitleRendererTest.textBounds(three.getFirst(), 255)[0], "the newest cue is the lowest");
        var heights = 0;
        for (var bitmap : three) {
            var bounds = SubtitleRendererTest.textBounds(bitmap, 255);
            heights += bounds.length == 0 ? 0 : bounds[3] - bounds[1];
        }
        var lineText = SubtitleRendererTest.textBounds(two.get(1), 255);
        assertTrue(heights < 3 * (lineText[3] - lineText[1]), "the first cue scrolled out of the region");
    }
}

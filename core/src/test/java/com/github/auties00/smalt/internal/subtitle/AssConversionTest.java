package com.github.auties00.smalt.internal.subtitle;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the conversion of script headers between ASS and SSA (the SubStation Alpha v4.00+ Script Format) in the
 * shapes real headers take: lines before the first section, no {@code ScriptType} line, no final line feed, two style
 * sections, the first a {@code [V4++ Styles]} with a comment between its styles, styles with fewer fields than the
 * format, invalid colors, underline and strikeout; and the descriptive fields written into a header without a
 * {@code [Script Info]} section or with comments after its title.
 */
@DisplayName("ASS and SSA conversion")
class AssConversionTest {
    @Test
    @DisplayName("converts headers with stray lines, two style sections and short styles to SSA")
    void toSsa() {
        var header = "; written by hand\n[Script Info]\nTitle: x\n\n[V4++ Styles]\nFormat: Name, Fontname, Underline, "
                + "StrikeOut, PrimaryColour\nStyle: A,Face,-1,1,&H00FF0000\n; a comment between styles\n"
                + "Style: B,,0,0,notacolor\n\n[V4 Styles]\n; a second style section\n\n[Events]\nFormat: Layer, Start, "
                + "End, Style, Text\nDialogue: 0,0:00:01.00,0:00:02.00,A,x";
        var ssa = AssScript.convert(header, true);
        assertTrue(ssa.startsWith("; written by hand\n[Script Info]\nTitle: x\nScriptType: v4.00\n"), ssa);
        assertEquals(1, ssa.split("\\[V4 Styles]", -1).length - 1, "one style section");
        assertFalse(ssa.contains("[V4++ Styles]"), ssa);
        assertFalse(ssa.contains("; a second style section"), "the second style section is merged away");
        assertTrue(ssa.contains("; a comment between styles\n"), ssa);
        assertTrue(ssa.contains("Style: A,Face,20,16711680,16777215,16777215,16777215,0,0,1,0,0,2,0,0,0,0,1\n"),
                ssa);
        assertTrue(ssa.contains("Style: B,,20,notacolor,"), ssa);
        assertTrue(ssa.contains("Format: Marked, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text"),
                ssa);
        assertFalse(ssa.endsWith("\n"), "the missing final line feed stays missing");
        var back = AssScript.convert(ssa, false);
        assertTrue(back.contains("ScriptType: v4.00+"), back);
        assertTrue(back.contains("Style: A,Face,20,&H00FF0000,"), back);
        assertTrue(back.contains(",0,0,100,100,0,0,1,0,0,2,0,0,0,1\n"), back);
        assertEquals(ssa, AssScript.convert(ssa, true), "a header of the target type is kept");
    }

    @Test
    @DisplayName("keeps underline and strikeout on the way back to ASS from a style that had them")
    void decorations() {
        var ass = "[Script Info]\nScriptType: v4.00+\n\n[V4+ Styles]\nFormat: Name, Fontname, Fontsize, "
                + "PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, "
                + "ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, "
                + "Encoding\nStyle: D,Face,30,&H00FFFFFF,&H000000FF,&H00000000,&H00000000,0,0,-1,-1,100,100,0,0,1,2,2,"
                + "2,10,10,10,1\n";
        var script = AssScript.parse(ass);
        assertEquals(StyledText.UNDERLINE | StyledText.STRIKEOUT, script.style("D").style());
        var ssa = AssScript.convert(ass, true);
        assertTrue(ssa.contains("Style: D,Face,30,16777215,255,0,0,0,0,1,2,2,2,10,10,10,0,1\n"), ssa);
    }

    @Test
    @DisplayName("writes descriptive fields into headers without an info section or with comments after the title")
    void info() {
        var none = AssScript.withInfo("[V4+ Styles]\nFormat: Name\n", List.of("Title"), Map.of("Title", "New"));
        assertTrue(none.startsWith("[Script Info]\nTitle: New\n"), none);
        var commented = AssScript.withInfo("[Script Info]\n; first\n; second\nTitle: Old\nPlayResX: 384\n"
                + "[Events]\n", List.of("Title", "Original Script"), Map.of("Title", "New", "Original Script", "Me"));
        assertTrue(commented.startsWith("[Script Info]\n; first\n; second\n"), commented);
        assertTrue(commented.contains("Title: New\n"), commented);
        assertTrue(commented.contains("Original Script: Me\n"), commented);
        assertFalse(commented.contains("Old"), commented);
        assertTrue(commented.contains("PlayResX: 384\n[Events]"), commented);
        var empty = AssScript.withInfo("[Script Info]\n[]\nTitle: Old\n", List.of("Title"), Map.of());
        assertFalse(empty.contains("Title: Old"), empty);
    }
}

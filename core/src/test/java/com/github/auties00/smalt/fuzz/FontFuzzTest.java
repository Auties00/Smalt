package com.github.auties00.smalt.fuzz;

import com.code_intelligence.jazzer.junit.FuzzTest;
import com.github.auties00.smalt.subtitle.SubtitleCue;
import com.github.auties00.smalt.subtitle.SubtitleFont;
import com.github.auties00.smalt.subtitle.SubtitleMarkup;
import com.github.auties00.smalt.subtitle.SubtitleRenderer;
import com.github.auties00.smalt.subtitle.SubtitleStyle;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.fuzz.Fuzz;

/**
 * Fuzz target of the font reader of {@link SubtitleFont} (TrueType, CFF and CFF2 outlines, OpenType layout
 * tables): a font that reads draws a cue of styled, shaped and bidirectional text with every placement row, and
 * an ASS cue with a border, a shadow, a perspective rotation, synthetic bold and italic and a drawing, so the
 * outlines of the glyphs it maps are shaped, flattened, stroked and filled.
 */
class FontFuzzTest {
    @FuzzTest
    void font(byte[] data) throws Exception {
        var run = Fuzz.start("font");
        Throwing.ifPresent(run.value("read", () -> SubtitleFont.of(data)), font -> {
            var style = SubtitleStyle.builder(font).size(0.2).build();
            run.value("render", () -> SubtitleRenderer.render(SubtitleCue.of(0, 1,
                    "#T O <b>oB</b>\n<i>C H</i> <u>z</u> ffi بلا אָ é"),
                    SubtitleMarkup.SUBRIP, style, 96, 64)).ifPresent(bitmap -> run.output());
            run.value("ass", () -> SubtitleRenderer.render(SubtitleCue.of(0, 1,
                    "{\\bord2\\shad1\\frx20\\fscx150\\b1\\i1\\be1}AV ffi{\\p1}m 0 0 l 9 0 9 9{\\p0} بب"),
                    SubtitleMarkup.ASS, style, 96, 64)).ifPresent(bitmap -> run.output());
        });
    }
}

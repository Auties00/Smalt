package com.github.auties00.smalt.subtitle;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.testkit.subtitle.CaptionScript;
import com.github.auties00.smalt.track.Codec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Decodes the CEA-608 text channels T1 to T4 (CEA-608-E section 7, 47 CFR 15.119(f)) from caption scripts: Text
 * Restart and Resume Text Display, rows filled from the top of the text box, carriage returns that move down and
 * roll the box up from its last row, preamble address codes that set the attributes and indent but not the row, and
 * the separation of a data channel's text and caption data.
 */
@DisplayName("CEA-608 text mode")
class Cea608TextModeTest {
    static List<SubtitleCue> decode(CaptionService service, CaptionScript script, int frames) throws MediaException {
        return ClosedCaptionDecoderTest.decode(Codec.CEA_608, service, script.build(frames, 2));
    }

    static List<String> texts(List<SubtitleCue> cues) {
        return cues.stream().map(SubtitleCue::text).toList();
    }

    @Test
    @DisplayName("shows the rows of the text box from the top, one cue per carriage return")
    void rows() throws MediaException {
        var script = new CaptionScript().command(10, 1, 0x2A).text(12, 1, "First row").command(30, 1, 0x2D)
                .text(32, 1, "Second row").command(60, 1, 0x2D).command(90, 1, 0x2A);
        var cues = decode(CaptionService.cea608Text(1), script, 120);
        // the box still shows its rows after the last carriage return, until Text Restart erases it
        assertEquals(List.of("{\\an8}First row", "{\\an8}First row\nSecond row", "{\\an8}First row\nSecond row"),
                texts(cues));
        assertEquals(ClosedCaptionDecoderTest.micros(30), cues.get(0).endMicros());
        assertEquals(ClosedCaptionDecoderTest.micros(60), cues.get(1).endMicros());
        assertEquals(ClosedCaptionDecoderTest.micros(90), cues.get(2).endMicros());
        // the caption channel of the same data channel reads none of it
        assertEquals(List.of(), decode(CaptionService.cea608(1), script, 120));
    }

    @Test
    @DisplayName("keeps text and caption data of one data channel apart")
    void interleaved() throws MediaException {
        var script = new CaptionScript()
                .command(2, 1, 0x20).preamble(4, 1, 15, 0).text(6, 1, "Caption").command(14, 1, 0x2F)
                .command(20, 1, 0x2B).text(22, 1, "Text one").command(30, 1, 0x2D)
                .command(40, 1, 0x20).preamble(42, 1, 15, 0).text(44, 1, "Next").command(50, 1, 0x2F)
                .command(60, 1, 0x2B).text(62, 1, "Text two").command(70, 1, 0x2D)
                .command(80, 1, 0x2C);
        assertEquals(List.of("Caption", "Next"), texts(decode(CaptionService.cea608(1), script, 100)));
        assertEquals(List.of("{\\an8}Text one", "{\\an8}Text one\nText two", "{\\an8}Text one\nText two"),
                texts(decode(CaptionService.cea608Text(1), script, 100)));
    }

    @Test
    @DisplayName("rolls the text box up from its fifteenth row; a preamble address code keeps the row")
    void rollsUp() throws MediaException {
        var script = new CaptionScript().command(1, 3, 0x2A);
        var frame = 3;
        for (var row = 1; row <= 16; row++) {
            // a preamble address code of row 1 with an indent of 4 columns: the indent applies, the row does not
            script.preamble(frame, 3, 1, 0x10 | 1 << 1).text(frame + 2, 3, "Row " + row).command(frame + 6, 3, 0x2D);
            frame += 10;
        }
        var cues = decode(CaptionService.cea608Text(3), script, frame + 10);
        // a cue per carriage return, and the box after the last one
        assertEquals(17, cues.size());
        // the sixteenth row rolled the first one out; the carriage return after it rolls the second one out
        var full = cues.get(15).text().lines().toList();
        assertEquals(15, full.size(), cues.get(15).text());
        // a box whose text reaches the lower half of the screen has the default alignment
        assertEquals("Row 2", full.getFirst());
        assertEquals("Row 16", full.getLast());
        assertEquals("Row 3", cues.getLast().text().lines().findFirst().orElseThrow());
        assertEquals(List.of(), decode(CaptionService.cea608Text(4), script, frame + 10));
    }
}

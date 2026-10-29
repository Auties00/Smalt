package com.github.auties00.smalt.internal.caption;

import com.github.auties00.smalt.internal.subtitle.StyledText;
import com.github.auties00.smalt.testkit.subtitle.CaptionScript;
import com.github.auties00.smalt.track.Rational;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Decodes CEA-708 service blocks into styled text and checks the window and pen styles of CEA-708-E sections 8.4 to
 * 8.10 against the values the specification gives: the predefined window and pen styles of DefineWindow, the
 * attributes of SetWindowAttributes, SetPenAttributes and SetPenColor, print and scroll directions, word wrap, the
 * text tag of text not to be displayed, and the delay commands. Frames are 1001/30000 s long, the caption data rides
 * one packet per frame, and packets are sent 20 constructs at a time.
 */
@DisplayName("CEA-708 window and pen styles")
class Cea708DecoderTest {
    private static final Rational FRAME = new Rational(1001, 30000);

    /**
     * The scale and margin of the area windows are placed in: five percent of the frame on each side.
     */
    private static final double MARGIN = 0.05;
    private static final double SCALE = 0.9;

    private static final double STANDARD_SIZE = SCALE * StyledText.REFERENCE_HEIGHT / 15;

    record Cue(long start, long end, StyledText text) {
        String plain() {
            return text.plain();
        }
    }

    static byte[] bytes(int... values) {
        var result = new byte[values.length];
        for (var index = 0; index < values.length; index++) {
            result[index] = (byte) values[index];
        }
        return result;
    }

    static byte[] concat(byte[]... parts) {
        var out = new ByteArrayOutputStream();
        for (var part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    /**
     * Returns a DefineWindow command.
     *
     * @param window the window, 0 to 7
     * @param visible whether the window is visible
     * @param relative whether the anchor is in percent
     * @param vertical the vertical anchor
     * @param horizontal the horizontal anchor
     * @param anchor the anchor point, 0 to 8
     * @param rows the number of rows
     * @param columns the number of columns
     * @param windowStyle the predefined window style, 0 to 7
     * @param penStyle the predefined pen style, 0 to 7
     */
    static byte[] define(int window, boolean visible, boolean relative, int vertical, int horizontal, int anchor,
                         int rows, int columns, int windowStyle, int penStyle) {
        return bytes(0x98 + window, (visible ? 0x20 : 0) | 0x18, (relative ? 0x80 : 0) | vertical, horizontal,
                anchor << 4 | (rows - 1), columns - 1, windowStyle << 3 | penStyle);
    }

    static long micros(int frame) {
        return FRAME.toMicros(frame);
    }

    static List<Cue> decode(CaptionScript script, int frames) {
        var cues = new ArrayList<Cue>();
        var decoder = new Cea708Decoder(new CaptionTimeline((start, end, text) -> cues.add(new Cue(start, end,
                text))), 1);
        var data = script.build(frames, 20);
        for (var frame = 0; frame < frames; frame++) {
            decoder.decode(data[frame], micros(frame));
        }
        decoder.finish(micros(frames));
        return cues;
    }

    @Test
    @DisplayName("takes the predefined window and pen styles and the pen attributes and colors")
    void predefinedStyles() {
        // window style 2: pop-up without black background (transparent fill, left justified);
        // pen style 6: monospaced without serifs, no background
        var script = new CaptionScript()
                .service(2, 1, concat(define(0, true, true, 90, 50, 7, 1, 32, 2, 6), "Mono ".getBytes(),
                        // SetPenAttributes: large, normal offset, dialog; proportional without serifs, italic
                        bytes(0x90, 0x06, 0x84), "big ".getBytes(),
                        // SetPenColor: translucent yellow on a solid red background
                        bytes(0x91, 0xBC, 0x30, 0x00), "glow".getBytes()))
                .service(30, 1, bytes(0x8A, 0x01));
        var cues = decode(script, 40);
        assertEquals(1, cues.size(), cues.toString());
        var text = cues.getFirst().text();
        assertEquals("Mono big glow", text.plain());
        var runs = text.runs();
        assertEquals(3, runs.size(), runs.toString());
        var transparent = 0x00000000L;
        assertEquals(new StyledText.Run("Mono ", 0, StyledText.NO_COLOR, transparent, "Helvetica Monospaced",
                Double.NaN, StyledText.NO_KARAOKE), runs.get(0));
        assertEquals(new StyledText.Run("big ", StyledText.ITALIC, StyledText.NO_COLOR, transparent, "Arial",
                STANDARD_SIZE * 1.25, StyledText.NO_KARAOKE), runs.get(1));
        assertEquals(new StyledText.Run("glow", StyledText.ITALIC, 0x7FFFFF00L, 0xFFFF0000L, "Arial",
                STANDARD_SIZE * 1.25, StyledText.NO_KARAOKE), runs.get(2));
        // anchor point 7 (lower center), left justified: the left edge of the 32 columns, centered on the anchor
        assertEquals(1, text.alignment());
        assertEquals(MARGIN + SCALE * (50 / 99.0 - 32 / 42.0 / 2), text.x(), 1e-12);
        assertEquals(MARGIN + SCALE * (90 / 99.0), text.y(), 1e-12);
    }

    @Test
    @DisplayName("shows the window fill behind a transparent pen background, and keeps the default look unset")
    void windowFill() {
        var script = new CaptionScript()
                // window style 1, pen style 7: proportional without serifs, no background, at absolute (74, 104)
                .service(2, 1, concat(define(0, true, false, 74, 104, 7, 1, 20, 1, 7), "on fill".getBytes()))
                // SetWindowAttributes: translucent blue fill, centered
                .service(10, 1, bytes(0x97, 0x83, 0x00, 0x02, 0x00))
                // window style 3, pen style 1: centered pop-up, white on solid black
                .service(20, 1, define(0, true, false, 74, 104, 7, 1, 20, 3, 1))
                .service(21, 1, "plain".getBytes())
                .service(30, 1, bytes(0x8A, 0x01));
        var cues = decode(script, 40);
        assertEquals(List.of("on fill", "on fill", "on fillplain"), cues.stream().map(Cue::plain).toList());
        var first = cues.get(0).text();
        assertEquals(StyledText.NO_COLOR, first.runs().getFirst().background(),
                "the solid black window fill of window style 1, the default look");
        assertEquals("Arial", first.runs().getFirst().font());
        // anchor point 7 at absolute (74, 104) of the 75 by 210 grid, left justified
        assertEquals(1, first.alignment());
        assertEquals(MARGIN + SCALE * (104 / 209.0 - 20 / 42.0 / 2), first.x(), 1e-12);
        assertEquals(MARGIN + SCALE, first.y(), 1e-12);
        var second = cues.get(1).text();
        assertEquals(0x7F0000FFL, second.runs().getFirst().background());
        assertEquals(2, second.alignment(), "centered");
        assertEquals(MARGIN + SCALE * (104 / 209.0), second.x(), 1e-12);
        var third = cues.get(2).text();
        assertEquals(2, third.runs().size(), third.runs().toString());
        assertEquals("Arial", third.runs().getFirst().font(), "the text written before keeps its pen");
        assertEquals(StyledText.NO_COLOR, third.runs().getFirst().background(), "over the black fill of style 3");
        assertEquals(StyledText.Run.of("plain", 0), third.runs().getLast(), "pen style 1 is the default look");
    }

    @Test
    @DisplayName("prints right to left from the pen location, read in print order and justified right")
    void rightToLeft() {
        var script = new CaptionScript()
                .service(2, 1, concat(define(0, true, true, 0, 99, 2, 1, 6, 0, 0),
                        // SetWindowAttributes: solid black, print right to left, scroll bottom to top, right
                        bytes(0x97, 0x00, 0x00, 0x1D, 0x00), bytes(0x92, 0x00, 0x05), "abc".getBytes()))
                .service(30, 1, bytes(0x8A, 0x01));
        var cues = decode(script, 40);
        assertEquals(1, cues.size(), cues.toString());
        var text = cues.getFirst().text();
        assertEquals("abc", text.plain());
        assertEquals(9, text.alignment());
        assertEquals(MARGIN + SCALE, text.x(), 1e-12);
        assertEquals(MARGIN, text.y(), 1e-12);
    }

    @Test
    @DisplayName("wraps words that do not fit and scrolls the rows up at a carriage return on the last row")
    void wordWrap() {
        // window style 4: roll-up with word wrap; two rows of five columns
        var script = new CaptionScript()
                .service(2, 1, concat(define(0, true, true, 90, 50, 7, 2, 5, 4, 1), "one two three".getBytes()))
                .service(30, 1, bytes(0x8A, 0x01));
        var cues = decode(script, 40);
        assertEquals("two\nthree", cues.getLast().plain());
    }

    @Test
    @DisplayName("prints a ticker tape top to bottom, its columns scrolling right to left")
    void tickerTape() {
        // window style 7: print top to bottom, scroll right to left; three rows of four columns
        var script = new CaptionScript()
                .service(2, 1, concat(define(0, true, true, 10, 10, 0, 3, 4, 7, 1), "abc".getBytes(), bytes(0x0D),
                        "de".getBytes(), bytes(0x0D), "f".getBytes(), bytes(0x0D), "g".getBytes(), bytes(0x0D),
                        "h".getBytes(), bytes(0x0D), "i".getBytes()))
                .service(30, 1, bytes(0x8A, 0x01));
        var cues = decode(script, 40);
        // five carriage returns over four columns: the fourth and the fifth scroll "abc" and "de" out
        assertEquals("f\ng\nh\ni", cues.getLast().plain());
    }

    @Test
    @DisplayName("takes the cells of text not to be displayed as spaces")
    void hiddenText() {
        var script = new CaptionScript()
                .service(2, 1, concat(define(0, true, true, 90, 50, 7, 1, 20, 1, 1), "a".getBytes(),
                        bytes(0x90, 0xF5, 0x00), "xx".getBytes(), bytes(0x90, 0x05, 0x00), "b".getBytes()))
                .service(30, 1, bytes(0x8A, 0x01));
        var cues = decode(script, 40);
        assertEquals(List.of("a  b"), cues.stream().map(Cue::plain).toList());
    }

    @Test
    @DisplayName("holds the commands after a delay until it runs out, a delay cancel or a reset")
    void delay() {
        var define = define(0, true, true, 90, 50, 7, 1, 20, 1, 1);
        // a delay of one second (ten tenths) before a form feed and new text
        var timed = new CaptionScript()
                .service(2, 1, concat(define, "first".getBytes()))
                .service(10, 1, concat(bytes(0x8D, 10, 0x0C), "later".getBytes()))
                .service(60, 1, bytes(0x8A, 0x01));
        var cues = decode(timed, 70);
        var released = micros(10) + 1_000_000;
        assertEquals(List.of("first", "later"), cues.stream().map(Cue::plain).toList());
        assertEquals(micros(2), cues.get(0).start());
        assertEquals(released, cues.get(0).end(), "the commands after the delay run when it runs out");
        assertEquals(released, cues.get(1).start());
        assertEquals(micros(60), cues.get(1).end());

        var cancelled = new CaptionScript()
                .service(2, 1, concat(define, "first".getBytes()))
                .service(10, 1, concat(bytes(0x8D, 100, 0x0C), "later".getBytes()))
                .service(15, 1, bytes(0x8E))
                .service(60, 1, bytes(0x8A, 0x01));
        cues = decode(cancelled, 70);
        assertEquals(List.of("first", "later"), cues.stream().map(Cue::plain).toList());
        assertEquals(micros(15), cues.get(0).end(), "the delay cancel runs the held commands");
        assertEquals(micros(15), cues.get(1).start());

        var reset = new CaptionScript()
                .service(2, 1, concat(define, "first".getBytes()))
                .service(10, 1, concat(bytes(0x8D, 100), "dropped".getBytes()))
                .service(15, 1, concat(bytes(0x8F), define, "after".getBytes()))
                .service(60, 1, bytes(0x8A, 0x01));
        cues = decode(reset, 70);
        assertEquals(List.of("first", "after"), cues.stream().map(Cue::plain).toList());
        assertEquals(micros(15), cues.get(0).end(), "the reset ends the delay and drops the held commands");
    }

    @Test
    @DisplayName("stacks several visible windows from the top and places them by the lowest one")
    void windows() {
        var script = new CaptionScript()
                .service(2, 1, concat(define(1, true, true, 80, 50, 7, 1, 20, 1, 1), "bottom".getBytes(),
                        define(0, true, true, 10, 50, 1, 1, 20, 1, 1), "top".getBytes()))
                .service(30, 1, bytes(0x8C, 0x03));
        var cues = decode(script, 40);
        var text = cues.getLast().text();
        assertEquals("top\nbottom", text.plain());
        assertEquals(0, text.alignment());
        assertTrue(Double.isNaN(text.x()));
    }
}

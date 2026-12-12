package com.github.auties00.smalt.subtitle;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.subtitle.StyledText;
import com.github.auties00.smalt.internal.subtitle.TimedText;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests the 3GPP timed text modifiers that only some markups can show (3GPP TS 26.245): hypertext links
 * ({@code href}, 5.17.1.5), blinking ({@code blnk}, 5.17.1.7), the wrap mode ({@code twrp}, 5.17.1.8) and marquee
 * scrolling with its delay (the display flags of the sample entry and {@code dlay}, 5.8 and 5.17.1.4).
 *
 * <p>The samples and sample entries are built from the syntax of the specification. There is no reference decoder
 * of these modifiers (ffmpeg ignores them), so the scrolling is checked against the behaviour 5.8 describes, by
 * drawing the ASS cues with {@link SubtitleRenderer} at chosen times: the text starts outside its text box, moves
 * along the scroll direction, is clipped to the box, and stands at its normal position (where the same sample without
 * scrolling draws it) during the scroll delay.
 */
@DisplayName("3GPP timed text modifiers")
class TimedTextModifiersTest {
    private static final int WIDTH = 384;

    private static final int HEIGHT = 288;

    /** The text box of the samples: the bottom 60 rows of the 384x288 track region. */
    private static final int[] BOX = {228, 0, 288, 384};

    @Test
    @DisplayName("shows hypertext links as underlined blue text over the style of the linked characters")
    void links() throws MediaException {
        var sample = sample("Visit our site now", box("href", u16(10), u16(14), u8(18), ascii("https://x.example"),
                u8(4), ascii("Site")), box("styl", u16(1), style(6, 14, 1, 0xFF0000FF)));
        var styled = TimedText.decode(sample, TimedText.Config.parse(config(0, null)), Rational.MILLISECONDS);
        var linked = styled.runs().stream().filter(run -> run.text().equals("site")).findFirst().orElseThrow();
        assertEquals(StyledText.BOLD | StyledText.UNDERLINE, linked.style(), "bold kept, underlined");
        assertEquals(0xFF0000FFL, linked.color(), "blue");
        var before = styled.runs().stream().filter(run -> run.text().equals("our ")).findFirst().orElseThrow();
        assertEquals(StyledText.BOLD, before.style());
        assertEquals(0xFFFF0000L, before.color());
        var cue = decoder(0).decode(packet(sample, 0, 1000));
        assertEquals("Visit <font color=\"#ff0000\"><b>our </b></font><font color=\"#0000ff\"><b><u>site</u></b></font>"
                + " now", cue.text());
    }

    @Test
    @DisplayName("carries the wrap mode into ASS as \\q2 (no wrap) or \\q1 (soft wrap)")
    void wrap() throws MediaException {
        var decoder = decoder(0);
        assertEquals("{\\q2}Long text", decoder.decode(packet(sample("Long text", box("twrp", u8(0))), 0, 1000),
                SubtitleMarkup.ASS).text());
        assertEquals("{\\q1}Long text", decoder.decode(packet(sample("Long text", box("twrp", u8(1))), 0, 1000),
                SubtitleMarkup.ASS).text());
        assertEquals("Long text", decoder.decode(packet(sample("Long text"), 0, 1000), SubtitleMarkup.ASS).text());
        // SubRip and WebVTT have no wrap control
        assertEquals("Long text", decoder.decode(packet(sample("Long text", box("twrp", u8(0))), 0, 1000)).text());
    }

    @Test
    @DisplayName("shows blinking text steadily, as terminals that do not blink do")
    void blink() throws MediaException {
        var plain = decoder(0).decode(packet(sample("Blink here", textBox()), 0, 1000), SubtitleMarkup.ASS);
        var blinking = decoder(0).decode(packet(sample("Blink here", textBox(), box("blnk", u16(6), u16(10))), 0,
                1000), SubtitleMarkup.ASS);
        assertEquals(plain, blinking);
    }

    @Test
    @DisplayName("scrolls text in from below the text box, reaching its place when the scroll delay begins")
    void scrollIn() throws IOException, MediaException {
        var scrolled = cues(0x20, 500);
        assertEquals(1, scrolled.size());
        var normal = normal();
        assertTrue(drawn(scrolled, 0) == null, "outside the box at the start");
        var previous = Integer.MAX_VALUE;
        for (var time = 200; time < 1500; time += 300) {
            var bounds = drawn(scrolled, time);
            if (bounds == null) {
                continue;
            }
            assertTrue(bounds[1] >= BOX[0] && bounds[3] <= BOX[2], "clipped to the box at " + time);
            assertTrue(bounds[1] > normal[1] && bounds[1] < previous, "rising at " + time);
            previous = bounds[1];
        }
        assertTrue(previous < Integer.MAX_VALUE, "visible while scrolling in");
        for (var time : new int[]{1500, 1800, 1999}) {
            assertArrayEquals(normal, drawn(scrolled, time), "at its normal place during the delay, at " + time);
        }
    }

    @Test
    @DisplayName("scrolls text out downwards after the scroll delay, leaving the box at the end")
    void scrollOutDown() throws IOException, MediaException {
        var scrolled = cues(0x40 | 2 << 7, 500);
        var normal = normal();
        for (var time : new int[]{0, 250, 500}) {
            assertArrayEquals(normal, drawn(scrolled, time), "at its normal place during the delay, at " + time);
        }
        var bounds = drawn(scrolled, 1200);
        assertTrue(bounds != null && bounds[1] > normal[1] && bounds[3] <= BOX[2], "moving down, clipped");
        assertTrue(drawn(scrolled, 1999) == null || drawn(scrolled, 1999)[1] > bounds[1], "still moving down");
        assertEquals(List.of(), visible(scrolled, 2000), "gone at the end");
    }

    @Test
    @DisplayName("scrolls marquee text in and out from right to left in one movement when there is no delay")
    void marquee() throws IOException, MediaException {
        var scrolled = cues(0x60 | 1 << 7, 0);
        assertEquals(1, scrolled.size());
        assertTrue(drawn(scrolled, 0) == null, "outside the box at the start");
        var previous = Integer.MAX_VALUE;
        var seen = 0;
        for (var time = 100; time < 2000; time += 100) {
            var bounds = drawn(scrolled, time);
            if (bounds != null) {
                // the clip holds one edge while the text enters or leaves the box, never both
                assertTrue(bounds[0] + bounds[2] < previous, "moving left at " + time);
                assertTrue(bounds[0] >= 0 && bounds[2] <= WIDTH, "clipped to the box at " + time);
                previous = bounds[0] + bounds[2];
                seen++;
            }
        }
        assertTrue(seen > 3, "crosses the box");
    }

    @Test
    @DisplayName("scrolls text in and out with a delay as two cues, holding its place in between")
    void scrollInOutWithDelay() throws IOException, MediaException {
        var scrolled = cues(0x60, 600);
        assertEquals(2, scrolled.size());
        var normal = normal();
        // up: the text enters by a box height plus its own, and leaves by its own height and the box; the delay
        // starts when the first cue reaches its place and ends where the second cue starts
        var first = scrolled.getFirst();
        var second = scrolled.getLast();
        assertEquals(0, first.startMicros());
        assertEquals(first.endMicros(), second.startMicros());
        assertEquals(2_000_000, second.endMicros());
        var holdStart = first.endMicros() / 1000 - 600;
        assertTrue(holdStart > 0 && holdStart < 1400, "the scroll in takes part of the time left");
        assertTrue(drawn(scrolled, 0) == null, "outside the box at the start");
        assertArrayEquals(normal, drawn(scrolled, holdStart), "in place when the delay begins");
        assertArrayEquals(normal, drawn(scrolled, holdStart + 599), "in place until it ends");
        var leaving = drawn(scrolled, (int) (holdStart + 600 + (2000 - holdStart - 600) / 4));
        assertTrue(leaving != null && leaving[1] < normal[1], "leaving upwards");
        assertEquals(List.of(), visible(scrolled, 2000), "gone at the end");
    }

    @Test
    @DisplayName("keeps links, blinking, the scroll delay and the wrap mode when samples are combined")
    void merge() {
        var first = sample("One", box("href", u16(0), u16(3), u8(1), ascii("a"), u8(0)), box("dlay", u32(5)));
        var second = sample("Two", box("blnk", u16(1), u16(3)), box("twrp", u8(1)), box("dlay", u32(9)));
        var merged = TimedText.merge(List.of(first, second));
        var expected = sample("One\nTwo", box("href", u16(0), u16(3), u8(1), ascii("a"), u8(0)),
                box("blnk", u16(5), u16(7)), box("dlay", u32(5)), box("twrp", u8(1)));
        assertArrayEquals(expected, merged);
    }

    /** Decodes the test sample with a scroll configuration into ASS cues. */
    private static List<SubtitleCue> cues(int flags, int delayMillis) throws MediaException {
        var sample = sample("Scrolled", textBox(), box("dlay", u32(delayMillis)));
        return decoder(flags).decodeAll(packet(sample, 0, 2000), SubtitleMarkup.ASS);
    }

    /** The bounds of the test sample drawn without scrolling. */
    private static int[] normal() throws IOException, MediaException {
        var cues = decoder(0).decodeAll(packet(sample("Scrolled", textBox()), 0, 2000), SubtitleMarkup.ASS);
        // drawn with the size the scrolled cues set explicitly: the entry's 16 pixels
        var sized = cues.getFirst().withText(cues.getFirst().text().replaceFirst("}", "}{\\\\fs16}"));
        return drawn(List.of(sized), 1000);
    }

    private static List<SubtitleBitmap> visible(List<SubtitleCue> cues, int millis) throws IOException, MediaException {
        var renderer = SubtitleRenderer.create(SubtitleRendererTest.plain(), SubtitleMarkup.ASS);
        return renderer.render(cues, millis * 1000L, WIDTH, HEIGHT);
    }

    /** The bounds of the opaque text drawn at a time, or {@code null} when nothing is. */
    private static int[] drawn(List<SubtitleCue> cues, long millis) throws IOException, MediaException {
        var bitmaps = visible(cues, (int) millis);
        if (bitmaps.isEmpty()) {
            return null;
        }
        assertEquals(1, bitmaps.size());
        var bounds = SubtitleRendererTest.textBounds(bitmaps.getFirst(), 128);
        return bounds[2] < bounds[0] ? null : bounds;
    }

    private static SubtitleDecoder decoder(int flags) {
        return new SubtitleDecoder(DataTrack.builder().id(1).codec(Codec.MOV_TEXT).timeBase(Rational.MILLISECONDS)
                .size(WIDTH, HEIGHT).codecConfig(config(flags, null)).build());
    }

    private static Packet packet(byte[] sample, long start, long duration) {
        return new Packet(1, sample, start, start, duration, true);
    }

    /** A tx3g sample entry body: display flags, bottom-center justification, no default text box, 16-pixel white. */
    private static byte[] config(int flags, int[] defaultBox) {
        var out = new ByteArrayOutputStream();
        out.writeBytes(u32(flags));
        out.writeBytes(new byte[]{1, -1, 0, 0, 0, 0});
        var box = defaultBox == null ? new int[4] : defaultBox;
        for (var value : box) {
            out.writeBytes(u16(value));
        }
        out.writeBytes(style(0, 0, 0, 0xFFFFFFFF));
        out.writeBytes(box("ftab", u16(1), u16(1), u8(5), ascii("Serif")));
        return out.toByteArray();
    }

    private static byte[] textBox() {
        return box("tbox", u16(BOX[0]), u16(BOX[1]), u16(BOX[2]), u16(BOX[3]));
    }

    private static byte[] sample(String text, byte[]... boxes) {
        var out = new ByteArrayOutputStream();
        var bytes = text.getBytes(StandardCharsets.UTF_8);
        out.writeBytes(u16(bytes.length));
        out.writeBytes(bytes);
        for (var box : boxes) {
            out.writeBytes(box);
        }
        return out.toByteArray();
    }

    /** A style record: start, end, font 1, face, size 16, color RGBA. */
    private static byte[] style(int start, int end, int face, int rgba) {
        var out = new ByteArrayOutputStream();
        out.writeBytes(u16(start));
        out.writeBytes(u16(end));
        out.writeBytes(u16(1));
        out.write(face);
        out.write(16);
        out.writeBytes(u32(rgba));
        return out.toByteArray();
    }

    private static byte[] box(String type, byte[]... fields) {
        var out = new ByteArrayOutputStream();
        var size = 8;
        for (var field : fields) {
            size += field.length;
        }
        out.writeBytes(u32(size));
        out.writeBytes(ascii(type));
        for (var field : fields) {
            out.writeBytes(field);
        }
        return out.toByteArray();
    }

    private static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] u8(int value) {
        return new byte[]{(byte) value};
    }

    private static byte[] u16(int value) {
        return new byte[]{(byte) (value >>> 8), (byte) value};
    }

    private static byte[] u32(int value) {
        return new byte[]{(byte) (value >>> 24), (byte) (value >>> 16), (byte) (value >>> 8), (byte) value};
    }
}

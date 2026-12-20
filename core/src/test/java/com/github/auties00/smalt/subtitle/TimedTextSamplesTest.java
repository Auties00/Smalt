package com.github.auties00.smalt.subtitle;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.subtitle.TimedText;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers 3GPP timed text samples (3GPP TS 26.245) in the forms writers rarely produce: text in UTF-16 with either
 * byte order mark (5.16), boxes repeated across the samples a muxer combines (the first of each kind is kept, as
 * a sample carries at most one), boxes whose size reaches past the sample, and the text box, justification and
 * scroll direction combinations of the conversion to ASS (5.8, 5.17.1.3 and 5.17.1.4).
 */
@DisplayName("3GPP timed text samples")
class TimedTextSamplesTest {
    private static final int WIDTH = 384;
    private static final int HEIGHT = 288;

    @Nested
    @DisplayName("text")
    class Text {
        @Test
        @DisplayName("decodes UTF-16 text in both byte orders and joins samples of every encoding")
        void utf16() throws MediaException {
            var big = utf16Sample("Hi", true);
            var little = utf16Sample("Yo", false);
            assertEquals("Hi", decoder(0).decode(packet(big, 0, 1000)).text());
            assertEquals("Yo", decoder(0).decode(packet(little, 0, 1000)).text());
            var merged = TimedText.merge(List.of(big, little, sample("Z")));
            assertEquals("Hi\nYo\nZ", TimedText.decodeText(merged));
        }

        @Test
        @DisplayName("keeps the first highlight, karaoke, text box, delay and wrap mode of combined samples")
        void firstBoxes() {
            var first = sample("One", box("styl", u16(1), style(0, 3, 1, 0xFF0000FF)), box("hlit", u16(0), u16(1)),
                    box("hclr", u32(0x00FF00FF)), box("krok", u32(0), u16(1), u32(100), u16(0), u16(3)),
                    box("tbox", u16(1), u16(2), u16(3), u16(4)), box("dlay", u32(5)), box("twrp", u8(0)));
            var second = sample("Two", box("hlit", u16(1), u16(2)), box("hclr", u32(0xFF0000FF)),
                    box("krok", u32(0), u16(1), u32(50), u16(0), u16(1)), box("tbox", u16(9), u16(9), u16(9), u16(9)),
                    box("dlay", u32(9)), box("twrp", u8(1)));
            var merged = TimedText.merge(List.of(first, second));
            var expected = sample("One\nTwo", box("styl", u16(1), style(0, 3, 1, 0xFF0000FF)),
                    box("hlit", u16(0), u16(1)), box("hclr", u32(0x00FF00FF)),
                    box("krok", u32(0), u16(1), u32(100), u16(0), u16(3)), box("tbox", u16(1), u16(2), u16(3), u16(4)),
                    box("dlay", u32(5)), box("twrp", u8(0)));
            assertArrayEquals(expected, merged);
        }

        @Test
        @DisplayName("stops at a box whose size is too small or reaches past the sample, and skips short boxes")
        void damagedBoxes() throws MediaException {
            var tooBig = concat(sample("Text"), u32(64), ascii("styl"), u16(0));
            var tooSmall = concat(sample("Text"), u32(4), ascii("styl"));
            var shortStyle = concat(sample("Text"), u32(9), ascii("styl"), u8(0));
            for (var data : List.of(tooBig, tooSmall, shortStyle)) {
                assertEquals("Text", TimedText.decodeText(TimedText.merge(List.of(data))));
                assertEquals("Text", decoder(0).decode(packet(data, 0, 1000)).text());
            }
            assertTrue(TimedText.isEmpty(TimedText.merge(List.of(TimedText.emptySample()))));
        }
    }

    @Nested
    @DisplayName("conversion to ASS")
    class Ass {
        @Test
        @DisplayName("places text by the justification of the sample entry inside the text box")
        void justification() throws MediaException {
            var positions = new java.util.HashSet<String>();
            for (var horizontal : new int[]{0, 1, -1}) {
                for (var vertical : new int[]{0, 1, -1}) {
                    var cue = decoder(0, horizontal, vertical).decode(packet(sample("Placed", textBox(40, 30, 200,
                            300)), 0, 1000), SubtitleMarkup.ASS);
                    positions.add(cue.text().replaceAll("}.*", ""));
                }
            }
            assertEquals(9, positions.size(), positions.toString());
        }

        @Test
        @DisplayName("scrolls text in from the left when the direction is left to right")
        void leftToRight() throws MediaException {
            var cues = decoder(TimedText.SCROLL_IN | 3 << TimedText.SCROLL_DIRECTION_SHIFT).decodeAll(
                    packet(sample("Scrolled", textBox(228, 0, 288, 384), box("dlay", u32(500))), 0, 2000),
                    SubtitleMarkup.ASS);
            assertEquals(1, cues.size());
            var move = cues.getFirst().text().replaceAll(".*\\\\move\\(([-0-9.]+),([-0-9.]+),([-0-9.]+),([-0-9.]+).*",
                    "$1 $2 $3 $4").split(" ");
            assertTrue(Double.parseDouble(move[0]) < Double.parseDouble(move[2]), cues.getFirst().text());
            assertEquals(Double.parseDouble(move[1]), Double.parseDouble(move[3]), 1e-9);
        }

        @Test
        @DisplayName("clips scrolled text to a text box smaller than the region, and not to one that covers it")
        void clips() throws MediaException {
            var boxed = decoder(TimedText.SCROLL_IN | TimedText.SCROLL_OUT).decodeAll(
                    packet(sample("Scrolled", textBox(100, 50, 200, 300)), 0, 2000), SubtitleMarkup.ASS);
            assertTrue(boxed.getFirst().text().contains("\\clip("), boxed.toString());
            var whole = decoder(TimedText.SCROLL_IN | TimedText.SCROLL_OUT).decodeAll(
                    packet(sample("Scrolled", textBox(0, 0, HEIGHT, WIDTH)), 0, 2000), SubtitleMarkup.ASS);
            assertTrue(whole.stream().noneMatch(cue -> cue.text().contains("\\clip(")), whole.toString());
        }

        @Test
        @DisplayName("does not scroll a sample of no duration")
        void zeroDuration() throws MediaException {
            var cues = decoder(TimedText.SCROLL_IN).decodeAll(packet(sample("Still", textBox(228, 0, 288, 384)), 0,
                    0), SubtitleMarkup.ASS);
            assertTrue(cues.stream().noneMatch(cue -> cue.text().contains("\\move(")), cues.toString());
        }
    }

    static SubtitleDecoder decoder(int flags) {
        return decoder(flags, 1, -1);
    }

    static SubtitleDecoder decoder(int flags, int horizontal, int vertical) {
        return new SubtitleDecoder(DataTrack.builder().id(1).codec(Codec.MOV_TEXT).timeBase(Rational.MILLISECONDS)
                .size(WIDTH, HEIGHT).codecConfig(config(flags, horizontal, vertical)).build());
    }

    static Packet packet(byte[] sample, long start, long duration) {
        return new Packet(1, sample, start, start, duration, true);
    }

    /** A tx3g sample entry body: display flags, justification, no default text box, 16-pixel white Serif. */
    static byte[] config(int flags, int horizontal, int vertical) {
        var out = new ByteArrayOutputStream();
        out.writeBytes(u32(flags));
        out.writeBytes(new byte[]{(byte) horizontal, (byte) vertical, 0, 0, 0, 0});
        out.writeBytes(new byte[8]);
        out.writeBytes(style(0, 0, 0, 0xFFFFFFFF));
        out.writeBytes(box("ftab", u16(2), u16(1), u8(5), ascii("Serif"), u16(2), u8(4), ascii("Sans")));
        return out.toByteArray();
    }

    static byte[] textBox(int top, int left, int bottom, int right) {
        return box("tbox", u16(top), u16(left), u16(bottom), u16(right));
    }

    static byte[] sample(String text, byte[]... boxes) {
        var bytes = text.getBytes(StandardCharsets.UTF_8);
        return concat(u16(bytes.length), bytes, concat(boxes));
    }

    static byte[] utf16Sample(String text, boolean bigEndian) {
        var bytes = text.getBytes(bigEndian ? StandardCharsets.UTF_16BE : StandardCharsets.UTF_16LE);
        var mark = bigEndian ? new byte[]{(byte) 0xFE, (byte) 0xFF} : new byte[]{(byte) 0xFF, (byte) 0xFE};
        return concat(u16(bytes.length + 2), mark, bytes);
    }

    static byte[] style(int start, int end, int face, int rgba) {
        return concat(u16(start), u16(end), u16(1), u8(face), u8(16), u32(rgba));
    }

    static byte[] box(String type, byte[]... fields) {
        var body = concat(fields);
        return concat(u32(8 + body.length), ascii(type), body);
    }

    static byte[] concat(byte[]... parts) {
        var out = new ByteArrayOutputStream();
        for (var part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    static byte[] u8(int value) {
        return new byte[]{(byte) value};
    }

    static byte[] u16(int value) {
        return new byte[]{(byte) (value >>> 8), (byte) value};
    }

    static byte[] u32(int value) {
        return new byte[]{(byte) (value >>> 24), (byte) (value >>> 16), (byte) (value >>> 8), (byte) value};
    }
}

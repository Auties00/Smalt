package com.github.auties00.smalt.internal.subtitle;

import com.github.auties00.smalt.track.Rational;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the writing of 3GPP timed text samples (3GPP TS 26.245, 5.16 and 5.17): text past the 65535 bytes a sample
 * holds is cut at a character boundary and the style, highlight and karaoke boxes of the characters cut are left
 * out; karaoke is written only with a time base; and adjacent highlighted runs make one highlight.
 */
@DisplayName("3GPP timed text encoding")
class TimedTextEncodingTest {
    /** {@return the four-character types of the boxes after a sample's text} */
    static List<String> boxes(byte[] sample) {
        var buffer = ByteBuffer.wrap(sample);
        var types = new ArrayList<String>();
        var position = 2 + (buffer.getShort(0) & 0xFFFF);
        while (position + 8 <= sample.length) {
            types.add(new String(sample, position + 4, 4, StandardCharsets.US_ASCII));
            position += buffer.getInt(position);
        }
        return types;
    }

    static StyledText.Run run(String text, int style, long background, long karaoke) {
        return new StyledText.Run(text, style, StyledText.NO_COLOR, background, "", Double.NaN, karaoke);
    }

    static StyledText text(StyledText.Run... runs) {
        return new StyledText(List.of(runs), 0, Double.NaN, Double.NaN, "");
    }

    @Test
    @DisplayName("cuts text past 65535 bytes at a character boundary and drops the boxes of what was cut")
    void cut() {
        // one ASCII byte first, so that byte 65535 falls inside a three-byte character
        var euros = "a" + "\u20AC".repeat(22_000);
        var styled = text(run(euros, 0, StyledText.NO_COLOR, 0), run("x", StyledText.BOLD, 0xFF00FF00L, 500_000));
        var sample = TimedText.encode(styled, TimedText.DEFAULT, Rational.MILLISECONDS, 1_000_000);
        var decoded = TimedText.decode(sample, TimedText.DEFAULT, Rational.MILLISECONDS).plain();
        assertEquals(1 + 65534 / 3, decoded.length(), "whole three-byte characters only");
        assertEquals(List.of("krok"), boxes(sample), "the bold and highlighted run was cut");
        var buffer = ByteBuffer.wrap(sample);
        var krok = 2 + (buffer.getShort(0) & 0xFFFF);
        assertEquals(1, buffer.getShort(krok + 12), "only the first karaoke syllable is left");
    }

    @Test
    @DisplayName("writes karaoke only with a time base, and joins adjacent highlighted runs")
    void karaokeAndHighlight() {
        var styled = text(run("one ", 0, 0xFFFF0000L, 0), run("two ", StyledText.ITALIC, 0xFFFF0000L, 300_000),
                run("three", 0, StyledText.NO_COLOR, 600_000));
        var timed = TimedText.encode(styled, TimedText.DEFAULT, Rational.MILLISECONDS, 1_000_000);
        assertTrue(boxes(timed).contains("krok"), boxes(timed).toString());
        assertTrue(boxes(timed).contains("hlit"), boxes(timed).toString());
        var untimed = TimedText.encode(styled, TimedText.DEFAULT, null, 1_000_000);
        assertTrue(!boxes(untimed).contains("krok"), boxes(untimed).toString());
        var highlight = ByteBuffer.wrap(untimed);
        var position = 2 + (highlight.getShort(0) & 0xFFFF);
        while (!new String(untimed, position + 4, 4, StandardCharsets.US_ASCII).equals("hlit")) {
            position += highlight.getInt(position);
        }
        assertEquals(0, highlight.getShort(position + 8));
        assertEquals(8, highlight.getShort(position + 10), "both highlighted runs, one highlight");
        assertEquals("one two three", TimedText.decode(untimed, TimedText.DEFAULT, null).plain());
    }
}

package com.github.auties00.smalt.internal.subtitle;

import com.github.auties00.smalt.subtitle.SubtitleMarkup;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Covers how subtitle text is decoded: byte order marks of UTF-8, UTF-16 and UTF-32 (UTF-32 only where the length
 * allows it), and numeric character references as the HTML standard reads them (13.2.5.80: zero, surrogates
 * and values past U+10FFFF become U+FFFD, the C1 controls the Windows-1252 characters).
 */
@DisplayName("text decoding")
class TextDecodingTest {
    @Test
    @DisplayName("reads byte order marks, UTF-32 only for a length that is a multiple of four")
    void byteOrderMarks() {
        assertEquals(StandardCharsets.UTF_8, TextFiles.byteOrderMark(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF}));
        assertNull(TextFiles.byteOrderMark(new byte[]{(byte) 0xEF, (byte) 0xBB, 0x41}));
        assertNull(TextFiles.byteOrderMark(new byte[]{(byte) 0xEF, 0x41, 0x41}));
        assertEquals(Charset.forName("UTF-32BE"), TextFiles.byteOrderMark(new byte[]{0, 0, (byte) 0xFE, (byte) 0xFF}));
        assertEquals(Charset.forName("UTF-32LE"), TextFiles.byteOrderMark(new byte[]{(byte) 0xFF, (byte) 0xFE, 0, 0}));
        assertEquals(StandardCharsets.UTF_16LE, TextFiles.byteOrderMark(new byte[]{(byte) 0xFF, (byte) 0xFE, 0, 0,
                0x41, 0}));
        assertEquals(StandardCharsets.UTF_16LE, TextFiles.byteOrderMark(new byte[]{(byte) 0xFF, (byte) 0xFE, 0x41, 0}));
        assertEquals(StandardCharsets.UTF_16BE, TextFiles.byteOrderMark(new byte[]{(byte) 0xFE, (byte) 0xFF}));
        assertNull(TextFiles.byteOrderMark(new byte[]{(byte) 0xFE, 0x41}));
        assertNull(TextFiles.byteOrderMark(new byte[]{0, 0, (byte) 0xFE, 0x41}));
        assertEquals("A", TextFiles.decode(new byte[]{0, 0, (byte) 0xFE, (byte) 0xFF, 0, 0, 0, 0x41}));
    }

    @Test
    @DisplayName("decodes numeric character references as the HTML standard does")
    void numericReferences() {
        var styled = Markup.parse("&#x41;&#66&#0;&#x110000;&#xD800;&#128;&#x;&#159;&#129;&#X42;&#99999999999;",
                SubtitleMarkup.WEBVTT, new Markup.Context(0, 1_000_000, null, ""));
        assertEquals("AB\uFFFD\uFFFD\uFFFD\u20AC&#x;\u0178\u0081B\uFFFD", styled.plain());
    }
}

package com.github.auties00.smalt.internal.codec;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the JP2 Header box check of {@link Jp2Frames}, over boxes built from ISO/IEC 15444-1 annex I.
 */
@DisplayName("Jp2Frames")
class Jp2FramesTest {
    static byte[] box(String type, byte[]... contents) {
        var out = new ByteArrayOutputStream();
        var length = 8;
        for (var part : contents) {
            length += part.length;
        }
        out.write(length >>> 24);
        out.write(length >>> 16);
        out.write(length >>> 8);
        out.write(length);
        out.writeBytes(type.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        for (var part : contents) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    @Test
    @DisplayName("accepts a JP2 Header box opening with an Image Header box and rejects other boxes")
    void isHeader() {
        assertFalse(Jp2Frames.isHeader(null));
        assertFalse(Jp2Frames.isHeader(new byte[0]));
        assertFalse(Jp2Frames.isHeader(box("jp2h", new byte[22])));
        assertFalse(Jp2Frames.isHeader(box("free", box("ihdr", new byte[14]))));
        assertTrue(Jp2Frames.isHeader(box("jp2h", box("ihdr", new byte[14]))));
        var truncated = box("jp2h", box("ihdr", new byte[14]));
        assertFalse(Jp2Frames.isHeader(java.util.Arrays.copyOf(truncated, truncated.length - 1)));
    }
}

package com.github.auties00.smalt.internal.font;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.testkit.Conformance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the metrics and names a font reports when its {@code OS/2}, {@code head}, {@code hhea} and {@code name}
 * tables hold unusual values: the weight classes 1 to 9 that some fonts write instead of 100 to 900 (as Windows
 * GDI reads them), a missing {@code OS/2} table whose role the {@code head} style takes, an absent strikeout, the
 * fallbacks of the Windows metrics, names of the Macintosh platform only, and the fonts of a collection. Each case
 * edits the bytes of the synthetic render font.
 */
@DisplayName("TrueType metrics and names")
class TrueTypeMetricsTest {
    static byte[] font() throws Exception {
        return Files.readAllBytes(Conformance.vector("smalt-render-regular.ttf"));
    }

    /** {@return the offset of a table's directory record, or -1} */
    static int record(byte[] data, String tag) {
        var buffer = ByteBuffer.wrap(data);
        for (var index = 0; index < (buffer.getShort(4) & 0xFFFF); index++) {
            var record = 12 + 16 * index;
            if (new String(data, record, 4, StandardCharsets.US_ASCII).equals(tag)) {
                return record;
            }
        }
        return -1;
    }

    static int table(byte[] data, String tag) {
        return ByteBuffer.wrap(data).getInt(record(data, tag) + 8);
    }

    static TrueTypeFont read(byte[] data) throws Exception {
        return TrueTypeFont.read(data, MediaLimits.DEFAULT);
    }

    static byte[] withShort(byte[] data, String tag, int offset, int value) {
        var copy = data.clone();
        ByteBuffer.wrap(copy).putShort(table(copy, tag) + offset, (short) value);
        return copy;
    }

    @Nested
    @DisplayName("OS/2")
    class Os2 {
        @ParameterizedTest(name = "class {0} is {1}")
        @CsvSource({"1,100", "2,200", "3,300", "4,350", "5,400", "6,600", "7,700", "8,800", "9,900", "250,250",
                "1000,1000"})
        @DisplayName("maps the weight classes 1 to 9 to the CSS scale and keeps the others")
        void weights(int weightClass, int css) throws Exception {
            assertEquals(css, read(withShort(font(), "OS/2", 4, weightClass)).weight());
        }

        @Test
        @DisplayName("takes a weight class of 0 from the bold flag of fsSelection")
        void zeroWeight() throws Exception {
            var zero = withShort(font(), "OS/2", 4, 0);
            assertEquals(400, read(zero).weight());
            var bold = withShort(zero, "OS/2", 62, 32);
            assertEquals(700, read(bold).weight());
            assertTrue(read(bold).isBold());
            var italic = withShort(zero, "OS/2", 62, 1);
            assertTrue(read(italic).isItalic());
            assertFalse(read(italic).isBold());
        }

        @Test
        @DisplayName("takes the style from head when OS/2 is too short, and reports no strikeout")
        void shortTable() throws Exception {
            var data = font();
            var copy = data.clone();
            ByteBuffer.wrap(copy).putInt(record(copy, "OS/2") + 12, 70);
            var plain = read(copy);
            assertEquals(400, plain.weight());
            assertFalse(plain.isBold());
            assertFalse(plain.isItalic());
            assertNull(plain.strikeout());
            var styled = withShort(copy, "head", 44, 3);
            assertEquals(700, read(styled).weight());
            assertTrue(read(styled).isBold());
            assertTrue(read(styled).isItalic());
            assertArrayEquals(new int[]{800, -200}, plain.windowsMetrics(), "the hhea metrics without OS/2");
        }

        @Test
        @DisplayName("reports no strikeout of no thickness or below the baseline")
        void strikeout() throws Exception {
            assertArrayEquals(new int[]{300, 50}, read(font()).strikeout());
            assertNull(read(withShort(font(), "OS/2", 26, 0)).strikeout());
            assertNull(read(withShort(font(), "OS/2", 28, -10)).strikeout());
        }

        @Test
        @DisplayName("ignores vertical metrics without long metrics or with a vmtx too short, and synthesizes advances")
        void verticalMetrics() throws Exception {
            var vertical = Files.readAllBytes(Conformance.vector("smalt-vertical.ttf"));
            var font = read(vertical);
            var glyph = font.glyph(0x3042);
            var none = withShort(vertical, "vhea", 34, 0);
            var shortTable = vertical.clone();
            ByteBuffer.wrap(shortTable).putInt(record(shortTable, "vmtx") + 12, 2);
            var plain = read(Files.readAllBytes(Conformance.vector("smalt-vertical-plain.ttf")));
            var buffer = ByteBuffer.wrap(vertical);
            var os2 = table(vertical, "OS/2");
            var hhea = table(vertical, "hhea");
            var typoSpan = buffer.getShort(os2 + 68) - buffer.getShort(os2 + 70);
            var hheaSpan = buffer.getShort(hhea + 4) - buffer.getShort(hhea + 6);
            for (var data : new byte[][]{none, shortTable}) {
                assertEquals(typoSpan, read(data).verticalAdvance(glyph), "the typographic span");
                var noTypo = withShort(withShort(data, "OS/2", 68, 0), "OS/2", 70, 0);
                assertEquals(hheaSpan, read(noTypo).verticalAdvance(glyph), "the hhea span");
            }
            var vmtx = table(vertical, "vmtx");
            var metrics = buffer.getShort(table(vertical, "vhea") + 34) & 0xFFFF;
            assertEquals(buffer.getShort(vmtx + 4 * Math.min(glyph, metrics - 1)) & 0xFFFF,
                    font.verticalAdvance(glyph), "the vmtx advance");
            assertTrue(plain.verticalAdvance(plain.glyph(0x3042)) > 0);
        }

        @Test
        @DisplayName("falls back from the Windows metrics to hhea, the typographic metrics and the glyph bounds")
        void windowsMetrics() throws Exception {
            var noWindows = withShort(withShort(font(), "OS/2", 74, 0), "OS/2", 76, 0);
            assertArrayEquals(new int[]{800, -200}, read(noWindows).windowsMetrics());
            var noHhea = withShort(withShort(noWindows, "hhea", 4, 0), "hhea", 6, 0);
            assertArrayEquals(new int[]{800, -200}, read(noHhea).windowsMetrics(), "the typographic metrics");
            var noTypo = withShort(withShort(noHhea, "OS/2", 68, 0), "OS/2", 70, 0);
            var bounds = read(noTypo).windowsMetrics();
            var head = table(noTypo, "head");
            var buffer = ByteBuffer.wrap(noTypo);
            assertArrayEquals(new int[]{buffer.getShort(head + 42), buffer.getShort(head + 38)}, bounds,
                    "the glyph bounds of head");
        }
    }

    @Nested
    @DisplayName("names and collections")
    class Names {
        @Test
        @DisplayName("falls back to a Macintosh family name when the Windows names are gone")
        void macintoshNames() throws Exception {
            var data = font();
            var name = table(data, "name");
            var buffer = ByteBuffer.wrap(data);
            var count = buffer.getShort(name + 2) & 0xFFFF;
            var families = 0;
            for (var index = 0; index < count; index++) {
                var at = name + 6 + 12 * index;
                if (buffer.getShort(at) == 3) {
                    // a Windows record becomes one of an unknown platform
                    buffer.putShort(at, (short) 7);
                } else if (buffer.getShort(at) == 1 && buffer.getShort(at + 6) == 1) {
                    families++;
                }
            }
            var read = read(data);
            if (families > 0) {
                assertEquals(List.of("Smalt Render"), read.familyNames());
            } else {
                assertEquals(List.of(), read.familyNames());
            }
            assertEquals(List.of(), read.fullNames());
            var empty = font();
            ByteBuffer.wrap(empty).putInt(record(empty, "name") + 12, 4);
            assertEquals(List.of(), read(empty).familyNames(), "a name table shorter than its header");
        }

        @Test
        @DisplayName("takes a Unicode-platform family when no Windows one is left, and skips empty names")
        void unicodeNames() throws Exception {
            var data = font();
            var name = table(data, "name");
            var buffer = ByteBuffer.wrap(data);
            var count = buffer.getShort(name + 2) & 0xFFFF;
            for (var index = 0; index < count; index++) {
                var at = name + 6 + 12 * index;
                if (buffer.getShort(at) == 3) {
                    buffer.putShort(at, (short) 0);
                } else if (buffer.getShort(at) == 1) {
                    // the Macintosh names become empty
                    buffer.putShort(at + 8, (short) 0);
                }
            }
            var read = read(data);
            assertEquals(List.of("Smalt Render"), read.familyNames());
            assertEquals(List.of(), read.fullNames());
        }

        @Test
        @DisplayName("reads every font of a collection and rejects indices outside it")
        void collection() throws Exception {
            var font = font();
            var shift = 20;
            var collection = ByteBuffer.allocate(shift + font.length);
            collection.putInt(0x74746366).putInt(0x00010000).putInt(2).putInt(shift).putInt(shift).put(font);
            var data = collection.array();
            var tables = ByteBuffer.wrap(data).getShort(shift + 4) & 0xFFFF;
            for (var index = 0; index < tables; index++) {
                var at = shift + 12 + 16 * index + 8;
                ByteBuffer.wrap(data).putInt(at, ByteBuffer.wrap(data).getInt(at) + shift);
            }
            assertEquals(2, TrueTypeFont.count(data, MediaLimits.DEFAULT));
            assertEquals(List.of("Smalt Render"), TrueTypeFont.read(data, 1, MediaLimits.DEFAULT).familyNames());
            assertThrows(MediaException.Malformed.class, () -> TrueTypeFont.read(data, 2, MediaLimits.DEFAULT));
            assertThrows(MediaException.Malformed.class, () -> TrueTypeFont.read(data, -1, MediaLimits.DEFAULT));
            assertThrows(MediaException.Malformed.class, () -> TrueTypeFont.read(font, 1, MediaLimits.DEFAULT));
            var none = data.clone();
            ByteBuffer.wrap(none).putInt(8, 0);
            assertThrows(MediaException.Malformed.class, () -> TrueTypeFont.count(none, MediaLimits.DEFAULT));
            var tooMany = data.clone();
            ByteBuffer.wrap(tooMany).putInt(8, 1 << 30);
            assertThrows(MediaException.Malformed.class, () -> TrueTypeFont.count(tooMany, MediaLimits.DEFAULT));
            var limited = MediaLimits.builder().maxEntries(1).build();
            assertThrows(MediaException.LimitExceeded.class, () -> TrueTypeFont.count(data, limited));
        }

        @Test
        @DisplayName("rejects a file whose tag is no font's and header tables too short, and skips a short post table")
        void damaged() throws Exception {
            var other = font();
            ByteBuffer.wrap(other).putInt(0, 0x12345678);
            assertThrows(MediaException.Malformed.class, () -> read(other));
            var shortHead = font();
            ByteBuffer.wrap(shortHead).putInt(record(shortHead, "head") + 12, 40);
            assertThrows(MediaException.Malformed.class, () -> read(shortHead));
            var shortCmap = font();
            ByteBuffer.wrap(shortCmap).putInt(record(shortCmap, "cmap") + 12, 2);
            assertThrows(MediaException.Malformed.class, () -> read(shortCmap));
            var postless = font();
            ByteBuffer.wrap(postless).putInt(record(postless, "post") + 12, 8);
            assertEquals(read(font()).glyph('A'), read(postless).glyph('A'), "a short post table is skipped");
        }
    }
}

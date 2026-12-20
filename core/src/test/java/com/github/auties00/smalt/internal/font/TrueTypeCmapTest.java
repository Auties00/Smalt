package com.github.auties00.smalt.internal.font;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.testkit.Conformance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Reads character maps of the forms the synthetic fonts do not hold (OpenType {@code cmap}, formats 4, 6 and 12):
 * a symbol map (platform 3, encoding 0) that holds the characters at U+F020 to U+F0FF, which single-byte codes
 * reach, with a segment that maps through its glyph array; a trimmed table; an unknown format; a Macintosh map,
 * which is ignored; and a segmented coverage cut by the end of the table. Each map replaces the one of the synthetic
 * render font.
 */
@DisplayName("TrueType character maps")
class TrueTypeCmapTest {
    record Subtable(int platform, int encoding, byte[] data) {
    }

    static byte[] font() throws Exception {
        return Files.readAllBytes(Conformance.vector("smalt-render-regular.ttf"));
    }

    /** {@return the font with its cmap replaced by one of the subtables, padded to a length} */
    static TrueTypeFont withCmap(List<Subtable> subtables, int cut) throws Exception {
        var out = new ByteArrayOutputStream();
        var header = ByteBuffer.allocate(4 + 8 * subtables.size());
        header.putShort((short) 0).putShort((short) subtables.size());
        var offset = header.capacity();
        for (var subtable : subtables) {
            header.putShort((short) subtable.platform()).putShort((short) subtable.encoding()).putInt(offset);
            offset += subtable.data().length;
        }
        out.writeBytes(header.array());
        for (var subtable : subtables) {
            out.writeBytes(subtable.data());
        }
        var table = out.toByteArray();
        var data = font();
        var buffer = ByteBuffer.wrap(data);
        var record = -1;
        for (var index = 0; index < (buffer.getShort(4) & 0xFFFF); index++) {
            if (new String(data, 12 + 16 * index, 4, StandardCharsets.US_ASCII).equals("cmap")) {
                record = 12 + 16 * index;
            }
        }
        var start = (data.length + 3) & ~3;
        var result = java.util.Arrays.copyOf(data, start + table.length);
        System.arraycopy(table, 0, result, start, table.length);
        ByteBuffer.wrap(result).putInt(record + 8, start).putInt(record + 12, table.length - cut);
        return TrueTypeFont.read(result, MediaLimits.DEFAULT);
    }

    static byte[] shorts(int... values) {
        var buffer = ByteBuffer.allocate(2 * values.length);
        for (var value : values) {
            buffer.putShort((short) value);
        }
        return buffer.array();
    }

    /** {@return a format 4 subtable of segments given as start, end, delta and glyph array (or null) each} */
    static byte[] format4(int[][] segments, int[][] arrays) {
        var count = segments.length;
        var arrayWords = 0;
        for (var array : arrays) {
            arrayWords += array == null ? 0 : array.length;
        }
        var length = 16 + 8 * count + 2 * arrayWords;
        var buffer = ByteBuffer.allocate(length);
        buffer.putShort((short) 4).putShort((short) length).putShort((short) 0).putShort((short) (2 * count))
                .putShort((short) 0).putShort((short) 0).putShort((short) 0);
        for (var segment : segments) {
            buffer.putShort((short) segment[1]);
        }
        buffer.putShort((short) 0);
        for (var segment : segments) {
            buffer.putShort((short) segment[0]);
        }
        for (var segment : segments) {
            buffer.putShort((short) segment[2]);
        }
        var before = 0;
        for (var index = 0; index < count; index++) {
            // the glyph array follows the range offsets: from range offset i, it is 2 * (count - i) bytes away
            buffer.putShort((short) (arrays[index] == null ? 0 : 2 * (count - index) + 2 * before));
            before += arrays[index] == null ? 0 : arrays[index].length;
        }
        for (var array : arrays) {
            if (array != null) {
                for (var glyph : array) {
                    buffer.putShort((short) glyph);
                }
            }
        }
        return buffer.array();
    }

    @Test
    @DisplayName("reaches the symbol map's private-use characters from single-byte codes")
    void symbol() throws Exception {
        var original = TrueTypeFont.read(font(), MediaLimits.DEFAULT);
        var a = original.glyph('A');
        var b = original.glyph('B');
        var map = format4(new int[][]{{0xF041, 0xF043, (a - 0xF041) & 0xFFFF}, {0xF050, 0xF051, 0},
                {0xFFFF, 0xFFFF, 1}}, new int[][]{null, {0, b}, null});
        var mac = concat(shorts(6, 12, 0, 0x41, 1), shorts(b));
        var font = withCmap(List.of(new Subtable(1, 0, mac), new Subtable(3, 0, map)), 0);
        assertEquals(a, font.glyph('A'), "U+0041 reaches U+F041");
        assertEquals(a + 2, font.glyph('C'));
        assertEquals(0, font.glyph('P'), "a glyph array entry of 0 maps nothing");
        assertEquals(b, font.glyph('Q'));
        assertEquals(0, font.glyph(0x141), "only single-byte codes reach the private-use characters");
        assertEquals(0, font.glyph(0x1F600), "a format 4 map holds no supplementary characters");
        assertEquals(a, font.glyph(0xF041));
    }

    @Test
    @DisplayName("reads a trimmed table and maps nothing outside it")
    void trimmed() throws Exception {
        var original = TrueTypeFont.read(font(), MediaLimits.DEFAULT);
        var a = original.glyph('A');
        var b = original.glyph('B');
        var font = withCmap(List.of(new Subtable(3, 1, concat(shorts(6, 16, 0, 0x41, 3), shorts(a, b, 0)))), 0);
        assertEquals(a, font.glyph('A'));
        assertEquals(b, font.glyph('B'));
        assertEquals(0, font.glyph('C'));
        assertEquals(0, font.glyph('D'));
        assertEquals(0, font.glyph('@'));
        var cut = withCmap(List.of(new Subtable(3, 1, concat(shorts(6, 16, 0, 0x41, 3), shorts(a, b, 0)))), 4);
        assertEquals(a, cut.glyph('A'));
        assertEquals(0, cut.glyph('B'), "an entry past the end of the table maps nothing");
        var header = withCmap(List.of(new Subtable(3, 1, shorts(6, 16, 0, 0x41, 3))), 4);
        assertEquals(0, header.glyph('A'));
    }

    @Test
    @DisplayName("maps nothing through an unknown format or a segmented coverage cut by the table's end")
    void unknown() throws Exception {
        assertEquals(0, withCmap(List.of(new Subtable(3, 1, shorts(2, 6, 0))), 0).glyph('A'));
        var groups = ByteBuffer.allocate(28).putShort((short) 12).putShort((short) 0).putInt(28).putInt(0).putInt(1)
                .putInt(0x41).putInt(0x41).putInt(3).array();
        assertEquals(3, withCmap(List.of(new Subtable(3, 10, groups)), 0).glyph('A'));
        assertEquals(0, withCmap(List.of(new Subtable(3, 10, groups)), 14).glyph('A'), "the header is cut");
        assertEquals(0, withCmap(List.of(new Subtable(3, 10, groups)), 4).glyph('A'), "the group is cut");
        var noUnicode = withCmap(List.of(new Subtable(3, 2, shorts(6, 12, 0, 0x41, 1, 3))), 0);
        assertEquals(0, noUnicode.glyph('A'), "a map of another Windows encoding is ignored");
    }

    static byte[] concat(byte[]... parts) {
        var out = new ByteArrayOutputStream();
        for (var part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }
}

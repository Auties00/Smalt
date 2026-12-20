package com.github.auties00.smalt.internal.font;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.testkit.Conformance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    /** {@return a format 14 subtable of records given as selector, default ranges and mappings each} */
    static byte[] format14(int[][] defaults, int[][] mappings, int[] selectors) {
        var records = selectors.length;
        var out = new ByteArrayOutputStream();
        var tables = new ByteArrayOutputStream();
        var base = 10 + 11 * records;
        var recordBytes = ByteBuffer.allocate(11 * records);
        for (var index = 0; index < records; index++) {
            recordBytes.put((byte) (selectors[index] >> 16)).putShort((short) selectors[index]);
            if (defaults[index] == null) {
                recordBytes.putInt(0);
            } else {
                recordBytes.putInt(base + tables.size());
                var ranges = ByteBuffer.allocate(4 + 4 * (defaults[index].length / 2));
                ranges.putInt(defaults[index].length / 2);
                for (var range = 0; range < defaults[index].length; range += 2) {
                    ranges.put((byte) (defaults[index][range] >> 16)).putShort((short) defaults[index][range])
                            .put((byte) defaults[index][range + 1]);
                }
                tables.writeBytes(ranges.array());
            }
            if (mappings[index] == null) {
                recordBytes.putInt(0);
            } else {
                recordBytes.putInt(base + tables.size());
                var entries = ByteBuffer.allocate(4 + 5 * (mappings[index].length / 2));
                entries.putInt(mappings[index].length / 2);
                for (var mapping = 0; mapping < mappings[index].length; mapping += 2) {
                    entries.put((byte) (mappings[index][mapping] >> 16)).putShort((short) mappings[index][mapping])
                            .putShort((short) mappings[index][mapping + 1]);
                }
                tables.writeBytes(entries.array());
            }
        }
        var length = base + tables.size();
        out.writeBytes(ByteBuffer.allocate(10).putShort((short) 14).putInt(length).putInt(records).array());
        out.writeBytes(recordBytes.array());
        out.writeBytes(tables.toByteArray());
        return out.toByteArray();
    }

    @Test
    @DisplayName("looks variation sequences up in default ranges and mappings, and finds nothing in damaged tables")
    void variations() throws Exception {
        var original = TrueTypeFont.read(font(), MediaLimits.DEFAULT);
        var a = original.glyph('A');
        var b = original.glyph('B');
        var map = format4(new int[][]{{0x41, 0x43, (a - 0x41) & 0xFFFF}, {0xFFFF, 0xFFFF, 1}},
                new int[][]{null, null});
        var sequences = format14(new int[][]{{0x41, 2, 0x50, 0}, null, null, {0x41, 0}},
                new int[][]{null, {0x41, b, 0x42, 60000}, null, {0x43, b}},
                new int[]{0xFE00, 0xFE01, 0xFE02, 0xE0100});
        var font = withCmap(List.of(new Subtable(0, 5, sequences), new Subtable(3, 1, map)), 0);
        assertEquals(font.glyph('B'), font.variationGlyph('B', 0xFE00), "a default sequence is the plain glyph");
        assertEquals(0, font.variationGlyph('P', 0xFE00), "a default sequence of an unmapped character");
        assertEquals(0, font.variationGlyph('D', 0xFE00));
        assertEquals(b, font.variationGlyph('A', 0xFE01));
        assertEquals(0, font.variationGlyph('B', 0xFE01), "a glyph past the font maps nothing");
        assertEquals(0, font.variationGlyph('C', 0xFE01));
        assertEquals(0, font.variationGlyph('A', 0xFE02), "a record without tables");
        assertEquals(b, font.variationGlyph('C', 0xE0100));
        assertEquals(font.glyph('A'), font.variationGlyph('A', 0xE0100));
        assertEquals(0, font.variationGlyph('A', 0xFE0F), "an unlisted selector");
        var cut = withCmap(List.of(new Subtable(3, 1, map), new Subtable(0, 5, sequences)), 20);
        assertEquals(0, cut.variationGlyph('C', 0xE0100), "tables cut by the end of the cmap");
        var counted = sequences.clone();
        ByteBuffer.wrap(counted).putInt(6, 1000);
        var lying = withCmap(List.of(new Subtable(0, 5, counted), new Subtable(3, 1, map)), 0);
        assertEquals(0, lying.variationGlyph('A', 0xFE01), "a record count past the table");
        var noVariations = withCmap(List.of(new Subtable(3, 1, map)), 0);
        assertEquals(0, noVariations.variationGlyph('A', 0xFE00));
    }

    @Test
    @DisplayName("gives empty extents to glyphs without contours and rejects glyphs outside the font")
    void extents() throws Exception {
        var font = TrueTypeFont.read(font(), MediaLimits.DEFAULT);
        assertArrayEquals(new int[4], font.extents(font.glyph(' ')));
        var box = font.extents(font.glyph('A'));
        assertTrue(box[2] > 0 && box[3] < 0, Arrays.toString(box));
        assertThrows(MediaException.Malformed.class, () -> font.extents(-1));
        assertThrows(MediaException.Malformed.class, () -> font.extents(font.glyphCount()));
    }
}

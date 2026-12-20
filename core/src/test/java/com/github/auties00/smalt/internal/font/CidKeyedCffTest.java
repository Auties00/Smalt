package com.github.auties00.smalt.internal.font;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.testkit.Conformance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reads CID-keyed CFF fonts (Adobe Technical Note #5176, sections 18 and 19): the synthetic CFF font rebuilt with
 * a {@code ROS} operator, two font dictionaries in an {@code FDArray}, each with its own private dictionary and local
 * subroutines, and an {@code FDSelect} of format 0 or 3 that gives the glyphs to the dictionaries in turn. Every
 * glyph must draw as in the name-keyed original, but the accented glyph, whose {@code seac} names its components by
 * Standard Encoding codes, which a CID-keyed font has no charset to resolve; and damaged selections are rejected.
 */
@DisplayName("CID-keyed CFF fonts")
class CidKeyedCffTest {
    /** A CFF INDEX: the start of each object and the end of the last. */
    record Index(int[] starts, int end) {
        int count() {
            return starts.length - 1;
        }

        static Index read(byte[] data, int at) {
            var buffer = ByteBuffer.wrap(data);
            var count = buffer.getShort(at) & 0xFFFF;
            if (count == 0) {
                return new Index(new int[]{at + 2}, at + 2);
            }
            var offSize = data[at + 2] & 0xFF;
            var base = at + 3 + (count + 1) * offSize - 1;
            var starts = new int[count + 1];
            for (var index = 0; index <= count; index++) {
                var value = 0;
                for (var b = 0; b < offSize; b++) {
                    value = value << 8 | data[at + 3 + index * offSize + b] & 0xFF;
                }
                starts[index] = base + value;
            }
            return new Index(starts, starts[count]);
        }
    }

    /** {@return the integer operands of each operator of a DICT, as Adobe Technical Note #5176 section 4 encodes} */
    static Map<Integer, List<Integer>> dict(byte[] data, int start, int end) {
        var result = new HashMap<Integer, List<Integer>>();
        var operands = new ArrayList<Integer>();
        var at = start;
        while (at < end) {
            var b0 = data[at++] & 0xFF;
            if (b0 <= 21) {
                var key = b0 == 12 ? 12 << 8 | data[at++] & 0xFF : b0;
                result.put(key, List.copyOf(operands));
                operands.clear();
            } else if (b0 == 28) {
                operands.add((int) (short) ((data[at] & 0xFF) << 8 | data[at + 1] & 0xFF));
                at += 2;
            } else if (b0 == 29) {
                operands.add(ByteBuffer.wrap(data).getInt(at));
                at += 4;
            } else if (b0 == 30) {
                while ((data[at] & 0x0F) != 0x0F && (data[at] & 0xF0) != 0xF0) {
                    at++;
                }
                at++;
                operands.add(0);
            } else if (b0 <= 246) {
                operands.add(b0 - 139);
            } else if (b0 <= 250) {
                operands.add((b0 - 247) * 256 + (data[at++] & 0xFF) + 108);
            } else {
                operands.add(-(b0 - 251) * 256 - (data[at++] & 0xFF) - 108);
            }
        }
        return result;
    }

    static byte[] index(List<byte[]> objects) {
        var out = new ByteArrayOutputStream();
        out.write(objects.size() >> 8);
        out.write(objects.size());
        if (objects.isEmpty()) {
            return out.toByteArray();
        }
        out.write(4);
        var offset = 1;
        for (var index = 0; index <= objects.size(); index++) {
            out.writeBytes(ByteBuffer.allocate(4).putInt(offset).array());
            if (index < objects.size()) {
                offset += objects.get(index).length;
            }
        }
        for (var object : objects) {
            out.writeBytes(object);
        }
        return out.toByteArray();
    }

    /** {@return a DICT entry with five-byte integer operands, so that its size does not depend on the values} */
    static byte[] entry(int operator, int... operands) {
        var out = new ByteArrayOutputStream();
        for (var operand : operands) {
            out.write(29);
            out.writeBytes(ByteBuffer.allocate(4).putInt(operand).array());
        }
        if (operator > 0xFF) {
            out.write(12);
        }
        out.write(operator & 0xFF);
        return out.toByteArray();
    }

    static byte[] concat(byte[]... parts) {
        var out = new ByteArrayOutputStream();
        for (var part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    static byte[] slice(byte[] data, int start, int end) {
        return java.util.Arrays.copyOfRange(data, start, end);
    }

    static List<byte[]> objects(byte[] data, Index index) {
        var result = new ArrayList<byte[]>();
        for (var at = 0; at < index.count(); at++) {
            result.add(slice(data, index.starts()[at], index.starts()[at + 1]));
        }
        return result;
    }

    /**
     * Rebuilds the CFF table of a font as a CID-keyed font.
     *
     * @param otf the font file
     * @param fdSelect the FDSelect table, or {@code null} for none
     * @param fdCount the number of font dictionaries
     * @return the font file with the rebuilt table appended and its directory record pointed at it
     */
    static byte[] cidKeyed(byte[] otf, byte[] fdSelect, int fdCount) {
        return cidKeyed(otf, fdSelect, fdCount, Map.of(), List.of());
    }

    static byte[] cidKeyed(byte[] otf, byte[] fdSelect, int fdCount, Map<Integer, byte[]> replaced,
                           List<byte[]> globals) {
        return cidKeyed(otf, fdSelect, fdCount, replaced, globals, new byte[0]);
    }

    /**
     * Rebuilds the CFF table of a font as a CID-keyed font with some charstrings replaced.
     *
     * @param otf the font file
     * @param fdSelect the FDSelect table, or {@code null} for none
     * @param fdCount the number of font dictionaries
     * @param replaced the charstrings that replace those of some glyphs, by glyph
     * @param globals the global subroutines added after the font's own
     * @param extraTop more entries of the top dictionary
     * @return the font file with the rebuilt table appended and its directory record pointed at it
     */
    static byte[] cidKeyed(byte[] otf, byte[] fdSelect, int fdCount, Map<Integer, byte[]> replaced,
                           List<byte[]> globals, byte[] extraTop) {
        var buffer = ByteBuffer.wrap(otf);
        var record = -1;
        for (var index = 0; index < (buffer.getShort(4) & 0xFFFF); index++) {
            if (new String(otf, 12 + 16 * index, 4, StandardCharsets.US_ASCII).equals("CFF ")) {
                record = 12 + 16 * index;
            }
        }
        var cff = buffer.getInt(record + 8);
        var names = Index.read(otf, cff + (otf[cff + 2] & 0xFF));
        var tops = Index.read(otf, names.end());
        var strings = Index.read(otf, tops.end());
        var top = dict(otf, tops.starts()[0], tops.starts()[1]);
        var charStrings = Index.read(otf, cff + top.get(17).getFirst());
        var privateOperands = top.get(18);
        var privateStart = cff + privateOperands.get(1);
        var privateDict = dict(otf, privateStart, privateStart + privateOperands.getFirst());
        var subrs = privateDict.containsKey(19) ? Index.read(otf, privateStart + privateDict.get(19).getFirst())
                : null;

        var stringObjects = objects(otf, strings);
        var adobe = 391 + stringObjects.size();
        stringObjects.add("Adobe".getBytes(StandardCharsets.US_ASCII));
        stringObjects.add("Identity".getBytes(StandardCharsets.US_ASCII));
        var namesBytes = index(objects(otf, names));
        var stringsBytes = index(stringObjects);
        var globalObjects = objects(otf, Index.read(otf, strings.end()));
        globalObjects.addAll(globals);
        var globalsBytes = index(globalObjects);
        var charStringObjects = objects(otf, charStrings);
        replaced.forEach(charStringObjects::set);
        var charStringsBytes = index(charStringObjects);
        var subrsBytes = subrs == null ? new byte[0] : index(objects(otf, subrs));
        // the private dictionary holds only its Subrs, which follow it
        var privateSize = subrs == null ? 0 : entry(19, 0).length;
        var topSize = entry(12 << 8 | 30, 0, 0, 0).length + entry(17, 0).length + entry(12 << 8 | 36, 0).length
                + (fdSelect == null ? 0 : entry(12 << 8 | 37, 0).length) + extraTop.length;
        var topIndexSize = index(List.of(new byte[topSize])).length;
        var fontDictSize = entry(18, 0, 0).length;
        var fdArraySize = index(java.util.Collections.nCopies(fdCount, new byte[fontDictSize])).length;
        var header = 4;
        var charStringsAt = header + namesBytes.length + topIndexSize + stringsBytes.length + globalsBytes.length;
        var fdArrayAt = charStringsAt + charStringsBytes.length;
        var privatesAt = fdArrayAt + fdArraySize;
        var privateBlock = privateSize + subrsBytes.length;
        var fdSelectAt = privatesAt + fdCount * privateBlock;
        var topDict = concat(entry(12 << 8 | 30, adobe, adobe + 1, 0), entry(17, charStringsAt),
                entry(12 << 8 | 36, fdArrayAt), fdSelect == null ? new byte[0] : entry(12 << 8 | 37, fdSelectAt),
                extraTop);
        var fontDicts = new ArrayList<byte[]>();
        var privates = new ByteArrayOutputStream();
        for (var fd = 0; fd < fdCount; fd++) {
            fontDicts.add(entry(18, privateSize, privatesAt + fd * privateBlock));
            if (subrs != null) {
                privates.writeBytes(entry(19, privateSize));
                privates.writeBytes(subrsBytes);
            }
        }
        var table = concat(new byte[]{1, 0, 4, 4}, namesBytes, index(List.of(topDict)), stringsBytes, globalsBytes,
                charStringsBytes, index(fontDicts), privates.toByteArray(), fdSelect == null ? new byte[0] : fdSelect);
        assertEquals(fdSelectAt + (fdSelect == null ? 0 : fdSelect.length), table.length);
        var start = (otf.length + 3) & ~3;
        var result = java.util.Arrays.copyOf(otf, start + table.length);
        System.arraycopy(table, 0, result, start, table.length);
        ByteBuffer.wrap(result).putInt(record + 8, start).putInt(record + 12, table.length);
        return result;
    }

    static byte[] format0(int glyphs, int fdCount) {
        var select = new byte[1 + glyphs];
        for (var glyph = 0; glyph < glyphs; glyph++) {
            select[1 + glyph] = (byte) (glyph % fdCount);
        }
        return select;
    }

    static byte[] format3(int glyphs, int fdCount) {
        var out = ByteBuffer.allocate(1 + 2 + 3 * glyphs + 2);
        out.put((byte) 3).putShort((short) glyphs);
        for (var glyph = 0; glyph < glyphs; glyph++) {
            out.putShort((short) glyph).put((byte) (glyph % fdCount));
        }
        out.putShort((short) glyphs);
        return out.array();
    }

    /** {@return the Type 2 encoding of an integer from -107 to 107} */
    static int n(int value) {
        return value + 139;
    }

    static byte[] charString(int... bytes) {
        var result = new byte[bytes.length];
        for (var index = 0; index < bytes.length; index++) {
            result[index] = (byte) bytes[index];
        }
        return result;
    }

    static TrueTypeFont original() throws Exception {
        return TrueTypeFont.read(Files.readAllBytes(Conformance.vector("smalt-cff.otf")), MediaLimits.DEFAULT);
    }

    @ParameterizedTest(name = "FDSelect format {0}")
    @ValueSource(ints = {0, 3})
    @DisplayName("draws every glyph as the name-keyed font does, whichever dictionary holds it")
    void outlines(int format) throws Exception {
        var data = Files.readAllBytes(Conformance.vector("smalt-cff.otf"));
        var original = original();
        var glyphs = original.glyphCount();
        var select = format == 0 ? format0(glyphs, 2) : format3(glyphs, 2);
        var cid = TrueTypeFont.read(cidKeyed(data, select, 2), MediaLimits.DEFAULT);
        assertTrue(cid.isPostScript());
        var seac = original.glyph(0xC0);
        var compared = 0;
        for (var glyph = 0; glyph < glyphs; glyph++) {
            if (glyph == seac) {
                continue;
            }
            assertEquals(FontConformanceTest.canonical(original.path(glyph)),
                    FontConformanceTest.canonical(cid.path(glyph)), "glyph " + glyph);
            compared++;
        }
        assertTrue(compared >= glyphs - 1);
    }

    @Test
    @DisplayName("needs no FDSelect for a single font dictionary")
    void singleDictionary() throws Exception {
        var data = Files.readAllBytes(Conformance.vector("smalt-cff.otf"));
        var original = original();
        var cid = TrueTypeFont.read(cidKeyed(data, null, 1), MediaLimits.DEFAULT);
        var glyph = original.glyph('A');
        assertEquals(FontConformanceTest.canonical(original.path(glyph)),
                FontConformanceTest.canonical(cid.path(glyph)));
    }

    @Test
    @DisplayName("rejects several dictionaries without an FDSelect, an unknown format and a missing dictionary")
    void damaged() throws Exception {
        var data = Files.readAllBytes(Conformance.vector("smalt-cff.otf"));
        var glyphs = original().glyphCount();
        assertThrows(MediaException.Malformed.class, () -> TrueTypeFont.read(cidKeyed(data, null, 2),
                MediaLimits.DEFAULT));
        var unknown = format0(glyphs, 2);
        unknown[0] = 5;
        assertThrows(MediaException.Malformed.class, () -> TrueTypeFont.read(cidKeyed(data, unknown, 2),
                MediaLimits.DEFAULT));
        var missing = format0(glyphs, 3);
        assertThrows(MediaException.Malformed.class, () -> TrueTypeFont.read(cidKeyed(data, missing, 2),
                MediaLimits.DEFAULT));
        assertThrows(MediaException.Malformed.class, () -> TrueTypeFont.read(cidKeyed(data, format0(glyphs, 1), 0),
                MediaLimits.DEFAULT));
    }

    @Test
    @DisplayName("runs the logical, division, storage and conditional operators as the Type 2 specification defines")
    void operators() throws Exception {
        var data = Files.readAllBytes(Conformance.vector("smalt-cff.otf"));
        var glyphs = original().glyphCount();
        var program = charString(n(0), n(0), 21,
                // 1 and 1 is 1, times 100; 0 or 0 is 0
                n(1), n(1), 12, 3, n(100), 12, 24, n(0), n(0), 12, 4, 5,
                // 1 and 0 is 0; 0 or 1 is 1, times 100
                n(1), n(0), 12, 3, n(0), n(1), 12, 4, n(100), 12, 24, 5,
                // 7 divided by 0 is 0; -50 stored at 3 and read back, a store at -1 and a read at 40 doing nothing
                n(7), n(0), 12, 12, n(9), n(-1), 12, 20, n(-50), n(3), 12, 20, n(3), 12, 21, n(40), 12, 21, 12, 10, 5,
                // ifelse: -100 since 1 <= 2, then -50 since 3 > 2
                n(-100), n(7), n(1), n(2), 12, 22, n(9), n(-50), n(3), n(2), 12, 22, 5,
                14);
        var font = TrueTypeFont.read(cidKeyed(data, format0(glyphs, 2), 2, Map.of(1, program), List.of()),
                MediaLimits.DEFAULT);
        assertEquals("M 0 0 L 100 0 L 100 100 L 100 50 Z", FontConformanceTest.canonical(font.path(1)));
    }

    @Test
    @DisplayName("rejects a charstring that overflows the operand stack or recurses past the nesting limit")
    void limits() throws Exception {
        var data = Files.readAllBytes(Conformance.vector("smalt-cff.otf"));
        var glyphs = original().glyphCount();
        var overflow = new int[50];
        java.util.Arrays.fill(overflow, n(1));
        var pushes = java.util.stream.IntStream.concat(java.util.Arrays.stream(overflow),
                java.util.stream.IntStream.of(14)).toArray();
        var globalCount = globalSubrCount(data);
        var recursive = charString(n(globalCount - 107), 29, 11);
        var calls = charString(n(globalCount - 107), 29, 14);
        var font = TrueTypeFont.read(cidKeyed(data, format0(glyphs, 2), 2,
                Map.of(1, charString(pushes), 2, calls), List.of(recursive)), MediaLimits.DEFAULT);
        assertThrows(MediaException.Malformed.class, () -> font.path(1));
        assertThrows(MediaException.Malformed.class, () -> font.path(2));
        assertThrows(MediaException.Malformed.class, () -> font.path(glyphs));
        assertThrows(MediaException.Malformed.class, () -> font.path(-1));
        assertEquals(FontConformanceTest.canonical(original().path(3)), FontConformanceTest.canonical(font.path(3)),
                "the other glyphs draw");
    }

    /** {@return the number of global subroutines of the font's CFF table} */
    static int globalSubrCount(byte[] otf) {
        var buffer = ByteBuffer.wrap(otf);
        for (var index = 0; index < (buffer.getShort(4) & 0xFFFF); index++) {
            if (new String(otf, 12 + 16 * index, 4, StandardCharsets.US_ASCII).equals("CFF ")) {
                var cff = buffer.getInt(12 + 16 * index + 8);
                var names = Index.read(otf, cff + (otf[cff + 2] & 0xFF));
                var tops = Index.read(otf, names.end());
                var strings = Index.read(otf, tops.end());
                return Index.read(otf, strings.end()).count();
            }
        }
        throw new AssertionError("no CFF table");
    }

    /** {@return a DICT real number operand, as Adobe Technical Note #5176 section 4 encodes it in nibbles} */
    static byte[] real(String number) {
        var nibbles = new ArrayList<Integer>();
        for (var index = 0; index < number.length(); index++) {
            var character = number.charAt(index);
            if (character == '.') {
                nibbles.add(10);
            } else if (character == '-') {
                nibbles.add(14);
            } else if (character == 'E' && index + 1 < number.length() && number.charAt(index + 1) == '-') {
                nibbles.add(12);
                index++;
            } else if (character == 'E') {
                nibbles.add(11);
            } else {
                nibbles.add(character - '0');
            }
        }
        nibbles.add(15);
        if (nibbles.size() % 2 != 0) {
            nibbles.add(15);
        }
        var out = new byte[1 + nibbles.size() / 2];
        out[0] = 30;
        for (var index = 0; index < nibbles.size(); index += 2) {
            out[1 + index / 2] = (byte) (nibbles.get(index) << 4 | nibbles.get(index + 1));
        }
        return out;
    }

    static byte[] fontMatrix(String... values) {
        var out = new ByteArrayOutputStream();
        for (var value : values) {
            out.writeBytes(real(value));
        }
        out.write(12);
        out.write(7);
        return out.toByteArray();
    }

    @Test
    @DisplayName("maps charstring units to design units by a FontMatrix other than the units per em's")
    void fontMatrices() throws Exception {
        var data = Files.readAllBytes(Conformance.vector("smalt-cff.otf"));
        var original = original();
        var glyphs = original.glyphCount();
        var glyph = original.glyph('A');
        var doubled = TrueTypeFont.read(cidKeyed(data, format0(glyphs, 1), 1, Map.of(), List.of(),
                fontMatrix("0.0009765625", "0", "0", "9.765625E-4", "0", "0")), MediaLimits.DEFAULT);
        var expected = new GlyphPath();
        expected.append(original.path(glyph), 2, 0, 0, 2, 0, 0);
        assertEquals(FontConformanceTest.canonical(expected), FontConformanceTest.canonical(doubled.path(glyph)));
        var sheared = TrueTypeFont.read(cidKeyed(data, format0(glyphs, 1), 1, Map.of(), List.of(),
                fontMatrix(".00048828125", "0", "0.000244140625", "4.8828125E-4", "-0.048828125", "0")),
                MediaLimits.DEFAULT);
        var shear = new GlyphPath();
        shear.append(original.path(glyph), 1, 0.5, 0, 1, -100, 0);
        assertEquals(FontConformanceTest.canonical(shear), FontConformanceTest.canonical(sheared.path(glyph)));
        var identity = TrueTypeFont.read(cidKeyed(data, format0(glyphs, 1), 1, Map.of(), List.of(),
                fontMatrix("0.00048828125", "0", "0", "0.00048828125", "0", "0")), MediaLimits.DEFAULT);
        assertEquals(FontConformanceTest.canonical(original.path(glyph)),
                FontConformanceTest.canonical(identity.path(glyph)));
        var shortMatrix = TrueTypeFont.read(cidKeyed(data, format0(glyphs, 1), 1, Map.of(), List.of(),
                fontMatrix("0.001", "0", "0")), MediaLimits.DEFAULT);
        assertEquals(FontConformanceTest.canonical(original.path(glyph)),
                FontConformanceTest.canonical(shortMatrix.path(glyph)), "a matrix of three values is ignored");
    }
}

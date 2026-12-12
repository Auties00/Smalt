package com.github.auties00.smalt.internal.font;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.testkit.Conformance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Checks the outlines and the shaping of OpenType fonts against independent references shipped with the
 * vectors ({@code tools/testdata/fonts/font-references.py}): the fontTools drawing of every glyph of the
 * synthetic CFF, CFF2 and TrueType fonts of {@code make-render-fonts.py}, of Source Sans 3 (CFF, subroutinized,
 * hinted) and of DejaVu Sans (TrueType, composites); and the HarfBuzz shaping of Latin, Cyrillic, Greek, Arabic
 * and Hebrew text with the synthetic shaping font, whose GSUB, GPOS and GDEF hold every lookup type, and with
 * the real fonts; and HarfBuzz's fallbacks with the fonts of {@code make-fallback-fonts.py}, which lack the layout
 * tables a script needs (marks placed by combining class, Arabic presentation forms and the Windows-1256
 * lookups, Hebrew presentation forms, Thai private-use glyphs, missing spaces, variation sequences), the Hangul
 * jamo features and automatic fractions. The one CFF glyph fontTools cannot draw, which uses the arithmetic
 * operators, is checked against the outline the Type 2 specification gives it.
 */
@DisplayName("OpenType outlines and shaping")
class FontConformanceTest {
    private static final Map<String, TrueTypeFont> FONTS = new HashMap<>();

    static synchronized TrueTypeFont font(String name) throws IOException, MediaException.Malformed,
            MediaException.Unsupported.Feature, MediaException.LimitExceeded {
        var font = FONTS.get(name);
        if (font == null) {
            font = TrueTypeFont.read(Files.readAllBytes(Conformance.vector(name)), MediaLimits.DEFAULT);
            FONTS.put(name, font);
        }
        return font;
    }

    static List<String[]> rows(String vector) throws IOException {
        var rows = new ArrayList<String[]>();
        for (var line : Files.readAllLines(Conformance.vector(vector), StandardCharsets.UTF_8)) {
            if (!line.isEmpty() && !line.startsWith("#")) {
                rows.add(line.split("\t", -1));
            }
        }
        return rows;
    }

    /** The path in the canonical text form of the references. */
    static String canonical(GlyphPath path) {
        var parts = new ArrayList<String>();
        var coordinates = path.coordinates();
        var at = 0;
        String start = null;
        for (var index = 0; index < path.size(); index++) {
            var verb = path.verb(index);
            var count = switch (verb) {
                case GlyphPath.QUAD -> 2;
                case GlyphPath.CUBIC -> 3;
                default -> 1;
            };
            var text = new StringBuilder(switch (verb) {
                case GlyphPath.MOVE -> "M";
                case GlyphPath.LINE -> "L";
                case GlyphPath.QUAD -> "Q";
                default -> "C";
            });
            for (var point = 0; point < 2 * count; point++) {
                text.append(' ').append(number(coordinates[at++]));
            }
            if (verb == GlyphPath.MOVE) {
                if (start != null) {
                    close(parts, start);
                }
                start = "L" + text.substring(1);
            }
            parts.add(text.toString());
        }
        if (start != null) {
            close(parts, start);
        }
        return String.join(" ", parts);
    }

    private static void close(List<String> parts, String start) {
        if (parts.getLast().equals(start)) {
            parts.removeLast();
        }
        parts.add("Z");
    }

    static String number(double value) {
        var text = String.format(java.util.Locale.ROOT, "%.3f", value);
        text = text.contains(".") ? text.replaceAll("0+$", "").replaceAll("\\.$", "") : text;
        return text.equals("-0") || text.isEmpty() ? "0" : text;
    }

    static String sha256(String text) throws NoSuchAlgorithmException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    @DisplayName("draws every glyph as fontTools does: CFF, CFF2 and TrueType, synthetic and real")
    void outlines() throws IOException, MediaException.Malformed, MediaException.Unsupported.Feature,
            MediaException.LimitExceeded, NoSuchAlgorithmException {
        var checked = new HashMap<String, Integer>();
        var failures = new ArrayList<String>();
        for (var row : rows("smalt-font-outlines.tsv")) {
            var font = font(row[0]);
            var glyph = Integer.parseInt(row[1]);
            var actual = canonical(font.path(glyph));
            var expected = row[2];
            if (expected.startsWith("sha256:")) {
                actual = "sha256:" + sha256(actual);
            }
            if (!expected.equals(actual) && failures.size() < 8) {
                failures.add(row[0] + " glyph " + glyph + ":\n  expected " + expected + "\n  actual   " + actual);
            }
            checked.merge(row[0], 1, Integer::sum);
        }
        assertTrue(failures.isEmpty(), String.join("\n", failures));
        assertEquals(12 - 1, checked.get("smalt-cff.otf"));
        assertEquals(4, checked.get("smalt-cff2.otf"));
        assertTrue(checked.get("adobe-SourceSans3-Regular.otf") > 1000, checked.toString());
        assertTrue(checked.get("dejavu-DejaVuSans.ttf") > 5000, checked.toString());
    }

    @Test
    @DisplayName("runs the arithmetic and storage operators as the Type 2 specification defines them")
    void arithmetic() throws IOException, MediaException.Malformed, MediaException.Unsupported.Feature,
            MediaException.LimitExceeded {
        var font = font("smalt-cff.otf");
        assertTrue(font.isPostScript());
        assertEquals("M 300 100 L 600 200 L 1300 200 L 1500 400 L 1600 0 Z", canonical(font.path(font.glyph('G'))));
    }

    @Test
    @DisplayName("reads the names, weights and metrics of the fonts")
    void names() throws IOException, MediaException.Malformed, MediaException.Unsupported.Feature,
            MediaException.LimitExceeded {
        var regular = font("smalt-render-regular.ttf");
        assertEquals(List.of("Smalt Render"), regular.familyNames());
        assertEquals(List.of("Smalt Render Regular"), regular.fullNames());
        assertEquals("SmaltRender-Regular", regular.postScriptName());
        assertEquals(400, regular.weight());
        assertFalse(regular.isBold());
        assertArrayEquals(new int[]{900, -300}, regular.windowsMetrics());
        assertArrayEquals(new int[]{300, 50}, regular.strikeout());
        var bold = font("smalt-render-bold.ttf");
        assertEquals(700, bold.weight());
        assertTrue(bold.isBold());
        assertEquals(List.of("Smalt Cff"), font("smalt-cff.otf").familyNames());
        assertEquals(2048, font("smalt-cff.otf").unitsPerEm());
        assertEquals(1, TrueTypeFont.count(new byte[64], MediaLimits.DEFAULT));
    }

    @Test
    @DisplayName("shapes text as HarfBuzz does: ligatures, contexts, kerning, marks, cursive, Arabic joining and the"
            + " syllables of the Indic, Khmer, Myanmar and Universal Shaping Engine scripts")
    void shaping() throws IOException, MediaException.Malformed, MediaException.Unsupported.Feature,
            MediaException.LimitExceeded {
        var rows = rows("smalt-font-shapings.tsv");
        assertTrue(rows.size() >= 85);
        assertShapings(rows);
    }

    @Test
    @DisplayName("shapes text with HarfBuzz's fallbacks for fonts without the layout tables a script needs, the"
            + " Hangul jamo features and automatic fractions")
    void fallbackShaping() throws IOException, MediaException.Malformed, MediaException.Unsupported.Feature,
            MediaException.LimitExceeded {
        var rows = rows("smalt-font-fallback-shapings.tsv");
        assertEquals(29, rows.size());
        assertShapings(rows);
    }

    @Test
    @DisplayName("reads the glyphs of variation sequences from cmap format 14 and HarfBuzz's ink extents")
    void variationsAndExtents() throws IOException, MediaException.Malformed, MediaException.Unsupported.Feature,
            MediaException.LimitExceeded {
        var font = font("smalt-fallback.ttf");
        // A+VS1 is a default sequence, B+VS2 and a+VS17 map to other glyphs, the rest are not defined
        assertEquals(font.glyph('A'), font.variationGlyph('A', 0xFE00));
        assertEquals(font.glyph(0xDF), font.variationGlyph('B', 0xFE01));
        assertEquals(font.glyph(0x251), font.variationGlyph('a', 0xE0100));
        assertEquals(0, font.variationGlyph('A', 0xFE01));
        assertEquals(0, font.variationGlyph('C', 0xFE00));
        assertEquals(0, font("smalt-shaping.ttf").variationGlyph('A', 0xFE00));
        // a glyph without contours has empty extents; a TrueType box starts at the left side bearing
        assertArrayEquals(new int[4], font.extents(font.glyph(' ')));
        var extents = font.extents(font.glyph('l'));
        assertTrue(extents[2] > 0 && extents[3] < 0 && extents[1] > 0, java.util.Arrays.toString(extents));
        var cff = font("smalt-fallback-cff.otf");
        var box = cff.path(cff.glyph('o')).controlBounds();
        var cffExtents = cff.extents(cff.glyph('o'));
        assertEquals(Math.round((float) box[0]), cffExtents[0]);
        assertEquals(Math.round((float) box[3]), cffExtents[1]);
    }

    private static void assertShapings(List<String[]> rows) throws IOException, MediaException.Malformed,
            MediaException.Unsupported.Feature, MediaException.LimitExceeded {
        var failures = new ArrayList<String>();
        for (var row : rows) {
            var font = font(row[0]);
            var rightToLeft = row[1].equals("rtl");
            var script = Character.UnicodeScript.forName(row[2]);
            var parts = row[3].split(" ");
            var codePoints = new int[parts.length];
            for (var index = 0; index < parts.length; index++) {
                codePoints[index] = Integer.parseInt(parts[index], 16);
            }
            var buffer = Shaper.shape(font, OpenTypeLayout.of(font), codePoints, 0, script, rightToLeft, true, true,
                    font::advance);
            if (rightToLeft) {
                buffer.reverse();
            }
            var actual = new ArrayList<String>();
            for (var index = 0; index < buffer.length(); index++) {
                var glyph = buffer.glyph(index);
                if (glyph < 0) {
                    // HarfBuzz keeps a default-ignorable character as the font's space glyph, or drops it when
                    // the font has no space; Smalt shapes it with no glyph
                    glyph = font.glyph(' ');
                    if (glyph == 0) {
                        continue;
                    }
                }
                actual.add(glyph + "@" + buffer.cluster(index) + ":"
                        + Math.round(buffer.xAdvance(index)) + "," + Math.round(buffer.yAdvance(index)) + ","
                        + Math.round(buffer.xOffset(index)) + "," + Math.round(buffer.yOffset(index)));
            }
            var text = String.join(" ", actual);
            if (!text.equals(row[4])) {
                failures.add(row[0] + " " + row[1] + " " + row[3]
                        + "\n  expected " + row[4] + "\n  actual   " + text);
            }
        }
        assertTrue(failures.isEmpty(), failures.size() + " shapings differ:\n" + String.join("\n", failures));
    }

    @Test
    @DisplayName("fails damaged CFF fonts with media exceptions only")
    void damaged() throws IOException {
        for (var name : new String[]{"smalt-cff.otf", "smalt-cff2.otf", "smalt-shaping.ttf"}) {
            var data = Files.readAllBytes(Conformance.vector(name));
            var random = new SplittableRandom(name.hashCode());
            for (var length = 0; length < data.length; length += 7) {
                exercise(java.util.Arrays.copyOf(data, length));
            }
            for (var round = 0; round < 1500; round++) {
                var copy = data.clone();
                for (var flips = 1 + random.nextInt(4); flips > 0; flips--) {
                    copy[random.nextInt(copy.length)] = (byte) random.nextInt(256);
                }
                exercise(copy);
            }
        }
    }

    @Test
    @DisplayName("fails the complex-script shaping of damaged layout tables with media exceptions only")
    void damagedComplexLayout() throws IOException {
        var cases = new Object[][]{
                {"noto-NotoSansDevanagari-Regular.ttf", Character.UnicodeScript.DEVANAGARI, "क्षत्रि र्कि ि क्‍ष"},
                {"noto-NotoSansMyanmar-Regular.ttf", Character.UnicodeScript.MYANMAR, "ကြော် င်္ဂ ေ"},
                {"noto-NotoSansKhmer-Regular.ttf", Character.UnicodeScript.KHMER, "ក្រើ ស្ត្រី ើ"},
                {"noto-NotoSansSinhala-Regular.ttf", Character.UnicodeScript.SINHALA, "ශ්‍රී කෝ ෙ"},
                {"noto-NotoSansThai-Regular.ttf", Character.UnicodeScript.THAI, "น้ำ กุ"}
        };
        for (var entry : cases) {
            var data = Files.readAllBytes(Conformance.vector((String) entry[0]));
            var codePoints = ((String) entry[2]).codePoints().toArray();
            var script = (Character.UnicodeScript) entry[1];
            var tables = layoutTables(data);
            var random = new SplittableRandom(entry[0].hashCode());
            for (var round = 0; round < 400; round++) {
                var copy = data.clone();
                for (var flips = 1 + random.nextInt(4); flips > 0; flips--) {
                    var table = tables[random.nextInt(tables.length)];
                    copy[table[0] + random.nextInt(table[1])] = (byte) random.nextInt(256);
                }
                try {
                    var font = TrueTypeFont.read(copy, MediaLimits.DEFAULT);
                    Shaper.shape(font, OpenTypeLayout.of(font), codePoints, 0, script, false, true, true,
                            font::advance);
                } catch (MediaException expected) {
                    // damaged layout tables fail the shaping
                }
            }
        }
    }

    @Test
    @DisplayName("fails the fallback shaping of damaged fonts with media exceptions only")
    void damagedFallback() throws IOException {
        Object[][] cases = {
                {"smalt-fallback.ttf", Character.UnicodeScript.ARABIC, true, "بِسْمِ لَا بّ لمح"},
                {"smalt-fallback.ttf", Character.UnicodeScript.LATIN, false, "e\u0301\u0323 A\uFE00 B\uFE01 a\u2003b"},
                {"smalt-fallback.ttf", Character.UnicodeScript.HEBREW, true, "שָׁלוֹם בּ"},
                {"smalt-fallback-cff.otf", Character.UnicodeScript.LATIN, false, "e\u0301 o\u0323"},
                {"smalt-fallback-thai.ttf", Character.UnicodeScript.THAI, false, "ปู่ ญุ ฟิ้"},
                {"smalt-jamo.ttf", Character.UnicodeScript.HANGUL, false, "가\u302E \u1100\u1161\u11A8 \uB098 \u302F"},
                {"smalt-win1256.ttf", Character.UnicodeScript.ARABIC, true, "بسم لا بّ"}
        };
        for (var entry : cases) {
            var data = Files.readAllBytes(Conformance.vector((String) entry[0]));
            var codePoints = ((String) entry[3]).codePoints().toArray();
            var script = (Character.UnicodeScript) entry[1];
            var tables = tables(data, "cmap", "glyf", "loca", "hmtx", "GSUB", "CFF ");
            var random = new SplittableRandom(entry[0].hashCode() + entry[3].hashCode());
            for (var round = 0; round < 300; round++) {
                var copy = data.clone();
                for (var flips = 1 + random.nextInt(4); flips > 0; flips--) {
                    var table = tables[random.nextInt(tables.length)];
                    copy[table[0] + random.nextInt(table[1])] = (byte) random.nextInt(256);
                }
                try {
                    var font = TrueTypeFont.read(copy, MediaLimits.DEFAULT);
                    Shaper.shape(font, OpenTypeLayout.of(font), codePoints, 0, script, (boolean) entry[2], true,
                            true, font::advance);
                } catch (MediaException expected) {
                    // a damaged font fails the shaping
                }
            }
        }
    }

    /**
     * {@return the offset and length of the named tables of a font file}
     */
    private static int[][] tables(byte[] data, String... names) {
        var buffer = java.nio.ByteBuffer.wrap(data);
        var tables = new ArrayList<int[]>();
        for (var index = 0; index < (buffer.getShort(4) & 0xFFFF); index++) {
            var record = 12 + 16 * index;
            var tag = new String(data, record, 4, StandardCharsets.US_ASCII);
            if (List.of(names).contains(tag) && buffer.getInt(record + 12) > 0) {
                tables.add(new int[]{buffer.getInt(record + 8), buffer.getInt(record + 12)});
            }
        }
        return tables.toArray(int[][]::new);
    }

    /**
     * {@return the offset and length of the GSUB, GPOS and GDEF tables of a font file}
     */
    private static int[][] layoutTables(byte[] data) {
        var buffer = java.nio.ByteBuffer.wrap(data);
        var tables = new ArrayList<int[]>();
        for (var index = 0; index < (buffer.getShort(4) & 0xFFFF); index++) {
            var record = 12 + 16 * index;
            var tag = new String(data, record, 4, StandardCharsets.US_ASCII);
            if (tag.equals("GSUB") || tag.equals("GPOS") || tag.equals("GDEF")) {
                tables.add(new int[]{buffer.getInt(record + 8), buffer.getInt(record + 12)});
            }
        }
        return tables.toArray(int[][]::new);
    }

    static void exercise(byte[] data) {
        TrueTypeFont font;
        try {
            font = TrueTypeFont.read(data, MediaLimits.DEFAULT);
        } catch (MediaException expected) {
            return;
        }
        for (var glyph = 0; glyph < font.glyphCount(); glyph++) {
            try {
                var raster = new Rasterizer(32, 32);
                font.path(glyph).flatten(new double[]{0.01, 0, 4, 0, -0.01, 24, 0, 0, 1}, 0.1, raster);
                raster.fill();
            } catch (MediaException expected) {
                // a damaged glyph fails alone
            }
        }
        try {
            OpenTypeLayout layout;
            layout = OpenTypeLayout.of(font);
            Shaper.shape(font, layout, "office بلا é".codePoints().toArray(), 0,
                    Character.UnicodeScript.LATIN, false, true, true, font::advance);
            Shaper.shape(font, layout, "بلاَ".codePoints().toArray(), 0,
                    Character.UnicodeScript.ARABIC, true, true, true, font::advance);
        } catch (MediaException expected) {
            // damaged layout tables fail the shaping
        }
    }

    @Test
    @DisplayName("keeps a deleted or duplicated glyph's bookkeeping consistent")
    void buffer() {
        var buffer = new ShapeBuffer(new int[]{'a', 'b', 'c'}, new int[]{0, 1, 2});
        buffer.glyphs[1] = 7;
        buffer.duplicate(1, 2);
        assertEquals(5, buffer.length());
        assertEquals(7, buffer.glyph(3));
        assertEquals(1, buffer.cluster(3));
        buffer.remove(0);
        assertEquals(4, buffer.length());
        assertEquals(2, buffer.cluster(3));
        buffer.reverse();
        assertEquals(2, buffer.cluster(0));
        if (buffer.length() != 4) {
            fail();
        }
    }
}

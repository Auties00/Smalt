package com.github.auties00.smalt.internal.font;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.testkit.Conformance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Compares the shaping of generated syllables with HarfBuzz's ({@code tools/testdata/fonts/shaping-cases.py} wrote
 * the references): runs drawn from the blocks of the Indic, Myanmar, Khmer, Universal Shaping Engine, Thai, Lao,
 * Arabic and Hebrew scripts, with joiners, dotted circles and spaces between them, in the Noto fonts and DejaVu
 * Sans, and in fonts whose new Indic script tag is renamed so that they are shaped by the old specification (or by
 * their default script); runs of marks in the fallback font, which has no mark positioning, placed by their
 * combining classes; and runs of a font the reference script writes with the lookups the hosted fonts lack.
 */
@DisplayName("shaping of generated syllables against HarfBuzz")
class ShapingCasesTest {
    private static final Map<String, TrueTypeFont> FONTS = new HashMap<>();

    /** Renames a script tag of the GSUB and GPOS script lists, or of the one named, as the reference script does. */
    static byte[] patched(byte[] data, String patch) {
        if (patch.equals("-")) {
            return data;
        }
        var old = patch.substring(0, 4).getBytes(StandardCharsets.US_ASCII);
        var renamed = patch.substring(5, 9).getBytes(StandardCharsets.US_ASCII);
        var only = patch.length() > 10 ? patch.substring(10) : null;
        var copy = data.clone();
        var buffer = ByteBuffer.wrap(copy);
        for (var index = 0; index < (buffer.getShort(4) & 0xFFFF); index++) {
            var record = 12 + 16 * index;
            var tag = new String(copy, record, 4, StandardCharsets.US_ASCII);
            if (only != null ? !tag.equals(only) : !tag.equals("GSUB") && !tag.equals("GPOS")) {
                continue;
            }
            var table = buffer.getInt(record + 8);
            var scripts = table + (buffer.getShort(table + 4) & 0xFFFF);
            for (var entry = 0; entry < (buffer.getShort(scripts) & 0xFFFF); entry++) {
                var at = scripts + 2 + 6 * entry;
                if (java.util.Arrays.equals(copy, at, at + 4, old, 0, 4)) {
                    System.arraycopy(renamed, 0, copy, at, 4);
                }
            }
        }
        return copy;
    }

    static synchronized TrueTypeFont font(String name, String patch) throws Exception {
        var key = name + " " + patch;
        var font = FONTS.get(key);
        if (font == null) {
            byte[] data;
            if (name.equals("smalt-lookups.ttf")) {
                // written by the reference script next to the references
                try (var stream = Objects.requireNonNull(ShapingCasesTest.class.getResourceAsStream(name))) {
                    data = stream.readAllBytes();
                }
            } else {
                data = Files.readAllBytes(Conformance.vector(name));
            }
            font = TrueTypeFont.read(patched(data, patch), MediaLimits.DEFAULT);
            FONTS.put(key, font);
        }
        return font;
    }

    static List<String[]> rows() throws IOException {
        String text;
        try (InputStream stream = Objects.requireNonNull(ShapingCasesTest.class.getResourceAsStream(
                "shaping-cases.tsv"))) {
            text = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
        var rows = new ArrayList<String[]>();
        for (var line : text.split("\n")) {
            if (!line.isEmpty() && !line.startsWith("#")) {
                rows.add(line.split("\t", -1));
            }
        }
        return rows;
    }

    static String shape(TrueTypeFont font, boolean rightToLeft, Character.UnicodeScript script, int[] codePoints)
            throws Exception {
        var buffer = Shaper.shape(font, OpenTypeLayout.of(font), codePoints, 0, script, rightToLeft, true, true,
                font::advance);
        if (rightToLeft) {
            buffer.reverse();
        }
        var glyphs = new ArrayList<String>();
        for (var index = 0; index < buffer.length(); index++) {
            var glyph = buffer.glyph(index);
            if (glyph < 0) {
                // HarfBuzz keeps a default-ignorable character as the font's space glyph, or drops it when the
                // font has no space; Smalt shapes it with no glyph
                glyph = font.glyph(' ');
                if (glyph == 0) {
                    continue;
                }
            }
            glyphs.add(glyph + "@" + buffer.cluster(index) + ":" + Math.round(buffer.xAdvance(index)) + ","
                    + Math.round(buffer.yAdvance(index)) + "," + Math.round(buffer.xOffset(index)) + ","
                    + Math.round(buffer.yOffset(index)));
        }
        return String.join(" ", glyphs);
    }

    @Test
    @DisplayName("shapes every generated run as HarfBuzz does")
    void matches() throws Exception {
        var rows = rows();
        assertTrue(rows.size() >= 4800, "rows: " + rows.size());
        var failures = new ArrayList<String>();
        var checked = new HashMap<String, Integer>();
        for (var row : rows) {
            var font = font(row[0], row[1]);
            var parts = row[4].split(" ");
            var codePoints = new int[parts.length];
            for (var index = 0; index < parts.length; index++) {
                codePoints[index] = Integer.parseInt(parts[index], 16);
            }
            var actual = shape(font, row[2].equals("rtl"), Character.UnicodeScript.forName(row[3]), codePoints);
            if (!actual.equals(row[5])) {
                failures.add(row[0] + " " + row[1] + " " + row[3] + " " + row[4] + "\n  expected " + row[5]
                        + "\n  actual   " + actual);
            }
            checked.merge(row[0] + " " + row[1], 1, Integer::sum);
        }
        assertTrue(failures.isEmpty(), failures.size() + " shapings differ:\n" + String.join("\n", failures));
        assertEquals(280, checked.get("noto-NotoSansDevanagari-Regular.ttf dev2>dev1"));
    }
}

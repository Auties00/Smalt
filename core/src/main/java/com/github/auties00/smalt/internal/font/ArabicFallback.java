/* Ports HarfBuzz 15.0.0 (hb-ot-shaper-arabic-fallback.hh, hb-ot-shaper-arabic-win1256.hh). Copyright the HarfBuzz
 * authors (COPYING); "Old MIT" License. Modified for Smalt. */
package com.github.auties00.smalt.internal.font;

import com.github.auties00.smalt.exception.MediaException;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The joining forms and ligatures of a font with Arabic glyphs but no Arabic {@code GSUB}, as HarfBuzz's
 * (MIT License) Arabic fallback shaping synthesizes them: single substitutions to the Arabic Presentation
 * Forms-B the font maps for {@code init}, {@code medi}, {@code fina} and {@code isol}, then {@code rlig}
 * ligatures of presentation forms (three-glyph ligatures, the lam-alef and other two-glyph ligatures, and
 * the shadda ligatures with other marks), each lookup applied to the glyphs of its feature's mask. A font
 * without such presentation forms whose glyphs sit where the Windows-1256 code page puts the Arabic letters
 * gets HarfBuzz's lookups for that encoding instead.
 */
final class ArabicFallback {
    private static final int IGNORE_MARKS = 0x08;

    /**
     * The fallback features, in the order their lookups apply: the joining forms, in the column order of
     * the shaping table, then the three ligature lookups.
     */
    private static final String[] FEATURES = {"init", "medi", "fina", "isol", "rlig", "rlig", "rlig"};

    /**
     * Per character from U+0621: its initial, medial, final and isolated presentation forms.
     */
    private static final Map<Integer, int[]> SHAPING = new LinkedHashMap<>();

    /**
     * The ligature tables, each a list of first character, components and ligature.
     */
    private static final List<int[]> LIGATURES_3 = new ArrayList<>();
    private static final List<int[]> LIGATURES = new ArrayList<>();
    private static final List<int[]> MARK_LIGATURES = new ArrayList<>();

    static {
        for (var row : ComplexShaper.read("arabic-fallback.tsv")) {
            var values = new int[row.length - 1];
            for (var index = 1; index < row.length; index++) {
                values[index - 1] = Integer.parseInt(row[index], 16);
            }
            switch (row[0]) {
                case "s" -> SHAPING.put(values[0], Arrays.copyOfRange(values, 1, 5));
                case "l" -> LIGATURES.add(values);
                case "m" -> MARK_LIGATURES.add(values);
                case "3" -> LIGATURES_3.add(values);
                default -> throw new IllegalStateException("unknown row " + row[0]);
            }
        }
    }

    private final OpenTypeLayout layout;
    private final int[] lookups;
    private final int[] masks;

    private ArabicFallback(OpenTypeLayout layout, int[] lookups, int[] masks) {
        this.layout = layout;
        this.lookups = lookups;
        this.masks = masks;
    }

    /**
     * Builds the fallback of a plan, as HarfBuzz's {@code arabic_fallback_plan_create} does.
     *
     * @param plan the plan of an Arabic run whose font lacks the joining features
     * @return the fallback, or {@code null} when the font has neither presentation forms nor the
     * Windows-1256 layout
     */
    static ArabicFallback of(ShapePlan plan) throws MediaException.Malformed {
        var font = plan.layout.font();
        var lookups = new ArrayList<Lookup>();
        var masks = new ArrayList<Integer>();
        for (var index = 0; index < FEATURES.length; index++) {
            var mask = plan.oneMask(FEATURES[index]);
            if (mask == 0) {
                continue;
            }
            var lookup = switch (index) {
                case 0, 1, 2, 3 -> single(font, index);
                case 4 -> ligature(font, LIGATURES_3, IGNORE_MARKS);
                case 5 -> ligature(font, LIGATURES, IGNORE_MARKS);
                default -> ligature(font, MARK_LIGATURES, 0);
            };
            if (lookup != null) {
                lookups.add(lookup);
                masks.add(mask);
            }
        }
        if (lookups.isEmpty()) {
            win1256(plan, lookups, masks);
        }
        if (lookups.isEmpty()) {
            return null;
        }
        var indices = new int[lookups.size()];
        for (var index = 0; index < indices.length; index++) {
            indices[index] = index;
        }
        return new ArabicFallback(plan.layout.withSubstitutions(table(lookups)), indices,
                masks.stream().mapToInt(Integer::intValue).toArray());
    }

    /**
     * Applies the fallback lookups to a run.
     *
     * @param buffer the glyphs
     * @param rightToLeft whether the run is right-to-left
     */
    void apply(ShapeBuffer buffer, boolean rightToLeft) throws MediaException.LimitExceeded, MediaException.Malformed {
        layout.substitute(buffer, lookups, masks, rightToLeft);
    }

    /**
     * A lookup to serialize: its type, flags and subtables.
     */
    private record Lookup(int type, int flag, List<byte[]> subtables) {
    }

    private static Lookup single(TrueTypeFont font, int column) throws MediaException.Malformed {
        var pairs = new ArrayList<int[]>();
        for (var entry : SHAPING.entrySet()) {
            var form = entry.getValue()[column];
            if (form == 0) {
                continue;
            }
            var from = font.glyph(entry.getKey());
            var to = font.glyph(form);
            if (from == 0 || to == 0 || from == to || from > 0xFFFF || to > 0xFFFF) {
                continue;
            }
            pairs.add(new int[]{from, to});
        }
        if (pairs.isEmpty()) {
            return null;
        }
        pairs.sort((a, b) -> Integer.compare(a[0], b[0]));
        return new Lookup(1, IGNORE_MARKS, List.of(singleSubtable(pairs)));
    }

    private static Lookup ligature(TrueTypeFont font, List<int[]> table, int flag) throws MediaException.Malformed {
        // the first glyphs in table order, then sorted by glyph (stable), each with its ligatures
        var firsts = new ArrayList<int[]>();
        var seen = new ArrayList<Integer>();
        for (var row : table) {
            if (!seen.contains(row[0])) {
                seen.add(row[0]);
                var glyph = font.glyph(row[0]);
                if (glyph != 0) {
                    firsts.add(new int[]{glyph, row[0]});
                }
            }
        }
        firsts.sort((a, b) -> Integer.compare(a[0], b[0]));
        var sets = new ArrayList<int[]>();
        var ligatures = new ArrayList<List<int[]>>();
        var total = 0;
        for (var first : firsts) {
            var list = new ArrayList<int[]>();
            for (var row : table) {
                if (row[0] != first[1]) {
                    continue;
                }
                var ligature = font.glyph(row[row.length - 1]);
                if (ligature == 0) {
                    continue;
                }
                var components = new int[row.length - 2];
                var matched = true;
                for (var index = 0; index < components.length && matched; index++) {
                    components[index] = font.glyph(row[1 + index]);
                    matched = row[1 + index] != 0 && components[index] != 0;
                }
                if (matched) {
                    var entry = new int[components.length + 1];
                    entry[0] = ligature;
                    System.arraycopy(components, 0, entry, 1, components.length);
                    list.add(entry);
                }
            }
            sets.add(new int[]{first[0]});
            ligatures.add(list);
            total += list.size();
        }
        if (total == 0) {
            return null;
        }
        return new Lookup(4, flag, List.of(ligatureSubtable(sets, ligatures)));
    }

    /**
     * Adds HarfBuzz's lookups for fonts laid out by the Windows-1256 code page, when the font maps alef,
     * lam, alef maksura, yeh and sukun to the glyphs of their code page bytes.
     */
    private static void win1256(ShapePlan plan, List<Lookup> lookups, List<Integer> masks)
            throws MediaException.Malformed {
        var font = plan.layout.font();
        if (font.glyph(0x0627) != 199 || font.glyph(0x0644) != 225 || font.glyph(0x0649) != 236
                || font.glyph(0x064A) != 237 || font.glyph(0x0652) != 250) {
            return;
        }
        var initMedi = singleSubtable(pairs(new int[]{198, 200, 201, 202, 203, 204, 205, 206, 211, 212, 213, 214, 223,
                225, 227, 228, 236, 237}, new int[]{162, 4, 5, 5, 6, 7, 9, 11, 13, 14, 15, 26, 140, 141, 142, 143, 154,
                154}));
        var init = singleSubtable(pairs(new int[]{218, 219, 221, 222, 229}, new int[]{27, 30, 128, 131, 144}));
        var medi = singleSubtable(pairs(new int[]{218, 219, 221, 222, 229}, new int[]{28, 31, 129, 138, 149}));
        var fina = singleSubtable(pairs(new int[]{194, 195, 197, 198, 199, 201, 204, 205, 206, 218, 219, 229, 236,
                237}, new int[]{2, 1, 3, 181, 0, 159, 8, 10, 12, 29, 127, 152, 160, 156}));
        var lamAlef = singleSubtable(pairs(new int[]{165, 178, 180, 252}, new int[]{170, 179, 185, 255}));
        var lamLigatures = ligatureSubtable(List.of(new int[]{225}), List.of(List.of(new int[]{165, 199},
                new int[]{178, 195}, new int[]{180, 194}, new int[]{252, 197})));
        var shaddaLigatures = ligatureSubtable(List.of(new int[]{248}), List.of(List.of(new int[]{172, 243},
                new int[]{173, 245}, new int[]{175, 246})));
        var manifest = new Object[][]{
                {"rlig", new Lookup(4, IGNORE_MARKS, List.of(lamLigatures))},
                {"init", new Lookup(1, IGNORE_MARKS, List.of(initMedi, init))},
                {"medi", new Lookup(1, IGNORE_MARKS, List.of(initMedi, medi, lamAlef))},
                {"fina", new Lookup(1, IGNORE_MARKS, List.of(fina, lamAlef))},
                {"rlig", new Lookup(4, 0, List.of(shaddaLigatures))}
        };
        for (var entry : manifest) {
            var mask = plan.oneMask((String) entry[0]);
            if (mask != 0) {
                lookups.add((Lookup) entry[1]);
                masks.add(mask);
            }
        }
    }

    private static List<int[]> pairs(int[] from, int[] to) {
        var pairs = new ArrayList<int[]>();
        for (var index = 0; index < from.length; index++) {
            pairs.add(new int[]{from[index], to[index]});
        }
        return pairs;
    }

    /**
     * {@return a single substitution subtable (format 2) of glyph pairs sorted by their first glyph}
     */
    private static byte[] singleSubtable(List<int[]> pairs) {
        var out = new ByteArrayOutputStream();
        u16(out, 2);
        u16(out, 6 + 2 * pairs.size());
        u16(out, pairs.size());
        for (var pair : pairs) {
            u16(out, pair[1]);
        }
        coverage(out, pairs.stream().mapToInt(pair -> pair[0]).toArray());
        return out.toByteArray();
    }

    /**
     * {@return a ligature substitution subtable (format 1): per first glyph (sorted), its ligatures as
     * the ligature glyph and the component glyphs after the first}
     */
    private static byte[] ligatureSubtable(List<int[]> firsts, List<List<int[]>> ligatures) {
        var sets = new ArrayList<byte[]>();
        for (var list : ligatures) {
            var set = new ByteArrayOutputStream();
            u16(set, list.size());
            var offset = 2 + 2 * list.size();
            for (var ligature : list) {
                u16(set, offset);
                offset += 2 + 2 * ligature.length;
            }
            for (var ligature : list) {
                u16(set, ligature[0]);
                u16(set, ligature.length);
                for (var index = 1; index < ligature.length; index++) {
                    u16(set, ligature[index]);
                }
            }
            sets.add(set.toByteArray());
        }
        var out = new ByteArrayOutputStream();
        var header = 6 + 2 * sets.size();
        var offset = header;
        for (var set : sets) {
            offset += set.length;
        }
        u16(out, 1);
        u16(out, offset);
        u16(out, sets.size());
        offset = header;
        for (var set : sets) {
            u16(out, offset);
            offset += set.length;
        }
        for (var set : sets) {
            out.writeBytes(set);
        }
        coverage(out, firsts.stream().mapToInt(first -> first[0]).toArray());
        return out.toByteArray();
    }

    private static void coverage(ByteArrayOutputStream out, int[] glyphs) {
        u16(out, 1);
        u16(out, glyphs.length);
        for (var glyph : glyphs) {
            u16(out, glyph);
        }
    }

    /**
     * {@return a {@code GSUB} table holding the lookups, with empty script and feature lists}
     */
    private static byte[] table(List<Lookup> lookups) {
        var lookupTables = new ArrayList<byte[]>();
        for (var lookup : lookups) {
            var out = new ByteArrayOutputStream();
            u16(out, lookup.type());
            u16(out, lookup.flag());
            u16(out, lookup.subtables().size());
            var offset = 6 + 2 * lookup.subtables().size();
            for (var subtable : lookup.subtables()) {
                u16(out, offset);
                offset += subtable.length;
            }
            for (var subtable : lookup.subtables()) {
                out.writeBytes(subtable);
            }
            lookupTables.add(out.toByteArray());
        }
        var out = new ByteArrayOutputStream();
        u16(out, 1);
        u16(out, 0);
        u16(out, 10);
        u16(out, 12);
        u16(out, 14);
        u16(out, 0);
        u16(out, 0);
        u16(out, lookupTables.size());
        var offset = 2 + 2 * lookupTables.size();
        for (var table : lookupTables) {
            u16(out, offset);
            offset += table.length;
        }
        for (var table : lookupTables) {
            out.writeBytes(table);
        }
        return out.toByteArray();
    }

    private static void u16(ByteArrayOutputStream out, int value) {
        out.write(value >>> 8 & 0xFF);
        out.write(value & 0xFF);
    }
}

/* Ports HarfBuzz 15.0.0 (hb-ot-shape-normalize.cc). Copyright the HarfBuzz authors (COPYING); "Old MIT" License.
 * Modified for Smalt. */
package com.github.auties00.smalt.internal.font;

import com.github.auties00.smalt.exception.MediaException;
import java.util.HashMap;
import java.util.Map;

/**
 * Normalizes the characters of a run for a font, as HarfBuzz's (MIT License) {@code _hb_ot_shape_normalize}
 * does: each character the font lacks (or, when the shaper wants it, every character of a cluster with
 * marks) is decomposed through its canonical decompositions into parts the font has; the marks of each
 * run are sorted by their modified combining classes; and, unless the shaper wants decomposed text, each
 * mark is composed back into the character before it when canonical composition allows it and the font
 * has the composite. A cluster with a variation selector is not normalized: a base and selector the
 * font's {@code cmap} format 14 maps become that glyph, other selectors stay for {@code GSUB}. A space
 * character the font lacks becomes the font's space glyph, its width set later
 * ({@link FallbackPositioning#spaces}).
 *
 * <p>The decompositions come from the Unicode Character Database 16.0.0 ({@code UnicodeData.txt} and
 * {@code CompositionExclusions.txt}); Hangul syllables are decomposed algorithmically.
 */
final class Normalizer {
    /**
     * The most marks of a run that are sorted.
     */
    private static final int MAX_COMBINING_MARKS = 32;

    private static final Map<Integer, int[]> DECOMPOSITIONS = new HashMap<>();
    private static final Map<Long, Integer> COMPOSITIONS = new HashMap<>();

    static {
        for (var row : ComplexShaper.read("decompositions.tsv")) {
            var codePoint = Integer.parseInt(row[0], 16);
            var first = Integer.parseInt(row[1], 16);
            var parts = row[2].equals("-") ? new int[]{first} : new int[]{first, Integer.parseInt(row[2], 16)};
            DECOMPOSITIONS.put(codePoint, parts);
            if (row.length > 3 && row[3].equals("c")) {
                COMPOSITIONS.put((long) parts[0] << 32 | parts[1], codePoint);
            }
        }
    }

    private Normalizer() {
        throw new AssertionError();
    }

    /**
     * {@return the canonical decomposition of a character, its one or two parts, or {@code null}}
     *
     * @param codePoint the character
     */
    static int[] decompose(int codePoint) {
        var index = codePoint - 0xAC00;
        if (index >= 0 && index < 11172) {
            var trailing = index % 28;
            return trailing == 0 ? new int[]{0x1100 + index / 588, 0x1161 + index % 588 / 28}
                    : new int[]{codePoint - trailing, 0x11A7 + trailing};
        }
        return DECOMPOSITIONS.get(codePoint);
    }

    /**
     * {@return the primary composite of two characters, or -1}
     *
     * @param first the first character
     * @param second the second character
     */
    static int compose(int first, int second) {
        if (first >= 0x1100 && first < 0x1113 && second >= 0x1161 && second < 0x1176) {
            return 0xAC00 + ((first - 0x1100) * 21 + second - 0x1161) * 28;
        }
        var index = first - 0xAC00;
        if (index >= 0 && index < 11172 && index % 28 == 0 && second > 0x11A7 && second < 0x11C3) {
            return first + second - 0x11A7;
        }
        var composite = COMPOSITIONS.get((long) first << 32 | second);
        return composite == null ? -1 : composite;
    }

    /**
     * Normalizes a run for a font.
     *
     * @param plan the plan, whose shaper chooses the mode, decompositions and compositions
     * @param buffer the characters; replaced by the normalized characters, with their nominal glyphs
     */
    static void normalize(ShapePlan plan, ShapeBuffer buffer) throws MediaException.Malformed {
        if (buffer.length == 0) {
            return;
        }
        var shaper = plan.shaper;
        var font = plan.layout.font();
        var mode = shaper.normalization();
        if (mode == ComplexShaper.Normalization.AUTO) {
            mode = ComplexShaper.Normalization.COMPOSED_DIACRITICS;
        }
        var alwaysShortCircuit = mode == ComplexShaper.Normalization.NONE;
        var mightShortCircuit = alwaysShortCircuit || mode != ComplexShaper.Normalization.DECOMPOSED
                && mode != ComplexShaper.Normalization.COMPOSED_DIACRITICS_NO_SHORT_CIRCUIT;
        // first round: decompose
        var out = new ShapeBuffer(new int[0], new int[0]);
        var count = buffer.length;
        var allSimple = true;
        var index = 0;
        while (index < count) {
            var end = index + 1;
            while (end < count && !buffer.isUnicodeMark(end)) {
                end++;
            }
            if (end < count) {
                end--;
            }
            if (mightShortCircuit) {
                while (index < end && font.glyph(buffer.codePoints[index]) != 0) {
                    out.append(buffer, index);
                    out.glyphs[out.length - 1] = font.glyph(buffer.codePoints[index]);
                    index++;
                }
            }
            while (index < end) {
                decomposeCurrent(shaper, font, buffer, index, out, mightShortCircuit);
                index++;
            }
            if (index == count) {
                break;
            }
            allSimple = false;
            end = index + 1;
            while (end < count && buffer.isUnicodeMark(end)) {
                end++;
            }
            var hasSelector = false;
            for (var at = index; at < end && !hasSelector; at++) {
                hasSelector = isVariationSelector(buffer.codePoints[at]);
            }
            if (hasSelector) {
                index = variationSelectorCluster(font, buffer, index, end, out);
                continue;
            }
            while (index < end) {
                decomposeCurrent(shaper, font, buffer, index, out, alwaysShortCircuit);
                index++;
            }
        }
        buffer.assign(out);
        // second round: reorder marks
        if (!allSimple) {
            count = buffer.length;
            for (var start = 0; start < count; start++) {
                if (buffer.combiningClass(start) == 0) {
                    continue;
                }
                var end = start + 1;
                while (end < count && buffer.combiningClass(end) != 0) {
                    end++;
                }
                if (end - start > MAX_COMBINING_MARKS) {
                    start = end;
                    continue;
                }
                sortMarks(buffer, start, end);
                shaper.reorderMarks(plan, buffer, start, end);
                start = end;
            }
        }
        // a combining grapheme joiner that blocked no reordering is skipped by the lookups
        for (var at = 1; at + 1 < buffer.length; at++) {
            if (buffer.codePoints[at] == 0x34F && (buffer.combiningClass(at + 1) == 0
                    || buffer.combiningClass(at - 1) <= buffer.combiningClass(at + 1))) {
                buffer.unicodeFlags[at] &= ~ShapeBuffer.HIDDEN;
            }
        }
        // third round: recompose
        if (allSimple || mode != ComplexShaper.Normalization.COMPOSED_DIACRITICS
                && mode != ComplexShaper.Normalization.COMPOSED_DIACRITICS_NO_SHORT_CIRCUIT) {
            return;
        }
        out = new ShapeBuffer(new int[0], new int[0]);
        count = buffer.length;
        var starter = 0;
        out.append(buffer, 0);
        for (index = 1; index < count; index++) {
            if (buffer.isUnicodeMark(index)) {
                var previousClass = out.combiningClass(out.length - 1);
                if (starter == out.length - 1 || previousClass < buffer.combiningClass(index)) {
                    var composed = shaper.compose(plan, out.codePoints[starter], buffer.codePoints[index]);
                    if (composed >= 0 && font.glyph(composed) != 0) {
                        out.append(buffer, index);
                        mergeOutClusters(out, starter, out.length, buffer, index + 1);
                        out.length--;
                        out.codePoints[starter] = composed;
                        out.glyphs[starter] = font.glyph(composed);
                        Shaper.setUnicodeProps(out, starter);
                        continue;
                    }
                }
            }
            out.append(buffer, index);
            if (out.combiningClass(out.length - 1) == 0) {
                starter = out.length - 1;
            }
        }
        buffer.assign(out);
    }

    /**
     * Sorts a run of marks stably by combining class, merging clusters as HarfBuzz's buffer sort does.
     */
    private static void sortMarks(ShapeBuffer buffer, int start, int end) {
        for (var index = start + 1; index < end; index++) {
            var key = buffer.combiningClass(index);
            var target = index;
            while (target > start && buffer.combiningClass(target - 1) > key) {
                target--;
            }
            if (target == index) {
                continue;
            }
            buffer.mergeClusters(target, index + 1);
            buffer.move(index, target);
        }
    }

    /**
     * Merges the clusters of a range of the output, continuing into the input when the range reaches
     * the output's end, as HarfBuzz's {@code merge_out_clusters} does.
     */
    private static void mergeOutClusters(ShapeBuffer out, int start, int end, ShapeBuffer in, int next) {
        if (end - start < 2) {
            return;
        }
        var cluster = out.clusters[start];
        for (var index = start + 1; index < end; index++) {
            cluster = Math.min(cluster, out.clusters[index]);
        }
        while (start > 0 && out.clusters[start - 1] == out.clusters[start]) {
            start--;
        }
        while (end < out.length && out.clusters[end - 1] == out.clusters[end]) {
            end++;
        }
        if (end == out.length) {
            var last = out.clusters[end - 1];
            for (var index = next; index < in.length && in.clusters[index] == last; index++) {
                in.clusters[index] = cluster;
            }
        }
        for (var index = start; index < end; index++) {
            out.clusters[index] = cluster;
        }
    }

    /**
     * Decomposes one character into the output, or copies it with its glyph.
     */
    private static void decomposeCurrent(ComplexShaper shaper, TrueTypeFont font, ShapeBuffer buffer, int index,
                                         ShapeBuffer out, boolean shortest) throws MediaException.Malformed {
        var codePoint = buffer.codePoints[index];
        var glyph = font.glyph(codePoint);
        if (shortest && glyph != 0) {
            copy(buffer, index, out, glyph);
            return;
        }
        if (decompose(shaper, font, buffer, index, out, shortest, codePoint) > 0) {
            return;
        }
        if (!shortest && glyph != 0) {
            copy(buffer, index, out, glyph);
            return;
        }
        if (buffer.generalCategories[index] == Character.SPACE_SEPARATOR) {
            var type = FallbackPositioning.spaceType(codePoint);
            var space = font.glyph(0x20);
            if (type != FallbackPositioning.NOT_SPACE && space != 0) {
                copy(buffer, index, out, space);
                out.combiningClasses[out.length - 1] = (byte) type;
                return;
            }
        }
        if (codePoint == 0x2011) {
            var hyphen = font.glyph(0x2010);
            if (hyphen != 0) {
                copy(buffer, index, out, hyphen);
                return;
            }
        }
        copy(buffer, index, out, glyph);
    }

    /**
     * {@return whether a character is a variation selector (U+FE00 to U+FE0F, U+E0100 to U+E01EF); the
     * Mongolian free variation selectors are the Arabic shaper's}
     *
     * @param codePoint the character
     */
    static boolean isVariationSelector(int codePoint) {
        return codePoint >= 0xFE00 && codePoint <= 0xFE0F || codePoint >= 0xE0100 && codePoint <= 0xE01EF;
    }

    /**
     * Copies a cluster with a variation selector, as HarfBuzz's {@code handle_variation_selector_cluster}
     * does: a character and the selector after it become the glyph the font's {@code cmap} format 14
     * gives the sequence, or stay two characters with their nominal glyphs for {@code GSUB}; further
     * selectors are copied as they are.
     *
     * @return the index after the cluster
     */
    private static int variationSelectorCluster(TrueTypeFont font, ShapeBuffer buffer, int index, int end,
                                                ShapeBuffer out) throws MediaException.Malformed {
        while (index < end - 1) {
            if (isVariationSelector(buffer.codePoints[index + 1])) {
                var glyph = font.variationGlyph(buffer.codePoints[index], buffer.codePoints[index + 1]);
                if (glyph != 0) {
                    buffer.mergeClusters(index, index + 2);
                    copy(buffer, index, out, glyph);
                    index += 2;
                } else {
                    copy(buffer, index, out, font.glyph(buffer.codePoints[index]));
                    index++;
                    copy(buffer, index, out, font.glyph(buffer.codePoints[index]));
                    index++;
                }
                while (index < end && isVariationSelector(buffer.codePoints[index])) {
                    copy(buffer, index, out, font.glyph(buffer.codePoints[index]));
                    index++;
                }
            } else {
                copy(buffer, index, out, font.glyph(buffer.codePoints[index]));
                index++;
            }
        }
        if (index < end) {
            copy(buffer, index, out, font.glyph(buffer.codePoints[index]));
            index++;
        }
        return index;
    }

    private static void copy(ShapeBuffer buffer, int index, ShapeBuffer out, int glyph) {
        out.append(buffer, index);
        out.glyphs[out.length - 1] = glyph;
    }

    private static void output(ShapeBuffer buffer, int index, ShapeBuffer out, int codePoint, int glyph) {
        out.append(buffer, index);
        var at = out.length - 1;
        out.codePoints[at] = codePoint;
        out.glyphs[at] = glyph;
        Shaper.setUnicodeProps(out, at);
    }

    /**
     * Decomposes a character through its canonical decompositions into parts the font has.
     *
     * @return the number of characters written, 0 when it does not decompose so
     */
    private static int decompose(ComplexShaper shaper, TrueTypeFont font, ShapeBuffer buffer, int index,
                                 ShapeBuffer out, boolean shortest, int codePoint) throws MediaException.Malformed {
        var parts = shaper.decompose(codePoint);
        if (parts == null) {
            return 0;
        }
        var a = parts[0];
        var b = parts.length > 1 ? parts[1] : 0;
        var bGlyph = b != 0 ? font.glyph(b) : 0;
        if (b != 0 && bGlyph == 0) {
            return 0;
        }
        var aGlyph = font.glyph(a);
        var hasA = aGlyph != 0;
        if (shortest && hasA) {
            output(buffer, index, out, a, aGlyph);
            if (b != 0) {
                output(buffer, index, out, b, bGlyph);
                return 2;
            }
            return 1;
        }
        var written = decompose(shaper, font, buffer, index, out, shortest, a);
        if (written > 0) {
            if (b != 0) {
                output(buffer, index, out, b, bGlyph);
                return written + 1;
            }
            return written;
        }
        if (hasA) {
            output(buffer, index, out, a, aGlyph);
            if (b != 0) {
                output(buffer, index, out, b, bGlyph);
                return 2;
            }
            return 1;
        }
        return 0;
    }
}

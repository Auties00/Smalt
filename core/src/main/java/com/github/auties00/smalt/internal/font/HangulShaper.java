/* Ports HarfBuzz 15.0.0 (hb-ot-shaper-hangul.cc). Copyright the HarfBuzz authors (COPYING); "Old MIT" License.
 * Modified for Smalt. */
package com.github.auties00.smalt.internal.font;

import com.github.auties00.smalt.exception.MediaException;

/**
 * Shapes Hangul as HarfBuzz's (MIT License) Hangul shaper does: a syllable whose precomposed character the
 * font has is set as that character (a leading, vowel and optional trailing jamo composed, a precomposed
 * syllable and a following trailing jamo combined); otherwise the syllable is set as its jamo, which get
 * the {@code ljmo}, {@code vjmo} and {@code tjmo} features (a precomposed syllable the font lacks is
 * decomposed when the font has its jamo); {@code calt} is kept off the jamo; a tone mark after a syllable
 * moves before it unless its glyph has no advance, and a tone mark without a syllable gets a dotted
 * circle. The text is not otherwise normalized and mark advances are not zeroed.
 */
final class HangulShaper extends ComplexShaper {
    static final HangulShaper INSTANCE = new HangulShaper();

    /**
     * The jamo features, by the value kept in a character's position slot.
     */
    private static final String[] FEATURES = {null, "ljmo", "vjmo", "tjmo"};
    private static final byte LJMO = 1;
    private static final byte VJMO = 2;
    private static final byte TJMO = 3;

    private static final int L_BASE = 0x1100;
    private static final int V_BASE = 0x1161;
    private static final int T_BASE = 0x11A7;
    private static final int L_COUNT = 19;
    private static final int V_COUNT = 21;
    private static final int T_COUNT = 28;
    private static final int S_BASE = 0xAC00;
    private static final int N_COUNT = V_COUNT * T_COUNT;
    private static final int S_COUNT = L_COUNT * N_COUNT;

    private HangulShaper() {
    }

    @Override
    void collectFeatures(ShapePlan.Builder builder) {
        for (var index = 1; index < FEATURES.length; index++) {
            builder.add(FEATURES[index], 0);
        }
    }

    @Override
    void overrideFeatures(ShapePlan.Builder builder) {
        // a mask for calt, cleared on jamo: fonts that put their jamo lookups in calt must not apply them twice
        builder.add("calt", 0);
    }

    @Override
    Object planData(ShapePlan plan) {
        var masks = new int[FEATURES.length + 1];
        for (var index = 1; index < FEATURES.length; index++) {
            masks[index] = plan.oneMask(FEATURES[index]);
        }
        masks[FEATURES.length] = plan.oneMask("calt");
        return masks;
    }

    @Override
    Normalization normalization() {
        return Normalization.NONE;
    }

    @Override
    ZeroMarks zeroMarks() {
        return ZeroMarks.NONE;
    }

    private static boolean isCombiningL(int u) {
        return u >= L_BASE && u < L_BASE + L_COUNT;
    }

    private static boolean isCombiningV(int u) {
        return u >= V_BASE && u < V_BASE + V_COUNT;
    }

    private static boolean isCombiningT(int u) {
        return u > T_BASE && u < T_BASE + T_COUNT;
    }

    private static boolean isCombinedS(int u) {
        return u >= S_BASE && u < S_BASE + S_COUNT;
    }

    private static boolean isL(int u) {
        return u >= 0x1100 && u <= 0x115F || u >= 0xA960 && u <= 0xA97C;
    }

    private static boolean isV(int u) {
        return u >= 0x1160 && u <= 0x11A7 || u >= 0xD7B0 && u <= 0xD7C6;
    }

    private static boolean isT(int u) {
        return u >= 0x11A8 && u <= 0x11FF || u >= 0xD7CB && u <= 0xD7FB;
    }

    private static boolean isTone(int u) {
        return u == 0x302E || u == 0x302F;
    }

    private static boolean isZeroWidth(TrueTypeFont font, int codePoint) throws MediaException.Malformed {
        var glyph = font.glyph(codePoint);
        return glyph != 0 && font.advance(glyph) == 0;
    }

    @Override
    void preprocessText(ShapePlan plan, ShapeBuffer buffer) throws MediaException.Malformed {
        var font = plan.layout.font();
        var out = new ShapeBuffer(new int[0], new int[0]);
        var count = buffer.length;
        for (var index = 0; index < count; index++) {
            buffer.positions[index] = 0;
        }
        // the extent of the last syllable in the output, valid when start < end
        var start = 0;
        var end = 0;
        var index = 0;
        while (index < count) {
            var u = buffer.codePoints[index];
            if (isTone(u)) {
                if (start < end && end == out.length) {
                    // a tone mark after a syllable moves before it, unless it overstrikes
                    out.append(buffer, index);
                    index++;
                    if (!isZeroWidth(font, u)) {
                        out.mergeClusters(start, end + 1);
                        out.move(end, start);
                    }
                } else if (font.glyph(0x25CC) != 0) {
                    // no syllable to carry the tone mark: a dotted circle does
                    var zeroWidth = isZeroWidth(font, u);
                    out.append(buffer, index);
                    out.append(buffer, index);
                    out.codePoints[out.length - 2] = zeroWidth ? 0x25CC : u;
                    out.codePoints[out.length - 1] = zeroWidth ? u : 0x25CC;
                    index++;
                } else {
                    out.append(buffer, index);
                    index++;
                }
                start = end = out.length;
                continue;
            }
            start = out.length;
            if (isL(u) && index + 1 < count) {
                var l = u;
                var v = buffer.codePoints[index + 1];
                if (isV(v)) {
                    var t = 0;
                    var tIndex = 0;
                    if (index + 2 < count) {
                        t = buffer.codePoints[index + 2];
                        if (isT(t)) {
                            tIndex = t - T_BASE;
                        } else {
                            t = 0;
                        }
                    }
                    if (isCombiningL(l) && isCombiningV(v) && (t == 0 || isCombiningT(t))) {
                        var s = S_BASE + (l - L_BASE) * N_COUNT + (v - V_BASE) * T_COUNT + tIndex;
                        if (font.glyph(s) != 0) {
                            index = replace(buffer, index, t != 0 ? 3 : 2, out, s);
                            end = start + 1;
                            continue;
                        }
                    }
                    out.append(buffer, index++);
                    out.positions[out.length - 1] = LJMO;
                    out.append(buffer, index++);
                    out.positions[out.length - 1] = VJMO;
                    if (t != 0) {
                        out.append(buffer, index++);
                        out.positions[out.length - 1] = TJMO;
                        end = start + 3;
                    } else {
                        end = start + 2;
                    }
                    out.mergeClusters(start, end);
                    continue;
                }
            } else if (isCombinedS(u)) {
                var s = u;
                var hasGlyph = font.glyph(s) != 0;
                var lIndex = (s - S_BASE) / N_COUNT;
                var nIndex = (s - S_BASE) % N_COUNT;
                var vIndex = nIndex / T_COUNT;
                var tIndex = nIndex % T_COUNT;
                if (tIndex == 0 && index + 1 < count && isCombiningT(buffer.codePoints[index + 1])) {
                    var combined = s + buffer.codePoints[index + 1] - T_BASE;
                    if (font.glyph(combined) != 0) {
                        index = replace(buffer, index, 2, out, combined);
                        end = start + 1;
                        continue;
                    }
                }
                if (!hasGlyph || tIndex == 0 && index + 1 < count && isT(buffer.codePoints[index + 1])) {
                    int[] decomposed = {L_BASE + lIndex, V_BASE + vIndex, T_BASE + tIndex};
                    if (font.glyph(decomposed[0]) != 0 && font.glyph(decomposed[1]) != 0
                            && (tIndex == 0 || font.glyph(decomposed[2]) != 0)) {
                        var length = tIndex != 0 ? 3 : 2;
                        for (var part = 0; part < length; part++) {
                            out.append(buffer, index);
                            out.codePoints[out.length - 1] = decomposed[part];
                        }
                        index++;
                        // an LV decomposed for the non-combining T after it takes the T into the syllable
                        if (hasGlyph && tIndex == 0) {
                            out.append(buffer, index++);
                            length++;
                        }
                        end = start + length;
                        var at = start;
                        out.positions[at++] = LJMO;
                        out.positions[at++] = VJMO;
                        if (at < end) {
                            out.positions[at] = TJMO;
                        }
                        out.mergeClusters(start, end);
                        continue;
                    }
                }
                if (hasGlyph) {
                    end = start + 1;
                }
            }
            out.append(buffer, index++);
        }
        buffer.assign(out);
    }

    /**
     * Replaces characters of the input by one character in the output, their clusters merged, as
     * HarfBuzz's {@code replace_glyphs} does.
     *
     * @return the index after the replaced characters
     */
    private static int replace(ShapeBuffer buffer, int index, int count, ShapeBuffer out, int codePoint) {
        buffer.mergeClusters(index, index + count);
        out.append(buffer, index);
        out.codePoints[out.length - 1] = codePoint;
        return index + count;
    }

    @Override
    void setupMasks(ShapePlan plan, ShapeBuffer buffer) {
        var masks = (int[]) plan.data;
        var calt = masks[FEATURES.length];
        for (var index = 0; index < buffer.length; index++) {
            var feature = buffer.positions[index];
            if (feature > 0 && feature < FEATURES.length) {
                buffer.masks[index] |= masks[feature];
            }
            var u = buffer.codePoints[index];
            if (isL(u) || isV(u) || isT(u)) {
                buffer.masks[index] &= ~calt;
            }
        }
    }
}

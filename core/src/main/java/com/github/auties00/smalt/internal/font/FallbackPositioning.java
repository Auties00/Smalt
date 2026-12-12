/* Ports HarfBuzz 15.0.0 (hb-ot-shape-fallback.cc, hb-unicode.hh). Copyright the HarfBuzz authors (COPYING); "Old
 * MIT" License. Modified for Smalt. */
package com.github.auties00.smalt.internal.font;

import com.github.auties00.smalt.exception.MediaException;


/**
 * Positions what a font without the layout tables for it leaves unpositioned, as HarfBuzz's (MIT License)
 * {@code hb-ot-shape-fallback} does: marks placed around their bases by their combining classes (centered,
 * left or right aligned, above or below the ink of the base and of the marks already stacked there, with a
 * gap of a sixteenth of the em), for a font without {@code GPOS}; and the spaces a font lacks, set as its
 * space glyph with the width the space character calls for (a fraction of the em, the width of a digit or
 * of a period, or half the space).
 */
final class FallbackPositioning {
    /**
     * The space types of {@link #spaceType(int)}, HarfBuzz's {@code hb_unicode_funcs_t::space_t}: the em
     * fractions are their divisors.
     */
    static final int NOT_SPACE = 0;
    static final int SPACE_EM = 1;
    static final int SPACE_EM_2 = 2;
    static final int SPACE_EM_3 = 3;
    static final int SPACE_EM_4 = 4;
    static final int SPACE_EM_5 = 5;
    static final int SPACE_EM_6 = 6;
    static final int SPACE_EM_16 = 16;
    static final int SPACE_4_EM_18 = 17;
    static final int SPACE = 18;
    static final int SPACE_FIGURE = 19;
    static final int SPACE_PUNCTUATION = 20;
    static final int SPACE_NARROW = 21;

    /**
     * The combining classes of positions (Unicode canonical combining classes 200 to 234).
     */
    private static final int ATTACHED_BELOW_LEFT = 200;
    private static final int ATTACHED_BELOW = 202;
    private static final int ATTACHED_ABOVE = 214;
    private static final int ATTACHED_ABOVE_RIGHT = 216;
    private static final int BELOW_LEFT = 218;
    private static final int BELOW = 220;
    private static final int BELOW_RIGHT = 222;
    private static final int ABOVE_LEFT = 228;
    private static final int ABOVE = 230;
    private static final int ABOVE_RIGHT = 232;
    private static final int DOUBLE_BELOW = 233;
    private static final int DOUBLE_ABOVE = 234;

    private FallbackPositioning() {
        throw new AssertionError();
    }

    /**
     * {@return the type of a space character the font may lack, {@link #NOT_SPACE} for other characters}
     *
     * @param codePoint the character
     */
    static int spaceType(int codePoint) {
        return switch (codePoint) {
            case 0x0020, 0x00A0 -> SPACE;
            case 0x2000, 0x2002 -> SPACE_EM_2;
            case 0x2001, 0x2003, 0x3000 -> SPACE_EM;
            case 0x2004 -> SPACE_EM_3;
            case 0x2005 -> SPACE_EM_4;
            case 0x2006 -> SPACE_EM_6;
            case 0x2007 -> SPACE_FIGURE;
            case 0x2008 -> SPACE_PUNCTUATION;
            case 0x2009 -> SPACE_EM_5;
            case 0x200A -> SPACE_EM_16;
            case 0x202F -> SPACE_NARROW;
            case 0x205F -> SPACE_4_EM_18;
            default -> NOT_SPACE;
        };
    }

    /**
     * Gives the spaces the normalizer set as the font's space glyph the width their characters call for.
     *
     * @param font the font whose em size and digit and punctuation glyphs give the widths
     * @param buffer the glyphs, with their advances; the space type of such a space is kept in its combining
     * class slot
     * @param advances the advance of each glyph, in design units
     */
    static void spaces(TrueTypeFont font, ShapeBuffer buffer, GlyphAdvances advances) throws MediaException.Malformed {
        var em = font.unitsPerEm();
        for (var index = 0; index < buffer.length; index++) {
            if (buffer.generalCategories[index] != Character.SPACE_SEPARATOR || buffer.isLigated(index)) {
                continue;
            }
            var type = buffer.combiningClasses[index] & 0xFF;
            switch (type) {
                case SPACE_EM, SPACE_EM_2, SPACE_EM_3, SPACE_EM_4, SPACE_EM_5, SPACE_EM_6, SPACE_EM_16 ->
                        buffer.xAdvances[index] = (em + type / 2) / type;
                case SPACE_4_EM_18 -> buffer.xAdvances[index] = em * 4 / 18;
                case SPACE_FIGURE -> {
                    for (var digit = '0'; digit <= '9'; digit++) {
                        var glyph = font.glyph(digit);
                        if (glyph != 0) {
                            buffer.xAdvances[index] = advances.advance(glyph);
                            break;
                        }
                    }
                }
                case SPACE_PUNCTUATION -> {
                    var glyph = font.glyph('.');
                    if (glyph == 0) {
                        glyph = font.glyph(',');
                    }
                    if (glyph != 0) {
                        buffer.xAdvances[index] = advances.advance(glyph);
                    }
                }
                case SPACE_NARROW -> buffer.xAdvances[index] = (long) buffer.xAdvances[index] / 2;
                default -> {
                }
            }
        }
    }

    /**
     * Gives the marks the combining classes HarfBuzz positions them by: the fixed-position classes of
     * Hebrew, Arabic, Syriac, Thai, Lao and Tibetan folded into above and below classes, and the Thai and
     * Lao marks of class 0 given one.
     *
     * @param buffer the characters
     */
    static void recategorizeMarks(ShapeBuffer buffer) {
        for (var index = 0; index < buffer.length; index++) {
            if (buffer.generalCategories[index] == Character.NON_SPACING_MARK) {
                buffer.combiningClasses[index] = (byte) recategorize(buffer.codePoints[index],
                        buffer.combiningClasses[index] & 0xFF);
            }
        }
    }

    private static int recategorize(int codePoint, int klass) {
        if (klass >= 200) {
            return klass;
        }
        if ((codePoint & ~0xFF) == 0x0E00) {
            if (klass == 0) {
                switch (codePoint) {
                    case 0x0E31, 0x0E34, 0x0E35, 0x0E36, 0x0E37, 0x0E47, 0x0E4C, 0x0E4D, 0x0E4E -> klass = ABOVE_RIGHT;
                    case 0x0EB1, 0x0EB4, 0x0EB5, 0x0EB6, 0x0EB7, 0x0EBB, 0x0ECC, 0x0ECD -> klass = ABOVE;
                    case 0x0EBC -> klass = BELOW;
                    default -> {
                    }
                }
            } else if (codePoint == 0x0E3A) {
                klass = BELOW_RIGHT;
            }
        }
        // the classes are the modified ones the normalizer sorts by
        if (klass == m(10) || klass == m(11) || klass == m(12) || klass == m(13) || klass == m(14)
                || klass == m(15) || klass == m(16) || klass == m(17) || klass == m(18) || klass == m(20)
                || klass == m(22)) {
            return BELOW;
        }
        if (klass == m(23)) {
            return ATTACHED_ABOVE;
        }
        if (klass == m(24)) {
            return ABOVE_RIGHT;
        }
        if (klass == m(25) || klass == m(19)) {
            return ABOVE_LEFT;
        }
        if (klass == m(26)) {
            return ABOVE;
        }
        if (klass == m(21)) {
            return klass;
        }
        if (klass == m(27) || klass == m(28) || klass == m(30) || klass == m(31) || klass == m(33)
                || klass == m(34) || klass == m(35) || klass == m(36)) {
            return ABOVE;
        }
        if (klass == m(29) || klass == m(32)) {
            return BELOW;
        }
        if (klass == m(103)) {
            return BELOW_RIGHT;
        }
        if (klass == m(107)) {
            return ABOVE_RIGHT;
        }
        if (klass == m(118)) {
            return BELOW;
        }
        if (klass == m(122)) {
            return ABOVE;
        }
        if (klass == m(129)) {
            return BELOW;
        }
        if (klass == m(130)) {
            return ABOVE;
        }
        if (klass == m(132)) {
            return BELOW;
        }
        return klass;
    }

    /**
     * {@return the modified combining class of a canonical combining class}
     */
    private static int m(int canonical) {
        return Shaper.modifiedValue(canonical);
    }

    /**
     * Places the marks of each cluster around its base by their combining classes.
     *
     * @param plan the shaping plan, which gives the font and the writing direction
     * @param buffer the positioned glyphs, in logical order
     * @param advances the advance of each glyph, in design units
     * @param adjustOffsets whether zeroed marks keep their place by an offset
     */
    static void positionMarks(ShapePlan plan, ShapeBuffer buffer, GlyphAdvances advances,
                              boolean adjustOffsets) throws MediaException.Malformed, MediaException.LimitExceeded {
        var start = 0;
        for (var index = 1; index < buffer.length; index++) {
            if (!buffer.isUnicodeMark(index) && (buffer.unicodeFlags[index] & ShapeBuffer.HIDDEN) == 0
                    && !buffer.isDefaultIgnorable(index)) {
                positionCluster(plan, buffer, advances, start, index, adjustOffsets);
                start = index;
            }
        }
        positionCluster(plan, buffer, advances, start, buffer.length, adjustOffsets);
    }

    private static void positionCluster(ShapePlan plan, ShapeBuffer buffer, GlyphAdvances advances, int start,
                                        int end, boolean adjustOffsets) throws MediaException.Malformed,
            MediaException.LimitExceeded {
        if (end - start < 2) {
            return;
        }
        for (var index = start; index < end; index++) {
            if (buffer.isUnicodeMark(index)) {
                continue;
            }
            var next = index + 1;
            for (; next < end; next++) {
                if ((buffer.unicodeFlags[next] & ShapeBuffer.HIDDEN) != 0 || buffer.isDefaultIgnorable(next)) {
                    continue;
                }
                if (!buffer.isUnicodeMark(next)) {
                    break;
                }
            }
            positionAroundBase(plan, buffer, advances, index, next, adjustOffsets);
            index = next - 1;
        }
    }

    /**
     * Glyph extents as HarfBuzz keeps them: the top as the y bearing, a negative height.
     */
    private static final class Extents {
        long xBearing;
        long yBearing;
        long width;
        long height;

        Extents(long xBearing, long yBearing, long width, long height) {
            this.xBearing = xBearing;
            this.yBearing = yBearing;
            this.width = width;
            this.height = height;
        }

        Extents copy() {
            return new Extents(xBearing, yBearing, width, height);
        }
    }

    private static Extents extents(TrueTypeFont font, int glyph) throws MediaException.Malformed,
            MediaException.LimitExceeded {
        if (glyph < 0 || glyph >= font.glyphCount()) {
            return null;
        }
        var values = font.extents(glyph);
        return new Extents(values[0], values[1], values[2], values[3]);
    }

    private static void positionAroundBase(ShapePlan plan, ShapeBuffer buffer, GlyphAdvances advances, int base,
                                           int end, boolean adjustOffsets) throws MediaException.Malformed,
            MediaException.LimitExceeded {
        var font = plan.layout.font();
        var baseExtents = extents(font, buffer.glyphs[base]);
        if (baseExtents == null) {
            for (var index = base + 1; index < end; index++) {
                if (buffer.generalCategories[index] == Character.NON_SPACING_MARK) {
                    if (adjustOffsets) {
                        buffer.xOffsets[index] -= buffer.xAdvances[index];
                        buffer.yOffsets[index] -= buffer.yAdvances[index];
                    }
                    buffer.xAdvances[index] = 0;
                    buffer.yAdvances[index] = 0;
                }
            }
            return;
        }
        baseExtents.yBearing += (long) buffer.yOffsets[base];
        // the horizontal advance is the width the marks are centered on, also for glyphs without ink
        baseExtents.xBearing = 0;
        baseExtents.width = (long) advances.advance(buffer.glyphs[base]);
        var ligatureId = buffer.ligatureId(base);
        var components = buffer.componentCount(base);
        long xOffset = 0;
        long yOffset = 0;
        if (!plan.rightToLeft) {
            xOffset = -(long) buffer.xAdvances[base];
            yOffset = -(long) buffer.yAdvances[base];
        }
        var componentExtents = baseExtents.copy();
        var lastComponent = -1;
        var lastClass = 255;
        var clusterExtents = baseExtents;
        for (var index = base + 1; index < end; index++) {
            var klass = buffer.combiningClass(index);
            if (klass != 0) {
                if (components > 1) {
                    var component = buffer.ligatureComponent(index) - 1;
                    if (ligatureId == 0 || ligatureId != buffer.ligatureId(index) || component >= components) {
                        component = components - 1;
                    }
                    if (lastComponent != component) {
                        lastComponent = component;
                        lastClass = 255;
                        componentExtents = baseExtents.copy();
                        if (!plan.rightToLeft) {
                            componentExtents.xBearing += component * componentExtents.width / components;
                        } else {
                            componentExtents.xBearing += (components - 1L - component) * componentExtents.width
                                    / components;
                        }
                        componentExtents.width /= components;
                    }
                }
                if (lastClass != klass) {
                    lastClass = klass;
                    clusterExtents = componentExtents.copy();
                }
                positionMark(font, buffer, clusterExtents, index, klass, plan.rightToLeft);
                buffer.xAdvances[index] = 0;
                buffer.yAdvances[index] = 0;
                buffer.xOffsets[index] += xOffset;
                buffer.yOffsets[index] += yOffset;
            } else if (!plan.rightToLeft) {
                xOffset -= (long) buffer.xAdvances[index];
                yOffset -= (long) buffer.yAdvances[index];
            } else {
                xOffset += (long) buffer.xAdvances[index];
                yOffset += (long) buffer.yAdvances[index];
            }
        }
    }

    private static void positionMark(TrueTypeFont font, ShapeBuffer buffer, Extents base, int index, int klass,
                                     boolean rightToLeft) throws MediaException.Malformed,
            MediaException.LimitExceeded {
        var mark = extents(font, buffer.glyphs[index]);
        if (mark == null) {
            return;
        }
        var yGap = font.unitsPerEm() / 16;
        long x;
        long y = 0;
        switch (klass) {
            case DOUBLE_BELOW, DOUBLE_ABOVE -> x = rightToLeft
                    ? base.xBearing - mark.width / 2 - mark.xBearing
                    : base.xBearing + base.width - mark.width / 2 - mark.xBearing;
            case ATTACHED_BELOW_LEFT, BELOW_LEFT, ABOVE_LEFT -> x = base.xBearing - mark.xBearing;
            case ATTACHED_ABOVE_RIGHT, BELOW_RIGHT, ABOVE_RIGHT ->
                    x = base.xBearing + base.width - mark.width - mark.xBearing;
            default -> x = base.xBearing + (base.width - mark.width) / 2 - mark.xBearing;
        }
        switch (klass) {
            case DOUBLE_BELOW, BELOW_LEFT, BELOW, BELOW_RIGHT, ATTACHED_BELOW_LEFT, ATTACHED_BELOW -> {
                if (klass != ATTACHED_BELOW_LEFT && klass != ATTACHED_BELOW) {
                    base.height -= yGap;
                }
                y = base.yBearing + base.height - mark.yBearing;
                // a mark below is never shifted up
                if (yGap > 0 == y > 0) {
                    base.height -= y;
                    y = 0;
                }
                base.height += mark.height;
            }
            case DOUBLE_ABOVE, ABOVE_LEFT, ABOVE, ABOVE_RIGHT, ATTACHED_ABOVE, ATTACHED_ABOVE_RIGHT -> {
                if (klass != ATTACHED_ABOVE && klass != ATTACHED_ABOVE_RIGHT) {
                    base.yBearing += yGap;
                    base.height -= yGap;
                }
                y = base.yBearing - mark.yBearing - mark.height;
                // a mark above is not shifted down by much
                if (yGap > 0 != y > 0) {
                    var correction = -(y / 2);
                    base.yBearing += correction;
                    base.height -= correction;
                    y += correction;
                }
                base.yBearing -= mark.height;
                base.height += mark.height;
            }
            default -> {
            }
        }
        buffer.xOffsets[index] = x;
        buffer.yOffsets[index] = y;
    }
}

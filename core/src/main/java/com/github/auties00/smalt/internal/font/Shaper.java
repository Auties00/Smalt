/* Ports HarfBuzz 15.0.0 (hb-ot-shape.cc, hb-ot-layout.hh). Copyright the HarfBuzz authors (COPYING); "Old MIT"
 * License. Modified for Smalt. */
package com.github.auties00.smalt.internal.font;

import com.github.auties00.smalt.exception.MediaException;
import java.util.HashMap;
import java.util.Map;

/**
 * Shapes a run of characters of one font, script and direction into positioned glyphs.
 *
 * <p>The steps are HarfBuzz's (MIT License) {@code hb_ot_shape}: the characters get their Unicode
 * properties and are grouped into grapheme clusters (a base with the marks and joiners after it); the
 * script's shaper may edit them (inserting dotted circles into invalid vowel sequences); right-to-left
 * runs use the Bidi mirroring glyphs (UCD {@code BidiMirroring.txt}) the font has; the text is
 * normalized for the font ({@link Normalizer}: variation sequences take the glyphs of the font's
 * {@code cmap} format 14, missing spaces its space glyph); the digits around a fraction slash get the
 * masks of {@code numr}, {@code frac} and {@code dnom} when the font has them; the shaper sets up its
 * masks; the characters are mapped to glyphs and classified by {@code GDEF} (or, without glyph classes,
 * by general category); the {@code GSUB} stages of the {@link ShapePlan} run with the shaper's pauses
 * (where the Indic, Khmer, Myanmar and Universal Shaping Engine shapers find syllables and reorder them,
 * and the Arabic shaper applies the presentation forms of a font without Arabic {@code GSUB}); the
 * glyphs get their advances (the spaces the font lacks the width their characters call for), marks are
 * zeroed early or late as the shaper wants, {@code GPOS} (or, without a {@code GPOS} kerning feature,
 * the {@code kern} table) positions them, attached marks and cursive glyphs move with their bases, and,
 * for a font without {@code GPOS}, marks are placed around their bases by their combining classes
 * ({@link FallbackPositioning}). Default-ignorable characters end with no glyph (-1) and no advance.
 *
 * <p>The features applied are those of HarfBuzz's defaults: {@code rvrn}; {@code ltra} and {@code ltrm}
 * or {@code rtla} and {@code rtlm}; the shaper's features; {@code abvm}, {@code blwm}, {@code ccmp},
 * {@code locl}, {@code mark}, {@code mkmk}, {@code rlig}, {@code calt}, {@code clig}, {@code curs},
 * {@code dist}, {@code kern}, {@code liga} and {@code rclt}; {@code frac}, {@code numr} and {@code dnom}
 * around fraction slashes; with {@code vert} and {@code vkna} for vertical text set horizontally.
 *
 * <p>This class is stateless and thread-safe.
 */
public final class Shaper {
    /**
     * The canonical combining classes other than 0.
     */
    private static final Map<Integer, Integer> COMBINING = loadCombining();

    /**
     * The Bidi mirroring glyphs.
     */
    private static final Map<Integer, Integer> MIRRORING = loadMirroring();

    private Shaper() {
        throw new AssertionError();
    }

    /**
     * Shapes a run of horizontal text.
     *
     * @param font the font the run is set in
     * @param layout the layout tables of the font
     * @param codePoints the characters, in logical order
     * @param first the index of the first character in the text, which the clusters count from
     * @param script the script of the run
     * @param rightToLeft whether the run is right-to-left
     * @param ligatures whether the discretionary ligatures apply
     * @param kerning whether kerning applies
     * @param advances the advance of each glyph before positioning, in design units
     * @return the glyphs in logical order, each with the index in the text of the first character of its
     * cluster, and advances and offsets in design units
     */
    public static ShapeBuffer shape(TrueTypeFont font, OpenTypeLayout layout, int[] codePoints, int first,
                                    Character.UnicodeScript script, boolean rightToLeft, boolean ligatures,
                                    boolean kerning, GlyphAdvances advances) throws MediaException.Malformed,
            MediaException.LimitExceeded {
        return shape(font, layout, codePoints, first, script, rightToLeft, ligatures, kerning, false, advances);
    }

    /**
     * Shapes a run, optionally with the vertical alternates of text set vertically.
     *
     * @param font the font the run is set in
     * @param layout the layout tables of the font
     * @param codePoints the characters, in logical order
     * @param first the index of the first character in the text, which the clusters count from
     * @param script the script of the run
     * @param rightToLeft whether the run is right-to-left
     * @param ligatures whether the discretionary ligatures apply
     * @param kerning whether kerning applies
     * @param vertical whether the vertical alternates ({@code vert} and {@code vkna}) apply
     * @param advances the advance of each glyph before positioning, in design units
     * @return the glyphs in logical order, each with the index in the text of the first character of its
     * cluster, and advances and offsets in design units
     */
    public static ShapeBuffer shape(TrueTypeFont font, OpenTypeLayout layout, int[] codePoints, int first,
                                    Character.UnicodeScript script, boolean rightToLeft, boolean ligatures,
                                    boolean kerning, boolean vertical, GlyphAdvances advances)
            throws MediaException.Malformed, MediaException.LimitExceeded {
        var clusters = new int[codePoints.length];
        for (var index = 0; index < clusters.length; index++) {
            clusters[index] = first + index;
        }
        var buffer = new ShapeBuffer(codePoints, clusters);
        var plan = layout.plan(java.util.List.of(script, rightToLeft, ligatures, kerning, vertical),
                () -> plan(layout, script, rightToLeft, ligatures, kerning, vertical));
        for (var index = 0; index < buffer.length; index++) {
            buffer.masks[index] = plan.globalMask;
            setUnicodeProps(buffer, index);
        }
        setContinuations(buffer);
        formClusters(buffer);
        plan.shaper.preprocessText(plan, buffer);
        if (rightToLeft) {
            var rtlm = plan.oneMask("rtlm");
            for (var index = 0; index < buffer.length; index++) {
                var mirrored = MIRRORING.get(buffer.codePoints[index]);
                if (mirrored != null && font.glyph(mirrored) != 0) {
                    buffer.codePoints[index] = mirrored;
                } else {
                    buffer.masks[index] |= rtlm;
                }
            }
        }
        Normalizer.normalize(plan, buffer);
        setupFractionMasks(plan, buffer);
        plan.shaper.setupMasks(plan, buffer);
        if (plan.fallbackMarkPositioning) {
            FallbackPositioning.recategorizeMarks(buffer);
        }
        for (var index = 0; index < buffer.length; index++) {
            buffer.props[index] = layout.hasGlyphClasses() ? layout.glyphProps(buffer.glyphs[index])
                    : buffer.generalCategories[index] != Character.NON_SPACING_MARK
                    || (buffer.unicodeFlags[index] & ShapeBuffer.IGNORABLE) != 0 ? ShapeBuffer.BASE_GLYPH
                    : ShapeBuffer.MARK;
            buffer.ligatures[index] = 0;
            buffer.syllables[index] = 0;
        }
        layout.substitute(plan, buffer);
        position(plan, buffer, advances);
        for (var index = 0; index < buffer.length; index++) {
            if (buffer.isDefaultIgnorable(index)) {
                buffer.glyphs[index] = -1;
            }
        }
        return buffer;
    }

    /**
     * Builds the plan of a run.
     */
    private static ShapePlan plan(OpenTypeLayout layout, Character.UnicodeScript script, boolean rightToLeft,
                                  boolean ligatures, boolean kerning, boolean vertical)
            throws MediaException.Malformed {
        var builder = new ShapePlan.Builder(layout, script, rightToLeft);
        builder.enable("rvrn", 0);
        builder.addGsubPause(null);
        if (rightToLeft) {
            builder.enable("rtla", 0);
            builder.add("rtlm", 0);
        } else {
            builder.enable("ltra", 0);
            builder.enable("ltrm", 0);
        }
        builder.add("frac", 0);
        builder.add("numr", 0);
        builder.add("dnom", 0);
        builder.shaper().collectFeatures(builder);
        for (var tag : new String[]{"abvm", "blwm", "ccmp", "locl", "rlig"}) {
            builder.enable(tag, 0);
        }
        builder.enable("mark", ShapePlan.MANUAL_JOINERS);
        builder.enable("mkmk", ShapePlan.MANUAL_JOINERS);
        for (var tag : new String[]{"calt", "clig", "curs", "dist", "liga", "rclt"}) {
            builder.enable(tag, 0);
        }
        builder.enable("kern", ShapePlan.HAS_FALLBACK);
        if (!ligatures) {
            builder.disable("liga");
            builder.disable("clig");
        }
        if (!kerning) {
            builder.disable("kern");
        }
        if (vertical) {
            builder.enable("vert", 0);
            builder.enable("vkna", 0);
        }
        builder.shaper().overrideFeatures(builder);
        return builder.compile();
    }

    /**
     * Sets the masks of automatic fractions, as HarfBuzz's {@code hb_ot_shape_setup_masks_fraction} does:
     * the decimal digits before a fraction slash get {@code numr} and {@code frac}, the slash {@code frac},
     * the digits after it {@code frac} and {@code dnom} (the other way round in a right-to-left run).
     */
    private static void setupFractionMasks(ShapePlan plan, ShapeBuffer buffer) {
        if (!plan.hasFrac) {
            return;
        }
        int before;
        int after;
        if (!plan.rightToLeft) {
            before = plan.numrMask | plan.fracMask;
            after = plan.fracMask | plan.dnomMask;
        } else {
            before = plan.fracMask | plan.dnomMask;
            after = plan.numrMask | plan.fracMask;
        }
        for (var index = 0; index < buffer.length; index++) {
            if (buffer.codePoints[index] != 0x2044) {
                continue;
            }
            var start = index;
            var end = index + 1;
            while (start > 0 && buffer.generalCategories[start - 1] == Character.DECIMAL_DIGIT_NUMBER) {
                start--;
            }
            while (end < buffer.length && buffer.generalCategories[end] == Character.DECIMAL_DIGIT_NUMBER) {
                end++;
            }
            if (start == index || end == index + 1) {
                continue;
            }
            for (var at = start; at < index; at++) {
                buffer.masks[at] |= before;
            }
            buffer.masks[index] |= plan.fracMask;
            for (var at = index + 1; at < end; at++) {
                buffer.masks[at] |= after;
            }
            index = end - 1;
        }
    }

    /**
     * Positions the glyphs: advances (with the widths of fallback spaces), mark zeroing, {@code GPOS} or
     * the {@code kern} table, attachments, and the fallback placement of marks.
     */
    private static void position(ShapePlan plan, ShapeBuffer buffer, GlyphAdvances advances)
            throws MediaException.Malformed, MediaException.LimitExceeded {
        var layout = plan.layout;
        for (var index = 0; index < buffer.length; index++) {
            buffer.xAdvances[index] = advances.advance(buffer.glyphs[index]);
            buffer.yAdvances[index] = 0;
            buffer.xOffsets[index] = 0;
            buffer.yOffsets[index] = 0;
            buffer.attachChains[index] = 0;
            buffer.attachTypes[index] = 0;
        }
        FallbackPositioning.spaces(layout.font(), buffer, advances);
        var adjustOffsets = plan.adjustMarkPositioningWhenZeroing && !plan.rightToLeft;
        if (plan.zeroMarks && plan.shaper.zeroMarks() == ComplexShaper.ZeroMarks.BY_GDEF_EARLY) {
            zeroMarkWidths(buffer, adjustOffsets);
        }
        if (plan.applyGpos) {
            layout.position(plan, buffer);
        }
        if (plan.applyKern && plan.mask("kern") != 0) {
            layout.kernTable(buffer);
        }
        if (plan.zeroMarks && plan.shaper.zeroMarks() == ComplexShaper.ZeroMarks.BY_GDEF_LATE) {
            zeroMarkWidths(buffer, adjustOffsets);
        }
        for (var index = 0; index < buffer.length; index++) {
            if (buffer.isDefaultIgnorable(index)) {
                buffer.xAdvances[index] = 0;
                buffer.yAdvances[index] = 0;
                buffer.xOffsets[index] = 0;
            }
        }
        OpenTypeLayout.propagate(buffer, plan.rightToLeft);
        if (plan.fallbackMarkPositioning) {
            FallbackPositioning.positionMarks(plan, buffer, advances, adjustOffsets);
        }
    }

    private static void zeroMarkWidths(ShapeBuffer buffer, boolean adjustOffsets) {
        for (var index = 0; index < buffer.length; index++) {
            if (buffer.isMark(index)) {
                if (adjustOffsets) {
                    buffer.xOffsets[index] -= buffer.xAdvances[index];
                    buffer.yOffsets[index] -= buffer.yAdvances[index];
                }
                buffer.xAdvances[index] = 0;
                buffer.yAdvances[index] = 0;
            }
        }
    }

    /**
     * Sets the Unicode properties of a character: general category, default-ignorable bits and, for
     * marks, the continuation bit and modified combining class.
     *
     * @param buffer the characters
     * @param index the character
     */
    static void setUnicodeProps(ShapeBuffer buffer, int index) {
        var codePoint = buffer.codePoints[index];
        var type = Character.getType(codePoint);
        buffer.generalCategories[index] = (byte) type;
        byte flags = 0;
        if (codePoint >= 0x80) {
            if (OpenTypeLayout.isDefaultIgnorable(codePoint)) {
                flags |= ShapeBuffer.IGNORABLE;
                if (codePoint >= 0x180B && codePoint <= 0x180D || codePoint == 0x180F
                        || codePoint >= 0xE0020 && codePoint <= 0xE007F || codePoint == 0x34F) {
                    flags |= ShapeBuffer.HIDDEN;
                }
            }
            if (type == Character.NON_SPACING_MARK || type == Character.ENCLOSING_MARK
                    || type == Character.COMBINING_SPACING_MARK) {
                flags |= ShapeBuffer.CONTINUATION;
            }
        }
        buffer.unicodeFlags[index] = flags;
        buffer.combiningClasses[index] = (byte) modifiedClass(codePoint);
    }

    /**
     * Marks the other grapheme continuations: emoji modifiers, regional indicator pairs, joiners and the
     * pictographs they join, the halfwidth katakana voiced sound marks and tag characters.
     */
    private static void setContinuations(ShapeBuffer buffer) {
        for (var index = 0; index < buffer.length; index++) {
            var codePoint = buffer.codePoints[index];
            if (codePoint < 0x80) {
                continue;
            }
            var type = buffer.generalCategories[index];
            if (type == Character.LOWERCASE_LETTER || type == Character.UPPERCASE_LETTER
                    || type == Character.TITLECASE_LETTER || type == Character.OTHER_LETTER
                    || type == Character.SPACE_SEPARATOR) {
                continue;
            }
            if (type == Character.MODIFIER_SYMBOL && codePoint >= 0x1F3FB && codePoint <= 0x1F3FF) {
                buffer.unicodeFlags[index] |= ShapeBuffer.CONTINUATION;
            } else if (index > 0 && isRegionalIndicator(codePoint)) {
                if (isRegionalIndicator(buffer.codePoints[index - 1])
                        && (buffer.unicodeFlags[index - 1] & ShapeBuffer.CONTINUATION) == 0) {
                    buffer.unicodeFlags[index] |= ShapeBuffer.CONTINUATION;
                }
            } else if (codePoint == 0x200D) {
                buffer.unicodeFlags[index] |= ShapeBuffer.CONTINUATION;
                if (index + 1 < buffer.length && isExtendedPictographic(buffer.codePoints[index + 1])) {
                    index++;
                    buffer.unicodeFlags[index] |= ShapeBuffer.CONTINUATION;
                }
            } else if (codePoint >= 0xFF9E && codePoint <= 0xFF9F || codePoint >= 0xE0020 && codePoint <= 0xE007F) {
                buffer.unicodeFlags[index] |= ShapeBuffer.CONTINUATION;
            }
        }
    }

    private static boolean isRegionalIndicator(int codePoint) {
        return codePoint >= 0x1F1E6 && codePoint <= 0x1F1FF;
    }

    private static boolean isExtendedPictographic(int codePoint) {
        return Character.isEmoji(codePoint) && codePoint > 0xFF || codePoint >= 0x1F000 && codePoint <= 0x1FAFF;
    }

    /**
     * Merges the clusters of each grapheme.
     */
    private static void formClusters(ShapeBuffer buffer) {
        for (var start = 0; start < buffer.length; ) {
            var end = start + 1;
            while (end < buffer.length && (buffer.unicodeFlags[end] & ShapeBuffer.CONTINUATION) != 0) {
                end++;
            }
            buffer.mergeClusters(start, end);
            start = end;
        }
    }

    /**
     * {@return the canonical combining class of a character}
     *
     * @param codePoint the character
     */
    static int combiningClass(int codePoint) {
        return COMBINING.getOrDefault(codePoint, 0);
    }

    /**
     * Returns the combining class a mark is sorted by: its canonical class, with the Hebrew, Arabic,
     * Syriac, Telugu, Thai, Lao and Tibetan classes HarfBuzz modifies.
     *
     * @param codePoint the character
     * @return the class
     */
    static int modifiedClass(int codePoint) {
        if (codePoint == 0x1A60 || codePoint == 0x0FC6) {
            return 254;
        }
        if (codePoint == 0x0F39) {
            return 127;
        }
        return modifiedValue(combiningClass(codePoint));
    }

    /**
     * Returns the modified combining class HarfBuzz gives a canonical combining class.
     *
     * @param value the canonical combining class
     * @return the modified class
     */
    static int modifiedValue(int value) {
        return switch (value) {
            case 10 -> 22;
            case 11 -> 15;
            case 12 -> 16;
            case 13 -> 17;
            case 14 -> 23;
            case 15 -> 18;
            case 16 -> 19;
            case 17 -> 20;
            case 18 -> 21;
            case 19 -> 14;
            case 20 -> 24;
            case 21 -> 12;
            case 22 -> 25;
            case 23 -> 13;
            case 24 -> 10;
            case 25 -> 11;
            case 27 -> 28;
            case 28 -> 29;
            case 29 -> 30;
            case 30 -> 31;
            case 31 -> 32;
            case 32 -> 33;
            case 33 -> 27;
            case 84 -> 4;
            case 91 -> 5;
            case 103 -> 3;
            case 130 -> 132;
            case 132 -> 131;
            default -> value;
        };
    }

    private static Map<Integer, Integer> loadCombining() {
        var map = new HashMap<Integer, Integer>();
        for (var fields : ComplexShaper.read("combining-classes.tsv")) {
            var value = Integer.parseInt(fields[2]);
            var last = Integer.parseInt(fields[1], 16);
            for (var codePoint = Integer.parseInt(fields[0], 16); codePoint <= last; codePoint++) {
                map.put(codePoint, value);
            }
        }
        return Map.copyOf(map);
    }

    private static Map<Integer, Integer> loadMirroring() {
        var map = new HashMap<Integer, Integer>();
        for (var fields : ComplexShaper.read("bidi-mirroring.tsv")) {
            map.put(Integer.parseInt(fields[0], 16), Integer.parseInt(fields[1], 16));
        }
        return Map.copyOf(map);
    }
}

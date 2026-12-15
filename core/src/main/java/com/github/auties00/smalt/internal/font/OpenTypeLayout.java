/* Ports HarfBuzz 15.0.0 (hb-ot-layout-gsubgpos.hh, hb-ot-layout-gsub-table.hh, hb-ot-layout-gpos-table.hh,
 * hb-ot-layout.cc). Copyright the HarfBuzz authors (COPYING); "Old MIT" License. Modified for Smalt. */
package com.github.auties00.smalt.internal.font;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;

import com.github.auties00.smalt.internal.function.CheckedSupplier;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Applies the OpenType layout tables of a font to a run of glyphs: the {@code GSUB} substitutions and
 * the {@code GPOS} positionings of a {@link ShapePlan}, with the {@code GDEF} glyph classes, mark
 * attachment classes and mark filtering sets, and the {@code kern} table for fonts without {@code GPOS}
 * kerning.
 *
 * <p>Follows the OpenType 1.9 specification of the tables ("GSUB", "GPOS", "GDEF", "kern" and "OpenType
 * Layout Common Table Formats"), with the matching rules of HarfBuzz (MIT License): a lookup applies to
 * a glyph its feature's mask selects and its lookup flags do not skip; while matching its input, a
 * lookup skips the glyphs its flags skip and the default-ignorable characters (a zero width joiner only
 * when the feature does not handle joiners itself, a zero width non-joiner only in {@code GPOS} and in
 * context), stays within a syllable when the feature is per syllable, and needs its feature's mask on
 * every input glyph; ligatures merge the clusters of their components and number them so that marks keep
 * the component they sit on; nested lookups of contextual rules shift the matched positions when they
 * add or remove glyphs. Every lookup type is applied: single, multiple, alternate (its first alternate),
 * ligature, contextual, chained contextual, extension and reverse chained substitution; single, pair,
 * cursive, mark-to-base, mark-to-ligature, mark-to-mark, contextual, chained contextual and extension
 * positioning. Device and variation adjustments are not applied (the default instance at no particular
 * size).
 *
 * <p>Instances are immutable and thread-safe.
 */
public final class OpenTypeLayout {
    /**
     * The deepest nesting of contextual lookups.
     */
    private static final int MAX_NESTING = 64;

    /**
     * The longest input sequence of a contextual rule.
     */
    private static final int MAX_CONTEXT = 64;

    /**
     * The fraction of {@link MediaLimits#maxEntries()} a run may grow to through substitutions, as a shift: each
     * insertion moves the rest of the run, so the work grows with the square of its length.
     */
    private static final int GLYPHS_SHIFT = 4;

    /**
     * The fraction of {@link MediaLimits#maxEntries()} lookups applied for one run, per glyph, as a shift.
     */
    private static final int OPERATIONS_SHIFT = 10;

    /**
     * The lookup flags.
     */
    private static final int RIGHT_TO_LEFT = 0x01;
    private static final int IGNORE_FLAGS = 0x0E;
    private static final int USE_MARK_FILTERING_SET = 0x10;
    private static final int MARK_ATTACHMENT_TYPE = 0xFF00;

    private static final int SKIP_NO = 0;
    private static final int SKIP_YES = 1;
    private static final int SKIP_MAYBE = 2;

    private final TrueTypeFont font;
    private final byte[] data;
    private final Table gsub;
    private final Table gpos;
    private final int glyphClassDef;
    private final int markAttachClassDef;
    private final int markGlyphSets;
    private final int kern;
    private final int kernEnd;
    private final Map<Object, ShapePlan> plans = new java.util.concurrent.ConcurrentHashMap<>();

    private OpenTypeLayout(TrueTypeFont font) throws MediaException.Malformed {
        this.font = font;
        this.data = font.data();
        this.gsub = Table.of(data, font.layoutTable(0));
        this.gpos = Table.of(data, font.layoutTable(1));
        var gdef = font.layoutTable(2);
        int classDef = -1, attach = -1, sets = -1;
        if (gdef[0] >= 0 && gdef[1] >= 12) {
            var base = gdef[0];
            var end = base + gdef[1];
            classDef = offset(base, u16(data, base + 4), end);
            attach = offset(base, u16(data, base + 10), end);
            if (u16(data, base + 2) >= 2 && gdef[1] >= 14) {
                sets = offset(base, u16(data, base + 12), end);
            }
        }
        this.glyphClassDef = classDef;
        this.markAttachClassDef = attach;
        this.markGlyphSets = sets;
        var kernTable = font.layoutTable(3);
        this.kern = kernTable[0];
        this.kernEnd = kernTable[0] + kernTable[1];
    }

    /**
     * Makes a layout whose {@code GSUB} is a table synthesized for a font, with the font's other tables.
     *
     * @param base the font's own layout
     * @param table the synthesized {@code GSUB} table
     */
    private OpenTypeLayout(OpenTypeLayout base, byte[] table) throws MediaException.Malformed {
        this.font = base.font;
        this.data = Arrays.copyOf(base.data, base.data.length + table.length);
        System.arraycopy(table, 0, data, base.data.length, table.length);
        this.gsub = Table.of(data, new int[]{base.data.length, table.length});
        this.gpos = null;
        this.glyphClassDef = base.glyphClassDef;
        this.markAttachClassDef = base.markAttachClassDef;
        this.markGlyphSets = base.markGlyphSets;
        this.kern = base.kern;
        this.kernEnd = base.kernEnd;
    }

    /**
     * Returns a layout that applies the lookups of a synthesized {@code GSUB} table to a font's glyphs,
     * with the font's {@code GDEF}: the fallback lookups a shaper builds for a font that lacks them.
     *
     * @param table the {@code GSUB} table, whose lookup list holds the lookups
     * @return the layout
     */
    OpenTypeLayout withSubstitutions(byte[] table) throws MediaException.Malformed {
        return new OpenTypeLayout(this, table);
    }

    /**
     * Applies lookups of this layout's {@code GSUB} over a run, each to the glyphs of its mask, as
     * HarfBuzz applies a fallback plan: joiners skipped automatically, no syllable limits.
     *
     * @param buffer the glyphs
     * @param lookups the lookup indices, in the order they apply
     * @param masks the mask of each lookup
     * @param rightToLeft whether the run is right-to-left
     */
    void substitute(ShapeBuffer buffer, int[] lookups, int[] masks, boolean rightToLeft)
            throws MediaException.Malformed, MediaException.LimitExceeded {
        if (gsub == null) {
            return;
        }
        var context = new Context(buffer, 0, rightToLeft);
        for (var index = 0; index < lookups.length; index++) {
            context.applySubstitution(new ShapePlan.LookupMap(lookups[index], masks[index], true, true, false));
        }
    }

    /**
     * Returns the layout of a font.
     *
     * @param font the font whose layout tables are read
     * @return the layout
     * @throws MediaException.Malformed if a layout table header is damaged
     */
    public static OpenTypeLayout of(TrueTypeFont font) throws MediaException.Malformed {
        return new OpenTypeLayout(font);
    }

    /**
     * {@return the font}
     */
    TrueTypeFont font() {
        return font;
    }

    /**
     * {@return the plan cached under a key, or a new one the builder makes}
     *
     * @param key the key of the plan's parameters
     * @param maker makes the plan
     * @throws MediaException.Malformed if a layout table the plan reads is corrupt
     */
    ShapePlan plan(Object key, CheckedSupplier<ShapePlan, MediaException.Malformed> maker)
            throws MediaException.Malformed {
        var plan = plans.get(key);
        if (plan == null) {
            plan = maker.get();
            plans.put(key, plan);
        }
        return plan;
    }

    /**
     * {@return whether the font has {@code GDEF} glyph classes}
     */
    boolean hasGlyphClasses() {
        return glyphClassDef >= 0;
    }

    /**
     * {@return whether the font has a {@code GPOS} table}
     */
    boolean hasPositioning() {
        return gpos != null;
    }

    /**
     * {@return whether the font has a {@code kern} table}
     */
    boolean hasKerning() {
        return kern >= 0;
    }

    /**
     * {@return whether the font's {@code kern} table has a cross-stream subtable}
     */
    boolean hasCrossKerning() throws MediaException.Malformed {
        if (kern < 0 || kern + 4 > kernEnd || u16(data, kern) != 0) {
            return false;
        }
        var tables = u16(data, kern + 2);
        var position = kern + 4;
        for (var table = 0; table < tables && position + 6 <= kernEnd; table++) {
            if ((u16(data, position + 4) & 0x04) != 0) {
                return true;
            }
            position += Math.max(6, u16(data, position + 2));
        }
        return false;
    }

    /**
     * {@return the glyph properties {@code GDEF} gives a glyph: its class bits and mark attachment class}
     *
     * @param glyph the glyph index
     */
    int glyphProps(int glyph) throws MediaException.Malformed {
        return switch (classOf(glyphClassDef, glyph)) {
            case 1 -> ShapeBuffer.BASE_GLYPH;
            case 2 -> ShapeBuffer.LIGATURE;
            case 3 -> ShapeBuffer.MARK | classOf(markAttachClassDef, glyph) << 8;
            default -> 0;
        };
    }

    /**
     * A selected script: the default language system table and the script tag it was found under.
     *
     * @param languageSystem the offset of the language system table, or -1
     * @param tag the script tag, or {@code null} when the table has none to offer
     */
    record Selected(int languageSystem, String tag) {
    }

    /**
     * Selects the script of a table: the first of the tags the table lists, else {@code DFLT},
     * {@code dflt} or {@code latn}.
     *
     * @param table 0 for {@code GSUB}, 1 for {@code GPOS}
     * @param tags the tags to try, most specific first
     * @return the selected script
     */
    Selected selectScript(int table, String[] tags) throws MediaException.Malformed {
        var layout = table(table);
        if (layout == null) {
            return new Selected(-1, null);
        }
        for (var tag : tags) {
            var system = layout.languageSystem(tag);
            if (system != Integer.MIN_VALUE) {
                return new Selected(system, tag);
            }
        }
        for (var tag : new String[]{"DFLT", "dflt", "latn"}) {
            var system = layout.languageSystem(tag);
            if (system != Integer.MIN_VALUE) {
                return new Selected(system, tag);
            }
        }
        return new Selected(-1, null);
    }

    /**
     * {@return the features of a language system by tag, the earliest feature of a tag winning}
     *
     * @param table 0 for {@code GSUB}, 1 for {@code GPOS}
     * @param system the language system table, or -1
     */
    Map<String, Integer> featureMap(int table, int system) throws MediaException.Malformed {
        var layout = table(table);
        var map = new HashMap<String, Integer>();
        if (layout == null || system < 0) {
            return map;
        }
        var count = u16(data, system + 4);
        for (var index = count - 1; index >= 0; index--) {
            var feature = u16(data, system + 6 + 2 * index);
            if (feature < layout.featureCount()) {
                map.put(layout.featureTag(feature), feature);
            }
        }
        return map;
    }

    /**
     * {@return the required feature of a language system, -1 for none}
     *
     * @param table 0 for {@code GSUB}, 1 for {@code GPOS}
     * @param system the language system table, or -1
     */
    int requiredFeature(int table, int system) throws MediaException.Malformed {
        var layout = table(table);
        if (layout == null || system < 0) {
            return -1;
        }
        var feature = u16(data, system + 2);
        return feature == 0xFFFF || feature >= layout.featureCount() ? -1 : feature;
    }

    /**
     * {@return the tag of a feature}
     *
     * @param table 0 for {@code GSUB}, 1 for {@code GPOS}
     * @param feature the feature index
     */
    String featureTag(int table, int feature) throws MediaException.Malformed {
        return table(table).featureTag(feature);
    }

    /**
     * {@return the first feature of a tag under any script, -1 for none}
     *
     * @param table 0 for {@code GSUB}, 1 for {@code GPOS}
     * @param tag the feature tag
     */
    int findFeature(int table, String tag) throws MediaException.Malformed {
        var layout = table(table);
        if (layout == null) {
            return -1;
        }
        for (var feature = 0; feature < layout.featureCount(); feature++) {
            if (layout.featureTag(feature).equals(tag)) {
                return feature;
            }
        }
        return -1;
    }

    /**
     * {@return the lookups of a feature that the lookup list has, in the feature's order}
     *
     * @param table 0 for {@code GSUB}, 1 for {@code GPOS}
     * @param feature the feature index
     */
    int[] featureLookups(int table, int feature) throws MediaException.Malformed {
        return table(table).featureLookups(feature);
    }

    private Table table(int table) {
        return table == 0 ? gsub : gpos;
    }

    /**
     * Applies the {@code GSUB} stages of a plan, with their pauses.
     *
     * @param plan the compiled plan whose stages are applied
     * @param buffer the glyphs
     * @throws MediaException.Malformed if a layout table is damaged
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     */
    void substitute(ShapePlan plan, ShapeBuffer buffer) throws MediaException.Malformed, MediaException.LimitExceeded {
        var context = new Context(buffer, 0, plan.rightToLeft);
        for (var stage : plan.stages[0]) {
            if (gsub != null) {
                for (var lookup : stage.lookups()) {
                    context.applySubstitution(lookup);
                }
            }
            if (stage.pause() != null) {
                stage.pause().run(plan, buffer);
            }
        }
    }

    /**
     * Applies the {@code GPOS} lookups of a plan.
     *
     * @param plan the compiled plan whose lookups are applied
     * @param buffer the glyphs, with their advances
     * @throws MediaException.Malformed if a layout table is damaged
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     */
    void position(ShapePlan plan, ShapeBuffer buffer) throws MediaException.Malformed, MediaException.LimitExceeded {
        if (gpos == null) {
            return;
        }
        var context = new Context(buffer, 1, plan.rightToLeft);
        for (var stage : plan.stages[1]) {
            for (var lookup : stage.lookups()) {
                context.applyPositioning(lookup);
            }
        }
    }

    /**
     * Returns whether a lookup of a stage would substitute a glyph sequence by itself, as HarfBuzz's
     * {@code hb_ot_layout_lookup_would_substitute} decides: single, multiple and alternate substitutions
     * of one glyph, ligatures of exactly the sequence, and contextual rules whose input is exactly the
     * sequence (with no backtrack or lookahead when the context must be empty).
     *
     * @param lookups the lookups of the stage
     * @param glyphs the glyph sequence
     * @param zeroContext whether contextual rules with a backtrack or lookahead are left out
     * @return whether one of the lookups would apply
     */
    boolean wouldSubstitute(ShapePlan.LookupMap[] lookups, int[] glyphs, boolean zeroContext)
            throws MediaException.Malformed {
        if (gsub == null || glyphs.length == 0) {
            return false;
        }
        for (var lookup : lookups) {
            var info = gsub.lookup(lookup.index());
            if (info == null) {
                continue;
            }
            var types = new int[info.subtables().length];
            var offsets = new int[types.length];
            var covered = false;
            for (var subtable = 0; subtable < types.length; subtable++) {
                var type = info.type();
                var at = info.subtables()[subtable];
                if (type == 7) {
                    type = u16(data, at + 2);
                    at = at + u32(data, at + 4);
                    checkOffset(at);
                }
                types[subtable] = type;
                offsets[subtable] = at;
                var coverage = firstCoverage(type, at);
                covered |= coverage >= 0 && coverageIndex(coverage, glyphs[0]) >= 0;
            }
            if (!covered) {
                continue;
            }
            for (var subtable = 0; subtable < types.length; subtable++) {
                if (wouldApply(types[subtable], offsets[subtable], glyphs, zeroContext)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * {@return the coverage table of the first glyph a substitution subtable applies to, -1 for none}
     *
     * @param type the subtable's lookup type
     * @param at the subtable
     */
    private int firstCoverage(int type, int at) throws MediaException.Malformed {
        return switch (type) {
            case 1, 2, 3, 4, 8 -> at + u16(data, at + 2);
            case 5 -> u16(data, at) == 3 ? at + u16(data, at + 6) : at + u16(data, at + 2);
            case 6 -> {
                if (u16(data, at) != 3) {
                    yield at + u16(data, at + 2);
                }
                var input = at + 4 + 2 * u16(data, at + 2);
                yield u16(data, input) == 0 ? -1 : at + u16(data, input + 2);
            }
            default -> -1;
        };
    }

    private boolean wouldApply(int type, int at, int[] glyphs, boolean zeroContext) throws MediaException.Malformed {
        switch (type) {
            case 1, 2, 3, 8 -> {
                return glyphs.length == 1 && coverageIndex(at + u16(data, at + 2), glyphs[0]) >= 0;
            }
            case 4 -> {
                var coverage = coverageIndex(at + u16(data, at + 2), glyphs[0]);
                if (coverage < 0 || coverage >= u16(data, at + 4)) {
                    return false;
                }
                var set = at + u16(data, at + 6 + 2 * coverage);
                var count = u16(data, set);
                for (var index = 0; index < count; index++) {
                    var ligature = set + u16(data, set + 2 + 2 * index);
                    if (u16(data, ligature + 2) != glyphs.length) {
                        continue;
                    }
                    var matched = true;
                    for (var component = 1; component < glyphs.length && matched; component++) {
                        matched = u16(data, ligature + 4 + 2 * (component - 1)) == glyphs[component];
                    }
                    if (matched) {
                        return true;
                    }
                }
                return false;
            }
            case 5, 6 -> {
                return wouldApplyContext(type == 6, at, glyphs, zeroContext);
            }
            default -> {
                return false;
            }
        }
    }

    private boolean wouldApplyContext(boolean chained, int at, int[] glyphs, boolean zeroContext)
            throws MediaException.Malformed {
        var format = u16(data, at);
        if (format == 3) {
            int backtrack = 0, inputAt, inputCount, lookahead = 0;
            if (chained) {
                backtrack = u16(data, at + 2);
                inputAt = at + 4 + 2 * backtrack;
                inputCount = u16(data, inputAt);
                lookahead = u16(data, inputAt + 2 + 2 * inputCount);
                inputAt += 2;
            } else {
                inputCount = u16(data, at + 2);
                inputAt = at + 6;
            }
            if (chained && zeroContext && (backtrack != 0 || lookahead != 0) || inputCount != glyphs.length) {
                return false;
            }
            for (var index = 1; index < inputCount; index++) {
                if (coverageIndex(at + u16(data, inputAt + 2 * index), glyphs[index]) < 0) {
                    return false;
                }
            }
            return true;
        }
        if (format != 1 && format != 2) {
            return false;
        }
        var classes = format == 2;
        int inputDef = -1;
        int setCount;
        int sets;
        if (classes && chained) {
            inputDef = offset(at, u16(data, at + 6), Integer.MAX_VALUE);
            setCount = u16(data, at + 10);
            sets = at + 12;
        } else if (classes) {
            inputDef = offset(at, u16(data, at + 4), Integer.MAX_VALUE);
            setCount = u16(data, at + 6);
            sets = at + 8;
        } else {
            setCount = u16(data, at + 4);
            sets = at + 6;
        }
        var key = classes ? classOf(inputDef, glyphs[0]) : coverageIndex(at + u16(data, at + 2), glyphs[0]);
        if (key < 0 || key >= setCount || u16(data, sets + 2 * key) == 0) {
            return false;
        }
        var set = at + u16(data, sets + 2 * key);
        var rules = u16(data, set);
        for (var rule = 0; rule < rules; rule++) {
            var position = set + u16(data, set + 2 + 2 * rule);
            var backtrack = 0;
            if (chained) {
                backtrack = u16(data, position);
                position += 2 + 2 * backtrack;
            }
            var inputCount = u16(data, position);
            if (inputCount == 0) {
                continue;
            }
            var inputValues = position + (chained ? 2 : 4);
            var lookahead = chained ? u16(data, inputValues + 2 * (inputCount - 1)) : 0;
            if (chained && zeroContext && (backtrack != 0 || lookahead != 0) || inputCount != glyphs.length) {
                continue;
            }
            var matched = true;
            for (var index = 1; index < inputCount && matched; index++) {
                var value = u16(data, inputValues + 2 * (index - 1));
                matched = classes ? classOf(inputDef, glyphs[index]) == value : glyphs[index] == value;
            }
            if (matched) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@return whether a character is shaped without a glyph}
     *
     * @param codePoint the character
     */
    public static boolean isDefaultIgnorable(int codePoint) {
        return codePoint == 0xAD || codePoint == 0x34F || codePoint == 0x61C
                || codePoint >= 0x17B4 && codePoint <= 0x17B5 || codePoint >= 0x180B && codePoint <= 0x180F
                || codePoint >= 0x200B && codePoint <= 0x200F || codePoint >= 0x202A && codePoint <= 0x202E
                || codePoint >= 0x2060 && codePoint <= 0x206F || codePoint >= 0xFE00 && codePoint <= 0xFE0F
                || codePoint == 0xFEFF || codePoint >= 0xFFF0 && codePoint <= 0xFFF8
                || codePoint >= 0x1BCA0 && codePoint <= 0x1BCA3 || codePoint >= 0x1D173 && codePoint <= 0x1D17A
                || codePoint >= 0xE0000 && codePoint <= 0xE0FFF;
    }

    /**
     * Applies the pair kerning of a {@code kern} table (format 0 subtables of horizontal kerning).
     *
     * @param buffer the positioned glyphs
     */
    void kernTable(ShapeBuffer buffer) throws MediaException.Malformed {
        if (kern < 0 || kern + 4 > kernEnd || u16(data, kern) != 0) {
            return;
        }
        var tables = u16(data, kern + 2);
        var position = kern + 4;
        for (var table = 0; table < tables && position + 6 <= kernEnd; table++) {
            var length = u16(data, position + 2);
            var coverage = u16(data, position + 4);
            var start = position;
            position += Math.max(6, length);
            if ((coverage & 0xFF01) != 1 || (coverage & 0x0E) != 0 || start + 14 > kernEnd) {
                continue;
            }
            var pairs = u16(data, start + 6);
            var first = start + 14;
            if (first + 6L * pairs > kernEnd) {
                throw new MediaException.Malformed("the kern table is truncated");
            }
            for (var index = 0; index + 1 < buffer.length; index++) {
                if (buffer.isMark(index)) {
                    continue;
                }
                var next = index + 1;
                while (next < buffer.length && buffer.isMark(next)) {
                    next++;
                }
                if (next >= buffer.length) {
                    break;
                }
                var key = (long) buffer.glyphs[index] << 16 | buffer.glyphs[next];
                var low = 0;
                var high = pairs - 1;
                while (low <= high) {
                    var middle = (low + high) >>> 1;
                    var at = first + 6 * middle;
                    var pair = (long) u16(data, at) << 16 | u16(data, at + 2);
                    if (pair < key) {
                        low = middle + 1;
                    } else if (pair > key) {
                        high = middle - 1;
                    } else {
                        buffer.xAdvances[index] += s16(data, at + 4);
                        break;
                    }
                }
            }
        }
    }

    /**
     * Moves attached marks and cursive glyphs with the glyphs they attach to.
     *
     * @param buffer the positioned glyphs
     * @param rightToLeft whether the run is right-to-left
     */
    static void propagate(ShapeBuffer buffer, boolean rightToLeft) {
        for (var index = 0; index < buffer.length; index++) {
            resolve(buffer, index, rightToLeft, MAX_NESTING);
        }
    }

    private static void resolve(ShapeBuffer buffer, int index, boolean rightToLeft, int depth) {
        var chain = buffer.attachChains[index];
        if (chain == 0) {
            return;
        }
        buffer.attachChains[index] = 0;
        var parent = index + chain;
        if (parent < 0 || parent >= buffer.length || depth == 0) {
            return;
        }
        resolve(buffer, parent, rightToLeft, depth - 1);
        if (buffer.attachTypes[index] == ShapeBuffer.ATTACH_CURSIVE) {
            buffer.yOffsets[index] += buffer.yOffsets[parent];
            return;
        }
        buffer.xOffsets[index] += buffer.xOffsets[parent];
        buffer.yOffsets[index] += buffer.yOffsets[parent];
        if (!rightToLeft) {
            for (var between = parent; between < index; between++) {
                buffer.xOffsets[index] -= buffer.xAdvances[between];
                buffer.yOffsets[index] -= buffer.yAdvances[between];
            }
        } else {
            for (var between = parent + 1; between <= index; between++) {
                buffer.xOffsets[index] += buffer.xAdvances[between];
                buffer.yOffsets[index] += buffer.yAdvances[between];
            }
        }
    }

    /**
     * How a lookup matches glyphs: the lookup properties it checks, the mask the matched glyphs need,
     * which default-ignorable characters it skips and the syllable it stays within.
     *
     * @param props the lookup flags, with the mark filtering set in the high 16 bits
     * @param mask the mask the glyphs need, -1 for any
     * @param ignoreZwnj whether a zero width non-joiner is skipped
     * @param ignoreZwj whether a zero width joiner is skipped
     * @param ignoreHidden whether hidden default-ignorables are skipped
     * @param syllable the syllable matched glyphs need, 0 for any
     */
    private record Matcher(int props, int mask, boolean ignoreZwnj, boolean ignoreZwj, boolean ignoreHidden,
                           int syllable) {
        Matcher withProps(int value) {
            return new Matcher(value, mask, ignoreZwnj, ignoreZwj, ignoreHidden, syllable);
        }
    }

    /**
     * Matches one glyph of a sequence: by glyph, class or coverage.
     */
    @FunctionalInterface
    private interface GlyphTest {
        boolean test(int glyph) throws MediaException.Malformed;
    }

    /**
     * Applies lookups to one run.
     */
    private final class Context {
        private final ShapeBuffer buffer;
        private final int table;
        private final boolean rightToLeft;
        private final long budget;
        private long operations;
        private int lookupMask;
        private boolean autoZwnj;
        private boolean autoZwj;
        private boolean perSyllable;
        private int lookupProps;
        private int nesting;

        Context(ShapeBuffer buffer, int table, boolean rightToLeft) {
            this.buffer = buffer;
            this.table = table;
            this.rightToLeft = rightToLeft;
            this.budget = (long) Math.max(64, buffer.length)
                    * Math.max(1, font.limits().maxEntries() >> OPERATIONS_SHIFT);
        }

        private void spend() throws MediaException.LimitExceeded {
            if (++operations > budget) {
                throw new MediaException.LimitExceeded(MediaException.LimitExceeded.Limit.ENTRIES, operations, budget,
                        "the layout of a run applies more than " + budget + " of the font's lookups");
            }
        }

        private void start(ShapePlan.LookupMap map, Lookup info) {
            lookupMask = map.mask();
            autoZwnj = map.autoZwnj();
            autoZwj = map.autoZwj();
            perSyllable = map.perSyllable();
            lookupProps = info.props();
            nesting = 0;
        }

        /**
         * Applies a substitution lookup over the run.
         */
        void applySubstitution(ShapePlan.LookupMap map) throws MediaException.Malformed, MediaException.LimitExceeded {
            var info = gsub.lookup(map.index());
            if (info == null) {
                return;
            }
            start(map, info);
            if (info.type() == 8 || info.type() == 7 && info.extensionType(data) == 8) {
                for (var index = buffer.length - 1; index >= 0; index--) {
                    if ((buffer.masks[index] & lookupMask) != 0 && checkProperty(index, lookupProps)) {
                        spend();
                        substituteAt(info, index);
                    }
                }
                return;
            }
            for (var index = 0; index < buffer.length; ) {
                if ((buffer.masks[index] & lookupMask) != 0 && checkProperty(index, lookupProps)) {
                    spend();
                    var next = substituteAt(info, index);
                    if (next >= 0) {
                        index = next;
                        continue;
                    }
                }
                index++;
            }
        }

        /**
         * Applies a positioning lookup over the run.
         */
        void applyPositioning(ShapePlan.LookupMap map) throws MediaException.Malformed, MediaException.LimitExceeded {
            var info = gpos.lookup(map.index());
            if (info == null) {
                return;
            }
            start(map, info);
            for (var index = 0; index < buffer.length; ) {
                if ((buffer.masks[index] & lookupMask) != 0 && checkProperty(index, lookupProps)) {
                    spend();
                    var next = positionAt(info, index);
                    if (next >= 0) {
                        index = next;
                        continue;
                    }
                }
                index++;
            }
        }

        // ---- matching ----

        /**
         * {@return whether a lookup with some properties considers a glyph}
         */
        private boolean checkProperty(int index, int props) throws MediaException.Malformed {
            var glyphProps = buffer.props[index];
            if ((glyphProps & props & IGNORE_FLAGS) != 0) {
                return false;
            }
            if ((glyphProps & ShapeBuffer.MARK) != 0) {
                if ((props & USE_MARK_FILTERING_SET) != 0) {
                    return inMarkSet(props >>> 16, buffer.glyphs[index]);
                }
                if ((props & MARK_ATTACHMENT_TYPE) != 0) {
                    return (props & MARK_ATTACHMENT_TYPE) == (glyphProps & MARK_ATTACHMENT_TYPE);
                }
            }
            return true;
        }

        private Matcher inputMatcher(int index) {
            return new Matcher(lookupProps, lookupMask, table == 1, autoZwj, table == 1,
                    table == 0 && perSyllable ? buffer.syllables[index] : 0);
        }

        private Matcher contextMatcher(int index) {
            return new Matcher(lookupProps, -1, table == 1 || autoZwnj, true, table == 1,
                    table == 0 && perSyllable ? buffer.syllables[index] : 0);
        }

        private int skip(int index, Matcher matcher) throws MediaException.Malformed {
            if (!checkProperty(index, matcher.props())) {
                return SKIP_YES;
            }
            if (buffer.isDefaultIgnorable(index)) {
                var codePoint = buffer.codePoints[index];
                var format = buffer.generalCategories[index] == Character.FORMAT;
                var zwnj = format && codePoint == 0x200C;
                var zwj = format && codePoint == 0x200D;
                var hidden = (buffer.unicodeFlags[index] & ShapeBuffer.HIDDEN) != 0;
                if ((matcher.ignoreZwnj() || !zwnj) && (matcher.ignoreZwj() || !zwj)
                        && (matcher.ignoreHidden() || !hidden)) {
                    return SKIP_MAYBE;
                }
            }
            return SKIP_NO;
        }

        /**
         * Returns whether a glyph matches: 1 yes, 0 no, 2 maybe (no test).
         */
        private int mayMatch(int index, Matcher matcher, GlyphTest test) throws MediaException.Malformed {
            if ((buffer.masks[index] & matcher.mask()) == 0
                    || matcher.syllable() != 0 && matcher.syllable() != buffer.syllables[index]) {
                return 0;
            }
            if (test == null) {
                return 2;
            }
            return test.test(buffer.glyphs[index]) ? 1 : 0;
        }

        /**
         * Matches a glyph as HarfBuzz's skipping iterator does.
         *
         * @return 0 match, 1 no match, 2 skip
         */
        private int match(int index, Matcher matcher, GlyphTest test) throws MediaException.Malformed {
            var skip = skip(index, matcher);
            if (skip == SKIP_YES) {
                return 2;
            }
            var match = mayMatch(index, matcher, test);
            if (match == 1 || match == 2 && skip == SKIP_NO) {
                return 0;
            }
            return skip == SKIP_NO ? 1 : 2;
        }

        private int next(int index, Matcher matcher, GlyphTest test) throws MediaException.Malformed {
            for (var at = index + 1; at < buffer.length; at++) {
                var result = match(at, matcher, test);
                if (result == 0) {
                    return at;
                }
                if (result == 1) {
                    return -1;
                }
            }
            return -1;
        }

        private int previous(int index, Matcher matcher, GlyphTest test) throws MediaException.Malformed {
            for (var at = index - 1; at >= 0; at--) {
                var result = match(at, matcher, test);
                if (result == 0) {
                    return at;
                }
                if (result == 1) {
                    return -1;
                }
            }
            return -1;
        }

        // ---- substitution ----

        /**
         * Applies a substitution lookup at a glyph.
         *
         * @return the position to continue at, -1 when the lookup did not apply
         */
        private int substituteAt(Lookup info, int index) throws MediaException.Malformed, MediaException.LimitExceeded {
            for (var subtable : info.subtables()) {
                var type = info.type();
                var at = subtable;
                if (type == 7) {
                    type = u16(data, at + 2);
                    at = at + u32(data, at + 4);
                    checkOffset(at);
                }
                var result = substitute(type, at, index);
                if (result >= 0) {
                    return result;
                }
            }
            return -1;
        }

        private int substitute(int type, int at, int index) throws MediaException.Malformed,
                MediaException.LimitExceeded {
            var glyph = buffer.glyphs[index];
            switch (type) {
                case 1 -> {
                    var format = u16(data, at);
                    var coverage = coverageIndex(at + u16(data, at + 2), glyph);
                    if (coverage < 0) {
                        return -1;
                    }
                    int substitute;
                    if (format == 1) {
                        substitute = (glyph + s16(data, at + 4)) & 0xFFFF;
                    } else if (format == 2) {
                        if (coverage >= u16(data, at + 4)) {
                            return -1;
                        }
                        substitute = u16(data, at + 6 + 2 * coverage);
                    } else {
                        return -1;
                    }
                    replace(index, substitute, 0, false, false);
                    return index + 1;
                }
                case 2 -> {
                    var coverage = coverageIndex(at + u16(data, at + 2), glyph);
                    if (coverage < 0 || coverage >= u16(data, at + 4)) {
                        return -1;
                    }
                    var sequence = at + u16(data, at + 6 + 2 * coverage);
                    var count = u16(data, sequence);
                    if (count == 1) {
                        replace(index, u16(data, sequence + 2), 0, false, false);
                        return index + 1;
                    }
                    if (count == 0) {
                        buffer.delete(index);
                        return index;
                    }
                    var grown = buffer.length + count - 1;
                    var allowed = Math.max(1, font.limits().maxEntries() >> GLYPHS_SHIFT);
                    if (grown > allowed) {
                        throw new MediaException.LimitExceeded(MediaException.LimitExceeded.Limit.ENTRIES, grown,
                                allowed, "the font's substitutions grow a run to more than " + allowed + " glyphs");
                    }
                    var klass = (buffer.props[index] & ShapeBuffer.LIGATURE) != 0 ? ShapeBuffer.BASE_GLYPH : 0;
                    var ligatureId = buffer.ligatureId(index);
                    buffer.duplicate(index, count - 1);
                    for (var component = 0; component < count; component++) {
                        if (ligatureId == 0) {
                            buffer.ligatures[index + component] = component & 0x0F;
                        }
                        replace(index + component, u16(data, sequence + 2 + 2 * component), klass, false, true);
                    }
                    return index + count;
                }
                case 3 -> {
                    var coverage = coverageIndex(at + u16(data, at + 2), glyph);
                    if (coverage < 0 || coverage >= u16(data, at + 4)) {
                        return -1;
                    }
                    var set = at + u16(data, at + 6 + 2 * coverage);
                    if (u16(data, set) == 0) {
                        return -1;
                    }
                    replace(index, u16(data, set + 2), 0, false, false);
                    return index + 1;
                }
                case 4 -> {
                    return ligature(at, index);
                }
                case 5, 6 -> {
                    return contextual(type == 6, at, index);
                }
                case 8 -> {
                    // reverse chained substitutions are not reached through contexts
                    return nesting > 0 ? -1 : reverseChain(at, index);
                }
                default -> {
                    return -1;
                }
            }
        }

        /**
         * Replaces a glyph and updates its properties as a substitution does.
         *
         * @param classGuess the class to give without {@code GDEF} glyph classes, 0 to keep it
         * @param ligature whether a ligature substitution formed it
         * @param component whether a multiple substitution formed it
         */
        private void replace(int index, int glyph, int classGuess, boolean ligature, boolean component)
                throws MediaException.Malformed {
            var props = buffer.props[index] | ShapeBuffer.SUBSTITUTED;
            if (ligature) {
                props |= ShapeBuffer.LIGATED;
                props &= ~ShapeBuffer.MULTIPLIED;
            }
            if (component) {
                props |= ShapeBuffer.MULTIPLIED;
            }
            if (glyphClassDef >= 0) {
                props = props & ShapeBuffer.PRESERVE | glyphProps(glyph);
            } else if (classGuess != 0) {
                props = props & ShapeBuffer.PRESERVE | classGuess;
            }
            buffer.props[index] = props;
            buffer.glyphs[index] = glyph;
        }

        private int ligature(int at, int index) throws MediaException.Malformed {
            var coverage = coverageIndex(at + u16(data, at + 2), buffer.glyphs[index]);
            if (coverage < 0 || coverage >= u16(data, at + 4)) {
                return -1;
            }
            var set = at + u16(data, at + 6 + 2 * coverage);
            var count = u16(data, set);
            for (var ligatureIndex = 0; ligatureIndex < count; ligatureIndex++) {
                var ligature = set + u16(data, set + 2 + 2 * ligatureIndex);
                var components = u16(data, ligature + 2);
                if (components == 0) {
                    continue;
                }
                var values = ligature + 4;
                var positions = matchInput(index, components, (step, glyph) -> u16(data, values + 2 * (step - 1))
                        == glyph);
                if (positions == null) {
                    continue;
                }
                if (components == 1) {
                    // a ligature of one glyph is a single substitution
                    replace(index, u16(data, ligature), 0, false, false);
                    return index + 1;
                }
                return ligate(positions, u16(data, ligature));
            }
            return -1;
        }

        /**
         * Matches the input sequence of a rule from a glyph: the glyph itself and the next unskipped
         * glyphs, which must pass a test and keep the ligature components consistent.
         *
         * @param index the first glyph, already tested
         * @param count the number of glyphs, including the first
         * @param test the test of the glyph at each step after the first
         * @return the positions of the matched glyphs, or {@code null}
         */
        private int[] matchInput(int index, int count, StepTest test) throws MediaException.Malformed {
            if (count > MAX_CONTEXT) {
                return null;
            }
            var positions = new int[count];
            positions[0] = index;
            var matcher = inputMatcher(index);
            var firstId = buffer.ligatureId(index);
            var firstComponent = buffer.ligatureComponent(index);
            var ligatureBase = 0;
            var at = index;
            for (var step = 1; step < count; step++) {
                var current = step;
                at = next(at, matcher, glyph -> test.test(current, glyph));
                if (at < 0) {
                    return null;
                }
                positions[step] = at;
                var id = buffer.ligatureId(at);
                var component = buffer.ligatureComponent(at);
                if (firstId != 0 && firstComponent != 0) {
                    if (firstId != id || firstComponent != component) {
                        if (ligatureBase == 0) {
                            var found = -1;
                            for (var back = index - 1; back >= 0 && buffer.ligatureId(back) == firstId; back--) {
                                if (buffer.ligatureComponent(back) == 0) {
                                    found = back;
                                    break;
                                }
                            }
                            ligatureBase = found >= 0 && skip(found, matcher) == SKIP_YES ? 2 : 1;
                        }
                        if (ligatureBase == 1) {
                            return null;
                        }
                    }
                } else if (id != 0 && component != 0 && id != firstId) {
                    return null;
                }
            }
            return positions;
        }

        /**
         * Forms a ligature from matched glyphs, as HarfBuzz's {@code ligate_input} does.
         *
         * @return the position after the ligature's last component
         */
        private int ligate(int[] positions, int ligatureGlyph) throws MediaException.Malformed {
            var count = positions.length;
            var first = positions[0];
            var end = positions[count - 1] + 1;
            var totalComponents = buffer.componentCount(first);
            for (var step = 1; step < count; step++) {
                totalComponents += buffer.componentsInLigation(positions[step]);
            }
            buffer.mergeClusters(first, end);
            var baseLigature = (buffer.props[first] & ShapeBuffer.BASE_GLYPH) != 0;
            var markLigature = buffer.isMark(first);
            for (var step = 1; step < count; step++) {
                if (!buffer.isMark(positions[step])) {
                    baseLigature = false;
                    markLigature = false;
                    break;
                }
            }
            var isLigature = !baseLigature && !markLigature;
            var klass = isLigature ? ShapeBuffer.LIGATURE : 0;
            var id = isLigature ? buffer.allocateLigature() : 0;
            var lastId = buffer.ligatureId(first);
            var lastComponents = buffer.componentCount(first);
            var componentsSoFar = lastComponents;
            if (isLigature) {
                buffer.ligatures[first] = id << 5 | ShapeBuffer.LIGATURE_BASE | totalComponents & 0x0F;
                if (buffer.generalCategories[first] == Character.NON_SPACING_MARK) {
                    buffer.generalCategories[first] = Character.OTHER_LETTER;
                }
            }
            replace(first, ligatureGlyph, klass, true, false);
            // walk the glyphs between the components, renumbering the marks among them, and delete the
            // components after the first
            var at = first + 1;
            var removed = 0;
            for (var step = 1; step < count; step++) {
                var target = positions[step] - removed;
                while (at < target) {
                    if (isLigature) {
                        var component = buffer.ligatureComponent(at);
                        if (component == 0) {
                            component = lastComponents;
                        }
                        var newComponent = componentsSoFar - lastComponents + Math.min(component, lastComponents);
                        buffer.ligatures[at] = id << 5 | newComponent & 0x0F;
                    }
                    at++;
                }
                lastId = buffer.ligatureId(at);
                lastComponents = buffer.componentsInLigation(at);
                componentsSoFar += lastComponents;
                buffer.remove(at);
                removed++;
            }
            if (!markLigature && lastId != 0) {
                for (var later = at; later < buffer.length; later++) {
                    if (buffer.ligatureId(later) != lastId) {
                        break;
                    }
                    var component = buffer.ligatureComponent(later);
                    if (component == 0) {
                        break;
                    }
                    var newComponent = componentsSoFar - lastComponents + Math.min(component, lastComponents);
                    buffer.ligatures[later] = id << 5 | newComponent & 0x0F;
                }
            }
            return at;
        }

        private int reverseChain(int at, int index) throws MediaException.Malformed {
            var coverage = coverageIndex(at + u16(data, at + 2), buffer.glyphs[index]);
            if (coverage < 0) {
                return -1;
            }
            var matcher = contextMatcher(index);
            var backtrack = u16(data, at + 4);
            var position = index;
            for (var step = 0; step < backtrack; step++) {
                var table = at + u16(data, at + 6 + 2 * step);
                position = previous(position, matcher, glyph -> coverageIndex(table, glyph) >= 0);
                if (position < 0) {
                    return -1;
                }
            }
            var lookahead = at + 6 + 2 * backtrack;
            var lookaheadCount = u16(data, lookahead);
            position = index;
            for (var step = 0; step < lookaheadCount; step++) {
                var table = at + u16(data, lookahead + 2 + 2 * step);
                position = next(position, matcher, glyph -> coverageIndex(table, glyph) >= 0);
                if (position < 0) {
                    return -1;
                }
            }
            var substitutes = lookahead + 2 + 2 * lookaheadCount;
            if (coverage >= u16(data, substitutes)) {
                return -1;
            }
            replace(index, u16(data, substitutes + 2 + 2 * coverage), 0, false, false);
            return index + 1;
        }

        // ---- contexts ----

        /**
         * Applies a contextual or chained contextual lookup at a glyph.
         *
         * @return the position after the match, -1 when the lookup did not apply
         */
        private int contextual(boolean chained, int at, int index) throws MediaException.Malformed,
                MediaException.LimitExceeded {
            var format = u16(data, at);
            var glyph = buffer.glyphs[index];
            if (format == 1 || format == 2) {
                var coverage = coverageIndex(at + u16(data, at + 2), glyph);
                if (coverage < 0) {
                    return -1;
                }
                var classes = format == 2;
                int backtrackDef = -1, inputDef = -1, lookaheadDef = -1;
                int setCount;
                int sets;
                if (classes && chained) {
                    backtrackDef = offset(at, u16(data, at + 4), Integer.MAX_VALUE);
                    inputDef = offset(at, u16(data, at + 6), Integer.MAX_VALUE);
                    lookaheadDef = offset(at, u16(data, at + 8), Integer.MAX_VALUE);
                    setCount = u16(data, at + 10);
                    sets = at + 12;
                } else if (classes) {
                    inputDef = offset(at, u16(data, at + 4), Integer.MAX_VALUE);
                    setCount = u16(data, at + 6);
                    sets = at + 8;
                } else {
                    setCount = u16(data, at + 4);
                    sets = at + 6;
                }
                var key = classes ? classOf(inputDef, glyph) : coverage;
                if (key >= setCount) {
                    return -1;
                }
                var setOffset = u16(data, sets + 2 * key);
                if (setOffset == 0) {
                    return -1;
                }
                var set = at + setOffset;
                var rules = u16(data, set);
                for (var rule = 0; rule < rules; rule++) {
                    var r = set + u16(data, set + 2 + 2 * rule);
                    var result = applyRule(chained, r, index, classes, backtrackDef, inputDef, lookaheadDef);
                    if (result >= 0) {
                        return result;
                    }
                }
                return -1;
            }
            if (format != 3) {
                return -1;
            }
            int backtrack = 0, backtrackAt = 0, inputAt, inputCount, lookahead = 0, lookaheadAt = 0, records,
                    recordCount;
            if (chained) {
                backtrack = u16(data, at + 2);
                backtrackAt = at + 4;
                inputAt = backtrackAt + 2 * backtrack;
                inputCount = u16(data, inputAt);
                inputAt += 2;
                lookaheadAt = inputAt + 2 * inputCount;
                lookahead = u16(data, lookaheadAt);
                lookaheadAt += 2;
                records = lookaheadAt + 2 * lookahead;
                recordCount = u16(data, records);
                records += 2;
            } else {
                inputCount = u16(data, at + 2);
                recordCount = u16(data, at + 4);
                inputAt = at + 6;
                records = inputAt + 2 * inputCount;
            }
            if (inputCount == 0 || coverageIndex(at + u16(data, inputAt), glyph) < 0) {
                return -1;
            }
            var inputs = inputAt;
            var positions = matchInput(index, inputCount, (step, candidate) ->
                    coverageIndex(at + u16(data, inputs + 2 * step), candidate) >= 0);
            if (positions == null) {
                return -1;
            }
            var matcher = contextMatcher(index);
            var position = index;
            for (var step = 0; step < backtrack; step++) {
                var table = at + u16(data, backtrackAt + 2 * step);
                position = previous(position, matcher, candidate -> coverageIndex(table, candidate) >= 0);
                if (position < 0) {
                    return -1;
                }
            }
            position = positions[positions.length - 1];
            for (var step = 0; step < lookahead; step++) {
                var table = at + u16(data, lookaheadAt + 2 * step);
                position = next(position, matcher, candidate -> coverageIndex(table, candidate) >= 0);
                if (position < 0) {
                    return -1;
                }
            }
            return applyRecords(positions, records, recordCount);
        }

        /**
         * Matches and applies one rule of a format 1 or 2 contextual subtable.
         *
         * @return the position after the match, -1 when the rule does not match
         */
        private int applyRule(boolean chained, int rule, int index, boolean classes, int backtrackDef, int inputDef,
                              int lookaheadDef) throws MediaException.Malformed, MediaException.LimitExceeded {
            var position = rule;
            var backtrack = 0;
            var backtrackAt = 0;
            if (chained) {
                backtrack = u16(data, position);
                backtrackAt = position + 2;
                position += 2 + 2 * backtrack;
            }
            var inputCount = u16(data, position);
            if (inputCount == 0) {
                return -1;
            }
            int inputValues;
            int recordCount;
            int records;
            var lookahead = 0;
            var lookaheadAt = 0;
            if (chained) {
                inputValues = position + 2;
                lookaheadAt = inputValues + 2 * (inputCount - 1);
                lookahead = u16(data, lookaheadAt);
                lookaheadAt += 2;
                records = lookaheadAt + 2 * lookahead;
                recordCount = u16(data, records);
                records += 2;
            } else {
                recordCount = u16(data, position + 2);
                inputValues = position + 4;
                records = inputValues + 2 * (inputCount - 1);
            }
            var values = inputValues;
            var positions = matchInput(index, inputCount, (step, glyph) ->
                    matches(glyph, u16(data, values + 2 * (step - 1)), classes, inputDef));
            if (positions == null) {
                return -1;
            }
            var matcher = contextMatcher(index);
            var at = index;
            for (var step = 0; step < backtrack; step++) {
                var value = u16(data, backtrackAt + 2 * step);
                at = previous(at, matcher, glyph -> matches(glyph, value, classes, backtrackDef));
                if (at < 0) {
                    return -1;
                }
            }
            at = positions[positions.length - 1];
            for (var step = 0; step < lookahead; step++) {
                var value = u16(data, lookaheadAt + 2 * step);
                at = next(at, matcher, glyph -> matches(glyph, value, classes, lookaheadDef));
                if (at < 0) {
                    return -1;
                }
            }
            return applyRecords(positions, records, recordCount);
        }

        private boolean matches(int glyph, int value, boolean classes, int classDef) throws MediaException.Malformed {
            return classes ? classOf(classDef, glyph) == value : glyph == value;
        }

        /**
         * Applies the nested lookups of a matched rule, as HarfBuzz's {@code apply_lookup} does.
         *
         * @return the position after the match
         */
        private int applyRecords(int[] matched, int records, int recordCount)
                throws MediaException.Malformed, MediaException.LimitExceeded {
            var positions = Arrays.copyOf(matched, Math.max(matched.length, 8));
            var count = matched.length;
            var end = matched[matched.length - 1] + 1;
            for (var record = 0; record < recordCount; record++) {
                var sequenceIndex = u16(data, records + 4 * record);
                var lookupIndex = u16(data, records + 4 * record + 2);
                if (sequenceIndex >= count) {
                    continue;
                }
                var originalLength = buffer.length;
                var position = positions[sequenceIndex];
                if (position >= originalLength || nesting >= MAX_NESTING) {
                    continue;
                }
                var target = table == 0 ? gsub.lookup(lookupIndex) : gpos.lookup(lookupIndex);
                if (target == null) {
                    continue;
                }
                spend();
                var savedProps = lookupProps;
                lookupProps = target.props();
                nesting++;
                var applied = table == 0 ? substituteAt(target, position) >= 0 : positionAt(target, position) >= 0;
                nesting--;
                lookupProps = savedProps;
                if (!applied) {
                    continue;
                }
                var delta = buffer.length - originalLength;
                if (delta == 0) {
                    continue;
                }
                end += delta;
                if (end < position) {
                    delta += position - end;
                    end = position;
                }
                var next = sequenceIndex + 1;
                if (delta > 0) {
                    if (delta + count > MAX_CONTEXT) {
                        break;
                    }
                    if (count + delta > positions.length) {
                        positions = Arrays.copyOf(positions, count + delta);
                    }
                } else {
                    delta = Math.max(delta, next - count);
                    next -= delta;
                }
                System.arraycopy(positions, next, positions, next + delta, count - next);
                next += delta;
                count += delta;
                for (var fill = sequenceIndex + 1; fill < next; fill++) {
                    positions[fill] = positions[fill - 1] + 1;
                }
                for (; next < count; next++) {
                    positions[next] += delta;
                }
            }
            return end;
        }

        // ---- positioning ----

        /**
         * Applies a positioning lookup at a glyph.
         *
         * @return the position to continue at, -1 when the lookup did not apply
         */
        private int positionAt(Lookup info, int index) throws MediaException.Malformed, MediaException.LimitExceeded {
            for (var subtable : info.subtables()) {
                var type = info.type();
                var at = subtable;
                if (type == 9) {
                    type = u16(data, at + 2);
                    at = at + u32(data, at + 4);
                    checkOffset(at);
                }
                var result = position(type, at, index);
                if (result >= 0) {
                    return result;
                }
            }
            return -1;
        }

        private int position(int type, int at, int index) throws MediaException.Malformed,
                MediaException.LimitExceeded {
            var glyph = buffer.glyphs[index];
            switch (type) {
                case 1 -> {
                    var format = u16(data, at);
                    var coverage = coverageIndex(at + u16(data, at + 2), glyph);
                    if (coverage < 0) {
                        return -1;
                    }
                    var valueFormat = u16(data, at + 4);
                    if (format == 2 && coverage >= u16(data, at + 6)) {
                        return -1;
                    }
                    if (format != 1 && format != 2) {
                        return -1;
                    }
                    var value = format == 1 ? at + 6 : at + 8 + coverage * valueSize(valueFormat);
                    applyValue(value, valueFormat, index);
                    return index + 1;
                }
                case 2 -> {
                    return pair(at, index);
                }
                case 3 -> {
                    return cursive(at, index);
                }
                case 4 -> {
                    return markToBase(at, index);
                }
                case 5 -> {
                    return markToLigature(at, index);
                }
                case 6 -> {
                    return markToMark(at, index);
                }
                case 7, 8 -> {
                    return contextual(type == 8, at, index);
                }
                default -> {
                    return -1;
                }
            }
        }

        private int pair(int at, int index) throws MediaException.Malformed {
            var coverage = coverageIndex(at + u16(data, at + 2), buffer.glyphs[index]);
            if (coverage < 0) {
                return -1;
            }
            var next = next(index, inputMatcher(index), null);
            if (next < 0) {
                return -1;
            }
            var format = u16(data, at);
            var format1 = u16(data, at + 4);
            var format2 = u16(data, at + 6);
            var size1 = valueSize(format1);
            var size2 = valueSize(format2);
            var second = buffer.glyphs[next];
            if (format == 1) {
                if (coverage >= u16(data, at + 8)) {
                    return -1;
                }
                var set = at + u16(data, at + 10 + 2 * coverage);
                var count = u16(data, set);
                var record = 2 + size1 + size2;
                var low = 0;
                var high = count - 1;
                while (low <= high) {
                    var middle = (low + high) >>> 1;
                    var r = set + 2 + record * middle;
                    var candidate = u16(data, r);
                    if (candidate < second) {
                        low = middle + 1;
                    } else if (candidate > second) {
                        high = middle - 1;
                    } else {
                        applyValue(r + 2, format1, index);
                        applyValue(r + 2 + size1, format2, next);
                        return format2 != 0 ? next + 1 : next;
                    }
                }
                return -1;
            }
            if (format != 2) {
                return -1;
            }
            var class1 = classOf(at + u16(data, at + 8), buffer.glyphs[index]);
            var class2 = classOf(at + u16(data, at + 10), second);
            var count1 = u16(data, at + 12);
            var count2 = u16(data, at + 14);
            if (class1 >= count1 || class2 >= count2) {
                return -1;
            }
            var record = at + 16 + (class1 * count2 + class2) * (size1 + size2);
            applyValue(record, format1, index);
            applyValue(record + size1, format2, next);
            return format2 != 0 ? next + 1 : next;
        }

        private int cursive(int at, int index) throws MediaException.Malformed {
            var coverageAt = at + u16(data, at + 2);
            var count = u16(data, at + 4);
            var current = coverageIndex(coverageAt, buffer.glyphs[index]);
            if (current < 0 || current >= count) {
                return -1;
            }
            var entryOffset = u16(data, at + 6 + 4 * current);
            if (entryOffset == 0) {
                return -1;
            }
            var previous = previous(index, inputMatcher(index), null);
            if (previous < 0) {
                return -1;
            }
            var before = coverageIndex(coverageAt, buffer.glyphs[previous]);
            if (before < 0 || before >= count) {
                return -1;
            }
            var exitOffset = u16(data, at + 6 + 4 * before + 2);
            if (exitOffset == 0) {
                return -1;
            }
            var entry = anchor(at + entryOffset);
            var exit = anchor(at + exitOffset);
            var i = previous;
            var j = index;
            if (!rightToLeft) {
                buffer.xAdvances[i] = exit[0] + buffer.xOffsets[i];
                var d = entry[0] + buffer.xOffsets[j];
                buffer.xAdvances[j] -= d;
                buffer.xOffsets[j] -= d;
            } else {
                var d = exit[0] + buffer.xOffsets[i];
                buffer.xAdvances[i] -= d;
                buffer.xOffsets[i] -= d;
                buffer.xAdvances[j] = entry[0] + buffer.xOffsets[j];
            }
            var child = i;
            var parent = j;
            var yOffset = entry[1] - exit[1];
            if ((lookupProps & RIGHT_TO_LEFT) == 0) {
                child = j;
                parent = i;
                yOffset = -yOffset;
            }
            reverseCursiveMinorOffset(child, parent);
            buffer.attachTypes[child] = ShapeBuffer.ATTACH_CURSIVE;
            buffer.attachChains[child] = parent - child;
            buffer.yOffsets[child] = yOffset;
            if (buffer.attachChains[parent] == -buffer.attachChains[child]) {
                buffer.attachChains[parent] = 0;
                buffer.yOffsets[parent] = 0;
            }
            return index + 1;
        }

        /**
         * Reverses the cursive chain a glyph was attached by before it attaches to a new parent.
         */
        private void reverseCursiveMinorOffset(int index, int newParent) {
            var chain = buffer.attachChains[index];
            var type = buffer.attachTypes[index];
            if (chain == 0 || type != ShapeBuffer.ATTACH_CURSIVE) {
                return;
            }
            buffer.attachChains[index] = 0;
            var parent = index + chain;
            if (parent == newParent || parent < 0 || parent >= buffer.length) {
                return;
            }
            reverseCursiveMinorOffset(parent, newParent);
            buffer.attachChains[parent] = -chain;
            buffer.attachTypes[parent] = type;
            buffer.yOffsets[parent] = -buffer.yOffsets[index];
        }

        /**
         * Finds the glyph a mark attaches to: the closest earlier glyph that is not a mark.
         */
        private int findBase(int index, boolean firstOfMultiple, int baseCoverage) throws MediaException.Malformed {
            var matcher = inputMatcher(index).withProps(0x08);
            for (var at = index - 1; at >= 0; at--) {
                var result = match(at, matcher, null);
                if (result == 0 && firstOfMultiple && !acceptBase(at)
                        && coverageIndex(baseCoverage, buffer.glyphs[at]) < 0) {
                    result = 2;
                }
                if (result == 0) {
                    return at;
                }
            }
            return -1;
        }

        /**
         * {@return whether a glyph may take marks: not a later piece of a multiple substitution}
         */
        private boolean acceptBase(int index) {
            return !buffer.isMultiplied(index) || buffer.ligatureComponent(index) == 0 || index == 0
                    || buffer.isMark(index - 1) || !buffer.isMultiplied(index - 1)
                    || buffer.ligatureId(index) != buffer.ligatureId(index - 1)
                    || buffer.ligatureComponent(index) != buffer.ligatureComponent(index - 1) + 1;
        }

        private int markToBase(int at, int index) throws MediaException.Malformed {
            var markIndex = coverageIndex(at + u16(data, at + 2), buffer.glyphs[index]);
            if (markIndex < 0) {
                return -1;
            }
            var baseCoverage = at + u16(data, at + 4);
            var base = findBase(index, true, baseCoverage);
            if (base < 0) {
                return -1;
            }
            var baseIndex = coverageIndex(baseCoverage, buffer.glyphs[base]);
            if (baseIndex < 0) {
                return -1;
            }
            return attachMark(at, markIndex, baseIndex, at + u16(data, at + 10), base, index, -1);
        }

        private int markToLigature(int at, int index) throws MediaException.Malformed {
            var markIndex = coverageIndex(at + u16(data, at + 2), buffer.glyphs[index]);
            if (markIndex < 0) {
                return -1;
            }
            var base = findBase(index, false, 0);
            if (base < 0) {
                return -1;
            }
            var ligatureIndex = coverageIndex(at + u16(data, at + 4), buffer.glyphs[base]);
            if (ligatureIndex < 0) {
                return -1;
            }
            var ligatures = at + u16(data, at + 10);
            if (ligatureIndex >= u16(data, ligatures)) {
                return -1;
            }
            var attachment = ligatures + u16(data, ligatures + 2 + 2 * ligatureIndex);
            var components = u16(data, attachment);
            if (components == 0) {
                return -1;
            }
            var ligatureId = buffer.ligatureId(base);
            var markId = buffer.ligatureId(index);
            var markComponent = buffer.ligatureComponent(index);
            var component = ligatureId != 0 && ligatureId == markId && markComponent > 0
                    ? Math.min(components, markComponent) - 1 : components - 1;
            return attachMark(at, markIndex, component, attachment, base, index, 0);
        }

        private int markToMark(int at, int index) throws MediaException.Malformed {
            var markIndex = coverageIndex(at + u16(data, at + 2), buffer.glyphs[index]);
            if (markIndex < 0) {
                return -1;
            }
            var matcher = inputMatcher(index).withProps(lookupProps & ~IGNORE_FLAGS);
            var previous = previous(index, matcher, null);
            if (previous < 0 || !buffer.isMark(previous)) {
                return -1;
            }
            var id1 = buffer.ligatureId(index);
            var id2 = buffer.ligatureId(previous);
            var component1 = buffer.ligatureComponent(index);
            var component2 = buffer.ligatureComponent(previous);
            var good = id1 == id2 ? id1 == 0 || component1 == component2
                    : id1 > 0 && component1 == 0 || id2 > 0 && component2 == 0;
            if (!good) {
                return -1;
            }
            var baseIndex = coverageIndex(at + u16(data, at + 4), buffer.glyphs[previous]);
            if (baseIndex < 0) {
                return -1;
            }
            return attachMark(at, markIndex, baseIndex, at + u16(data, at + 10), previous, index, -1);
        }

        /**
         * Attaches a mark by its mark record and the anchor of a base, ligature component or mark.
         *
         * @param at the subtable
         * @param markIndex the mark's coverage index
         * @param row the base's coverage index or the ligature component
         * @param anchors the base array, or the ligature's component records
         * @param base the glyph attached to
         * @param mark the glyph that attaches
         * @param kind -1 for a base or mark array, 0 for a ligature attachment
         * @return the position after the mark, -1 when it does not attach
         */
        private int attachMark(int at, int markIndex, int row, int anchors, int base, int mark, int kind)
                throws MediaException.Malformed {
            var classCount = u16(data, at + 6);
            var marks = at + u16(data, at + 8);
            if (markIndex >= u16(data, marks) || kind < 0 && row >= u16(data, anchors)) {
                return -1;
            }
            var markRecord = marks + 2 + 4 * markIndex;
            var markClass = u16(data, markRecord);
            if (markClass >= classCount) {
                return -1;
            }
            var markAnchor = anchor(marks + u16(data, markRecord + 2));
            var anchorOffset = u16(data, anchors + 2 + 2 * (row * classCount + markClass));
            if (anchorOffset == 0) {
                return -1;
            }
            var baseAnchor = anchor(anchors + anchorOffset);
            buffer.xOffsets[mark] = baseAnchor[0] - markAnchor[0];
            buffer.yOffsets[mark] = baseAnchor[1] - markAnchor[1];
            buffer.attachTypes[mark] = ShapeBuffer.ATTACH_MARK;
            buffer.attachChains[mark] = base - mark;
            return mark + 1;
        }

        private double[] anchor(int at) throws MediaException.Malformed {
            return new double[]{s16(data, at + 2), s16(data, at + 4)};
        }

        private void applyValue(int at, int format, int index) throws MediaException.Malformed {
            var position = at;
            if ((format & 1) != 0) {
                buffer.xOffsets[index] += s16(data, position);
                position += 2;
            }
            if ((format & 2) != 0) {
                buffer.yOffsets[index] += s16(data, position);
                position += 2;
            }
            if ((format & 4) != 0) {
                buffer.xAdvances[index] += s16(data, position);
                position += 2;
            }
            if ((format & 8) != 0) {
                buffer.yAdvances[index] += s16(data, position);
            }
        }
    }

    /**
     * Tests the glyph at one step of an input sequence.
     */
    @FunctionalInterface
    private interface StepTest {
        boolean test(int step, int glyph) throws MediaException.Malformed;
    }

    private boolean inMarkSet(int set, int glyph) throws MediaException.Malformed {
        if (markGlyphSets < 0 || u16(data, markGlyphSets) != 1 || set >= u16(data, markGlyphSets + 2)) {
            return false;
        }
        var coverage = markGlyphSets + u32(data, markGlyphSets + 4 + 4 * set);
        checkOffset(coverage);
        return coverageIndex(coverage, glyph) >= 0;
    }

    /**
     * {@return the size of a value record}
     *
     * @param format its value format
     */
    private static int valueSize(int format) {
        return 2 * Integer.bitCount(format & 0xFF);
    }

    /**
     * Returns the index of a glyph in a coverage table.
     *
     * @param at the coverage table
     * @param glyph the glyph index looked up
     * @return the coverage index, or {@code -1}
     */
    private int coverageIndex(int at, int glyph) throws MediaException.Malformed {
        var format = u16(data, at);
        var count = u16(data, at + 2);
        if (format == 1) {
            var low = 0;
            var high = count - 1;
            while (low <= high) {
                var middle = (low + high) >>> 1;
                var value = u16(data, at + 4 + 2 * middle);
                if (value < glyph) {
                    low = middle + 1;
                } else if (value > glyph) {
                    high = middle - 1;
                } else {
                    return middle;
                }
            }
            return -1;
        }
        if (format == 2) {
            var low = 0;
            var high = count - 1;
            while (low <= high) {
                var middle = (low + high) >>> 1;
                var record = at + 4 + 6 * middle;
                var start = u16(data, record);
                var end = u16(data, record + 2);
                if (end < glyph) {
                    low = middle + 1;
                } else if (start > glyph) {
                    high = middle - 1;
                } else {
                    return u16(data, record + 4) + glyph - start;
                }
            }
        }
        return -1;
    }

    /**
     * Returns the class of a glyph in a class definition table.
     *
     * @param at the table, or {@code -1} for none
     * @param glyph the glyph index looked up
     * @return the class, 0 when the glyph is not listed
     */
    private int classOf(int at, int glyph) throws MediaException.Malformed {
        if (at < 0) {
            return 0;
        }
        var format = u16(data, at);
        if (format == 1) {
            var start = u16(data, at + 2);
            var count = u16(data, at + 4);
            var index = glyph - start;
            return index >= 0 && index < count ? u16(data, at + 6 + 2 * index) : 0;
        }
        if (format == 2) {
            var count = u16(data, at + 2);
            var low = 0;
            var high = count - 1;
            while (low <= high) {
                var middle = (low + high) >>> 1;
                var record = at + 4 + 6 * middle;
                var start = u16(data, record);
                var end = u16(data, record + 2);
                if (end < glyph) {
                    low = middle + 1;
                } else if (start > glyph) {
                    high = middle - 1;
                } else {
                    return u16(data, record + 4);
                }
            }
        }
        return 0;
    }

    private void checkOffset(int at) throws MediaException.Malformed {
        if (at < 0 || at >= data.length) {
            throw new MediaException.Malformed("a layout table offset lies past the end of the font");
        }
    }

    /**
     * A lookup: its type, flags, mark filtering set and subtable offsets.
     */
    private record Lookup(int type, int flag, int markSet, int[] subtables) {
        int extensionType(byte[] data) throws MediaException.Malformed {
            return subtables.length == 0 ? 0 : u16(data, subtables[0] + 2);
        }

        /**
         * {@return the lookup flags with the mark filtering set in the high 16 bits}
         */
        int props() {
            return flag & 0xFFFF | (markSet < 0 ? 0 : markSet << 16);
        }
    }

    /**
     * The common part of {@code GSUB} and {@code GPOS}: the script, feature and lookup lists.
     */
    private static final class Table {
        private final byte[] data;
        private final int scripts;
        private final int features;
        private final int lookups;
        private final Lookup[] cache;

        private Table(byte[] data, int scripts, int features, int lookups) throws MediaException.Malformed {
            this.data = data;
            this.scripts = scripts;
            this.features = features;
            this.lookups = lookups;
            this.cache = new Lookup[lookups < 0 ? 0 : u16(data, lookups)];
        }

        static Table of(byte[] data, int[] location) throws MediaException.Malformed {
            if (location[0] < 0 || location[1] < 10) {
                return null;
            }
            var base = location[0];
            var end = base + location[1];
            var major = u16(data, base);
            if (major != 1) {
                return null;
            }
            var scripts = offset(base, u16(data, base + 4), end);
            var features = offset(base, u16(data, base + 6), end);
            var lookups = offset(base, u16(data, base + 8), end);
            if (scripts < 0 || features < 0 || lookups < 0) {
                return null;
            }
            return new Table(data, scripts, features, lookups);
        }

        /**
         * Finds the default language system of a script.
         *
         * @param tag the script tag
         * @return the offset of the language system table, -1 when the script has none, or
         * {@link Integer#MIN_VALUE} when the table lacks the script
         */
        int languageSystem(String tag) throws MediaException.Malformed {
            var count = u16(data, scripts);
            var value = tagValue(tag);
            for (var index = 0; index < count; index++) {
                var record = scripts + 2 + 6 * index;
                if (u32(data, record) == value) {
                    var script = scripts + u16(data, record + 4);
                    var defaultOffset = u16(data, script);
                    if (defaultOffset != 0) {
                        return script + defaultOffset;
                    }
                    var languages = u16(data, script + 2);
                    for (var language = 0; language < languages; language++) {
                        var languageRecord = script + 4 + 6 * language;
                        if (u32(data, languageRecord) == tagValue("dflt")) {
                            return script + u16(data, languageRecord + 4);
                        }
                    }
                    return -1;
                }
            }
            return Integer.MIN_VALUE;
        }

        int featureCount() throws MediaException.Malformed {
            return u16(data, features);
        }

        String featureTag(int feature) throws MediaException.Malformed {
            return tagName(u32(data, features + 2 + 6 * feature));
        }

        int[] featureLookups(int feature) throws MediaException.Malformed {
            var at = features + u16(data, features + 2 + 6 * feature + 4);
            var count = u16(data, at + 2);
            var result = new int[count];
            var length = 0;
            for (var index = 0; index < count; index++) {
                var lookup = u16(data, at + 4 + 2 * index);
                if (lookup < cache.length) {
                    result[length++] = lookup;
                }
            }
            return Arrays.copyOf(result, length);
        }

        /**
         * Returns a lookup of the lookup list.
         *
         * @param index the lookup index
         * @return the lookup, or {@code null} when the list has no such lookup
         */
        Lookup lookup(int index) throws MediaException.Malformed {
            if (index >= cache.length) {
                return null;
            }
            var cached = cache[index];
            if (cached != null) {
                return cached;
            }
            var at = lookups + u16(data, lookups + 2 + 2 * index);
            var type = u16(data, at);
            var flag = u16(data, at + 2);
            var count = u16(data, at + 4);
            var subtables = new int[count];
            for (var subtable = 0; subtable < count; subtable++) {
                subtables[subtable] = at + u16(data, at + 6 + 2 * subtable);
            }
            var markSet = (flag & USE_MARK_FILTERING_SET) != 0 ? u16(data, at + 6 + 2 * count) : -1;
            var lookup = new Lookup(type, flag, markSet, subtables);
            cache[index] = lookup;
            return lookup;
        }
    }

    static int tagValue(String tag) {
        return tag.charAt(0) << 24 | tag.charAt(1) << 16 | tag.charAt(2) << 8 | tag.charAt(3);
    }

    private static String tagName(int value) {
        return new String(new char[]{(char) (value >>> 24), (char) (value >>> 16 & 0xFF), (char) (value >>> 8 & 0xFF),
                (char) (value & 0xFF)});
    }

    private static int offset(int base, int value, int end) throws MediaException.Malformed {
        if (value == 0) {
            return -1;
        }
        var at = (long) base + value;
        if (at >= end) {
            throw new MediaException.Malformed("a layout table offset lies outside its table");
        }
        return (int) at;
    }

    private static int u16(byte[] data, int offset) throws MediaException.Malformed {
        if (offset < 0 || offset + 2 > data.length) {
            throw new MediaException.Malformed("a layout table is truncated");
        }
        return (data[offset] & 0xFF) << 8 | data[offset + 1] & 0xFF;
    }

    private static int s16(byte[] data, int offset) throws MediaException.Malformed {
        return (short) u16(data, offset);
    }

    private static int u32(byte[] data, int offset) throws MediaException.Malformed {
        if (offset < 0 || offset + 4 > data.length) {
            throw new MediaException.Malformed("a layout table is truncated");
        }
        return (data[offset] & 0xFF) << 24 | (data[offset + 1] & 0xFF) << 16 | (data[offset + 2] & 0xFF) << 8
                | data[offset + 3] & 0xFF;
    }
}

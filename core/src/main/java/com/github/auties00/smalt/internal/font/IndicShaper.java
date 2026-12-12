/* Ports HarfBuzz 15.0.0 (hb-ot-shaper-indic.cc, hb-ot-shaper-indic-machine.rl). Copyright the HarfBuzz authors
 * (COPYING); "Old MIT" License. Modified for Smalt. */
package com.github.auties00.smalt.internal.font;

import com.github.auties00.smalt.exception.MediaException;
import java.util.Map;

/**
 * Shapes the Indic scripts (Bengali, Devanagari, Gujarati, Gurmukhi, Kannada, Malayalam, Oriya, Tamil and
 * Telugu) as HarfBuzz's Indic shaper does, following Microsoft's script development specifications:
 * syllables are found by the Indic grammar; in each, the base consonant is found (skipping consonants
 * with below-base or post-base forms the font has, and an initial Ra and halant that form a reph),
 * pre-base matras are moved before the consonants, the post-base and below-base consonants are
 * reordered, and the masks of {@code rphf}, {@code half}, {@code blwf}, {@code abvf}, {@code pstf} and
 * {@code pref} are set; the basic features apply one at a time; then the final reordering moves the
 * pre-base matras, the reph and the pre-base reordering consonants to the positions the formed glyphs
 * call for before the presentation features apply.
 */
final class IndicShaper extends ComplexShaper {
    static final IndicShaper INSTANCE = new IndicShaper();

    // the categories
    static final int X = 0;
    static final int C = 1;
    static final int V = 2;
    static final int N = 3;
    static final int H = 4;
    static final int ZWNJ = 5;
    static final int ZWJ = 6;
    static final int M = 7;
    static final int SM = 8;
    static final int A = 9;
    static final int PLACEHOLDER = 10;
    static final int DOTTEDCIRCLE = 11;
    static final int RS = 12;
    static final int MPST = 13;
    static final int REPHA = 14;
    static final int RA = 15;
    static final int CM = 16;
    static final int SYMBOL = 17;
    static final int CS = 18;
    static final int SMPST = 57;

    // the positions
    static final int POS_START = 0;
    static final int POS_RA_TO_BECOME_REPH = 1;
    static final int POS_PRE_M = 2;
    static final int POS_PRE_C = 3;
    static final int POS_BASE_C = 4;
    static final int POS_AFTER_MAIN = 5;
    static final int POS_ABOVE_C = 6;
    static final int POS_BEFORE_SUB = 7;
    static final int POS_BELOW_C = 8;
    static final int POS_AFTER_SUB = 9;
    static final int POS_BEFORE_POST = 10;
    static final int POS_POST_C = 11;
    static final int POS_AFTER_POST = 12;
    static final int POS_SMVD = 13;
    static final int POS_END = 14;

    // the syllable types
    private static final int CONSONANT_SYLLABLE = 0;
    private static final int VOWEL_SYLLABLE = 1;
    private static final int STANDALONE_CLUSTER = 2;
    private static final int SYMBOL_CLUSTER = 3;
    private static final int BROKEN_CLUSTER = 4;
    private static final int NON_INDIC_CLUSTER = 5;

    private static final long CONSONANT_FLAGS = flag(C) | flag(CS) | flag(RA) | flag(CM) | flag(V) | flag(PLACEHOLDER)
            | flag(DOTTEDCIRCLE);
    private static final long JOINER_FLAGS = flag(ZWJ) | flag(ZWNJ);

    private static final String[] BASIC_FEATURES = {"nukt", "akhn", "rphf", "rkrf", "pref", "blwf", "abvf", "half",
            "pstf", "vatu", "cjct"};
    private static final boolean[] BASIC_GLOBAL = {true, true, false, true, false, false, false, false, false, true,
            true};
    private static final String[] OTHER_FEATURES = {"init", "pres", "abvs", "blws", "psts", "haln"};
    private static final boolean[] OTHER_GLOBAL = {false, true, true, true, true, true};

    private static final SyllableMachine MACHINE = new SyllableMachine(Map.ofEntries(Map.entry("X", X),
            Map.entry("C", C), Map.entry("V", V), Map.entry("N", N), Map.entry("H", H), Map.entry("ZWNJ", ZWNJ),
            Map.entry("ZWJ", ZWJ), Map.entry("M", M), Map.entry("SM", SM), Map.entry("A", A), Map.entry("VD", A),
            Map.entry("PLACEHOLDER", PLACEHOLDER), Map.entry("DOTTEDCIRCLE", DOTTEDCIRCLE), Map.entry("RS", RS),
            Map.entry("MPst", MPST), Map.entry("Repha", REPHA), Map.entry("Ra", RA), Map.entry("CM", CM),
            Map.entry("Symbol", SYMBOL), Map.entry("CS", CS), Map.entry("SMPst", SMPST)), new String[][]{
            {"c", "C | Ra"},
            {"n", "((ZWNJ?.RS)? (N.N?)?)"},
            {"z", "ZWJ|ZWNJ"},
            {"reph", "(Ra H | Repha)"},
            {"sm", "SM | SMPst"},
            {"cn", "c.ZWJ?.n?"},
            {"symbol", "Symbol.N?"},
            {"matra_group", "z*.(M | sm? MPst).N?.H?"},
            {"syllable_tail", "(z?.sm.sm?.ZWNJ?)? (A | VD)*"},
            {"halant_group", "(z?.H.(ZWJ.N?)?)"},
            {"final_halant_group", "halant_group | H.ZWNJ"},
            {"medial_group", "CM?"},
            {"halant_or_matra_group", "(final_halant_group | matra_group*)"},
            {"complex_syllable_tail", "(halant_group.cn)* medial_group halant_or_matra_group syllable_tail"},
            {"consonant_syllable", "(Repha|CS)? cn complex_syllable_tail"},
            {"vowel_syllable", "reph? V.n? (ZWJ | complex_syllable_tail)"},
            {"standalone_cluster", "((Repha|CS)? PLACEHOLDER | reph? DOTTEDCIRCLE).n? complex_syllable_tail"},
            {"symbol_cluster", "symbol syllable_tail"},
            {"broken_cluster", "reph? n? complex_syllable_tail"}
    }, new Object[][]{
            {"consonant_syllable", CONSONANT_SYLLABLE},
            {"vowel_syllable", VOWEL_SYLLABLE},
            {"standalone_cluster", STANDALONE_CLUSTER},
            {"symbol_cluster", SYMBOL_CLUSTER},
            {"SMPst", NON_INDIC_CLUSTER},
            {"broken_cluster", BROKEN_CLUSTER},
            {"any", NON_INDIC_CLUSTER}
    });

    /**
     * The per-script configuration: whether an old-spec tag exists, the virama, where the reph goes,
     * how it is formed and where below-base forms apply.
     */
    private record Config(Character.UnicodeScript script, boolean hasOldSpec, int virama, int rephPosition,
                          int rephMode, boolean blwfPostOnly) {
    }

    private static final int REPH_IMPLICIT = 0;
    private static final int REPH_EXPLICIT = 1;
    private static final int REPH_LOG_REPHA = 2;

    private static final Config DEFAULT_CONFIG = new Config(null, false, 0, POS_BEFORE_POST, REPH_IMPLICIT, false);
    private static final Config[] CONFIGS = {
            new Config(Character.UnicodeScript.DEVANAGARI, true, 0x094D, POS_BEFORE_POST, REPH_IMPLICIT, false),
            new Config(Character.UnicodeScript.BENGALI, true, 0x09CD, POS_AFTER_SUB, REPH_IMPLICIT, false),
            new Config(Character.UnicodeScript.GURMUKHI, true, 0x0A4D, POS_BEFORE_SUB, REPH_IMPLICIT, false),
            new Config(Character.UnicodeScript.GUJARATI, true, 0x0ACD, POS_BEFORE_POST, REPH_IMPLICIT, false),
            new Config(Character.UnicodeScript.ORIYA, true, 0x0B4D, POS_AFTER_MAIN, REPH_IMPLICIT, false),
            new Config(Character.UnicodeScript.TAMIL, true, 0x0BCD, POS_AFTER_POST, REPH_IMPLICIT, false),
            new Config(Character.UnicodeScript.TELUGU, true, 0x0C4D, POS_AFTER_POST, REPH_EXPLICIT, true),
            new Config(Character.UnicodeScript.KANNADA, true, 0x0CCD, POS_AFTER_POST, REPH_IMPLICIT, true),
            new Config(Character.UnicodeScript.MALAYALAM, true, 0x0D4D, POS_AFTER_MAIN, REPH_LOG_REPHA, false)
    };

    /**
     * The data of a plan.
     */
    private record Plan(Config config, boolean oldSpec, int viramaGlyph, boolean zeroContext,
                        ShapePlan.LookupMap[] rphf, ShapePlan.LookupMap[] pref, ShapePlan.LookupMap[] blwf,
                        ShapePlan.LookupMap[] pstf, ShapePlan.LookupMap[] vatu, int rphfMask, int prefMask,
                        int blwfMask, int abvfMask, int halfMask, int pstfMask, int initMask) {
    }

    private IndicShaper() {
    }

    private static long flag(int category) {
        return 1L << category;
    }

    @Override
    void collectFeatures(ShapePlan.Builder builder) {
        builder.addGsubPause(IndicShaper::setupSyllables);
        builder.enable("locl", ShapePlan.PER_SYLLABLE);
        builder.enable("ccmp", ShapePlan.PER_SYLLABLE);
        builder.addGsubPause(IndicShaper::initialReordering);
        for (var index = 0; index < BASIC_FEATURES.length; index++) {
            builder.add(BASIC_FEATURES[index], (BASIC_GLOBAL[index] ? ShapePlan.GLOBAL_MANUAL_JOINERS
                    : ShapePlan.MANUAL_JOINERS) | ShapePlan.PER_SYLLABLE);
            builder.addGsubPause(null);
        }
        builder.addGsubPause(IndicShaper::finalReordering);
        for (var index = 0; index < OTHER_FEATURES.length; index++) {
            builder.add(OTHER_FEATURES[index], (OTHER_GLOBAL[index] ? ShapePlan.GLOBAL_MANUAL_JOINERS
                    : ShapePlan.MANUAL_JOINERS) | ShapePlan.PER_SYLLABLE);
        }
    }

    @Override
    void overrideFeatures(ShapePlan.Builder builder) {
        builder.disable("liga");
        builder.addGsubPause(null);
    }

    @Override
    Object planData(ShapePlan plan) throws MediaException.Malformed {
        var config = DEFAULT_CONFIG;
        for (var candidate : CONFIGS) {
            if (candidate.script() == plan.script) {
                config = candidate;
            }
        }
        var chosen = plan.chosenScripts[0];
        var oldSpec = config.hasOldSpec() && (chosen == null || chosen.charAt(3) != '2');
        var zeroContext = !oldSpec && plan.script != Character.UnicodeScript.MALAYALAM;
        var virama = config.virama() == 0 ? 0 : plan.layout.font().glyph(config.virama());
        return new Plan(config, oldSpec, virama, zeroContext, plan.stageLookups("rphf"), plan.stageLookups("pref"),
                plan.stageLookups("blwf"), plan.stageLookups("pstf"), plan.stageLookups("vatu"),
                plan.oneMask("rphf"), plan.oneMask("pref"), plan.oneMask("blwf"), plan.oneMask("abvf"),
                plan.oneMask("half"), plan.oneMask("pstf"), plan.oneMask("init"));
    }

    @Override
    void preprocessText(ShapePlan plan, ShapeBuffer buffer) {
        Syllabic.vowelConstraints(plan, buffer);
    }

    @Override
    int[] decompose(int codePoint) {
        return switch (codePoint) {
            // Devanagari, Bengali and Tamil letters kept whole
            case 0x0931, 0x09DC, 0x09DD, 0x0B94 -> null;
            default -> Normalizer.decompose(codePoint);
        };
    }

    @Override
    int compose(int first, int second) {
        // split matras are not composed back
        if (isMark(first)) {
            return -1;
        }
        if (first == 0x09AF && second == 0x09BC) {
            return 0x09DF;
        }
        return Normalizer.compose(first, second);
    }

    @Override
    void setupMasks(ShapePlan plan, ShapeBuffer buffer) {
        for (var index = 0; index < buffer.length; index++) {
            var type = Syllabic.indicCategories(buffer.codePoints[index]);
            buffer.categories[index] = (byte) (type & 0xFF);
            buffer.positions[index] = (byte) (type >>> 8);
        }
    }

    @Override
    Normalization normalization() {
        return Normalization.COMPOSED_DIACRITICS_NO_SHORT_CIRCUIT;
    }

    @Override
    ZeroMarks zeroMarks() {
        return ZeroMarks.NONE;
    }

    @Override
    boolean fallbackPosition() {
        return false;
    }

    private static boolean isOneOf(ShapeBuffer buffer, int index, long flags) {
        return !buffer.isLigated(index) && (flag(buffer.categories[index]) & flags) != 0;
    }

    private static boolean isConsonant(ShapeBuffer buffer, int index) {
        return isOneOf(buffer, index, CONSONANT_FLAGS);
    }

    private static boolean isJoiner(ShapeBuffer buffer, int index) {
        return isOneOf(buffer, index, JOINER_FLAGS);
    }

    private static boolean isHalant(ShapeBuffer buffer, int index) {
        return isOneOf(buffer, index, flag(H));
    }

    private static void setupSyllables(ShapePlan plan, ShapeBuffer buffer) {
        Syllabic.findSyllables(buffer, MACHINE);
    }

    /**
     * {@return the position a consonant takes from the forms the font has for it with a virama}
     */
    private static int consonantPosition(ShapePlan plan, Plan data, int consonant) throws MediaException.Malformed {
        var layout = plan.layout;
        var virama = data.viramaGlyph();
        int[] before = {virama, consonant};
        int[] after = {consonant, virama};
        var zero = data.zeroContext();
        if (layout.wouldSubstitute(data.blwf(), before, zero) || layout.wouldSubstitute(data.blwf(), after, zero)
                || layout.wouldSubstitute(data.vatu(), before, zero)
                || layout.wouldSubstitute(data.vatu(), after, zero)) {
            return POS_BELOW_C;
        }
        if (layout.wouldSubstitute(data.pstf(), before, zero) || layout.wouldSubstitute(data.pstf(), after, zero)) {
            return POS_POST_C;
        }
        if (layout.wouldSubstitute(data.pref(), before, zero) || layout.wouldSubstitute(data.pref(), after, zero)) {
            return POS_POST_C;
        }
        return POS_BASE_C;
    }

    private static void initialReordering(ShapePlan plan, ShapeBuffer buffer) throws MediaException.Malformed {
        var data = (Plan) plan.data;
        if (data.viramaGlyph() != 0) {
            for (var index = 0; index < buffer.length; index++) {
                if (buffer.positions[index] == POS_BASE_C) {
                    buffer.positions[index] = (byte) consonantPosition(plan, data, buffer.glyphs[index]);
                }
            }
        }
        Syllabic.insertDottedCircles(plan, buffer, BROKEN_CLUSTER, DOTTEDCIRCLE, REPHA, POS_END);
        for (var start = 0; start < buffer.length; ) {
            var end = Syllabic.syllableEnd(buffer, start);
            var type = buffer.syllables[start] & 0x0F;
            if (type == CONSONANT_SYLLABLE || type == VOWEL_SYLLABLE || type == BROKEN_CLUSTER
                    || type == STANDALONE_CLUSTER) {
                reorderConsonantSyllable(plan, data, buffer, start, end);
            }
            start = end;
        }
    }

    private static void reorderConsonantSyllable(ShapePlan plan, Plan data, ShapeBuffer buffer, int start, int end)
            throws MediaException.Malformed {
        var config = data.config();
        var layout = plan.layout;
        var categories = buffer.categories;
        var positions = buffer.positions;
        // for compatibility with legacy usage in Kannada, Ra, halant, ZWJ behaves as Ra, ZWJ, halant
        if (plan.script == Character.UnicodeScript.KANNADA && start + 3 <= end && isOneOf(buffer, start, flag(RA))
                && isOneOf(buffer, start + 1, flag(H)) && isOneOf(buffer, start + 2, flag(ZWJ))) {
            buffer.mergeClusters(start + 1, start + 3);
            buffer.swap(start + 1, start + 2);
        }
        // 1. find the base consonant
        var base = end;
        var hasReph = false;
        var limit = start;
        if (data.rphfMask() != 0 && start + 3 <= end
                && (config.rephMode() == REPH_IMPLICIT && !isJoiner(buffer, start + 2)
                || config.rephMode() == REPH_EXPLICIT && categories[start + 2] == ZWJ)) {
            int[] two = {buffer.glyphs[start], buffer.glyphs[start + 1]};
            int[] three = {buffer.glyphs[start], buffer.glyphs[start + 1],
                    config.rephMode() == REPH_EXPLICIT ? buffer.glyphs[start + 2] : 0};
            if (layout.wouldSubstitute(data.rphf(), two, data.zeroContext())
                    || config.rephMode() == REPH_EXPLICIT && layout.wouldSubstitute(data.rphf(), three,
                    data.zeroContext())) {
                limit += 2;
                while (limit < end && isJoiner(buffer, limit)) {
                    limit++;
                }
                base = start;
                hasReph = true;
            }
        } else if (config.rephMode() == REPH_LOG_REPHA && categories[start] == REPHA) {
            limit += 1;
            while (limit < end && isJoiner(buffer, limit)) {
                limit++;
            }
            base = start;
            hasReph = true;
        }
        var index = end;
        var seenBelow = false;
        do {
            index--;
            if (isConsonant(buffer, index)) {
                if (positions[index] != POS_BELOW_C && (positions[index] != POS_POST_C || seenBelow)) {
                    base = index;
                    break;
                }
                if (positions[index] == POS_BELOW_C) {
                    seenBelow = true;
                }
                base = index;
            } else if (start < index && categories[index] == ZWJ && categories[index - 1] == H) {
                break;
            }
        } while (index > limit);
        if (hasReph && base == start && limit - base <= 2) {
            hasReph = false;
        }
        // reorder the characters
        for (var at = start; at < base; at++) {
            positions[at] = (byte) Math.min(POS_PRE_C, positions[at]);
        }
        if (base < end) {
            positions[base] = POS_BASE_C;
        }
        if (hasReph) {
            positions[start] = POS_RA_TO_BECOME_REPH;
        }
        // old-spec tags move the first post-base halant after the last consonant
        if (data.oldSpec()) {
            var disallowDoubleHalants = plan.script == Character.UnicodeScript.KANNADA;
            for (var at = base + 1; at < end; at++) {
                if (categories[at] == H) {
                    int last;
                    for (last = end - 1; last > at; last--) {
                        if (isConsonant(buffer, last) || disallowDoubleHalants && categories[last] == H) {
                            break;
                        }
                    }
                    if (categories[last] != H && last > at) {
                        buffer.move(at, last);
                    }
                    break;
                }
            }
        }
        // attach the miscellaneous marks to the character before them, so they move with it
        var lastPosition = POS_START;
        for (var at = start; at < end; at++) {
            if ((flag(categories[at]) & (JOINER_FLAGS | flag(N) | flag(RS) | flag(CM) | flag(H))) != 0) {
                positions[at] = (byte) lastPosition;
                if (categories[at] == H && positions[at] == POS_PRE_M) {
                    // the halant does not move with a left matra
                    for (var before = at; before > start; before--) {
                        if (positions[before - 1] != POS_PRE_M) {
                            positions[at] = positions[before - 1];
                            break;
                        }
                    }
                }
            } else if (positions[at] != POS_SMVD) {
                if (categories[at] == MPST && at > start && categories[at - 1] == SM) {
                    positions[at - 1] = positions[at];
                }
                lastPosition = positions[at];
            }
        }
        // post-base consonants own what is before them since the last consonant or matra
        var last = base;
        for (var at = base + 1; at < end; at++) {
            if (isConsonant(buffer, at)) {
                for (var between = last + 1; between < at; between++) {
                    if (positions[between] < POS_SMVD) {
                        positions[between] = positions[at];
                    }
                }
                last = at;
            } else if ((flag(categories[at]) & (flag(M) | flag(MPST))) != 0) {
                last = at;
            }
        }
        // sort by position, keeping the original indices in the syllable bookkeeping
        var syllable = buffer.syllables[start];
        for (var at = start; at < end; at++) {
            buffer.syllables[at] = at - start;
        }
        for (var at = start + 1; at < end; at++) {
            var target = at;
            while (target > start && positions[target - 1] > positions[at]) {
                target--;
            }
            if (target != at) {
                buffer.move(at, target);
            }
        }
        var firstLeftMatra = end;
        var lastLeftMatra = end;
        base = end;
        for (var at = start; at < end; at++) {
            if (positions[at] == POS_BASE_C) {
                base = at;
                break;
            } else if (positions[at] == POS_PRE_M) {
                if (firstLeftMatra == end) {
                    firstLeftMatra = at;
                }
                lastLeftMatra = at;
            }
        }
        if (firstLeftMatra < lastLeftMatra) {
            buffer.reverse(firstLeftMatra, lastLeftMatra + 1);
            var from = firstLeftMatra;
            for (var at = from; at <= lastLeftMatra; at++) {
                if ((flag(categories[at]) & (flag(M) | flag(MPST))) != 0) {
                    buffer.reverse(from, at + 1);
                    from = at + 1;
                }
            }
        }
        if (data.oldSpec() || end - start > 127) {
            buffer.mergeClusters(base, end);
        } else {
            for (var at = base; at < end; at++) {
                if (buffer.syllables[at] != 255) {
                    var min = at;
                    var max = at;
                    var other = start + buffer.syllables[at];
                    while (other != at) {
                        min = Math.min(min, other);
                        max = Math.max(max, other);
                        var next = start + buffer.syllables[other];
                        buffer.syllables[other] = 255;
                        other = next;
                    }
                    buffer.mergeClusters(Math.max(base, min), max + 1);
                }
            }
        }
        for (var at = start; at < end; at++) {
            buffer.syllables[at] = syllable;
        }
        // set up the masks
        for (var at = start; at < end && positions[at] == POS_RA_TO_BECOME_REPH; at++) {
            buffer.masks[at] |= data.rphfMask();
        }
        var mask = data.halfMask();
        if (!data.oldSpec() && !config.blwfPostOnly()) {
            mask |= data.blwfMask();
        }
        for (var at = start; at < base; at++) {
            buffer.masks[at] |= mask;
        }
        mask = data.blwfMask() | data.abvfMask() | data.pstfMask();
        for (var at = base + 1; at < end; at++) {
            buffer.masks[at] |= mask;
        }
        if (data.oldSpec() && plan.script == Character.UnicodeScript.DEVANAGARI) {
            // old-spec eyelash Ra
            for (var at = start; at + 1 < base; at++) {
                if (categories[at] == RA && categories[at + 1] == H
                        && (at + 2 == base || categories[at + 2] != ZWJ)) {
                    buffer.masks[at] |= data.blwfMask();
                    buffer.masks[at + 1] |= data.blwfMask();
                }
            }
        }
        if (data.prefMask() != 0 && base + 2 < end) {
            // find a halant and Ra for pre-base reordering
            for (var at = base + 1; at + 1 < end; at++) {
                int[] glyphs = {buffer.glyphs[at], buffer.glyphs[at + 1]};
                if (layout.wouldSubstitute(data.pref(), glyphs, data.zeroContext())) {
                    buffer.masks[at] |= data.prefMask();
                    buffer.masks[at + 1] |= data.prefMask();
                    break;
                }
            }
        }
        // a zero width non-joiner disables the half form before it
        for (var at = start + 1; at < end; at++) {
            if (isJoiner(buffer, at)) {
                var nonJoiner = categories[at] == ZWNJ;
                var before = at;
                do {
                    before--;
                    if (nonJoiner) {
                        buffer.masks[before] &= ~data.halfMask();
                    }
                } while (before > start && !isConsonant(buffer, before));
            }
        }
    }

    private static void finalReordering(ShapePlan plan, ShapeBuffer buffer) {
        if (buffer.length == 0) {
            return;
        }
        var data = (Plan) plan.data;
        for (var start = 0; start < buffer.length; ) {
            var end = Syllabic.syllableEnd(buffer, start);
            finalReorderSyllable(plan, data, buffer, start, end);
            start = end;
        }
    }

    private static void finalReorderSyllable(ShapePlan plan, Plan data, ShapeBuffer buffer, int start, int end) {
        var categories = buffer.categories;
        var positions = buffer.positions;
        // recover the halant class of a virama that a ligature and multiple substitution lost
        var virama = data.viramaGlyph();
        if (virama != 0) {
            for (var at = start; at < end; at++) {
                if (buffer.glyphs[at] == virama && buffer.isLigated(at) && buffer.isMultiplied(at)) {
                    categories[at] = H;
                    buffer.props[at] &= ~(ShapeBuffer.LIGATED | ShapeBuffer.MULTIPLIED);
                }
            }
        }
        var tryPref = data.prefMask() != 0;
        int base;
        for (base = start; base < end; base++) {
            if (positions[base] >= POS_BASE_C) {
                if (tryPref && base + 1 < end) {
                    for (var at = base + 1; at < end; at++) {
                        if ((buffer.masks[at] & data.prefMask()) != 0) {
                            if (!(buffer.isSubstituted(at) && buffer.isLigated(at) && !buffer.isMultiplied(at))) {
                                // a pref candidate that formed nothing: the base is around here
                                base = at;
                                while (base < end && isHalant(buffer, base)) {
                                    base++;
                                }
                                if (base < end) {
                                    positions[base] = POS_BASE_C;
                                }
                                tryPref = false;
                            }
                            break;
                        }
                    }
                    if (base == end) {
                        break;
                    }
                }
                if (plan.script == Character.UnicodeScript.MALAYALAM) {
                    // skip the unformed below (not post) forms
                    for (var at = base + 1; at < end; at++) {
                        while (at < end && isJoiner(buffer, at)) {
                            at++;
                        }
                        if (at == end || !isHalant(buffer, at)) {
                            break;
                        }
                        at++;
                        while (at < end && isJoiner(buffer, at)) {
                            at++;
                        }
                        if (at < end && isConsonant(buffer, at) && positions[at] == POS_BELOW_C) {
                            base = at;
                            positions[base] = POS_BASE_C;
                        }
                    }
                }
                if (start < base && positions[base] > POS_BASE_C) {
                    base--;
                }
                break;
            }
        }
        if (base == end && start < base && isOneOf(buffer, base - 1, flag(ZWJ))) {
            base--;
        }
        if (base < end) {
            while (start < base && isOneOf(buffer, base, flag(N) | flag(H))) {
                base--;
            }
        }
        // reorder the pre-base matras
        if (start + 1 < end && start < base) {
            var newPosition = base == end ? base - 2 : base - 1;
            if (plan.script != Character.UnicodeScript.MALAYALAM && plan.script != Character.UnicodeScript.TAMIL) {
                while (true) {
                    while (newPosition > start && !isOneOf(buffer, newPosition, flag(M) | flag(MPST) | flag(H))) {
                        newPosition--;
                    }
                    if (isHalant(buffer, newPosition) && positions[newPosition] != POS_PRE_M) {
                        if (newPosition + 1 < end && categories[newPosition + 1] == ZWJ && newPosition > start) {
                            // a ZWJ after the halant keeps the matra searching
                            newPosition--;
                            continue;
                        }
                    } else {
                        newPosition = start;
                    }
                    break;
                }
            }
            if (start < newPosition && positions[newPosition] != POS_PRE_M) {
                for (var at = newPosition; at > start; at--) {
                    if (positions[at - 1] == POS_PRE_M) {
                        var old = at - 1;
                        if (old < base && base <= newPosition) {
                            base--;
                        }
                        buffer.move(old, newPosition);
                        buffer.mergeClusters(newPosition, Math.min(end, base + 1));
                        newPosition--;
                    }
                }
            } else {
                for (var at = start; at < base; at++) {
                    if (positions[at] == POS_PRE_M) {
                        buffer.mergeClusters(at, Math.min(end, base + 1));
                        break;
                    }
                }
            }
        }
        // reorder the reph
        if (start + 1 < end && positions[start] == POS_RA_TO_BECOME_REPH
                && (categories[start] == REPHA) != (buffer.isLigated(start) && !buffer.isMultiplied(start))) {
            var rephPosition = data.config().rephPosition();
            var newPosition = -1;
            if (rephPosition != POS_AFTER_POST) {
                // 2. after the first explicit halant between the first post-reph consonant and the base
                newPosition = afterHalant(buffer, start, base);
                if (newPosition < 0 && rephPosition == POS_AFTER_MAIN) {
                    // 3. after the main consonant
                    newPosition = base;
                    while (newPosition + 1 < end && positions[newPosition + 1] <= POS_AFTER_MAIN) {
                        newPosition++;
                    }
                    if (newPosition >= end) {
                        newPosition = -1;
                    }
                }
                if (newPosition < 0 && rephPosition == POS_AFTER_SUB) {
                    // 4. before the first post-base consonant
                    newPosition = base;
                    while (newPosition + 1 < end && (flag(positions[newPosition + 1])
                            & (flag(POS_POST_C) | flag(POS_AFTER_POST) | flag(POS_SMVD))) == 0) {
                        newPosition++;
                    }
                    if (newPosition >= end) {
                        newPosition = -1;
                    }
                }
            }
            if (newPosition < 0) {
                // 5. after an explicit halant
                newPosition = afterHalant(buffer, start, base);
            }
            if (newPosition < 0) {
                // 6. at the end of the syllable
                newPosition = end - 1;
                while (newPosition > start && positions[newPosition] == POS_SMVD) {
                    newPosition--;
                }
                if (isHalant(buffer, newPosition)) {
                    for (var at = base + 1; at < newPosition; at++) {
                        if ((flag(categories[at]) & (flag(M) | flag(MPST))) != 0) {
                            newPosition--;
                        }
                    }
                }
            }
            buffer.mergeClusters(start, newPosition + 1);
            buffer.move(start, newPosition);
            if (start < base && base <= newPosition) {
                base--;
            }
        }
        // reorder the pre-base reordering consonants
        if (tryPref && base + 1 < end) {
            for (var at = base + 1; at < end; at++) {
                if ((buffer.masks[at] & data.prefMask()) != 0) {
                    if (buffer.isLigated(at) && !buffer.isMultiplied(at)) {
                        var newPosition = base;
                        if (plan.script != Character.UnicodeScript.MALAYALAM
                                && plan.script != Character.UnicodeScript.TAMIL) {
                            while (newPosition > start
                                    && !isOneOf(buffer, newPosition - 1, flag(M) | flag(MPST) | flag(H))) {
                                newPosition--;
                            }
                        }
                        if (newPosition > start && isHalant(buffer, newPosition - 1)) {
                            if (newPosition < end && isJoiner(buffer, newPosition)) {
                                newPosition++;
                            }
                        }
                        buffer.mergeClusters(newPosition, at + 1);
                        buffer.move(at, newPosition);
                        if (newPosition <= base && base < at) {
                            base++;
                        }
                    }
                    break;
                }
            }
        }
        // apply init to a left matra at the start of a word
        if (positions[start] == POS_PRE_M
                && (start == 0 || !Syllabic.isLetterMarkOrFormat(buffer.generalCategories[start - 1]))) {
            buffer.masks[start] |= data.initMask();
        }
    }

    /**
     * {@return the position after the first explicit halant before the base (and a joiner after it),
     * -1 for none}
     */
    private static int afterHalant(ShapeBuffer buffer, int start, int base) {
        var position = start + 1;
        while (position < base && !isHalant(buffer, position)) {
            position++;
        }
        if (position < base && isHalant(buffer, position)) {
            if (position + 1 < base && isJoiner(buffer, position + 1)) {
                position++;
            }
            return position;
        }
        return -1;
    }
}

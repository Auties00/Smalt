/* Ports HarfBuzz 15.0.0 (hb-ot-shaper-myanmar.cc, hb-ot-shaper-myanmar-machine.rl). Copyright the HarfBuzz authors
 * (COPYING); "Old MIT" License. Modified for Smalt. */
package com.github.auties00.smalt.internal.font;

import com.github.auties00.smalt.exception.MediaException;
import java.util.Map;

/**
 * Shapes Myanmar (under the {@code mym2} tag) as HarfBuzz's Myanmar shaper does: syllables are found by
 * the Myanmar grammar; in each, a kinzi (Nga, asat, virama) goes after the base, the medial Ra and the
 * pre-base vowels before it, and the below-base vowels and marks in their order; the basic features
 * {@code rphf}, {@code pref}, {@code blwf} and {@code pstf} apply one at a time, then the presentation
 * features.
 */
final class MyanmarShaper extends ComplexShaper {
    static final MyanmarShaper INSTANCE = new MyanmarShaper();

    private static final int C = 1;
    private static final int IV = 2;
    private static final int DB = 3;
    private static final int H = 4;
    private static final int ZWNJ = 5;
    private static final int ZWJ = 6;
    private static final int SM = 8;
    private static final int A = 9;
    private static final int GB = 10;
    private static final int DOTTEDCIRCLE = 11;
    private static final int RA = 15;
    private static final int CS = 18;
    private static final int VABV = 20;
    private static final int VBLW = 21;
    private static final int VPRE = 22;
    private static final int VPST = 23;
    private static final int AS = 32;
    private static final int MH = 35;
    private static final int MR = 36;
    private static final int MW = 37;
    private static final int MY = 38;
    private static final int PT = 39;
    private static final int VS = 40;
    private static final int ML = 41;
    private static final int SMPST = 57;

    private static final int CONSONANT_SYLLABLE = 0;
    private static final int BROKEN_CLUSTER = 1;
    private static final int NON_MYANMAR_CLUSTER = 2;

    private static final long CONSONANT_FLAGS = 1L << C | 1L << CS | 1L << RA | 1L << IV | 1L << GB
            | 1L << DOTTEDCIRCLE;

    private static final SyllableMachine MACHINE = new SyllableMachine(Map.ofEntries(Map.entry("C", C),
            Map.entry("IV", IV), Map.entry("DB", DB), Map.entry("H", H), Map.entry("ZWNJ", ZWNJ),
            Map.entry("ZWJ", ZWJ), Map.entry("SM", SM), Map.entry("GB", GB), Map.entry("DOTTEDCIRCLE", DOTTEDCIRCLE),
            Map.entry("A", A), Map.entry("Ra", RA), Map.entry("CS", CS), Map.entry("SMPst", SMPST),
            Map.entry("VAbv", VABV), Map.entry("VBlw", VBLW), Map.entry("VPre", VPRE), Map.entry("VPst", VPST),
            Map.entry("As", AS), Map.entry("MH", MH), Map.entry("MR", MR), Map.entry("MW", MW), Map.entry("MY", MY),
            Map.entry("PT", PT), Map.entry("VS", VS), Map.entry("ML", ML)), new String[][]{
            {"j", "ZWJ|ZWNJ"},
            {"k", "(Ra As H)"},
            {"sm", "SM | SMPst"},
            {"c", "C|Ra"},
            {"medial_group", "MY? As? MR? ((MW MH? ML? | MH ML? | ML) As?)?"},
            {"main_vowel_group", "(VPre.VS?)* VAbv* VBlw* A* (DB As?)?"},
            {"post_vowel_group", "VPst MH? ML? As* VAbv* A* (DB As?)?"},
            {"tone_group", "sm | PT A* DB? As?"},
            {"complex_syllable_tail", "As* medial_group main_vowel_group post_vowel_group* tone_group* j?"},
            {"syllable_tail", "(H (c|IV).VS?)* (H | complex_syllable_tail)"},
            {"consonant_syllable", "(k|CS)? (c|IV|GB|DOTTEDCIRCLE).VS? syllable_tail"},
            {"broken_cluster", "k? VS? syllable_tail"}
    }, new Object[][]{
            {"consonant_syllable", CONSONANT_SYLLABLE},
            {"j | SMPst", NON_MYANMAR_CLUSTER},
            {"broken_cluster", BROKEN_CLUSTER},
            {"any", NON_MYANMAR_CLUSTER}
    });

    private MyanmarShaper() {
    }

    @Override
    void collectFeatures(ShapePlan.Builder builder) {
        builder.addGsubPause(MyanmarShaper::setupSyllables);
        builder.enable("locl", ShapePlan.PER_SYLLABLE);
        builder.enable("ccmp", ShapePlan.PER_SYLLABLE);
        builder.addGsubPause(MyanmarShaper::reorder);
        for (var feature : new String[]{"rphf", "pref", "blwf", "pstf"}) {
            builder.enable(feature, ShapePlan.MANUAL_ZWJ | ShapePlan.PER_SYLLABLE);
            builder.addGsubPause(null);
        }
        builder.addGsubPause(null);
        for (var feature : new String[]{"pres", "abvs", "blws", "psts"}) {
            builder.enable(feature, ShapePlan.MANUAL_ZWJ);
        }
    }

    @Override
    void setupMasks(ShapePlan plan, ShapeBuffer buffer) {
        for (var index = 0; index < buffer.length; index++) {
            buffer.categories[index] = (byte) (Syllabic.indicCategories(buffer.codePoints[index]) & 0xFF);
        }
    }

    @Override
    Normalization normalization() {
        return Normalization.COMPOSED_DIACRITICS_NO_SHORT_CIRCUIT;
    }

    @Override
    ZeroMarks zeroMarks() {
        return ZeroMarks.BY_GDEF_EARLY;
    }

    @Override
    boolean fallbackPosition() {
        return false;
    }

    private static void setupSyllables(ShapePlan plan, ShapeBuffer buffer) {
        Syllabic.findSyllables(buffer, MACHINE);
    }

    private static void reorder(ShapePlan plan, ShapeBuffer buffer) throws MediaException.Malformed {
        Syllabic.insertDottedCircles(plan, buffer, BROKEN_CLUSTER, DOTTEDCIRCLE, -1, -1);
        for (var start = 0; start < buffer.length; ) {
            var end = Syllabic.syllableEnd(buffer, start);
            var type = buffer.syllables[start] & 0x0F;
            if (type == CONSONANT_SYLLABLE || type == BROKEN_CLUSTER) {
                reorderSyllable(buffer, start, end);
            }
            start = end;
        }
    }

    private static boolean isConsonant(ShapeBuffer buffer, int index) {
        return !buffer.isLigated(index) && (1L << buffer.categories[index] & CONSONANT_FLAGS) != 0;
    }

    private static void reorderSyllable(ShapeBuffer buffer, int start, int end) {
        var categories = buffer.categories;
        var positions = buffer.positions;
        var base = end;
        var hasReph = false;
        var limit = start;
        if (start + 3 <= end && categories[start] == RA && categories[start + 1] == AS
                && categories[start + 2] == H) {
            limit += 3;
            base = start;
            hasReph = true;
        }
        if (!hasReph) {
            base = limit;
        }
        for (var index = limit; index < end; index++) {
            if (isConsonant(buffer, index)) {
                base = index;
                break;
            }
        }
        var index = start;
        for (; index < start + (hasReph ? 3 : 0); index++) {
            positions[index] = IndicShaper.POS_AFTER_MAIN;
        }
        for (; index < base; index++) {
            positions[index] = IndicShaper.POS_PRE_C;
        }
        if (index < end) {
            positions[index] = IndicShaper.POS_BASE_C;
            index++;
        }
        var position = IndicShaper.POS_AFTER_MAIN;
        for (; index < end; index++) {
            var category = categories[index];
            if (category == MR) {
                positions[index] = IndicShaper.POS_PRE_C;
                continue;
            }
            if (category == VPRE) {
                positions[index] = IndicShaper.POS_PRE_M;
                continue;
            }
            if (category == VS) {
                positions[index] = positions[index - 1];
                continue;
            }
            if (position == IndicShaper.POS_AFTER_MAIN && category == VBLW) {
                position = IndicShaper.POS_BELOW_C;
                positions[index] = (byte) position;
                continue;
            }
            if (position == IndicShaper.POS_BELOW_C && category == A) {
                positions[index] = IndicShaper.POS_BEFORE_SUB;
                continue;
            }
            if (position == IndicShaper.POS_BELOW_C && category == VBLW) {
                positions[index] = (byte) position;
                continue;
            }
            if (position == IndicShaper.POS_BELOW_C && category != A) {
                position = IndicShaper.POS_AFTER_SUB;
                positions[index] = (byte) position;
                continue;
            }
            positions[index] = (byte) position;
        }
        buffer.sortByPosition(start, end);
        var firstLeftMatra = end;
        var lastLeftMatra = end;
        for (var at = start; at < end; at++) {
            if (positions[at] == IndicShaper.POS_PRE_M) {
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
                if (categories[at] == VPRE) {
                    buffer.reverse(from, at + 1);
                    from = at + 1;
                }
            }
        }
    }
}

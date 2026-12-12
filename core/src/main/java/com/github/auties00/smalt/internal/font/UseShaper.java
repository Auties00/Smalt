/* Ports HarfBuzz 15.0.0 (hb-ot-shaper-use.cc, hb-ot-shaper-use-machine.rl). Copyright the HarfBuzz authors
 * (COPYING); "Old MIT" License. Modified for Smalt. */
package com.github.auties00.smalt.internal.font;

import com.github.auties00.smalt.exception.MediaException;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;

/**
 * Shapes the scripts of Microsoft's Universal Shaping Engine (Sinhala, Tibetan, Balinese, Javanese,
 * Mongolian and many more) as HarfBuzz does: clusters are found by the engine's grammar over the USE
 * categories (combining grapheme joiners and zero width non-joiners before marks left out); the
 * pre-processing features apply per cluster, then {@code rphf} (a substituted repha is recorded),
 * {@code pref} (a substituted glyph is recorded as a pre-base vowel), the orthographic features; the
 * repha moves after the base and the pre-base glyphs before it; the topographical forms join clusters
 * (or, for scripts that join like Arabic, the Arabic joining applies); then the presentation features.
 */
final class UseShaper extends ComplexShaper {
    static final UseShaper INSTANCE = new UseShaper();

    private static final int O = 0;
    private static final int B = 1;
    private static final int N = 4;
    private static final int GB = 5;
    private static final int CGJ = 6;
    private static final int SUB = 11;
    private static final int H = 12;
    private static final int HN = 13;
    private static final int ZWNJ = 14;
    private static final int WJ = 16;
    private static final int R = 18;
    private static final int CS = 43;
    private static final int IS = 44;
    private static final int SK = 48;
    private static final int G = 49;
    private static final int J = 50;
    private static final int SB = 51;
    private static final int SE = 52;
    private static final int HVM = 53;
    private static final int HM = 54;
    private static final int HR = 55;
    private static final int RK = 56;
    private static final int FABV = 24;
    private static final int FBLW = 25;
    private static final int FPST = 26;
    private static final int MABV = 27;
    private static final int MBLW = 28;
    private static final int MPST = 29;
    private static final int MPRE = 30;
    private static final int CMABV = 31;
    private static final int CMBLW = 32;
    private static final int VABV = 33;
    private static final int VBLW = 34;
    private static final int VPST = 35;
    private static final int VPRE = 22;
    private static final int VMABV = 37;
    private static final int VMBLW = 38;
    private static final int VMPST = 39;
    private static final int VMPRE = 23;
    private static final int SMABV = 41;
    private static final int SMBLW = 42;
    private static final int FMABV = 45;
    private static final int FMBLW = 46;
    private static final int FMPST = 47;

    private static final int VIRAMA_TERMINATED_CLUSTER = 0;
    private static final int SAKOT_TERMINATED_CLUSTER = 1;
    private static final int STANDARD_CLUSTER = 2;
    private static final int NUMBER_JOINER_TERMINATED_CLUSTER = 3;
    private static final int NUMERAL_CLUSTER = 4;
    private static final int SYMBOL_CLUSTER = 5;
    private static final int HIEROGLYPH_CLUSTER = 6;
    private static final int BROKEN_CLUSTER = 7;
    private static final int NON_CLUSTER = 8;

    private static final long POST_BASE_FLAGS = flag(FABV) | flag(FBLW) | flag(FPST) | flag(FMABV) | flag(FMBLW)
            | flag(FMPST) | flag(MABV) | flag(MBLW) | flag(MPST) | flag(MPRE) | flag(VABV) | flag(VBLW) | flag(VPST)
            | flag(VPRE) | flag(VMABV) | flag(VMBLW) | flag(VMPST) | flag(VMPRE);

    private static final SyllableMachine MACHINE = new SyllableMachine(Map.ofEntries(Map.entry("O", O),
            Map.entry("B", B), Map.entry("N", N), Map.entry("GB", GB), Map.entry("CGJ", CGJ), Map.entry("SUB", SUB),
            Map.entry("H", H), Map.entry("HN", HN), Map.entry("ZWNJ", ZWNJ), Map.entry("WJ", WJ), Map.entry("R", R),
            Map.entry("CS", CS), Map.entry("IS", IS), Map.entry("Sk", SK), Map.entry("G", G), Map.entry("J", J),
            Map.entry("SB", SB), Map.entry("SE", SE), Map.entry("HVM", HVM), Map.entry("HM", HM),
            Map.entry("HR", HR), Map.entry("RK", RK), Map.entry("FAbv", FABV), Map.entry("FBlw", FBLW),
            Map.entry("FPst", FPST), Map.entry("MAbv", MABV), Map.entry("MBlw", MBLW), Map.entry("MPst", MPST),
            Map.entry("MPre", MPRE), Map.entry("CMAbv", CMABV), Map.entry("CMBlw", CMBLW), Map.entry("VAbv", VABV),
            Map.entry("VBlw", VBLW), Map.entry("VPst", VPST), Map.entry("VPre", VPRE), Map.entry("VMAbv", VMABV),
            Map.entry("VMBlw", VMBLW), Map.entry("VMPst", VMPST), Map.entry("VMPre", VMPRE),
            Map.entry("SMAbv", SMABV), Map.entry("SMBlw", SMBLW), Map.entry("FMAbv", FMABV),
            Map.entry("FMBlw", FMBLW), Map.entry("FMPst", FMPST)), new String[][]{
            {"h", "H | HVM | IS | Sk"},
            {"consonant_modifiers", "CMAbv* CMBlw* ((h B | SUB) CMAbv* CMBlw*)*"},
            {"medial_consonants", "MPre? MAbv? MBlw? MPst?"},
            {"dependent_vowels", "VPre* VAbv* VBlw* VPst* | H"},
            {"vowel_modifiers", "HVM? VMPre* VMAbv* VMBlw* VMPst*"},
            {"final_consonants", "FAbv* FBlw* FPst*"},
            {"final_modifiers", "FMAbv* FMBlw* | FMPst?"},
            {"complex_syllable_start", "(R | CS)? (B | GB)"},
            {"complex_syllable_middle",
                    "consonant_modifiers medial_consonants dependent_vowels vowel_modifiers (Sk B)*"},
            {"complex_syllable_tail", "complex_syllable_middle final_consonants final_modifiers"},
            {"number_joiner_terminated_cluster_tail", "(HN N)* HN"},
            {"numeral_cluster_tail", "(HN N)+"},
            {"symbol_cluster_tail", "SMAbv+ SMBlw* | SMBlw+"},
            {"virama_terminated_cluster_tail", "consonant_modifiers (IS | RK)"},
            {"virama_terminated_cluster", "complex_syllable_start virama_terminated_cluster_tail"},
            {"sakot_terminated_cluster_tail", "complex_syllable_middle Sk"},
            {"sakot_terminated_cluster", "complex_syllable_start sakot_terminated_cluster_tail"},
            {"standard_cluster", "complex_syllable_start complex_syllable_tail"},
            {"tail", "complex_syllable_tail | sakot_terminated_cluster_tail | symbol_cluster_tail"
                    + " | virama_terminated_cluster_tail"},
            {"broken_cluster", "R? (tail | number_joiner_terminated_cluster_tail | numeral_cluster_tail)"},
            {"number_joiner_terminated_cluster", "N number_joiner_terminated_cluster_tail"},
            {"numeral_cluster", "N numeral_cluster_tail?"},
            {"symbol_cluster", "(O | GB | SB) tail?"},
            {"hieroglyph_cluster", "SB* G HR? HM? SE* (J SB* (G HR? HM? SE*)?)*"}
    }, new Object[][]{
            {"virama_terminated_cluster ZWNJ?", VIRAMA_TERMINATED_CLUSTER},
            {"sakot_terminated_cluster ZWNJ?", SAKOT_TERMINATED_CLUSTER},
            {"standard_cluster ZWNJ?", STANDARD_CLUSTER},
            {"number_joiner_terminated_cluster ZWNJ?", NUMBER_JOINER_TERMINATED_CLUSTER},
            {"numeral_cluster ZWNJ?", NUMERAL_CLUSTER},
            {"symbol_cluster ZWNJ?", SYMBOL_CLUSTER},
            {"hieroglyph_cluster ZWNJ?", HIEROGLYPH_CLUSTER},
            {"FMPst", NON_CLUSTER},
            {"broken_cluster ZWNJ?", BROKEN_CLUSTER},
            {"any", NON_CLUSTER}
    });

    /**
     * The scripts that join like Arabic.
     */
    private static final Set<String> JOINING_SCRIPTS = Set.of("ADLAM", "ARABIC", "CHORASMIAN", "HANIFI_ROHINGYA",
            "MANDAIC", "MANICHAEAN", "MONGOLIAN", "NKO", "OLD_UYGHUR", "PHAGS_PA", "PSALTER_PAHLAVI", "SOGDIAN",
            "SYRIAC");

    private static final String[] TOPOGRAPHICAL = {"isol", "init", "medi", "fina"};
    private static final int ISOL = 0;
    private static final int INIT = 1;
    private static final int MEDI = 2;
    private static final int FINA = 3;
    private static final int NONE = 4;

    /**
     * The data of a plan.
     *
     * @param rphfMask the mask of {@code rphf}
     * @param arabicMasks the Arabic joining masks, or {@code null} for a script that does not join so
     */
    private record Plan(int rphfMask, int[] arabicMasks) {
    }

    private UseShaper() {
    }

    private static long flag(int category) {
        return 1L << category;
    }

    @Override
    void collectFeatures(ShapePlan.Builder builder) {
        builder.addGsubPause(UseShaper::setupSyllables);
        builder.enable("locl", ShapePlan.PER_SYLLABLE);
        builder.enable("ccmp", ShapePlan.PER_SYLLABLE);
        builder.enable("nukt", ShapePlan.PER_SYLLABLE);
        builder.enable("akhn", ShapePlan.MANUAL_ZWJ | ShapePlan.PER_SYLLABLE);
        builder.addGsubPause(UseShaper::clearSubstitutionFlags);
        builder.add("rphf", ShapePlan.MANUAL_ZWJ | ShapePlan.PER_SYLLABLE);
        builder.addGsubPause(UseShaper::recordRphf);
        builder.addGsubPause(UseShaper::clearSubstitutionFlags);
        builder.enable("pref", ShapePlan.MANUAL_ZWJ | ShapePlan.PER_SYLLABLE);
        builder.addGsubPause(UseShaper::recordPref);
        for (var feature : new String[]{"rkrf", "abvf", "blwf", "half", "pstf", "vatu", "cjct"}) {
            builder.enable(feature, ShapePlan.MANUAL_ZWJ | ShapePlan.PER_SYLLABLE);
        }
        builder.addGsubPause(UseShaper::reorder);
        builder.addGsubPause(null);
        for (var feature : TOPOGRAPHICAL) {
            builder.add(feature, 0);
        }
        builder.addGsubPause(null);
        for (var feature : new String[]{"abvs", "blws", "haln", "pres", "psts"}) {
            builder.enable(feature, ShapePlan.MANUAL_ZWJ);
        }
    }

    @Override
    Object planData(ShapePlan plan) {
        return new Plan(plan.oneMask("rphf"), JOINING_SCRIPTS.contains(plan.script.name())
                ? ArabicShaper.masks(plan) : null);
    }

    @Override
    void preprocessText(ShapePlan plan, ShapeBuffer buffer) {
        Syllabic.vowelConstraints(plan, buffer);
    }

    @Override
    int compose(int first, int second) {
        return isMark(first) ? -1 : Normalizer.compose(first, second);
    }

    @Override
    void setupMasks(ShapePlan plan, ShapeBuffer buffer) {
        var data = (Plan) plan.data;
        if (data.arabicMasks() != null) {
            ArabicShaper.setupJoining(buffer, data.arabicMasks(), plan.script);
        }
        for (var index = 0; index < buffer.length; index++) {
            buffer.categories[index] = (byte) Syllabic.useCategory(buffer.codePoints[index]);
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
        // the machine does not see combining grapheme joiners, nor a non-joiner before a mark
        var positions = new ArrayList<Integer>();
        for (var index = 0; index < buffer.length; index++) {
            if (buffer.categories[index] == CGJ) {
                continue;
            }
            if (buffer.categories[index] == ZWNJ) {
                var next = index + 1;
                while (next < buffer.length && buffer.categories[next] == CGJ) {
                    next++;
                }
                if (next < buffer.length && buffer.isUnicodeMark(next)) {
                    continue;
                }
            }
            positions.add(index);
        }
        var categories = new int[positions.size()];
        var glyphs = new int[positions.size()];
        for (var index = 0; index < categories.length; index++) {
            glyphs[index] = positions.get(index);
            categories[index] = buffer.categories[glyphs[index]];
        }
        Syllabic.assign(buffer, MACHINE.scan(categories, categories.length), glyphs);
        var data = (Plan) plan.data;
        if (data.rphfMask() != 0) {
            for (var start = 0; start < buffer.length; ) {
                var end = Syllabic.syllableEnd(buffer, start);
                var limit = buffer.categories[start] == R ? 1 : Math.min(3, end - start);
                for (var index = start; index < start + limit; index++) {
                    buffer.masks[index] |= data.rphfMask();
                }
                start = end;
            }
        }
        setupTopographicalMasks(plan, buffer);
    }

    private static void setupTopographicalMasks(ShapePlan plan, ShapeBuffer buffer) {
        var data = (Plan) plan.data;
        if (data.arabicMasks() != null) {
            return;
        }
        var masks = new int[4];
        var all = 0;
        for (var index = 0; index < 4; index++) {
            masks[index] = plan.oneMask(TOPOGRAPHICAL[index]);
            if (masks[index] == plan.globalMask) {
                masks[index] = 0;
            }
            all |= masks[index];
        }
        if (all == 0) {
            return;
        }
        var other = ~all;
        var lastStart = 0;
        var lastForm = NONE;
        for (var start = 0; start < buffer.length; ) {
            var end = Syllabic.syllableEnd(buffer, start);
            var type = buffer.syllables[start] & 0x0F;
            if (type == HIEROGLYPH_CLUSTER || type == NON_CLUSTER) {
                lastForm = NONE;
            } else {
                var join = lastForm == FINA || lastForm == ISOL;
                if (join) {
                    lastForm = lastForm == FINA ? MEDI : INIT;
                    for (var index = lastStart; index < start; index++) {
                        buffer.masks[index] = buffer.masks[index] & other | masks[lastForm];
                    }
                }
                lastForm = join ? FINA : ISOL;
                for (var index = start; index < end; index++) {
                    buffer.masks[index] = buffer.masks[index] & other | masks[lastForm];
                }
            }
            lastStart = start;
            start = end;
        }
    }

    private static void clearSubstitutionFlags(ShapePlan plan, ShapeBuffer buffer) {
        for (var index = 0; index < buffer.length; index++) {
            buffer.props[index] &= ~ShapeBuffer.SUBSTITUTED;
        }
    }

    private static void recordRphf(ShapePlan plan, ShapeBuffer buffer) {
        var mask = ((Plan) plan.data).rphfMask();
        if (mask == 0) {
            return;
        }
        for (var start = 0; start < buffer.length; ) {
            var end = Syllabic.syllableEnd(buffer, start);
            for (var index = start; index < end && (buffer.masks[index] & mask) != 0; index++) {
                if (buffer.isSubstituted(index)) {
                    buffer.categories[index] = R;
                    break;
                }
            }
            start = end;
        }
    }

    private static void recordPref(ShapePlan plan, ShapeBuffer buffer) {
        for (var start = 0; start < buffer.length; ) {
            var end = Syllabic.syllableEnd(buffer, start);
            for (var index = start; index < end; index++) {
                if (buffer.isSubstituted(index)) {
                    buffer.categories[index] = VPRE;
                    break;
                }
            }
            start = end;
        }
    }

    private static boolean isHalant(ShapeBuffer buffer, int index) {
        var category = buffer.categories[index];
        return (category == H || category == HVM || category == IS) && !buffer.isLigated(index);
    }

    private static void reorder(ShapePlan plan, ShapeBuffer buffer) throws MediaException.Malformed {
        Syllabic.insertDottedCircles(plan, buffer, BROKEN_CLUSTER, B, R, -1);
        for (var start = 0; start < buffer.length; ) {
            var end = Syllabic.syllableEnd(buffer, start);
            reorderSyllable(buffer, start, end);
            start = end;
        }
    }

    private static void reorderSyllable(ShapeBuffer buffer, int start, int end) {
        var type = buffer.syllables[start] & 0x0F;
        if (type != VIRAMA_TERMINATED_CLUSTER && type != SAKOT_TERMINATED_CLUSTER && type != STANDARD_CLUSTER
                && type != SYMBOL_CLUSTER && type != BROKEN_CLUSTER) {
            return;
        }
        var categories = buffer.categories;
        // move a repha forward, before the first post-base glyph or to the end
        if (categories[start] == R && end - start > 1) {
            for (var index = start + 1; index < end; index++) {
                var postBase = (flag(categories[index]) & POST_BASE_FLAGS) != 0 || isHalant(buffer, index);
                if (postBase || index == end - 1) {
                    var target = postBase ? index - 1 : index;
                    buffer.mergeClusters(start, target + 1);
                    buffer.move(start, target);
                    break;
                }
            }
        }
        // move the pre-base glyphs back, after the last halant
        var target = start;
        for (var index = start; index < end; index++) {
            var category = categories[index];
            if (isHalant(buffer, index)) {
                target = index + 1;
            } else if ((category == VPRE || category == VMPRE) && buffer.ligatureComponent(index) == 0
                    && target < index) {
                buffer.mergeClusters(target, index + 1);
                buffer.move(index, target);
            }
        }
    }
}

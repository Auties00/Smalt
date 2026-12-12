/* Ports HarfBuzz 15.0.0 (hb-ot-shaper-khmer.cc, hb-ot-shaper-khmer-machine.rl). Copyright the HarfBuzz authors
 * (COPYING); "Old MIT" License. Modified for Smalt. */
package com.github.auties00.smalt.internal.font;

import com.github.auties00.smalt.exception.MediaException;
import java.util.Map;

/**
 * Shapes Khmer as HarfBuzz's Khmer shaper does: syllables are found by the Khmer grammar; in each, a
 * coeng and Ro move before the base with the {@code pref} mask (the rest of the syllable getting
 * {@code cfar}), a pre-base vowel moves to the start, and the post-base glyphs get the {@code blwf},
 * {@code abvf} and {@code pstf} masks; the split vowels decompose into the pre-base vowel and their
 * other part.
 */
final class KhmerShaper extends ComplexShaper {
    static final KhmerShaper INSTANCE = new KhmerShaper();

    private static final int C = 1;
    private static final int V = 2;
    private static final int H = 4;
    private static final int ZWNJ = 5;
    private static final int ZWJ = 6;
    private static final int PLACEHOLDER = 10;
    private static final int DOTTEDCIRCLE = 11;
    private static final int RA = 15;
    private static final int VABV = 20;
    private static final int VBLW = 21;
    private static final int VPRE = 22;
    private static final int VPST = 23;
    private static final int ROBATIC = 25;
    private static final int XGROUP = 26;
    private static final int YGROUP = 27;

    private static final int CONSONANT_SYLLABLE = 0;
    private static final int BROKEN_CLUSTER = 1;
    private static final int NON_KHMER_CLUSTER = 2;

    private static final SyllableMachine MACHINE = new SyllableMachine(Map.ofEntries(Map.entry("C", C),
            Map.entry("V", V), Map.entry("H", H), Map.entry("ZWNJ", ZWNJ), Map.entry("ZWJ", ZWJ),
            Map.entry("PLACEHOLDER", PLACEHOLDER), Map.entry("DOTTEDCIRCLE", DOTTEDCIRCLE), Map.entry("Ra", RA),
            Map.entry("VAbv", VABV), Map.entry("VBlw", VBLW), Map.entry("VPre", VPRE), Map.entry("VPst", VPST),
            Map.entry("Robatic", ROBATIC), Map.entry("Xgroup", XGROUP), Map.entry("Ygroup", YGROUP)), new String[][]{
            {"c", "(C | Ra | V)"},
            {"cn", "c.((ZWJ|ZWNJ)?.Robatic)?"},
            {"joiner", "(ZWJ | ZWNJ)"},
            {"xgroup", "(joiner*.Xgroup)*"},
            {"ygroup", "Ygroup*"},
            {"matra_group", "VPre? xgroup VBlw? xgroup (joiner?.VAbv)? xgroup VPst?"},
            {"syllable_tail", "xgroup matra_group xgroup (H.c)? ygroup"},
            {"broken_cluster", "Robatic? (H.cn)* (H | syllable_tail)"},
            {"consonant_syllable", "(cn|PLACEHOLDER|DOTTEDCIRCLE) broken_cluster"}
    }, new Object[][]{
            {"consonant_syllable", CONSONANT_SYLLABLE},
            {"broken_cluster", BROKEN_CLUSTER},
            {"any", NON_KHMER_CLUSTER}
    });

    private static final String[] BASIC_FEATURES = {"pref", "blwf", "abvf", "pstf", "cfar"};
    private static final String[] OTHER_FEATURES = {"pres", "abvs", "blws", "psts"};

    private KhmerShaper() {
    }

    @Override
    void collectFeatures(ShapePlan.Builder builder) {
        builder.addGsubPause(KhmerShaper::setupSyllables);
        builder.addGsubPause(KhmerShaper::reorder);
        builder.enable("locl", ShapePlan.PER_SYLLABLE);
        builder.enable("ccmp", ShapePlan.PER_SYLLABLE);
        for (var feature : BASIC_FEATURES) {
            builder.add(feature, ShapePlan.MANUAL_JOINERS | ShapePlan.PER_SYLLABLE);
        }
        builder.addGsubPause(null);
        for (var feature : OTHER_FEATURES) {
            builder.add(feature, ShapePlan.GLOBAL_MANUAL_JOINERS);
        }
    }

    @Override
    void overrideFeatures(ShapePlan.Builder builder) {
        builder.enable("clig", 0);
        builder.disable("liga");
    }

    @Override
    Object planData(ShapePlan plan) {
        return new int[]{plan.oneMask("pref"), plan.oneMask("blwf"), plan.oneMask("abvf"), plan.oneMask("pstf"),
                plan.oneMask("cfar")};
    }

    @Override
    int[] decompose(int codePoint) {
        return switch (codePoint) {
            case 0x17BE, 0x17BF, 0x17C0, 0x17C4, 0x17C5 -> new int[]{0x17C1, codePoint};
            default -> Normalizer.decompose(codePoint);
        };
    }

    @Override
    int compose(int first, int second) {
        return isMark(first) ? -1 : Normalizer.compose(first, second);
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
        return ZeroMarks.NONE;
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
        var masks = (int[]) plan.data;
        for (var start = 0; start < buffer.length; ) {
            var end = Syllabic.syllableEnd(buffer, start);
            var type = buffer.syllables[start] & 0x0F;
            if (type == CONSONANT_SYLLABLE || type == BROKEN_CLUSTER) {
                reorderSyllable(buffer, masks, start, end);
            }
            start = end;
        }
    }

    private static void reorderSyllable(ShapeBuffer buffer, int[] masks, int start, int end) {
        var postBase = masks[1] | masks[2] | masks[3];
        for (var index = start + 1; index < end; index++) {
            buffer.masks[index] |= postBase;
        }
        var coengs = 0;
        for (var index = start + 1; index < end; index++) {
            if (buffer.categories[index] == H && coengs <= 2 && index + 1 < end) {
                coengs++;
                if (buffer.categories[index + 1] == RA) {
                    buffer.masks[index] |= masks[0];
                    buffer.masks[index + 1] |= masks[0];
                    // move the coeng and Ro to the start
                    buffer.mergeClusters(start, index + 2);
                    buffer.move(index, start);
                    buffer.move(index + 1, start + 1);
                    if (masks[4] != 0) {
                        for (var after = index + 2; after < end; after++) {
                            buffer.masks[after] |= masks[4];
                        }
                    }
                    coengs = 2;
                }
            } else if (buffer.categories[index] == VPRE) {
                buffer.mergeClusters(start, index + 1);
                buffer.move(index, start);
            }
        }
    }
}

/* Ports HarfBuzz 15.0.0 (hb-ot-shaper-arabic.cc). Copyright the HarfBuzz authors (COPYING); "Old MIT" License.
 * Modified for Smalt. */
package com.github.auties00.smalt.internal.font;

import com.github.auties00.smalt.exception.MediaException;
import java.util.HashMap;
import java.util.Map;

/**
 * Shapes Arabic and Syriac, and the joining of the Universal Shaping Engine scripts that join, as
 * HarfBuzz's (MIT License) Arabic shaper does: each character gets the joining form the joining types of
 * its neighbors call for (UCD {@code ArabicShaping.txt}, with the Syriac Alaph and Dalath-Rish groups),
 * transparent characters skipped; the forms {@code isol}, {@code fina}, {@code fin2}, {@code fin3},
 * {@code medi}, {@code med2} and {@code init} apply in that order, each in its own stage, after
 * {@code stch}, {@code ccmp} and {@code locl} and before {@code rlig}, {@code calt}, {@code rclt},
 * {@code liga}, {@code clig} and {@code mset}; the Arabic modifier combining marks (Unicode Technical
 * Report #53) are moved before the other marks above or below. For Arabic in a font that lacks the
 * {@code isol}, {@code fina}, {@code medi} and {@code init} features, the presentation forms the font maps
 * are substituted after {@code rlig} ({@link ArabicFallback}).
 */
final class ArabicShaper extends ComplexShaper {
    static final ArabicShaper INSTANCE = new ArabicShaper();

    /**
     * The joining form features, in the order of the actions.
     */
    static final String[] FEATURES = {"isol", "fina", "fin2", "fin3", "medi", "med2", "init"};

    private static final int ISOL = 0;
    private static final int FINA = 1;
    private static final int FIN2 = 2;
    private static final int FIN3 = 3;
    private static final int MEDI = 4;
    private static final int MED2 = 5;
    private static final int INIT = 6;
    private static final int NONE = 7;

    /**
     * The joining types as the state machine's columns.
     */
    private static final int U = 0;
    private static final int L = 1;
    private static final int R = 2;
    private static final int D = 3;
    private static final int ALAPH = 4;
    private static final int DALATH_RISH = 5;
    private static final int T = 7;

    /**
     * The joining state machine: per state and joining type, the action for the previous character,
     * the action for this one and the next state.
     */
    private static final int[][][] STATES = {
            {{NONE, NONE, 0}, {NONE, ISOL, 2}, {NONE, ISOL, 1}, {NONE, ISOL, 2}, {NONE, ISOL, 1}, {NONE, ISOL, 6}},
            {{NONE, NONE, 0}, {NONE, ISOL, 2}, {NONE, ISOL, 1}, {NONE, ISOL, 2}, {NONE, FIN2, 5}, {NONE, ISOL, 6}},
            {{NONE, NONE, 0}, {NONE, ISOL, 2}, {INIT, FINA, 1}, {INIT, FINA, 3}, {INIT, FINA, 4}, {INIT, FINA, 6}},
            {{NONE, NONE, 0}, {NONE, ISOL, 2}, {MEDI, FINA, 1}, {MEDI, FINA, 3}, {MEDI, FINA, 4}, {MEDI, FINA, 6}},
            {{NONE, NONE, 0}, {NONE, ISOL, 2}, {MED2, ISOL, 1}, {MED2, ISOL, 2}, {MED2, FIN2, 5}, {MED2, ISOL, 6}},
            {{NONE, NONE, 0}, {NONE, ISOL, 2}, {ISOL, ISOL, 1}, {ISOL, ISOL, 2}, {ISOL, FIN2, 5}, {ISOL, ISOL, 6}},
            {{NONE, NONE, 0}, {NONE, ISOL, 2}, {NONE, ISOL, 1}, {NONE, ISOL, 2}, {NONE, FIN3, 5}, {NONE, ISOL, 6}}
    };

    /**
     * The Arabic modifier combining marks of Unicode Technical Report #53, sorted.
     */
    private static final int[] MODIFIER_MARKS = {0x654, 0x655, 0x658, 0x6DC, 0x6E3, 0x6E7, 0x6E8, 0x8CA, 0x8CB,
            0x8CD, 0x8CE, 0x8CF, 0x8D3, 0x8F3};

    private static final Map<Integer, Character> JOINING = loadJoining();

    private ArabicShaper() {
    }

    @Override
    void collectFeatures(ShapePlan.Builder builder) throws MediaException.Malformed {
        builder.enable("stch", 0);
        builder.addGsubPause(null);
        builder.enable("ccmp", ShapePlan.MANUAL_ZWJ);
        builder.enable("locl", ShapePlan.MANUAL_ZWJ);
        builder.addGsubPause(null);
        for (var feature : FEATURES) {
            var fallback = builder.script() == Character.UnicodeScript.ARABIC && !feature.equals("fin2")
                    && !feature.equals("fin3") && !feature.equals("med2");
            builder.add(feature, ShapePlan.MANUAL_ZWJ | (fallback ? ShapePlan.HAS_FALLBACK : 0));
            builder.addGsubPause(null);
        }
        builder.addGsubPause(null);
        builder.enable("rlig", ShapePlan.MANUAL_ZWJ | ShapePlan.HAS_FALLBACK);
        if (builder.script() == Character.UnicodeScript.ARABIC) {
            builder.addGsubPause(ArabicShaper::fallback);
        }
        builder.enable("calt", ShapePlan.MANUAL_ZWJ);
        if (!builder.has("rclt")) {
            builder.addGsubPause(null);
        }
        builder.enable("liga", ShapePlan.MANUAL_ZWJ);
        builder.enable("clig", ShapePlan.MANUAL_ZWJ);
        builder.enable("mset", ShapePlan.MANUAL_ZWJ);
    }

    /**
     * The data of a plan: the joining masks and, for a font without the joining features, the fallback.
     *
     * @param masks the masks of {@link #masks(ShapePlan)}
     * @param fallback the fallback lookups, or {@code null}
     */
    private record Plan(int[] masks, ArabicFallback fallback) {
    }

    @Override
    Object planData(ShapePlan plan) throws MediaException.Malformed {
        // HarfBuzz falls back when every joining feature of Arabic but the Syriac ones is missing
        var fallback = plan.script == Character.UnicodeScript.ARABIC;
        for (var feature : FEATURES) {
            fallback &= feature.endsWith("2") || feature.endsWith("3") || plan.needsFallback(feature);
        }
        return new Plan(masks(plan), fallback ? ArabicFallback.of(plan) : null);
    }

    /**
     * Applies the fallback presentation forms, when the plan has them.
     */
    private static void fallback(ShapePlan plan, ShapeBuffer buffer) throws MediaException.Malformed,
            MediaException.LimitExceeded {
        var fallback = ((Plan) plan.data).fallback();
        if (fallback != null) {
            fallback.apply(buffer, plan.rightToLeft);
        }
    }

    /**
     * {@return the mask of each joining action in a plan, the last for no action}
     *
     * @param plan the compiled plan whose feature masks are read
     */
    static int[] masks(ShapePlan plan) {
        var masks = new int[NONE + 1];
        for (var index = 0; index < FEATURES.length; index++) {
            masks[index] = plan.oneMask(FEATURES[index]);
        }
        return masks;
    }

    @Override
    void setupMasks(ShapePlan plan, ShapeBuffer buffer) {
        setupJoining(buffer, ((Plan) plan.data).masks(), plan.script);
    }

    /**
     * Sets the joining form masks of a run.
     *
     * @param buffer the characters
     * @param masks the mask of each action
     * @param script the run's script
     */
    static void setupJoining(ShapeBuffer buffer, int[] masks, Character.UnicodeScript script) {
        var actions = new int[buffer.length];
        var previous = -1;
        var state = 0;
        for (var index = 0; index < buffer.length; index++) {
            var type = joiningType(buffer.codePoints[index], buffer.generalCategories[index]);
            if (type == T) {
                actions[index] = NONE;
                continue;
            }
            var entry = STATES[state][type];
            if (entry[0] != NONE && previous >= 0) {
                actions[previous] = entry[0];
            }
            actions[index] = entry[1];
            previous = index;
            state = entry[2];
        }
        if (script == Character.UnicodeScript.MONGOLIAN) {
            for (var index = 1; index < buffer.length; index++) {
                var codePoint = buffer.codePoints[index];
                if (codePoint >= 0x180B && codePoint <= 0x180D || codePoint == 0x180F) {
                    actions[index] = actions[index - 1];
                }
            }
        }
        for (var index = 0; index < buffer.length; index++) {
            buffer.masks[index] |= masks[actions[index]];
        }
    }

    /**
     * {@return the joining type of a character, as a column of the state machine}
     */
    private static int joiningType(int codePoint, int generalCategory) {
        if (codePoint == 0x710) {
            return ALAPH;
        }
        if (codePoint == 0x715 || codePoint == 0x716 || codePoint == 0x72A || codePoint == 0x72F) {
            return DALATH_RISH;
        }
        var type = JOINING.get(codePoint);
        if (type == null) {
            return generalCategory == Character.NON_SPACING_MARK || generalCategory == Character.ENCLOSING_MARK
                    || generalCategory == Character.FORMAT ? T : U;
        }
        return switch (type) {
            case 'R' -> R;
            case 'L' -> L;
            case 'D', 'C' -> D;
            case 'T' -> T;
            default -> U;
        };
    }

    @Override
    void reorderMarks(ShapePlan plan, ShapeBuffer buffer, int start, int end) {
        var index = start;
        for (var combiningClass = 220; combiningClass <= 230; combiningClass += 10) {
            while (index < end && buffer.combiningClass(index) < combiningClass) {
                index++;
            }
            if (index == end) {
                break;
            }
            if (buffer.combiningClass(index) > combiningClass) {
                continue;
            }
            var last = index;
            while (last < end && buffer.combiningClass(last) == combiningClass
                    && java.util.Arrays.binarySearch(MODIFIER_MARKS, buffer.codePoints[last]) >= 0) {
                last++;
            }
            if (index == last) {
                continue;
            }
            buffer.mergeClusters(start, last);
            for (var moved = 0; moved < last - index; moved++) {
                buffer.move(index + moved, start + moved);
            }
            var newStart = start + last - index;
            var newClass = combiningClass == 220 ? 25 : 26;
            while (start < newStart) {
                buffer.combiningClasses[start] = (byte) newClass;
                start++;
            }
            index = last;
        }
    }

    private static Map<Integer, Character> loadJoining() {
        var map = new HashMap<Integer, Character>();
        for (var fields : read("arabic-joining.tsv")) {
            var first = Integer.parseInt(fields[0], 16);
            var last = Integer.parseInt(fields[1], 16);
            for (var codePoint = first; codePoint <= last; codePoint++) {
                map.put(codePoint, fields[2].charAt(0));
            }
        }
        return Map.copyOf(map);
    }
}

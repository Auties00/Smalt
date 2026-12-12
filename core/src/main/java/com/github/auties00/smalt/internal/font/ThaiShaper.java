/* Ports HarfBuzz 15.0.0 (hb-ot-shaper-thai.cc). Copyright the HarfBuzz authors (COPYING); "Old MIT" License.
 * Modified for Smalt. */
package com.github.auties00.smalt.internal.font;

import com.github.auties00.smalt.exception.MediaException;

/**
 * Shapes Thai and Lao as HarfBuzz's (MIT License) Thai shaper does: each SARA AM is decomposed into
 * NIKHAHIT and SARA AA, and the NIKHAHIT moves back over the above-base marks before it to sit right after
 * the base, as Uniscribe does. For a Thai run in a font whose {@code GSUB} lacks the Thai script, the marks
 * are positioned through the private-use glyphs of the Windows and Mac Thai fonts
 * (<a href="https://linux.thai.net/~thep/th-otf/shaping.html">Thai shaping</a>): above-base marks shifted
 * left after a consonant with an ascender, tone marks shifted down where no above-base vowel takes their
 * place, below-base marks shifted down after a consonant with a descender, and YO YING and THO THAN
 * without their descenders before a below-base vowel.
 */
final class ThaiShaper extends ComplexShaper {
    static final ThaiShaper INSTANCE = new ThaiShaper();

    private ThaiShaper() {
    }

    @Override
    boolean fallbackPosition() {
        return false;
    }

    // the consonant types: normal, with an ascender, with a removable descender, with a strict descender
    private static final int NC = 0;
    private static final int AC = 1;
    private static final int RC = 2;
    private static final int DC = 3;
    private static final int NOT_CONSONANT = 4;

    // the mark types: above-base vowel, below-base vowel, tone
    private static final int AV = 0;
    private static final int BV = 1;
    private static final int TONE = 2;
    private static final int NOT_MARK = 3;

    // the actions: none, shift down, shift left, shift down-left, remove the descender of the base
    private static final int NOP = 0;
    private static final int SD = 1;
    private static final int SL = 2;
    private static final int SDL = 3;
    private static final int RD = 4;

    private static final int[] ABOVE_START = {0, 1, 0, 0, 3};
    private static final int[] BELOW_START = {0, 0, 1, 2, 2};

    /**
     * The above-base state machine: per state and mark type, the action and the next state.
     */
    private static final int[][][] ABOVE = {
            {{NOP, 3}, {NOP, 0}, {SD, 3}},
            {{SL, 2}, {NOP, 1}, {SDL, 2}},
            {{NOP, 3}, {NOP, 2}, {SL, 3}},
            {{NOP, 3}, {NOP, 3}, {NOP, 3}}
    };

    /**
     * The below-base state machine: per state and mark type, the action and the next state.
     */
    private static final int[][][] BELOW = {
            {{NOP, 0}, {NOP, 2}, {NOP, 0}},
            {{NOP, 1}, {RD, 2}, {NOP, 1}},
            {{NOP, 2}, {SD, 2}, {NOP, 2}}
    };

    /**
     * The private-use characters of each action: character, Windows form, Mac form.
     */
    private static final int[][] SD_FORMS = {{0x0E48, 0xF70A, 0xF88B}, {0x0E49, 0xF70B, 0xF88E},
            {0x0E4A, 0xF70C, 0xF891}, {0x0E4B, 0xF70D, 0xF894}, {0x0E4C, 0xF70E, 0xF897}, {0x0E38, 0xF718, 0xF89B},
            {0x0E39, 0xF719, 0xF89C}, {0x0E3A, 0xF71A, 0xF89D}};
    private static final int[][] SDL_FORMS = {{0x0E48, 0xF705, 0xF88C}, {0x0E49, 0xF706, 0xF88F},
            {0x0E4A, 0xF707, 0xF892}, {0x0E4B, 0xF708, 0xF895}, {0x0E4C, 0xF709, 0xF898}};
    private static final int[][] SL_FORMS = {{0x0E48, 0xF713, 0xF88A}, {0x0E49, 0xF714, 0xF88D},
            {0x0E4A, 0xF715, 0xF890}, {0x0E4B, 0xF716, 0xF893}, {0x0E4C, 0xF717, 0xF896}, {0x0E31, 0xF710, 0xF884},
            {0x0E34, 0xF701, 0xF885}, {0x0E35, 0xF702, 0xF886}, {0x0E36, 0xF703, 0xF887}, {0x0E37, 0xF704, 0xF888},
            {0x0E47, 0xF712, 0xF889}, {0x0E4D, 0xF711, 0xF899}};
    private static final int[][] RD_FORMS = {{0x0E0D, 0xF70F, 0xF89A}, {0x0E10, 0xF700, 0xF89E}};

    private static int consonantType(int codePoint) {
        if (codePoint == 0x0E1B || codePoint == 0x0E1D || codePoint == 0x0E1F) {
            return AC;
        }
        if (codePoint == 0x0E0D || codePoint == 0x0E10) {
            return RC;
        }
        if (codePoint == 0x0E0E || codePoint == 0x0E0F) {
            return DC;
        }
        return codePoint >= 0x0E01 && codePoint <= 0x0E2E ? NC : NOT_CONSONANT;
    }

    private static int markType(int codePoint) {
        if (codePoint == 0x0E31 || codePoint >= 0x0E34 && codePoint <= 0x0E37 || codePoint == 0x0E47
                || codePoint >= 0x0E4D && codePoint <= 0x0E4E) {
            return AV;
        }
        if (codePoint >= 0x0E38 && codePoint <= 0x0E3A) {
            return BV;
        }
        return codePoint >= 0x0E48 && codePoint <= 0x0E4C ? TONE : NOT_MARK;
    }

    /**
     * {@return the private-use form of a character for an action the font has, or the character}
     */
    private static int puaForm(TrueTypeFont font, int codePoint, int action) throws MediaException.Malformed {
        var forms = switch (action) {
            case SD -> SD_FORMS;
            case SDL -> SDL_FORMS;
            case SL -> SL_FORMS;
            case RD -> RD_FORMS;
            default -> null;
        };
        if (forms == null) {
            return codePoint;
        }
        for (var form : forms) {
            if (form[0] == codePoint) {
                if (font.glyph(form[1]) != 0) {
                    return form[1];
                }
                if (font.glyph(form[2]) != 0) {
                    return form[2];
                }
                break;
            }
        }
        return codePoint;
    }

    /**
     * Replaces the marks (and bases losing their descender) by the private-use forms their positions call
     * for, keeping their Unicode properties.
     */
    private static void puaShaping(TrueTypeFont font, ShapeBuffer buffer) throws MediaException.Malformed {
        var above = ABOVE_START[NOT_CONSONANT];
        var below = BELOW_START[NOT_CONSONANT];
        var base = 0;
        for (var index = 0; index < buffer.length; index++) {
            var mark = markType(buffer.codePoints[index]);
            if (mark == NOT_MARK) {
                var consonant = consonantType(buffer.codePoints[index]);
                above = ABOVE_START[consonant];
                below = BELOW_START[consonant];
                base = index;
                continue;
            }
            var aboveEdge = ABOVE[above][mark];
            var belowEdge = BELOW[below][mark];
            above = aboveEdge[1];
            below = belowEdge[1];
            var action = aboveEdge[0] != NOP ? aboveEdge[0] : belowEdge[0];
            if (action == RD) {
                buffer.codePoints[base] = puaForm(font, buffer.codePoints[base], action);
            } else {
                buffer.codePoints[index] = puaForm(font, buffer.codePoints[index], action);
            }
        }
    }

    private static boolean isSaraAm(int codePoint) {
        return (codePoint & ~0x80) == 0x0E33;
    }

    private static boolean isAboveBaseMark(int codePoint) {
        var thai = codePoint & ~0x80;
        return thai >= 0x0E34 && thai <= 0x0E37 || thai >= 0x0E47 && thai <= 0x0E4E || thai == 0x0E31
                || thai == 0x0E3B;
    }

    @Override
    void preprocessText(ShapePlan plan, ShapeBuffer buffer) throws MediaException.Malformed {
        for (var index = 0; index < buffer.length; index++) {
            var codePoint = buffer.codePoints[index];
            if (!isSaraAm(codePoint)) {
                continue;
            }
            // decompose into NIKHAHIT and SARA AA
            buffer.duplicate(index, 1);
            buffer.codePoints[index] = codePoint - 0x0E33 + 0x0E4D;
            Shaper.setUnicodeProps(buffer, index);
            buffer.unicodeFlags[index] |= ShapeBuffer.CONTINUATION;
            buffer.generalCategories[index] = Character.NON_SPACING_MARK;
            buffer.codePoints[index + 1] = codePoint - 1;
            Shaper.setUnicodeProps(buffer, index + 1);
            var end = index + 2;
            var start = index;
            while (start > 0 && isAboveBaseMark(buffer.codePoints[start - 1])) {
                start--;
            }
            if (start + 2 < end) {
                buffer.mergeClusters(start, end);
                buffer.move(index, start);
            }
            if (start > 0) {
                buffer.mergeClusters(start - 1, end);
            }
            index = end - 1;
        }
        if (plan.script == Character.UnicodeScript.THAI && !plan.foundScripts[0]) {
            puaShaping(plan.layout.font(), buffer);
        }
    }
}

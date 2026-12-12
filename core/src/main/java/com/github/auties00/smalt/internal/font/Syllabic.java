/* Ports HarfBuzz 15.0.0 (hb-ot-shaper-syllabic.cc, hb-ot-shaper-vowel-constraints.cc). Copyright the HarfBuzz
 * authors (COPYING); "Old MIT" License. Modified for Smalt. */
package com.github.auties00.smalt.internal.font;

import com.github.auties00.smalt.exception.MediaException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The parts the syllable-based shapers (Indic, Khmer, Myanmar and the Universal Shaping Engine) share,
 * ported from HarfBuzz (MIT License): the shaping categories of characters, the iteration over
 * syllables, the dotted circles inserted into broken syllables and into the vowel sequences Microsoft's
 * Universal Shaping Engine specification prohibits.
 */
final class Syllabic {
    /**
     * The dotted circle a broken syllable is completed with.
     */
    static final int DOTTED_CIRCLE = 0x25CC;

    private static final int[] INDIC_STARTS;
    private static final int[] INDIC_ENDS;
    private static final int[] INDIC_VALUES;
    private static final int[] USE_STARTS;
    private static final int[] USE_ENDS;
    private static final int[] USE_VALUES;
    private static final Map<Integer, List<int[]>> CONSTRAINTS = new HashMap<>();

    static {
        var indic = ComplexShaper.read("indic-categories.tsv");
        INDIC_STARTS = new int[indic.size()];
        INDIC_ENDS = new int[indic.size()];
        INDIC_VALUES = new int[indic.size()];
        for (var index = 0; index < indic.size(); index++) {
            var row = indic.get(index);
            INDIC_STARTS[index] = Integer.parseInt(row[0], 16);
            INDIC_ENDS[index] = Integer.parseInt(row[1], 16);
            INDIC_VALUES[index] = Integer.parseInt(row[2]) | Integer.parseInt(row[3]) << 8;
        }
        var use = ComplexShaper.read("use-categories.tsv");
        USE_STARTS = new int[use.size()];
        USE_ENDS = new int[use.size()];
        USE_VALUES = new int[use.size()];
        for (var index = 0; index < use.size(); index++) {
            var row = use.get(index);
            USE_STARTS[index] = Integer.parseInt(row[0], 16);
            USE_ENDS[index] = Integer.parseInt(row[1], 16);
            USE_VALUES[index] = Integer.parseInt(row[2]);
        }
        for (var row : ComplexShaper.read("vowel-constraints.tsv")) {
            var parts = row[0].split(" ");
            var sequence = new int[parts.length];
            for (var index = 0; index < parts.length; index++) {
                sequence[index] = Integer.parseInt(parts[index], 16);
            }
            CONSTRAINTS.computeIfAbsent(sequence[0], ignored -> new ArrayList<>()).add(sequence);
        }
        // a sequence that starts another one takes its place, as in HarfBuzz's generated matcher
        for (var sequences : CONSTRAINTS.values()) {
            sequences.sort(java.util.Comparator.comparingInt(sequence -> sequence.length));
        }
    }

    private Syllabic() {
        throw new AssertionError();
    }

    /**
     * {@return the Indic category of a character in the low byte and its position in the next}
     *
     * @param codePoint the character
     */
    static int indicCategories(int codePoint) {
        var index = find(INDIC_STARTS, INDIC_ENDS, codePoint);
        return index < 0 ? 14 << 8 : INDIC_VALUES[index];
    }

    /**
     * {@return the Universal Shaping Engine category of a character}
     *
     * @param codePoint the character
     */
    static int useCategory(int codePoint) {
        var index = find(USE_STARTS, USE_ENDS, codePoint);
        return index < 0 ? 0 : USE_VALUES[index];
    }

    private static int find(int[] starts, int[] ends, int codePoint) {
        var index = Arrays.binarySearch(starts, codePoint);
        if (index < 0) {
            index = -index - 2;
        }
        return index >= 0 && codePoint <= ends[index] ? index : -1;
    }

    /**
     * {@return the end of the syllable that starts at a glyph}
     *
     * @param buffer the glyphs
     * @param start the first glyph of the syllable
     */
    static int syllableEnd(ShapeBuffer buffer, int start) {
        var syllable = buffer.syllables[start];
        var end = start + 1;
        while (end < buffer.length && buffer.syllables[end] == syllable) {
            end++;
        }
        return end;
    }

    /**
     * Numbers the syllables a machine finds, as HarfBuzz numbers them: a serial from 1 to 15 in the high
     * bits and the type in the low four.
     *
     * @param buffer the glyphs, whose categories the machine reads
     * @param machine the state machine of the script's syllables
     */
    static void findSyllables(ShapeBuffer buffer, SyllableMachine machine) {
        var categories = new int[buffer.length];
        for (var index = 0; index < buffer.length; index++) {
            categories[index] = buffer.categories[index];
        }
        assign(buffer, machine.scan(categories, buffer.length), null);
    }

    /**
     * Numbers syllables found over a subset of the glyphs.
     *
     * @param buffer the glyphs
     * @param syllables the syllables, as positions of the subset
     * @param positions the glyph of each position of the subset, or {@code null} for all glyphs
     */
    static void assign(ShapeBuffer buffer, List<int[]> syllables, int[] positions) {
        var serial = 1;
        for (var syllable : syllables) {
            var start = positions == null ? syllable[0] : positions[syllable[0]];
            var end = positions == null ? syllable[1]
                    : syllable[1] < positions.length ? positions[syllable[1]] : buffer.length;
            for (var index = start; index < end; index++) {
                buffer.syllables[index] = serial << 4 | syllable[2];
            }
            serial++;
            if (serial == 16) {
                serial = 1;
            }
        }
    }

    /**
     * Inserts a dotted circle at the start of each broken syllable, after a repha.
     *
     * @param plan the plan the glyphs are shaped with
     * @param buffer the glyphs
     * @param brokenType the syllable type of broken syllables
     * @param category the category the dotted circle gets
     * @param rephaCategory the category of a repha it goes after, -1 for none
     * @param position the position the dotted circle gets, -1 to keep 0
     */
    static void insertDottedCircles(ShapePlan plan, ShapeBuffer buffer, int brokenType, int category,
                                    int rephaCategory, int position) throws MediaException.Malformed {
        var broken = false;
        for (var index = 0; index < buffer.length && !broken; index++) {
            broken = (buffer.syllables[index] & 0x0F) == brokenType;
        }
        if (!broken) {
            return;
        }
        var glyph = plan.layout.font().glyph(DOTTED_CIRCLE);
        if (glyph == 0) {
            return;
        }
        var lastSyllable = 0;
        for (var index = 0; index < buffer.length; index++) {
            var syllable = buffer.syllables[index];
            if (lastSyllable == syllable || (syllable & 0x0F) != brokenType) {
                continue;
            }
            lastSyllable = syllable;
            var at = index;
            if (rephaCategory >= 0) {
                while (at < buffer.length && buffer.syllables[at] == lastSyllable
                        && buffer.categories[at] == rephaCategory) {
                    at++;
                }
            }
            var cluster = buffer.clusters[index];
            var mask = buffer.masks[index];
            buffer.insertAt(at);
            buffer.codePoints[at] = DOTTED_CIRCLE;
            buffer.glyphs[at] = glyph;
            buffer.clusters[at] = cluster;
            buffer.masks[at] = mask;
            buffer.syllables[at] = lastSyllable;
            buffer.categories[at] = (byte) category;
            buffer.positions[at] = (byte) Math.max(0, position);
            buffer.props[at] = 0;
            buffer.ligatures[at] = 0;
            buffer.generalCategories[at] = Character.CONTROL;
            buffer.unicodeFlags[at] = 0;
            buffer.combiningClasses[at] = 0;
            index = at;
        }
    }

    /**
     * Inserts a dotted circle before the last character of each vowel sequence the Universal Shaping
     * Engine specification prohibits.
     *
     * @param plan the plan, whose script selects the sequences
     * @param buffer the characters
     */
    static void vowelConstraints(ShapePlan plan, ShapeBuffer buffer) {
        for (var index = 0; index + 1 < buffer.length; index++) {
            var candidates = CONSTRAINTS.get(buffer.codePoints[index]);
            if (candidates == null) {
                continue;
            }
            for (var sequence : candidates) {
                if (index + sequence.length > buffer.length) {
                    continue;
                }
                var matched = true;
                for (var step = 1; step < sequence.length && matched; step++) {
                    matched = buffer.codePoints[index + step] == sequence[step];
                }
                if (!matched || Character.UnicodeScript.of(sequence[0]) != plan.script) {
                    continue;
                }
                var last = index + sequence.length - 1;
                buffer.duplicate(last, 1);
                buffer.codePoints[last] = DOTTED_CIRCLE;
                Shaper.setUnicodeProps(buffer, last);
                buffer.unicodeFlags[last] &= ~ShapeBuffer.CONTINUATION;
                index = last + 1;
                break;
            }
        }
    }

    /**
     * {@return whether a general category is in HarfBuzz's range from format to non-spacing mark: the
     * letters, marks, format, unassigned, private-use and surrogate characters}
     *
     * @param type the general category ({@link Character#getType(int)})
     */
    static boolean isLetterMarkOrFormat(int type) {
        return switch (type) {
            case Character.FORMAT, Character.UNASSIGNED, Character.PRIVATE_USE, Character.SURROGATE,
                 Character.LOWERCASE_LETTER, Character.MODIFIER_LETTER, Character.OTHER_LETTER,
                 Character.TITLECASE_LETTER, Character.UPPERCASE_LETTER, Character.COMBINING_SPACING_MARK,
                 Character.ENCLOSING_MARK, Character.NON_SPACING_MARK -> true;
            default -> false;
        };
    }
}

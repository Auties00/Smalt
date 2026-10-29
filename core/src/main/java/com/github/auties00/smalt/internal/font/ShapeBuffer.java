/* Ports HarfBuzz 15.0.0 (hb-buffer.cc, hb-ot-layout.hh). Copyright the HarfBuzz authors (COPYING); "Old MIT"
 * License. Modified for Smalt. */
package com.github.auties00.smalt.internal.font;

import java.util.Arrays;

/**
 * Holds a run of glyphs while it is shaped: the glyph of each position, the character it came from and
 * its cluster, the features that apply to it, its glyph and ligature properties, the syllable and
 * shaping category a complex-script shaper gives it and, after positioning, its advance, offset and
 * attachment.
 *
 * <p>Positions are in logical order; advances and offsets are in design units, y up. The bookkeeping
 * follows HarfBuzz's (MIT License) glyph info: the glyph properties hold the {@code GDEF} class bits
 * and whether the glyph was substituted, ligated or multiplied, and the ligature properties hold a
 * ligature number with either the component count of a ligature glyph or the component a mark sits on.
 * An instance is not thread-safe.
 */
public final class ShapeBuffer {
    /**
     * The attachment of a mark to an earlier glyph.
     */
    static final byte ATTACH_MARK = 1;

    /**
     * The cursive attachment of a glyph to a neighbor.
     */
    static final byte ATTACH_CURSIVE = 2;

    /**
     * The glyph property bits: the {@code GDEF} classes, as lookup flags name them.
     */
    static final int BASE_GLYPH = 0x02;
    static final int LIGATURE = 0x04;
    static final int MARK = 0x08;

    /**
     * The glyph property bits a substitution sets.
     */
    static final int SUBSTITUTED = 0x10;
    static final int LIGATED = 0x20;
    static final int MULTIPLIED = 0x40;

    /**
     * The glyph property bits kept when a substitution reclassifies a glyph.
     */
    static final int PRESERVE = SUBSTITUTED | LIGATED | MULTIPLIED;

    /**
     * The ligature property bit of a ligature glyph (as opposed to a mark or component).
     */
    static final int LIGATURE_BASE = 0x10;

    /**
     * The Unicode property bit of a default-ignorable character.
     */
    static final byte IGNORABLE = 1;

    /**
     * The Unicode property bit of a default-ignorable character lookups do not skip in {@code GSUB}.
     */
    static final byte HIDDEN = 2;

    /**
     * The Unicode property bit of a character that continues the grapheme before it.
     */
    static final byte CONTINUATION = 4;

    int length;
    int[] glyphs;
    int[] clusters;
    int[] codePoints;
    int[] masks;

    /**
     * The glyph properties: the class bits, plus {@link #SUBSTITUTED}, {@link #LIGATED} and
     * {@link #MULTIPLIED}; the mark attachment class in bits 8 to 15.
     */
    int[] props;

    /**
     * The ligature properties: the ligature number in bits 5 to 7, {@link #LIGATURE_BASE} for a ligature
     * glyph, and the component count of a ligature glyph or the component a glyph sits on in bits 0 to 3.
     */
    int[] ligatures;

    /**
     * The syllable of each glyph: its serial number in bits 4 to 7 and its type in bits 0 to 3, as a
     * complex-script shaper numbers them; 0 outside such a shaper.
     */
    int[] syllables;

    /**
     * The shaping category a complex-script shaper gives each glyph.
     */
    byte[] categories;

    /**
     * The position class a complex-script shaper gives each glyph, or another value it keeps.
     */
    byte[] positions;

    /**
     * The modified combining class of each character, as the normalizer sorts them.
     */
    byte[] combiningClasses;

    /**
     * The general category of each character ({@link Character#getType(int)}).
     */
    byte[] generalCategories;

    /**
     * The Unicode property bits of each character: {@link #IGNORABLE}, {@link #HIDDEN} and
     * {@link #CONTINUATION}.
     */
    byte[] unicodeFlags;

    double[] xAdvances;
    double[] yAdvances;
    double[] xOffsets;
    double[] yOffsets;

    /**
     * The relative index of the glyph each glyph is attached to, 0 for none.
     */
    int[] attachChains;

    byte[] attachTypes;

    /**
     * The serial the ligature numbers are drawn from.
     */
    int serial;

    /**
     * Constructs a buffer of characters, each its own cluster, with no feature masks.
     *
     * @param codePoints the code points, in logical order
     * @param clusters the cluster of each code point, non-decreasing
     */
    public ShapeBuffer(int[] codePoints, int[] clusters) {
        if (codePoints.length != clusters.length) {
            throw new IllegalArgumentException("one cluster per code point is needed");
        }
        allocate(Math.max(8, codePoints.length));
        length = codePoints.length;
        System.arraycopy(codePoints, 0, this.codePoints, 0, length);
        System.arraycopy(clusters, 0, this.clusters, 0, length);
    }

    /**
     * {@return the number of glyphs}
     */
    public int length() {
        return length;
    }

    /**
     * {@return the glyph at a position, or -1 when the character is shaped without a glyph}
     *
     * @param index the position
     */
    public int glyph(int index) {
        return glyphs[index];
    }

    /**
     * {@return the cluster of the glyph at a position}
     *
     * @param index the position
     */
    public int cluster(int index) {
        return clusters[index];
    }

    /**
     * {@return the horizontal advance of a glyph, in design units}
     *
     * @param index the position
     */
    public double xAdvance(int index) {
        return xAdvances[index];
    }

    /**
     * {@return the vertical advance of a glyph, in design units, y up}
     *
     * @param index the position
     */
    public double yAdvance(int index) {
        return yAdvances[index];
    }

    /**
     * {@return the horizontal offset of a glyph from its pen position, in design units}
     *
     * @param index the position
     */
    public double xOffset(int index) {
        return xOffsets[index];
    }

    /**
     * {@return the vertical offset of a glyph from its pen position, in design units, y up}
     *
     * @param index the position
     */
    public double yOffset(int index) {
        return yOffsets[index];
    }

    /**
     * Reverses the glyphs, into visual order for a right-to-left run.
     */
    public void reverse() {
        reverse(0, length);
    }

    /**
     * Reverses a range of glyphs.
     *
     * @param start the first glyph
     * @param end the end of the range
     */
    void reverse(int start, int end) {
        for (int low = start, high = end - 1; low < high; low++, high--) {
            swap(low, high);
        }
    }

    private void allocate(int capacity) {
        glyphs = new int[capacity];
        clusters = new int[capacity];
        codePoints = new int[capacity];
        masks = new int[capacity];
        props = new int[capacity];
        ligatures = new int[capacity];
        syllables = new int[capacity];
        categories = new byte[capacity];
        positions = new byte[capacity];
        combiningClasses = new byte[capacity];
        generalCategories = new byte[capacity];
        unicodeFlags = new byte[capacity];
        xAdvances = new double[capacity];
        yAdvances = new double[capacity];
        xOffsets = new double[capacity];
        yOffsets = new double[capacity];
        attachChains = new int[capacity];
        attachTypes = new byte[capacity];
    }

    private Object[] arrays() {
        return new Object[]{glyphs, clusters, codePoints, masks, props, ligatures, syllables, categories, positions,
                combiningClasses, generalCategories, unicodeFlags, xAdvances, yAdvances, xOffsets, yOffsets,
                attachChains, attachTypes};
    }

    /**
     * Makes room for more glyphs.
     *
     * @param extra the number of glyphs to add
     */
    void ensure(int extra) {
        var needed = length + extra;
        if (needed <= glyphs.length) {
            return;
        }
        var capacity = Math.max(needed, 2 * glyphs.length);
        glyphs = Arrays.copyOf(glyphs, capacity);
        clusters = Arrays.copyOf(clusters, capacity);
        codePoints = Arrays.copyOf(codePoints, capacity);
        masks = Arrays.copyOf(masks, capacity);
        props = Arrays.copyOf(props, capacity);
        ligatures = Arrays.copyOf(ligatures, capacity);
        syllables = Arrays.copyOf(syllables, capacity);
        categories = Arrays.copyOf(categories, capacity);
        positions = Arrays.copyOf(positions, capacity);
        combiningClasses = Arrays.copyOf(combiningClasses, capacity);
        generalCategories = Arrays.copyOf(generalCategories, capacity);
        unicodeFlags = Arrays.copyOf(unicodeFlags, capacity);
        xAdvances = Arrays.copyOf(xAdvances, capacity);
        yAdvances = Arrays.copyOf(yAdvances, capacity);
        xOffsets = Arrays.copyOf(xOffsets, capacity);
        yOffsets = Arrays.copyOf(yOffsets, capacity);
        attachChains = Arrays.copyOf(attachChains, capacity);
        attachTypes = Arrays.copyOf(attachTypes, capacity);
    }

    /**
     * Opens a gap of copies of a glyph after it.
     *
     * @param index the glyph
     * @param count the number of copies
     */
    void duplicate(int index, int count) {
        ensure(count);
        var tail = length - index - 1;
        for (var array : arrays()) {
            System.arraycopy(array, index + 1, array, index + 1 + count, tail);
            for (var copy = index + 1; copy <= index + count; copy++) {
                System.arraycopy(array, index, array, copy, 1);
            }
        }
        length += count;
    }

    /**
     * Appends a copy of a glyph of another buffer.
     *
     * @param source the buffer copied from
     * @param index the glyph copied
     */
    void append(ShapeBuffer source, int index) {
        ensure(1);
        var targets = arrays();
        var sources = source.arrays();
        for (var array = 0; array < targets.length; array++) {
            System.arraycopy(sources[array], index, targets[array], length, 1);
        }
        length++;
    }

    /**
     * Replaces this buffer's glyphs with another buffer's.
     *
     * @param other the buffer whose arrays this buffer takes over
     */
    void assign(ShapeBuffer other) {
        length = other.length;
        glyphs = other.glyphs;
        clusters = other.clusters;
        codePoints = other.codePoints;
        masks = other.masks;
        props = other.props;
        ligatures = other.ligatures;
        syllables = other.syllables;
        categories = other.categories;
        positions = other.positions;
        combiningClasses = other.combiningClasses;
        generalCategories = other.generalCategories;
        unicodeFlags = other.unicodeFlags;
        xAdvances = other.xAdvances;
        yAdvances = other.yAdvances;
        xOffsets = other.xOffsets;
        yOffsets = other.yOffsets;
        attachChains = other.attachChains;
        attachTypes = other.attachTypes;
    }

    /**
     * Opens a gap of one glyph at a position, shifting the glyphs from there on; the gap holds a copy of
     * the glyph that was there, if any, for the caller to overwrite.
     *
     * @param at the position
     */
    void insertAt(int at) {
        ensure(1);
        for (var array : arrays()) {
            System.arraycopy(array, at, array, at + 1, length - at);
        }
        length++;
    }

    /**
     * Removes a glyph.
     *
     * @param index the glyph
     */
    void remove(int index) {
        var tail = length - index - 1;
        for (var array : arrays()) {
            System.arraycopy(array, index + 1, array, index, tail);
        }
        length--;
    }

    /**
     * Moves a glyph to another position, shifting the glyphs between.
     *
     * @param from the glyph
     * @param to its new position
     */
    void move(int from, int to) {
        if (from < to) {
            for (var index = from; index < to; index++) {
                swap(index, index + 1);
            }
        } else {
            for (var index = from; index > to; index--) {
                swap(index, index - 1);
            }
        }
    }

    /**
     * Swaps two glyphs with all their bookkeeping.
     *
     * @param a the first glyph
     * @param b the second glyph
     */
    void swap(int a, int b) {
        swap(glyphs, a, b);
        swap(clusters, a, b);
        swap(codePoints, a, b);
        swap(masks, a, b);
        swap(props, a, b);
        swap(ligatures, a, b);
        swap(syllables, a, b);
        swap(attachChains, a, b);
        swap(categories, a, b);
        swap(positions, a, b);
        swap(combiningClasses, a, b);
        swap(generalCategories, a, b);
        swap(unicodeFlags, a, b);
        swap(attachTypes, a, b);
        swap(xAdvances, a, b);
        swap(yAdvances, a, b);
        swap(xOffsets, a, b);
        swap(yOffsets, a, b);
    }

    private static void swap(int[] values, int a, int b) {
        var value = values[a];
        values[a] = values[b];
        values[b] = value;
    }

    private static void swap(byte[] values, int a, int b) {
        var value = values[a];
        values[a] = values[b];
        values[b] = value;
    }

    private static void swap(double[] values, int a, int b) {
        var value = values[a];
        values[a] = values[b];
        values[b] = value;
    }

    /**
     * Merges the clusters of a range of glyphs into the smallest of them, extended over the neighbors
     * that share a cluster with the range's ends, as HarfBuzz merges them.
     *
     * @param start the first glyph
     * @param end the end of the range
     */
    void mergeClusters(int start, int end) {
        if (end - start < 2) {
            return;
        }
        var cluster = clusters[start];
        for (var index = start + 1; index < end; index++) {
            cluster = Math.min(cluster, clusters[index]);
        }
        if (cluster != clusters[end - 1]) {
            while (end < length && clusters[end - 1] == clusters[end]) {
                end++;
            }
        }
        if (cluster != clusters[start]) {
            while (start > 0 && clusters[start - 1] == clusters[start]) {
                start--;
            }
        }
        for (var index = start; index < end; index++) {
            clusters[index] = cluster;
        }
    }

    /**
     * Removes a glyph, merging its cluster into a neighbor's when no other glyph keeps it, as HarfBuzz
     * deletes glyphs.
     *
     * @param index the glyph
     */
    void delete(int index) {
        var cluster = clusters[index];
        var survives = index + 1 < length && clusters[index + 1] == cluster
                || index > 0 && clusters[index - 1] == cluster;
        if (!survives) {
            if (index > 0) {
                if (cluster < clusters[index - 1]) {
                    var previous = clusters[index - 1];
                    for (var at = index - 1; at >= 0 && clusters[at] == previous; at--) {
                        clusters[at] = cluster;
                    }
                }
            } else if (index + 1 < length) {
                mergeClusters(index, index + 2);
            }
        }
        remove(index);
    }

    /**
     * Sorts a range of glyphs stably by their positions, merging the clusters of each glyph moved with
     * those it moved over, as HarfBuzz's buffer sort does.
     *
     * @param start the first glyph
     * @param end the end of the range
     */
    void sortByPosition(int start, int end) {
        for (var index = start + 1; index < end; index++) {
            var target = index;
            while (target > start && positions[target - 1] > positions[index]) {
                target--;
            }
            if (target == index) {
                continue;
            }
            mergeClusters(target, index + 1);
            move(index, target);
        }
    }

    /**
     * {@return a new ligature number, from 1 to 7}
     */
    int allocateLigature() {
        var id = serial++ & 7;
        return id != 0 ? id : allocateLigature();
    }

    /**
     * {@return the ligature number of a glyph, 0 for none}
     *
     * @param index the glyph
     */
    int ligatureId(int index) {
        return ligatures[index] >>> 5;
    }

    /**
     * {@return the ligature component a glyph sits on, 0 for a ligature glyph or none}
     *
     * @param index the glyph
     */
    int ligatureComponent(int index) {
        return (ligatures[index] & LIGATURE_BASE) != 0 ? 0 : ligatures[index] & 0x0F;
    }

    /**
     * {@return the number of components of a ligature glyph, 1 for other glyphs}
     *
     * @param index the glyph
     */
    int componentCount(int index) {
        return (props[index] & LIGATURE) != 0 && (ligatures[index] & LIGATURE_BASE) != 0
                ? ligatures[index] & 0x0F : 1;
    }

    /**
     * Returns the number of components a glyph counts for when it ligates again: none for a later piece
     * of a multiple substitution, which belongs to the component of the first piece.
     *
     * @param index the glyph
     * @return the component count
     */
    int componentsInLigation(int index) {
        return isMultiplied(index) && ligatureComponent(index) != 0 ? 0 : componentCount(index);
    }

    /**
     * {@return whether a glyph's character is default-ignorable and the glyph was not substituted}
     *
     * @param index the glyph
     */
    boolean isDefaultIgnorable(int index) {
        return (unicodeFlags[index] & IGNORABLE) != 0 && !isSubstituted(index);
    }

    /**
     * {@return whether a glyph's character is a mark by its general category}
     *
     * @param index the glyph
     */
    boolean isUnicodeMark(int index) {
        var type = generalCategories[index];
        return type == Character.NON_SPACING_MARK || type == Character.ENCLOSING_MARK
                || type == Character.COMBINING_SPACING_MARK;
    }

    /**
     * {@return the modified combining class of a glyph's character, 0 unless it is a mark}
     *
     * @param index the glyph
     */
    int combiningClass(int index) {
        return isUnicodeMark(index) ? combiningClasses[index] & 0xFF : 0;
    }

    /**
     * {@return whether a glyph is a mark by its glyph properties}
     *
     * @param index the glyph
     */
    boolean isMark(int index) {
        return (props[index] & MARK) != 0;
    }

    /**
     * {@return whether a glyph was formed by a ligature substitution}
     *
     * @param index the glyph
     */
    boolean isLigated(int index) {
        return (props[index] & LIGATED) != 0;
    }

    /**
     * {@return whether a glyph was formed by a multiple substitution}
     *
     * @param index the glyph
     */
    boolean isMultiplied(int index) {
        return (props[index] & MULTIPLIED) != 0;
    }

    /**
     * {@return whether a glyph was substituted}
     *
     * @param index the glyph
     */
    boolean isSubstituted(int index) {
        return (props[index] & SUBSTITUTED) != 0;
    }
}

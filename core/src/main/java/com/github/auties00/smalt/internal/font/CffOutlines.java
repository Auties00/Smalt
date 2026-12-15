package com.github.auties00.smalt.internal.font;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.limits.LimitChecks;

import java.util.Arrays;

/**
 * Reads the PostScript outlines of an OpenType font: the Type 2 charstrings of a {@code CFF} table
 * (Adobe Technical Notes #5176, "The Compact Font Format Specification", and #5177, "The Type 2
 * Charstring Format") or of a {@code CFF2} table (OpenType 1.9, "CFF2 - Compact Font Format (CFF)
 * Version 2").
 *
 * <p>Name-keyed and CID-keyed fonts are read; the outlines of a CID-keyed font use the local
 * subroutines of the font dictionary its {@code FDSelect} gives each glyph. A {@code CFF2} font is
 * read at its default instance: {@code blend} keeps its default values and drops the deltas. The
 * {@code FontMatrix} maps the outlines to the units per em of the {@code head} table. Hints are read
 * only for their count (which sizes the masks of {@code hintmask}); widths are taken from
 * {@code hmtx}. The deprecated {@code seac} form of {@code endchar} composes its base and accent from
 * the Standard Encoding through the charset.
 *
 * <p>Every offset and count is checked, the subroutine nesting is limited to the format's 10 levels
 * and the operand stack to its limit, so damaged data fails with {@link MediaException.Malformed}; the length of a
 * charstring's run, which the format does not bound, is checked against the {@link MediaLimits}.
 * Instances are immutable and thread-safe.
 */
final class CffOutlines {
    /**
     * The deepest subroutine nesting (Type 2 limit).
     */
    private static final int MAX_NESTING = 10;

    /**
     * The codes 161 to 255 of the Standard Encoding, as string identifiers (0 when unencoded); codes 32 to
     * 126 map to the identifiers 1 to 95 (TN #5176, Appendix B).
     */
    private static final int[] STANDARD_HIGH = {
            96, 97, 98, 99, 100, 101, 102, 103, 104, 105, 106, 107, 108, 109, 110, 0, // 161-176
            111, 112, 113, 114, 0, 115, 116, 117, 118, 119, 120, 121, 122, 0, 123, 0, // 177-192
            124, 125, 126, 127, 128, 129, 130, 131, 0, 132, 133, 0, 134, 135, 136, 137, // 193-208
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, // 209-224
            138, 0, 139, 0, 0, 0, 0, 140, 141, 142, 143, 0, 0, 0, 0, 0, // 225-240
            144, 0, 0, 0, 145, 0, 0, 146, 147, 148, 149, 0, 0, 0, 0 // 241-255
    };

    private final byte[] data;
    private final MediaLimits limits;
    private final boolean cff2;
    private final Index charStrings;
    private final Index globalSubrs;

    /**
     * The local subroutines of each font dictionary (one for a name-keyed font).
     */
    private final Index[] localSubrs;

    /**
     * The font dictionary of each glyph, or {@code null} for a name-keyed font.
     */
    private final int[] fdSelect;

    /**
     * The number of variation regions of each item variation data of the {@code CFF2} variation store,
     * empty for {@code CFF}.
     */
    private final int[] regionCounts;

    /**
     * The default {@code vsindex} of each font dictionary.
     */
    private final int[] defaultVsIndex;

    /**
     * The string identifier of each glyph, or {@code null} for a CID-keyed or {@code CFF2} font.
     */
    private final int[] charset;

    /**
     * The mapping from the charstring space to design units: {@code xx, xy, yx, yy, dx, dy}.
     */
    private final double[] matrix;

    private CffOutlines(byte[] data, MediaLimits limits, boolean cff2, Index charStrings, Index globalSubrs,
                        Index[] localSubrs, int[] fdSelect, int[] regionCounts, int[] defaultVsIndex, int[] charset, double[] matrix) {
        this.data = data;
        this.limits = limits;
        this.cff2 = cff2;
        this.charStrings = charStrings;
        this.globalSubrs = globalSubrs;
        this.localSubrs = localSubrs;
        this.fdSelect = fdSelect;
        this.regionCounts = regionCounts;
        this.defaultVsIndex = defaultVsIndex;
        this.charset = charset;
        this.matrix = matrix;
    }

    /**
     * Reads a {@code CFF} or {@code CFF2} table.
     *
     * @param data the font file
     * @param offset the table offset
     * @param length the table length
     * @param cff2 whether the table is {@code CFF2}
     * @param glyphCount the glyph count of {@code maxp}
     * @param unitsPerEm the units per em of {@code head}
     * @param limits the bounds of the charstrings run
     * @return the outlines
     * @throws MediaException.Malformed if the table is damaged
     * @throws MediaException.Unsupported.Feature if the input uses a feature that is not supported
     */
    static CffOutlines read(byte[] data, int offset, int length, boolean cff2, int glyphCount, int unitsPerEm,
                            MediaLimits limits) throws MediaException.Malformed, MediaException.Unsupported.Feature {
        var end = offset + length;
        if (length < 4) {
            throw new MediaException.Malformed("the CFF table is truncated");
        }
        var major = data[offset] & 0xFF;
        var headerSize = data[offset + 2] & 0xFF;
        if (major != (cff2 ? 2 : 1)) {
            throw new MediaException.Malformed("the CFF table has major version " + major);
        }
        Dict top;
        Index globalSubrs;
        var position = offset + headerSize;
        if (cff2) {
            var topLength = u16(data, offset + 3, end);
            top = Dict.parse(data, position, position + topLength, end, new int[0]);
            globalSubrs = Index.read(data, position + topLength, end, true);
        } else {
            var names = Index.read(data, position, end, false);
            var topDicts = Index.read(data, names.end, end, false);
            var strings = Index.read(data, topDicts.end, end, false);
            globalSubrs = Index.read(data, strings.end, end, false);
            if (topDicts.count < 1) {
                throw new MediaException.Malformed("the CFF table holds no font");
            }
            top = Dict.parse(data, topDicts.start(0), topDicts.end(0), end, new int[0]);
        }
        if (top.integer(12 << 8 | 6, 2) != 2) {
            throw new MediaException.Unsupported.Feature("CFF charstring type",
                    "only Type 2 charstrings are supported");
        }
        var charStringsOffset = top.integer(17, -1);
        if (charStringsOffset < 0) {
            throw new MediaException.Malformed("the CFF font has no CharStrings");
        }
        var charStrings = Index.read(data, at(offset, charStringsOffset, end), end, cff2);
        if (charStrings.count < glyphCount) {
            throw new MediaException.Malformed("the CFF font has fewer charstrings than glyphs");
        }
        var matrix = fontMatrix(top, unitsPerEm);
        int[] regionCounts = new int[0];
        if (cff2) {
            var store = top.integer(24, -1);
            if (store > 0) {
                regionCounts = variationStore(data, at(offset, store, end), end);
            }
        }
        Index[] locals;
        int[] fdSelect = null;
        int[] vsIndex;
        var fdArrayOffset = top.integer(12 << 8 | 36, -1);
        if (fdArrayOffset >= 0) {
            var fdArray = Index.read(data, at(offset, fdArrayOffset, end), end, cff2);
            if (fdArray.count < 1) {
                throw new MediaException.Malformed("the CFF FDArray is empty");
            }
            locals = new Index[fdArray.count];
            vsIndex = new int[fdArray.count];
            for (var fd = 0; fd < fdArray.count; fd++) {
                var dict = Dict.parse(data, fdArray.start(fd), fdArray.end(fd), end, regionCounts);
                var priv = privateDict(data, offset, end, dict, cff2, regionCounts);
                locals[fd] = priv == null ? null : priv.subrs;
                vsIndex[fd] = priv == null ? 0 : priv.vsIndex;
            }
            var select = top.integer(12 << 8 | 37, -1);
            if (select >= 0) {
                fdSelect = fdSelect(data, at(offset, select, end), end, glyphCount, fdArray.count);
            } else if (fdArray.count == 1) {
                fdSelect = new int[glyphCount];
            } else {
                throw new MediaException.Malformed("the CFF font has several font dictionaries and no FDSelect");
            }
        } else {
            var priv = privateDict(data, offset, end, top, cff2, regionCounts);
            locals = new Index[]{priv == null ? null : priv.subrs};
            vsIndex = new int[]{priv == null ? 0 : priv.vsIndex};
        }
        int[] charset = null;
        if (!cff2 && !top.has(12 << 8 | 30)) {
            charset = charset(data, offset, end, top.integer(15, 0), glyphCount);
        }
        return new CffOutlines(data, limits, cff2, charStrings, globalSubrs, locals, fdSelect, regionCounts, vsIndex,
                charset, matrix);
    }

    /**
     * {@return an upper estimate of the memory the outlines hold besides the file, in bytes}
     */
    long footprint() {
        return 64L * localSubrs.length + (fdSelect == null ? 0 : 4L * fdSelect.length)
                + (charset == null ? 0 : 4L * charset.length);
    }

    /**
     * Returns the outline of a glyph.
     *
     * @param glyph the glyph index, below the glyph count
     * @return the outline in design units, y up
     * @throws MediaException.Malformed if the charstring is damaged
     * @throws MediaException.LimitExceeded if it runs more than {@link MediaLimits#maxEntries()} operators and operands
     */
    GlyphPath path(int glyph) throws MediaException.Malformed, MediaException.LimitExceeded {
        var path = new GlyphPath();
        new Interpreter(path).run(glyph, 0, 0, 0);
        if (matrix == null) {
            return path;
        }
        var mapped = new GlyphPath();
        mapped.append(path, matrix[0], matrix[2], matrix[1], matrix[3], matrix[4], matrix[5]);
        return mapped;
    }

    /**
     * Returns the mapping from charstring units to design units, or {@code null} for the identity.
     *
     * @param top the top dictionary
     * @param unitsPerEm the units per em of the font
     * @return {@code xx, yx, xy, yy, dx, dy} in the PostScript order, scaled to the units per em
     */
    private static double[] fontMatrix(Dict top, int unitsPerEm) {
        var values = top.operands(12 << 8 | 7);
        if (values == null || values.length != 6) {
            return null;
        }
        var scaled = new double[6];
        for (var index = 0; index < 6; index++) {
            scaled[index] = values[index] * unitsPerEm;
        }
        if (Math.abs(scaled[0] - 1) < 1e-9 && Math.abs(scaled[3] - 1) < 1e-9 && Math.abs(scaled[1]) < 1e-9
                && Math.abs(scaled[2]) < 1e-9 && Math.abs(scaled[4]) < 1e-9 && Math.abs(scaled[5]) < 1e-9) {
            return null;
        }
        return scaled;
    }

    /**
     * Holds what a private dictionary gives the outlines.
     *
     * @param subrs the local subroutines, or {@code null}
     * @param vsIndex the default variation store index
     */
    private record Private(Index subrs, int vsIndex) {
    }

    /**
     * Reads the private dictionary a dictionary points to.
     *
     * @param data the font file
     * @param base the table offset
     * @param end the table end
     * @param dict the top or font dictionary
     * @param cff2 whether the table is {@code CFF2}
     * @param regionCounts the region counts of the variation store
     * @return the private values, or {@code null} without a private dictionary
     */
    private static Private privateDict(byte[] data, int base, int end, Dict dict, boolean cff2, int[] regionCounts)
            throws MediaException.Malformed {
        var values = dict.operands(18);
        if (values == null || values.length < 2) {
            return null;
        }
        var size = (int) values[0];
        var start = at(base, (int) values[1], end);
        if (size < 0 || start + (long) size > end) {
            throw new MediaException.Malformed("the CFF private dictionary lies outside the table");
        }
        var priv = Dict.parse(data, start, start + size, end, regionCounts);
        var subrs = priv.integer(19, -1);
        Index index = null;
        if (subrs > 0) {
            index = Index.read(data, at(start, subrs, end), end, cff2);
        }
        return new Private(index, priv.integer(22, 0));
    }

    /**
     * Reads the region count of each item variation data of a variation store.
     *
     * @param data the font file
     * @param start the store offset (its length field)
     * @param end the table end
     * @return the region counts
     */
    private static int[] variationStore(byte[] data, int start, int end) throws MediaException.Malformed {
        var store = start + 2;
        var format = u16(data, store, end);
        if (format != 1) {
            throw new MediaException.Malformed("the CFF2 variation store has format " + format);
        }
        var count = u16(data, store + 6, end);
        var counts = new int[count];
        for (var index = 0; index < count; index++) {
            var item = store + u32(data, store + 8 + 4 * index, end);
            counts[index] = u16(data, item + 4, end);
        }
        return counts;
    }

    /**
     * Reads a font dictionary select table.
     */
    private static int[] fdSelect(byte[] data, int start, int end, int glyphCount, int fdCount)
            throws MediaException.Malformed {
        var select = new int[glyphCount];
        var format = u8(data, start, end);
        switch (format) {
            case 0 -> {
                for (var glyph = 0; glyph < glyphCount; glyph++) {
                    select[glyph] = u8(data, start + 1 + glyph, end);
                }
            }
            case 3, 4 -> {
                var wide = format == 4;
                var ranges = wide ? u32(data, start + 1, end) : u16(data, start + 1, end);
                var record = start + (wide ? 5 : 3);
                var size = wide ? 6 : 3;
                for (var range = 0; range < ranges; range++) {
                    var at = record + size * range;
                    var first = wide ? u32(data, at, end) : u16(data, at, end);
                    var fd = wide ? u16(data, at + 4, end) : u8(data, at + 2, end);
                    var next = wide ? u32(data, at + size, end) : u16(data, at + size, end);
                    for (var glyph = Math.max(0, first); glyph < Math.min(next, glyphCount); glyph++) {
                        select[glyph] = fd;
                    }
                }
            }
            default -> throw new MediaException.Malformed("the CFF FDSelect has format " + format);
        }
        for (var fd : select) {
            if (fd >= fdCount) {
                throw new MediaException.Malformed("the CFF FDSelect names a missing font dictionary");
            }
        }
        return select;
    }

    /**
     * Reads the string identifier of each glyph.
     */
    private static int[] charset(byte[] data, int base, int end, int offset, int glyphCount)
            throws MediaException.Malformed {
        var sids = new int[glyphCount];
        if (offset == 0) {
            for (var glyph = 0; glyph < glyphCount; glyph++) {
                sids[glyph] = glyph;
            }
            return sids;
        }
        if (offset <= 2) {
            // the expert charsets give no Standard Encoding names, so seac finds nothing through them
            return null;
        }
        var position = at(base, offset, end);
        var format = u8(data, position++, end);
        var glyph = 1;
        while (glyph < glyphCount) {
            if (format == 0) {
                sids[glyph++] = u16(data, position, end);
                position += 2;
            } else if (format == 1 || format == 2) {
                var first = u16(data, position, end);
                var left = format == 1 ? u8(data, position + 2, end) : u16(data, position + 2, end);
                position += format == 1 ? 3 : 4;
                for (var step = 0; step <= left && glyph < glyphCount; step++) {
                    sids[glyph++] = first + step;
                }
            } else {
                throw new MediaException.Malformed("the CFF charset has format " + format);
            }
        }
        return sids;
    }

    /**
     * Returns the glyph a Standard Encoding code names.
     *
     * @param code the Standard Encoding code, from 0 to 255
     * @return the glyph, or -1
     */
    private int standardGlyph(int code) {
        if (charset == null || code < 0 || code > 255) {
            return -1;
        }
        var sid = code >= 32 && code <= 126 ? code - 31 : code >= 161 ? STANDARD_HIGH[code - 161] : 0;
        if (sid == 0) {
            return -1;
        }
        for (var glyph = 0; glyph < charset.length; glyph++) {
            if (charset[glyph] == sid) {
                return glyph;
            }
        }
        return -1;
    }

    /**
     * Runs the charstrings of a glyph into a path.
     */
    private final class Interpreter {
        private final GlyphPath path;
        private final double[] stack = new double[cff2 ? 513 : 48];
        private final double[] scratch = new double[32];
        private int depth;
        private double x;
        private double y;
        private int stems;
        private boolean widthDone;
        private boolean open;
        private int operations;
        private int vsIndex;
        private int fd;
        private boolean ended;

        /**
         * The offset at which the outline is drawn: non-zero for the accent of a {@code seac}.
         */
        private double shiftX;
        private double shiftY;

        Interpreter(GlyphPath path) {
            this.path = path;
        }

        /**
         * Runs the charstring of a glyph.
         *
         * @param glyph the glyph index whose charstring runs
         * @param dx the x shift of the drawn outline
         * @param dy the y shift of the drawn outline
         * @param seacDepth the nesting of {@code seac} components
         */
        void run(int glyph, double dx, double dy, int seacDepth) throws MediaException.Malformed,
                MediaException.LimitExceeded {
            if (glyph < 0 || glyph >= charStrings.count) {
                throw new MediaException.Malformed("CFF glyph " + glyph + " does not exist");
            }
            fd = fdSelect == null ? 0 : fdSelect[glyph];
            vsIndex = defaultVsIndex[fd];
            shiftX = dx;
            shiftY = dy;
            x = 0;
            y = 0;
            depth = 0;
            stems = 0;
            widthDone = cff2;
            open = false;
            ended = false;
            execute(charStrings.start(glyph), charStrings.end(glyph), 0, seacDepth);
        }

        private void execute(int start, int end, int nesting, int seacDepth) throws MediaException.Malformed,
                MediaException.LimitExceeded {
            var position = start;
            while (position < end && !ended) {
                LimitChecks.checkEntries(limits, ++operations, "operators and operands run for a CFF glyph");
                var b0 = data[position++] & 0xFF;
                if (b0 >= 32 || b0 == 28) {
                    double value;
                    if (b0 == 28) {
                        check(position + 2, end);
                        value = (short) ((data[position] & 0xFF) << 8 | data[position + 1] & 0xFF);
                        position += 2;
                    } else if (b0 <= 246) {
                        value = b0 - 139;
                    } else if (b0 <= 250) {
                        check(position + 1, end);
                        value = (b0 - 247) * 256 + (data[position++] & 0xFF) + 108;
                    } else if (b0 <= 254) {
                        check(position + 1, end);
                        value = -(b0 - 251) * 256 - (data[position++] & 0xFF) - 108;
                    } else {
                        check(position + 4, end);
                        var fixed = (data[position] & 0xFF) << 24 | (data[position + 1] & 0xFF) << 16
                                | (data[position + 2] & 0xFF) << 8 | data[position + 3] & 0xFF;
                        value = fixed / 65536.0;
                        position += 4;
                    }
                    push(value);
                    continue;
                }
                switch (b0) {
                    case 1, 3, 18, 23 -> {
                        stemWidth();
                        stems += depth / 2;
                        depth = 0;
                    }
                    case 19, 20 -> {
                        stemWidth();
                        stems += depth / 2;
                        depth = 0;
                        position += (stems + 7) / 8;
                        if (position > end) {
                            throw new MediaException.Malformed("a CFF hint mask is truncated");
                        }
                    }
                    case 21 -> {
                        width(2);
                        need(2);
                        moveTo(stack[depth - 2], stack[depth - 1]);
                        depth = 0;
                    }
                    case 22 -> {
                        width(1);
                        need(1);
                        moveTo(stack[depth - 1], 0);
                        depth = 0;
                    }
                    case 4 -> {
                        width(1);
                        need(1);
                        moveTo(0, stack[depth - 1]);
                        depth = 0;
                    }
                    case 5 -> {
                        for (var index = 0; index + 1 < depth; index += 2) {
                            lineTo(stack[index], stack[index + 1]);
                        }
                        depth = 0;
                    }
                    case 6, 7 -> {
                        var horizontal = b0 == 6;
                        for (var index = 0; index < depth; index++) {
                            if (horizontal) {
                                lineTo(stack[index], 0);
                            } else {
                                lineTo(0, stack[index]);
                            }
                            horizontal = !horizontal;
                        }
                        depth = 0;
                    }
                    case 8 -> {
                        for (var index = 0; index + 5 < depth; index += 6) {
                            curve(stack[index], stack[index + 1], stack[index + 2], stack[index + 3], stack[index + 4],
                                    stack[index + 5]);
                        }
                        depth = 0;
                    }
                    case 24 -> {
                        var index = 0;
                        for (; index + 7 < depth; index += 6) {
                            curve(stack[index], stack[index + 1], stack[index + 2], stack[index + 3], stack[index + 4],
                                    stack[index + 5]);
                        }
                        if (index + 1 < depth) {
                            lineTo(stack[index], stack[index + 1]);
                        }
                        depth = 0;
                    }
                    case 25 -> {
                        var index = 0;
                        for (; index + 7 < depth; index += 2) {
                            lineTo(stack[index], stack[index + 1]);
                        }
                        if (index + 5 < depth) {
                            curve(stack[index], stack[index + 1], stack[index + 2], stack[index + 3], stack[index + 4],
                                    stack[index + 5]);
                        }
                        depth = 0;
                    }
                    case 26 -> {
                        var index = 0;
                        var dx1 = 0.0;
                        if (depth % 2 == 1) {
                            dx1 = stack[0];
                            index = 1;
                        }
                        for (; index + 3 < depth; index += 4) {
                            curve(dx1, stack[index], stack[index + 1], stack[index + 2], 0, stack[index + 3]);
                            dx1 = 0;
                        }
                        depth = 0;
                    }
                    case 27 -> {
                        var index = 0;
                        var dy1 = 0.0;
                        if (depth % 2 == 1) {
                            dy1 = stack[0];
                            index = 1;
                        }
                        for (; index + 3 < depth; index += 4) {
                            curve(stack[index], dy1, stack[index + 1], stack[index + 2], stack[index + 3], 0);
                            dy1 = 0;
                        }
                        depth = 0;
                    }
                    case 30, 31 -> {
                        var horizontal = b0 == 31;
                        var index = 0;
                        while (index + 3 < depth) {
                            var last = depth - index == 5;
                            var extra = last ? stack[index + 4] : 0;
                            if (horizontal) {
                                curve(stack[index], 0, stack[index + 1], stack[index + 2], extra, stack[index + 3]);
                            } else {
                                curve(0, stack[index], stack[index + 1], stack[index + 2], stack[index + 3], extra);
                            }
                            index += last ? 5 : 4;
                            horizontal = !horizontal;
                        }
                        depth = 0;
                    }
                    case 10, 29 -> {
                        need(1);
                        var subrs = b0 == 10 ? localSubrs[fd] : globalSubrs;
                        if (subrs == null) {
                            throw new MediaException.Malformed("a CFF charstring calls a missing subroutine");
                        }
                        var number = (int) stack[--depth] + bias(subrs.count);
                        if (number < 0 || number >= subrs.count) {
                            throw new MediaException.Malformed("a CFF charstring calls subroutine " + number
                                    + " of " + subrs.count);
                        }
                        if (nesting >= MAX_NESTING) {
                            throw new MediaException.Malformed("CFF subroutines nest more than " + MAX_NESTING
                                    + " deep");
                        }
                        execute(subrs.start(number), subrs.end(number), nesting + 1, seacDepth);
                    }
                    case 11 -> {
                        return;
                    }
                    case 14 -> {
                        if (cff2) {
                            throw new MediaException.Malformed("a CFF2 charstring uses endchar");
                        }
                        width(4);
                        closeContour();
                        if (depth >= 4) {
                            seac(seacDepth);
                        }
                        depth = 0;
                        ended = true;
                    }
                    case 15 -> {
                        need(1);
                        vsIndex = (int) stack[--depth];
                    }
                    case 16 -> blend();
                    case 12 -> {
                        check(position + 1, end);
                        escape(data[position++] & 0xFF);
                    }
                    default -> throw new MediaException.Malformed("a CFF charstring uses reserved operator " + b0);
                }
            }
        }

        /**
         * Runs a two-byte operator.
         */
        private void escape(int b1) throws MediaException.Malformed {
            switch (b1) {
                case 0 -> depth = 0;
                case 3 -> binary((a, b) -> a != 0 && b != 0 ? 1 : 0);
                case 4 -> binary((a, b) -> a != 0 || b != 0 ? 1 : 0);
                case 5 -> unary(a -> a == 0 ? 1 : 0);
                case 9 -> unary(Math::abs);
                case 10 -> binary(Double::sum);
                case 11 -> binary((a, b) -> a - b);
                case 12 -> binary((a, b) -> b == 0 ? 0 : a / b);
                case 14 -> unary(a -> -a);
                case 15 -> binary((a, b) -> a == b ? 1 : 0);
                case 18 -> {
                    need(1);
                    depth--;
                }
                case 20 -> {
                    need(2);
                    var index = (int) stack[depth - 1];
                    if (index >= 0 && index < scratch.length) {
                        scratch[index] = stack[depth - 2];
                    }
                    depth -= 2;
                }
                case 21 -> {
                    need(1);
                    var index = (int) stack[depth - 1];
                    stack[depth - 1] = index >= 0 && index < scratch.length ? scratch[index] : 0;
                }
                case 22 -> {
                    need(4);
                    var choice = stack[depth - 2] <= stack[depth - 1] ? stack[depth - 4] : stack[depth - 3];
                    depth -= 3;
                    stack[depth - 1] = choice;
                }
                case 23 -> push(0.5);
                case 24 -> binary((a, b) -> a * b);
                case 26 -> unary(a -> a < 0 ? 0 : Math.sqrt(a));
                case 27 -> {
                    need(1);
                    push(stack[depth - 1]);
                }
                case 28 -> {
                    need(2);
                    var top = stack[depth - 1];
                    stack[depth - 1] = stack[depth - 2];
                    stack[depth - 2] = top;
                }
                case 29 -> {
                    need(1);
                    var index = (int) stack[depth - 1];
                    if (index < 0) {
                        index = 0;
                    }
                    if (index > depth - 2) {
                        throw new MediaException.Malformed("a CFF index operator reaches past the stack");
                    }
                    stack[depth - 1] = stack[depth - 2 - index];
                }
                case 30 -> {
                    need(2);
                    var shift = (int) stack[--depth];
                    var count = (int) stack[--depth];
                    if (count < 0 || count > depth) {
                        throw new MediaException.Malformed("a CFF roll reaches past the stack");
                    }
                    if (count > 0) {
                        var from = depth - count;
                        var copy = Arrays.copyOfRange(stack, from, depth);
                        for (var index = 0; index < count; index++) {
                            stack[from + Math.floorMod(index + shift, count)] = copy[index];
                        }
                    }
                }
                case 34 -> {
                    need(7);
                    var s = depth - 7;
                    var y0 = y;
                    curve(stack[s], 0, stack[s + 1], stack[s + 2], stack[s + 3], 0);
                    curve(stack[s + 4], 0, stack[s + 5], y0 - y, stack[s + 6], 0);
                    depth = 0;
                }
                case 35 -> {
                    need(13);
                    var s = depth - 13;
                    curve(stack[s], stack[s + 1], stack[s + 2], stack[s + 3], stack[s + 4], stack[s + 5]);
                    curve(stack[s + 6], stack[s + 7], stack[s + 8], stack[s + 9], stack[s + 10], stack[s + 11]);
                    depth = 0;
                }
                case 36 -> {
                    need(9);
                    var s = depth - 9;
                    var y0 = y;
                    curve(stack[s], stack[s + 1], stack[s + 2], stack[s + 3], stack[s + 4], 0);
                    var dy5 = y0 - (y + stack[s + 7]);
                    curve(stack[s + 5], 0, stack[s + 6], stack[s + 7], stack[s + 8], dy5);
                    depth = 0;
                }
                case 37 -> {
                    need(11);
                    var s = depth - 11;
                    var dx = 0.0;
                    var dy = 0.0;
                    for (var index = 0; index < 10; index += 2) {
                        dx += stack[s + index];
                        dy += stack[s + index + 1];
                    }
                    var startX = x;
                    var startY = y;
                    curve(stack[s], stack[s + 1], stack[s + 2], stack[s + 3], stack[s + 4], stack[s + 5]);
                    var last = stack[s + 10];
                    double dx6;
                    double dy6;
                    if (Math.abs(dx) > Math.abs(dy)) {
                        dx6 = last;
                        dy6 = startY - (y + stack[s + 7] + stack[s + 9]);
                    } else {
                        dx6 = startX - (x + stack[s + 6] + stack[s + 8]);
                        dy6 = last;
                    }
                    curve(stack[s + 6], stack[s + 7], stack[s + 8], stack[s + 9], dx6, dy6);
                    depth = 0;
                }
                default -> throw new MediaException.Malformed("a CFF charstring uses reserved operator 12 " + b1);
            }
        }

        /**
         * Applies a {@code CFF2} blend at the default instance: keeps the default values.
         */
        private void blend() throws MediaException.Malformed {
            if (!cff2) {
                throw new MediaException.Malformed("a CFF charstring uses blend");
            }
            need(1);
            var count = (int) stack[--depth];
            var regions = vsIndex >= 0 && vsIndex < regionCounts.length ? regionCounts[vsIndex] : 0;
            var operands = (long) count * (regions + 1);
            if (count < 0 || operands > depth) {
                throw new MediaException.Malformed("a CFF2 blend reaches past the stack");
            }
            depth -= count * regions;
        }

        /**
         * Composes the base and accent of a {@code seac}.
         */
        private void seac(int seacDepth) throws MediaException.Malformed, MediaException.LimitExceeded {
            var adx = stack[depth - 4];
            var ady = stack[depth - 3];
            var base = standardGlyph((int) stack[depth - 2]);
            var accent = standardGlyph((int) stack[depth - 1]);
            if (base < 0 || accent < 0 || seacDepth > 0) {
                throw new MediaException.Malformed("a CFF seac names a missing glyph");
            }
            var dx = shiftX;
            var dy = shiftY;
            run(base, dx, dy, seacDepth + 1);
            run(accent, dx + adx, dy + ady, seacDepth + 1);
        }

        /**
         * Takes the optional width before the first stem hint.
         */
        private void stemWidth() {
            if (!widthDone) {
                widthDone = true;
                if (depth % 2 == 1) {
                    System.arraycopy(stack, 1, stack, 0, --depth);
                }
            }
        }

        /**
         * Takes the optional width before the first move or {@code endchar}.
         *
         * @param arguments the argument count without a width
         */
        private void width(int arguments) {
            if (!widthDone) {
                widthDone = true;
                var hasWidth = arguments == 4 ? depth == 1 || depth == 5 : depth > arguments;
                if (hasWidth) {
                    System.arraycopy(stack, 1, stack, 0, --depth);
                }
            }
        }

        private void moveTo(double dx, double dy) {
            closeContour();
            x += dx;
            y += dy;
            path.moveTo(x + shiftX, y + shiftY);
            open = true;
        }

        private void lineTo(double dx, double dy) {
            requireOpen();
            x += dx;
            y += dy;
            path.lineTo(x + shiftX, y + shiftY);
        }

        private void curve(double dx1, double dy1, double dx2, double dy2, double dx3, double dy3) {
            requireOpen();
            var x1 = x + dx1;
            var y1 = y + dy1;
            var x2 = x1 + dx2;
            var y2 = y1 + dy2;
            x = x2 + dx3;
            y = y2 + dy3;
            path.cubicTo(x1 + shiftX, y1 + shiftY, x2 + shiftX, y2 + shiftY, x + shiftX, y + shiftY);
        }

        private void requireOpen() {
            if (!open) {
                // a path operator before the first move starts at the origin, as rasterizers read it
                path.moveTo(x + shiftX, y + shiftY);
                open = true;
            }
        }

        private void closeContour() {
            open = false;
        }

        private void push(double value) throws MediaException.Malformed {
            if (depth == stack.length) {
                throw new MediaException.Malformed("a CFF charstring overflows the operand stack");
            }
            stack[depth++] = value;
        }

        private void need(int count) throws MediaException.Malformed {
            if (depth < count) {
                throw new MediaException.Malformed("a CFF operator lacks operands");
            }
        }

        private void unary(java.util.function.DoubleUnaryOperator operator) throws MediaException.Malformed {
            need(1);
            stack[depth - 1] = operator.applyAsDouble(stack[depth - 1]);
        }

        private void binary(java.util.function.DoubleBinaryOperator operator) throws MediaException.Malformed {
            need(2);
            stack[depth - 2] = operator.applyAsDouble(stack[depth - 2], stack[depth - 1]);
            depth--;
        }

        private void check(int position, int end) throws MediaException.Malformed {
            if (position > end) {
                throw new MediaException.Malformed("a CFF charstring is truncated");
            }
        }
    }

    /**
     * {@return the subroutine number bias of an index}
     *
     * @param count the subroutine count
     */
    private static int bias(int count) {
        return count < 1240 ? 107 : count < 33900 ? 1131 : 32768;
    }

    /**
     * An INDEX structure: a count of objects and their offsets.
     */
    private static final class Index {
        private final byte[] data;
        private final int count;
        private final int offSize;
        private final int offsets;
        private final int base;
        private final int end;
        private final int limit;

        private Index(byte[] data, int count, int offSize, int offsets, int base, int end, int limit) {
            this.data = data;
            this.count = count;
            this.offSize = offSize;
            this.offsets = offsets;
            this.base = base;
            this.end = end;
            this.limit = limit;
        }

        static Index read(byte[] data, int position, int limit, boolean wideCount) throws MediaException.Malformed {
            var count = wideCount ? u32(data, position, limit) : u16(data, position, limit);
            var header = wideCount ? 4 : 2;
            if (count < 0) {
                throw new MediaException.Malformed("a CFF INDEX count is out of range");
            }
            if (count == 0) {
                return new Index(data, 0, 1, position + header, position + header, position + header, limit);
            }
            var offSize = u8(data, position + header, limit);
            if (offSize < 1 || offSize > 4) {
                throw new MediaException.Malformed("a CFF INDEX has offset size " + offSize);
            }
            var offsets = position + header + 1;
            if (offsets + (long) (count + 1) * offSize > limit) {
                throw new MediaException.Malformed("a CFF INDEX is truncated");
            }
            var base = offsets + (count + 1) * offSize - 1;
            var index = new Index(data, count, offSize, offsets, base, 0, limit);
            var last = index.offset(count);
            if (base + (long) last > limit) {
                throw new MediaException.Malformed("a CFF INDEX lies past the end of the table");
            }
            return new Index(data, count, offSize, offsets, base, base + last, limit);
        }

        int start(int index) throws MediaException.Malformed {
            return checked(index);
        }

        int end(int index) throws MediaException.Malformed {
            return checked(index + 1);
        }

        private int checked(int index) throws MediaException.Malformed {
            var value = base + (long) offset(index);
            if (offset(index) < 1 || value > limit || index > 0 && offset(index) < offset(index - 1)) {
                throw new MediaException.Malformed("a CFF INDEX offset is out of order");
            }
            return (int) value;
        }

        private int offset(int index) throws MediaException.Malformed {
            var at = offsets + index * offSize;
            var value = 0;
            for (var b = 0; b < offSize; b++) {
                value = value << 8 | data[at + b] & 0xFF;
            }
            if (value < 0) {
                throw new MediaException.Malformed("a CFF INDEX offset is out of range");
            }
            return value;
        }
    }

    /**
     * A parsed DICT: the operands of each operator.
     */
    private static final class Dict {
        private final java.util.Map<Integer, double[]> entries = new java.util.HashMap<>();

        /**
         * Parses a dictionary.
         *
         * @param data the font file
         * @param start the dictionary start
         * @param end the dictionary end
         * @param limit the table end
         * @param regionCounts the region counts of the {@code CFF2} variation store, which size the
         * deltas of {@code blend}
         * @return the dictionary
         */
        static Dict parse(byte[] data, int start, int end, int limit, int[] regionCounts)
                throws MediaException.Malformed {
            if (start < 0 || end > limit || end < start) {
                throw new MediaException.Malformed("a CFF DICT lies outside the table");
            }
            var dict = new Dict();
            var operands = new double[513];
            var depth = 0;
            var vsIndex = 0;
            var position = start;
            while (position < end) {
                var b0 = data[position++] & 0xFF;
                if (b0 <= 21 || b0 == 22 || b0 == 23 || b0 == 24) {
                    var key = b0;
                    if (b0 == 12) {
                        if (position >= end) {
                            throw new MediaException.Malformed("a CFF DICT operator is truncated");
                        }
                        key = 12 << 8 | data[position++] & 0xFF;
                    }
                    if (b0 == 23) {
                        // a CFF2 blend: keep the default values of its operands and drop their deltas
                        if (depth < 1) {
                            throw new MediaException.Malformed("a CFF2 blend lacks operands");
                        }
                        var count = (int) operands[--depth];
                        var regions = vsIndex >= 0 && vsIndex < regionCounts.length ? regionCounts[vsIndex] : 0;
                        if (count < 0 || (long) count * (regions + 1) > depth) {
                            throw new MediaException.Malformed("a CFF2 blend reaches past the operands");
                        }
                        depth -= count * regions;
                        continue;
                    }
                    if (b0 == 22 && depth > 0) {
                        vsIndex = (int) operands[depth - 1];
                    }
                    dict.entries.put(key, Arrays.copyOf(operands, depth));
                    depth = 0;
                    continue;
                }
                double value;
                if (b0 == 28) {
                    value = (short) (u8(data, position, end) << 8 | u8(data, position + 1, end));
                    position += 2;
                } else if (b0 == 29) {
                    value = u32(data, position, end);
                    position += 4;
                } else if (b0 == 30) {
                    var real = new StringBuilder();
                    var done = false;
                    while (!done) {
                        var b = u8(data, position++, end);
                        for (var nibble : new int[]{b >> 4, b & 15}) {
                            switch (nibble) {
                                case 10 -> real.append('.');
                                case 11 -> real.append('E');
                                case 12 -> real.append("E-");
                                case 14 -> real.append('-');
                                case 15 -> done = true;
                                case 13 -> {
                                }
                                default -> real.append((char) ('0' + nibble));
                            }
                            if (done) {
                                break;
                            }
                        }
                    }
                    try {
                        value = real.isEmpty() ? 0 : Double.parseDouble(real.toString());
                    } catch (NumberFormatException exception) {
                        throw new MediaException.Malformed("a CFF real number is malformed");
                    }
                } else if (b0 >= 32 && b0 <= 246) {
                    value = b0 - 139;
                } else if (b0 >= 247 && b0 <= 250) {
                    value = (b0 - 247) * 256 + u8(data, position++, end) + 108;
                } else if (b0 >= 251 && b0 <= 254) {
                    value = -(b0 - 251) * 256 - u8(data, position++, end) - 108;
                } else {
                    throw new MediaException.Malformed("a CFF DICT uses reserved byte " + b0);
                }
                if (depth == operands.length) {
                    throw new MediaException.Malformed("a CFF DICT has too many operands");
                }
                operands[depth++] = value;
            }
            return dict;
        }

        boolean has(int key) {
            return entries.containsKey(key);
        }

        double[] operands(int key) {
            return entries.get(key);
        }

        int integer(int key, int fallback) throws MediaException.Malformed {
            var values = entries.get(key);
            if (values == null || values.length == 0) {
                return fallback;
            }
            var value = values[values.length - 1];
            if (!(value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE)) {
                throw new MediaException.Malformed("a CFF DICT value is out of range");
            }
            return (int) value;
        }
    }

    /**
     * {@return an offset relative to a base, checked to lie within the table}
     */
    private static int at(int base, int offset, int end) throws MediaException.Malformed {
        var value = (long) base + offset;
        if (offset < 0 || value > end) {
            throw new MediaException.Malformed("a CFF offset lies outside the table");
        }
        return (int) value;
    }

    private static int u8(byte[] data, int offset, int end) throws MediaException.Malformed {
        if (offset < 0 || offset >= end) {
            throw new MediaException.Malformed("the CFF table is truncated");
        }
        return data[offset] & 0xFF;
    }

    private static int u16(byte[] data, int offset, int end) throws MediaException.Malformed {
        if (offset < 0 || offset + 2 > end) {
            throw new MediaException.Malformed("the CFF table is truncated");
        }
        return (data[offset] & 0xFF) << 8 | data[offset + 1] & 0xFF;
    }

    private static int u32(byte[] data, int offset, int end) throws MediaException.Malformed {
        if (offset < 0 || offset + 4 > end) {
            throw new MediaException.Malformed("the CFF table is truncated");
        }
        return (data[offset] & 0xFF) << 24 | (data[offset + 1] & 0xFF) << 16 | (data[offset + 2] & 0xFF) << 8
                | data[offset + 3] & 0xFF;
    }
}

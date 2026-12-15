/* The variation glyph lookup and the glyph extents port HarfBuzz 15.0.0 (hb-ot-cmap-table.hh, OT/glyf/GlyphHeader.hh,
 * hb-ot-cff1-table.cc). Copyright the HarfBuzz authors (COPYING); "Old MIT" License. Modified for Smalt; the rest of
 * this file is written from the OpenType specification. */
package com.github.auties00.smalt.internal.font;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.limits.LimitChecks;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Reads the outlines, metrics and names of an OpenType font: a TrueType or OpenType file, or one font
 * of a TrueType or OpenType collection.
 *
 * <p>The outlines are TrueType ({@code glyf} and {@code loca}) or PostScript ({@code CFF} or
 * {@code CFF2}, read by {@link CffOutlines}). The tables read are {@code head}, {@code maxp},
 * {@code hhea}, {@code hmtx}, {@code cmap} (formats 4, 6 and 12 of the Unicode encodings, the
 * Windows symbol encoding, and format 14 for the glyphs of variation sequences) and, when present,
 * {@code vhea} and {@code vmtx} for the vertical advances, {@code post} for the underline, {@code OS/2} for the
 * Windows and typographic metrics, the weight, the style and the strikeout, and {@code name} for the
 * family, full and PostScript names. The layout tables {@code GSUB}, {@code GPOS}, {@code GDEF} and
 * {@code kern} are located for {@link OpenTypeLayout}. Hinting instructions are ignored. Every offset
 * and count is checked against the data, so a damaged font fails with {@link MediaException.Malformed}
 * when it is read or, for a glyph, when the glyph is first outlined. Instances are immutable and
 * thread-safe.
 */
public final class TrueTypeFont {
    /**
     * The most points a glyph may expand to: what the 16-bit {@code maxPoints} and {@code maxCompositePoints} of the
     * {@code maxp} table can declare (ISO/IEC 14496-22).
     */
    private static final int MAX_POINTS = 0xFFFF;

    private final byte[] data;
    private final MediaLimits limits;
    private final int unitsPerEm;
    private final int ascender;
    private final int descender;
    private final int lineGap;
    private final int yMin;
    private final int yMax;
    private final int underlinePosition;
    private final int underlineThickness;
    private final int numGlyphs;
    private final int numberOfHMetrics;
    private final int hmtx;
    private final int hmtxLength;

    /**
     * The offset and length of {@code vmtx} and the number of its long metrics, or -1, 0, 0 without
     * vertical metrics.
     */
    private final int[] vertical;
    private final int glyf;
    private final int glyfLength;
    private final int loca;
    private final boolean longLoca;

    /**
     * The PostScript outlines, or {@code null} for TrueType outlines.
     */
    private final CffOutlines cff;

    /**
     * The offset of the chosen {@code cmap} subtable, or {@code -1} when none is usable.
     */
    private final int cmap;

    private final int cmapFormat;

    /**
     * The end of the {@code cmap} table.
     */
    private final int cmapEnd;

    /**
     * Whether the subtable maps the Windows symbol range {@code U+F000} to {@code U+F0FF}.
     */
    private final boolean symbol;

    /**
     * The offset of the Unicode variation sequences subtable ({@code cmap} format 14), or {@code -1}.
     */
    private final int variations;

    private final Metrics metrics;
    private final Names names;

    /**
     * The offset and length of each layout table, as {@code GSUB, GPOS, GDEF, kern} pairs; an offset of
     * {@code -1} for a missing table.
     */
    private final int[] layout;

    /**
     * Holds the metrics and style of the {@code OS/2} table.
     *
     * @param winAscent {@code usWinAscent}, or 0 without the table
     * @param winDescent {@code usWinDescent}, or 0 without the table
     * @param typoAscender {@code sTypoAscender}, or 0 without the table
     * @param typoDescender {@code sTypoDescender}, or 0 without the table
     * @param weight {@code usWeightClass}, or 0 without the table
     * @param selection {@code fsSelection}, or {@code -1} without the table
     * @param strikeoutSize {@code yStrikeoutSize}, or 0 without the table
     * @param strikeoutPosition {@code yStrikeoutPosition}, or 0 without the table
     * @param macStyle the {@code macStyle} of {@code head}
     */
    private record Metrics(int winAscent, int winDescent, int typoAscender, int typoDescender, int weight,
                           int selection, int strikeoutSize, int strikeoutPosition, int macStyle) {
    }

    /**
     * Holds the names of the {@code name} table.
     *
     * @param families the Windows family names (name 1), in table order
     * @param fullNames the Windows full names (name 4), in table order
     * @param postScript the PostScript name (name 6), or {@code null}
     * @param fallbackFamily a family name of another platform, or {@code null}
     */
    private record Names(List<String> families, List<String> fullNames, String postScript, String fallbackFamily) {
    }

    private TrueTypeFont(byte[] data, MediaLimits limits, int unitsPerEm, int ascender, int descender, int lineGap, int yMin, int yMax,
                         int underlinePosition, int underlineThickness, int numGlyphs, int numberOfHMetrics, int hmtx,
                         int hmtxLength, int glyf, int glyfLength, int loca, boolean longLoca, CffOutlines cff,
                         int cmap, int cmapFormat, int cmapEnd, boolean symbol, int variations, Metrics metrics,
                         Names names, int[] layout, int[] vertical) {
        this.data = data;
        this.limits = limits;
        this.unitsPerEm = unitsPerEm;
        this.ascender = ascender;
        this.descender = descender;
        this.lineGap = lineGap;
        this.yMin = yMin;
        this.yMax = yMax;
        this.underlinePosition = underlinePosition;
        this.underlineThickness = underlineThickness;
        this.numGlyphs = numGlyphs;
        this.numberOfHMetrics = numberOfHMetrics;
        this.hmtx = hmtx;
        this.hmtxLength = hmtxLength;
        this.glyf = glyf;
        this.glyfLength = glyfLength;
        this.loca = loca;
        this.longLoca = longLoca;
        this.cff = cff;
        this.cmap = cmap;
        this.cmapFormat = cmapFormat;
        this.cmapEnd = cmapEnd;
        this.symbol = symbol;
        this.variations = variations;
        this.metrics = metrics;
        this.names = names;
        this.layout = layout;
        this.vertical = vertical;
    }

    /**
     * Reads the first font of a file.
     *
     * @param data the font file, which the font keeps; not modified
     * @param limits the bounds of the collection and of the glyphs outlined and shaped
     * @return the font
     * @throws MediaException.Malformed if the file is not a font or is damaged
     * @throws MediaException.Unsupported.Feature if the PostScript outlines use charstrings other than Type 2
     * @throws MediaException.LimitExceeded if the collection holds too many fonts
     */
    public static TrueTypeFont read(byte[] data, MediaLimits limits) throws MediaException.Malformed,
            MediaException.Unsupported.Feature, MediaException.LimitExceeded {
        return read(data, 0, limits);
    }

    /**
     * Returns the number of fonts in a file.
     *
     * @param data the font file
     * @param limits the bounds of the collection
     * @return the number of fonts of a collection, or 1 for a single font
     * @throws MediaException.Malformed if the collection header is damaged
     * @throws MediaException.LimitExceeded if the collection holds more than {@link MediaLimits#maxEntries()} fonts
     */
    public static int count(byte[] data, MediaLimits limits) throws MediaException.Malformed,
            MediaException.LimitExceeded {
        if (u32(data, 0) != tag("ttcf")) {
            return 1;
        }
        var count = u32(data, 8);
        if (count <= 0 || count > (data.length - 12) / 4) {
            throw new MediaException.Malformed("the font collection holds " + Integer.toUnsignedString(count)
                    + " fonts");
        }
        LimitChecks.checkEntries(limits, count, "fonts of a collection");
        return count;
    }

    /**
     * Reads one font of a file.
     *
     * @param data the font file, which the font keeps; not modified
     * @param face the index of the font in a collection, 0 for a single font
     * @param limits the bounds of the collection and of the glyphs outlined and shaped
     * @return the font
     * @throws MediaException.Malformed if the file is not a font, is damaged or has no such font
     * @throws MediaException.Unsupported.Feature if the PostScript outlines use charstrings other than Type 2
     * @throws MediaException.LimitExceeded if the collection holds too many fonts
     */
    public static TrueTypeFont read(byte[] data, int face, MediaLimits limits) throws MediaException.Malformed,
            MediaException.Unsupported.Feature, MediaException.LimitExceeded {
        var start = 0;
        var tag = u32(data, 0);
        if (tag == tag("ttcf")) {
            var count = count(data, limits);
            if (face < 0 || face >= count) {
                throw new MediaException.Malformed("the font collection has no font " + face);
            }
            start = offset(data, u32(data, 12 + 4 * face));
            tag = u32(data, start);
        } else if (face != 0) {
            throw new MediaException.Malformed("the file holds a single font");
        }
        var postScript = tag == tag("OTTO");
        if (!postScript && tag != 0x00010000 && tag != tag("true")) {
            throw new MediaException.Malformed("not a TrueType or OpenType font");
        }
        var tables = u16(data, start + 4);
        int head = -1, maxp = -1, hhea = -1, hmtx = -1, loca = -1, glyf = -1, cmap = -1, post = -1, os2 = -1;
        int name = -1, cffTable = -1, cff2Table = -1, vhea = -1, vmtx = -1;
        int hmtxLength = 0, locaLength = 0, glyfLength = 0, cmapLength = 0, postLength = 0, headLength = 0;
        int maxpLength = 0, hheaLength = 0, os2Length = 0, nameLength = 0, cffLength = 0, cff2Length = 0;
        int vheaLength = 0, vmtxLength = 0;
        var layout = new int[]{-1, 0, -1, 0, -1, 0, -1, 0};
        for (var index = 0; index < tables; index++) {
            var record = start + 12 + 16 * index;
            var label = u32(data, record);
            var offset = offset(data, u32(data, record + 8));
            var length = offset(data, u32(data, record + 12));
            if ((long) offset + length > data.length) {
                throw new MediaException.Malformed("a font table lies past the end of the file");
            }
            if (label == tag("head")) {
                head = offset;
                headLength = length;
            } else if (label == tag("maxp")) {
                maxp = offset;
                maxpLength = length;
            } else if (label == tag("hhea")) {
                hhea = offset;
                hheaLength = length;
            } else if (label == tag("hmtx")) {
                hmtx = offset;
                hmtxLength = length;
            } else if (label == tag("loca")) {
                loca = offset;
                locaLength = length;
            } else if (label == tag("glyf")) {
                glyf = offset;
                glyfLength = length;
            } else if (label == tag("cmap")) {
                cmap = offset;
                cmapLength = length;
            } else if (label == tag("post")) {
                post = offset;
                postLength = length;
            } else if (label == tag("OS/2")) {
                os2 = offset;
                os2Length = length;
            } else if (label == tag("name")) {
                name = offset;
                nameLength = length;
            } else if (label == tag("CFF ")) {
                cffTable = offset;
                cffLength = length;
            } else if (label == tag("CFF2")) {
                cff2Table = offset;
                cff2Length = length;
            } else if (label == tag("vhea")) {
                vhea = offset;
                vheaLength = length;
            } else if (label == tag("vmtx")) {
                vmtx = offset;
                vmtxLength = length;
            } else {
                var slot = label == tag("GSUB") ? 0 : label == tag("GPOS") ? 1 : label == tag("GDEF") ? 2
                        : label == tag("kern") ? 3 : -1;
                if (slot >= 0) {
                    layout[2 * slot] = offset;
                    layout[2 * slot + 1] = length;
                }
            }
        }
        if (head < 0 || maxp < 0 || hhea < 0 || hmtx < 0 || cmap < 0) {
            throw new MediaException.Malformed("the font lacks a head, maxp, hhea, hmtx or cmap table");
        }
        var hasCff = cffTable >= 0 || cff2Table >= 0;
        if (!hasCff && (loca < 0 || glyf < 0)) {
            throw new MediaException.Malformed(postScript ? "the OpenType font lacks a CFF or CFF2 table"
                    : "the font lacks a loca or glyf table");
        }
        if (headLength < 54 || maxpLength < 6 || hheaLength < 36) {
            throw new MediaException.Malformed("a font header table is truncated");
        }
        var unitsPerEm = u16(data, head + 18);
        if (unitsPerEm < 16 || unitsPerEm > 16384) {
            throw new MediaException.Malformed("units per em " + unitsPerEm + " is outside 16 to 16384");
        }
        var longLoca = s16(data, head + 50) != 0;
        var numGlyphs = u16(data, maxp + 4);
        var numberOfHMetrics = u16(data, hhea + 34);
        if (numGlyphs == 0 || numberOfHMetrics == 0 || numberOfHMetrics > numGlyphs) {
            throw new MediaException.Malformed("the font has no glyphs or inconsistent metrics");
        }
        if ((long) numberOfHMetrics * 4 > hmtxLength) {
            throw new MediaException.Malformed("the hmtx table is truncated");
        }
        CffOutlines cff = null;
        if (hasCff && (postScript || loca < 0 || glyf < 0)) {
            cff = cff2Table >= 0 && cffTable < 0
                    ? CffOutlines.read(data, cff2Table, cff2Length, true, numGlyphs, unitsPerEm, limits)
                    : CffOutlines.read(data, cffTable, cffLength, false, numGlyphs, unitsPerEm, limits);
        } else if ((long) (numGlyphs + 1) * (longLoca ? 4 : 2) > locaLength) {
            throw new MediaException.Malformed("the loca table is truncated");
        }
        var underlinePosition = 0;
        var underlineThickness = 0;
        if (post >= 0 && postLength >= 12) {
            underlinePosition = s16(data, post + 8);
            underlineThickness = s16(data, post + 10);
        }
        var metrics = new Metrics(0, 0, 0, 0, 0, -1, 0, 0, u16(data, head + 44));
        if (os2 >= 0 && os2Length >= 78) {
            metrics = new Metrics(u16(data, os2 + 74), u16(data, os2 + 76), s16(data, os2 + 68), s16(data, os2 + 70),
                    u16(data, os2 + 4), u16(data, os2 + 62), s16(data, os2 + 26), s16(data, os2 + 28),
                    u16(data, head + 44));
        }
        var names = name >= 0 ? names(data, name, nameLength) : new Names(List.of(), List.of(), null, null);
        if (cmapLength < 4) {
            throw new MediaException.Malformed("the cmap table is truncated");
        }
        var cmapEnd = cmap + cmapLength;
        var subtables = u16(data, cmap + 2);
        if (4L + 8L * subtables > cmapLength) {
            throw new MediaException.Malformed("the cmap table is truncated");
        }
        var best = -1;
        var bestFormat = 0;
        var bestRank = 0;
        var bestSymbol = false;
        var variations = -1;
        for (var index = 0; index < subtables; index++) {
            var record = cmap + 4 + 8 * index;
            var platform = u16(data, record);
            var encoding = u16(data, record + 2);
            var offset = u32(data, record + 4);
            if (offset < 0 || offset > cmapLength - 2) {
                continue;
            }
            var subtable = cmap + (int) offset;
            var format = u16(data, subtable);
            if (platform == 0 && encoding == 5) {
                if (format == 14 && offset <= cmapLength - 10) {
                    variations = subtable;
                }
                continue;
            }
            var unicode = platform == 0 || platform == 3 && (encoding == 1 || encoding == 10);
            var isSymbol = platform == 3 && encoding == 0;
            if (!unicode && !isSymbol) {
                continue;
            }
            var rank = switch (format) {
                case 12 -> 3;
                case 4 -> 2;
                case 6 -> 1;
                default -> 0;
            };
            if (isSymbol && rank > 0) {
                rank = Math.min(rank, 1);
            }
            if (rank > bestRank) {
                best = subtable;
                bestFormat = format;
                bestRank = rank;
                bestSymbol = isSymbol;
            }
        }
        var vertical = new int[]{-1, 0, 0};
        if (vhea >= 0 && vheaLength >= 36 && vmtx >= 0) {
            var numberOfVMetrics = Math.min(u16(data, vhea + 34), numGlyphs);
            // a vmtx too short for its long metrics is ignored, as a font without vertical metrics
            if (numberOfVMetrics > 0 && (long) numberOfVMetrics * 4 <= vmtxLength) {
                vertical = new int[]{vmtx, vmtxLength, numberOfVMetrics};
            }
        }
        return new TrueTypeFont(data, limits, unitsPerEm, s16(data, hhea + 4), s16(data, hhea + 6), s16(data, hhea + 8),
                s16(data, head + 38), s16(data, head + 42), underlinePosition, underlineThickness, numGlyphs,
                numberOfHMetrics, hmtx, hmtxLength, glyf, glyfLength, loca, longLoca, cff, best, bestFormat, cmapEnd,
                bestSymbol, variations, metrics, names, layout, vertical);
    }

    /**
     * Reads the family, full and PostScript names.
     *
     * @param data the font file
     * @param table the table offset
     * @param length the table length
     * @return the names; a damaged table gives what was read before the damage
     */
    private static Names names(byte[] data, int table, int length) throws MediaException.Malformed {
        var families = new ArrayList<String>();
        var fullNames = new ArrayList<String>();
        String postScript = null;
        String fallback = null;
        if (length < 6) {
            return new Names(List.of(), List.of(), null, null);
        }
        var end = table + length;
        var count = u16(data, table + 2);
        var strings = table + u16(data, table + 4);
        for (var index = 0; index < count && table + 6 + 12L * index + 12 <= end; index++) {
            var record = table + 6 + 12 * index;
            var platform = u16(data, record);
            var encoding = u16(data, record + 2);
            var id = u16(data, record + 6);
            var size = u16(data, record + 8);
            var at = strings + u16(data, record + 10);
            if (id != 1 && id != 4 && id != 6 || at + (long) size > end) {
                continue;
            }
            String text;
            if (platform == 3 || platform == 0) {
                text = new String(data, at, size & ~1, StandardCharsets.UTF_16BE);
            } else if (platform == 1 && encoding == 0) {
                text = new String(data, at, size, StandardCharsets.ISO_8859_1);
            } else {
                continue;
            }
            if (text.isEmpty()) {
                continue;
            }
            if (platform == 3) {
                if (id == 1 && !families.contains(text)) {
                    families.add(text);
                } else if (id == 4 && !fullNames.contains(text)) {
                    fullNames.add(text);
                }
            } else if (id == 1 && fallback == null) {
                fallback = text;
            }
            if (id == 6 && postScript == null) {
                postScript = text;
            }
        }
        return new Names(List.copyOf(families), List.copyOf(fullNames), postScript, fallback);
    }

    /**
     * {@return the design units per em square, from 16 to 16384}
     */
    public int unitsPerEm() {
        return unitsPerEm;
    }

    /**
     * {@return the ascender of {@code hhea}, in design units}
     */
    public int ascender() {
        return ascender;
    }

    /**
     * {@return the descender of {@code hhea}, in design units, negative below the baseline}
     */
    public int descender() {
        return descender;
    }

    /**
     * {@return the line gap of {@code hhea}, in design units}
     */
    public int lineGap() {
        return lineGap;
    }

    /**
     * {@return the lowest point of all glyphs ({@code head} yMin), in design units}
     */
    public int yMin() {
        return yMin;
    }

    /**
     * {@return the highest point of all glyphs ({@code head} yMax), in design units}
     */
    public int yMax() {
        return yMax;
    }

    /**
     * {@return the underline position of {@code post}, in design units, or 0 when absent}
     */
    public int underlinePosition() {
        return underlinePosition;
    }

    /**
     * {@return the underline thickness of {@code post}, in design units, or 0 when absent}
     */
    public int underlineThickness() {
        return underlineThickness;
    }

    /**
     * Returns the ascender and descender a Windows renderer uses: the {@code OS/2} Windows metrics when
     * they are not both zero, else the typographic metrics when they span a height, else the
     * {@code hhea} metrics when they do, else the bounds of all glyphs.
     *
     * @return the ascender and the descender (negative below the baseline), in design units
     */
    public int[] windowsMetrics() {
        if ((short) metrics.winAscent + (short) metrics.winDescent != 0) {
            return new int[]{(short) metrics.winAscent, -(short) metrics.winDescent};
        }
        if (ascender - descender != 0) {
            return new int[]{ascender, descender};
        }
        if (metrics.typoAscender - metrics.typoDescender != 0) {
            return new int[]{metrics.typoAscender, metrics.typoDescender};
        }
        return new int[]{yMax, yMin};
    }

    /**
     * {@return the typographic descender of {@code OS/2}, in design units, negative below the baseline, or
     * 0 without the table}
     */
    public int typoDescender() {
        return metrics.typoDescender;
    }

    /**
     * {@return the weight class of {@code OS/2} on the CSS scale, 400 for regular and 700 for bold; from
     * the style of {@code head} without the table}
     */
    public int weight() {
        return switch (metrics.weight) {
            case 0 -> (metrics.selection >= 0 ? (metrics.selection & 32) != 0 : (metrics.macStyle & 1) != 0)
                    ? 700 : 400;
            case 1 -> 100;
            case 2 -> 200;
            case 3 -> 300;
            case 4 -> 350;
            case 5 -> 400;
            case 6 -> 600;
            case 7 -> 700;
            case 8 -> 800;
            case 9 -> 900;
            default -> metrics.weight;
        };
    }

    /**
     * {@return whether the font is flagged bold, by {@code OS/2} {@code fsSelection} or else by the
     * {@code head} style}
     */
    public boolean isBold() {
        return metrics.selection >= 0 ? (metrics.selection & 32) != 0 : (metrics.macStyle & 1) != 0;
    }

    /**
     * {@return whether the font is flagged italic, by {@code OS/2} {@code fsSelection} or else by the
     * {@code head} style}
     */
    public boolean isItalic() {
        return metrics.selection >= 0 ? (metrics.selection & 1) != 0 : (metrics.macStyle & 2) != 0;
    }

    /**
     * {@return the strikeout of {@code OS/2} as its position above the baseline and its thickness, in
     * design units, or {@code null} when the font gives none}
     */
    public int[] strikeout() {
        return metrics.strikeoutPosition >= 0 && metrics.strikeoutSize > 0
                ? new int[]{metrics.strikeoutPosition, metrics.strikeoutSize} : null;
    }

    /**
     * {@return the family names: the Windows names of the {@code name} table, or else a name of another
     * platform; empty when the font has none}
     */
    public List<String> familyNames() {
        if (!names.families.isEmpty() || names.fallbackFamily == null) {
            return names.families;
        }
        return List.of(names.fallbackFamily);
    }

    /**
     * {@return the Windows full names of the {@code name} table}
     */
    public List<String> fullNames() {
        return names.fullNames;
    }

    /**
     * {@return the PostScript name, or {@code null} when the font has none}
     */
    public String postScriptName() {
        return names.postScript;
    }

    /**
     * {@return whether the outlines are PostScript ({@code CFF} or {@code CFF2}) outlines}
     */
    public boolean isPostScript() {
        return cff != null;
    }

    /**
     * {@return the font file}
     */
    byte[] data() {
        return data;
    }

    /**
     * Returns the location of a layout table.
     *
     * @param slot 0 for {@code GSUB}, 1 for {@code GPOS}, 2 for {@code GDEF}, 3 for {@code kern}
     * @return the offset and length, the offset {@code -1} when the font lacks the table
     */
    int[] layoutTable(int slot) {
        return new int[]{layout[2 * slot], layout[2 * slot + 1]};
    }

    /**
     * {@return the number of glyphs}
     */
    public int glyphCount() {
        return numGlyphs;
    }

    /**
     * Returns the glyph of a character.
     *
     * @param codePoint the Unicode code point
     * @return the glyph index, or 0 (the missing glyph) when the font does not map it
     */
    public int glyph(int codePoint) throws MediaException.Malformed {
        if (cmap < 0) {
            return 0;
        }
        var glyph = lookup(codePoint);
        if (glyph == 0 && symbol && codePoint >= 0x20 && codePoint <= 0xFF) {
            glyph = lookup(0xF000 + codePoint);
        }
        return glyph < numGlyphs ? glyph : 0;
    }

    /**
     * Returns the glyph of a variation sequence, as HarfBuzz's (MIT License) {@code get_variation_glyph}
     * looks it up in the Unicode variation sequences subtable ({@code cmap} format 14): the glyph the
     * subtable maps the sequence to, or the character's own glyph when the subtable lists the sequence as
     * a default one.
     *
     * @param codePoint the base character
     * @param selector the variation selector
     * @return the glyph index, or 0 when the font does not define the sequence
     */
    public int variationGlyph(int codePoint, int selector) throws MediaException.Malformed {
        if (variations < 0) {
            return 0;
        }
        var count = u32(data, variations + 6);
        if (count < 0 || variations + 10 + 11L * count > cmapEnd) {
            return 0;
        }
        var low = 0;
        var high = count - 1;
        while (low <= high) {
            var middle = (low + high) >>> 1;
            var record = variations + 10 + 11 * middle;
            var value = u24(data, record);
            if (value < selector) {
                low = middle + 1;
            } else if (value > selector) {
                high = middle - 1;
            } else {
                var defaults = u32(data, record + 3);
                if (defaults != 0 && inDefaultRanges(variations + (defaults & 0xFFFFFFFFL), codePoint)) {
                    return glyph(codePoint);
                }
                var mappings = u32(data, record + 7);
                return mappings != 0 ? nonDefaultGlyph(variations + (mappings & 0xFFFFFFFFL), codePoint) : 0;
            }
        }
        return 0;
    }

    /**
     * {@return whether a default UVS table of a format 14 subtable lists a character}
     */
    private boolean inDefaultRanges(long at, int codePoint) throws MediaException.Malformed {
        if (at + 4 > cmapEnd) {
            return false;
        }
        var count = u32(data, (int) at);
        if (count < 0 || at + 4 + 4L * count > cmapEnd) {
            return false;
        }
        var low = 0;
        var high = count - 1;
        while (low <= high) {
            var middle = (low + high) >>> 1;
            var range = (int) at + 4 + 4 * middle;
            var start = u24(data, range);
            if (codePoint < start) {
                high = middle - 1;
            } else if (codePoint > start + (data[range + 3] & 0xFF)) {
                low = middle + 1;
            } else {
                return true;
            }
        }
        return false;
    }

    /**
     * {@return the glyph a non-default UVS table of a format 14 subtable maps a character to, or 0}
     */
    private int nonDefaultGlyph(long at, int codePoint) throws MediaException.Malformed {
        if (at + 4 > cmapEnd) {
            return 0;
        }
        var count = u32(data, (int) at);
        if (count < 0 || at + 4 + 5L * count > cmapEnd) {
            return 0;
        }
        var low = 0;
        var high = count - 1;
        while (low <= high) {
            var middle = (low + high) >>> 1;
            var mapping = (int) at + 4 + 5 * middle;
            var value = u24(data, mapping);
            if (value < codePoint) {
                low = middle + 1;
            } else if (value > codePoint) {
                high = middle - 1;
            } else {
                var glyph = u16(data, mapping + 3);
                return glyph < numGlyphs ? glyph : 0;
            }
        }
        return 0;
    }

    /**
     * Looks a code point up in the chosen {@code cmap} subtable.
     *
     * @param codePoint the code point
     * @return the glyph index, or 0
     */
    private int lookup(int codePoint) throws MediaException.Malformed {
        return switch (cmapFormat) {
            case 4 -> format4(codePoint);
            case 6 -> format6(codePoint);
            case 12 -> format12(codePoint);
            default -> 0;
        };
    }

    /**
     * Looks a code point up in a segment mapping ({@code cmap} format 4).
     *
     * @param codePoint the code point
     * @return the glyph index, or 0
     */
    private int format4(int codePoint) throws MediaException.Malformed {
        if (codePoint > 0xFFFF || cmap + 14 > cmapEnd) {
            return 0;
        }
        var segments = u16(data, cmap + 6) / 2;
        var ends = cmap + 14;
        var starts = ends + 2 * segments + 2;
        var deltas = starts + 2 * segments;
        var ranges = deltas + 2 * segments;
        if (ranges + 2 * segments > cmapEnd) {
            return 0;
        }
        var low = 0;
        var high = segments - 1;
        while (low <= high) {
            var middle = (low + high) >>> 1;
            var end = u16(data, ends + 2 * middle);
            if (end < codePoint) {
                low = middle + 1;
                continue;
            }
            var start = u16(data, starts + 2 * middle);
            if (start > codePoint) {
                if (middle == 0 || u16(data, ends + 2 * (middle - 1)) < codePoint) {
                    return 0;
                }
                high = middle - 1;
                continue;
            }
            var delta = s16(data, deltas + 2 * middle);
            var rangeOffset = u16(data, ranges + 2 * middle);
            if (rangeOffset == 0) {
                return (codePoint + delta) & 0xFFFF;
            }
            var address = ranges + 2 * middle + rangeOffset + 2 * (codePoint - start);
            if (address + 2 > cmapEnd) {
                return 0;
            }
            var glyph = u16(data, address);
            return glyph == 0 ? 0 : (glyph + delta) & 0xFFFF;
        }
        return 0;
    }

    /**
     * Looks a code point up in a trimmed table ({@code cmap} format 6).
     *
     * @param codePoint the code point
     * @return the glyph index, or 0
     */
    private int format6(int codePoint) throws MediaException.Malformed {
        if (cmap + 10 > cmapEnd) {
            return 0;
        }
        var first = u16(data, cmap + 6);
        var count = u16(data, cmap + 8);
        var index = codePoint - first;
        if (index < 0 || index >= count || cmap + 10 + 2 * index + 2 > cmapEnd) {
            return 0;
        }
        return u16(data, cmap + 10 + 2 * index);
    }

    /**
     * Looks a code point up in a segmented coverage ({@code cmap} format 12).
     *
     * @param codePoint the code point
     * @return the glyph index, or 0
     */
    private int format12(int codePoint) throws MediaException.Malformed {
        if (cmap + 16 > cmapEnd) {
            return 0;
        }
        var groups = u32(data, cmap + 12);
        if (groups < 0 || cmap + 16 + 12L * groups > cmapEnd) {
            return 0;
        }
        var low = 0L;
        var high = groups - 1L;
        while (low <= high) {
            var middle = (low + high) >>> 1;
            var group = cmap + 16 + 12 * (int) middle;
            var start = u32(data, group) & 0xFFFFFFFFL;
            var end = u32(data, group + 4) & 0xFFFFFFFFL;
            if (codePoint < start) {
                high = middle - 1;
            } else if (codePoint > end) {
                low = middle + 1;
            } else {
                var glyph = (u32(data, group + 8) & 0xFFFFFFFFL) + (codePoint - start);
                return glyph < numGlyphs ? (int) glyph : 0;
            }
        }
        return 0;
    }

    /**
     * Returns the advance width of a glyph.
     *
     * @param glyph the glyph index, below {@link #glyphCount()}
     * @return the advance in design units
     */
    public int advance(int glyph) throws MediaException.Malformed {
        var index = Math.min(glyph, numberOfHMetrics - 1);
        return u16(data, hmtx + 4 * index);
    }

    /**
     * Returns the vertical advance of a glyph: its {@code vmtx} advance height, or, for a font without
     * vertical metrics, the height FreeType synthesizes (and libass lays vertical text out with, as its
     * renderings show): the span of the {@code OS/2} typographic ascender and descender, else of the
     * {@code hhea} ones.
     *
     * @param glyph the glyph index, below {@link #glyphCount()}
     * @return the advance in design units
     */
    public int verticalAdvance(int glyph) throws MediaException.Malformed {
        if (vertical[0] >= 0) {
            var index = Math.min(glyph, vertical[2] - 1);
            return u16(data, vertical[0] + 4 * index);
        }
        var typo = metrics.typoAscender - metrics.typoDescender;
        return typo != 0 ? typo : ascender - descender;
    }

    /**
     * Returns the ink extents of a glyph as HarfBuzz's (MIT License) OpenType font functions give them,
     * in design units: for TrueType outlines the box of the glyph header with the {@code hmtx} left side
     * bearing as its left edge, for PostScript outlines the rounded box of the outline's points and the
     * control points of its curves.
     *
     * @param glyph the glyph index, below {@link #glyphCount()}
     * @return the x bearing, the y bearing (the top), the width and the height (negative, downwards)
     * @throws MediaException.Malformed if the glyph data is damaged
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     */
    public int[] extents(int glyph) throws MediaException.Malformed, MediaException.LimitExceeded {
        if (glyph < 0 || glyph >= numGlyphs) {
            throw new MediaException.Malformed("glyph " + glyph + " does not exist");
        }
        if (cff != null) {
            return pathExtents(cff.path(glyph));
        }
        var start = locaOffset(glyph);
        if (locaOffset(glyph + 1) - start < 10 || (long) start + 10 > glyfLength) {
            return new int[4];
        }
        var header = glyf + start;
        if (s16(data, header) == 0) {
            return new int[4];
        }
        var xMin = s16(data, header + 2);
        var yMin = s16(data, header + 4);
        var xMax = s16(data, header + 6);
        var yMax = s16(data, header + 8);
        var bearing = Math.min(xMin, xMax);
        var at = glyph < numberOfHMetrics ? hmtx + 4 * glyph + 2
                : hmtx + 4 * numberOfHMetrics + 2 * (glyph - numberOfHMetrics);
        if (at + 2 <= hmtx + hmtxLength) {
            bearing = s16(data, at);
        }
        return new int[]{bearing, Math.max(yMin, yMax), Math.max(xMin, xMax) - Math.min(xMin, xMax),
                Math.min(yMin, yMax) - Math.max(yMin, yMax)};
    }

    /**
     * {@return the extents of a PostScript outline: the rounded box of the start and end points and the
     * control points of its drawing segments}
     */
    private static int[] pathExtents(GlyphPath path) {
        double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY;
        var coordinates = path.coordinates();
        var at = 0;
        double currentX = 0, currentY = 0;
        for (var index = 0; index < path.size(); index++) {
            var verb = path.verb(index);
            var points = verb == GlyphPath.QUAD ? 2 : verb == GlyphPath.CUBIC ? 3 : 1;
            if (verb != GlyphPath.MOVE) {
                minX = Math.min(minX, currentX);
                maxX = Math.max(maxX, currentX);
                minY = Math.min(minY, currentY);
                maxY = Math.max(maxY, currentY);
                for (var point = 0; point < points; point++) {
                    minX = Math.min(minX, coordinates[at + 2 * point]);
                    maxX = Math.max(maxX, coordinates[at + 2 * point]);
                    minY = Math.min(minY, coordinates[at + 2 * point + 1]);
                    maxY = Math.max(maxY, coordinates[at + 2 * point + 1]);
                }
            }
            currentX = coordinates[at + 2 * points - 2];
            currentY = coordinates[at + 2 * points - 1];
            at += 2 * points;
        }
        var extents = new int[4];
        if (minX < maxX) {
            extents[0] = Math.round((float) minX);
            extents[2] = Math.round((float) maxX) - extents[0];
        }
        if (minY < maxY) {
            extents[1] = Math.round((float) maxY);
            extents[3] = Math.round((float) minY) - extents[1];
        }
        return extents;
    }

    /**
     * Returns the TrueType outline of a glyph, composite glyphs resolved.
     *
     * @param glyph the glyph index, below {@link #glyphCount()}
     * @return the outline in design units, y up; empty for a glyph without contours
     * @throws IllegalStateException if the font has PostScript outlines; see {@link #path(int)}
     * @throws MediaException.Malformed if the glyph data is damaged
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     */
    public GlyphOutline outline(int glyph) throws MediaException.Malformed, MediaException.LimitExceeded {
        if (cff != null) {
            throw new IllegalStateException("the font has PostScript outlines");
        }
        var builder = new OutlineBuilder();
        append(glyph, builder, 1, 0, 0, 1, 0, 0, 0);
        return builder.build();
    }

    /**
     * Returns the outline of a glyph, TrueType or PostScript.
     *
     * @param glyph the glyph index, below {@link #glyphCount()}
     * @return the outline in design units, y up; empty for a glyph without contours
     * @throws MediaException.Malformed if the glyph data is damaged
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     */
    public GlyphPath path(int glyph) throws MediaException.Malformed, MediaException.LimitExceeded {
        if (glyph < 0 || glyph >= numGlyphs) {
            throw new MediaException.Malformed("glyph " + glyph + " does not exist");
        }
        if (cff != null) {
            return cff.path(glyph);
        }
        var path = GlyphPath.of(outline(glyph));
        // the origin is the left phantom point, xMin minus the left side bearing, so a glyph whose bearing
        // differs from its xMin moves by the difference (TrueType: "Instructing TrueType Glyphs", phantom points)
        var shift = leftSideBearing(glyph) - glyphXMin(glyph);
        if (shift == 0 || path.isEmpty()) {
            return path;
        }
        var shifted = new GlyphPath();
        shifted.append(path, 1, 0, 0, 1, shift, 0);
        return shifted;
    }

    /**
     * {@return the left side bearing of a glyph in {@code hmtx}, or 0 when the table lacks it}
     *
     * @param glyph the glyph index
     */
    private int leftSideBearing(int glyph) throws MediaException.Malformed {
        var at = glyph < numberOfHMetrics ? hmtx + 4 * glyph + 2
                : hmtx + 4 * numberOfHMetrics + 2 * (glyph - numberOfHMetrics);
        return at + 2 <= hmtx + hmtxLength ? s16(data, at) : 0;
    }

    /**
     * {@return the bounds the font is read, outlined and shaped under}
     */
    MediaLimits limits() {
        return limits;
    }

    /**
     * {@return an upper estimate of the memory the font holds besides the file, in bytes}
     */
    public long footprint() {
        return 4096 + (cff == null ? 0 : cff.footprint());
    }

    /**
     * {@return the xMin of a glyph's header, 0 for a glyph without contours}
     *
     * @param glyph the glyph index
     */
    private int glyphXMin(int glyph) throws MediaException.Malformed {
        var start = locaOffset(glyph);
        return locaOffset(glyph + 1) - start >= 10 ? s16(data, glyf + start + 2) : 0;
    }

    /**
     * Appends the transformed contours of a glyph.
     *
     * @param glyph the glyph index
     * @param builder the outline receiving the contours
     * @param a the x scale of x
     * @param b the y scale of x
     * @param c the x scale of y
     * @param d the y scale of y
     * @param dx the x offset
     * @param dy the y offset
     * @param depth the composite nesting depth
     */
    private void append(int glyph, OutlineBuilder builder, double a, double b, double c, double d, double dx, double dy,
                        int depth) throws MediaException.Malformed, MediaException.LimitExceeded {
        if (glyph < 0 || glyph >= numGlyphs) {
            throw new MediaException.Malformed("glyph " + glyph + " does not exist");
        }
        var start = locaOffset(glyph);
        var end = locaOffset(glyph + 1);
        if (end <= start) {
            return;
        }
        if (end > glyfLength || end - start < 10) {
            throw new MediaException.Malformed("glyph " + glyph + " lies outside the glyf table");
        }
        var offset = glyf + start;
        var limit = glyf + end;
        var contours = s16(data, offset);
        if (contours >= 0) {
            simple(offset, limit, contours, builder, a, b, c, d, dx, dy);
        } else {
            LimitChecks.checkDepth(limits, depth + 1, "composite glyphs");
            composite(offset + 10, limit, builder, a, b, c, d, dx, dy, depth);
        }
    }

    /**
     * Appends the contours of a simple glyph.
     *
     * @param offset the start of the glyph
     * @param limit the end of the glyph
     * @param contours the number of contours
     * @param builder the outline receiving the contours
     * @param a the x scale of x
     * @param b the y scale of x
     * @param c the x scale of y
     * @param d the y scale of y
     * @param dx the x offset
     * @param dy the y offset
     */
    private void simple(int offset, int limit, int contours, OutlineBuilder builder, double a, double b, double c,
                        double d, double dx, double dy) throws MediaException.Malformed {
        var position = offset + 10;
        check(position + 2L * contours + 2, limit);
        var ends = new int[contours];
        var points = 0;
        for (var index = 0; index < contours; index++) {
            ends[index] = u16(data, position + 2 * index);
            if (index > 0 && ends[index] <= ends[index - 1]) {
                throw new MediaException.Malformed("glyph contour ends are not increasing");
            }
            points = ends[index] + 1;
        }
        if (contours == 0) {
            return;
        }
        if (builder.points() + points > MAX_POINTS) {
            throw new MediaException.Malformed("the glyph has more than " + MAX_POINTS + " points");
        }
        position += 2 * contours;
        var instructions = u16(data, position);
        position += 2 + instructions;
        var flags = new byte[points];
        for (var index = 0; index < points; ) {
            check(position + 1L, limit);
            var flag = data[position++];
            flags[index++] = flag;
            if ((flag & 8) != 0) {
                check(position + 1L, limit);
                var repeat = data[position++] & 0xFF;
                if (index + repeat > points) {
                    throw new MediaException.Malformed("glyph flags repeat past the last point");
                }
                for (var count = 0; count < repeat; count++) {
                    flags[index++] = flag;
                }
            }
        }
        var xs = new int[points];
        var ys = new int[points];
        position = coordinates(flags, xs, position, limit, 2, 16);
        coordinates(flags, ys, position, limit, 4, 32);
        var first = 0;
        for (var contour = 0; contour < contours; contour++) {
            var last = ends[contour];
            builder.beginContour();
            for (var index = first; index <= last; index++) {
                var x = xs[index];
                var y = ys[index];
                builder.point(a * x + c * y + dx, b * x + d * y + dy, (flags[index] & 1) != 0);
            }
            builder.endContour();
            first = last + 1;
        }
    }

    /**
     * Reads the x or y coordinates of a simple glyph, as absolute values.
     *
     * @param flags the point flags
     * @param values receives the coordinates
     * @param position the start of the coordinates
     * @param limit the end of the glyph
     * @param shortBit the flag bit of a one-byte delta
     * @param sameBit the flag bit of a repeated value or a positive one-byte delta
     * @return the position after the coordinates
     */
    private int coordinates(byte[] flags, int[] values, int position, int limit, int shortBit, int sameBit)
            throws MediaException.Malformed {
        var value = 0;
        for (var index = 0; index < flags.length; index++) {
            var flag = flags[index];
            if ((flag & shortBit) != 0) {
                check(position + 1L, limit);
                var delta = data[position++] & 0xFF;
                value += (flag & sameBit) != 0 ? delta : -delta;
            } else if ((flag & sameBit) == 0) {
                check(position + 2L, limit);
                value += s16(data, position);
                position += 2;
            }
            values[index] = value;
        }
        return position;
    }

    /**
     * Appends the components of a composite glyph.
     *
     * @param position the first component record
     * @param limit the end of the glyph
     * @param builder the outline receiving the contours
     * @param a the x scale of x
     * @param b the y scale of x
     * @param c the x scale of y
     * @param d the y scale of y
     * @param dx the x offset
     * @param dy the y offset
     * @param depth the composite nesting depth
     */
    private void composite(int position, int limit, OutlineBuilder builder, double a, double b, double c, double d,
                           double dx, double dy, int depth)
            throws MediaException.Malformed, MediaException.LimitExceeded {
        var base = builder.points();
        while (true) {
            check(position + 4L, limit);
            var flags = u16(data, position);
            var component = u16(data, position + 2);
            position += 4;
            double offsetX;
            double offsetY;
            var matched = (flags & 2) == 0;
            if ((flags & 1) != 0) {
                check(position + 4L, limit);
                offsetX = matched ? u16(data, position) : s16(data, position);
                offsetY = matched ? u16(data, position + 2) : s16(data, position + 2);
                position += 4;
            } else {
                check(position + 2L, limit);
                offsetX = matched ? data[position] & 0xFF : data[position];
                offsetY = matched ? data[position + 1] & 0xFF : data[position + 1];
                position += 2;
            }
            var parentPoint = (int) offsetX;
            var childPoint = (int) offsetY;
            if (matched) {
                offsetX = 0;
                offsetY = 0;
            }
            double sa = 1;
            double sb = 0;
            double sc = 0;
            double sd = 1;
            if ((flags & 8) != 0) {
                check(position + 2L, limit);
                sa = sd = f2dot14(position);
                position += 2;
            } else if ((flags & 64) != 0) {
                check(position + 4L, limit);
                sa = f2dot14(position);
                sd = f2dot14(position + 2);
                position += 4;
            } else if ((flags & 128) != 0) {
                check(position + 8L, limit);
                sa = f2dot14(position);
                sb = f2dot14(position + 2);
                sc = f2dot14(position + 4);
                sd = f2dot14(position + 6);
                position += 8;
            }
            var na = a * sa + c * sb;
            var nb = b * sa + d * sb;
            var nc = a * sc + c * sd;
            var nd = b * sc + d * sd;
            var nx = a * offsetX + c * offsetY + dx;
            var ny = b * offsetX + d * offsetY + dy;
            LimitChecks.checkEntries(limits, ++builder.components, "components of a composite glyph");
            var first = builder.points();
            append(component, builder, na, nb, nc, nd, nx, ny, depth + 1);
            if (matched) {
                builder.align(base + parentPoint, first + childPoint, first);
            }
            if ((flags & 32) == 0) {
                return;
            }
        }
    }

    /**
     * {@return a 2.14 fixed-point number}
     *
     * @param position its offset
     */
    private double f2dot14(int position) throws MediaException.Malformed {
        return s16(data, position) / 16384.0;
    }

    /**
     * Returns the offset of a glyph in the {@code glyf} table.
     *
     * @param glyph the glyph index, up to the glyph count
     * @return the offset
     */
    private int locaOffset(int glyph) throws MediaException.Malformed {
        if (longLoca) {
            var value = u32(data, loca + 4 * glyph);
            if (value < 0) {
                throw new MediaException.Malformed("a glyph offset is out of range");
            }
            return value;
        }
        return 2 * u16(data, loca + 2 * glyph);
    }

    /**
     * Checks that a read ends within the glyph.
     *
     * @param end the end of the read
     * @param limit the end of the glyph
     * @throws MediaException.Malformed if the read passes the end
     */
    private static void check(long end, int limit) throws MediaException.Malformed {
        if (end > limit) {
            throw new MediaException.Malformed("glyph data is truncated");
        }
    }

    /**
     * {@return a table offset, checked to lie within the file}
     *
     * @param data the font file
     * @param value the offset as read
     */
    private static int offset(byte[] data, int value) throws MediaException.Malformed {
        if (value < 0 || value > data.length) {
            throw new MediaException.Malformed("a font offset lies past the end of the file");
        }
        return value;
    }

    /**
     * {@return the 32-bit value of a four-character tag}
     *
     * @param name the tag
     */
    private static int tag(String name) {
        return name.charAt(0) << 24 | name.charAt(1) << 16 | name.charAt(2) << 8 | name.charAt(3);
    }

    /**
     * {@return an unsigned big-endian 16-bit value}
     *
     * @param data the bytes
     * @param offset the index of the first byte
     * @throws MediaException.Malformed if the value lies past the end
     */
    private static int u16(byte[] data, int offset) throws MediaException.Malformed {
        if (offset < 0 || offset + 2 > data.length) {
            throw new MediaException.Malformed("the font is truncated");
        }
        return (data[offset] & 0xFF) << 8 | data[offset + 1] & 0xFF;
    }

    /**
     * {@return a signed big-endian 16-bit value}
     *
     * @param data the bytes
     * @param offset the index of the first byte
     */
    private static int s16(byte[] data, int offset) throws MediaException.Malformed {
        return (short) u16(data, offset);
    }

    /**
     * {@return a big-endian 32-bit value}
     *
     * @param data the bytes
     * @param offset the index of the first byte
     * @throws MediaException.Malformed if the value lies past the end
     */
    private static int u24(byte[] data, int offset) throws MediaException.Malformed {
        if (offset < 0 || offset + 3 > data.length) {
            throw new MediaException.Malformed("the font is truncated");
        }
        return (data[offset] & 0xFF) << 16 | (data[offset + 1] & 0xFF) << 8 | data[offset + 2] & 0xFF;
    }

    private static int u32(byte[] data, int offset) throws MediaException.Malformed {
        if (offset < 0 || offset + 4 > data.length) {
            throw new MediaException.Malformed("the font is truncated");
        }
        return (data[offset] & 0xFF) << 24 | (data[offset + 1] & 0xFF) << 16 | (data[offset + 2] & 0xFF) << 8
                | data[offset + 3] & 0xFF;
    }

    /**
     * Collects contours of quadratic segments.
     */
    private static final class OutlineBuilder {
        private double[] xs = new double[64];
        private double[] ys = new double[64];
        private boolean[] onCurve = new boolean[64];
        private int[] ends = new int[8];
        private int count;
        private int contours;
        private int contourStart;

        /**
         * The components visited so far.
         */
        private int components;

        int points() {
            return count;
        }

        void beginContour() {
            contourStart = count;
        }

        void point(double x, double y, boolean on) {
            if (count == xs.length) {
                xs = Arrays.copyOf(xs, 2 * count);
                ys = Arrays.copyOf(ys, 2 * count);
                onCurve = Arrays.copyOf(onCurve, 2 * count);
            }
            xs[count] = x;
            ys[count] = y;
            onCurve[count] = on;
            count++;
        }

        void align(int anchor, int point, int from) throws MediaException.Malformed {
            if (anchor >= from || point >= count) {
                throw new MediaException.Malformed("a composite glyph matches a point that does not exist");
            }
            var shiftX = xs[anchor] - xs[point];
            var shiftY = ys[anchor] - ys[point];
            for (var index = from; index < count; index++) {
                xs[index] += shiftX;
                ys[index] += shiftY;
            }
        }

        void endContour() {
            if (count == contourStart) {
                return;
            }
            if (contours == ends.length) {
                ends = Arrays.copyOf(ends, 2 * contours);
            }
            ends[contours++] = count;
        }

        GlyphOutline build() {
            return new GlyphOutline(Arrays.copyOf(xs, count), Arrays.copyOf(ys, count), Arrays.copyOf(onCurve, count),
                    Arrays.copyOf(ends, contours));
        }
    }
}

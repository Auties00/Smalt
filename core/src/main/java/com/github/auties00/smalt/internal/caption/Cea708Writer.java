package com.github.auties00.smalt.internal.caption;

import com.github.auties00.smalt.internal.subtitle.StyledText;

import java.util.ArrayList;
import java.util.List;

/**
 * Writes the commands of the captions of one CEA-708 caption service, in the forms {@link Cea708Decoder} reads
 * (CEA-708-E sections 7 and 8).
 *
 * <p>A caption is laid out in rows of at most 32 columns, wrapped at spaces, in a window anchored by the caption's
 * alignment (its anchor point; 10, 50 or 90 percent of the screen from the top and from the left), with the
 * predefined window and pen styles 1, a transparent fill, the justification of the alignment and no word wrap. The
 * pen follows the format of the text: italics, underline, the text color and the background color, each component
 * at the nearest of its four levels, with the default white on black. Characters are coded in the G0 and G1 sets,
 * the G2 set after {@code EXT1}, and otherwise as 16-bit characters ({@code P16}); a character outside the Basic
 * Multilingual Plane is sent as U+FFFD.
 *
 * <p>Pop-on captions alternate between windows 0 and 1: a caption is written into the hidden window (deleted, then
 * defined anew) and shown by Display Windows, or by Toggle Windows when it replaces the caption shown, and erased by
 * Hide Windows. Roll-up captions use window 0, defined visible once with the rows of the roll-up, a carriage return
 * before each row after the first; paint-on captions clear window 0 and define it visible with the caption's rows,
 * then write them. Both are erased by Clear Windows.
 */
public final class Cea708Writer {
    private static final int COLUMNS = Cea608Writer.COLUMNS;
    private static final int MAX_ROWS = 15;

    private static final int CR = 0x0D;
    private static final int EXT1 = 0x10;
    private static final int P16 = 0x18;
    private static final int CLW = 0x88;
    private static final int DSW = 0x89;
    private static final int HDW = 0x8A;
    private static final int TGW = 0x8B;
    private static final int DLW = 0x8C;
    private static final int SPA = 0x90;
    private static final int SPC = 0x91;
    private static final int SPL = 0x92;
    private static final int SWA = 0x97;
    private static final int DF0 = 0x98;

    /**
     * The white of the default pen, each component at level 2.
     */
    private static final int WHITE = 0x2A;

    /**
     * The G2 code of each character of the G2 set.
     */
    private static final int[][] G2 = {{0x25, 0x2026}, {0x2A, 0x160}, {0x2C, 0x152}, {0x30, 0x2588}, {0x31, 0x2018},
            {0x32, 0x2019}, {0x33, 0x201C}, {0x34, 0x201D}, {0x35, 0x2022}, {0x39, 0x2122}, {0x3A, 0x161},
            {0x3C, 0x153}, {0x3D, 0x2120}, {0x3F, 0x178}, {0x76, 0x215B}, {0x77, 0x215C}, {0x78, 0x215D},
            {0x79, 0x215E}, {0x7A, 0x2502}, {0x7B, 0x2510}, {0x7C, 0x2514}, {0x7D, 0x2500}, {0x7E, 0x2518},
            {0x7F, 0x250C}};

    private final Cea608Writer.Mode mode;
    private final int rollRows;

    /**
     * The window shown by the last pop-on caption, or {@code -1}.
     */
    private int visible = -1;

    /**
     * The window the next pop-on caption is written into.
     */
    private int next;

    /**
     * Whether the roll-up window was defined.
     */
    private boolean started;

    /**
     * Whether the roll-up or paint-on window holds text.
     */
    private boolean shown;

    /**
     * The format of the pen, as {@link CaptionText#format(StyledText.Run)} makes them; the default pen is 0.
     */
    private int pen;

    /**
     * Constructs a writer.
     *
     * @param mode how the captions are written: {@link Cea608Writer.Mode#POP_ON}, {@link Cea608Writer.Mode#ROLL_UP}
     * or {@link Cea608Writer.Mode#PAINT_ON}
     * @param rollRows the rows of a roll-up caption, 2 to 4
     */
    public Cea708Writer(Cea608Writer.Mode mode, int rollRows) {
        this.mode = mode;
        this.rollRows = rollRows;
    }

    /**
     * Returns the commands that write a caption: that load it into a hidden window, for a pop-on caption, else that
     * show it.
     *
     * @param text the caption
     * @return the commands and characters, each whole; empty when the caption shows nothing
     */
    public List<byte[]> caption(StyledText text) {
        var rows = new ArrayList<List<CaptionText.Cell>>();
        for (var row : CaptionText.rows(text)) {
            rows.addAll(CaptionText.wrap(row, COLUMNS, List::size));
        }
        if (rows.isEmpty()) {
            return List.of();
        }
        var out = new ArrayList<byte[]>();
        var alignment = text.alignment() == 0 ? 2 : text.alignment();
        var width = 1;
        for (var row : rows) {
            width = Math.max(width, row.size());
        }
        switch (mode) {
            case POP_ON -> {
                var window = next;
                var shownRows = rows.subList(Math.max(0, rows.size() - MAX_ROWS), rows.size());
                out.add(new byte[]{(byte) DLW, (byte) (1 << window)});
                define(out, window, false, shownRows.size(), width, alignment);
                for (var index = 0; index < shownRows.size(); index++) {
                    out.add(new byte[]{(byte) SPL, (byte) index, 0});
                    write(out, shownRows.get(index));
                }
            }
            case ROLL_UP -> {
                if (!started) {
                    define(out, 0, true, rollRows, COLUMNS, alignment);
                    started = true;
                }
                for (var row : rows) {
                    if (shown) {
                        out.add(new byte[]{CR});
                    }
                    write(out, row);
                    shown = true;
                }
            }
            default -> {
                var shownRows = rows.subList(Math.max(0, rows.size() - MAX_ROWS), rows.size());
                if (started) {
                    out.add(new byte[]{(byte) CLW, 1});
                }
                define(out, 0, true, shownRows.size(), width, alignment);
                started = true;
                for (var index = 0; index < shownRows.size(); index++) {
                    out.add(new byte[]{(byte) SPL, (byte) index, 0});
                    write(out, shownRows.get(index));
                }
                shown = true;
            }
        }
        return out;
    }

    /**
     * Returns the commands that show the caption written: for a pop-on caption, Display Windows, or Toggle Windows
     * when another caption is shown.
     *
     * @return the commands; empty for the other modes, whose captions show as they are written
     */
    public List<byte[]> show() {
        if (mode != Cea608Writer.Mode.POP_ON) {
            return List.of();
        }
        var window = next;
        next = 1 - next;
        List<byte[]> commands = visible < 0 ? List.of(new byte[]{(byte) DSW, (byte) (1 << window)})
                : List.of(new byte[]{(byte) TGW, (byte) (1 << window | 1 << visible)});
        visible = window;
        return commands;
    }

    /**
     * Returns the commands that erase the caption shown: Hide Windows for a pop-on caption, Clear Windows otherwise.
     *
     * @return the commands; empty when nothing is shown
     */
    public List<byte[]> erase() {
        if (mode == Cea608Writer.Mode.POP_ON) {
            if (visible < 0) {
                return List.of();
            }
            var window = visible;
            visible = -1;
            return List.of(new byte[]{(byte) HDW, (byte) (1 << window)});
        }
        if (!shown) {
            return List.of();
        }
        shown = false;
        return List.of(new byte[]{(byte) CLW, 1});
    }

    /**
     * Adds the definition of a window with the predefined styles 1, then its attributes, and selects the default
     * pen.
     */
    private void define(List<byte[]> out, int window, boolean visible, int rows, int columns, int alignment) {
        var anchor = switch (alignment) {
            case 7 -> 0;
            case 8 -> 1;
            case 9 -> 2;
            case 4 -> 3;
            case 5 -> 4;
            case 6 -> 5;
            case 1 -> 6;
            case 3 -> 8;
            default -> 7;
        };
        var vertical = alignment >= 7 ? 10 : alignment >= 4 ? 50 : 90;
        var horizontal = switch ((alignment - 1) % 3) {
            case 0 -> 10;
            case 1 -> 50;
            default -> 90;
        };
        out.add(new byte[]{(byte) (DF0 + window), (byte) ((visible ? 0x20 : 0) | 0x18), (byte) (0x80 | vertical),
                (byte) horizontal, (byte) (anchor << 4 | (rows - 1)), (byte) (columns - 1), (byte) (1 << 3 | 1)});
        var justify = switch ((alignment - 1) % 3) {
            case 0 -> 0;
            case 1 -> 2;
            default -> 1;
        };
        // transparent fill, no border, left to right, bottom to top, no word wrap, snap
        out.add(new byte[]{(byte) SWA, (byte) 0xC0, 0, (byte) (3 << 2 | justify), 0});
        pen = 0;
    }

    /**
     * Adds the characters of a row, with the pen commands of its changes of format.
     */
    private void write(List<byte[]> out, List<CaptionText.Cell> row) {
        for (var cell : row) {
            if (cell.format() != pen) {
                setPen(out, cell.format());
            }
            out.add(character(cell.codePoint()));
        }
    }

    private void setPen(List<byte[]> out, int format) {
        var italic = CaptionText.italic(format);
        var underline = CaptionText.underline(format);
        if (italic != CaptionText.italic(pen) || underline != CaptionText.underline(pen)) {
            // text tag dialog, normal offset, standard size; no edge, default font
            out.add(new byte[]{(byte) SPA, 0x05, (byte) ((italic ? 0x80 : 0) | (underline ? 0x40 : 0))});
        }
        if (CaptionText.color(format) != CaptionText.color(pen)
                || CaptionText.background(format) != CaptionText.background(pen)) {
            var foreground = CaptionText.color(format) < 0 ? WHITE : CaptionText.color(format);
            var background = Math.max(0, CaptionText.background(format));
            out.add(new byte[]{(byte) SPC, (byte) foreground, (byte) background, 0});
        }
        pen = format;
    }

    /**
     * Returns the code of a character.
     *
     * @param codePoint the character
     * @return the code: one byte of G0 or G1, {@code EXT1} and a G2 byte, or {@code P16} and two bytes
     */
    static byte[] character(int codePoint) {
        if (codePoint == 0x266A) {
            return new byte[]{0x7F};
        }
        if (codePoint >= 0x20 && codePoint < 0x7F || codePoint >= 0xA0 && codePoint <= 0xFF) {
            return new byte[]{(byte) codePoint};
        }
        for (var entry : G2) {
            if (entry[1] == codePoint) {
                return new byte[]{EXT1, (byte) entry[0]};
            }
        }
        var value = codePoint > 0xFFFF ? 0xFFFD : codePoint;
        return new byte[]{P16, (byte) (value >> 8), (byte) value};
    }
}

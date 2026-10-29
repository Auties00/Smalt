package com.github.auties00.smalt.internal.caption;

import com.github.auties00.smalt.internal.subtitle.StyledText;

import java.util.ArrayList;
import java.util.List;

/**
 * Writes the CEA-608 byte pairs of the captions of one caption channel (CC1 to CC4) or text channel (T1 to T4), in
 * the forms {@link Cea608Decoder} reads (47 CFR 15.119, CEA-608-E).
 *
 * <p>A caption is laid out on the rows of the 15 by 32 screen, wrapped at spaces to 32 columns: at the bottom of the
 * screen (its last row on row 15), at the top (from row 1) for a top alignment and around row 8 for a middle one,
 * each row left aligned, centered or right aligned in the 32 columns by a preamble address code with its indent and
 * a tab offset. Colors are the nearest of the seven of CEA-608 (white, green, blue, cyan, red, yellow, magenta);
 * italics and underline are kept; a change of format inside a row is a mid-row code, which takes the place of the
 * space before the word it styles, or a column of its own. Characters of the basic set travel two to a pair, the
 * special and extended characters in pairs of their own (an extended character after the basic character a receiver
 * without the extended sets shows in its place); a character no set holds is sent as its base letter, else as a
 * space. Control codes are sent twice.
 *
 * <p>Pop-on captions are loaded into the non-displayed memory (Resume Caption Loading, Erase Non-displayed Memory)
 * and shown by End of Caption; roll-up captions (Roll-Up Captions with their rows) write each row at the base row 15
 * after a carriage return; paint-on captions erase the screen and write their rows directly (Resume Direct Captioning);
 * a text channel restarts its text (Text Restart) or resumes it (Resume Text Display) and writes each row after a
 * carriage return. A caption is erased by Erase Displayed Memory, and the text of a text channel by Text Restart. Every
 * run of pairs starts with a control code of its channel and mode, so that it may follow the pairs of another channel
 * of the field.
 */
public final class Cea608Writer {
    /**
     * The columns of the screen.
     */
    public static final int COLUMNS = 32;

    private static final int ROWS = 15;

    /**
     * The first bytes and the second byte bases of the preamble address codes of rows 1 to 15.
     */
    private static final int[][] PREAMBLES = {{0x11, 0x40}, {0x11, 0x60}, {0x12, 0x40}, {0x12, 0x60}, {0x15, 0x40},
            {0x15, 0x60}, {0x16, 0x40}, {0x16, 0x60}, {0x17, 0x40}, {0x17, 0x60}, {0x10, 0x40}, {0x13, 0x40},
            {0x13, 0x60}, {0x14, 0x40}, {0x14, 0x60}};

    private static final int RCL = 0x20;
    private static final int RU2 = 0x25;
    private static final int RDC = 0x29;
    private static final int TR = 0x2A;
    private static final int RTD = 0x2B;
    private static final int EDM = 0x2C;
    private static final int CR = 0x2D;
    private static final int ENM = 0x2E;
    private static final int EOC = 0x2F;

    /**
     * The colors of the preamble address and mid-row codes, two bits per component, by code.
     */
    private static final int[] COLORS = {0x3F, 0x0C, 0x03, 0x0F, 0x30, 0x3C, 0x33};

    /**
     * Enumerates the ways captions are written.
     */
    public enum Mode {
        /**
         * Pop-on captions of a caption channel.
         */
        POP_ON,

        /**
         * Roll-up captions of a caption channel.
         */
        ROLL_UP,

        /**
         * Paint-on captions of a caption channel.
         */
        PAINT_ON,

        /**
         * The text of a text channel.
         */
        TEXT
    }

    private final int field;
    private final int channelBit;
    private final Mode mode;
    private final int rollRows;

    /**
     * Whether the text of a text channel was restarted.
     */
    private boolean started;

    /**
     * Whether the displayed memory or the text memory holds text written by this writer.
     */
    private boolean shown;

    /**
     * The index of the first pair of the last caption written that changes what is shown.
     */
    private int lead;

    /**
     * Constructs a writer.
     *
     * @param channel the channel, 1 to 4 for CC1 to CC4 or T1 to T4
     * @param mode how the captions are written: {@link Mode#TEXT} for a text channel
     * @param rollRows the rows of a roll-up caption, 2 to 4
     */
    public Cea608Writer(int channel, Mode mode, int rollRows) {
        this.field = channel <= 2 ? 0 : 1;
        this.channelBit = (channel - 1) % 2 == 0 ? 0 : 0x08;
        this.mode = mode;
        this.rollRows = rollRows;
    }

    /**
     * {@return the field of the channel, 0 or 1}
     */
    public int field() {
        return field;
    }

    /**
     * {@return how the captions are written}
     */
    public Mode mode() {
        return mode;
    }

    /**
     * Returns the pairs that write a caption: that load it, for a pop-on caption, else that show it.
     *
     * @param text the caption
     * @return the pairs, {@code b1 << 8 | b2} without parity bits; empty when the caption shows nothing
     */
    public int[] caption(StyledText text) {
        var rows = new ArrayList<List<CaptionText.Cell>>();
        for (var row : CaptionText.rows(text)) {
            rows.addAll(CaptionText.wrap(row, COLUMNS, line -> tokens(line).size()));
        }
        if (rows.isEmpty()) {
            return new int[0];
        }
        var out = new ArrayList<Integer>();
        lead = -1;
        switch (mode) {
            case POP_ON -> {
                command(out, RCL);
                command(out, ENM);
            }
            case ROLL_UP -> command(out, RU2 + rollRows - 2);
            case PAINT_ON -> {
                command(out, RDC);
                if (shown) {
                    lead = out.size();
                    command(out, EDM);
                }
            }
            case TEXT -> command(out, started ? RTD : TR);
        }
        started = true;
        if (mode == Mode.POP_ON) {
            lead = 0;
        }
        var scrolls = mode == Mode.ROLL_UP || mode == Mode.TEXT;
        var first = scrolls ? 0 : Math.max(0, rows.size() - ROWS);
        var count = rows.size() - first;
        var alignment = text.alignment();
        var vertical = alignment >= 7 ? 0 : alignment >= 4 ? 1 : 2;
        var top = switch (vertical) {
            case 0 -> 1;
            case 1 -> Math.max(1, 8 - count / 2);
            default -> ROWS - count + 1;
        };
        for (var index = 0; index < count; index++) {
            var tokens = tokens(rows.get(first + index));
            if (scrolls && shown) {
                if (lead < 0) {
                    lead = out.size();
                }
                command(out, CR);
            }
            var row = scrolls ? ROWS : top + index;
            var horizontal = alignment == 0 ? 1 : (alignment - 1) % 3;
            var column = switch (horizontal) {
                case 0 -> 0;
                case 1 -> (COLUMNS - tokens.size()) / 2;
                default -> COLUMNS - tokens.size();
            };
            if (mode == Mode.TEXT) {
                column = 0;
            }
            var underline = initial(rows.get(first + index).getFirst().format()) & 1;
            var code = PREAMBLES[row - 1];
            control(out, code[0] << 8 | code[1] | 0x10 | (column / 4) << 1 | underline);
            if (column % 4 != 0) {
                control(out, 0x17 << 8 | 0x20 + column % 4);
            }
            if (lead < 0) {
                lead = out.size();
            }
            writeTokens(out, tokens);
            shown = true;
        }
        return out.stream().mapToInt(Integer::intValue).toArray();
    }

    /**
     * Returns the index of the first pair of the last caption written that changes what is shown: the carriage
     * return or erase that ends the caption before it, else the first character; 0 for a pop-on caption, which
     * {@link #show()} shows.
     *
     * @return the index into the pairs {@link #caption(StyledText)} returned
     */
    public int lead() {
        return lead;
    }

    /**
     * Returns the pairs that show the caption loaded: End of Caption for pop-on captions.
     *
     * @return the pairs; empty for the other modes, whose captions show as they are written
     */
    public int[] show() {
        if (mode != Mode.POP_ON) {
            return new int[0];
        }
        var out = new ArrayList<Integer>();
        command(out, EOC);
        shown = true;
        return out.stream().mapToInt(Integer::intValue).toArray();
    }

    /**
     * Returns the pairs that erase the caption shown: Erase Displayed Memory, or Text Restart for a text channel.
     *
     * @return the pairs
     */
    public int[] erase() {
        var out = new ArrayList<Integer>();
        command(out, mode == Mode.TEXT ? TR : EDM);
        shown = false;
        return out.stream().mapToInt(Integer::intValue).toArray();
    }

    /**
     * One column of a row: a character of the basic set, or a control code (a mid-row code, a special character or
     * an extended one), with the basic character an extended character replaces.
     *
     * @param text whether the token is a basic character
     * @param value the byte of the basic character, or the control code for channel 1
     * @param fallback the basic character before an extended one, or {@code -1}
     */
    private record Token(boolean text, int value, int fallback) {
    }

    /**
     * Returns the columns of a row: its characters, and the mid-row codes of its changes of format, each at the first
     * character of the new format, in place of the space before it when there is one.
     */
    private static List<Token> tokens(List<CaptionText.Cell> row) {
        var tokens = new ArrayList<Token>();
        var state = initial(row.isEmpty() ? 0 : row.getFirst().format());
        for (var cell : row) {
            if (cell.codePoint() == ' ') {
                tokens.add(new Token(true, ' ', -1));
                continue;
            }
            var target = attributes(cell.format());
            if (target != state) {
                var codes = midRows(state, target);
                var replaced = !tokens.isEmpty() && tokens.getLast().text && tokens.getLast().value == ' ';
                if (replaced) {
                    tokens.removeLast();
                }
                for (var code : codes) {
                    tokens.add(new Token(false, 0x1100 | code, -1));
                }
                state = target;
            }
            tokens.add(token(cell.codePoint()));
        }
        return tokens;
    }

    /**
     * Returns the token of a character.
     */
    private static Token token(int codePoint) {
        var basic = Cea608Characters.basicCode(codePoint);
        if (basic >= 0) {
            return new Token(true, basic, -1);
        }
        var code = Cea608Characters.extendedCode(codePoint);
        if (code >= 0) {
            return new Token(false, code, (code >> 8) == 0x11 ? -1 : Cea608Characters.fallback(codePoint));
        }
        var base = Cea608Characters.baseLetter(codePoint);
        return new Token(true, base >= 0 ? base : ' ', -1);
    }

    /**
     * Returns the attributes a preamble address code with an indent leaves for a row: white, not italic, underlined
     * when the row starts underlined in white.
     */
    private static int initial(int format) {
        var first = attributes(format);
        return first == (first & 1) ? first : 0;
    }

    /**
     * Returns the CEA-608 attributes of a format: the color code (0 to 6) in bits 1 to 3, italics in bit 4,
     * underline in bit 0.
     */
    private static int attributes(int format) {
        var rgb = CaptionText.color(format);
        var color = rgb < 0 ? 0 : nearest(rgb);
        return color << 1 | (CaptionText.italic(format) ? 0x10 : 0) | (CaptionText.underline(format) ? 1 : 0);
    }

    /**
     * Returns the second bytes of the mid-row codes that change the attributes: a color code, which also ends
     * italics, then the italics code when the target is italic; the italics code alone when only italics or
     * underline change, as it keeps the color.
     */
    private static int[] midRows(int from, int to) {
        var underline = to & 1;
        var color = to >> 1 & 7;
        if ((to & 0x10) == 0) {
            return new int[]{0x20 | color << 1 | underline};
        }
        if ((from & 0x0E) == (to & 0x0E)) {
            return new int[]{0x2E | underline};
        }
        return new int[]{0x20 | color << 1 | underline, 0x2E | underline};
    }

    /**
     * Returns the CEA-608 color nearest to a color.
     *
     * @param rgb222 the color as two bits per component
     * @return the color code, 0 (white) to 6 (magenta)
     */
    private static int nearest(int rgb222) {
        var best = 0;
        var distance = Integer.MAX_VALUE;
        for (var index = 0; index < COLORS.length; index++) {
            var candidate = COLORS[index];
            var red = (candidate >> 4 & 3) - (rgb222 >> 4 & 3);
            var green = (candidate >> 2 & 3) - (rgb222 >> 2 & 3);
            var blue = (candidate & 3) - (rgb222 & 3);
            var squared = red * red + green * green + blue * blue;
            if (squared < distance) {
                distance = squared;
                best = index;
            }
        }
        return best;
    }

    /**
     * Writes the pairs of the tokens of a row: basic characters two to a pair, each control code twice.
     */
    private void writeTokens(List<Integer> out, List<Token> tokens) {
        var pending = -1;
        for (var token : tokens) {
            var basic = token.text ? token.value : token.fallback;
            if (basic >= 0) {
                if (pending < 0) {
                    pending = basic;
                } else {
                    out.add(pending << 8 | basic);
                    pending = -1;
                }
            }
            if (!token.text) {
                if (pending >= 0) {
                    out.add(pending << 8);
                    pending = -1;
                }
                control(out, token.value);
            }
        }
        if (pending >= 0) {
            out.add(pending << 8);
        }
    }

    /**
     * Adds a miscellaneous control command, twice: first byte 0x14 in field 1 and 0x15 in field 2.
     */
    private void command(List<Integer> out, int command) {
        control(out, (field == 0 ? 0x14 : 0x15) << 8 | command);
    }

    /**
     * Adds a control code of channel 1, twice, with the channel bit of the writer's channel.
     */
    private void control(List<Integer> out, int code) {
        var pair = code | channelBit << 8;
        out.add(pair);
        out.add(pair);
    }
}

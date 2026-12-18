package com.github.auties00.smalt.internal.caption;

import java.util.Arrays;

/**
 * Decodes the CEA-608 caption channel CC1, CC2, CC3 or CC4, or the text channel T1, T2, T3 or T4, from
 * {@code cc_data} constructs (47 CFR 15.119, which CEA-608 extends with the extended character sets).
 *
 * <p>The decoder keeps the displayed and non-displayed memories of 15 rows of 32 columns, the cursor and the
 * attributes, and runs the pop-on, roll-up and paint-on styles. It commits a caption to the timeline at a memory
 * flip (End of Caption), an erase of displayed memory, a carriage return in roll-up style and a change of style.
 * A caption channel starts, and returns after {@link #reset()}, in the roll-up style of 2 rows with the cursor at
 * the start of the base row 15, so that the text of a stream picked up in the middle of a roll-up caption, before
 * any style command, is shown (see {@link #reset()}).
 * The data of a channel in text mode (after Resume Text Display or Text Restart, until a caption style command)
 * belongs to its text channel; extended data services ({@link com.github.auties00.smalt.subtitle.XdsDecoder}) and the
 * optional background attributes are read past and not shown.
 *
 * <p>A text channel (CEA-608-E section 7, 47 CFR 15.119(f)) shows its text memory of 15 rows: Text Restart erases it
 * and puts the cursor at the start of the top row, characters fill the row, a carriage return moves the cursor to
 * the start of the next row, rolling the rows up when it is on the bottom one; a preamble address code sets the
 * attributes and the indent but not the row. A carriage return and a Text Restart complete the caption shown, as a
 * carriage return completes a roll-up caption.
 *
 * <p>A byte
 * that fails its odd parity check makes its pair ignored, as does the repetition of a control code in the next pair
 * of the field that is not padding (an encoder that carries more pairs a frame than the field uses may put null
 * pairs between the two transmissions).
 */
public final class Cea608Decoder implements CaptionStream {
    private static final int ROWS = 15;
    private static final int COLUMNS = 32;

    /**
     * The rows (from 0) of the preamble address codes, by first byte (0x10 to 0x17) and by the bit 0x20 of the
     * second byte.
     */
    private static final int[][] PAC_ROWS = {{10, 10}, {0, 1}, {2, 3}, {11, 12}, {13, 14}, {4, 5}, {6, 7}, {8, 9}};

    /**
     * The colors of the preamble address and mid-row codes, two bits per component: white, green, blue, cyan, red,
     * yellow and magenta.
     */
    private static final int[] COLORS = {0x3F, 0x0C, 0x03, 0x0F, 0x30, 0x3C, 0x33};

    /**
     * The style a caption channel starts in, see {@link #reset()}.
     */
    private static final Style START_STYLE = Style.ROLL_UP;

    /**
     * The roll-up depth a caption channel starts with, see {@link #reset()}.
     */
    private static final int START_ROLL_ROWS = 2;

    private enum Style {
        POP_ON, ROLL_UP, PAINT_ON
    }

    private final CaptionTimeline timeline;
    private final int field;
    private final int channel;

    /**
     * Whether the decoder reads the text channel rather than the caption channel of its data channel.
     */
    private final boolean text;

    private int[][] displayed = new int[ROWS][COLUMNS];
    private int[][] hidden = new int[ROWS][COLUMNS];
    private Style style = START_STYLE;
    private int rollRows = START_ROLL_ROWS;
    private int row = ROWS - 1;
    private int column;
    private int color = 0x3F;
    private boolean italic;
    private boolean underline;

    /**
     * The data channel the last control code of the field addressed, 0 or 1.
     */
    private int activeChannel;

    /**
     * Whether the selected channel is in caption mode rather than text mode.
     */
    private boolean captionMode = true;

    /**
     * Whether extended data service bytes are being read (field 2).
     */
    private boolean xds;

    /**
     * The last control code pair, as {@code b1 << 8 | b2}, or {@code -1}.
     */
    private int lastControl = -1;

    /**
     * The time of the pair decoded.
     */
    private long now;

    /**
     * Records the whole state of the decoder between two of its calls.
     *
     * @return what puts the recorded state back
     */
    @Override
    public Runnable checkpoint() {
        var timeline = this.timeline.checkpoint();
        var displayed = copy(this.displayed);
        var hidden = copy(this.hidden);
        var style = this.style;
        var rollRows = this.rollRows;
        var row = this.row;
        var column = this.column;
        var color = this.color;
        var italic = this.italic;
        var underline = this.underline;
        var activeChannel = this.activeChannel;
        var captionMode = this.captionMode;
        var xds = this.xds;
        var lastControl = this.lastControl;
        var now = this.now;
        return () -> {
            timeline.run();
            this.displayed = copy(displayed);
            this.hidden = copy(hidden);
            this.style = style;
            this.rollRows = rollRows;
            this.row = row;
            this.column = column;
            this.color = color;
            this.italic = italic;
            this.underline = underline;
            this.activeChannel = activeChannel;
            this.captionMode = captionMode;
            this.xds = xds;
            this.lastControl = lastControl;
            this.now = now;
        };
    }

    /**
     * Copies a grid of cells.
     *
     * @param grid the cells to copy, by row
     * @return its copy
     */
    private static int[][] copy(int[][] grid) {
        var copy = new int[grid.length][];
        for (var index = 0; index < grid.length; index++) {
            copy[index] = grid[index].clone();
        }
        return copy;
    }

    /**
     * Constructs a decoder of one caption channel.
     *
     * @param timeline receives the screen
     * @param channel the channel, 1 to 4 for CC1 to CC4
     */
    public Cea608Decoder(CaptionTimeline timeline, int channel) {
        this(timeline, channel, false);
    }

    /**
     * Constructs a decoder of one caption or text channel.
     *
     * @param timeline receives the screen
     * @param channel the channel, 1 to 4 for CC1 to CC4 or T1 to T4
     * @param text whether the channel is the text channel T1 to T4 rather than the caption channel CC1 to CC4
     */
    public Cea608Decoder(CaptionTimeline timeline, int channel, boolean text) {
        this.timeline = timeline;
        this.field = channel <= 2 ? 0 : 1;
        this.channel = (channel - 1) & 1;
        this.text = text;
        if (text) {
            row = 0;
        }
    }

    @Override
    public void decode(byte[] data, long micros) {
        now = micros;
        for (var index = 0; index + 3 <= data.length; index += 3) {
            var header = data[index] & 0xFF;
            if ((header & 0x04) == 0 || (header & 0x03) != field) {
                continue;
            }
            pair(data[index + 1] & 0xFF, data[index + 2] & 0xFF);
        }
    }

    @Override
    public void finish(long micros) {
        timeline.finish(micros);
    }

    /**
     * {@inheritDoc}
     *
     * <p>Both memories are erased, as 47 CFR 79.101(f) (formerly 15.119) requires on a change of channel, data
     * channel or field, and a caption channel returns to its start state: the roll-up style with a window of 2
     * rows, its base row the bottom row 15 and the cursor in column 1. The specification leaves the style of a
     * receiver that has seen no style command open; it says that without an address code the roll-up base row
     * defaults to row 15 (79.101(f)(1)(ii)), that the smallest roll-up window is 2 rows (79.101(f)(1)), that a
     * Roll-Up command received in roll-up style only resizes the window, while one received in pop-on or paint-on
     * style erases both memories (79.101(f)(1)(iv) and (x)), and that Resume Caption Loading, Resume Direct
     * Captioning and End of Caption select the other styles whatever came before. Starting in roll-up therefore
     * shows text that precedes the first style command, keeps it when the stream's own Roll-Up command follows,
     * and lets a pop-on or paint-on stream take over at its first command. This matches the cues of the
     * {@code ffmpeg} command-line tool's caption decoder (black box) on the FATE sample {@code fate-sub-scte20.ts},
     * which starts in the middle of a 2-row roll-up caption: the text before its first Roll-Up command is shown
     * and is committed, then rolled up, by the first carriage return. A text channel starts with the cursor at the
     * start of the top row, as after Text Restart.
     */
    @Override
    public void reset() {
        displayed = new int[ROWS][COLUMNS];
        hidden = new int[ROWS][COLUMNS];
        style = START_STYLE;
        rollRows = START_ROLL_ROWS;
        row = text ? 0 : ROWS - 1;
        column = 0;
        resetAttributes();
        activeChannel = 0;
        captionMode = true;
        xds = false;
        lastControl = -1;
        timeline.reset();
    }

    /**
     * Decodes one byte pair of the field.
     *
     * @param b1 the first byte, with its parity bit
     * @param b2 the second byte, with its parity bit
     */
    void pair(int b1, int b2) {
        var parity1 = Integer.bitCount(b1) % 2 == 1;
        var parity2 = Integer.bitCount(b2) % 2 == 1;
        b1 &= 0x7F;
        b2 &= 0x7F;
        if (b1 == 0 && b2 == 0) {
            // padding: not a pair of the channel, so the repetition of a control code after it is still redundant
            return;
        }
        if (b1 >= 0x10 && b1 <= 0x1F) {
            if (!parity1 || !parity2) {
                return;
            }
            xds = false;
            var code = b1 << 8 | b2;
            if (code == lastControl) {
                lastControl = -1;
                return;
            }
            lastControl = code;
            activeChannel = (b1 & 0x08) != 0 ? 1 : 0;
            if (activeChannel == channel) {
                control(b1 & 0x17, b2);
            }
            return;
        }
        lastControl = -1;
        if (field == 1 && b1 >= 0x01 && b1 <= 0x0F) {
            xds = b1 != 0x0F;
            return;
        }
        if (xds || activeChannel != channel || !reading()) {
            return;
        }
        if (b1 >= 0x20 && parity1) {
            character(Cea608Characters.basic(b1));
        }
        if (b2 >= 0x20 && parity2) {
            character(Cea608Characters.basic(b2));
        }
        changed();
    }

    /**
     * Runs one control code of the selected channel.
     *
     * @param b1 the first byte without its channel bit, 0x10 to 0x17
     * @param b2 the second byte
     */
    private void control(int b1, int b2) {
        if (b2 < 0x20) {
            return;
        }
        if ((b1 == 0x14 || b1 == 0x15) && b2 <= 0x2F) {
            if (text) {
                textCommand(b2);
            } else {
                command(b2);
            }
            return;
        }
        if (!reading()) {
            return;
        }
        if (b2 >= 0x40) {
            preamble(b1, b2);
            return;
        }
        switch (b1) {
            case 0x11 -> {
                if (b2 <= 0x2F) {
                    midRow(b2);
                } else {
                    character(Cea608Characters.SPECIAL.charAt(b2 - 0x30));
                }
                changed();
            }
            case 0x12, 0x13 -> {
                if (column > 0) {
                    column--;
                }
                character((b1 == 0x12 ? Cea608Characters.EXTENDED_1
                        : Cea608Characters.EXTENDED_2).charAt(b2 - 0x20));
                changed();
            }
            case 0x17 -> {
                if (b2 >= 0x21 && b2 <= 0x23) {
                    column = Math.min(column + b2 - 0x20, COLUMNS - 1);
                }
            }
            default -> {
            }
        }
    }

    /**
     * Returns whether the data of the channel is in the mode the decoder reads: caption mode for a caption channel,
     * text mode for a text channel.
     */
    private boolean reading() {
        return captionMode != text;
    }

    private void preamble(int b1, int b2) {
        var target = PAC_ROWS[b1 & 7][(b2 & 0x20) != 0 ? 1 : 0];
        var attributes = b2 & 0x1F;
        resetAttributes();
        underline = (attributes & 1) != 0;
        if (attributes < 0x10) {
            var code = attributes >> 1;
            if (code == 7) {
                italic = true;
            } else {
                color = COLORS[code];
            }
            column = 0;
        } else {
            column = ((attributes & 0x0E) >> 1) * 4;
        }
        if (text) {
            return;
        }
        if (style == Style.ROLL_UP && target != row) {
            moveWindow(target);
        }
        row = target;
    }

    private void midRow(int b2) {
        var code = (b2 >> 1) & 7;
        underline = (b2 & 1) != 0;
        if (code == 7) {
            italic = true;
        } else {
            color = COLORS[code];
            italic = false;
        }
        put(' ');
    }

    private void command(int b2) {
        switch (b2) {
            case 0x20 -> {
                captionMode = true;
                if (style == Style.ROLL_UP) {
                    commit();
                    clear(displayed);
                    clear(hidden);
                    changed();
                }
                style = Style.POP_ON;
            }
            case 0x21 -> {
                if (captionMode && column > 0) {
                    column--;
                    memory()[row][column] = CaptionCells.EMPTY;
                    changed();
                }
            }
            case 0x24 -> {
                if (captionMode) {
                    Arrays.fill(memory()[row], column, COLUMNS, CaptionCells.EMPTY);
                    changed();
                }
            }
            case 0x25, 0x26, 0x27 -> {
                captionMode = true;
                var rows = b2 - 0x23;
                if (style != Style.ROLL_UP) {
                    commit();
                    clear(displayed);
                    clear(hidden);
                    style = Style.ROLL_UP;
                    row = ROWS - 1;
                    column = 0;
                } else if (rows < rollRows) {
                    for (var index = 0; index <= row - rows; index++) {
                        Arrays.fill(displayed[index], CaptionCells.EMPTY);
                    }
                }
                rollRows = rows;
                if (row < rollRows - 1) {
                    row = rollRows - 1;
                }
                changed();
            }
            case 0x29 -> {
                captionMode = true;
                if (style == Style.ROLL_UP) {
                    commit();
                    clear(displayed);
                    clear(hidden);
                    changed();
                }
                style = Style.PAINT_ON;
            }
            case 0x2A, 0x2B -> captionMode = false;
            case 0x2C -> {
                commit();
                clear(displayed);
                changed();
            }
            case 0x2D -> {
                if (captionMode && style == Style.ROLL_UP) {
                    commit();
                    var top = Math.max(0, row - rollRows + 1);
                    for (var index = top; index < row; index++) {
                        displayed[index] = displayed[index + 1];
                    }
                    if (top > 0) {
                        Arrays.fill(displayed[top - 1], CaptionCells.EMPTY);
                    }
                    displayed[row] = new int[COLUMNS];
                    column = 0;
                    resetAttributes();
                    changed();
                }
            }
            case 0x2E -> clear(hidden);
            case 0x2F -> {
                captionMode = true;
                commit();
                var swap = displayed;
                displayed = hidden;
                hidden = swap;
                style = Style.POP_ON;
                changed();
            }
            default -> {
            }
        }
    }

    /**
     * Runs one miscellaneous control command of the data channel of a text channel.
     *
     * @param b2 the second byte, 0x20 to 0x2F
     */
    private void textCommand(int b2) {
        switch (b2) {
            case 0x20, 0x25, 0x26, 0x27, 0x29, 0x2F -> captionMode = true;
            case 0x2A -> {
                captionMode = false;
                commit();
                clear(displayed);
                row = 0;
                column = 0;
                resetAttributes();
                changed();
            }
            case 0x2B -> captionMode = false;
            case 0x21 -> {
                if (!captionMode && column > 0) {
                    column--;
                    displayed[row][column] = CaptionCells.EMPTY;
                    changed();
                }
            }
            case 0x24 -> {
                if (!captionMode) {
                    Arrays.fill(displayed[row], column, COLUMNS, CaptionCells.EMPTY);
                    changed();
                }
            }
            case 0x2D -> {
                if (!captionMode) {
                    commit();
                    if (row < ROWS - 1) {
                        row++;
                    } else {
                        System.arraycopy(displayed, 1, displayed, 0, ROWS - 1);
                        displayed[ROWS - 1] = new int[COLUMNS];
                    }
                    column = 0;
                    resetAttributes();
                    changed();
                }
            }
            default -> {
            }
        }
    }

    /**
     * Moves the roll-up window, intact, to a new base row.
     */
    private void moveWindow(int base) {
        var moved = new int[ROWS][];
        for (var index = 0; index < ROWS; index++) {
            moved[index] = new int[COLUMNS];
        }
        for (var offset = 0; offset < rollRows; offset++) {
            var from = row - offset;
            var to = base - offset;
            if (from >= 0 && to >= 0) {
                moved[to] = displayed[from];
            }
        }
        displayed = moved;
        changed();
    }

    private void character(char value) {
        put(value);
    }

    private void put(char value) {
        memory()[row][column] = CaptionCells.cell(value, CaptionCells.attributes(color, italic, underline));
        if (column < COLUMNS - 1) {
            column++;
        }
    }

    private int[][] memory() {
        return style == Style.POP_ON ? hidden : displayed;
    }

    private void resetAttributes() {
        color = 0x3F;
        italic = false;
        underline = false;
    }

    private static void clear(int[][] memory) {
        for (var line : memory) {
            Arrays.fill(line, CaptionCells.EMPTY);
        }
    }

    private void commit() {
        timeline.commit(now);
    }

    private void changed() {
        var top = true;
        for (var index = 0; index < ROWS; index++) {
            if (CaptionCells.visible(displayed[index])) {
                top = index < ROWS / 2;
            }
        }
        timeline.changed(now, CaptionCells.text(displayed, top ? 8 : 0));
    }
}

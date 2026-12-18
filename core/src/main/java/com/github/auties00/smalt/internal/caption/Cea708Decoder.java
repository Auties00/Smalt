/* Ports AndroidX Media (ExoPlayer) at commit 13d82d7 (libraries/extractor/src/main/java/androidx/media3/extractor/text/
 * cea/Cea708Decoder.java: the predefined window and pen styles and their application by CueInfoBuilder.defineWindow,
 * the opacities of getArgbColorFromCeaColor and the anchor scales and screen padding of CueInfoBuilder.build).
 * Copyright (C) 2016 The Android Open Source Project; Apache License 2.0. Modified for Smalt. */
package com.github.auties00.smalt.internal.caption;

import com.github.auties00.smalt.internal.subtitle.StyledText;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;

/**
 * Decodes one CEA-708 caption service from the DTVCC caption channel packets carried in {@code cc_data}
 * constructs.
 *
 * <p>The decoder assembles the caption channel packets from the {@code cc_type} 3 and 2 byte pairs, picks the
 * service blocks of its service (1 to 63) and runs the eight windows of the service (CEA-708-E sections 8.4 to
 * 8.10): their definition with the predefined window and pen styles, visibility, the window attributes, the pen
 * attributes, color and location, the text of the G0, G1 and G2 code sets, the C0 and C1 commands, and the delay
 * and delay cancel commands, which hold the commands after a delay until it runs out or is cancelled. What a
 * service shows is the text of its visible windows, from the top window to the bottom one; a command that changes
 * the windows shown (a window shown, hidden, cleared, deleted, defined or restyled, a carriage return, a form feed,
 * an end of text) completes the caption shown before it.
 *
 * <p>The cue text carries what styled text holds of the styles: italics, underline, the foreground color and the
 * background (the pen's, or the window fill behind a transparent pen background) with their opacities, the font
 * style as a font family (the faces CEA-708 gives as examples) and the small and large pen sizes. Colors take each
 * component's four levels evenly from black to full intensity. The default look, white text on solid black, sets
 * no color, as for CEA-608. Text with the text tag "not to be displayed" takes its
 * cells as spaces. Characters are placed by the print direction of their window, carriage returns move by its
 * scroll direction, and word wrap moves a word that does not fit to the next line. A single visible window places
 * the cue: its anchor point gives the vertical alignment, the window's justification the horizontal one, and the
 * anchor position (over the 75 by 210 grid of absolute positions, or in percent) the position, inside a margin of
 * five percent of the frame on each side; a window is 42 columns wide at most, so a column is 1/42 of the width
 * inside the margins. Several visible windows are stacked and aligned to the top of the frame when the lowest one is
 * in its upper half. Pen offsets, edges, window borders and display effects have no form in styled text and are not
 * shown; flashing text is shown solid.
 */
public final class Cea708Decoder implements CaptionStream {
    private static final int MAX_ROWS = 16;
    private static final int MAX_COLUMNS = 64;

    /**
     * The most columns a window has (16:9 screens), which sets the width of a column.
     */
    private static final double SCREEN_COLUMNS = 42;

    /**
     * The fraction of the frame left on each side of the area windows are placed in.
     */
    private static final double MARGIN = 0.05;

    /**
     * The font size of the standard pen size, in reference pixels: one of the 15 rows of the area windows are placed
     * in.
     */
    private static final double STANDARD_SIZE = (1 - 2 * MARGIN) * StyledText.REFERENCE_HEIGHT / 15;

    /**
     * The font sizes of the small and large pen sizes, relative to the standard one: CEA-708 leaves them to the
     * decoder.
     */
    private static final double SMALL_SCALE = 0.75;
    private static final double LARGE_SCALE = 1.25;

    /**
     * The first bit of the format of a packed cell.
     */
    private static final int ATTRIBUTE_SHIFT = 21;

    /**
     * The most formats one screen distinguishes, as many as the bits above the code point of a packed cell hold.
     */
    private static final int MAX_FORMATS = (1 << (32 - ATTRIBUTE_SHIFT)) - 1;

    private static final int EXT1 = 0x10;
    private static final int DLY = 0x8D;
    private static final int DLC = 0x8E;
    private static final int RST = 0x8F;

    /**
     * The most bytes held while a delay runs; more cancel the delay.
     */
    private static final int MAX_HELD = 4096;

    /**
     * The delay end of a service that is not delayed.
     */
    private static final long NOT_DELAYED = Long.MIN_VALUE;

    private static final int LEFT_TO_RIGHT = 0;
    private static final int RIGHT_TO_LEFT = 1;
    private static final int TOP_TO_BOTTOM = 2;
    private static final int BOTTOM_TO_TOP = 3;

    private static final int JUSTIFY_LEFT = 0;
    private static final int JUSTIFY_RIGHT = 1;
    private static final int JUSTIFY_CENTER = 2;

    private static final int SOLID = 0;
    private static final int FLASH = 1;
    private static final int TRANSPARENT = 3;

    /**
     * White as the predefined pen styles and the minimum color list of CEA-708 code it (each component 2), and as
     * the full intensity of every component codes it.
     */
    private static final int WHITE = 0x2A;
    private static final int FULL_WHITE = 0x3F;
    private static final int BLACK = 0;

    private static final int SIZE_SMALL = 0;
    private static final int SIZE_LARGE = 2;

    /**
     * The text tag of text not to be displayed.
     */
    private static final int TAG_NOT_DISPLAYED = 15;

    /**
     * The font families of the font styles 1 to 7, the faces CEA-708 names for them: monospaced and proportional
     * with serifs, monospaced and proportional without serifs, casual, cursive and small capitals.
     */
    private static final String[] FONTS = {"", "Courier", "Times New Roman", "Helvetica Monospaced", "Arial", "Dom",
            "Coronet", "Engravers Gothic"};

    /**
     * The justification, print and scroll directions, word wrap and fill opacity of the predefined window styles 1
     * to 7, whose fill is black, border none and display effect snap.
     */
    private static final int[] WINDOW_STYLE_JUSTIFY = {JUSTIFY_LEFT, JUSTIFY_LEFT, JUSTIFY_CENTER, JUSTIFY_LEFT,
            JUSTIFY_LEFT, JUSTIFY_CENTER, JUSTIFY_LEFT};
    private static final int[] WINDOW_STYLE_PRINT = {LEFT_TO_RIGHT, LEFT_TO_RIGHT, LEFT_TO_RIGHT, LEFT_TO_RIGHT,
            LEFT_TO_RIGHT, LEFT_TO_RIGHT, TOP_TO_BOTTOM};
    private static final int[] WINDOW_STYLE_SCROLL = {BOTTOM_TO_TOP, BOTTOM_TO_TOP, BOTTOM_TO_TOP, BOTTOM_TO_TOP,
            BOTTOM_TO_TOP, BOTTOM_TO_TOP, RIGHT_TO_LEFT};
    private static final boolean[] WINDOW_STYLE_WORD_WRAP = {false, false, false, true, true, true, false};
    private static final int[] WINDOW_STYLE_FILL_OPACITY = {SOLID, TRANSPARENT, SOLID, SOLID, TRANSPARENT, SOLID,
            SOLID};

    /**
     * The font style and background opacity of the predefined pen styles 1 to 7, whose size is standard, text white
     * and solid, background black, and edges (uniform for styles 6 and 7) black.
     */
    private static final int[] PEN_STYLE_FONT = {0, 1, 2, 3, 4, 3, 4};
    private static final int[] PEN_STYLE_BACKGROUND_OPACITY = {SOLID, SOLID, SOLID, SOLID, SOLID, TRANSPARENT,
            TRANSPARENT};

    /**
     * The pen of predefined pen style 1, the pen of a new window.
     */
    private static final Pen DEFAULT_PEN = new Pen(1, 0, 0, false, false, WHITE, SOLID, BLACK, SOLID);

    private final CaptionTimeline timeline;
    private final int service;
    private final Window[] windows = new Window[8];

    /**
     * The caption channel packet being assembled.
     */
    private final byte[] packet = new byte[128];
    private int packetLength;
    private int packetSize = -1;

    /**
     * The service block bytes held while a delay runs.
     */
    private final ByteArrayOutputStream held = new ByteArrayOutputStream();
    private long delayEnd = NOT_DELAYED;

    private int current = -1;
    private long now;

    /**
     * Records the whole state of the decoder between two of its calls.
     *
     * @return what puts the recorded state back
     */
    @Override
    public Runnable checkpoint() {
        var timeline = this.timeline.checkpoint();
        var windows = new Window[this.windows.length];
        for (var index = 0; index < windows.length; index++) {
            windows[index] = new Window();
            windows[index].copyFrom(this.windows[index]);
        }
        var packet = this.packet.clone();
        var packetLength = this.packetLength;
        var packetSize = this.packetSize;
        var held = this.held.toByteArray();
        var delayEnd = this.delayEnd;
        var current = this.current;
        var now = this.now;
        return () -> {
            timeline.run();
            for (var index = 0; index < windows.length; index++) {
                this.windows[index].copyFrom(windows[index]);
            }
            System.arraycopy(packet, 0, this.packet, 0, packet.length);
            this.packetLength = packetLength;
            this.packetSize = packetSize;
            this.held.reset();
            this.held.writeBytes(held);
            this.delayEnd = delayEnd;
            this.current = current;
            this.now = now;
        };
    }

    /**
     * Constructs a decoder of one service.
     *
     * @param timeline receives the screen
     * @param service the caption service number, 1 to 63
     */
    public Cea708Decoder(CaptionTimeline timeline, int service) {
        this.timeline = timeline;
        this.service = service;
        for (var index = 0; index < windows.length; index++) {
            windows[index] = new Window();
        }
    }

    @Override
    public void decode(byte[] data, long micros) {
        resume(micros);
        now = micros;
        for (var index = 0; index + 3 <= data.length; index += 3) {
            var header = data[index] & 0xFF;
            if ((header & 0x04) == 0) {
                continue;
            }
            var type = header & 3;
            if (type == 3) {
                if (packetSize > 0) {
                    packet(packetLength);
                }
                var code = data[index + 1] & 0x3F;
                packetSize = code == 0 ? 128 : code * 2;
                packetLength = 0;
                append(data[index + 1], data[index + 2]);
            } else if (type == 2 && packetSize > 0) {
                append(data[index + 1], data[index + 2]);
            }
        }
    }

    @Override
    public void finish(long micros) {
        if (packetSize > 0) {
            packet(packetLength);
        }
        resume(micros);
        timeline.finish(micros);
    }

    @Override
    public void reset() {
        for (var window : windows) {
            window.delete();
        }
        current = -1;
        packetSize = -1;
        packetLength = 0;
        held.reset();
        delayEnd = NOT_DELAYED;
        timeline.reset();
    }

    private void append(byte first, byte second) {
        if (packetLength < packetSize) {
            packet[packetLength++] = first;
        }
        if (packetLength < packetSize) {
            packet[packetLength++] = second;
        }
        if (packetLength >= packetSize) {
            packet(packetLength);
        }
    }

    /**
     * Interprets the service blocks of the packet assembled.
     *
     * @param length the number of bytes assembled
     */
    private void packet(int length) {
        packetSize = -1;
        var position = 1;
        while (position < length) {
            var header = packet[position++] & 0xFF;
            var number = header >> 5;
            var size = header & 0x1F;
            if (number == 7 && size != 0) {
                if (position >= length) {
                    break;
                }
                number = packet[position++] & 0x3F;
            }
            if (number == 0 || size == 0) {
                break;
            }
            var end = Math.min(position + size, length);
            if (number == service) {
                input(Arrays.copyOfRange(packet, position, end));
            }
            position += size;
        }
    }

    /**
     * Takes the codes of one service block: runs them, or holds them while a delay runs, unless they cancel it.
     *
     * @param block the codes
     */
    private void input(byte[] block) {
        if (delayEnd == NOT_DELAYED) {
            run(block, 0, block.length);
            return;
        }
        held.writeBytes(block);
        var codes = held.toByteArray();
        var position = 0;
        while (position < codes.length) {
            var length = length(codes, position, codes.length);
            var code = codes[position] & 0xFF;
            if (code == DLC || code == RST) {
                held.reset();
                delayEnd = NOT_DELAYED;
                if (code == DLC) {
                    run(codes, 0, position);
                    run(codes, position + 1, codes.length);
                } else {
                    run(codes, position, codes.length);
                }
                return;
            }
            position += length;
        }
        if (codes.length > MAX_HELD) {
            held.reset();
            delayEnd = NOT_DELAYED;
            run(codes, 0, codes.length);
        }
    }

    /**
     * Runs the codes held by delays that have run out by a time.
     *
     * @param micros the time
     */
    private void resume(long micros) {
        while (delayEnd != NOT_DELAYED && micros >= delayEnd) {
            now = delayEnd;
            delayEnd = NOT_DELAYED;
            var codes = held.toByteArray();
            held.reset();
            run(codes, 0, codes.length);
        }
    }

    /**
     * Runs codes until a delay starts, holding the codes after it.
     *
     * @param codes the DTVCC service block bytes
     * @param start the index of the first code
     * @param end the index after the last code
     */
    private void run(byte[] codes, int start, int end) {
        var position = start;
        while (position < end) {
            if (delayEnd != NOT_DELAYED) {
                held.write(codes, position, end - position);
                return;
            }
            var length = length(codes, position, end);
            if (position + length > end) {
                return;
            }
            execute(codes, position);
            position += length;
        }
    }

    /**
     * Returns the length of a code with its parameters.
     *
     * @param codes the DTVCC service block bytes
     * @param position the index of the code
     * @param end the index after the last code
     * @return the length, past {@code end} when the code is cut off
     */
    private static int length(byte[] codes, int position, int end) {
        var code = codes[position] & 0xFF;
        if (code == EXT1) {
            if (position + 1 >= end) {
                return 2;
            }
            var extended = codes[position + 1] & 0xFF;
            if (extended < 0x20) {
                return 2 + (extended < 0x08 ? 0 : extended < 0x10 ? 1 : extended < 0x18 ? 2 : 3);
            }
            if (extended < 0x80 || extended >= 0xA0) {
                return 2;
            }
            if (extended < 0x88) {
                return 6;
            }
            if (extended < 0x90) {
                return 7;
            }
            return position + 2 < end ? 3 + (codes[position + 2] & 0x3F) : 3;
        }
        if (code < 0x10) {
            return 1;
        }
        if (code < 0x18) {
            return 2;
        }
        if (code < 0x20) {
            return 3;
        }
        if (code < 0x80 || code >= 0xA0) {
            return 1;
        }
        return 1 + switch (code) {
            case 0x88, 0x89, 0x8A, 0x8B, 0x8C, 0x8D -> 1;
            case 0x90, 0x92 -> 2;
            case 0x91 -> 3;
            case 0x97 -> 4;
            case 0x98, 0x99, 0x9A, 0x9B, 0x9C, 0x9D, 0x9E, 0x9F -> 6;
            default -> 0;
        };
    }

    /**
     * Runs one code whose parameters are all there.
     */
    private void execute(byte[] codes, int position) {
        var code = codes[position] & 0xFF;
        if (code == EXT1) {
            extended(codes[position + 1] & 0xFF);
        } else if (code < 0x20) {
            c0(code, codes, position + 1);
        } else if (code < 0x80) {
            character(code == 0x7F ? 0x266A : code);
        } else if (code < 0xA0) {
            c1(code, codes, position + 1);
        } else {
            character(code);
        }
    }

    private void c0(int code, byte[] codes, int p) {
        switch (code) {
            case 0x03 -> structural(() -> {
            });
            case 0x08 -> {
                var window = window();
                if (window != null && window.backspace() && window.visible) {
                    changed();
                }
            }
            case 0x0C -> structural(() -> {
                var window = window();
                if (window != null) {
                    window.clear();
                    window.row = 0;
                    window.column = 0;
                }
            });
            case 0x0D -> structural(() -> {
                var window = window();
                if (window != null) {
                    window.carriageReturn();
                }
            });
            case 0x0E -> structural(() -> {
                var window = window();
                if (window != null) {
                    window.clearLine();
                }
            });
            case 0x18 -> character((codes[p] & 0xFF) << 8 | (codes[p + 1] & 0xFF));
            default -> {
            }
        }
    }

    private void c1(int code, byte[] codes, int p) {
        if (code <= 0x87) {
            if (windows[code - 0x80].defined) {
                current = code - 0x80;
            }
            return;
        }
        switch (code) {
            case 0x88 -> structural(() -> eachWindow(codes[p], Window::clear));
            case 0x89 -> structural(() -> eachWindow(codes[p], window -> window.visible = true));
            case 0x8A -> structural(() -> eachWindow(codes[p], window -> window.visible = false));
            case 0x8B -> structural(() -> eachWindow(codes[p], window -> window.visible = !window.visible));
            case 0x8C -> structural(() -> {
                eachWindow(codes[p], Window::delete);
                if (current >= 0 && !windows[current].defined) {
                    current = -1;
                }
            });
            case DLY -> {
                var tenths = codes[p] & 0xFF;
                if (tenths > 0) {
                    delayEnd = now + tenths * 100_000L;
                }
            }
            case RST -> structural(() -> {
                for (var window : windows) {
                    window.delete();
                }
                current = -1;
            });
            case 0x90 -> {
                var window = window();
                if (window != null) {
                    var first = codes[p] & 0xFF;
                    var second = codes[p + 1] & 0xFF;
                    window.pen = window.pen.withAttributes(first & 3, first >> 4, second & 7, (second & 0x80) != 0,
                            (second & 0x40) != 0);
                }
            }
            case 0x91 -> {
                var window = window();
                if (window != null) {
                    var foreground = codes[p] & 0xFF;
                    var background = codes[p + 1] & 0xFF;
                    window.pen = window.pen.withColors(foreground & 0x3F, foreground >> 6, background & 0x3F,
                            background >> 6);
                }
            }
            case 0x92 -> {
                var window = window();
                if (window != null) {
                    window.row = Math.min(codes[p] & 0x0F, window.rows - 1);
                    window.column = Math.min(codes[p + 1] & 0x3F, window.columns - 1);
                }
            }
            case 0x97 -> structural(() -> {
                var window = window();
                if (window != null) {
                    var fill = codes[p] & 0xFF;
                    var directions = codes[p + 2] & 0xFF;
                    window.attributes(fill & 0x3F, fill >> 6, (directions & 0x40) != 0, (directions >> 4) & 3,
                            (directions >> 2) & 3, directions & 3);
                }
            });
            case 0x98, 0x99, 0x9A, 0x9B, 0x9C, 0x9D, 0x9E, 0x9F -> structural(() -> define(code - 0x98, codes, p));
            default -> {
            }
        }
    }

    private void extended(int code) {
        if (code >= 0x20 && code < 0x80) {
            var mapped = g2(code);
            if (mapped != 0) {
                character(mapped);
            }
        } else if (code == 0xA0) {
            character('_');
        }
    }

    /**
     * Maps a character of the G2 code set.
     *
     * @return the code point, or 0 for an unassigned code
     */
    private static int g2(int code) {
        return switch (code) {
            case 0x20 -> ' ';
            case 0x21 -> 0xA0;
            case 0x25 -> 0x2026;
            case 0x2A -> 0x160;
            case 0x2C -> 0x152;
            case 0x30 -> 0x2588;
            case 0x31 -> 0x2018;
            case 0x32 -> 0x2019;
            case 0x33 -> 0x201C;
            case 0x34 -> 0x201D;
            case 0x35 -> 0x2022;
            case 0x39 -> 0x2122;
            case 0x3A -> 0x161;
            case 0x3C -> 0x153;
            case 0x3D -> 0x2120;
            case 0x3F -> 0x178;
            case 0x76 -> 0x215B;
            case 0x77 -> 0x215C;
            case 0x78 -> 0x215D;
            case 0x79 -> 0x215E;
            case 0x7A -> 0x2502;
            case 0x7B -> 0x2510;
            case 0x7C -> 0x2514;
            case 0x7D -> 0x2500;
            case 0x7E -> 0x2518;
            case 0x7F -> 0x250C;
            default -> 0;
        };
    }

    /**
     * Defines or redefines a window (DF0 to DF7) and makes it the current one.
     *
     * <p>A new window takes window and pen style 1 for a style of 0; a redefined window takes a style when it
     * differs from the one it has, and keeps its attributes for a style of 0.
     */
    private void define(int index, byte[] codes, int p) {
        var window = windows[index];
        var rows = Math.min((codes[p + 3] & 0x0F) + 1, MAX_ROWS);
        var columns = Math.min((codes[p + 4] & 0x3F) + 1, MAX_COLUMNS);
        if (!window.defined) {
            window.reset(rows, columns);
        } else if (rows != window.rows || columns != window.columns) {
            window.resize(rows, columns);
        }
        window.visible = (codes[p] & 0x20) != 0;
        window.relative = (codes[p + 1] & 0x80) != 0;
        window.vertical = codes[p + 1] & 0x7F;
        window.horizontal = codes[p + 2] & 0xFF;
        window.anchor = (codes[p + 3] & 0xFF) >> 4;
        var windowStyle = (codes[p + 5] >> 3) & 7;
        var penStyle = codes[p + 5] & 7;
        if (windowStyle != 0 && windowStyle != window.windowStyle) {
            window.windowStyle = windowStyle;
            window.attributes(BLACK, WINDOW_STYLE_FILL_OPACITY[windowStyle - 1],
                    WINDOW_STYLE_WORD_WRAP[windowStyle - 1], WINDOW_STYLE_PRINT[windowStyle - 1],
                    WINDOW_STYLE_SCROLL[windowStyle - 1], WINDOW_STYLE_JUSTIFY[windowStyle - 1]);
        }
        if (penStyle != 0 && penStyle != window.penStyle) {
            window.penStyle = penStyle;
            window.pen = new Pen(1, 0, PEN_STYLE_FONT[penStyle - 1], false, false, WHITE, SOLID, BLACK,
                    PEN_STYLE_BACKGROUND_OPACITY[penStyle - 1]);
        }
        current = index;
    }

    private void eachWindow(byte bitmap, java.util.function.Consumer<Window> action) {
        for (var index = 0; index < 8; index++) {
            if ((bitmap >> index & 1) != 0 && windows[index].defined) {
                action.accept(windows[index]);
            }
        }
    }

    private Window window() {
        return current >= 0 && windows[current].defined ? windows[current] : null;
    }

    private void character(int codePoint) {
        var window = window();
        if (window == null) {
            return;
        }
        window.write(window.pen.textTag() == TAG_NOT_DISPLAYED ? ' ' : codePoint);
        if (window.visible) {
            changed();
        }
    }

    /**
     * Runs a command that may change the windows shown, completing the caption shown before it when it does.
     */
    private void structural(Runnable command) {
        var before = text();
        command.run();
        var after = text();
        if (!after.equals(before)) {
            timeline.commit(now);
            timeline.changed(now, after);
        }
    }

    private void changed() {
        timeline.changed(now, text());
    }

    /**
     * Returns the text of the visible windows, from the top window down, placed as the class documentation says.
     */
    private StyledText text() {
        var visible = new ArrayList<Window>();
        for (var window : windows) {
            if (window.defined && window.visible && window.shows()) {
                visible.add(window);
            }
        }
        if (visible.isEmpty()) {
            return StyledText.EMPTY;
        }
        visible.sort(Comparator.comparingDouble(Window::y));
        var looks = new HashMap<Look, Integer>();
        var formats = new ArrayList<StyledText.Run>();
        var lines = new ArrayList<int[]>();
        for (var window : visible) {
            for (var line : window.lines()) {
                var packed = new int[line.length];
                for (var index = 0; index < line.length; index++) {
                    var cell = line[index];
                    if (cell.codePoint() == 0) {
                        continue;
                    }
                    var look = new Look(cell.pen(), window.fill, window.fillOpacity);
                    var format = looks.get(look);
                    if (format == null) {
                        format = Math.min(formats.size(), MAX_FORMATS - 1);
                        if (format == formats.size()) {
                            formats.add(look.run());
                            looks.put(look, format);
                        }
                    }
                    packed[index] = (format + 1) << ATTRIBUTE_SHIFT | cell.codePoint();
                }
                lines.add(packed);
            }
        }
        var text = CaptionCells.text(lines.toArray(new int[0][]), 0, attributes -> attributes == 0
                ? StyledText.Run.of("", 0) : formats.get((attributes >>> ATTRIBUTE_SHIFT) - 1));
        if (text.equals(StyledText.EMPTY)) {
            return text;
        }
        if (visible.size() > 1) {
            return visible.getLast().y() < 0.5 ? text.withPlacement(8, Double.NaN, Double.NaN) : text;
        }
        return visible.getFirst().place(text);
    }

    /**
     * Returns a color with an opacity as {@code 0xAARRGGBB}: solid and flashing opaque, translucent half
     * transparent.
     *
     * @param rgb222 the color as two bits per component
     * @param opacity the opacity code
     */
    private static long argb(int rgb222, int opacity) {
        var alpha = switch (opacity) {
            case SOLID, FLASH -> 0xFF;
            case TRANSPARENT -> 0;
            default -> 0x7F;
        };
        return (long) alpha << 24 | CaptionCells.rgb(rgb222);
    }

    /**
     * Holds the attributes and colors of a pen.
     *
     * @param size the pen size: 0 small, 1 standard, 2 large
     * @param textTag the text tag, 0 to 15
     * @param font the font style, 0 to 7
     * @param italic whether the text is italic
     * @param underline whether the text is underlined
     * @param foreground the foreground color as two bits per component
     * @param foregroundOpacity the opacity of the foreground
     * @param background the background color as two bits per component
     * @param backgroundOpacity the opacity of the background
     */
    private record Pen(int size, int textTag, int font, boolean italic, boolean underline, int foreground,
                       int foregroundOpacity, int background, int backgroundOpacity) {
        Pen withAttributes(int size, int textTag, int font, boolean italic, boolean underline) {
            return new Pen(size, textTag, font, italic, underline, foreground, foregroundOpacity, background,
                    backgroundOpacity);
        }

        Pen withColors(int foreground, int foregroundOpacity, int background, int backgroundOpacity) {
            return new Pen(size, textTag, font, italic, underline, foreground, foregroundOpacity, background,
                    backgroundOpacity);
        }
    }

    /**
     * Holds what a character cell looks like: its pen and the fill of its window.
     *
     * @param pen the pen the character was written with
     * @param fill the fill color of the window as two bits per component
     * @param fillOpacity the opacity of the fill
     */
    private record Look(Pen pen, int fill, int fillOpacity) {
        /**
         * Returns the format of the cells with this look.
         */
        StyledText.Run run() {
            var style = (pen.italic() ? StyledText.ITALIC : 0) | (pen.underline() ? StyledText.UNDERLINE : 0);
            var white = pen.foreground() == WHITE || pen.foreground() == FULL_WHITE;
            var color = white && pen.foregroundOpacity() <= FLASH ? StyledText.NO_COLOR
                    : argb(pen.foreground(), pen.foregroundOpacity());
            var transparentPen = pen.backgroundOpacity() == TRANSPARENT;
            var backgroundColor = transparentPen ? fill : pen.background();
            var backgroundOpacity = transparentPen ? fillOpacity : pen.backgroundOpacity();
            var background = backgroundColor == BLACK && backgroundOpacity <= FLASH ? StyledText.NO_COLOR
                    : argb(backgroundColor, backgroundOpacity);
            var size = switch (pen.size()) {
                case SIZE_SMALL -> STANDARD_SIZE * SMALL_SCALE;
                case SIZE_LARGE -> STANDARD_SIZE * LARGE_SCALE;
                default -> Double.NaN;
            };
            return new StyledText.Run("", style, color, background, FONTS[pen.font()], size, StyledText.NO_KARAOKE);
        }
    }

    /**
     * Holds a character and the pen it was written with.
     *
     * @param codePoint the character, 0 for an empty cell
     * @param pen the pen, {@code null} for an empty cell
     */
    private record Cell(int codePoint, Pen pen) {
        static final Cell EMPTY = new Cell(0, null);
    }

    /**
     * Holds one caption window.
     *
     * <p>A window's text runs in lines along its print direction: rows for left-to-right and right-to-left print,
     * columns for top-to-bottom and bottom-to-top print. Positions along a line count from where the print direction
     * starts, and a carriage return moves to the next line in the scroll direction.
     */
    private static final class Window {
        boolean defined;
        boolean visible;
        boolean relative;
        int vertical;
        int horizontal;
        int anchor;
        int rows;
        int columns;
        int windowStyle;
        int penStyle;
        int fill;
        int fillOpacity;
        boolean wordWrap;
        int print;
        int scroll;
        int justify;
        Cell[][] cells = new Cell[0][];
        int row;
        int column;
        Pen pen = DEFAULT_PEN;

        void copyFrom(Window from) {
            defined = from.defined;
            visible = from.visible;
            relative = from.relative;
            vertical = from.vertical;
            horizontal = from.horizontal;
            anchor = from.anchor;
            rows = from.rows;
            columns = from.columns;
            windowStyle = from.windowStyle;
            penStyle = from.penStyle;
            fill = from.fill;
            fillOpacity = from.fillOpacity;
            wordWrap = from.wordWrap;
            print = from.print;
            scroll = from.scroll;
            justify = from.justify;
            cells = new Cell[from.cells.length][];
            for (var index = 0; index < cells.length; index++) {
                cells[index] = from.cells[index].clone();
            }
            row = from.row;
            column = from.column;
            pen = from.pen;
        }

        void reset(int rows, int columns) {
            defined = true;
            this.rows = rows;
            this.columns = columns;
            cells = new Cell[rows][columns];
            clear();
            row = 0;
            column = 0;
            windowStyle = 1;
            penStyle = 1;
            attributes(BLACK, SOLID, false, LEFT_TO_RIGHT, BOTTOM_TO_TOP, JUSTIFY_LEFT);
            pen = DEFAULT_PEN;
        }

        void attributes(int fill, int fillOpacity, boolean wordWrap, int print, int scroll, int justify) {
            this.fill = fill;
            this.fillOpacity = fillOpacity;
            this.wordWrap = wordWrap;
            this.print = print;
            this.scroll = scroll;
            this.justify = justify;
            if (rows > 0) {
                row = Math.clamp(row, 0, rows - 1);
                column = Math.clamp(column, 0, columns - 1);
            }
        }

        void resize(int rows, int columns) {
            var resized = new Cell[rows][columns];
            for (var line : resized) {
                Arrays.fill(line, Cell.EMPTY);
            }
            for (var index = 0; index < Math.min(rows, this.rows); index++) {
                System.arraycopy(cells[index], 0, resized[index], 0, Math.min(columns, this.columns));
            }
            cells = resized;
            this.rows = rows;
            this.columns = columns;
            row = Math.min(row, rows - 1);
            column = Math.min(column, columns - 1);
        }

        void clear() {
            for (var line : cells) {
                Arrays.fill(line, Cell.EMPTY);
            }
        }

        void delete() {
            defined = false;
            visible = false;
            cells = new Cell[0][];
            rows = 0;
            columns = 0;
            windowStyle = 0;
            penStyle = 0;
            pen = DEFAULT_PEN;
        }

        boolean horizontal() {
            return print == LEFT_TO_RIGHT || print == RIGHT_TO_LEFT;
        }

        int lineCount() {
            return horizontal() ? rows : columns;
        }

        int lineLength() {
            return horizontal() ? columns : rows;
        }

        /**
         * Returns the line of the pen.
         */
        int line() {
            return horizontal() ? row : column;
        }

        /**
         * Returns the position of the pen along its line, which is {@link #lineLength()} or {@code -1} past the
         * last character of a full line of a window with word wrap.
         */
        int position() {
            return switch (print) {
                case RIGHT_TO_LEFT -> columns - 1 - column;
                case TOP_TO_BOTTOM -> row;
                case BOTTOM_TO_TOP -> rows - 1 - row;
                default -> column;
            };
        }

        void move(int line, int position) {
            if (horizontal()) {
                row = line;
                column = print == RIGHT_TO_LEFT ? columns - 1 - position : position;
            } else {
                column = line;
                row = print == BOTTOM_TO_TOP ? rows - 1 - position : position;
            }
        }

        Cell get(int line, int position) {
            return horizontal() ? cells[line][print == RIGHT_TO_LEFT ? columns - 1 - position : position]
                    : cells[print == BOTTOM_TO_TOP ? rows - 1 - position : position][line];
        }

        void set(int line, int position, Cell cell) {
            if (horizontal()) {
                cells[line][print == RIGHT_TO_LEFT ? columns - 1 - position : position] = cell;
            } else {
                cells[print == BOTTOM_TO_TOP ? rows - 1 - position : position][line] = cell;
            }
        }

        /**
         * Returns the step from a line to the next one: down or right, or up or left when the window scrolls top to
         * bottom or left to right (a scroll direction along the print direction counts as the default one).
         */
        int step() {
            return horizontal() ? (scroll == TOP_TO_BOTTOM ? -1 : 1) : (scroll == LEFT_TO_RIGHT ? -1 : 1);
        }

        /**
         * Writes a character at the pen and moves the pen along the print direction, wrapping a word that does not
         * fit to the next line when the window has word wrap.
         */
        void write(int codePoint) {
            var position = position();
            if (position >= lineLength()) {
                if (codePoint == ' ') {
                    carriageReturn();
                    return;
                }
                wrap();
                position = position();
            }
            set(line(), position, new Cell(codePoint, pen));
            var next = position + 1;
            if (next >= lineLength() && !wordWrap) {
                next = lineLength() - 1;
            }
            move(line(), next);
        }

        /**
         * Moves the word at the end of the pen's line to the start of the next line.
         */
        void wrap() {
            var line = line();
            var length = lineLength();
            var start = length;
            while (start > 0 && !blank(get(line, start - 1))) {
                start--;
            }
            if (start == 0) {
                carriageReturn();
                return;
            }
            var word = new Cell[length - start];
            for (var index = start; index < length; index++) {
                word[index - start] = get(line, index);
                set(line, index, Cell.EMPTY);
            }
            carriageReturn();
            var next = line();
            for (var index = 0; index < word.length; index++) {
                set(next, index, word[index]);
            }
            move(next, word.length);
        }

        private static boolean blank(Cell cell) {
            return cell.codePoint() == 0 || cell.codePoint() == ' ';
        }

        /**
         * Moves the pen to the start of the next line, scrolling the lines when it is the last one.
         */
        void carriageReturn() {
            var step = step();
            var next = line() + step;
            if (next < 0 || next >= lineCount()) {
                next = line();
                var first = step > 0 ? 0 : lineCount() - 1;
                var last = lineCount() - 1 - first;
                for (var index = first; index != last; index += step) {
                    for (var position = 0; position < lineLength(); position++) {
                        set(index, position, get(index + step, position));
                    }
                }
                for (var position = 0; position < lineLength(); position++) {
                    set(last, position, Cell.EMPTY);
                }
            }
            move(next, 0);
        }

        /**
         * Erases the pen's line and moves the pen to its start.
         */
        void clearLine() {
            var line = line();
            for (var position = 0; position < lineLength(); position++) {
                set(line, position, Cell.EMPTY);
            }
            move(line, 0);
        }

        /**
         * Moves the pen back one position and erases it.
         *
         * @return whether a position was erased
         */
        boolean backspace() {
            var position = Math.min(position(), lineLength());
            if (position <= 0) {
                return false;
            }
            set(line(), position - 1, Cell.EMPTY);
            move(line(), position - 1);
            return true;
        }

        /**
         * Returns whether a line of the window holds a character.
         */
        boolean shows() {
            for (var line : cells) {
                for (var cell : line) {
                    if (cell.codePoint() != 0) {
                        return true;
                    }
                }
            }
            return false;
        }

        /**
         * Returns the lines of the window in reading order, each from where its print direction starts: rows from
         * the top for horizontal print, columns in the scroll order for vertical print.
         */
        List<Cell[]> lines() {
            var result = new ArrayList<Cell[]>();
            var count = lineCount();
            var descending = !horizontal() && step() < 0;
            for (var index = 0; index < count; index++) {
                var line = descending ? count - 1 - index : index;
                var cells = new Cell[lineLength()];
                for (var position = 0; position < cells.length; position++) {
                    cells[position] = get(line, position);
                }
                result.add(cells);
            }
            return result;
        }

        /**
         * Returns the vertical position of the anchor, from 0 to 1 within the area windows are placed in.
         */
        double y() {
            return Math.clamp(relative ? vertical / 99.0 : vertical / 74.0, 0, 1);
        }

        /**
         * Places the text of the window alone on screen.
         */
        StyledText place(StyledText text) {
            var x = Math.clamp(relative ? horizontal / 99.0 : horizontal / 209.0, 0, 1);
            var point = anchor > 8 ? 0 : anchor;
            var anchorColumn = point % 3;
            var alignmentColumn = anchorColumn;
            if (horizontal()) {
                alignmentColumn = switch (justify) {
                    case JUSTIFY_RIGHT -> 2;
                    case JUSTIFY_CENTER -> 1;
                    default -> 0;
                };
                var width = columns / SCREEN_COLUMNS;
                x = Math.clamp(x + (alignmentColumn - anchorColumn) * width / 2, 0, 1);
            }
            var alignment = switch (point / 3) {
                case 0 -> 7;
                case 1 -> 4;
                default -> 1;
            } + alignmentColumn;
            var scale = 1 - 2 * MARGIN;
            return text.withPlacement(alignment, MARGIN + scale * x, MARGIN + scale * y());
        }
    }
}

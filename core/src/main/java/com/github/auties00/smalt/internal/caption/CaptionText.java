package com.github.auties00.smalt.internal.caption;

import com.github.auties00.smalt.internal.subtitle.StyledText;

import java.util.ArrayList;
import java.util.List;
import java.util.function.ToIntFunction;

/**
 * Lays out the text of a caption to encode: its rows of characters, each with the format a caption encoder can
 * code, and the wrapping of rows too wide for the screen.
 */
public final class CaptionText {
    private static final int ITALIC = 1 << 14;
    private static final int UNDERLINE = 1 << 15;

    /**
     * Holds one character of a row and its format.
     *
     * @param codePoint the character
     * @param format the italic and underline flags and the colors, as {@link #format(StyledText.Run)} makes them
     */
    public record Cell(int codePoint, int format) {
    }

    private CaptionText() {
        throw new AssertionError();
    }

    /**
     * Returns the rows of a caption: its lines, every white space character a space, without their leading and
     * trailing spaces and without the empty ones.
     *
     * @param text the styled text
     * @return the rows, from the top
     */
    public static List<List<Cell>> rows(StyledText text) {
        var rows = new ArrayList<List<Cell>>();
        var row = new ArrayList<Cell>();
        for (var run : text.runs()) {
            if ((run.style() & StyledText.HIDDEN) != 0) {
                continue;
            }
            var format = format(run);
            for (var index = 0; index < run.text().length(); ) {
                var codePoint = run.text().codePointAt(index);
                index += Character.charCount(codePoint);
                if (codePoint == '\n') {
                    addRow(rows, row);
                    row = new ArrayList<>();
                } else if (Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint)) {
                    row.add(new Cell(' ', format));
                } else if (!Character.isISOControl(codePoint)) {
                    row.add(new Cell(codePoint, format));
                }
            }
        }
        addRow(rows, row);
        return rows;
    }

    private static void addRow(List<List<Cell>> rows, List<Cell> row) {
        var start = 0;
        var end = row.size();
        while (start < end && row.get(start).codePoint() == ' ') {
            start++;
        }
        while (end > start && row.get(end - 1).codePoint() == ' ') {
            end--;
        }
        if (start < end) {
            rows.add(List.copyOf(row.subList(start, end)));
        }
    }

    /**
     * Wraps a row into rows no wider than a width, breaking at spaces and inside a word only when the word alone is
     * too wide.
     *
     * @param row the styled characters of one row
     * @param max the widest a row may be
     * @param width measures a row; a row is never narrower than its start
     * @return the rows
     */
    public static List<List<Cell>> wrap(List<Cell> row, int max, ToIntFunction<List<Cell>> width) {
        var result = new ArrayList<List<Cell>>();
        var rest = row;
        while (!rest.isEmpty()) {
            if (width.applyAsInt(rest) <= max) {
                result.add(rest);
                break;
            }
            var cut = -1;
            for (var index = 1; index < rest.size(); index++) {
                if (rest.get(index).codePoint() == ' ') {
                    if (width.applyAsInt(rest.subList(0, index)) > max) {
                        break;
                    }
                    cut = index;
                }
            }
            int next;
            if (cut < 0) {
                cut = 1;
                while (cut < rest.size() && width.applyAsInt(rest.subList(0, cut + 1)) <= max) {
                    cut++;
                }
                next = cut;
            } else {
                next = cut;
                while (next < rest.size() && rest.get(next).codePoint() == ' ') {
                    next++;
                }
            }
            result.add(rest.subList(0, cut));
            rest = rest.subList(next, rest.size());
        }
        return result;
    }

    /**
     * Returns the format of a run: the italic flag in bit 14, the underline flag in bit 15, the text color in bits 0
     * to 6 and the background color in bits 7 to 13, each 0 when the run sets none and 1 plus the color as two bits
     * per component otherwise; a fully transparent background counts as none.
     *
     * @param run a styled run of text
     * @return the format
     */
    public static int format(StyledText.Run run) {
        var format = (run.style() & StyledText.ITALIC) != 0 ? ITALIC : 0;
        if ((run.style() & StyledText.UNDERLINE) != 0) {
            format |= UNDERLINE;
        }
        if (run.color() != StyledText.NO_COLOR) {
            format |= 1 + rgb222(run.color());
        }
        if (run.background() != StyledText.NO_COLOR && (run.background() >>> 24 & 0xFF) != 0) {
            format |= (1 + rgb222(run.background())) << 7;
        }
        return format;
    }

    /**
     * Returns whether a format is italic.
     *
     * @param format a format of {@link #format(StyledText.Run)}
     * @return {@code true} for italics
     */
    public static boolean italic(int format) {
        return (format & ITALIC) != 0;
    }

    /**
     * Returns whether a format is underlined.
     *
     * @param format a format of {@link #format(StyledText.Run)}
     * @return {@code true} for underlined text
     */
    public static boolean underline(int format) {
        return (format & UNDERLINE) != 0;
    }

    /**
     * Returns the text color of a format.
     *
     * @param format a format of {@link #format(StyledText.Run)}
     * @return the color as two bits per component, or {@code -1} when the format sets none
     */
    public static int color(int format) {
        return (format & 0x7F) - 1;
    }

    /**
     * Returns the background color of a format.
     *
     * @param format a format of {@link #format(StyledText.Run)}
     * @return the color as two bits per component, or {@code -1} when the format sets none
     */
    public static int background(int format) {
        return (format >> 7 & 0x7F) - 1;
    }

    /**
     * Reduces a color to two bits per component, each component rounded to the nearest of its four levels.
     *
     * @param argb the color as {@code 0xAARRGGBB}
     * @return the color as two bits per component
     */
    public static int rgb222(long argb) {
        var red = (int) (argb >> 16 & 0xFF);
        var green = (int) (argb >> 8 & 0xFF);
        var blue = (int) (argb & 0xFF);
        return level(red) << 4 | level(green) << 2 | level(blue);
    }

    private static int level(int component) {
        return (component * 3 + 127) / 255;
    }
}

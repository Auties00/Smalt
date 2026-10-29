package com.github.auties00.smalt.internal.subtitle.render;

/**
 * Holds one ASS style as the renderer uses it, read as libass (ISC License, {@code ass.c},
 * {@code process_style}) reads a style line.
 *
 * <p>Colors are {@code 0xRRGGBBAA} with the ASS alpha (0 opaque); scales are fractions; the alignment
 * is libass's internal form: the column (1 left, 2 center, 3 right) plus 4 for the top row and 8 for
 * the middle row. Instances are immutable after construction and thread-safe.
 */
final class AssStyle {
    /**
     * The column bits of an alignment.
     */
    static final int HALIGN = 3;

    /**
     * The top row bit of an alignment.
     */
    static final int TOP = 4;

    /**
     * The middle row bit of an alignment.
     */
    static final int CENTER = 8;

    String name = "Default";
    String fontName = "Arial";
    double fontSize = 18;
    int primary = 0xFFFFFF00;
    int secondary = 0x00FFFF00;
    int outline = 0x00000000;
    int back = 0x00000080;
    int bold;
    int italic;
    boolean underline;
    boolean strikeout;
    double scaleX = 1;
    double scaleY = 1;
    double spacing;
    double angle;
    int borderStyle = 1;
    double outlineWidth = 2;
    double shadow = 3;
    int alignment = 2;
    int marginL = 20;
    int marginR = 20;
    int marginV = 20;
    int encoding;
    double blur;
    int justify;

    /**
     * {@return libass's built-in default style}
     */
    static AssStyle libassDefault() {
        var style = new AssStyle();
        style.bold = 200;
        return style;
    }

    /**
     * Parses a style line.
     *
     * @param format the lowercase field names of the format line
     * @param line the value of the {@code Style:} line
     * @param ssa whether the script is SSA
     * @return the style
     */
    static AssStyle parse(String[] format, String line, boolean ssa) {
        var style = new AssStyle();
        style.name = null;
        style.fontName = null;
        style.primary = 0;
        style.secondary = 0;
        style.outline = 0;
        style.back = 0;
        style.fontSize = 0;
        style.outlineWidth = 0;
        style.shadow = 0;
        style.borderStyle = 0;
        style.alignment = 0;
        style.marginL = style.marginR = style.marginV = 0;
        var scaleX = 100.0;
        var scaleY = 100.0;
        var alphaLevel = 0;
        var parts = line.split(",", -1);
        for (var index = 0; index < format.length && index < parts.length; index++) {
            var value = parts[index].strip();
            switch (format[index]) {
                case "name" -> style.name = value.startsWith("*") ? value.substring(1) : value;
                case "fontname" -> style.fontName = value;
                case "primarycolour" -> style.primary = AssTrack.color(value);
                case "secondarycolour" -> style.secondary = AssTrack.color(value);
                case "outlinecolour", "tertiarycolour" -> style.outline = AssTrack.color(value);
                case "backcolour" -> {
                    style.back = AssTrack.color(value);
                    if (ssa) {
                        style.outline = style.back;
                    }
                }
                case "alphalevel" -> alphaLevel = AssTrack.integer(value, 0);
                case "fontsize" -> style.fontSize = AssTrack.number(value, 0);
                case "bold" -> style.bold = AssTrack.integer(value, 0);
                case "italic" -> style.italic = AssTrack.integer(value, 0);
                case "underline" -> style.underline = AssTrack.integer(value, 0) != 0;
                case "strikeout" -> style.strikeout = AssTrack.integer(value, 0) != 0;
                case "spacing" -> style.spacing = AssTrack.number(value, 0);
                case "angle" -> style.angle = AssTrack.number(value, 0);
                case "borderstyle" -> style.borderStyle = AssTrack.integer(value, 0);
                case "alignment" -> {
                    var alignment = AssTrack.integer(value, 0);
                    if (!ssa) {
                        style.alignment = numpad(alignment);
                    } else if (alignment == 8) {
                        style.alignment = 3;
                    } else if (alignment == 4) {
                        style.alignment = 11;
                    } else {
                        style.alignment = alignment;
                    }
                }
                case "marginl" -> style.marginL = AssTrack.integer(value, 0);
                case "marginr" -> style.marginR = AssTrack.integer(value, 0);
                case "marginv" -> style.marginV = AssTrack.integer(value, 0);
                case "encoding" -> style.encoding = AssTrack.integer(value, 0);
                case "scalex" -> scaleX = AssTrack.number(value, 0);
                case "scaley" -> scaleY = AssTrack.number(value, 0);
                case "outline" -> style.outlineWidth = AssTrack.number(value, 0);
                case "shadow" -> style.shadow = AssTrack.number(value, 0);
                default -> {
                }
            }
        }
        if (ssa) {
            // VSFilter compatibility: SSA alpha applies to every color but the shadow, which is 0x80
            style.primary = style.primary & 0xFFFFFF00 | alphaLevel & 0xFF;
            style.secondary = style.secondary & 0xFFFFFF00 | alphaLevel & 0xFF;
            style.outline = style.outline & 0xFFFFFF00 | alphaLevel & 0xFF;
            style.back = style.back & 0xFFFFFF00 | 0x80;
        }
        style.scaleX = Math.max(scaleX, 0) / 100;
        style.scaleY = Math.max(scaleY, 0) / 100;
        style.spacing = Math.max(style.spacing, 0);
        style.outlineWidth = Math.max(style.outlineWidth, 0);
        style.shadow = Math.max(style.shadow, 0);
        style.bold = style.bold != 0 ? 1 : 0;
        style.italic = style.italic != 0 ? 1 : 0;
        if (style.name == null || style.name.isEmpty()) {
            style.name = "Default";
        }
        if (style.fontName == null) {
            style.fontName = "Arial";
        }
        return style;
    }

    /**
     * Converts a keypad alignment to the internal form.
     *
     * @param value the keypad position
     * @return the internal alignment
     */
    static int numpad(int value) {
        if (value == Integer.MIN_VALUE) {
            value = 2;
        } else if (value < 0) {
            value = -value;
        }
        var column = (value - 1) % 3 + 1;
        if (value <= 3) {
            return column;
        }
        return column | (value <= 6 ? CENTER : TOP);
    }
}

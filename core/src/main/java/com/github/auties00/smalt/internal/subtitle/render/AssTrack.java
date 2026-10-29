package com.github.auties00.smalt.internal.subtitle.render;

import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ColorPrimaries;
import com.github.auties00.smalt.image.ColorRange;
import com.github.auties00.smalt.image.MatrixCoefficients;
import com.github.auties00.smalt.image.TransferCharacteristics;
import com.github.auties00.smalt.internal.subtitle.AssScript;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Holds what an ASS or SSA script header gives the renderer: the script resolution, the wrapping, the
 * border scaling, the kerning switch, the Y'CbCr matrix of its colors and the styles.
 *
 * <p>The header is read as libass (ISC License, {@code ass.c}) reads it: {@code PlayResX} and
 * {@code PlayResY} default to 384x288 and each derives from the other when only one is given;
 * {@code ScaledBorderAndShadow} is off unless set, or unless the script has format lines other than
 * the standard ones; {@code Kerning} is off unless set; {@code YCbCr Matrix} is read case-insensitively
 * ({@code None}, {@code TV.601}, {@code PC.601}, {@code TV.709}, {@code PC.709}, {@code TV.240m},
 * {@code PC.240m}, {@code TV.fcc}, {@code PC.fcc}), a missing or unknown value standing for
 * {@code TV.601}, the matrix VSFilter converts with; styles are matched by exact name, the last of
 * a name winning, and a script without a {@code Default} style gets libass's (Arial 18, white with a
 * black outline of 2 and a shadow of 3, centered at the bottom with margins of 20). Colors are stored
 * as {@code 0xRRGGBBAA} with the ASS alpha, 0 opaque. Instances are immutable and thread-safe.
 */
final class AssTrack {
    private static final String STANDARD_STYLE_FORMAT = "name,fontname,fontsize,primarycolour,secondarycolour,"
            + "outlinecolour,backcolour,bold,italic,underline,strikeout,scalex,scaley,spacing,angle,borderstyle,"
            + "outline,shadow,alignment,marginl,marginr,marginv,encoding";

    private static final String STANDARD_EVENT_FORMAT = "layer,start,end,style,name,marginl,marginr,marginv,effect,"
            + "text";

    private static final String SSA_STYLE_FORMAT = "name,fontname,fontsize,primarycolour,secondarycolour,"
            + "tertiarycolour,backcolour,bold,italic,borderstyle,outline,shadow,alignment,marginl,marginr,marginv,"
            + "alphalevel,encoding";

    final int playResX;
    final int playResY;
    final int layoutResX;
    final int layoutResY;
    final int wrapStyle;
    final boolean scaledBorderAndShadow;
    final boolean kerning;

    /**
     * The Y'CbCr matrix and range the script's colors are converted to video with, or {@code null} for
     * {@code None}.
     */
    final ColorInfo colorMatrix;
    final boolean ssa;
    final List<AssStyle> styles;
    final int defaultStyle;

    private AssTrack(int playResX, int playResY, int layoutResX, int layoutResY, int wrapStyle,
                     boolean scaledBorderAndShadow, boolean kerning, ColorInfo colorMatrix, boolean ssa,
                     List<AssStyle> styles, int defaultStyle) {
        this.playResX = playResX;
        this.playResY = playResY;
        this.layoutResX = layoutResX;
        this.layoutResY = layoutResY;
        this.wrapStyle = wrapStyle;
        this.scaledBorderAndShadow = scaledBorderAndShadow;
        this.kerning = kerning;
        this.colorMatrix = colorMatrix;
        this.ssa = ssa;
        this.styles = styles;
        this.defaultStyle = defaultStyle;
    }

    /**
     * Reads a header.
     *
     * @param header the script header, or empty
     * @return the track
     */
    static AssTrack parse(String header) {
        var script = AssScript.parse(header);
        var ssa = script.isSsa();
        var x = integer(script.info("PlayResX"), 0);
        var y = integer(script.info("PlayResY"), 0);
        if (x <= 0 && y <= 0) {
            x = 384;
            y = 288;
        } else if (y <= 0) {
            y = x == 1280 ? 1024 : (int) Math.max(1, x * 3L / 4);
        } else if (x <= 0) {
            x = y == 1024 ? 1280 : (int) Math.max(1, y * 4L / 3);
        }
        var custom = false;
        var styles = new ArrayList<AssStyle>();
        styles.add(AssStyle.libassDefault());
        var defaultStyle = 0;
        for (var section : script.sections()) {
            if (section.is("V4 Styles") || section.is("V4+ Styles") || section.is("V4++ Styles")) {
                String[] format = null;
                for (var line : section.lines()) {
                    var value = AssScript.field(line, "Format");
                    if (value != null) {
                        format = fields(value);
                        custom |= !String.join(",", format).equals(ssa ? SSA_STYLE_FORMAT : STANDARD_STYLE_FORMAT);
                        continue;
                    }
                    value = AssScript.field(line, "Style");
                    if (value == null) {
                        continue;
                    }
                    var names = format != null ? format : fields(ssa ? SSA_STYLE_FORMAT : STANDARD_STYLE_FORMAT);
                    var style = AssStyle.parse(names, value, ssa);
                    styles.add(style);
                    if (style.name.equals("Default")) {
                        defaultStyle = styles.size() - 1;
                    }
                }
            } else if (section.is("Events")) {
                for (var line : section.lines()) {
                    var value = AssScript.field(line, "Format");
                    if (value != null && !ssa) {
                        custom |= !String.join(",", fields(value)).equals(STANDARD_EVENT_FORMAT);
                    }
                }
            }
        }
        var sbasValue = script.info("ScaledBorderAndShadow");
        var sbas = sbasValue != null ? bool(sbasValue) : custom;
        var kerning = script.info("Kerning") != null && bool(script.info("Kerning"));
        return new AssTrack(x, y, integer(script.info("LayoutResX"), 0), integer(script.info("LayoutResY"), 0),
                integer(script.info("WrapStyle"), 0), sbas, kerning, colorMatrix(script.info("YCbCr Matrix")), ssa,
                List.copyOf(styles), defaultStyle);
    }

    /**
     * Reads the {@code YCbCr Matrix} header value as libass does.
     *
     * @param value the value, or {@code null} without the header
     * @return the matrix and range, or {@code null} for {@code None}
     */
    static ColorInfo colorMatrix(String value) {
        var text = value == null ? "" : value.strip();
        if (text.length() > 15) {
            text = text.substring(0, 15);
        }
        var name = text.toLowerCase(Locale.ROOT);
        if (name.equals("none")) {
            return null;
        }
        var range = name.startsWith("pc.") ? ColorRange.FULL : ColorRange.LIMITED;
        var matrix = switch (name) {
            case "tv.709", "pc.709" -> MatrixCoefficients.BT709;
            case "tv.240m", "pc.240m" -> MatrixCoefficients.SMPTE240M;
            case "tv.fcc", "pc.fcc" -> MatrixCoefficients.FCC;
            case "pc.601" -> MatrixCoefficients.BT601;
            default -> {
                range = ColorRange.LIMITED;
                yield MatrixCoefficients.BT601;
            }
        };
        return new ColorInfo(matrix, range, ColorPrimaries.UNSPECIFIED, TransferCharacteristics.UNSPECIFIED);
    }

    /**
     * Returns the style of an event: the last style of that exact name (a leading asterisk ignored),
     * or the default style.
     *
     * @param name the style name of the event
     * @return the style
     */
    AssStyle style(String name) {
        var wanted = name.startsWith("*") ? name.substring(1) : name;
        for (var index = styles.size() - 1; index >= 0; index--) {
            if (styles.get(index).name.equals(wanted)) {
                return styles.get(index);
            }
        }
        return styles.get(defaultStyle);
    }

    /**
     * Returns the style a {@code \r} names: the last style of that exact name, or {@code null}.
     *
     * @param name the style name
     * @return the style, or {@code null}
     */
    AssStyle strictStyle(String name) {
        for (var index = styles.size() - 1; index >= 0; index--) {
            if (styles.get(index).name.equals(name)) {
                return styles.get(index);
            }
        }
        return null;
    }

    private static String[] fields(String format) {
        var parts = format.split(",");
        for (var index = 0; index < parts.length; index++) {
            parts[index] = parts[index].strip().toLowerCase(Locale.ROOT);
        }
        return parts;
    }

    /**
     * Parses an integer header value as libass does: decimal, or hexadecimal after {@code &H} or
     * {@code 0x}, digits up to the first other character, wrapping modulo 2^32.
     *
     * @param text the value, or {@code null}
     * @param fallback the value of a missing field
     * @return the value
     */
    static int integer(String text, int fallback) {
        if (text == null) {
            return fallback;
        }
        var value = text.strip();
        var base = 10;
        var negative = false;
        var index = 0;
        if (value.regionMatches(true, 0, "&h", 0, 2) || value.regionMatches(true, 0, "0x", 0, 2)) {
            base = 16;
            index = 2;
        } else if (!value.isEmpty() && (value.charAt(0) == '-' || value.charAt(0) == '+')) {
            negative = value.charAt(0) == '-';
            index = 1;
        }
        long result = 0;
        for (; index < value.length(); index++) {
            var digit = Character.digit(value.charAt(index), base);
            if (digit < 0) {
                break;
            }
            result = (result * base + digit) & 0xFFFFFFFFL;
        }
        return (int) (negative ? -result : result);
    }

    /**
     * Parses a color header value into {@code 0xRRGGBBAA} with the ASS alpha.
     *
     * @param text the value as {@code &HAABBGGRR} or decimal
     * @return the color
     */
    static int color(String text) {
        return Integer.reverseBytes(integer(text, 0));
    }

    /**
     * Parses a number as libass {@code ass_atof} does: the longest leading decimal number, or 0.
     *
     * @param text the value, or {@code null}
     * @param fallback the value of a missing field
     * @return the value
     */
    static double number(String text, double fallback) {
        if (text == null) {
            return fallback;
        }
        var value = text.strip();
        var end = 0;
        var seenDigit = false;
        var seenPoint = false;
        if (end < value.length() && (value.charAt(end) == '-' || value.charAt(end) == '+')) {
            end++;
        }
        while (end < value.length()) {
            var c = value.charAt(end);
            if (c >= '0' && c <= '9') {
                seenDigit = true;
            } else if (c == '.' && !seenPoint) {
                seenPoint = true;
            } else {
                break;
            }
            end++;
        }
        if (seenDigit && end < value.length() && (value.charAt(end) == 'e' || value.charAt(end) == 'E')) {
            var exponent = end + 1;
            if (exponent < value.length() && (value.charAt(exponent) == '-' || value.charAt(exponent) == '+')) {
                exponent++;
            }
            if (exponent < value.length() && Character.isDigit(value.charAt(exponent))) {
                end = exponent;
                while (end < value.length() && Character.isDigit(value.charAt(end))) {
                    end++;
                }
            }
        }
        if (!seenDigit) {
            return 0;
        }
        try {
            return Double.parseDouble(value.substring(0, end));
        } catch (NumberFormatException exception) {
            return 0;
        }
    }

    private static boolean bool(String text) {
        var value = text.strip();
        return value.regionMatches(true, 0, "yes", 0, 3) || integer(value, 0) > 0;
    }
}

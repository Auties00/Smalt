package com.github.auties00.smalt.internal.subtitle;

import java.util.List;

/**
 * Holds a WebVTT region (W3C WebVTT, 3.4 and 6.2, "collect WebVTT region settings") and places the cues that
 * name it.
 *
 * <p>A region is a box of the video viewport, {@code width} percent of the viewport wide and {@code lines}
 * lines of 6 percent of the viewport height high, placed so that its region anchor point (percentages of
 * the box) lies on its viewport anchor point (percentages of the viewport). Its cues are laid out in a
 * column at the bottom of the box in the order they start, the last at the bottom, and the lines that rise
 * above the box are hidden; in a scroll region the older lines move up as new cues appear.
 *
 * @param id the identifier, empty when the block set none
 * @param width the width in percent of the viewport width
 * @param lines the number of lines
 * @param regionAnchorX the horizontal region anchor in percent of the region width
 * @param regionAnchorY the vertical region anchor in percent of the region height
 * @param viewportAnchorX the horizontal viewport anchor in percent of the viewport width
 * @param viewportAnchorY the vertical viewport anchor in percent of the viewport height
 * @param scrollUp whether the region scrolls up ({@code scroll:up})
 */
public record WebVttRegion(String id, double width, long lines, double regionAnchorX, double regionAnchorY,
                           double viewportAnchorX, double viewportAnchorY, boolean scrollUp) {
    /**
     * The height of a region line in percent of the viewport height (W3C WebVTT, 7.1, step 12).
     */
    private static final double LINE_HEIGHT = 6;

    /**
     * Parses the settings of a {@code REGION} block (W3C WebVTT, 6.2): the text after the {@code REGION}
     * line, split at ASCII whitespace into {@code name:value} settings. A setting without a colon or with the
     * colon first or last is skipped, as is a value that is not valid for its name; a later setting overrides
     * an earlier one of the same name.
     *
     * @param settings the settings text
     * @return the region, with the default values for the settings not given
     */
    public static WebVttRegion parse(String settings) {
        var id = "";
        var width = 100.0;
        var lines = 3L;
        var regionX = 0.0;
        var regionY = 100.0;
        var viewportX = 0.0;
        var viewportY = 100.0;
        var scroll = false;
        for (var setting : split(settings)) {
            var colon = setting.indexOf(':');
            if (colon <= 0 || colon == setting.length() - 1) {
                continue;
            }
            var name = setting.substring(0, colon);
            var value = setting.substring(colon + 1);
            switch (name) {
                case "id" -> id = value;
                case "width" -> {
                    var parsed = percentage(value);
                    if (!Double.isNaN(parsed)) {
                        width = parsed;
                    }
                }
                case "lines" -> {
                    var parsed = integer(value);
                    if (parsed >= 0) {
                        lines = parsed;
                    }
                }
                case "regionanchor", "viewportanchor" -> {
                    var comma = value.indexOf(',');
                    if (comma < 0) {
                        continue;
                    }
                    var x = percentage(value.substring(0, comma));
                    var y = percentage(value.substring(comma + 1));
                    if (Double.isNaN(x) || Double.isNaN(y)) {
                        continue;
                    }
                    if (name.equals("regionanchor")) {
                        regionX = x;
                        regionY = y;
                    } else {
                        viewportX = x;
                        viewportY = y;
                    }
                }
                case "scroll" -> {
                    if (value.equals("up")) {
                        scroll = true;
                    }
                }
                default -> {
                }
            }
        }
        return new WebVttRegion(id, width, lines, regionX, regionY, viewportX, viewportY, scroll);
    }

    /**
     * Returns the region of a cue (W3C WebVTT, 6.3, "parse the WebVTT cue settings"): the last region whose
     * identifier its last {@code region} setting names, unless the cue sets a valid {@code vertical}
     * direction, a valid {@code line} or a valid {@code size} other than 100 percent, any of which takes it
     * out of its region.
     *
     * @param regions the regions of the file, each identifier at most once
     * @param settings the cue settings list
     * @return the region, or {@code null} when the cue has none
     */
    public static WebVttRegion of(List<WebVttRegion> regions, String settings) {
        WebVttRegion region = null;
        var leaves = false;
        for (var setting : split(settings)) {
            var colon = setting.indexOf(':');
            if (colon <= 0 || colon == setting.length() - 1) {
                continue;
            }
            var value = setting.substring(colon + 1);
            switch (setting.substring(0, colon)) {
                case "region" -> {
                    region = null;
                    for (var candidate : regions) {
                        if (candidate.id().equals(value)) {
                            region = candidate;
                        }
                    }
                }
                case "vertical" -> leaves |= value.equals("rl") || value.equals("lr");
                case "line" -> leaves |= isLine(value);
                case "size" -> {
                    var size = percentage(value);
                    leaves |= !Double.isNaN(size) && size != 100;
                }
                default -> {
                }
            }
        }
        return leaves ? null : region;
    }

    /**
     * Places styled text the way the region lays out its cue: anchored at the bottom of the region box, at
     * the left edge, the center or the right edge of the cue box as the cue's {@code align} setting says
     * (center by default), the cue box being as wide as the region and offset by the cue's {@code position}
     * within it (W3C WebVTT, 7.1, steps 12 to 14, for horizontal left-to-right text).
     *
     * @param styled the styled text
     * @param settings the cue settings list
     * @return the text anchored at a position, in fractions of the viewport
     */
    public StyledText place(StyledText styled, String settings) {
        var column = 1;
        var position = Double.NaN;
        var positionColumn = -1;
        for (var setting : split(settings)) {
            var colon = setting.indexOf(':');
            if (colon <= 0 || colon == setting.length() - 1) {
                continue;
            }
            var value = setting.substring(colon + 1);
            switch (setting.substring(0, colon)) {
                case "align" -> column = switch (value) {
                    case "start", "left" -> 0;
                    case "center" -> 1;
                    case "end", "right" -> 2;
                    default -> column;
                };
                case "position" -> {
                    var comma = value.indexOf(',');
                    var number = percentage(comma < 0 ? value : value.substring(0, comma));
                    var align = comma < 0 ? "auto" : value.substring(comma + 1);
                    var parsedColumn = switch (align) {
                        case "line-left" -> 0;
                        case "center" -> 1;
                        case "line-right" -> 2;
                        case "auto" -> -1;
                        default -> -2;
                    };
                    if (!Double.isNaN(number) && parsedColumn > -2) {
                        position = number;
                        positionColumn = parsedColumn;
                    }
                }
                default -> {
                }
            }
        }
        var computedPosition = Double.isNaN(position) ? column * 50.0 : position;
        var boxColumn = positionColumn >= 0 ? positionColumn : column;
        var boxLeft = computedPosition / 100 - boxColumn / 2.0;
        var regionWidth = width / 100;
        var regionHeight = lines * LINE_HEIGHT / 100;
        var left = viewportAnchorX / 100 - regionAnchorX / 100 * regionWidth;
        var top = viewportAnchorY / 100 - regionAnchorY / 100 * regionHeight;
        var x = left + regionWidth * (boxLeft + column / 2.0);
        return styled.withPlacement(column + 1, x, top + regionHeight);
    }

    /**
     * {@return the top of the region box, as a fraction of the viewport height}
     */
    public double top() {
        var regionHeight = lines * LINE_HEIGHT / 100;
        return viewportAnchorY / 100 - regionAnchorY / 100 * regionHeight;
    }

    /**
     * Splits a settings text at ASCII whitespace.
     *
     * @param settings the settings text
     * @return the non-empty settings
     */
    private static List<String> split(String settings) {
        return List.of(settings.split("[ \t\n\f\r]+")).stream().filter(part -> !part.isEmpty()).toList();
    }

    /**
     * Parses a WebVTT percentage (W3C WebVTT, 6.3, "parse a percentage string"): one or more ASCII digits,
     * optionally a full stop and one or more digits, then a percent sign, from 0 to 100.
     *
     * @param value the text
     * @return the number, or {@code NaN} when the text is not such a percentage
     */
    static double percentage(String value) {
        if (!value.matches("[0-9]+(\\.[0-9]+)?%")) {
            return Double.NaN;
        }
        var number = Double.parseDouble(value.substring(0, value.length() - 1));
        return number <= 100 ? number : Double.NaN;
    }

    /**
     * Parses a run of ASCII digits as an integer, saturating to the {@code long} range.
     *
     * @param value the text
     * @return the integer, or {@code -1} when the text is not only digits
     */
    private static long integer(String value) {
        if (!value.matches("[0-9]+")) {
            return -1;
        }
        var result = 0L;
        for (var index = 0; index < value.length(); index++) {
            var digit = value.charAt(index) - '0';
            if (result > (Long.MAX_VALUE - digit) / 10) {
                return Long.MAX_VALUE;
            }
            result = result * 10 + digit;
        }
        return result;
    }

    /**
     * Returns whether a {@code line} setting value is valid (W3C WebVTT, 6.3): a percentage or a number of
     * ASCII digits with an optional leading minus sign and at most one full stop between digits, optionally
     * followed by a comma and {@code start}, {@code center} or {@code end}.
     *
     * @param value the setting value
     * @return {@code true} when the setting sets the cue's line
     */
    private static boolean isLine(String value) {
        var comma = value.indexOf(',');
        var position = comma < 0 ? value : value.substring(0, comma);
        if (comma >= 0) {
            var align = value.substring(comma + 1);
            if (!align.equals("start") && !align.equals("center") && !align.equals("end")) {
                return false;
            }
        }
        if (position.endsWith("%")) {
            return !Double.isNaN(percentage(position));
        }
        return position.matches("-?[0-9]+(\\.[0-9]+)?");
    }
}

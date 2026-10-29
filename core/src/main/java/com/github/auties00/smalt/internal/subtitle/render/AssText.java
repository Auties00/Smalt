package com.github.auties00.smalt.internal.subtitle.render;

/**
 * Reads numbers from ASS override tags and drawings as libass (ISC License, {@code ass_utils.c},
 * {@code ass_strtod.c}) reads them: blanks are skipped, then the longest decimal number; integers
 * saturate at the 32-bit range. This class is stateless.
 */
final class AssText {
    private AssText() {
        throw new AssertionError();
    }

    /**
     * Reads a decimal number at a position, advancing it past the number.
     *
     * @param text the text to read from
     * @param position the position, advanced on success
     * @return the number, or {@code null} when the text there is not a number (the position unchanged)
     */
    static Double number(String text, int[] position) {
        var index = position[0];
        while (index < text.length() && isBlank(text.charAt(index))) {
            index++;
        }
        var start = index;
        if (index < text.length() && (text.charAt(index) == '+' || text.charAt(index) == '-')) {
            index++;
        }
        var digits = 0;
        while (index < text.length() && Character.isDigit(text.charAt(index)) && text.charAt(index) < 128) {
            index++;
            digits++;
        }
        if (index < text.length() && text.charAt(index) == '.') {
            index++;
            while (index < text.length() && text.charAt(index) >= '0' && text.charAt(index) <= '9') {
                index++;
                digits++;
            }
        }
        if (digits == 0) {
            return null;
        }
        var end = index;
        if (index < text.length() && (text.charAt(index) == 'e' || text.charAt(index) == 'E')) {
            var exponent = index + 1;
            if (exponent < text.length() && (text.charAt(exponent) == '+' || text.charAt(exponent) == '-')) {
                exponent++;
            }
            if (exponent < text.length() && text.charAt(exponent) >= '0' && text.charAt(exponent) <= '9') {
                while (exponent < text.length() && text.charAt(exponent) >= '0' && text.charAt(exponent) <= '9') {
                    exponent++;
                }
                end = exponent;
            }
        }
        double value;
        try {
            var literal = text.substring(start, end);
            value = Double.parseDouble(literal.endsWith(".") ? literal + "0" : literal);
        } catch (NumberFormatException exception) {
            return null;
        }
        position[0] = end;
        return value;
    }

    /**
     * Reads a decimal number from the start of a text.
     *
     * @param text the text to read from
     * @return the number, or 0 when the text does not start with one
     */
    static double toDouble(String text) {
        var value = number(text, new int[]{0});
        return value == null ? 0 : value;
    }

    /**
     * Reads an integer from the start of a text, saturating at the 32-bit range.
     *
     * @param text the text to read from
     * @param base the base, 10 or 16
     * @return the integer, or 0 when the text does not start with one
     */
    static int toInt(String text, int base) {
        var index = 0;
        while (index < text.length() && isBlank(text.charAt(index))) {
            index++;
        }
        var negative = false;
        if (index < text.length() && (text.charAt(index) == '+' || text.charAt(index) == '-')) {
            negative = text.charAt(index) == '-';
            index++;
        }
        long value = 0;
        for (; index < text.length(); index++) {
            var digit = Character.digit(text.charAt(index), base);
            if (digit < 0 || text.charAt(index) >= 128) {
                break;
            }
            value = Math.min(value * base + digit, 1L << 32);
        }
        value = negative ? -value : value;
        return (int) Math.clamp(value, Integer.MIN_VALUE, Integer.MAX_VALUE);
    }

    /**
     * {@return whether a character is a blank libass skips}
     *
     * @param c the character
     */
    static boolean isBlank(char c) {
        return c == ' ' || c == '\t';
    }
}

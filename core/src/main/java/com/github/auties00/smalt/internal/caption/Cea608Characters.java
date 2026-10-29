package com.github.auties00.smalt.internal.caption;

import java.text.Normalizer;
import java.util.HashMap;
import java.util.Map;

/**
 * Holds the character sets of CEA-608 (47 CFR 15.119 and the extended sets of CEA-608-E): the basic set, the special
 * characters and the two extended sets, and maps characters back to their codes.
 */
public final class Cea608Characters {
    /**
     * The basic character set, from 0x20 to 0x7F.
     */
    static final String BASIC = " !\"#$%&’()á+,-./0123456789:;<=>?@ABCDEFGHIJKLMNOPQRSTUVWXYZ[é]"
            + "íóúabcdefghijklmnopqrstuvwxyzç÷Ññ█";

    /**
     * The special characters, second bytes 0x30 to 0x3F after 0x11; 0x39 is the transparent space.
     */
    static final String SPECIAL = "®°½¿™¢£♪à èâ"
            + "êîôû";

    /**
     * The extended Spanish, miscellaneous and French characters, second bytes 0x20 to 0x3F after 0x12.
     */
    static final String EXTENDED_1 = "ÁÉÓÚÜü‘¡*'—©℠"
            + "•“”ÀÂÇÈÊËëÎÏïÔÙù"
            + "Û«»";

    /**
     * The extended Portuguese, German and Danish characters, second bytes 0x20 to 0x3F after 0x13.
     */
    static final String EXTENDED_2 = "ÃãÍÌìÒòÕõ{}\\^_|~Ä"
            + "äÖöß¥¤│ÅåØø┌┐└┘";

    /**
     * The codes of the characters outside the basic set: {@code b1 << 8 | b2} for channel 1.
     */
    private static final Map<Integer, Integer> CODES = codes();

    private Cea608Characters() {
        throw new AssertionError();
    }

    /**
     * Returns the character of a byte of the basic set.
     *
     * @param code the byte without its parity bit, 0x20 to 0x7F
     * @return the character
     */
    public static char basic(int code) {
        return BASIC.charAt(code - 0x20);
    }

    /**
     * Returns the byte of a character of the basic set.
     *
     * <p>The ASCII apostrophe is the basic set's apostrophe (0x27, which the set shows as a right single quotation
     * mark), as caption encoders send it.
     *
     * @param codePoint the character
     * @return the byte without its parity bit, or {@code -1} when the basic set lacks the character
     */
    public static int basicCode(int codePoint) {
        if (codePoint == '\'') {
            return 0x27;
        }
        if (codePoint > 0xFFFF) {
            return -1;
        }
        var index = BASIC.indexOf(codePoint);
        return index < 0 ? -1 : index + 0x20;
    }

    /**
     * Returns the two-byte code of a special or extended character.
     *
     * @param codePoint the character
     * @return {@code b1 << 8 | b2} for data channel 1 (0x11 for a special character, 0x12 or 0x13 for an extended
     * one), or {@code -1} when neither set holds the character
     */
    public static int extendedCode(int codePoint) {
        return CODES.getOrDefault(codePoint, -1);
    }

    /**
     * Returns the character of the basic set a receiver without the extended sets shows in place of an extended
     * character: the extended character replaces it on receivers that have them.
     *
     * @param codePoint the extended character
     * @return the byte of the basic set
     */
    public static int fallback(int codePoint) {
        var base = baseLetter(codePoint);
        if (base >= 0) {
            return base;
        }
        return switch (codePoint) {
            case '‘', '’' -> 0x27;
            case '“', '”', '«', '»' -> '"';
            case '—', '─', '│' -> '-';
            case '¡' -> '!';
            case '¿' -> '?';
            default -> ' ';
        };
    }

    /**
     * Returns the basic byte of the letter a character decomposes to, as E with an acute accent to {@code E}.
     *
     * @param codePoint the character
     * @return the byte, or {@code -1} when the character has no base letter in the basic set
     */
    public static int baseLetter(int codePoint) {
        var decomposed = Normalizer.normalize(Character.toString(codePoint), Normalizer.Form.NFD);
        var base = decomposed.codePointAt(0);
        if (base == codePoint || base >= 0x80) {
            return -1;
        }
        return basicCode(base);
    }

    private static Map<Integer, Integer> codes() {
        var codes = new HashMap<Integer, Integer>();
        for (var index = 0; index < SPECIAL.length(); index++) {
            if (index != 9) {
                codes.putIfAbsent((int) SPECIAL.charAt(index), 0x1100 | 0x30 + index);
            }
        }
        for (var index = 0; index < EXTENDED_1.length(); index++) {
            codes.putIfAbsent((int) EXTENDED_1.charAt(index), 0x1200 | 0x20 + index);
        }
        for (var index = 0; index < EXTENDED_2.length(); index++) {
            codes.putIfAbsent((int) EXTENDED_2.charAt(index), 0x1300 | 0x20 + index);
        }
        for (var index = 0; index < BASIC.length(); index++) {
            codes.remove((int) BASIC.charAt(index));
        }
        codes.remove((int) '\'');
        return Map.copyOf(codes);
    }
}

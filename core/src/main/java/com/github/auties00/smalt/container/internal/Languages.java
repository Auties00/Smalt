package com.github.auties00.smalt.container.internal;

import java.util.HashMap;
import java.util.IllformedLocaleException;
import java.util.Locale;
import java.util.Map;
import java.util.MissingResourceException;

/**
 * Converts language tags to the ISO 639-2 codes {@link com.github.auties00.smalt.track.Track#language()} reports,
 * and those codes back to the shortest language tags.
 */
public final class Languages {
    /**
     * The ISO 639-2 bibliographic codes of the languages whose terminology code differs, keyed by
     * the terminology code.
     */
    private static final Map<String, String> BIBLIOGRAPHIC = Map.ofEntries(Map.entry("sqi", "alb"),
            Map.entry("hye", "arm"), Map.entry("eus", "baq"), Map.entry("mya", "bur"), Map.entry("zho", "chi"),
            Map.entry("ces", "cze"), Map.entry("nld", "dut"), Map.entry("fra", "fre"), Map.entry("kat", "geo"),
            Map.entry("deu", "ger"), Map.entry("ell", "gre"), Map.entry("isl", "ice"), Map.entry("mkd", "mac"),
            Map.entry("mri", "mao"), Map.entry("msa", "may"), Map.entry("fas", "per"), Map.entry("ron", "rum"),
            Map.entry("slk", "slo"), Map.entry("bod", "tib"), Map.entry("cym", "wel"));

    /**
     * The ISO 639-1 codes of the ISO 639-2 terminology and bibliographic codes that have one.
     */
    private static final Map<String, String> SHORT = shortCodes();

    private Languages() {
        throw new AssertionError();
    }

    /**
     * Builds the table of {@link #SHORT}.
     *
     * @return the ISO 639-1 code of each ISO 639-2 code that has one
     */
    private static Map<String, String> shortCodes() {
        var codes = new HashMap<String, String>();
        for (var code : Locale.getISOLanguages()) {
            String three;
            try {
                three = Locale.of(code).getISO3Language();
            } catch (MissingResourceException exception) {
                continue;
            }
            if (!three.isEmpty()) {
                codes.put(three, code);
                codes.put(BIBLIOGRAPHIC.getOrDefault(three, three), code);
            }
        }
        return Map.copyOf(codes);
    }

    /**
     * Converts an ISO 639-2 code to the language tag of RFC 5646: its ISO 639-1 code when it has one.
     *
     * @param code the three-letter code, such as {@code fre}, or a language tag
     * @return the tag, such as {@code fr}, or {@code code} itself when it has no shorter form
     */
    public static String languageTag(String code) {
        return SHORT.getOrDefault(code.toLowerCase(Locale.ROOT), code);
    }

    /**
     * Converts a BCP 47 language tag to its ISO 639-2 bibliographic code.
     *
     * @param tag the tag, such as {@code fr-CA}
     * @return the three-letter code, or {@code und} when the tag names no language with one
     */
    public static String bibliographicCode(String tag) {
        String code;
        try {
            code = Locale.forLanguageTag(tag).getISO3Language();
        } catch (MissingResourceException exception) {
            return "und";
        }
        return code.isEmpty() ? "und" : BIBLIOGRAPHIC.getOrDefault(code, code);
    }

    /**
     * Checks that a string is a well-formed BCP 47 language tag (RFC 5646), such as {@code en-US} or
     * {@code zh-Hant-TW}.
     *
     * @param tag the candidate, or {@code null}
     * @return {@code tag}
     * @throws IllegalArgumentException if {@code tag} is not {@code null} and not a well-formed tag
     */
    public static String requireTag(String tag) {
        if (tag == null) {
            return null;
        }
        try {
            new Locale.Builder().setLanguageTag(tag);
        } catch (IllformedLocaleException exception) {
            throw new IllegalArgumentException("not a BCP 47 language tag: " + tag, exception);
        }
        return tag;
    }

    /**
     * Returns the ISO 639-2 code a track declares through a BCP 47 language tag.
     *
     * @param tag the tag, or {@code null}
     * @return the bibliographic code, or {@code null} when the tag is {@code null} or names no language with one
     */
    public static String codeOfTag(String tag) {
        if (tag == null) {
            return null;
        }
        var code = bibliographicCode(tag);
        return code.equals("und") ? null : code;
    }

    /**
     * Returns whether a track's BCP 47 language tag says more than the ISO 639-2 code a container stores next to it,
     * so that the container's own tag element is worth writing.
     *
     * @param tag the tag, or {@code null}
     * @param code the ISO 639-2 code the container stores, {@code und} when undeclared
     * @return {@code true} when the tag is present and is not the shortest tag of {@code code}
     */
    public static boolean tagAddsTo(String tag, String code) {
        return tag != null && !tag.equalsIgnoreCase(languageTag(code));
    }

    /**
     * Returns the BCP 47 language tag a demuxer reports next to an ISO 639-2 code: the tag a file declares, when it
     * is well formed and says more than the code.
     *
     * @param tag the tag the file declares, or {@code null}
     * @param code the ISO 639-2 code the track reports, {@code und} when undeclared
     * @return the tag, or {@code null} when it is absent, malformed or the shortest tag of {@code code}
     */
    public static String declaredTag(String tag, String code) {
        if (!tagAddsTo(tag, code)) {
            return null;
        }
        try {
            new Locale.Builder().setLanguageTag(tag);
        } catch (IllformedLocaleException exception) {
            return null;
        }
        return tag;
    }
}

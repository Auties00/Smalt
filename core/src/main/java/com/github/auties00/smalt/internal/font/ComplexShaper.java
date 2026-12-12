/* Ports HarfBuzz 15.0.0 (hb-ot-shaper.hh). Copyright the HarfBuzz authors (COPYING); "Old MIT" License. Modified
 * for Smalt. */
package com.github.auties00.smalt.internal.font;

import com.github.auties00.smalt.exception.MediaException;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * The script-specific part of shaping, as HarfBuzz's (MIT License) {@code hb_ot_shaper_t} defines it:
 * the features a script adds and their stages, the normalization it prefers, how it decomposes and
 * composes characters, the masks it sets up before the lookups, the pauses it runs between them and
 * how mark advances are zeroed.
 *
 * <p>Implementations are stateless and thread-safe; per-plan data lives in {@link ShapePlan#data}.
 */
abstract class ComplexShaper {
    /**
     * How characters are normalized before shaping.
     */
    enum Normalization {
        NONE, DECOMPOSED, COMPOSED_DIACRITICS, COMPOSED_DIACRITICS_NO_SHORT_CIRCUIT, AUTO
    }

    /**
     * When the advances of marks are zeroed.
     */
    enum ZeroMarks {
        NONE, BY_GDEF_EARLY, BY_GDEF_LATE
    }

    /**
     * The shaper of the scripts without a specific one.
     */
    static final ComplexShaper DEFAULT = new ComplexShaper() {
    };

    /**
     * The scripts of the Universal Shaping Engine.
     */
    private static final Set<String> USE_SCRIPTS = Set.of("TIBETAN", "MONGOLIAN", "SINHALA", "BUHID", "HANUNOO",
            "TAGALOG", "TAGBANWA", "LIMBU", "TAI_LE", "BUGINESE", "KHAROSHTHI", "SYLOTI_NAGRI", "TIFINAGH",
            "BALINESE", "NKO", "PHAGS_PA", "CHAM", "KAYAH_LI", "LEPCHA", "REJANG", "SAURASHTRA", "SUNDANESE",
            "EGYPTIAN_HIEROGLYPHS", "JAVANESE", "KAITHI", "MEETEI_MAYEK", "TAI_THAM", "TAI_VIET", "BATAK",
            "BRAHMI", "MANDAIC", "CHAKMA", "MIAO", "SHARADA", "TAKRI", "DUPLOYAN", "GRANTHA", "KHOJKI",
            "KHUDAWADI", "MAHAJANI", "MANICHAEAN", "MODI", "PAHAWH_HMONG", "PSALTER_PAHLAVI", "SIDDHAM",
            "TIRHUTA", "AHOM", "MULTANI", "ADLAM", "BHAIKSUKI", "MARCHEN", "NEWA", "MASARAM_GONDI", "SOYOMBO",
            "ZANABAZAR_SQUARE", "DOGRA", "GUNJALA_GONDI", "HANIFI_ROHINGYA", "MAKASAR", "MEDEFAIDRIN",
            "OLD_SOGDIAN", "SOGDIAN", "ELYMAIC", "NANDINAGARI", "NYIAKENG_PUACHUE_HMONG", "WANCHO", "CHORASMIAN",
            "DIVES_AKURU", "KHITAN_SMALL_SCRIPT", "YEZIDI", "CYPRO_MINOAN", "OLD_UYGHUR", "TANGSA", "TOTO",
            "VITHKUQI", "KAWI", "NAG_MUNDARI", "GARAY", "GURUNG_KHEMA", "KIRAT_RAI", "OL_ONAL", "SUNUWAR",
            "TODHRI", "TULU_TIGALARI", "BERIA_ERFE", "SIDETIC", "TAI_YO", "TOLONG_SIKI", "JURCHEN",
            "PROTO_CUNEIFORM", "SEAL");

    /**
     * Chooses the shaper of a script, as HarfBuzz does: the Indic scripts use the Indic shaper unless the
     * font lists them under a default script ({@code DFLT} or {@code latn}) or a {@code 3} tag of the
     * Universal Shaping Engine; Myanmar uses its shaper only under the {@code mym2} tag.
     *
     * @param script the run's script
     * @param gsubScript the script tag the font's {@code GSUB} was selected under, or {@code null}
     * @return the shaper
     */
    static ComplexShaper of(Character.UnicodeScript script, String gsubScript) {
        var fallback = "DFLT".equals(gsubScript) || "latn".equals(gsubScript);
        return switch (script) {
            case ARABIC -> ArabicShaper.INSTANCE;
            case SYRIAC -> "DFLT".equals(gsubScript) ? DEFAULT : ArabicShaper.INSTANCE;
            case BENGALI, DEVANAGARI, GUJARATI, GURMUKHI, KANNADA, MALAYALAM, ORIYA, TAMIL, TELUGU -> {
                if (fallback) {
                    yield DEFAULT;
                }
                yield gsubScript != null && gsubScript.charAt(3) == '3' ? UseShaper.INSTANCE : IndicShaper.INSTANCE;
            }
            case THAI, LAO -> ThaiShaper.INSTANCE;
            case HANGUL -> HangulShaper.INSTANCE;
            case HEBREW -> HebrewShaper.INSTANCE;
            case KHMER -> KhmerShaper.INSTANCE;
            case MYANMAR -> fallback || "mymr".equals(gsubScript) ? DEFAULT : MyanmarShaper.INSTANCE;
            default -> USE_SCRIPTS.contains(script.name()) ? UseShaper.INSTANCE : DEFAULT;
        };
    }

    /**
     * Adds the shaper's features and pauses, between the common features before and after.
     *
     * @param builder the plan being built
     */
    void collectFeatures(ShapePlan.Builder builder) throws MediaException.Malformed {
    }

    /**
     * Adjusts the features after all have been added.
     *
     * @param builder the plan being built
     */
    void overrideFeatures(ShapePlan.Builder builder) {
    }

    /**
     * {@return the shaper's data for a compiled plan, or {@code null}}
     *
     * @param plan the compiled plan
     */
    Object planData(ShapePlan plan) throws MediaException.Malformed {
        return null;
    }

    /**
     * Edits the characters before they are normalized.
     *
     * @param plan the plan the characters are shaped with
     * @param buffer the characters
     */
    void preprocessText(ShapePlan plan, ShapeBuffer buffer) throws MediaException.Malformed {
    }

    /**
     * Returns the canonical decomposition of a character.
     *
     * @param codePoint the character
     * @return its one or two parts, or {@code null} when it does not decompose
     */
    int[] decompose(int codePoint) {
        return Normalizer.decompose(codePoint);
    }

    /**
     * Returns the canonical composition of two characters.
     *
     * @param first the first character
     * @param second the second character
     * @return the composite, or -1 when they do not compose
     */
    int compose(int first, int second) {
        return Normalizer.compose(first, second);
    }

    /**
     * Returns the composition of two characters for a plan, by default the canonical one.
     *
     * @param plan the plan the characters are shaped with
     * @param first the first character
     * @param second the second character
     * @return the composite, or -1 when they do not compose
     */
    int compose(ShapePlan plan, int first, int second) {
        return compose(first, second);
    }

    /**
     * {@return the script tag {@code GPOS} must have been selected under for it to apply, or {@code null}
     * for any}
     */
    String gposTag() {
        return null;
    }

    /**
     * Sets up the masks and shaping properties of the characters before the lookups.
     *
     * @param plan the plan the characters are shaped with
     * @param buffer the characters
     */
    void setupMasks(ShapePlan plan, ShapeBuffer buffer) {
    }

    /**
     * Reorders a run of marks after they were sorted by combining class.
     *
     * @param plan the plan the characters are shaped with
     * @param buffer the characters
     * @param start the first mark
     * @param end the end of the run
     */
    void reorderMarks(ShapePlan plan, ShapeBuffer buffer, int start, int end) {
    }

    /**
     * {@return the normalization the shaper prefers}
     */
    Normalization normalization() {
        return Normalization.AUTO;
    }

    /**
     * {@return when the advances of marks are zeroed}
     */
    ZeroMarks zeroMarks() {
        return ZeroMarks.BY_GDEF_LATE;
    }

    /**
     * {@return whether the shaper applies the legacy {@code kern} table}
     */
    boolean fallbackPosition() {
        return true;
    }

    /**
     * {@return whether a character's general category is a mark}
     *
     * @param codePoint the character
     */
    static boolean isMark(int codePoint) {
        var type = Character.getType(codePoint);
        return type == Character.NON_SPACING_MARK || type == Character.ENCLOSING_MARK
                || type == Character.COMBINING_SPACING_MARK;
    }

    /**
     * Reads the rows of a tab-separated resource of this package, skipping comments.
     *
     * @param name the resource name
     * @return the rows
     * @throws InternalError if the resource bundled with this module is missing or unreadable
     */
    static List<String[]> read(String name) {
        var rows = new ArrayList<String[]>();
        try (var stream = ComplexShaper.class.getResourceAsStream(name)) {
            if (stream == null) {
                throw new InternalError("missing resource " + name);
            }
            var reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8));
            for (var line = reader.readLine(); line != null; line = reader.readLine()) {
                if (!line.isEmpty() && line.charAt(0) != '#') {
                    rows.add(line.split("\t"));
                }
            }
        } catch (IOException exception) {
            throw new InternalError("cannot read resource " + name, exception);
        }
        return rows;
    }
}

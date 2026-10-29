/* Ports HarfBuzz 15.0.0 (hb-ot-tag.cc). Copyright the HarfBuzz authors (COPYING); "Old MIT" License. Modified for
 * Smalt. */
package com.github.auties00.smalt.internal.font;

import java.util.HashMap;
import java.util.Map;

/**
 * Maps Unicode scripts to the OpenType script tags a font lists them under, as HarfBuzz (MIT License)
 * maps them: the ISO 15924 code in lower case (with a few exceptions such as {@code kana} and
 * {@code nko }), preceded for the Indic scripts and Myanmar by the tags of the newer shaping
 * specifications ({@code dev3}, {@code dev2} and so on).
 */
final class ScriptTags {
    /**
     * The ISO 15924 code of each script a tag is known for.
     */
    private static final String[] CODES = {
            "Adlm", "Aghb", "Ahom", "Arab", "Armi", "Armn", "Avst", "Bali", "Bamu", "Bass", "Batk", "Beng", "Bhks",
            "Bopo", "Brah", "Brai", "Bugi", "Buhd", "Cakm", "Cans", "Cari", "Cham", "Cher", "Chrs", "Copt", "Cpmn",
            "Cprt", "Cyrl", "Deva", "Diak", "Dogr", "Dsrt", "Dupl", "Egyp", "Elba", "Elym", "Ethi", "Gara", "Geor",
            "Glag", "Gong", "Gonm", "Goth", "Gran", "Grek", "Gujr", "Gukh", "Guru", "Hang", "Hani", "Hano", "Hatr",
            "Hebr", "Hira", "Hluw", "Hmng", "Hmnp", "Hung", "Ital", "Java", "Kali", "Kana", "Kawi", "Khar", "Khmr",
            "Khoj", "Kits", "Knda", "Krai", "Kthi", "Lana", "Laoo", "Latn", "Lepc", "Limb", "Lina", "Linb", "Lisu",
            "Lyci", "Lydi", "Mahj", "Maka", "Mand", "Mani", "Marc", "Medf", "Mend", "Merc", "Mero", "Mlym", "Modi",
            "Mong", "Mroo", "Mtei", "Mult", "Mymr", "Nagm", "Nand", "Narb", "Nbat", "Newa", "Nkoo", "Nshu", "Ogam",
            "Olck", "Onao", "Orkh", "Orya", "Osge", "Osma", "Ougr", "Palm", "Pauc", "Perm", "Phag", "Phli", "Phlp",
            "Phnx", "Plrd", "Prti", "Rjng", "Rohg", "Runr", "Samr", "Sarb", "Saur", "Sgnw", "Shaw", "Shrd", "Sidd",
            "Sind", "Sinh", "Sogd", "Sogo", "Sora", "Soyo", "Sund", "Sunu", "Sylo", "Syrc", "Tagb", "Takr", "Tale",
            "Talu", "Taml", "Tang", "Tavt", "Telu", "Tfng", "Tglg", "Thaa", "Thai", "Tibt", "Tirh", "Tnsa", "Todr",
            "Toto", "Tutg", "Ugar", "Vaii", "Vith", "Wara", "Wcho", "Xpeo", "Xsux", "Yezi", "Yiii", "Zanb"
    };

    /**
     * The tags HarfBuzz gives differently from the lower-case code.
     */
    private static final Map<String, String> EXCEPTIONS = Map.of("Hira", "kana", "Laoo", "lao ", "Yiii", "yi  ",
            "Nkoo", "nko ", "Vaii", "vai ");

    /**
     * The tags of the newer Indic and Myanmar specifications.
     */
    private static final Map<String, String> NEW_TAGS = Map.of("Beng", "bng2", "Deva", "dev2", "Gujr", "gjr2",
            "Guru", "gur2", "Knda", "knd2", "Mlym", "mlm2", "Orya", "ory2", "Taml", "tml2", "Telu", "tel2",
            "Mymr", "mym2");

    private static final Map<Character.UnicodeScript, String[]> TAGS = build();

    private ScriptTags() {
        throw new AssertionError();
    }

    /**
     * {@return the script tags to try for a script, most specific first; empty for a script without
     * one}
     *
     * @param script the Unicode script
     */
    static String[] of(Character.UnicodeScript script) {
        return TAGS.getOrDefault(script, new String[0]);
    }

    private static Map<Character.UnicodeScript, String[]> build() {
        var tags = new HashMap<Character.UnicodeScript, String[]>();
        for (var code : CODES) {
            Character.UnicodeScript script;
            try {
                script = Character.UnicodeScript.forName(code);
            } catch (IllegalArgumentException unknown) {
                // a script this Java version does not know
                continue;
            }
            var old = EXCEPTIONS.getOrDefault(code, code.toLowerCase(java.util.Locale.ROOT));
            var newer = NEW_TAGS.get(code);
            if (newer == null) {
                tags.put(script, new String[]{old});
            } else if (newer.equals("mym2")) {
                tags.put(script, new String[]{newer, old});
            } else {
                tags.put(script, new String[]{newer.substring(0, 3) + "3", newer, old});
            }
        }
        tags.put(Character.UnicodeScript.KATAKANA, new String[]{"kana"});
        return Map.copyOf(tags);
    }
}

package com.github.auties00.smalt.subtitle;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.font.TrueTypeFont;
import com.github.auties00.smalt.internal.limits.Guards;
import com.github.auties00.smalt.internal.subtitle.render.FontFace;
import com.github.auties00.smalt.io.MediaSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Holds a font that {@link SubtitleRenderer} draws cue text with.
 *
 * <p>The font is a TrueType or OpenType file with TrueType ({@code glyf}) or PostScript ({@code CFF}
 * or {@code CFF2}, at the default instance of a variable font) outlines, or one font of a TrueType or
 * OpenType collection. Text is shaped with the font's OpenType layout tables (ligatures, contextual
 * forms, the Arabic joining forms, kerning and mark positioning) and its {@code kern} table, with
 * HarfBuzz's fallbacks where the font lacks those tables (marks placed by combining class, Arabic and
 * Hebrew presentation forms, Thai private-use glyphs, the widths of missing spaces) and the glyphs of
 * variation sequences its {@code cmap} format 14 maps; hinting is not applied. ASS scripts name fonts by their
 * family, full or PostScript name, which {@link #familyName()}, {@link #fullName()} and
 * {@link #postScriptName()} give.
 *
 * <p>Instances are immutable and thread-safe.
 */
public final class SubtitleFont {
    /**
     * The largest font file read, in bytes.
     */
    private static final long MAX_SIZE = 64L << 20;

    private final TrueTypeFont font;
    private final FontFace face;

    private SubtitleFont(TrueTypeFont font) {
        this.font = font;
        this.face = new FontFace(font);
    }

    /**
     * Reads a font, or the first font of a collection, from its file contents.
     *
     * @param data the font file; copied
     * @return the font
     * @throws MediaException.Malformed if the data is not a font or its tables are damaged
     * @throws MediaException.Unsupported if its PostScript outlines use charstrings other than Type 2
     */
    public static SubtitleFont of(byte[] data) {
        Objects.requireNonNull(data, "data");
        var copy = Arrays.copyOf(data, data.length);
        return Guards.malformed("font", () -> new SubtitleFont(TrueTypeFont.read(copy)));
    }

    /**
     * Reads every font of a file: the fonts of a collection, or the one font of a font file.
     *
     * @param data the font or collection file; copied
     * @return the fonts, in file order
     * @throws MediaException.Malformed if the data is not a font or a collection, or a font is damaged
     * @throws MediaException.Unsupported if PostScript outlines use charstrings other than Type 2
     */
    public static List<SubtitleFont> allOf(byte[] data) {
        Objects.requireNonNull(data, "data");
        var copy = Arrays.copyOf(data, data.length);
        return Guards.malformed("font", () -> {
            var count = TrueTypeFont.count(copy);
            var fonts = new ArrayList<SubtitleFont>(count);
            for (var index = 0; index < count; index++) {
                fonts.add(new SubtitleFont(TrueTypeFont.read(copy, index)));
            }
            return List.copyOf(fonts);
        });
    }

    /**
     * Reads a font, or the first font of a collection, from a source, which is not closed.
     *
     * @param source the font file
     * @return the font
     * @throws MediaException.Malformed if the source is not a font or its tables are damaged
     * @throws MediaException.Unsupported if its PostScript outlines use charstrings other than Type 2
     * @throws MediaException.LimitExceeded if the source is longer than 64 MiB or of unknown length
     * @throws MediaException.Io if reading the source fails
     */
    public static SubtitleFont read(MediaSource source) {
        Objects.requireNonNull(source, "source");
        var size = source.size();
        if (size < 0 || size > MAX_SIZE) {
            throw new MediaException.LimitExceeded("a font must have a known length of at most " + MAX_SIZE + " bytes");
        }
        var data = new byte[(int) size];
        source.readFully(0, data, 0, data.length);
        return Guards.malformed("font", () -> new SubtitleFont(TrueTypeFont.read(data)));
    }

    /**
     * {@return the number of glyphs of the font}
     */
    public int glyphCount() {
        return font.glyphCount();
    }

    /**
     * Returns whether the font has a glyph for a character.
     *
     * @param codePoint the Unicode code point
     * @return {@code true} when the font maps the character to a glyph other than the missing glyph
     */
    public boolean canDisplay(int codePoint) {
        return font.glyph(codePoint) != 0;
    }

    /**
     * {@return the family name of the font (its first Windows family name in the {@code name} table),
     * or an empty string when the font has none}
     */
    public String familyName() {
        var names = font.familyNames();
        return names.isEmpty() ? "" : names.getFirst();
    }

    /**
     * {@return the full name of the font (its first Windows full name), or an empty string when the font
     * has none}
     */
    public String fullName() {
        var names = font.fullNames();
        return names.isEmpty() ? "" : names.getFirst();
    }

    /**
     * {@return the PostScript name of the font, or empty when it has none}
     */
    public Optional<String> postScriptName() {
        return Optional.ofNullable(font.postScriptName());
    }

    /**
     * {@return the weight of the font on the CSS scale: 400 for regular, 700 for bold}
     */
    public int weight() {
        return font.weight();
    }

    /**
     * {@return whether the font is an italic or oblique face}
     */
    public boolean isItalic() {
        return font.isItalic();
    }

    /**
     * {@return the parsed font}
     */
    TrueTypeFont font() {
        return font;
    }

    /**
     * {@return the font prepared for drawing, with its layout tables and glyph cache}
     */
    FontFace face() {
        return face;
    }

    @Override
    public String toString() {
        return "SubtitleFont[" + familyName() + (fullName().isEmpty() ? "" : ", " + fullName()) + "]";
    }
}

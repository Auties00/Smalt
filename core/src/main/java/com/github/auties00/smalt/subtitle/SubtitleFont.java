package com.github.auties00.smalt.subtitle;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.font.TrueTypeFont;
import com.github.auties00.smalt.internal.io.SourceBytes;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.internal.subtitle.render.FontFace;
import com.github.auties00.smalt.io.MediaSource;

import java.io.IOException;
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
    private final TrueTypeFont font;
    private final FontFace face;

    private SubtitleFont(TrueTypeFont font) throws MediaException.Malformed {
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
     * @throws MediaException.LimitExceeded if the font exceeds the {@linkplain MediaLimits#defaults() default limits}
     * @throws MediaException if the content cannot be handled for another reason
     */
    public static SubtitleFont of(byte[] data) throws MediaException {
        return of(data, MediaLimits.DEFAULT);
    }

    /**
     * Reads a font, or the first font of a collection, from its file contents under limits.
     *
     * <p>The limits also bound the glyphs drawn with the font: {@link MediaLimits#maxEntries()} the components and
     * charstring operators of an outline and the work of shaping a run of text, {@link MediaLimits#maxDepth()} the
     * nesting of composite glyphs.
     *
     * @param data the font file; copied
     * @param limits the bounds of the font
     * @return the font
     * @throws MediaException.Malformed if the data is not a font or its tables are damaged
     * @throws MediaException.Unsupported if its PostScript outlines use charstrings other than Type 2
     * @throws MediaException.LimitExceeded if the font exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     */
    public static SubtitleFont of(byte[] data, MediaLimits limits) throws MediaException {
        Objects.requireNonNull(data, "data");
        Objects.requireNonNull(limits, "limits");
        var copy = Arrays.copyOf(data, data.length);
        return new SubtitleFont(TrueTypeFont.read(copy, limits));
    }

    /**
     * Reads every font of a file: the fonts of a collection, or the one font of a font file.
     *
     * @param data the font or collection file; copied
     * @return the fonts, in file order
     * @throws MediaException.Malformed if the data is not a font or a collection, or a font is damaged
     * @throws MediaException.Unsupported if PostScript outlines use charstrings other than Type 2
     * @throws MediaException.LimitExceeded if the fonts exceed the {@linkplain MediaLimits#defaults() default limits}
     * @throws MediaException if the content cannot be handled for another reason
     */
    public static List<SubtitleFont> allOf(byte[] data) throws MediaException {
        return allOf(data, MediaLimits.DEFAULT);
    }

    /**
     * Reads every font of a file under limits, which bound each font as {@link #of(byte[], MediaLimits)} describes.
     *
     * @param data the font or collection file; copied
     * @param limits the bounds of the fonts
     * @return the fonts, in file order
     * @throws MediaException.Malformed if the data is not a font or a collection, or a font is damaged
     * @throws MediaException.Unsupported if PostScript outlines use charstrings other than Type 2
     * @throws MediaException.LimitExceeded if the collection holds more than {@link MediaLimits#maxEntries()} fonts, or
     * the fonts together need more than {@link MediaLimits#maxBytes()} of memory besides the file
     * @throws MediaException if the content cannot be handled for another reason
     */
    public static List<SubtitleFont> allOf(byte[] data, MediaLimits limits) throws MediaException {
        Objects.requireNonNull(data, "data");
        Objects.requireNonNull(limits, "limits");
        var copy = Arrays.copyOf(data, data.length);
        var count = TrueTypeFont.count(copy, limits);
        var fonts = new ArrayList<SubtitleFont>();
        var held = 0L;
        for (var index = 0; index < count; index++) {
            var font = TrueTypeFont.read(copy, index, limits);
            held += font.footprint();
            LimitChecks.checkAllocation(limits, held);
            fonts.add(new SubtitleFont(font));
        }
        return List.copyOf(fonts);
    }

    /**
     * Reads a font, or the first font of a collection, from a source, which is not closed.
     *
     * @param source the font file
     * @return the font
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the source is not a font or its tables are damaged
     * @throws MediaException.Unsupported if its PostScript outlines use charstrings other than Type 2
     * @throws MediaException.LimitExceeded if the font exceeds the {@linkplain MediaLimits#defaults() default limits}
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static SubtitleFont read(MediaSource source) throws IOException, MediaException, InterruptedException {
        return read(source, MediaLimits.DEFAULT);
    }

    /**
     * Reads a font, or the first font of a collection, from a source, which is not closed, under limits, which bound
     * the font as {@link #of(byte[], MediaLimits)} describes.
     *
     * @param source the font file
     * @param limits the bounds of the font
     * @return the font
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the source is not a font or its tables are damaged
     * @throws MediaException.Unsupported if its PostScript outlines use charstrings other than Type 2
     * @throws MediaException.LimitExceeded if the source is longer than {@link MediaLimits#maxBytes()} or the font
     * exceeds another limit
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static SubtitleFont read(MediaSource source, MediaLimits limits) throws IOException, MediaException,
            InterruptedException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(limits, "limits");
        var data = SourceBytes.readAll(source, limits, false);
        return new SubtitleFont(TrueTypeFont.read(data, limits));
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
     * @return {@code true} when the font maps the character to a glyph other than the missing glyph; {@code false}
     * also when the part of the font's character map that covers the character is damaged
     */
    public boolean canDisplay(int codePoint) {
        try {
            return font.glyph(codePoint) != 0;
        } catch (MediaException.Malformed exception) {
            return false;
        }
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

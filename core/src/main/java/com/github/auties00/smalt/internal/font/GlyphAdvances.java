package com.github.auties00.smalt.internal.font;

import com.github.auties00.smalt.exception.MediaException;

/**
 * Gives the advance of the glyphs of a font.
 */
@FunctionalInterface
public interface GlyphAdvances {
    /**
     * {@return the advance of a glyph, in font units}
     *
     * @param glyph the glyph index
     * @throws MediaException.Malformed if the glyph's metrics lie outside the font
     */
    double advance(int glyph) throws MediaException.Malformed;
}

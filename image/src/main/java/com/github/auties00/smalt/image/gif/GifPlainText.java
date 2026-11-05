package com.github.auties00.smalt.image.gif;

import java.util.Objects;

/**
 * Holds one Plain Text Extension of a GIF89a datastream (GIF89a section 25): text to be drawn in a
 * grid of character cells on the logical screen.
 *
 * <p>The specification leaves the font to the decoder, and the decoders in use (browsers, giflib,
 * ffmpeg) do not draw the text, so {@link GifDecoder} does not draw it either and returns it as data
 * through {@link GifDecoder#readPlainTexts(com.github.auties00.smalt.io.MediaSource)}.
 *
 * @param imageIndex the number of images that precede the extension in the datastream, so the
 * extension is drawn with or after the frame of that index
 * @param left the column of the grid's left edge on the logical screen, in pixels
 * @param top the row of the grid's top edge on the logical screen, in pixels
 * @param gridWidth the width of the grid, in pixels
 * @param gridHeight the height of the grid, in pixels
 * @param cellWidth the width of a character cell, in pixels
 * @param cellHeight the height of a character cell, in pixels
 * @param foregroundIndex the index in the global color table of the text color
 * @param backgroundIndex the index in the global color table of the cell background color
 * @param text the text, the bytes of the data sub-blocks decoded as ISO 8859-1 (GIF89a asks for
 * 7-bit ASCII)
 */
public record GifPlainText(int imageIndex, int left, int top, int gridWidth, int gridHeight, int cellWidth,
                           int cellHeight, int foregroundIndex, int backgroundIndex, String text) {
    /**
     * Constructs a plain text extension.
     *
     * @param imageIndex the number of images before the extension
     * @param left the grid's left edge
     * @param top the grid's top edge
     * @param gridWidth the grid width
     * @param gridHeight the grid height
     * @param cellWidth the cell width
     * @param cellHeight the cell height
     * @param foregroundIndex the text color index
     * @param backgroundIndex the background color index
     * @param text the text drawn in the grid
     */
    public GifPlainText {
        Objects.requireNonNull(text, "text");
    }
}

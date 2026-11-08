package com.github.auties00.smalt.image.jxl;

import com.github.auties00.smalt.image.Picture;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Describes a layer of a layered still image that {@link JxlEncoder#encodeLayers(int, int, java.util.List,
 * JxlEncoderOptions)} writes: a frame of zero duration placed on the canvas and combined with the layers below it,
 * which decoders composite into the image they show.
 *
 * @param picture the samples of the layer
 * @param x the horizontal position of the layer's left edge on the canvas, possibly negative
 * @param y the vertical position of the layer's top edge on the canvas, possibly negative
 * @param blendMode how the layer combines with the layers below it
 * @param name the name of the layer, at most 1071 bytes in UTF-8, possibly empty
 */
public record JxlLayer(Picture picture, int x, int y, JxlBlendMode blendMode, String name) {
    /**
     * Validates the layer.
     *
     * @throws IllegalArgumentException if the name exceeds 1071 bytes in UTF-8
     */
    public JxlLayer {
        Objects.requireNonNull(picture, "picture");
        Objects.requireNonNull(blendMode, "blendMode");
        Objects.requireNonNull(name, "name");
        if (name.getBytes(StandardCharsets.UTF_8).length > 1071) {
            throw new IllegalArgumentException("layer name exceeds 1071 bytes");
        }
    }

    /**
     * Returns an unnamed layer.
     *
     * @param picture the samples of the layer
     * @param x the horizontal position on the canvas
     * @param y the vertical position on the canvas
     * @param blendMode how the layer combines with the layers below it
     * @return the layer
     */
    public static JxlLayer of(Picture picture, int x, int y, JxlBlendMode blendMode) {
        return new JxlLayer(picture, x, y, blendMode, "");
    }
}

package com.github.auties00.smalt.image.jxl;

/**
 * Lists how a {@link JxlLayer} combines with the layers below it (ISO/IEC 18181-1 C.2, {@code BlendMode}).
 */
public enum JxlBlendMode {
    /**
     * The layer replaces the samples below it.
     */
    REPLACE(0),

    /**
     * The layer's samples are added to those below it.
     */
    ADD(1),

    /**
     * The layer is composited over the samples below it with its alpha channel (the Porter-Duff "over"
     * operator); the image needs an alpha channel.
     */
    BLEND(2),

    /**
     * The layer's samples, weighted by its alpha, are added to those below it; the image needs an alpha
     * channel.
     */
    ALPHA_WEIGHTED_ADD(3),

    /**
     * The samples below the layer are multiplied by the layer's.
     */
    MULTIPLY(4);

    private final int code;

    JxlBlendMode(int code) {
        this.code = code;
    }

    /**
     * {@return the {@code BlendMode} value the frame header stores}
     */
    int code() {
        return code;
    }

    /**
     * {@return whether the mode uses an alpha channel}
     */
    boolean usesAlpha() {
        return this == BLEND || this == ALPHA_WEIGHTED_ADD;
    }
}

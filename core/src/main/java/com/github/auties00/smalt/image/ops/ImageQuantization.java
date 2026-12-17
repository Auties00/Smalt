package com.github.auties00.smalt.image.ops;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.internal.color.YcgcoR;
import com.github.auties00.smalt.internal.quantize.PictureQuantizer;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.internal.task.Uninterruptible;

import java.util.Objects;

/**
 * Reduces pictures to a palette of at most 256 colors, with optional dithering.
 *
 * <p>The picture is converted to 8-bit RGBA first (16-bit and Y'CbCr pictures included). Pixels
 * whose alpha is below the options' threshold become transparent and take a dedicated transparent
 * entry; the others are treated as opaque. When the opaque pixels have few enough distinct colors
 * to fit the palette, the palette is exactly those colors, in order of first appearance, and no
 * pixel is dithered, so the reduction is lossless. Otherwise a palette is built with the options'
 * {@link QuantizeMethod} and the pixels are mapped to it with the options' {@link Dithering}. The
 * result is deterministic.
 *
 * @implNote This implementation shares its palette builders, nearest-color search (a Vector API kernel with a scalar
 * twin) and dithering with the GIF encoder. The NeuQuant builder is a port of Anthony Dekker's {@code neuquant.c}; the
 * median cut and the dithering are Smalt's own code.
 */
public final class ImageQuantization {
    /**
     * Prevents instantiation.
     */
    private ImageQuantization() {
        throw new AssertionError();
    }

    /**
     * Reduces a picture to a palette with the default options.
     *
     * @param picture the picture to reduce
     * @return the quantized image
     * @throws MediaException.Unsupported if the picture holds ink separations
     * @throws MediaException.CapacityExceeded if the work arrays do not fit one Java array
     * @see QuantizeOptions#defaults()
     */
    public static QuantizedImage quantize(Picture picture)
            throws MediaException.Unsupported, MediaException.CapacityExceeded {
        return quantize(picture, QuantizeOptions.defaults());
    }

    /**
     * Reduces a picture to a palette.
     *
     * @param picture the picture to reduce
     * @param options the palette size, algorithm, dithering and alpha threshold
     * @return the quantized image
     * @throws MediaException.Unsupported if the picture holds ink separations
     * @throws MediaException.CapacityExceeded if the work arrays do not fit one Java array
     */
    public static QuantizedImage quantize(Picture picture, QuantizeOptions options)
            throws MediaException.Unsupported, MediaException.CapacityExceeded {
        try (var _ = ParallelBands.operation()) {
            Objects.requireNonNull(picture, "picture");
            Objects.requireNonNull(options, "options");
            var rgba = picture instanceof Yuv16Picture yuv && YcgcoR.applies(yuv.color().matrix())
                    ? ImageOps.toRgba(yuv) : ImageOps.toRgba(ImageOps.toEightBit(picture));
            var indexed = Uninterruptible.call(() -> PictureQuantizer.quantize(rgba, options));
            return new QuantizedImage(indexed.width(), indexed.height(), indexed.palette(), indexed.indices(),
                    indexed.transparentIndex());
        }
    }
}

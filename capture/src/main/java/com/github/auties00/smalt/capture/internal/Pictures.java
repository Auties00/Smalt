package com.github.auties00.smalt.capture.internal;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.image.ops.ResizeFilter;
import com.github.auties00.smalt.internal.plane.Planes;

/**
 * Copies and rescales planar 4:2:0 pictures, 8-bit or deeper, into the pictures a session delivers.
 */
public final class Pictures {
    /**
     * Prevents instantiation.
     */
    private Pictures() {
        throw new AssertionError();
    }

    /**
     * Returns a planar 4:2:0 picture of a size and color, reusing a previous one when it matches.
     *
     * @param previous the previous picture, or {@code null}
     * @param width the width; positive
     * @param height the height; positive
     * @param color the color description
     * @return {@code previous} when it has this size and color, otherwise a new picture
     */
    public static YuvPicture reuse(YuvPicture previous, int width, int height, ColorInfo color) {
        if (previous != null && previous.width() == width && previous.height() == height && previous.color().equals(color)) {
            return previous;
        }
        return YuvPicture.allocate(width, height, ChromaFormat.YUV420, false, color);
    }

    /**
     * Copies the top-left part of one planar 4:2:0 picture into another.
     *
     * <p>The copied region is the smaller of the two sizes; the rest of the target is unchanged.
     *
     * @param source the picture to copy
     * @param target the picture receiving the samples
     */
    public static void copy(YuvPicture source, YuvPicture target) {
        var width = Math.min(source.width(), target.width());
        var height = Math.min(source.height(), target.height());
        Planes.copy(source.y(), 0, source.yStride(), target.y(), 0, target.yStride(), width, height);
        var chromaWidth = Math.min(source.chromaWidth(), target.chromaWidth());
        var chromaHeight = Math.min(source.chromaHeight(), target.chromaHeight());
        Planes.copy(source.u(), 0, source.uvStride(), target.u(), 0, target.uvStride(), chromaWidth, chromaHeight);
        Planes.copy(source.v(), 0, source.uvStride(), target.v(), 0, target.uvStride(), chromaWidth, chromaHeight);
    }

    /**
     * Rescales a planar 4:2:0 picture to the size of another and copies the result into it.
     *
     * <p>Used when a device changes its resolution while a session is open, so the session keeps
     * delivering pictures of the size it announced, and when a capture scales its source to the output
     * size its options ask for. The scaling is bilinear ({@link ResizeFilter#BILINEAR}).
     *
     * @param source the picture to rescale
     * @param target the picture receiving the rescaled samples, of a size {@link CaptureLimits} accepted
     */
    public static void fit(YuvPicture source, YuvPicture target) {
        if (source.width() == target.width() && source.height() == target.height()) {
            copy(source, target);
            return;
        }
        copy((YuvPicture) resized(source, target), target);
    }

    /**
     * Returns a planar 4:2:0 picture of a size, depth and color, reusing a previous one when it matches.
     *
     * @param previous the previous picture, or {@code null}
     * @param width the width; positive
     * @param height the height; positive
     * @param bitDepth the bit depth, 8 to 16
     * @param color the color description
     * @return {@code previous} when it has this size, depth and color, otherwise a new picture
     */
    public static Yuv16Picture reuse(Yuv16Picture previous, int width, int height, int bitDepth, ColorInfo color) {
        if (previous != null && previous.width() == width && previous.height() == height
            && previous.bitDepth() == bitDepth && previous.color().equals(color)) {
            return previous;
        }
        return Yuv16Picture.allocate(width, height, ChromaFormat.YUV420, bitDepth, false, color);
    }

    /**
     * Copies the top-left part of one planar 4:2:0 picture of 16-bit samples into another.
     *
     * <p>The copied region is the smaller of the two sizes; the rest of the target is unchanged.
     *
     * @param source the picture to copy
     * @param target the picture receiving the samples
     */
    public static void copy(Yuv16Picture source, Yuv16Picture target) {
        var width = Math.min(source.width(), target.width());
        var height = Math.min(source.height(), target.height());
        Planes.copy(source.y(), 0, source.yStride(), target.y(), 0, target.yStride(), width, height);
        var chromaWidth = Math.min(source.chromaWidth(), target.chromaWidth());
        var chromaHeight = Math.min(source.chromaHeight(), target.chromaHeight());
        Planes.copy(source.u(), 0, source.uvStride(), target.u(), 0, target.uvStride(), chromaWidth, chromaHeight);
        Planes.copy(source.v(), 0, source.uvStride(), target.v(), 0, target.uvStride(), chromaWidth, chromaHeight);
    }

    /**
     * Rescales a planar 4:2:0 picture of 16-bit samples to the size of another, as
     * {@link #fit(YuvPicture, YuvPicture)} does, and copies the result into it.
     *
     * @param source the picture to rescale
     * @param target the picture receiving the rescaled samples, of the same depth and of a size
     * {@link CaptureLimits} accepted
     */
    public static void fit(Yuv16Picture source, Yuv16Picture target) {
        if (source.width() == target.width() && source.height() == target.height()) {
            copy(source, target);
            return;
        }
        copy((Yuv16Picture) resized(source, target), target);
    }

    /**
     * Rescales a planar picture to the size of another.
     *
     * @param source the picture to rescale
     * @param target the picture whose size the result takes, of a size {@link CaptureLimits} accepted
     * @return the rescaled picture
     */
    private static Picture resized(Picture source, Picture target) {
        try {
            return ImageOps.resize(source, target.width(), target.height(), ResizeFilter.BILINEAR);
        } catch (MediaException.Unsupported | MediaException.LimitExceeded
                 | MediaException.CapacityExceeded exception) {
            throw new AssertionError("a planar picture is resampled plane by plane into a size within the default"
                    + " limits, which the target already holds", exception);
        }
    }
}

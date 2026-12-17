package com.github.auties00.smalt.image.jxl.internal;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.DecodedImage;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.ImageInfo;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.image.jxl.internal.render.FrameImage;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.internal.region.ImageRegions;

import java.util.Optional;

/**
 * Probes and decodes the image of a JPEG XL file held in memory, the core of
 * {@link com.github.auties00.smalt.image.jxl.JxlDecoder} that its readers of a source and the in-memory path of the
 * image provider share. The caller runs each call inside a
 * {@link com.github.auties00.smalt.internal.task.ParallelBands#operation()}.
 */
public final class JxlImages {
    /**
     * Prevents instantiation.
     */
    private JxlImages() {
        throw new AssertionError();
    }

    /**
     * Summarizes a JPEG XL file, as {@link com.github.auties00.smalt.image.jxl.JxlDecoder#probe} does.
     *
     * @param data the file
     * @return the summary
     * @throws MediaException.Malformed if the headers are invalid or truncated
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     */
    public static ImageInfo probe(byte[] data) throws MediaException.Malformed, MediaException.LimitExceeded {
        var codestream = JxlCodestream.open(data, LimitChecks.UNLIMITED);
        var header = codestream.header();
        var frames = JxlAnimationReader.countKeyframes(codestream, LimitChecks.UNLIMITED);
        return new ImageInfo(ImageFormat.JXL, header.width(), header.height(), header.alphaChannel() >= 0,
                header.animation() != null && frames > 1, Math.max(frames, 1), Orientation.ofExif(header.orientation()));
    }

    /**
     * Decodes a still image, or the first displayed frame of an animation, as
     * {@link com.github.auties00.smalt.image.jxl.JxlDecoder#decode(com.github.auties00.smalt.io.MediaSource,
     * ImageDecoderOptions)} does.
     *
     * @param data the file, which the decoder owns
     * @param options the decoding options
     * @return the decoded image
     * @throws IllegalArgumentException if the region does not lie inside the image
     * @throws MediaException.Malformed if the file is invalid, corrupt or truncated
     * @throws MediaException.Unsupported if a CMYK profile cannot be applied
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static DecodedImage decode(byte[] data, ImageDecoderOptions options) throws MediaException,
            InterruptedException {
        var limits = options.limits();
        var region = options.region().orElse(null);
        if (region == null) {
            return decodeImage(JxlCodestream.open(data, limits), options);
        }
        var codestream = JxlCodestream.open(data, limits);
        var header = codestream.header();
        ImageRegions.check(region, header.width(), header.height());
        var whole = ImageRegions.scaledHint(options.toBuilder().wholeImage().build(), region, header.width(),
                header.height());
        return ImageRegions.crop(decodeImage(codestream, whole), region);
    }

    /**
     * Decodes the first displayed frame of a codestream, or a smaller rendition under a reduced-size hint, as
     * {@link com.github.auties00.smalt.image.jxl.JxlDecoder#decode(com.github.auties00.smalt.io.MediaSource,
     * ImageDecoderOptions)} describes.
     *
     * @param codestream the codestream, positioned at its first frame
     * @param options the decoding options
     * @return the decoded image
     */
    public static DecodedImage decodeImage(JxlCodestream codestream, ImageDecoderOptions options)
            throws MediaException, InterruptedException {
        codestream.setRenderSpotColors(!keepsChannels(options));
        FrameImage canvas = null;
        if (options.minWidth() > 0 || options.minHeight() > 0) {
            canvas = reducedCanvas(codestream, options);
        }
        if (canvas == null) {
            var keyframe = codestream.nextKeyframe();
            if (keyframe == null) {
                throw new MediaException.Malformed("JPEG XL file without a displayed frame");
            }
            canvas = keyframe.canvas();
        }
        return image(codestream, canvas, options);
    }

    /**
     * Decodes the smallest rendition of the first displayed frame that satisfies a reduced-size hint.
     *
     * @param codestream the codestream, positioned at its first frame and left there
     * @param options the decoding options, with a reduced-size hint
     * @return the canvas of the preview, of a reduced frame or of the full frame, or {@code null} when no
     * smaller rendition satisfies the hint
     */
    private static FrameImage reducedCanvas(JxlCodestream codestream, ImageDecoderOptions options)
            throws MediaException, InterruptedException {
        var header = codestream.header();
        var minWidth = options.minWidth();
        var minHeight = options.minHeight();
        var best = (long) header.width() * header.height();
        var preview = false;
        if (codestream.hasPreview() && header.previewWidth() >= minWidth && header.previewHeight() >= minHeight
                && (long) header.previewWidth() * header.previewHeight() < best) {
            best = (long) header.previewWidth() * header.previewHeight();
            preview = true;
        }
        var factor = 1;
        for (var candidate : new int[]{2, 4, 8}) {
            var width = (header.width() + candidate - 1) / candidate;
            var height = (header.height() + candidate - 1) / candidate;
            if (width >= minWidth && height >= minHeight && (long) width * height < best
                    && codestream.reductionPasses(candidate) >= 0) {
                best = (long) width * height;
                factor = candidate;
            }
        }
        if (factor > 1) {
            var reduced = codestream.decodeReduced(factor);
            if (reduced.factor() > 1 || !preview) {
                return reduced.canvas();
            }
        }
        return preview ? codestream.decodePreview().canvas() : null;
    }

    /**
     * {@return whether decoding returns channel pictures for images a packed RGBA picture cannot hold}
     *
     * @param options the decoding options
     */
    public static boolean keepsChannels(ImageDecoderOptions options) {
        return options.keepChannels() && !options.convertToSrgb();
    }

    /**
     * Converts a displayed canvas to the decoded image the options ask for.
     *
     * @param codestream the codestream the canvas comes from
     * @param canvas the canvas, in the output color space
     * @param options the decoding options
     * @return the decoded image
     * @throws MediaException if the content cannot be handled
     * @throws InterruptedException if the call was interrupted
     */
    public static DecodedImage image(JxlCodestream codestream, FrameImage canvas, ImageDecoderOptions options)
            throws MediaException, InterruptedException {
        var header = codestream.header();
        var container = codestream.container();
        var orientation = Orientation.ofExif(header.orientation());
        if (keepsChannels(options)) {
            var channels = JxlOutput.toChannels(canvas, header, codestream.icc(), options.highBitDepth());
            if (channels != null) {
                return new DecodedImage(channels.picture(), ImageFormat.JXL, orientation, header.width(),
                        header.height(), channels.icc(), Optional.ofNullable(container.exif()),
                        Optional.ofNullable(container.xmp()), channels.profile());
            }
        }
        var output = JxlOutput.toPicture(canvas, header, codestream.icc(), options.highBitDepth());
        var image = new DecodedImage(output.picture(), ImageFormat.JXL, orientation, header.width(), header.height(),
                output.icc(), Optional.ofNullable(container.exif()), Optional.ofNullable(container.xmp()),
                output.profile());
        return options.convertToSrgb() ? ImageOps.toSrgb(image) : image;
    }
}

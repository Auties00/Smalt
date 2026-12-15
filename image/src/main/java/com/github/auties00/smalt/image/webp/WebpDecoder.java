/* Ports libwebp 1.6.0 (src/dec/webp_dec.c, src/demux/anim_decode.c, src/utils/rescaler_utils.c). Copyright 2010
   Google Inc.; BSD 3-Clause License. Modified for Smalt. */
package com.github.auties00.smalt.image.webp;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.image.AnimationReader;
import com.github.auties00.smalt.image.DecodedImage;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.ImageInfo;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.exif.ExifReader;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.image.webp.internal.anim.FrameDecoder;
import com.github.auties00.smalt.image.webp.internal.anim.StillAnimationReader;
import com.github.auties00.smalt.image.webp.internal.anim.WebpAnimationReader;
import com.github.auties00.smalt.image.webp.internal.color.Rescaler;
import com.github.auties00.smalt.image.webp.internal.color.YuvConverter;
import com.github.auties00.smalt.image.webp.internal.lossless.Vp8lDecoder;
import com.github.auties00.smalt.image.webp.internal.riff.WebpParser;
import com.github.auties00.smalt.internal.anim.SeekableAnimationReader;
import com.github.auties00.smalt.internal.io.Input;
import com.github.auties00.smalt.internal.io.SourceReader;
import com.github.auties00.smalt.internal.region.ImageRegions;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.internal.tiff.TiffExif;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.io.MemoryMediaSource;

import java.io.IOException;
import java.util.Objects;
import java.util.Optional;

/**
 * Decodes WebP images: lossy (VP8) with or without an alpha channel, lossless (VP8L), and
 * animations.
 *
 * <p>Still images decode to their native representation: a lossy image to a limited-range
 * BT.601 4:2:0 {@link com.github.auties00.smalt.image.YuvPicture} (with an alpha plane when
 * the file has an {@code ALPH} chunk), a lossless image to an {@link RgbaPicture}. An animation
 * decodes to its first frame composited on the canvas, as an {@link RgbaPicture};
 * {@link #openAnimation} plays every frame. Every size the file declares is checked against the
 * {@link MediaLimits} of the options before the corresponding allocation, and malformed input
 * raises {@link MediaException.Malformed}, never an unchecked runtime exception.
 *
 * <p>Lossy images of at least a megapixel, and the lossy frames an {@link #openAnimation} reader
 * plays, decode in parallel on the shared threads
 * {@link com.github.auties00.smalt.MediaRuntime MediaRuntime} describes; the pixels do not
 * depend on the thread count. A still image decoded with a reduced-size hint
 * ({@link ImageDecoderOptions#minWidth()}, {@link ImageDecoderOptions#minHeight()}) is resampled as
 * libwebp's {@code use_scaling} option resamples it ({@code dwebp -scale}); animations ignore the
 * hint.
 *
 * <p>Container acceptance, the decoded pixels and the composited animation frames are
 * byte-identical to libwebp's {@code dwebp} and animation decoder. This class is thread-safe.
 */
public final class WebpDecoder {
    /**
     * The largest side of a still image, of a {@code VP8L} bitstream, in pixels.
     */
    private static final int MAX_SIDE = 16384;

    /**
     * Prevents instantiation.
     */
    private WebpDecoder() {
        throw new AssertionError();
    }

    /**
     * Summarizes a WebP file from its headers, without decoding pixels.
     *
     * <p>The canvas size, the transparency and animation flags and the frame count come from the
     * {@code VP8X} chunk and the frame headers; the orientation comes from the {@code EXIF} chunk.
     * Every animation frame header is validated. An animation is reported as animated only when
     * it holds more than one frame.
     *
     * @param source the file
     * @return the summary
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the file structure is invalid or truncated
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static ImageInfo probe(MediaSource source) throws IOException, MediaException, InterruptedException {
        return probe(Input.of(Objects.requireNonNull(source, "source")));
    }

    /**
     * Summarizes a WebP file in memory, as {@link #probe(MediaSource)} does.
     *
     * @param source the input
     * @return the summary
     * @throws MediaException.Malformed if the structure is invalid or truncated
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static ImageInfo probe(MemoryMediaSource source) throws MediaException, InterruptedException {
        return probe(Input.of(Objects.requireNonNull(source, "source")));
    }

    /**
     * Summarizes a WebP file of any input.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the input
     * @return the summary
     */
    private static <X extends Exception, Y extends Exception> ImageInfo probe(Input<X, Y, ?> source)
            throws X, MediaException.Malformed, MediaException.LimitExceeded, Y {
        try (var _ = ParallelBands.operation()) {
            var layout = WebpParser.parse(source, LimitChecks.UNLIMITED);
            var orientation = Orientation.NORMAL;
            if (layout.exif != null && layout.exif.size() <= 1 << 20) {
                var exif = FrameDecoder.read(new SourceReader<>(source, 4096), layout.exif, MediaLimits.DEFAULT);
                orientation = ExifReader.orientation(TiffExif.stripExifPrefix(exif));
            }
            return new ImageInfo(ImageFormat.WEBP, layout.canvasWidth, layout.canvasHeight, layout.declaresAlpha(),
                    layout.animated && layout.frameCount > 1, layout.frames(), orientation);
        }
    }

    /**
     * Decodes a WebP image at full size under the {@link ImageDecoderOptions#defaults()}.
     *
     * @param source the input
     * @return the decoded image
     * @throws MediaException.Malformed if the file is invalid, corrupt or truncated
     * @throws MediaException.Unsupported if the image is lossy and no VP8 decoder is available
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws IOException if reading the source fails
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     * @see #decode(MediaSource, ImageDecoderOptions)
     */
    public static DecodedImage decode(MediaSource source) throws IOException, MediaException, InterruptedException {
        return decode(source, ImageDecoderOptions.defaults());
    }

    /**
     * Decodes a still image, or the first frame of an animation composited on its canvas.
     *
     * <p>A still image decodes a {@linkplain ImageDecoderOptions#region() region} from the rows of the bitstream
     * and of its alpha down to the last one the region needs, with a margin for the loop filter and the chroma
     * conversion, and the limits bound those rows rather than the canvas; the data below them is not decoded, so
     * damage there goes undetected. The picture of a region of a lossless image whose header does not hint alpha
     * declares alpha when a pixel of the decoded rows is not opaque. An animation decodes its first frame whole and
     * crops it.
     *
     * <p>With a reduced-size hint, a still image of {@code W} by {@code H} decodes at the smallest size of its
     * aspect ratio that is at least {@code minWidth} by {@code minHeight}: {@code minWidth} by
     * {@code ceil(H * minWidth / W)} when {@code minWidth * H >= minHeight * W}, else
     * {@code ceil(W * minHeight / H)} by {@code minHeight}, or at full size when that is not smaller than the
     * image in both dimensions. The image is decoded whole and resampled as libwebp's {@code use_scaling}
     * resamples it, byte for byte equal to {@code dwebp -scale}: the luma, chroma and alpha planes of a lossy
     * image are each resampled to that size and converted to RGB without chroma upsampling, giving an
     * {@link RgbaPicture}; a lossless image is resampled with premultiplied alpha. With a region as well, the
     * hint applies to the region as {@link ImageDecoderOptions#region()} describes, and the image is decoded
     * whole before the crop.
     *
     * @param source the file
     * @param options the limits, the region, the reduced-size hint and the color conversion
     * @return the decoded image with its orientation, ICC profile, EXIF block and XMP packet (the
     * first {@code ICCP}, {@code EXIF} and {@code XMP } chunks)
     * @throws IllegalArgumentException if the region does not lie inside the image
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the file is invalid, corrupt or truncated
     * @throws MediaException.Unsupported if the image is lossy and no VP8 decoder is available
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static DecodedImage decode(MediaSource source, ImageDecoderOptions options)
            throws IOException, MediaException, InterruptedException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(options, "options");
        return decode(Input.of(source), options);
    }

    /**
     * Decodes a WebP image in memory under the {@link ImageDecoderOptions#defaults()}.
     *
     * @param source the input
     * @return the decoded image
     * @throws MediaException.Malformed if the file is invalid or truncated
     * @throws MediaException.Unsupported if the image uses a feature the decoder lacks
     * @throws MediaException.LimitExceeded if the image exceeds the default limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     * @see #decode(MemoryMediaSource, ImageDecoderOptions)
     */
    public static DecodedImage decode(MemoryMediaSource source) throws MediaException, InterruptedException {
        return decode(source, ImageDecoderOptions.defaults());
    }

    /**
     * Decodes a WebP image in memory, as {@link #decode(MediaSource, ImageDecoderOptions)} does.
     *
     * @param source the input
     * @param options the limits, the size hint, the region and the sRGB conversion choice
     * @return the decoded image
     * @throws IllegalArgumentException if the region does not lie inside the image
     * @throws MediaException.Malformed if the file is invalid or truncated
     * @throws MediaException.Unsupported if the image uses a feature the decoder lacks
     * @throws MediaException.LimitExceeded if the image exceeds the limits of {@code options}
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static DecodedImage decode(MemoryMediaSource source, ImageDecoderOptions options)
            throws MediaException, InterruptedException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(options, "options");
        return decode(Input.of(source), options);
    }

    /**
     * Decodes a WebP image of any input.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the input
     * @param options the decoding options
     * @return the decoded image
     */
    private static <X extends Exception, Y extends Exception> DecodedImage decode(Input<X, Y, ?> source,
                                                                                ImageDecoderOptions options)
            throws X, MediaException, Y, InterruptedException {
        if (options.region().isPresent() && ImageRegions.hinted(options)) {
            return ImageRegions.<X, Y>decodeInput(options, () -> probe(source), whole -> decode(source, whole));
        }
        try (var _ = ParallelBands.operation()) {
            var limits = options.limits();
            var region = options.region().orElse(null);
            // the limits of a region bound the rows it decodes, which the decoders check, not the canvas
            var layout = WebpParser.parse(source, region == null ? limits : limits.toBuilder()
                    .maxDimension(Math.max(limits.maxDimension(), MAX_SIDE))
                    .maxPixels(Math.max(limits.maxPixels(), (long) MAX_SIDE * MAX_SIDE)).build());
            var rows = Integer.MAX_VALUE;
            if (region != null) {
                ImageRegions.check(region, layout.canvasWidth, layout.canvasHeight);
                var grown = ImageRegions.expand(region, layout.canvasWidth, layout.canvasHeight);
                rows = grown.y() + grown.height();
            }
            var in = new SourceReader<>(source, 16 * 1024);
            var scaled = layout.animated ? null : scaledSize(layout.imageWidth, layout.imageHeight, options);
            Picture picture;
            if (layout.animated) {
                picture = WebpAnimationReader.firstFrame(in, layout, limits);
            } else if (scaled != null) {
                picture = decodeScaled(in, layout, limits, scaled[0], scaled[1]);
            } else if (layout.lossless) {
                picture = decodeLossless(in, layout, limits, rows);
            } else {
                var vp8 = FrameDecoder.read(in, layout.image, limits);
                var alph = layout.alpha == null ? null : FrameDecoder.read(in, layout.alpha, limits);
                picture = rows == Integer.MAX_VALUE
                        ? FrameDecoder.decodeLossy(vp8, alph, layout.imageWidth, layout.imageHeight, limits)
                        : FrameDecoder.decodeLossyRows(vp8, alph, layout.imageWidth, layout.imageHeight, limits,
                        rows);
            }
            var icc = layout.iccp == null ? null : FrameDecoder.read(in, layout.iccp, limits);
            var exif = layout.exif == null ? null : TiffExif.stripExifPrefix(FrameDecoder.read(in, layout.exif, limits));
            var orientation = exif == null ? Orientation.NORMAL : ExifReader.orientation(exif);
            var xmp = layout.xmp == null ? null : FrameDecoder.read(in, layout.xmp, limits);
            var image = new DecodedImage(picture, ImageFormat.WEBP, orientation, layout.canvasWidth,
                    layout.canvasHeight, Optional.ofNullable(icc), Optional.ofNullable(exif))
                    .withXmp(Optional.ofNullable(xmp));
            var converted = options.convertToSrgb() ? ImageOps.toSrgb(image) : image;
            return region == null ? converted
                    : ImageRegions.withPicture(converted, ImageOps.crop(converted.picture(), region));
        }
    }

    /**
     * Opens a WebP image as an animation under the {@link ImageDecoderOptions#defaults()}.
     *
     * @param source the input
     * @return the animation reader
     * @throws MediaException.Malformed if the file structure is invalid or truncated
     * @throws MediaException.LimitExceeded if the canvas or the frame count exceeds the limits
     * @throws IOException if reading the source fails
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     * @see #openAnimation(MediaSource, ImageDecoderOptions)
     */
    public static AnimationReader openAnimation(MediaSource source)
            throws IOException, MediaException, InterruptedException {
        return openAnimation(source, ImageDecoderOptions.defaults());
    }

    /**
     * Opens a reader over the frames of an animation.
     *
     * <p>A still image is presented as an animation of one frame with a duration of zero that
     * plays once. The reader can seek: a seek backwards composites again from the first frame.
     *
     * @param source the file
     * @param options the limits; the reduced-size hint is ignored
     * @return the reader; closing it does not close {@code source}
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the file structure is invalid or truncated
     * @throws MediaException.LimitExceeded if the canvas or the frame count exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static AnimationReader openAnimation(MediaSource source, ImageDecoderOptions options)
            throws IOException, MediaException, InterruptedException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(options, "options");
        var limits = options.limits();
        var layout = WebpParser.parse(source, limits);
        if (layout.animated) {
            return SeekableAnimationReader.of(() -> new WebpAnimationReader(source, layout, limits));
        }
        return SeekableAnimationReader.of(() -> new StillAnimationReader(layout.canvasWidth, layout.canvasHeight,
                () -> decodeStillRgba(source, layout, limits)));
    }

    /**
     * Returns the size a reduced-size hint gives a still image, as {@link #decode(MediaSource,
     * ImageDecoderOptions)} describes it.
     *
     * @param width the image width
     * @param height the image height
     * @param options the options holding the hint
     * @return the width and height, or {@code null} to decode at full size
     */
    private static int[] scaledSize(int width, int height, ImageDecoderOptions options) {
        var minWidth = options.minWidth();
        var minHeight = options.minHeight();
        if (minWidth == 0 && minHeight == 0) {
            return null;
        }
        int scaledWidth;
        int scaledHeight;
        if ((long) minWidth * height >= (long) minHeight * width) {
            scaledWidth = minWidth;
            scaledHeight = (int) (((long) height * minWidth + width - 1) / width);
        } else {
            scaledHeight = minHeight;
            scaledWidth = (int) (((long) width * minHeight + height - 1) / height);
        }
        return scaledWidth >= width || scaledHeight >= height ? null : new int[]{scaledWidth, scaledHeight};
    }

    /**
     * Decodes a still image whole and resamples it to a smaller size.
     *
     * @param in the reader over the file
     * @param layout the parsed structure
     * @param limits the resource bounds
     * @param width the output width
     * @param height the output height
     * @return the RGBA picture; a lossy image declares alpha when it has an {@code ALPH} chunk, a lossless one
     * when its header hints it or an output pixel is not opaque
     */
    private static <X extends Exception, Y extends Exception> RgbaPicture decodeScaled(SourceReader<X, Y> in,
            WebpParser.Layout layout, MediaLimits limits, int width, int height) throws X, MediaException, Y,
            InterruptedException {
        if (layout.lossless) {
            var payload = FrameDecoder.read(in, layout.image, limits);
            var result = Vp8lDecoder.decodeRgba(payload, 0, payload.length, limits, Integer.MAX_VALUE);
            var rgba = Rescaler.lossless(result.rgba(), result.width(), result.height(), width, height, limits);
            var hasAlpha = result.alphaHint() || YuvConverter.hasTransparency(rgba, width * 4, width, height);
            return RgbaPicture.of(width, height, width * 4, rgba, hasAlpha);
        }
        var vp8 = FrameDecoder.read(in, layout.image, limits);
        var alph = layout.alpha == null ? null : FrameDecoder.read(in, layout.alpha, limits);
        // libwebp skips the loop filter when an image shrinks below three quarters of both of its sides
        var loopFilter = width >= layout.imageWidth * 3 / 4 || height >= layout.imageHeight * 3 / 4;
        var yuv = FrameDecoder.decodeLossyStill(vp8, alph, layout.imageWidth, layout.imageHeight, limits, loopFilter);
        return RgbaPicture.of(width, height, width * 4, Rescaler.lossy(yuv, width, height, limits), alph != null);
    }

    /**
     * Decodes a lossless still image.
     *
     * @param in the reader over the file
     * @param layout the parsed structure
     * @param limits the resource bounds
     * @return the RGBA picture, declaring alpha when the header hints it or a pixel is not opaque
     */
    private static <X extends Exception, Y extends Exception> RgbaPicture decodeLossless(SourceReader<X, Y> in,
            WebpParser.Layout layout, MediaLimits limits)
                    throws X, MediaException.Malformed, MediaException.LimitExceeded, Y, InterruptedException {
        return decodeLossless(in, layout, limits, Integer.MAX_VALUE);
    }

    /**
     * Decodes the top rows of a lossless still image.
     *
     * @param in the reader over the file
     * @param layout the parsed structure
     * @param limits the resource bounds
     * @param rows the number of rows to decode, positive
     * @return the RGBA picture of the rows, declaring alpha when the header hints it or a pixel of the rows is not
     * opaque
     */
    private static <X extends Exception, Y extends Exception> RgbaPicture decodeLossless(SourceReader<X, Y> in,
            WebpParser.Layout layout, MediaLimits limits, int rows)
                    throws X, MediaException.Malformed, MediaException.LimitExceeded, Y, InterruptedException {
        var payload = FrameDecoder.read(in, layout.image, limits);
        var result = Vp8lDecoder.decodeRgba(payload, 0, payload.length, limits, rows);
        var hasAlpha = result.alphaHint() || YuvConverter.hasTransparency(result.rgba(), result.width() * 4,
                result.width(), result.height());
        return RgbaPicture.of(result.width(), result.height(), result.width() * 4, result.rgba(), hasAlpha);
    }

    /**
     * Decodes a still image to RGBA, converting lossy images with fancy upsampling.
     *
     * @param source the file
     * @param layout the parsed structure
     * @param limits the resource bounds
     * @return the RGBA picture
     */
    private static RgbaPicture decodeStillRgba(MediaSource source, WebpParser.Layout layout, MediaLimits limits)
            throws IOException, MediaException, InterruptedException {
        var in = SourceReader.of(source, 16 * 1024);
        if (layout.lossless) {
            return decodeLossless(in, layout, limits);
        }
        var width = layout.imageWidth;
        var height = layout.imageHeight;
        LimitChecks.checkAllocation(limits, (long) width * height * 4);
        var rgba = new byte[width * height * 4];
        FrameDecoder.decodeInto(in, layout.image, false, layout.alpha, width, height, limits, rgba, 0, width * 4);
        return RgbaPicture.of(width, height, width * 4, rgba, layout.alpha != null);
    }
}

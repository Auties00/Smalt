package com.github.auties00.smalt.image.gif;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.image.AnimationFrame;
import com.github.auties00.smalt.image.AnimationReader;
import com.github.auties00.smalt.image.DecodedImage;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.ImageInfo;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.image.PixelDensity;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.color.ColorProfile;
import com.github.auties00.smalt.image.color.ProfileColorSpace;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.internal.anim.SeekableAnimationReader;
import com.github.auties00.smalt.internal.io.Input;
import com.github.auties00.smalt.internal.region.ImageRegions;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.io.MemoryMediaSource;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Decodes GIF87a and GIF89a images and animations to packed RGBA8.
 *
 * <p>Supported: global and local color tables, LZW with 2- to 12-bit codes (including the
 * deferred clear, where an encoder keeps emitting 12-bit codes after the table is full),
 * interlaced images, transparency and delays from the graphic control extension, the disposal
 * methods (restore to background clears the rectangle to transparent, restore to previous restores
 * the rectangle; method 4 is read as restore to previous), images extending past the logical
 * screen (clipped), zero-size images (drawn as nothing, still counted as frames with their delay),
 * a zero-size logical screen (sized from the first image's extent), the loop count of the
 * {@code NETSCAPE2.0}/{@code ANIMEXTS1.0} application extensions, the ICC profile of the
 * {@code ICCRGBG1} application extension (ICC.1 Annex B), the XMP packet of the
 * {@code XMP DataXMP} application extension, and the pixel aspect ratio of the logical screen
 * descriptor. Plain Text Extensions are not drawn, since GIF89a leaves their font to the decoder and
 * the decoders in use do not draw them; {@link #readPlainTexts(MediaSource, ImageDecoderOptions)}
 * returns them.
 *
 * <p>Damage is rendered, not rejected: an LZW code past the current table stops
 * that image with the pixels decoded so far; a missing trailer, a truncated last image (drawn
 * partially), or unknown bytes between blocks end the datastream. Only an invalid header, a
 * truncated global color table, or an empty canvas (a zero-size logical screen without an image to
 * size it) raises {@link MediaException.Malformed}. Pixel indices past the color table are not drawn.
 *
 * <p>A datastream without any image, which the GIF89a grammar allows (as does an image descriptor or
 * local color table cut short by the end of the input), renders as browsers render it: one fully
 * transparent frame of the logical screen.
 *
 * <p>This class is thread-safe.
 */
public final class GifDecoder {
    /**
     * The input named in failure messages.
     */
    static final String WHAT = "GIF datastream";

    /**
     * Prevents instantiation.
     */
    private GifDecoder() {
        throw new AssertionError();
    }

    /**
     * Reads the block structure of a GIF datastream without decoding pixels.
     *
     * <p>Every block is visited (image data is skipped), so {@link ImageInfo#frameCount()} is
     * exact (1 for a datastream without any image) and {@link ImageInfo#animated()} is
     * {@code true} when there is more than one image. {@link ImageInfo#hasAlpha()} is {@code true}
     * when an image has a transparent index, the first image does not cover the canvas, an image is
     * disposed to background, the last image is truncated, or there is no image. The size is the canvas
     * size, reported without checking it against any limit.
     *
     * @param source the input, read from offset zero
     * @return the image summary
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the header is invalid or the canvas is empty
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static ImageInfo probe(MediaSource source) throws IOException, MediaException, InterruptedException {
        return probe(Input.of(Objects.requireNonNull(source, "source")));
    }

    /**
     * Summarizes a GIF datastream in memory, as {@link #probe(MediaSource)} does.
     *
     * @param source the input
     * @return the summary
     * @throws MediaException.Malformed if the header is invalid, ends early or the canvas is empty
     * @throws MediaException.LimitExceeded if the datastream exceeds the default limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static ImageInfo probe(MemoryMediaSource source) throws MediaException, InterruptedException {
        return probe(Input.of(Objects.requireNonNull(source, "source")));
    }

    /**
     * Summarizes a GIF datastream of any input.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param input the encoded input, read from its start
     * @return the summary
     */
    private static <X extends Exception, Y extends Exception> ImageInfo probe(Input<X, Y, ?> input)
            throws X, MediaException.Malformed, MediaException.LimitExceeded, Y {
        try (var _ = ParallelBands.operation()) {
            var summary = GifSummary.scan(input, MediaLimits.DEFAULT);
            return new ImageInfo(ImageFormat.GIF, summary.width(), summary.height(), summary.hasAlpha(),
                    summary.frames() > 1, summary.frames(), Orientation.NORMAL);
        }
    }

    /**
     * Decodes a GIF image at full size under the {@link ImageDecoderOptions#defaults()}.
     *
     * @param source the input, read from offset zero
     * @return the decoded image
     * @throws MediaException.Malformed if the header is invalid or the canvas is empty
     * @throws MediaException.LimitExceeded if the canvas or the image exceeds the default limits
     * @throws IOException if reading the source fails
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     * @see #decode(MediaSource, ImageDecoderOptions)
     */
    public static DecodedImage decode(MediaSource source) throws IOException, MediaException, InterruptedException {
        return decode(source, ImageDecoderOptions.defaults());
    }

    /**
     * Decodes the first image of a GIF datastream, composited onto a transparent canvas of the
     * logical screen size, or that transparent canvas alone when the datastream holds no image.
     *
     * <p>The picture's {@link RgbaPicture#hasAlpha()} is {@code true} when the image has a
     * transparent index, does not cover the canvas, or was not fully decoded, or there is no image. The reduced-size
     * hint of {@code options} is ignored.
     *
     * <p>The ICC profile of an {@code ICCRGBG1} application extension preceding the first image
     * is returned in {@link DecodedImage#iccProfile()} and, when it parses and describes an RGB
     * color space, describes the pixels in {@link DecodedImage#colorProfile()}; with
     * {@link ImageDecoderOptions#convertToSrgb()} set, the pixels are converted to sRGB through it.
     * The XMP packet of an {@code XMP DataXMP} application extension preceding the first image is
     * returned in {@link DecodedImage#xmp()}. A non-zero pixel aspect ratio byte {@code N} of the
     * logical screen descriptor, a ratio of pixel width to height of {@code (N + 15) / 64}, is
     * returned in {@link DecodedImage#density()} as {@link PixelDensity#ofAspectRatio(double, double)
     * ofAspectRatio(64, N + 15)}.
     *
     * @param source the input, read from offset zero
     * @param options the limits, the region (cut out of the whole image) and the sRGB conversion; the size hint
     * is ignored
     * @return the decoded image
     * @throws IllegalArgumentException if the region does not lie inside the image
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the header is invalid or the canvas is empty
     * @throws MediaException.LimitExceeded if the canvas or the image exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static DecodedImage decode(MediaSource source, ImageDecoderOptions options)
            throws IOException, MediaException, InterruptedException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(options, "options");
        var input = Input.of(source);
        return ImageRegions.decode(options, null, whole -> decodeWhole(input, whole));
    }

    /**
     * Decodes the first frame of a GIF datastream in memory under the {@link ImageDecoderOptions#defaults()}.
     *
     * @param source the input
     * @return the decoded first frame
     * @throws MediaException.Malformed if the datastream is invalid or ends before its header does
     * @throws MediaException.LimitExceeded if the canvas exceeds the default limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     * @see #decode(MemoryMediaSource, ImageDecoderOptions)
     */
    public static DecodedImage decode(MemoryMediaSource source) throws MediaException, InterruptedException {
        return decode(source, ImageDecoderOptions.defaults());
    }

    /**
     * Decodes the first frame of a GIF datastream in memory, as {@link #decode(MediaSource, ImageDecoderOptions)}
     * does.
     *
     * @param source the input
     * @param options the limits, the region and the sRGB conversion choice
     * @return the decoded first frame
     * @throws IllegalArgumentException if the region does not lie inside the image
     * @throws MediaException.Malformed if the datastream is invalid or ends before its header does
     * @throws MediaException.LimitExceeded if the canvas exceeds the limits of {@code options}
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static DecodedImage decode(MemoryMediaSource source, ImageDecoderOptions options)
            throws MediaException, InterruptedException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(options, "options");
        var input = Input.of(source);
        return ImageRegions.<RuntimeException, RuntimeException>decodeInput(options, null,
                whole -> decodeWhole(input, whole));
    }

    /**
     * Decodes the whole first frame of a datastream.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param input the datastream
     * @param options the decoding options; the region is ignored
     * @return the decoded image
     */
    private static <X extends Exception, Y extends Exception> DecodedImage decodeWhole(Input<X, Y, ?> input,
                                                                                     ImageDecoderOptions options)
            throws X, MediaException, Y, InterruptedException {
        try (var _ = ParallelBands.operation()) {
            var limits = options.limits();
            var reader = new GifReader<>(input, limits);
            reader.readHeader();
            var frame = new GifFrame();
            var found = reader.nextFrame(frame, true);
            var width = found ? GifSummary.canvasSide(reader.screenWidth(), frame.left, frame.width)
                    : reader.screenWidth();
            var height = found ? GifSummary.canvasSide(reader.screenHeight(), frame.top, frame.height)
                    : reader.screenHeight();
            if (width <= 0 || height <= 0) {
                throw new MediaException.Malformed("GIF canvas is empty");
            }
            LimitChecks.checkPicture(limits, width, height);
            LimitChecks.checkAllocation(limits, (long) width * height * 4);
            var canvas = new GifCanvas(width, height, true, limits);
            var alpha = !found || !canvas.draw(frame) || frame.transparentIndex >= 0
                    || !frame.covers(width, height);
            var picture = RgbaPicture.of(width, height, width * 4, canvas.picture().pixels(), alpha);
            var icc = reader.iccProfile();
            var aspect = reader.aspectRatio();
            var density = aspect == 0 ? Optional.<PixelDensity>empty()
                    : Optional.of(PixelDensity.ofAspectRatio(64, aspect + 15));
            var image = new DecodedImage(picture, ImageFormat.GIF, Orientation.NORMAL, width, height,
                    Optional.ofNullable(icc), Optional.empty(), Optional.ofNullable(reader.xmp()), rgbProfile(icc),
                    density);
            return options.convertToSrgb() ? ImageOps.toSrgb(image) : image;
        }
    }

    /**
     * Reads the Plain Text Extensions of a GIF datastream under the
     * {@link ImageDecoderOptions#defaults()}.
     *
     * @param source the input, read from offset zero
     * @return the extensions, in datastream order
     * @throws MediaException.Malformed if the header is invalid
     * @throws MediaException.LimitExceeded if the text exceeds the default limits
     * @throws IOException if reading the source fails
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     * @see #readPlainTexts(MediaSource, ImageDecoderOptions)
     */
    public static List<GifPlainText> readPlainTexts(MediaSource source)
            throws IOException, MediaException, InterruptedException {
        return readPlainTexts(source, ImageDecoderOptions.defaults());
    }

    /**
     * Reads the Plain Text Extensions (GIF89a section 25) of a GIF datastream, which the decoder does
     * not draw.
     *
     * <p>Every block is visited, the image data skipped, under the damage rules of the class: the
     * datastream ends at the trailer, at the end of the input or at an unknown byte between blocks,
     * and an extension the input ends inside of is left out, as is one whose header block is not
     * 12 bytes long.
     *
     * @param source the input, read from offset zero
     * @param options the limits, which bound the text kept; the other options are ignored
     * @return the extensions, in datastream order, possibly empty
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the header is invalid
     * @throws MediaException.LimitExceeded if the text exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static List<GifPlainText> readPlainTexts(MediaSource source, ImageDecoderOptions options)
            throws IOException, MediaException, InterruptedException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(options, "options");
        try (var _ = ParallelBands.operation()) {
            return plainTexts(Input.of(source), options);
        }
    }

    /**
     * Reads the Plain Text Extensions of a GIF datastream in memory under the
     * {@link ImageDecoderOptions#defaults()}.
     *
     * @param source the input
     * @return the extensions, in datastream order
     * @throws MediaException.Malformed if the header is invalid
     * @throws MediaException.LimitExceeded if the text exceeds the default limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     * @see #readPlainTexts(MemoryMediaSource, ImageDecoderOptions)
     */
    public static List<GifPlainText> readPlainTexts(MemoryMediaSource source) throws MediaException,
            InterruptedException {
        return readPlainTexts(source, ImageDecoderOptions.defaults());
    }

    /**
     * Reads the Plain Text Extensions of a GIF datastream in memory, as
     * {@link #readPlainTexts(MediaSource, ImageDecoderOptions)} does.
     *
     * @param source the input
     * @param options the limits, which bound the text kept; the other options are ignored
     * @return the extensions, in datastream order, possibly empty
     * @throws MediaException.Malformed if the header is invalid
     * @throws MediaException.LimitExceeded if the text exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static List<GifPlainText> readPlainTexts(MemoryMediaSource source, ImageDecoderOptions options)
            throws MediaException, InterruptedException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(options, "options");
        try (var _ = ParallelBands.operation()) {
            return plainTexts(Input.of(source), options);
        }
    }

    /**
     * Reads the Plain Text Extensions of a GIF datastream of any input.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the input
     * @param options the limits
     * @return the extensions, in datastream order
     */
    private static <X extends Exception, Y extends Exception> List<GifPlainText> plainTexts(Input<X, Y, ?> source,
            ImageDecoderOptions options) throws X, MediaException.Malformed, MediaException.LimitExceeded, Y {
        var reader = new GifReader<>(source, options.limits());
        var texts = new ArrayList<GifPlainText>();
        reader.collectPlainTexts(texts);
        reader.readHeader();
        var frame = new GifFrame();
        while (reader.nextFrame(frame, false)) {
            // the images are skipped
        }
        return List.copyOf(texts);
    }

    /**
     * Parses an embedded ICC profile as the color space of the pixels, which are always RGB.
     *
     * @param icc the profile bytes, or {@code null}
     * @return the profile, or empty when absent, invalid or not of the RGB color space
     */
    private static Optional<ColorProfile> rgbProfile(byte[] icc) {
        if (icc == null) {
            return Optional.empty();
        }
        try {
            var profile = ColorProfile.parse(icc);
            return profile.colorSpace() == ProfileColorSpace.RGB ? Optional.of(profile) : Optional.empty();
        } catch (MediaException exception) {
            return Optional.empty();
        }
    }

    /**
     * Opens a GIF image as an animation under the {@link ImageDecoderOptions#defaults()}.
     *
     * @param source the input, read from offset zero; it must stay open until the reader is closed
     * @return the animation reader
     * @throws MediaException.Malformed if the header is invalid or the canvas is empty
     * @throws MediaException.LimitExceeded if the canvas or the frame count exceeds the default
     * limits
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
     * Opens the images of a GIF datastream as a composited animation.
     *
     * <p>The datastream is scanned once first (image data skipped) to size the canvas and count
     * the frames, so {@link AnimationReader#frameCount()} is exact and the frame count is checked
     * against the limits before anything is decoded; then frames are decoded on demand, keeping
     * memory independent of the number of frames. {@link AnimationReader#loopCount()} returns the
     * stored {@code NETSCAPE2.0}/{@code ANIMEXTS1.0} loop count ({@code 0} meaning forever), or
     * {@code 1} when the datastream has none; each frame's
     * {@link AnimationFrame#durationMillis()} is the stored delay times 10. A still GIF yields a
     * one-frame animation, and so does a datastream without any image (a transparent frame).
     *
     * <p>The returned reader reads {@code source} lazily, so the source must stay open until the
     * reader is closed. It can seek: a seek backwards composites again from the first frame.
     *
     * @param source the input, read from offset zero
     * @param options the limits; the size hint is ignored
     * @return the animation reader
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the header is invalid or the canvas is empty
     * @throws MediaException.LimitExceeded if the canvas or the frame count exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static AnimationReader openAnimation(MediaSource source, ImageDecoderOptions options)
            throws IOException, MediaException, InterruptedException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(options, "options");
        var limits = options.limits();
        var summary = GifSummary.scan(Input.of(source), limits);
        LimitChecks.checkPicture(limits, summary.width(), summary.height());
        LimitChecks.checkAllocation(limits, (long) summary.width() * summary.height() * 4);
        LimitChecks.checkFrames(limits, summary.frames());
        return SeekableAnimationReader.of(() -> {
            var reader = new GifReader<>(Input.of(source), limits);
            reader.readHeader();
            return new GifAnimationReader(reader, summary, limits);
        });
    }
}

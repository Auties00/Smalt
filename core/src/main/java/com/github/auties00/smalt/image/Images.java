package com.github.auties00.smalt.image;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.internal.heif.HeifFile;
import com.github.auties00.smalt.internal.heif.HeifImageCodec;
import com.github.auties00.smalt.internal.io.Input;
import com.github.auties00.smalt.internal.io.ReaderCalls;
import com.github.auties00.smalt.internal.io.ReaderState;
import com.github.auties00.smalt.internal.provider.Artifacts;
import com.github.auties00.smalt.internal.provider.Providers;
import com.github.auties00.smalt.internal.region.ImageRegions;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.io.MemoryMediaSource;
import com.github.auties00.smalt.spi.ImageCodecProvider;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;

/**
 * Decodes an image of any supported format, recognized from its content, and encodes pictures
 * into the supported formats.
 *
 * <p>This is the entry point for callers that do not know what a file is: it recognizes the format
 * with {@link #detect(MediaSource)}, from the leading bytes and, for TIFF and HEIF files, the
 * structure they hold (never trusting a file name or declared mimetype), and dispatches to the
 * {@link ImageCodecProvider} that decodes it.
 * The JPEG, PNG (and APNG), GIF, WebP, BMP, TIFF, ICO and JPEG XL decoders of {@code smalt-image} are such
 * providers, its encoders serve {@link #encode(Picture, ImageFormat, ImageEncoderOptions, MediaSink)}, and its
 * animated WebP, GIF and APNG encoders serve
 * {@link #openAnimationWriter(ImageFormat, int, int, ImageEncoderOptions, MediaSink)}. Formats this module recognizes
 * but no provider handles raise {@link MediaException.Unsupported} naming the format (and the artifact to add, when a
 * Smalt artifact handles it), so a caller can tell "not an image" ({@code format}
 * {@code "unknown image"}) from "an image that is not decodable here" (for example
 * {@code "heic"}).
 */
public final class Images {
    /**
     * Prevents instantiation.
     */
    private Images() {
        throw new AssertionError();
    }

    /**
     * Recognizes the format of an image from its leading bytes.
     *
     * <p>A HEIF file is told apart by the coding of the image it shows,
     * whatever its brands say: this method reads its {@code meta} box (and, for a file that shows its image
     * sequence, its {@code moov} box) and recognizes a file whose primary image, or whose sequence without a
     * primary image, is AV1-coded as {@link ImageFormat#AVIF}, and one coded with HEVC, AVC, JPEG, JPEG 2000 or as
     * uncompressed samples as {@link ImageFormat#HEIC}; when the structure cannot be read within the
     * {@linkplain com.github.auties00.smalt.MediaLimits#DEFAULT default limits}, or the coding is another one,
     * the brands decide as for {@link ImageFormat#detect(byte[], int)}.
     *
     * @param source the input
     * @return the recognized format, or empty when the bytes match no known image format
     * @throws IOException if reading the source fails
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static Optional<ImageFormat> detect(MediaSource source) throws IOException, InterruptedException {
        return detect(Input.of(Objects.requireNonNull(source, "source")));
    }

    /**
     * Recognizes the format of an image in memory, as {@link #detect(MediaSource)} does.
     *
     * @param data the image; not copied, and not modified
     * @return the recognized format, or empty when the bytes match no known image format
     */
    public static Optional<ImageFormat> detect(byte[] data) {
        return detect(Input.of(MediaSource.of(data)));
    }

    /**
     * Recognizes the format of an image of any input.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param input the encoded input, read from its start
     * @return the recognized format, or empty when the bytes match no known image format
     * @throws X if reading the input fails
     * @throws Y if the thread is interrupted while it waits for the input
     */
    private static <X extends Exception, Y extends Exception> Optional<ImageFormat> detect(Input<X, Y, ?> input)
            throws X, Y {
        var header = new byte[ImageFormat.DETECTION_LENGTH];
        var length = input.readAvailable(0, header, 0, header.length);
        var format = ImageFormat.detect(header, length);
        if (format.isPresent() && (format.get() == ImageFormat.HEIC || format.get() == ImageFormat.AVIF)) {
            return Optional.of(heifFamily(input, format.get()));
        }
        return format;
    }

    /**
     * Recognizes a HEIF file by the coding of the image it shows.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param input the file
     * @param brands the format its brands give
     * @return the format of the coding of the image it shows, or {@code brands} when that is unknown or the
     * structure cannot be read
     * @throws X if reading the input fails
     * @throws Y if the thread is interrupted while it waits for the input
     */
    private static <X extends Exception, Y extends Exception> ImageFormat heifFamily(Input<X, Y, ?> input,
                                                                                     ImageFormat brands) throws X, Y {
        try {
            var file = HeifFile.parse(input, MediaLimits.DEFAULT, false);
            var family = HeifImageCodec.formatOf(input, file, MediaLimits.DEFAULT);
            return family == null ? brands : family;
        } catch (MediaException exception) {
            // the decoder the brands name reports the defect when it reads the file
            return brands;
        }
    }

    /**
     * Recognizes the format of an image file from its leading bytes, as
     * {@link #detect(MediaSource)} does.
     *
     * @param file the file, opened for the call and closed before it returns
     * @return the recognized format, or empty when the bytes match no known image format
     * @throws IOException if the file cannot be opened or read
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static Optional<ImageFormat> detect(Path file) throws IOException, InterruptedException {
        try (var source = MediaSource.of(file)) {
            return detect(source);
        }
    }

    /**
     * Returns whether images of a format can be decoded with the artifacts present at run time.
     *
     * @param format the image format to check
     * @return {@code true} when {@link #decode(MediaSource, ImageDecoderOptions)} accepts it
     */
    public static boolean isDecodable(ImageFormat format) {
        return decoder(Objects.requireNonNull(format, "format")) != null;
    }

    /**
     * Returns whether pictures can be encoded into a format with the artifacts present at run
     * time.
     *
     * @param format the image format to check
     * @return {@code true} when {@link #encode(Picture, ImageFormat, ImageEncoderOptions, MediaSink)} accepts it
     * @throws NullPointerException if {@code format} is {@code null}
     */
    public static boolean isEncodable(ImageFormat format) {
        return encoder(Objects.requireNonNull(format, "format")) != null;
    }

    /**
     * Returns whether animations of a format can be encoded with the artifacts present at run
     * time.
     *
     * @param format the image format to check
     * @return {@code true} when {@link #openAnimationWriter(ImageFormat, int, int, ImageEncoderOptions, MediaSink)}
     * accepts it
     * @throws NullPointerException if {@code format} is {@code null}
     */
    public static boolean isAnimationEncodable(ImageFormat format) {
        return animationEncoder(Objects.requireNonNull(format, "format")) != null;
    }

    /**
     * Returns whether multi-page images of a format can be encoded with the artifacts present at
     * run time.
     *
     * @param format the image format to check
     * @return {@code true} when {@link #openPageWriter(ImageFormat, ImageEncoderOptions, MediaSink)} accepts it
     * @throws NullPointerException if {@code format} is {@code null}
     */
    public static boolean isPageEncodable(ImageFormat format) {
        return pageEncoder(Objects.requireNonNull(format, "format")) != null;
    }

    /**
     * Summarizes an image from its headers without decoding its pixels.
     *
     * @param source the input
     * @return the summary
     * @throws NullPointerException       if {@code source} is {@code null}
     * @throws IOException          if reading the source fails
     * @throws MediaException.Malformed   if the headers are corrupt
     * @throws MediaException.Unsupported if the format is unknown or not decodable
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static ImageInfo probe(MediaSource source) throws IOException, MediaException, InterruptedException {
        ParallelBands.checkStop();
        return provider(source).probe(source);
    }

    /**
     * Summarizes an image in memory from its headers without decoding its pixels.
     *
     * @param data the image; not copied, and not modified
     * @return the summary
     * @throws MediaException.Malformed if the headers are corrupt or end early
     * @throws MediaException.Unsupported if the format is unknown or not decodable
     * @throws MediaException.LimitExceeded if the headers exceed the default limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static ImageInfo probe(byte[] data) throws MediaException, InterruptedException {
        ParallelBands.checkStop();
        var source = MediaSource.of(data);
        return decoderOf(format(source)).probe(source);
    }

    /**
     * Summarizes an image file from its headers without decoding its pixels.
     *
     * @param file the file, opened for the call and closed before it returns
     * @return the summary
     * @throws IOException if the file cannot be opened or read
     * @throws MediaException.Malformed if the headers are corrupt
     * @throws MediaException.Unsupported if the format is unknown or not decodable
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static ImageInfo probe(Path file) throws IOException, MediaException, InterruptedException {
        try (var source = MediaSource.of(file)) {
            return probe(source);
        }
    }

    /**
     * Decodes a still image, or the first frame of an animated one, at full size under the default
     * limits.
     *
     * @param source the input
     * @return the decoded image in its format's native picture representation
     * @throws NullPointerException         if {@code source} is {@code null}
     * @throws IOException            if reading the source fails
     * @throws MediaException.Malformed     if the image is corrupt
     * @throws MediaException.Unsupported   if the format is unknown or not decodable
     * @throws MediaException.LimitExceeded if the image exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static DecodedImage decode(MediaSource source) throws IOException, MediaException, InterruptedException {
        return decode(source, ImageDecoderOptions.defaults());
    }

    /**
     * Decodes a still image, or the first frame of an animated one.
     *
     * <p>The {@linkplain ImageDecoderOptions#region() region} of the options is honored whatever the provider of
     * the format: one that does not decode regions itself decodes the whole image, which is then cropped.
     *
     * @param source the input
     * @param options the limits, the reduced-size hint, the region and the other decoding settings
     * @return the decoded image in its format's native picture representation
     * @throws NullPointerException if an argument is {@code null}
     * @throws IllegalArgumentException if the region does not lie inside the image
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the image is corrupt
     * @throws MediaException.Unsupported if the format is unknown or not decodable
     * @throws MediaException.LimitExceeded if the image exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static DecodedImage decode(MediaSource source, ImageDecoderOptions options) throws IOException,
            MediaException, InterruptedException {
        Objects.requireNonNull(options, "options");
        ParallelBands.checkStop();
        var format = format(source);
        return decode(decoderOf(format), format, source, options);
    }

    /**
     * Decodes a still image in memory, or the first frame of an animated one, at full size under the default
     * limits.
     *
     * @param data the image; not copied, and not modified
     * @return the decoded image in its format's native picture representation
     * @throws MediaException.Malformed if the image is corrupt or ends early
     * @throws MediaException.Unsupported if the format is unknown or not decodable
     * @throws MediaException.LimitExceeded if the image exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static DecodedImage decode(byte[] data) throws MediaException, InterruptedException {
        return decode(data, ImageDecoderOptions.defaults());
    }

    /**
     * Decodes a still image in memory, or the first frame of an animated one, as
     * {@link #decode(MediaSource, ImageDecoderOptions)} does, except that the
     * {@linkplain ImageDecoderOptions#dataReferences() data references} of the options are never resolved: an image
     * stored in another file is {@link MediaException.Unsupported}.
     *
     * @param data the image; not copied, and not modified
     * @param options the limits, the reduced-size hint, the region and the other decoding settings
     * @return the decoded image in its format's native picture representation
     * @throws IllegalArgumentException if the region does not lie inside the image
     * @throws MediaException.Malformed if the image is corrupt or ends early
     * @throws MediaException.Unsupported if the format is unknown or not decodable
     * @throws MediaException.LimitExceeded if the image exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static DecodedImage decode(byte[] data, ImageDecoderOptions options)
            throws MediaException, InterruptedException {
        Objects.requireNonNull(options, "options");
        ParallelBands.checkStop();
        var source = MediaSource.of(data);
        var format = format(source);
        var provider = decoderOf(format);
        if (options.region().isEmpty() || provider.decodesRegions(format)) {
            return provider.decode(source, options);
        }
        return ImageRegions.<RuntimeException, RuntimeException>decodeInput(options, () -> provider.probe(source),
                whole -> provider.decode(source, whole));
    }

    /**
     * Decodes a still image file, or the first frame of an animated one, at full size under the
     * default limits.
     *
     * @param file the file, opened for the call and closed before it returns
     * @return the decoded image in its format's native picture representation
     * @throws IOException if the file cannot be opened or read
     * @throws MediaException.Malformed if the image is corrupt
     * @throws MediaException.Unsupported if the format is unknown or not decodable
     * @throws MediaException.LimitExceeded if the image exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static DecodedImage decode(Path file) throws IOException, MediaException, InterruptedException {
        return decode(file, ImageDecoderOptions.defaults());
    }

    /**
     * Decodes a still image file, or the first frame of an animated one.
     *
     * @param file the file, opened for the call and closed before it returns
     * @param options the limits, the reduced-size hint, the region and the other decoding settings
     * @return the decoded image in its format's native picture representation
     * @throws IllegalArgumentException if the region does not lie inside the image
     * @throws IOException if the file cannot be opened or read
     * @throws MediaException.Malformed if the image is corrupt
     * @throws MediaException.Unsupported if the format is unknown or not decodable
     * @throws MediaException.LimitExceeded if the image exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static DecodedImage decode(Path file, ImageDecoderOptions options) throws IOException, MediaException,
            InterruptedException {
        Objects.requireNonNull(options, "options");
        try (var source = MediaSource.of(file)) {
            return decode(source, options);
        }
    }

    /**
     * Opens an image as an animation under the default limits.
     *
     * @param source the input
     * @return the reader, which the caller closes
     * @throws NullPointerException         if {@code source} is {@code null}
     * @throws MediaException.Malformed     if the image is corrupt
     * @throws MediaException.Unsupported   if the format is unknown or not decodable
     * @throws MediaException.LimitExceeded if the image exceeds the limits
     * @throws IOException            if reading the source fails
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     * @see #openAnimation(MediaSource, ImageDecoderOptions)
     */
    public static AnimationReader openAnimation(MediaSource source) throws IOException, MediaException,
            InterruptedException {
        return openAnimation(source, ImageDecoderOptions.defaults());
    }

    /**
     * Opens an image as an animation.
     *
     * <p>GIF, APNG, ANI and animated WebP files yield their frames; every other decodable image yields a
     * single frame, shown for zero microseconds and played once, so callers that build animations
     * can accept still images too. Frames are {@link RgbaPicture}s, except that the AVIF and HEIC
     * readers return {@link Rgba16Picture}s for sources deeper than 8 bits under
     * {@link ImageDecoderOptions#highBitDepth()}.
     *
     * @param source  the input
     * @param options the limits and the bit depth choice; the reduced-size hint and the region are ignored
     * @return the reader, which the caller closes
     * @throws NullPointerException         if an argument is {@code null}
     * @throws IOException            if reading the source fails
     * @throws MediaException.Malformed     if the image is corrupt
     * @throws MediaException.Unsupported   if the format is unknown or not decodable
     * @throws MediaException.LimitExceeded if the image exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static AnimationReader openAnimation(MediaSource source, ImageDecoderOptions options) throws IOException,
            MediaException, InterruptedException {
        Objects.requireNonNull(options, "options");
        ParallelBands.checkStop();
        var full = options.toBuilder().fullSize().wholeImage().build();
        var provider = provider(source);
        var animation = provider.openAnimation(source, full);
        if (animation.isPresent()) {
            return animation.get();
        }
        return new StillAnimationReader(ImageOps.toRgba(provider.decode(source, full).picture()));
    }

    /**
     * Opens the pages of an image under the default limits.
     *
     * @param source the input
     * @return the reader, which the caller closes
     * @throws NullPointerException         if {@code source} is {@code null}
     * @throws MediaException.Malformed     if the image is corrupt
     * @throws MediaException.Unsupported   if the format is unknown or not decodable
     * @throws MediaException.LimitExceeded if the page count exceeds the limits
     * @throws IOException            if reading the source fails
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     * @see #openPages(MediaSource, ImageDecoderOptions)
     */
    public static PageReader openPages(MediaSource source) throws IOException, MediaException, InterruptedException {
        return openPages(source, ImageDecoderOptions.defaults());
    }

    /**
     * Opens the pages of an image, the independent images a multi-image file holds.
     *
     * <p>A multi-page TIFF yields one page per image file directory of its main chain, and an icon
     * or cursor one page per entry. A HEIF file (HEIC or AVIF) yields one page per master image, the
     * image {@link #decode(MediaSource, ImageDecoderOptions)} returns first, each page decoded by the
     * artifact that implements its coding, and reports its stereo pairs, bursts and other entity groups
     * through {@link PageReader#groups()}. Every other decodable image, an animated one included, yields
     * a single page holding what {@link #decode(MediaSource, ImageDecoderOptions)} returns (the
     * first frame of an animation, whose frames {@link #openAnimation(MediaSource,
     * ImageDecoderOptions)} reads).
     *
     * <p>The {@linkplain ImageDecoderOptions#region() region} of the options applies to every page, and a page
     * that it does not lie inside raises {@link IllegalArgumentException} when it is read. When the provider of
     * the format does not decode regions itself, every page is decoded whole at full size and then cropped.
     *
     * @param source the input
     * @param options the limits, the reduced-size hint, the region and the bit depth choice, applied to every
     * page
     * @return the reader, which the caller closes
     * @throws NullPointerException         if an argument is {@code null}
     * @throws IOException            if reading the source fails
     * @throws MediaException.Malformed     if the image is corrupt
     * @throws MediaException.Unsupported   if the format is unknown or not decodable
     * @throws MediaException.LimitExceeded if the page count exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static PageReader openPages(MediaSource source, ImageDecoderOptions options) throws IOException,
            MediaException, InterruptedException {
        Objects.requireNonNull(options, "options");
        ParallelBands.checkStop();
        var format = format(source);
        var provider = decoderOf(format);
        var region = options.region();
        if (region.isPresent() && !provider.decodesRegions(format)) {
            var whole = options.toBuilder().fullSize().wholeImage().build();
            var pages = provider.openPages(source, whole);
            if (pages.isPresent()) {
                return ImageRegions.cropPages(pages.get(), region.get());
            }
        } else {
            var pages = provider.openPages(source, options);
            if (pages.isPresent()) {
                return pages.get();
            }
        }
        return new SinglePageReader(provider, format, source, options);
    }

    /**
     * Encodes a picture into a format at the format's default settings.
     *
     * @param picture the pixels to encode
     * @param format  the format to produce
     * @return the complete encoded image
     * @throws NullPointerException       if an argument is {@code null}
     * @throws MediaException.Unsupported if the format is not encodable
     * @throws MediaException.LimitExceeded if the picture exceeds the default limits of the format's encoder
     * @throws MediaException.CapacityExceeded if the picture or the file exceeds what the format stores
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] encode(Picture picture, ImageFormat format)
            throws MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
            InterruptedException {
        try {
            return encode(picture, format, ImageEncoderOptions.defaults());
        } catch (MediaException.Malformed exception) {
            throw new AssertionError("the default options carry no color profile", exception);
        }
    }

    /**
     * Encodes a picture into a format.
     *
     * <p>The metadata of the options is recorded as
     * {@link #encode(Picture, ImageFormat, ImageEncoderOptions, MediaSink)} describes.
     *
     * @param picture the pixels to encode
     * @param format  the format to produce
     * @param options the lossless flag, the quality and the metadata
     * @return the complete encoded image
     * @throws NullPointerException       if an argument is {@code null}
     * @throws IllegalArgumentException   if the color profile does not describe the picture, or the
     *                                    EXIF block exceeds what the format stores
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.Unsupported if the format is not encodable, or cannot honor the
     *                                    options (a lossless picture with more bits per sample than
     *                                    the format holds, unless its samples are exactly those of an
     *                                    8-bit picture)
     * @throws MediaException.LimitExceeded if the picture exceeds the default limits of the format's encoder
     * @throws MediaException.CapacityExceeded if the picture or the file exceeds what the format stores
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] encode(Picture picture, ImageFormat format, ImageEncoderOptions options)
            throws MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(picture, "picture");
        Objects.requireNonNull(format, "format");
        Objects.requireNonNull(options, "options");
        var provider = encoder(format);
        if (provider == null) {
            throw Artifacts.missingProvider(format, "encodable", Artifacts.imageEncoderOf(format));
        }
        return provider.encode(picture, format, options);
    }

    /**
     * Encodes a picture into a format and writes it to a sink, from the sink's position.
     *
     * <p>A JPEG encoding of a picture with alpha drops the alpha; a PNG ignores the quality; a
     * WebP and a JPEG code the picture losslessly when {@link ImageEncoderOptions#isLossless()} and
     * lossily otherwise. The file records the color profile, EXIF block, XMP packet and orientation of
     * the options where the format has a place for them, as {@link ImageEncoderOptions} describes; a
     * format that cannot record the profile holds the pixels converted to sRGB, and a format that
     * records no orientation holds the picture turned upright.
     *
     * @apiNote {@link ImageEncoderOptions.Builder#metadataOf(DecodedImage)} carries the metadata of a
     * decoded image over to its encoding.
     * @param picture the pixels to encode
     * @param format  the format to produce
     * @param options the lossless flag, the quality and the metadata
     * @param sink    the output; not closed
     * @throws NullPointerException       if an argument is {@code null}
     * @throws IllegalArgumentException   if the color profile does not describe the picture, or the
     *                                    EXIF block exceeds what the format stores (65527 bytes in
     *                                    JPEG)
     * @throws IOException          if writing the sink fails
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.Unsupported if the format is not encodable, or cannot honor the
     *                                    options (a lossless picture with more bits per sample than
     *                                    the format holds, unless its samples are exactly those of an
     *                                    8-bit picture)
     * @throws MediaException.LimitExceeded if the picture exceeds the default limits of the format's encoder
     * @throws MediaException.CapacityExceeded if the picture or the file exceeds what the format stores
     * @throws InterruptedException if the thread is interrupted
     */
    public static void encode(Picture picture, ImageFormat format, ImageEncoderOptions options, MediaSink sink)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(picture, "picture");
        Objects.requireNonNull(format, "format");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(sink, "sink");
        var provider = encoder(format);
        if (provider == null) {
            throw Artifacts.missingProvider(format, "encodable", Artifacts.imageEncoderOf(format));
        }
        provider.encode(picture, format, options, sink);
    }

    /**
     * Opens a writer that encodes an animation of a format into a sink at the format's default
     * settings, looping forever.
     *
     * @param format the format to produce
     * @param width  the canvas width, positive
     * @param height the canvas height, positive
     * @param sink   the output, written from its position; not closed
     * @return the writer, which the caller finishes and closes
     * @throws NullPointerException         if an argument is {@code null}
     * @throws IllegalArgumentException     if a dimension is not positive
     * @throws MediaException.Unsupported   if animations of the format are not encodable
     * @throws MediaException.LimitExceeded if the canvas exceeds the default limits of the format's encoder
     * @throws MediaException.CapacityExceeded if a dimension exceeds what the format stores
     * @see #openAnimationWriter(ImageFormat, int, int, ImageEncoderOptions, MediaSink)
     */
    public static AnimationWriter openAnimationWriter(ImageFormat format, int width, int height, MediaSink sink)
            throws MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded {
        try {
            return openAnimationWriter(format, width, height, ImageEncoderOptions.defaults(), sink);
        } catch (MediaException.Malformed exception) {
            throw new AssertionError("the default options carry no color profile", exception);
        }
    }

    /**
     * Opens a writer that encodes an animation of a format into a sink.
     *
     * <p>Frames are written with {@link AnimationWriter#write(RgbaPicture, long)} and the file is
     * completed with {@link AnimationWriter#finish()}. A WebP animation codes its frames
     * losslessly when {@link ImageEncoderOptions#isLossless()} and lossily otherwise; a GIF
     * animation quantizes its frames to palettes whose size follows the quality, and a PNG
     * animation (APNG) is always lossless. Every format loops
     * {@link ImageEncoderOptions#loopCount()} times, except an animated cursor (ANI), which always
     * loops forever and rejects any other loop count. The frames are in the options' color profile,
     * which an APNG, WebP, GIF, AVIF or JPEG XL animation records and an ANI animation converts each frame to
     * sRGB from; the EXIF block and XMP packet are recorded as
     * {@link #encode(Picture, ImageFormat, ImageEncoderOptions, MediaSink)} records them, and an
     * orientation other than {@link Orientation#NORMAL} is accepted only by the formats that record it.
     *
     * @param format  the format to produce
     * @param width   the canvas width, positive
     * @param height  the canvas height, positive
     * @param options the lossless flag, the quality, the loop count and the metadata
     * @param sink    the output, written from its position; not closed
     * @return the writer, which the caller finishes and closes
     * @throws NullPointerException         if an argument is {@code null}
     * @throws IllegalArgumentException     if a dimension is not positive, the loop count
     *                                      exceeds what the format stores or the color profile is
     *                                      neither RGB nor gray
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.Unsupported   if animations of the format are not encodable, or the
     *                                      format cannot honor the options (an orientation a GIF or
     *                                      ANI animation cannot record)
     * @throws MediaException.LimitExceeded if the canvas exceeds the default limits of the format's encoder
     * @throws MediaException.CapacityExceeded if a dimension exceeds what the format stores
     */
    public static AnimationWriter openAnimationWriter(ImageFormat format, int width, int height,
                                                      ImageEncoderOptions options, MediaSink sink)
            throws MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded {
        Objects.requireNonNull(format, "format");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(sink, "sink");
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("invalid canvas size " + width + "x" + height);
        }
        var provider = animationEncoder(format);
        if (provider == null) {
            throw Artifacts.missingProvider(format, "encodable as an animation",
                    Artifacts.imageAnimationEncoderOf(format));
        }
        return provider.openAnimationWriter(format, width, height, options, sink);
    }

    /**
     * Opens a writer that encodes the pages of a multi-image file of a format into a sink at the
     * format's default settings.
     *
     * @param format the format to produce
     * @param sink the output, written from its position; not closed
     * @return the writer, which the caller finishes and closes
     * @throws NullPointerException if an argument is {@code null}
     * @throws MediaException.Unsupported if multi-page images of the format are not encodable
     * @see #openPageWriter(ImageFormat, ImageEncoderOptions, MediaSink)
     */
    public static PageWriter openPageWriter(ImageFormat format, MediaSink sink) throws MediaException.Unsupported {
        return openPageWriter(format, ImageEncoderOptions.defaults(), sink);
    }

    /**
     * Opens a writer that encodes the pages of a multi-image file of a format into a sink.
     *
     * <p>Pages are written with {@link PageWriter#write(Picture)} and the file is completed with
     * {@link PageWriter#finish()}; {@link #openPages(MediaSource, ImageDecoderOptions)} reads them
     * back in order. A TIFF holds one page per picture, losslessly, with the page metadata of
     * {@link PageWriter#write(DecodedImage)}; an icon holds one entry per picture, a picture larger
     * than 256 pixels on a side being scaled into a 256-pixel square entry. The quality and the
     * lossless flag apply as {@link #encode(Picture, ImageFormat, ImageEncoderOptions, MediaSink)}
     * applies them to each page, and so does the metadata of the options to every page written with
     * {@link PageWriter#write(Picture)}.
     *
     * @param format the format to produce
     * @param options the lossless flag, the quality and the metadata of the pictures
     * @param sink the output, written from its position; not closed
     * @return the writer, which the caller finishes and closes
     * @throws NullPointerException if an argument is {@code null}
     * @throws MediaException.Unsupported if multi-page images of the format are not encodable
     */
    public static PageWriter openPageWriter(ImageFormat format, ImageEncoderOptions options, MediaSink sink)
            throws MediaException.Unsupported {
        Objects.requireNonNull(format, "format");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(sink, "sink");
        var provider = pageEncoder(format);
        if (provider == null) {
            throw Artifacts.missingProvider(format, "encodable with several pages",
                    Artifacts.imagePageEncoderOf(format));
        }
        return provider.openPageWriter(format, options, sink);
    }

    /**
     * Recognizes the format of an image and finds the provider that decodes it.
     *
     * @param source the input
     * @return the first provider whose {@link ImageCodecProvider#decodes(ImageFormat)} accepts the
     *         recognized format
     * @throws IOException if reading the source fails
     * @throws MediaException.Unsupported.Feature if the bytes match no known image format
     * @throws MediaException.Unsupported.MissingProvider if no provider decodes the recognized format
     * @throws InterruptedException if the thread is interrupted
     */
    private static ImageCodecProvider provider(MediaSource source) throws IOException,
            MediaException.Unsupported.Feature, MediaException.Unsupported.MissingProvider, InterruptedException {
        return decoderOf(format(source));
    }

    /**
     * Recognizes the format of an image.
     *
     * @param source the input
     * @return the format
     * @throws IOException if reading the source fails
     * @throws MediaException.Unsupported.Feature if the bytes match no known image format
     * @throws InterruptedException if the thread is interrupted
     */
    private static ImageFormat format(MediaSource source) throws IOException, MediaException.Unsupported.Feature,
            InterruptedException {
        return detect(source).orElseThrow(Images::unknown);
    }

    /**
     * Recognizes the format of an image in memory.
     *
     * @param source the input
     * @return the format
     * @throws MediaException.Unsupported.Feature if the bytes match no known image format
     */
    private static ImageFormat format(MemoryMediaSource source) throws MediaException.Unsupported.Feature {
        return detect(Input.of(source)).orElseThrow(Images::unknown);
    }

    /**
     * {@return the failure of an input that is no recognized image}
     */
    private static MediaException.Unsupported.Feature unknown() {
        return new MediaException.Unsupported.Feature("unknown image", "the input is not a recognized image format");
    }

    /**
     * Finds the provider that decodes a recognized format.
     *
     * @param format the recognized format
     * @return the first provider whose {@link ImageCodecProvider#decodes(ImageFormat)} accepts {@code format}
     * @throws MediaException.Unsupported.MissingProvider if no provider decodes the format
     */
    private static ImageCodecProvider decoderOf(ImageFormat format) throws MediaException.Unsupported.MissingProvider {
        var provider = decoder(format);
        if (provider == null) {
            throw Artifacts.missingProvider(format, "decodable", Artifacts.imageDecoderOf(format));
        }
        return provider;
    }

    /**
     * Decodes an image with a provider, cropping its result to the region of the options when the provider does not
     * decode regions itself.
     *
     * @param provider the provider that decodes the format
     * @param format the recognized format
     * @param source the input
     * @param options the decoding options
     * @return the decoded image
     */
    private static DecodedImage decode(ImageCodecProvider provider, ImageFormat format, MediaSource source,
                                       ImageDecoderOptions options) throws IOException, MediaException,
            InterruptedException {
        if (options.region().isEmpty() || provider.decodesRegions(format)) {
            return provider.decode(source, options);
        }
        return ImageRegions.decode(options, () -> provider.probe(source), whole -> provider.decode(source, whole));
    }

    /**
     * Finds the provider that decodes a format.
     *
     * @param format the format to decode
     * @return the first provider whose {@link ImageCodecProvider#decodes(ImageFormat)} accepts {@code format}, or
     * {@code null}
     */
    private static ImageCodecProvider decoder(ImageFormat format) {
        for (var provider : Providers.image()) {
            if (provider.decodes(format)) {
                return provider;
            }
        }
        return null;
    }

    /**
     * Finds the provider that encodes a format.
     *
     * @param format the format to encode
     * @return the first provider whose {@link ImageCodecProvider#encodes(ImageFormat)} accepts {@code format}, or
     * {@code null}
     */
    private static ImageCodecProvider encoder(ImageFormat format) {
        for (var provider : Providers.image()) {
            if (provider.encodes(format)) {
                return provider;
            }
        }
        return null;
    }

    /**
     * Finds the provider that encodes animations of a format.
     *
     * @param format the format to encode animations in
     * @return the first provider whose {@link ImageCodecProvider#encodesAnimation(ImageFormat)} accepts {@code format},
     * or {@code null}
     */
    private static ImageCodecProvider animationEncoder(ImageFormat format) {
        for (var provider : Providers.image()) {
            if (provider.encodesAnimation(format)) {
                return provider;
            }
        }
        return null;
    }

    /**
     * Finds the provider that encodes multi-page images of a format.
     *
     * @param format the format to encode pages in
     * @return the first provider whose {@link ImageCodecProvider#encodesPages(ImageFormat)} accepts {@code format},
     * or {@code null}
     */
    private static ImageCodecProvider pageEncoder(ImageFormat format) {
        for (var provider : Providers.image()) {
            if (provider.encodesPages(format)) {
                return provider;
            }
        }
        return null;
    }

    /**
     * Presents an image of a single-image format as a one-page reader.
     */
    private static final class SinglePageReader implements PageReader {
        private final ReaderCalls<ReaderState.None> calls = new ReaderCalls<>(ReaderState.None::new);

        /**
         * The provider decoding the image.
         */
        private final ImageCodecProvider provider;

        /**
         * The recognized format.
         */
        private final ImageFormat format;

        /**
         * The input.
         */
        private final MediaSource source;

        /**
         * The decoding options.
         */
        private final ImageDecoderOptions options;

        /**
         * Constructs the reader.
         *
         * @param provider the provider decoding the image
         * @param format the recognized format
         * @param source the input
         * @param options the decoding options
         */
        private SinglePageReader(ImageCodecProvider provider, ImageFormat format, MediaSource source,
                                 ImageDecoderOptions options) {
            this.provider = provider;
            this.format = format;
            this.source = source;
            this.options = options;
        }

        @Override
        public int pageCount() {
            return 1;
        }

        @Override
        public ImageInfo probe(int index) throws IOException, MediaException, InterruptedException {
            return calls.call(() -> probePage(index));
        }

        private ImageInfo probePage(int index) throws IOException, MediaException, InterruptedException {
            Objects.checkIndex(index, 1);
            var info = provider.probe(source);
            return new ImageInfo(info.format(), info.width(), info.height(), info.hasAlpha(), false, 1,
                    info.orientation());
        }

        @Override
        public DecodedImage read(int index) throws IOException, MediaException, InterruptedException {
            return calls.call(() -> readPage(index));
        }

        private DecodedImage readPage(int index) throws IOException, MediaException, InterruptedException {
            Objects.checkIndex(index, 1);
            return decode(provider, format, source, options);
        }
    }

    /**
     * Presents a still picture as a one-frame animation.
     */
    private static final class StillAnimationReader implements AnimationReader {
        /**
         * The only frame.
         */
        private final RgbaPicture frame;

        /**
         * Whether {@link #read()} already returned the frame.
         */
        private boolean consumed;

        /**
         * Constructs the reader.
         *
         * @param frame the only frame
         */
        private StillAnimationReader(RgbaPicture frame) {
            this.frame = frame;
        }

        @Override
        public int width() {
            return frame.width();
        }

        @Override
        public int height() {
            return frame.height();
        }

        @Override
        public int loopCount() {
            return 1;
        }

        @Override
        public int frameCount() {
            return 1;
        }

        @Override
        public AnimationFrame read() {
            if (consumed) {
                return null;
            }
            consumed = true;
            return new AnimationFrame(frame, 0, 0);
        }

        /**
         * {@inheritDoc}
         *
         * @return {@code true}
         */
        @Override
        public boolean isSeekable() {
            return true;
        }

        /**
         * {@inheritDoc}
         *
         * <p>The frame is shown for zero microseconds from time zero, so a time before zero selects
         * it and any other time is past the end.
         */
        @Override
        public void seek(long micros) {
            consumed = micros >= 0;
        }
    }
}

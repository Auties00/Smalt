package com.github.auties00.smalt.spi;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.AnimationReader;
import com.github.auties00.smalt.image.AnimationWriter;
import com.github.auties00.smalt.image.DecodedImage;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.ImageEncoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.ImageInfo;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.PageReader;
import com.github.auties00.smalt.image.PageWriter;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.internal.io.SourceBytes;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.io.MemoryMediaSource;

import java.io.IOException;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceLoader;

/**
 * Decodes and encodes the images of one or more formats on behalf of {@link Images}.
 *
 * <p>{@link Images} recognizes the format of its input from the content, with
 * {@link Images#detect(MediaSource)}, and hands the input to the first provider whose
 * {@link #decodes(ImageFormat)} accepts that format; it hands a picture to encode to the first
 * provider whose {@link #encodes(ImageFormat)} accepts the requested format. A format no provider
 * accepts raises {@link MediaException.Unsupported}. Providers are found once, the first time
 * {@link Images} needs them, with {@link ServiceLoader} through the class loader that defined this
 * interface: a named module declares one with {@code provides} in its module declaration, a jar
 * on the class path with a {@code META-INF/services} entry named after this interface. The order
 * in which providers of the same format are consulted is unspecified, so providers should not
 * claim the same format.
 *
 * <p>Every decoding method receives the whole input, positioned at its first byte, and reads it
 * with the positional reads of {@link MediaSource}. The summary and the decode exist in two forms: over
 * a {@link MemoryMediaSource}, for the {@code byte[]} methods of {@link Images}, which never declare
 * {@link IOException}, and over any {@link MediaSource}, which by default reads the whole input into memory
 * and calls the first form. An input in memory that ends before its structure says it does is
 * {@link MediaException.Malformed}.
 *
 * <p>Every method that decodes or encodes declares {@link InterruptedException}, the forms in memory included: a
 * decode or an encode checks the interrupt status of its thread when it starts and at every unit of work inside it
 * (a row, a tile, a band, a frame), stops its worker threads at their next unit, waits for them and throws with the
 * interrupt status clear, so nothing it started still runs when it returns. An interrupted method returns nothing
 * and leaves its input unchanged; an interrupt that arrives after its last check lets it complete with the interrupt
 * status still set. The animation and page readers a provider opens reach the caller as they are: an interrupted call
 * of one must leave it as it was ({@link AnimationReader}, {@link PageReader}), and the source can be read again.
 *
 * @implSpec Implementations must be thread-safe, since one instance serves every caller of the
 * JVM, and must have a public no-argument constructor that does no work: every provider is
 * instantiated when the providers are first looked up, whatever format the caller uses. A
 * provider overrides the decoding methods ({@link #decodes(ImageFormat)},
 * {@link #probe(MemoryMediaSource)}, {@link #decode(MemoryMediaSource, ImageDecoderOptions)}, optionally
 * {@link #probe(MediaSource)} and {@link #decode(MediaSource, ImageDecoderOptions)} to read a source
 * without holding all of it, and optionally
 * {@link #openAnimation(MediaSource, ImageDecoderOptions)} and
 * {@link #openPages(MediaSource, ImageDecoderOptions)}), the encoding pair
 * ({@link #encodes(ImageFormat)} and {@link #encode(Picture, ImageFormat, ImageEncoderOptions)}, optionally
 * {@link #encode(Picture, ImageFormat, ImageEncoderOptions, MediaSink)} to write an image without holding all of
 * it), the animation encoding
 * pair ({@link #encodesAnimation(ImageFormat)} and
 * {@link #openAnimationWriter(ImageFormat, int, int, ImageEncoderOptions, MediaSink)}), the page
 * encoding pair ({@link #encodesPages(ImageFormat)} and
 * {@link #openPageWriter(ImageFormat, ImageEncoderOptions, MediaSink)}), or any combination of
 * them. Implementations must check the interrupt status at the start of every method that declares
 * {@link InterruptedException} and at every unit of work, and have no thread of theirs running for the call when
 * they throw it.
 */
public interface ImageCodecProvider {
    /**
     * Returns whether this provider decodes images of a format.
     *
     * @implSpec The default implementation returns {@code false}.
     *
     * @param format the format recognized from the content of the input
     * @return {@code true} when both forms of {@code probe} and {@code decode} accept inputs of {@code format}
     */
    default boolean decodes(ImageFormat format) {
        return false;
    }

    /**
     * Summarizes an image in memory from its headers without decoding its pixels.
     *
     * @implSpec The default implementation throws {@link UnsupportedOperationException}; a
     * provider whose {@link #decodes(ImageFormat)} accepts a format overrides it.
     *
     * @param source the input, of a format {@link #decodes(ImageFormat)} accepts
     * @return the summary
     * @throws MediaException.Malformed if the headers are corrupt or end early
     * @throws MediaException.Unsupported if the image uses a feature the decoder lacks
     * @throws MediaException.LimitExceeded if the headers exceed the default limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    default ImageInfo probe(MemoryMediaSource source) throws MediaException, InterruptedException {
        throw new UnsupportedOperationException(getClass().getName() + " decodes no format");
    }

    /**
     * Summarizes an image from its headers without decoding its pixels.
     *
     * @implSpec The default implementation calls {@link #probe(MemoryMediaSource)} with a source in memory as it
     * is, and with the whole of any other source read into memory within the
     * {@linkplain MediaLimits#DEFAULT default limits} otherwise; a provider that reads only the headers overrides
     * it.
     *
     * @param source the input, of a format {@link #decodes(ImageFormat)} accepts
     * @return the summary
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the headers are corrupt
     * @throws MediaException.Unsupported if the image uses a feature the decoder lacks
     * @throws MediaException.LimitExceeded if the input exceeds the default limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    default ImageInfo probe(MediaSource source) throws IOException, MediaException, InterruptedException {
        if (source instanceof MemoryMediaSource memory) {
            return probe(memory);
        }
        return probe(MediaSource.of(SourceBytes.readAll(source, MediaLimits.DEFAULT, false)));
    }

    /**
     * Decodes a still image in memory, or the first frame of an animated one.
     *
     * <p>Implementations must not call the {@link ImageDecoderOptions#dataReferences() data reference resolver} of
     * the options, whose reads may fail and wait: an image stored in a file a data reference names is
     * {@link MediaException.Unsupported}.
     *
     * @implSpec The default implementation throws {@link UnsupportedOperationException}; a
     * provider whose {@link #decodes(ImageFormat)} accepts a format overrides it.
     *
     * @param source the input, of a format {@link #decodes(ImageFormat)} accepts
     * @param options the limits and the reduced-size hint
     * @return the decoded image in its format's native picture representation
     * @throws MediaException.Malformed if the image is corrupt or ends early
     * @throws MediaException.Unsupported if the image uses a feature the decoder lacks
     * @throws MediaException.LimitExceeded if the image exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    default DecodedImage decode(MemoryMediaSource source, ImageDecoderOptions options) throws MediaException,
            InterruptedException {
        throw new UnsupportedOperationException(getClass().getName() + " decodes no format");
    }

    /**
     * Decodes a still image, or the first frame of an animated one.
     *
     * @implSpec The default implementation calls {@link #decode(MemoryMediaSource, ImageDecoderOptions)} with a
     * source in memory as it is, and with the whole of any other source read into memory within the limits of
     * {@code options} otherwise; a provider that reads a source without holding all of it overrides it.
     *
     * @param source the input, of a format {@link #decodes(ImageFormat)} accepts
     * @param options the limits and the reduced-size hint
     * @return the decoded image in its format's native picture representation
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the image is corrupt
     * @throws MediaException.Unsupported if the image uses a feature the decoder lacks
     * @throws MediaException.LimitExceeded if the image exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    default DecodedImage decode(MediaSource source, ImageDecoderOptions options) throws IOException, MediaException,
            InterruptedException {
        if (source instanceof MemoryMediaSource memory) {
            return decode(memory, options);
        }
        return decode(MediaSource.of(SourceBytes.readAll(source, options.limits(), true)), options);
    }

    /**
     * Returns whether this provider honors {@link ImageDecoderOptions#region()} for a format, in
     * both forms of {@code decode} and in the pages of
     * {@link #openPages(MediaSource, ImageDecoderOptions)}.
     *
     * <p>When it does not, {@link Images} passes these methods the options without a region and crops what they
     * return, as {@link ImageDecoderOptions#region()} specifies. When it does, they receive the options as given
     * and must return the decoded region.
     *
     * @implSpec The default implementation returns {@code false}.
     *
     * @param format the format, one {@link #decodes(ImageFormat)} accepts
     * @return whether the decoding methods honor the region
     */
    default boolean decodesRegions(ImageFormat format) {
        return false;
    }

    /**
     * Opens an image as an animation, when its format has an animated form.
     *
     * <p>A format that can hold an animation opens every image of it, a still one included, as an
     * {@link AnimationReader} that yields its frames. A format that never animates returns an empty
     * {@link Optional}, and {@link Images#openAnimation(MediaSource, ImageDecoderOptions)} then
     * presents the picture of {@link #decode(MediaSource, ImageDecoderOptions)} as a single frame.
     *
     * @implSpec The default implementation returns an empty {@link Optional}.
     *
     * @param source the input, of a format {@link #decodes(ImageFormat)} accepts
     * @param options the limits; the reduced-size hint is ignored
     * @return the reader, which the caller closes, or an empty {@link Optional} when the format
     * has no animated form
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the image is corrupt
     * @throws MediaException.Unsupported if the image uses a feature the decoder lacks
     * @throws MediaException.LimitExceeded if the image exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    default Optional<AnimationReader> openAnimation(MediaSource source, ImageDecoderOptions options)
            throws IOException, MediaException, InterruptedException {
        return Optional.empty();
    }

    /**
     * Opens the pages of an image, when its format can hold several independent images.
     *
     * <p>A format that can hold several images (the directories of a TIFF, the entries of an icon, the master
     * images of a HEIF file) opens every image of it, a single-image one included, as a {@link PageReader}. A
     * format that holds one image returns an empty {@link Optional}, and
     * {@link Images#openPages(MediaSource, ImageDecoderOptions)} then presents the image of
     * {@link #decode(MediaSource, ImageDecoderOptions)} as a single page.
     *
     * @implSpec The default implementation returns an empty {@link Optional}.
     *
     * @param source the input, of a format {@link #decodes(ImageFormat)} accepts
     * @param options the limits, the reduced-size hint and the bit depth choice, applied to every
     * page
     * @return the reader, which the caller closes, or an empty {@link Optional} when the format
     * holds a single image
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the image is corrupt
     * @throws MediaException.Unsupported if the image uses a feature the decoder lacks
     * @throws MediaException.LimitExceeded if the page count exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    default Optional<PageReader> openPages(MediaSource source, ImageDecoderOptions options) throws IOException,
            MediaException, InterruptedException {
        return Optional.empty();
    }

    /**
     * Returns whether this provider encodes images of a format.
     *
     * @implSpec The default implementation returns {@code false}.
     *
     * @param format the image format to produce
     * @return {@code true} when
     * {@link #encode(Picture, ImageFormat, ImageEncoderOptions, MediaSink)} accepts
     * {@code format}
     */
    default boolean encodes(ImageFormat format) {
        return false;
    }

    /**
     * Encodes a picture as a complete image of a format in memory.
     *
     * <p>Implementations must honor the metadata of the options as {@link ImageEncoderOptions} describes:
     * record the color profile, the EXIF block and the XMP packet where the format has a place for them,
     * convert the pixels to sRGB when the format cannot record the profile, record the orientation, and
     * turn the picture upright when the format records none.
     *
     * @implSpec The default implementation throws {@link UnsupportedOperationException}; a
     * provider whose {@link #encodes(ImageFormat)} accepts a format overrides it, mapping the
     * options onto the format's own configuration and converting the picture as the format
     * needs.
     *
     * @param picture the pixels to encode
     * @param format the format to produce, one {@link #encodes(ImageFormat)} accepts
     * @param options the lossless flag, the quality and the metadata
     * @return the complete image
     * @throws IllegalArgumentException if the color profile does not describe the picture, or the EXIF
     * block exceeds what the format stores
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.Unsupported if the format cannot honor the options (lossless JPEG)
     * @throws MediaException.LimitExceeded if the picture exceeds the default limits of the format's encoder
     * @throws MediaException.CapacityExceeded if the picture or the file exceeds what the format or an array
     * stores
     * @throws InterruptedException if the thread is interrupted
     */
    default byte[] encode(Picture picture, ImageFormat format, ImageEncoderOptions options)
            throws MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded, InterruptedException {
        throw new UnsupportedOperationException(getClass().getName() + " encodes no format");
    }

    /**
     * Encodes a picture as a complete image of a format and writes it to a sink.
     *
     * <p>The bytes written are those {@link #encode(Picture, ImageFormat, ImageEncoderOptions)} returns.
     *
     * @implSpec The default implementation writes the bytes
     * {@link #encode(Picture, ImageFormat, ImageEncoderOptions)} returns; a provider that writes the image as it
     * encodes it, without holding all of it, overrides it.
     *
     * @param picture the pixels to encode
     * @param format the format to produce, one {@link #encodes(ImageFormat)} accepts
     * @param options the lossless flag, the quality and the metadata
     * @param sink the output, written from its position
     * @throws IllegalArgumentException if the color profile does not describe the picture, or the EXIF
     * block exceeds what the format stores
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.Unsupported if the format cannot honor the options (lossless JPEG)
     * @throws MediaException.LimitExceeded if the picture exceeds the default limits of the format's encoder
     * @throws MediaException.CapacityExceeded if the picture or the file exceeds what the format stores
     * @throws InterruptedException if the thread is interrupted
     */
    default void encode(Picture picture, ImageFormat format, ImageEncoderOptions options, MediaSink sink)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(sink, "sink");
        var bytes = encode(picture, format, options);
        sink.write(bytes, 0, bytes.length);
    }

    /**
     * Returns whether this provider encodes animations of a format.
     *
     * @implSpec The default implementation returns {@code false}.
     *
     * @param format the image format of the animations
     * @return {@code true} when
     * {@link #openAnimationWriter(ImageFormat, int, int, ImageEncoderOptions, MediaSink)}
     * accepts {@code format}
     */
    default boolean encodesAnimation(ImageFormat format) {
        return false;
    }

    /**
     * Opens a writer that encodes an animation of a format frame by frame into a sink.
     *
     * <p>Implementations must honor the metadata of the options as
     * {@link #encode(Picture, ImageFormat, ImageEncoderOptions, MediaSink)} does, the frames being in the
     * options' color profile, and reject an orientation the format cannot record.
     *
     * @implSpec The default implementation throws {@link UnsupportedOperationException}; a
     * provider whose {@link #encodesAnimation(ImageFormat)} accepts a format overrides it, mapping
     * the options (lossless flag, quality and loop count) onto the format's own configuration.
     *
     * @param format the format to produce, one {@link #encodesAnimation(ImageFormat)} accepts
     * @param width the canvas width, positive
     * @param height the canvas height, positive
     * @param options the lossless flag, the quality, the loop count and the metadata
     * @param sink the output, written from its position; not closed
     * @return the writer, which the caller finishes and closes
     * @throws IllegalArgumentException if a dimension is not positive, the loop count
     * exceeds what the format stores or the EXIF block exceeds what the format stores
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.Unsupported if the format cannot honor the options, an orientation
     * it cannot record included
     * @throws MediaException.LimitExceeded if the canvas exceeds the default limits of the format's encoder
     * @throws MediaException.CapacityExceeded if a dimension exceeds what the format stores
     */
    default AnimationWriter openAnimationWriter(ImageFormat format, int width, int height, ImageEncoderOptions options,
                                                MediaSink sink)
            throws MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded {
        throw new UnsupportedOperationException(getClass().getName() + " encodes no animation format");
    }

    /**
     * Returns whether this provider encodes multi-page images of a format.
     *
     * @implSpec The default implementation returns {@code false}.
     *
     * @param format the image format of the pages
     * @return {@code true} when {@link #openPageWriter(ImageFormat, ImageEncoderOptions, MediaSink)} accepts
     * {@code format}
     */
    default boolean encodesPages(ImageFormat format) {
        return false;
    }

    /**
     * Opens a writer that encodes the pages of a multi-image file of a format into a sink.
     *
     * @implSpec The default implementation throws {@link UnsupportedOperationException}; a
     * provider whose {@link #encodesPages(ImageFormat)} accepts a format overrides it, mapping the
     * options (lossless flag and quality) onto the format's own configuration as
     * {@link #encode(Picture, ImageFormat, ImageEncoderOptions, MediaSink)} does, and honoring their
     * metadata for every page written with {@link PageWriter#write(Picture)}.
     *
     * @param format the format to produce, one {@link #encodesPages(ImageFormat)} accepts
     * @param options the lossless flag, the quality and the metadata of the pictures
     * @param sink the output, written from its position; not closed
     * @return the writer, which the caller finishes and closes
     */
    default PageWriter openPageWriter(ImageFormat format, ImageEncoderOptions options, MediaSink sink) {
        throw new UnsupportedOperationException(getClass().getName() + " encodes no multi-page format");
    }
}

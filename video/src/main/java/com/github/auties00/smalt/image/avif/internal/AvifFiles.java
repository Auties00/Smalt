package com.github.auties00.smalt.image.avif.internal;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.AnimationFrame;
import com.github.auties00.smalt.image.AnimationReader;
import com.github.auties00.smalt.image.AuxiliaryImage;
import com.github.auties00.smalt.image.DecodedImage;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.ImageInfo;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.Rgba16Picture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.gainmap.GainMap;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.image.ops.Region;
import com.github.auties00.smalt.internal.anim.SeekableAnimationReader;
import com.github.auties00.smalt.internal.gainmap.HeifToneMaps;
import com.github.auties00.smalt.internal.heif.HeifFile;
import com.github.auties00.smalt.internal.heif.HeifGeometry;
import com.github.auties00.smalt.internal.heif.HeifImageCodec;
import com.github.auties00.smalt.internal.heif.HeifItem;
import com.github.auties00.smalt.internal.heif.HeifMovie;
import com.github.auties00.smalt.internal.heif.HeifPictures;
import com.github.auties00.smalt.internal.heif.HeifProperty;
import com.github.auties00.smalt.internal.heif.HeifStill;
import com.github.auties00.smalt.internal.io.Input;
import com.github.auties00.smalt.internal.io.IoSupplier;
import com.github.auties00.smalt.internal.io.ReaderCalls;
import com.github.auties00.smalt.internal.io.ReaderState;
import com.github.auties00.smalt.internal.region.ImageRegions;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.io.DataReferenceResolver;
import com.github.auties00.smalt.io.MediaSource;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;

/**
 * Implements the operations of {@link com.github.auties00.smalt.image.avif.AvifDecoder}: chooses
 * between the primary image and the image sequence of a file, picks a thumbnail when the caller
 * asks for a reduced size, and summarizes, decodes or plays the image chosen.
 *
 * <p>A file whose major brand is {@code avis} shows its sequence; a file whose major brand is
 * {@code avif} shows its primary image; any other file shows its sequence when it has one and
 * either has an AVIF brand or has no primary image. An
 * animation is opened over the sequence whenever the file has one, and over the shown still image
 * as a single frame otherwise. The brands do not decide whether a file is AVIF: a HEIF file with only
 * the generic brands ({@code mif1}, {@code miaf}, {@code msf1}) decodes here when its image is AV1-coded,
 * and a file whose image has another coding
 * ({@link HeifImageCodec#formatOf(MediaSource, HeifFile, MediaLimits)}) is handed to the HEIC
 * {@link HeifImageCodec}, so that it decodes exactly as the HEIC decoder decodes it.
 *
 * <p>The still image shown is the primary item, or the first sample transform item ({@code sato})
 * the alternatives group ({@code altr}) of the primary item lists before it that has data, is not a
 * thumbnail and that this decoder reconstructs; a sample transform that uses a feature this
 * decoder lacks leaves the primary item shown. The ICC profile, the EXIF block and the XMP packet
 * are those of the primary item, or for the ICC profile and the EXIF block, of the first input of
 * each derived image down to a coded item when the item has none.
 *
 * @implNote This implementation chooses the source as libavif's {@code AVIF_DECODER_SOURCE_AUTO}
 * does ({@code avifDecoderReset}, {@code src/read.c}, BSD 2-clause), and the sample transform item
 * as its {@code avifDecoderDataFindSampleTransformImageItem} does.
 */
public final class AvifFiles {
    /**
     * Prevents instantiation.
     */
    private AvifFiles() {
        throw new AssertionError();
    }

    /**
     * Parses the structure of an AVIF file.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param limits the bounds
     * @return the parsed file
     */
    private static <X extends Exception, Y extends Exception> HeifFile parse(Input<X, Y, ?> source, MediaLimits limits)
            throws X, MediaException.Malformed, MediaException.Unsupported.Feature, MediaException.LimitExceeded, Y {
        return parse(source, limits, DataReferenceResolver.none());
    }

    /**
     * Parses an AVIF file whose items may be stored in the files its data references name.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param limits the bounds
     * @param resolver the resolver of the files the data references name
     * @return the parsed file: read strictly, or leniently, as the HEIC decoder reads it, when the strict reading
     * fails and the image the file shows has a coding of that family
     * @throws X if reading the input fails
     * @throws MediaException.Malformed if the file breaks a rule of the AVIF container
     * @throws MediaException.Unsupported.Feature if the input uses a feature that is not supported
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws Y if the thread is interrupted while it waits for the input
     */
    private static <X extends Exception, Y extends Exception> HeifFile parse(Input<X, Y, ?> source, MediaLimits limits,
            DataReferenceResolver resolver)
            throws X, MediaException.Malformed, MediaException.Unsupported.Feature, MediaException.LimitExceeded, Y {
        try {
            return HeifFile.parse(source, limits, true, resolver);
        } catch (MediaException.Malformed exception) {
            HeifFile lenient;
            try {
                lenient = HeifFile.parse(source, limits, false, resolver);
            } catch (MediaException.Malformed other) {
                throw exception;
            }
            if (HeifImageCodec.formatOf(source, lenient, limits) == ImageFormat.HEIC) {
                return lenient;
            }
            throw exception;
        }
    }

    /**
     * Returns the codec of another family that shows a file.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param file the parsed file
     * @param limits the bounds of the sequence structure
     * @return the HEIC codec when the image the file shows has a coding of that family, or {@code null} to decode
     * the file here
     * @throws X if reading the input fails
     * @throws MediaException.Unsupported.MissingProvider if the image has such a coding and the HEIC decoder is not at
     * hand
     * @throws Y if the thread is interrupted while it waits for the input
     */
    private static <X extends Exception, Y extends Exception> HeifImageCodec foreign(Input<X, Y, ?> source,
            HeifFile file, MediaLimits limits) throws X, MediaException.Unsupported.MissingProvider, Y {
        return HeifImageCodec.formatOf(source, file, limits) == ImageFormat.HEIC
                ? HeifImageCodec.require(ImageFormat.HEIC) : null;
    }

    /**
     * Returns whether the file shows its image sequence rather than its primary image.
     *
     * @param file the parsed file
     * @return {@code true} to show the sequence
     */
    public static boolean showsSequence(HeifFile file) {
        if (!file.hasMovie()) {
            return false;
        }
        return switch (file.majorBrand()) {
            case "avis" -> true;
            case "avif" -> file.primaryItem() == null;
            // a file without the AVIF brands shows its primary image, as HEIF intends
            default -> file.primaryItem() == null || file.hasBrand("avis") || file.hasBrand("avif");
        };
    }

    /**
     * Returns the primary item of a file.
     *
     * @param file the parsed file
     * @return the primary item
     * @throws MediaException.Malformed if the file has no primary item
     */
    private static HeifItem primary(HeifFile file) throws MediaException.Malformed {
        var primary = file.primaryItem();
        if (primary == null) {
            throw new MediaException.Malformed("avif: the file has no primary item");
        }
        return primary;
    }

    /**
     * Returns the still image item a file shows in place of its primary item.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param file the parsed file
     * @param primary the primary item
     * @param limits the bounds
     * @return the first sample transform item preferred to the primary item that has data, is not a
     * thumbnail and that this decoder reconstructs, or {@code primary}
     * @throws X if reading the input fails
     * @throws MediaException.Malformed if such a sample transform item is malformed
     * @throws MediaException if the content cannot be handled for another reason
     * @throws Y if the thread is interrupted while it waits for the input
     */
    private static <X extends Exception, Y extends Exception> HeifItem shown(Input<X, Y, ?> source, HeifFile file,
            HeifItem primary, MediaLimits limits) throws X, MediaException, Y {
        for (var candidate : file.preferredAlternatives(primary.id())) {
            if (!candidate.type().equals("sato") || candidate.references("thmb").length > 0 || !candidate.isLocated()
                    || candidate.size() == 0) {
                continue;
            }
            try {
                Reconstruction.requireDecodable(source, file, candidate, limits);
                return candidate;
            } catch (MediaException.Unsupported exception) {
                // a reader skips an alternative it cannot reconstruct
            }
        }
        return primary;
    }

    /**
     * Summarizes an AVIF file without decoding pixels.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param limits the bounds
     * @return the summary; the size is the size after the clean aperture and before the
     * orientation, which comes from the transformative properties of the shown item or
     * from the track matrix of a sequence
     * @throws X if reading the input fails
     * @throws MediaException if the content cannot be handled
     * @throws Y if the thread is interrupted while it waits for the input
     * @throws InterruptedException if the thread is interrupted
     */
    public static <X extends Exception, Y extends Exception> ImageInfo probe(Input<X, Y, ?> source, MediaLimits limits)
            throws X, MediaException, Y, InterruptedException {
        var file = parse(source, limits);
        var foreign = foreign(source, file, limits);
        if (foreign != null) {
            return foreign.probe(source, limits);
        }
        if (showsSequence(file)) {
            var movie = HeifMovie.parse(source, file, limits);
            var color = SequenceReader.colorTrack(movie);
            if (color == null) {
                throw new MediaException.Malformed("avif: the sequence has no AV1 color track");
            }
            var frames = (int) Math.min(Integer.MAX_VALUE, color.sampleCount());
            var width = color.width();
            var height = color.height();
            if (width <= 0 || height <= 0) {
                throw new MediaException.Malformed("avif: the color track has no size");
            }
            var alpha = SequenceReader.alphaTrack(movie, color.id()) != null;
            return source.throughSource(sequence -> {
                try (var reader = new SequenceReader(sequence, file, limits, false)) {
                    return new ImageInfo(ImageFormat.AVIF, width, height, alpha, frames > 1, frames,
                            reader.orientation());
                }
            });
        }
        var primary = primary(file);
        return stillInfo(source, file, shown(source, file, primary, limits), limits);
    }

    /**
     * Summarizes an image item as {@link #probe(Input, MediaLimits)} summarizes the primary item: the
     * sample transform its alternatives group prefers when this decoder reconstructs it, or the item.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param file the parsed file
     * @param item the image item
     * @param limits the bounds
     * @return the summary
     * @throws X if reading the input fails
     * @throws MediaException.Malformed if the item declares no valid size or is inconsistent
     * @throws MediaException.Unsupported if the item cannot be reconstructed
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws Y if the thread is interrupted while it waits for the input
     */
    public static <X extends Exception, Y extends Exception> ImageInfo probeItem(Input<X, Y, ?> source, HeifFile file,
            HeifItem item, MediaLimits limits) throws X, MediaException, Y {
        return stillInfo(source, file, shown(source, file, item, limits), limits);
    }

    /**
     * Checks, without decoding pixels, that this decoder reconstructs an image item.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param file the parsed file
     * @param item the image item
     * @param limits the bounds of the payloads read
     * @throws X if reading the input fails
     * @throws MediaException.Malformed if an item is missing or inconsistent
     * @throws MediaException.Unsupported if an item uses a feature this decoder lacks
     * @throws MediaException if the content cannot be handled for another reason
     * @throws Y if the thread is interrupted while it waits for the input
     */
    public static <X extends Exception, Y extends Exception> void requireDecodable(Input<X, Y, ?> source, HeifFile file,
            HeifItem item, MediaLimits limits) throws X, MediaException, Y {
        Reconstruction.requireDecodable(source, file, item, limits);
    }

    /**
     * Reconstructs an item as the input of a derived image of a HEIC file: its image before its own
     * transformative properties.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param file the parsed file
     * @param item the image item
     * @param limits the bounds of every item and picture
     * @param highBitDepth whether a source of more than 8 bits keeps its depth
     * @param depth the number of derived images reconstructed on the way to the item
     * @return the picture
     * @throws X if reading the input fails
     * @throws MediaException if the content cannot be handled
     * @throws Y if the thread is interrupted while it waits for the input
     * @throws InterruptedException if the thread is interrupted
     */
    public static <X extends Exception, Y extends Exception> Picture reconstructInput(Input<X, Y, ?> source,
            HeifFile file, HeifItem item, MediaLimits limits, boolean highBitDepth, int depth)
            throws X, MediaException, Y, InterruptedException {
        return Reconstruction.reconstructInput(source, file, item, limits, highBitDepth, depth);
    }

    /**
     * Summarizes a still image item.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param file the parsed file
     * @param item the item the file shows
     * @param limits the bounds
     * @return the summary
     * @throws X if reading the input fails
     * @throws MediaException.Malformed if the item declares no valid size or is inconsistent
     * @throws MediaException.Unsupported if the item cannot be reconstructed
     * @throws MediaException if the content cannot be handled for another reason
     * @throws Y if the thread is interrupted while it waits for the input
     */
    private static <X extends Exception, Y extends Exception> ImageInfo stillInfo(Input<X, Y, ?> source, HeifFile file,
            HeifItem item, MediaLimits limits) throws X, MediaException, Y {
        Reconstruction.requireDecodable(source, file, item, limits);
        var geometry = geometry(source, file, item, limits);
        return new ImageInfo(ImageFormat.AVIF, geometry.width(), geometry.height(),
                Reconstruction.hasAlpha(source, file, item, limits), false, 1, geometry.orientation());
    }

    /**
     * Resolves the crop and orientation of an image item from its declared size.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param file the parsed file
     * @param item the image item
     * @param limits the bounds
     * @return the geometry
     * @throws X if reading the input fails
     * @throws MediaException.Malformed if the item declares no valid size
     * @throws MediaException.Unsupported if the input uses a feature that is not supported
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws Y if the thread is interrupted while it waits for the input
     */
    private static <X extends Exception, Y extends Exception> HeifGeometry geometry(Input<X, Y, ?> source,
            HeifFile file, HeifItem item, MediaLimits limits)
            throws X, MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded, Y {
        var size = Reconstruction.declaredSize(source, file, item, limits);
        return HeifGeometry.resolve(item.properties(), size[0], size[1]);
    }

    /**
     * Decodes the image an AVIF file shows, converted to sRGB when the options ask.
     *
     * <p>With a region, the shown item is decoded over the region grown by {@link ImageRegions#expand}, which a grid
     * of coded items decodes from the grid images it intersects, a thumbnail and a sequence frame are decoded whole,
     * and the region is cut out once the picture is converted.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param options the limits, the bit depth choice, the reduced-size hint, the region and the color conversion
     * @return the decoded image
     * @throws IllegalArgumentException if the region does not lie inside the image
     * @throws X if reading the input fails
     * @throws MediaException if the content cannot be handled
     * @throws Y if the thread is interrupted while it waits for the input
     * @throws InterruptedException if the thread is interrupted
     */
    public static <X extends Exception, Y extends Exception> DecodedImage decode(Input<X, Y, ?> source,
            ImageDecoderOptions options) throws X, MediaException, Y, InterruptedException {
        var limits = options.limits();
        var highBitDepth = options.highBitDepth();
        var region = options.region().orElse(null);
        var file = parse(source, limits, options.dataReferences());
        var foreign = foreign(source, file, limits);
        if (foreign != null) {
            return foreign.decode(source, options);
        }
        if (showsSequence(file)) {
            // the metadata of a sequence is that of the primary item it is shown in place of, when it has one
            var item = file.primaryItem() == null ? null : primary(file);
            var icc = item == null ? null : icc(file, item, limits);
            var exif = item == null ? null : exif(source, file, item, limits);
            var xmp = item == null ? null : file.xmpOf(source, item, limits);
            var image = source.throughSource(sequence -> {
                try (var reader = new SequenceReader(sequence, file, limits, highBitDepth)) {
                    var picture = reader.readFirstPicture(highBitDepth);
                    return new DecodedImage(picture, ImageFormat.AVIF, reader.orientation(), picture.width(),
                            picture.height(), Optional.ofNullable(icc == null ? null : icc.clone()),
                            Optional.ofNullable(exif), Optional.ofNullable(xmp), icc == null
                            ? HeifPictures.colorProfile(null, picture) : HeifPictures.colorProfile(icc, null));
                }
            });
            if (region != null) {
                ImageRegions.check(region, image.picture().width(), image.picture().height());
            }
            return finish(image, region, options);
        }
        return decodeStill(source, file, primary(file), options);
    }

    /**
     * Decodes an image item as {@link #decode(Input, ImageDecoderOptions)} decodes the primary item.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param file the parsed file
     * @param item the image item
     * @param options the limits, the bit depth choice, the reduced-size hint, the region and the color conversion
     * @return the decoded image with the item's own metadata
     * @throws IllegalArgumentException if the region does not lie inside the image
     * @throws X if reading the input fails
     * @throws MediaException if the content cannot be handled
     * @throws Y if the thread is interrupted while it waits for the input
     * @throws InterruptedException if the thread is interrupted
     */
    public static <X extends Exception, Y extends Exception> DecodedImage decodeItem(Input<X, Y, ?> source,
            HeifFile file, HeifItem item, ImageDecoderOptions options)
                    throws X, MediaException, Y, InterruptedException {
        return decodeStill(source, file, item, options);
    }

    /**
     * Decodes a still image item, or one of its thumbnails when the reduced-size hint allows, or the part of either
     * that the region of the options needs, converted to sRGB when the options ask.
     *
     * <p>With a region, the shown item is decoded over the region grown by {@link ImageRegions#expand}, which a grid
     * of coded items decodes from the grid images it intersects, a thumbnail is decoded whole, and the region is cut
     * out once the picture is converted.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param file the parsed file
     * @param primary the image item, which the thumbnails reference
     * @param options the limits, the bit depth choice, the reduced-size hint, the region and the color conversion
     * @return the decoded image
     * @throws IllegalArgumentException if the region does not lie inside the image
     * @throws X if reading the input fails
     * @throws MediaException if the content cannot be handled
     * @throws Y if the thread is interrupted while it waits for the input
     * @throws InterruptedException if the thread is interrupted
     */
    private static <X extends Exception, Y extends Exception> DecodedImage decodeStill(Input<X, Y, ?> source,
            HeifFile file, HeifItem primary, ImageDecoderOptions options)
                    throws X, MediaException, Y, InterruptedException {
        var limits = options.limits();
        var highBitDepth = options.highBitDepth();
        var region = options.region().orElse(null);
        var shown = shown(source, file, primary, limits);
        var icc = icc(file, primary, limits);
        var hinted = ImageRegions.hinted(options);
        HeifStill result = null;
        HeifGeometry full = null;
        Region crop = null;
        if (hinted || region != null) {
            try {
                full = geometry(source, file, shown, limits);
            } catch (MediaException exception) {
                full = null;
            }
        }
        if (region != null && full != null) {
            ImageRegions.check(region, full.width(), full.height());
        }
        var embeddedProfile = icc == null ? null : ParallelBands.submit(() -> HeifPictures.colorProfile(icc, null));
        try {
            if (full != null && hinted) {
                var hint = region == null ? options
                        : ImageRegions.scaledHint(options, region, full.width(), full.height());
                for (var thumbnail : thumbnails(source, file, primary, full, limits, hint)) {
                    try {
                        result = Reconstruction.decode(source, file, thumbnail, limits, highBitDepth);
                        if (region != null) {
                            crop = ImageRegions.map(region, full.width(), full.height(), result.picture().width(),
                                    result.picture().height());
                        }
                        break;
                    } catch (MediaException.Malformed | MediaException.Unsupported exception) {
                        result = null;
                    }
                }
            }
            if (result == null) {
                Region decoded = null;
                if (region != null && full != null) {
                    decoded = ImageRegions.expand(region, full.width(), full.height());
                    crop = ImageRegions.within(region, decoded);
                }
                full = null;
                result = decodeShown(source, file, primary, shown, limits, highBitDepth, decoded);
                if (region != null && decoded == null) {
                    ImageRegions.check(region, result.geometry().width(), result.geometry().height());
                    crop = region;
                }
            }
        } catch (Throwable failure) {
            if (embeddedProfile != null) {
                embeddedProfile.cancel();
            }
            throw failure;
        }
        var picture = result.picture();
        var sourceWidth = full == null ? result.geometry().width() : full.width();
        var sourceHeight = full == null ? result.geometry().height() : full.height();
        var orientation = full == null ? result.geometry().orientation() : full.orientation();
        var image = new DecodedImage(picture, ImageFormat.AVIF, orientation, sourceWidth, sourceHeight,
                Optional.ofNullable(icc == null ? null : icc.clone()),
                Optional.ofNullable(exif(source, file, primary, limits)),
                Optional.ofNullable(file.xmpOf(source, primary, limits)),
                embeddedProfile == null ? HeifPictures.colorProfile(null, picture) : embeddedProfile.join());
        return finish(image, crop, options);
    }

    /**
     * Converts a decoded image to sRGB when the options ask, then crops its picture.
     *
     * @param image the decoded image
     * @param crop the rectangle of its picture to keep, or {@code null} for the whole picture
     * @param options the decoding options
     * @return the image
     */
    private static DecodedImage finish(DecodedImage image, Region crop, ImageDecoderOptions options)
            throws MediaException
            {
        var converted = options.convertToSrgb() ? ImageOps.toSrgb(image) : image;
        if (crop == null) {
            return converted;
        }
        return ImageRegions.withPicture(converted, ImageOps.crop(converted.picture(), crop));
    }

    /**
     * Reconstructs the shown item, or the primary item when the shown sample transform turns out
     * to use a feature this decoder lacks.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param file the parsed file
     * @param primary the primary item
     * @param shown the item the file shows
     * @param limits the bounds
     * @param highBitDepth whether a source of more than 8 bits keeps its depth
     * @param region the region of the image after its clean aperture to decode, or {@code null} for the whole image
     * @return the image
     */
    private static <X extends Exception, Y extends Exception> HeifStill decodeShown(Input<X, Y, ?> source,
            HeifFile file, HeifItem primary, HeifItem shown, MediaLimits limits, boolean highBitDepth, Region region)
            throws X, MediaException, Y, InterruptedException {
        if (shown != primary) {
            try {
                return Reconstruction.decode(source, file, shown, limits, highBitDepth, region);
            } catch (MediaException.Unsupported exception) {
                // the primary item is the alternative every reader can show
            }
        }
        return Reconstruction.decode(source, file, primary, limits, highBitDepth, region);
    }

    /**
     * Lists the thumbnails that may be decoded instead of the primary image under a reduced-size
     * hint, smallest first.
     *
     * <p>A thumbnail qualifies when its size after its clean aperture is at least the hint and
     * smaller than the shown image's, its orientation is the shown image's, and its aspect ratio
     * is the shown image's within two pixels of rounding.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param file the parsed file
     * @param primary the primary item, which the thumbnails reference
     * @param full the geometry of the shown item
     * @param limits the bounds
     * @param options the decoding options, with a reduced-size hint
     * @return the qualifying thumbnail items, empty to decode the shown image
     */
    private static <X extends Exception, Y extends Exception> List<HeifItem> thumbnails(Input<X, Y, ?> source,
            HeifFile file, HeifItem primary, HeifGeometry full, MediaLimits limits, ImageDecoderOptions options)
            throws X, Y {
        var found = new ArrayList<HeifItem>();
        var areas = new HashMap<HeifItem, Long>();
        for (var candidate : file.thumbnailsOf(primary.id())) {
            HeifGeometry geometry;
            try {
                Reconstruction.requireDecodable(source, file, candidate, limits);
                geometry = geometry(source, file, candidate, limits);
            } catch (MediaException exception) {
                continue;
            }
            var width = geometry.width();
            var height = geometry.height();
            var matches = geometry.orientation() == full.orientation()
                    && width >= options.minWidth() && height >= options.minHeight()
                    && width <= full.width() && height <= full.height()
                    && Math.abs((long) width * full.height() - (long) height * full.width())
                    <= 2L * Math.max(full.width(), full.height());
            var area = (long) width * height;
            if (matches && area < (long) full.width() * full.height()) {
                found.add(candidate);
                areas.put(candidate, area);
            }
        }
        found.sort(Comparator.comparingLong(areas::get));
        return found;
    }

    /**
     * Returns the ICC profile of an image item.
     *
     * @param file the parsed file
     * @param item the image item
     * @param limits the bound of the derivation
     * @return the profile bytes of its {@code colr} property of type {@code prof} or {@code rICC},
     * or of the first input of each derived image down to a coded item that has one, or
     * {@code null}
     */
    private static byte[] icc(HeifFile file, HeifItem item, MediaLimits limits) {
        for (var current : file.lineage(item, false, limits)) {
            var icc = current.property(HeifProperty.ColorIcc.class);
            if (icc != null) {
                return icc.profile();
            }
        }
        return null;
    }

    /**
     * Reads the EXIF metadata that describes an image item, or the first input of each derived
     * image down to a coded item when the item itself has none.
     *
     * <p>Metadata is not needed to show the image, so an {@code Exif} item that is corrupt or holds
     * no TIFF structure is ignored.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param file the parsed file
     * @param item the image item
     * @param limits the bounds
     * @return the TIFF structure, or {@code null} when there is none
     */
    private static <X extends Exception, Y extends Exception> byte[] exif(Input<X, Y, ?> source, HeifFile file,
            HeifItem item, MediaLimits limits) throws X, MediaException.Unsupported, Y {
        for (var current : file.lineage(item, false, limits)) {
            for (var description : file.descriptionsOf(current.id())) {
                if (!description.type().equals("Exif") || !description.isLocated()) {
                    continue;
                }
                try {
                    var tiff = HeifFile.exifTiff(file.readItem(source, description, limits));
                    if (tiff != null) {
                        return tiff;
                    }
                } catch (MediaException.Malformed | MediaException.LimitExceeded exception) {
                    return null;
                }
            }
        }
        return null;
    }

    /**
     * Decodes the gain map of the primary image of an AVIF file: the second input of its {@code tmap} item, with
     * the metadata of that item, as {@link HeifToneMaps} finds them.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param options the limits and the bit depth choice
     * @return the gain map, or empty when the file shows a sequence or has no tone map item that counts
     * @throws X if reading the input fails
     * @throws MediaException if the content cannot be handled
     * @throws Y if the thread is interrupted while it waits for the input
     * @throws InterruptedException if the thread is interrupted
     */
    public static <X extends Exception, Y extends Exception> Optional<GainMap> decodeGainMap(Input<X, Y, ?> source,
            ImageDecoderOptions options) throws X, MediaException, Y, InterruptedException {
        var limits = options.limits();
        var file = parse(source, limits, options.dataReferences());
        var foreign = foreign(source, file, limits);
        if (foreign != null) {
            return foreign.decodeGainMap(source, options);
        }
        if (showsSequence(file) || file.primaryItem() == null) {
            return Optional.empty();
        }
        var toneMap = HeifToneMaps.find(source, file, file.primaryItem(), limits, true);
        if (toneMap == null) {
            return Optional.empty();
        }
        var still = Reconstruction.decode(source, file, toneMap.gainMap(), limits, options.highBitDepth());
        return Optional.of(new GainMap(toneMap.metadata(), still.picture(), toneMap.alternateProfile(),
                toneMap.alternateLightLevel()));
    }

    /**
     * Lists the auxiliary images of the primary image of an AVIF file, those this decoder reconstructs.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param limits the bounds
     * @return the images, empty for a file that shows a sequence
     * @throws X if reading the input fails
     * @throws MediaException if the content cannot be handled
     * @throws Y if the thread is interrupted while it waits for the input
     */
    public static <X extends Exception, Y extends Exception> List<AuxiliaryImage> auxiliaryImages(
            Input<X, Y, ?> source, MediaLimits limits) throws X, MediaException, Y {
        var file = parse(source, limits);
        var foreign = foreign(source, file, limits);
        if (foreign != null) {
            return foreign.auxiliaryImages(source, limits);
        }
        return listed(source, file, limits).stream().map(Listed::description).toList();
    }

    /**
     * Decodes an auxiliary image of the primary image of an AVIF file.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param index the index of the image in the list of {@link #auxiliaryImages(Input, MediaLimits)}
     * @param options the limits and the bit depth choice
     * @return the image, with the orientation of its own transformative properties and the color of its own
     * {@code colr} property, or {@code null} when the file lists no image of that index
     * @throws X if reading the input fails
     * @throws MediaException if the content cannot be handled
     * @throws Y if the thread is interrupted while it waits for the input
     * @throws InterruptedException if the thread is interrupted
     */
    public static <X extends Exception, Y extends Exception> DecodedImage decodeAuxiliaryImage(Input<X, Y, ?> source,
            int index, ImageDecoderOptions options) throws X, MediaException, Y, InterruptedException {
        var limits = options.limits();
        var file = parse(source, limits, options.dataReferences());
        var foreign = foreign(source, file, limits);
        if (foreign != null) {
            return foreign.decodeAuxiliaryImage(source, index, options);
        }
        var listed = listed(source, file, limits);
        if (index < 0 || index >= listed.size()) {
            return null;
        }
        var item = listed.get(index).item();
        var still = Reconstruction.decode(source, file, item, limits, options.highBitDepth());
        var picture = still.picture();
        var icc = item.property(HeifProperty.ColorIcc.class);
        var profile = icc == null ? null : icc.profile();
        return new DecodedImage(picture, ImageFormat.AVIF, still.geometry().orientation(), picture.width(),
                picture.height(), Optional.ofNullable(profile == null ? null : profile.clone()), Optional.empty(),
                Optional.empty(), HeifPictures.colorProfile(profile, picture));
    }

    /**
     * An auxiliary image with its description.
     *
     * @param item the image item
     * @param description its description in the list
     */
    private record Listed(HeifItem item, AuxiliaryImage description) {
    }

    /**
     * Lists the auxiliary images of the primary image that this decoder reconstructs and whose size is declared.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param file the parsed file
     * @param limits the bounds
     * @return the images
     */
    private static <X extends Exception, Y extends Exception> List<Listed> listed(Input<X, Y, ?> source, HeifFile file,
            MediaLimits limits) throws X, MediaException, Y {
        if (showsSequence(file) || file.primaryItem() == null) {
            return List.of();
        }
        var result = new ArrayList<Listed>();
        for (var auxiliary : HeifToneMaps.auxiliaries(source, file, file.primaryItem(), limits, true)) {
            int[] size;
            try {
                Reconstruction.requireDecodable(source, file, auxiliary.item(), limits);
                size = Reconstruction.declaredSize(source, file, auxiliary.item(), limits);
            } catch (MediaException exception) {
                continue;
            }
            if (size[0] <= 0 || size[1] <= 0) {
                continue;
            }
            result.add(new Listed(auxiliary.item(), new AuxiliaryImage(result.size(), auxiliary.type(),
                    auxiliary.identifier(), size[0], size[1])));
        }
        return result;
    }

    /**
     * Opens an AVIF file as an animation.
     *
     * @param source the file
     * @param options the limits and the bit depth choice
     * @return the reader: the sequence when the file has one, otherwise the shown still image as
     * one frame shown for zero microseconds and played once; both can seek
     * @throws IOException if reading the source fails
     * @throws MediaException if the content cannot be handled
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static AnimationReader openAnimation(MediaSource source, ImageDecoderOptions options)
            throws IOException, MediaException, InterruptedException {
        var input = Input.of(source);
        var limits = options.limits();
        var highBitDepth = options.highBitDepth();
        var file = parse(input, limits);
        var foreign = foreign(input, file, limits);
        if (foreign != null) {
            return foreign.openAnimation(source, options);
        }
        if (file.hasMovie() && (showsSequence(file) || hasColorTrack(input, file, limits))) {
            return new SequenceReader(source, file, limits, highBitDepth);
        }
        var primary = primary(file);
        var shown = shown(input, file, primary, limits);
        var info = stillInfo(input, file, shown, limits);
        var frame = new IoSupplier<Picture, MediaException>() {
            private Picture decoded;

            @Override
            public Picture get() throws IOException, MediaException, InterruptedException {
                if (decoded == null) {
                    var picture = decodeShown(input, file, primary, shown, limits, highBitDepth, null).picture();
                    decoded = picture instanceof Yuv16Picture || picture instanceof Rgba16Picture
                            ? ImageOps.toRgba16(picture) : ImageOps.toRgba(picture);
                }
                return decoded;
            }
        };
        return SeekableAnimationReader.of(() -> new StillReader(info.width(), info.height(), frame));
    }

    /**
     * Returns whether the sequence of a file has an AV1 color track.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param file the parsed file
     * @param limits the bounds
     * @return {@code true} when a color track exists
     */
    private static <X extends Exception, Y extends Exception> boolean hasColorTrack(Input<X, Y, ?> source,
            HeifFile file, MediaLimits limits) throws X, MediaException.LimitExceeded, Y {
        try {
            return SequenceReader.colorTrack(HeifMovie.parse(source, file, limits)) != null;
        } catch (MediaException.Malformed exception) {
            return false;
        }
    }

    /**
     * Presents one still image as an animation of one frame, decoding it on the first read.
     */
    private static final class StillReader implements AnimationReader {
        /**
         * The canvas width.
         */
        private final int width;

        /**
         * The canvas height.
         */
        private final int height;

        /**
         * Decodes the image, once for every reader sharing it.
         */
        private final IoSupplier<Picture, MediaException> decoder;

        private final ReaderCalls<State> calls = new ReaderCalls<>(State::new);

        /**
         * Constructs the reader.
         *
         * @param width the image width
         * @param height the image height
         * @param decoder decodes the image
         */
        private StillReader(int width, int height, IoSupplier<Picture, MediaException> decoder) {
            this.width = width;
            this.height = height;
            this.decoder = decoder;
        }

        @Override
        public int width() {
            return width;
        }

        @Override
        public int height() {
            return height;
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
        public AnimationFrame read() throws IOException, MediaException, InterruptedException {
            return calls.call(() -> {
                var state = calls.state();
                if (state.consumed) {
                    return null;
                }
                state.consumed = true;
                return new AnimationFrame(decoder.get(), 0, 0);
            });
        }

        /**
         * Where the reader is.
         */
        static final class State implements ReaderState<State> {
            /**
             * Whether the frame was asked for.
             */
            private boolean consumed;

            @Override
            public void copyFrom(State from) {
                consumed = from.consumed;
            }
        }
    }
}

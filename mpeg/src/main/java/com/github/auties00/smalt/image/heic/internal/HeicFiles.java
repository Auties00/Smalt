package com.github.auties00.smalt.image.heic.internal;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.AnimationFrame;
import com.github.auties00.smalt.image.AnimationReader;
import com.github.auties00.smalt.image.AuxiliaryImage;
import com.github.auties00.smalt.image.ChannelPicture;
import com.github.auties00.smalt.image.ColorModel;
import com.github.auties00.smalt.image.DecodedImage;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.ImageInfo;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.Rgba16Picture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.color.ColorProfile;
import com.github.auties00.smalt.image.gainmap.GainMap;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.image.ops.Region;
import com.github.auties00.smalt.internal.anim.SeekableAnimationReader;
import com.github.auties00.smalt.internal.codec.XmpPackets;
import com.github.auties00.smalt.internal.gainmap.AppleGainMaps;
import com.github.auties00.smalt.internal.gainmap.HeifToneMaps;
import com.github.auties00.smalt.internal.heif.HeifFile;
import com.github.auties00.smalt.internal.heif.HeifGeometry;
import com.github.auties00.smalt.internal.heif.HeifGrid;
import com.github.auties00.smalt.internal.heif.HeifImageCodec;
import com.github.auties00.smalt.internal.heif.HeifItem;
import com.github.auties00.smalt.internal.heif.HeifMovie;
import com.github.auties00.smalt.internal.heif.HeifOverlay;
import com.github.auties00.smalt.internal.heif.HeifPictures;
import com.github.auties00.smalt.internal.heif.HeifProperty;
import com.github.auties00.smalt.internal.heif.HeifStill;
import com.github.auties00.smalt.internal.io.Input;
import com.github.auties00.smalt.internal.io.IoSupplier;
import com.github.auties00.smalt.internal.io.ReaderCalls;
import com.github.auties00.smalt.internal.io.ReaderState;
import com.github.auties00.smalt.internal.region.ImageRegions;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.XmpPacket;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;

/**
 * Implements the operations of {@link com.github.auties00.smalt.image.heic.HeicDecoder}: chooses
 * between the primary image and the image sequence of a file, picks a thumbnail when the caller
 * asks for a reduced size, and summarizes, decodes or plays the image chosen.
 *
 * <p>A file shows its primary item when it has one, the image HEIF designates for display, and
 * the first frame of its image sequence otherwise. In place of the primary item it shows the
 * first item its alternatives group ({@code altr}) lists before it that is not a thumbnail and
 * that this decoder reconstructs, such as a layered HEVC item of more layers than the primary
 * item; when that item turns out to be corrupt or to use a feature this decoder lacks, the
 * primary item is shown after all. An
 * animation is opened over the sequence whenever the file has an HEVC or AVC color track, and over the
 * primary image as a single frame otherwise.
 *
 * <p>A file whose image is AV1-coded ({@link HeifImageCodec#formatOf(Input, HeifFile, MediaLimits)}) is
 * handed to the AVIF {@link HeifImageCodec}, and so is each AV1-coded stereo view, so that it decodes exactly as the
 * AVIF decoder decodes it.
 */
public final class HeicFiles {
    /**
     * Prevents instantiation.
     */
    private HeicFiles() {
        throw new AssertionError();
    }

    /**
     * Returns whether the file shows its image sequence rather than its primary image.
     *
     * @param file the parsed file
     * @return {@code true} when the file has a sequence and no primary item
     */
    public static boolean showsSequence(HeifFile file) {
        return file.hasMovie() && file.primaryItem() == null;
    }

    /**
     * Returns the codec of another family that shows a file.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param file the parsed file
     * @param limits the bounds of the sequence structure
     * @return the AVIF codec when the image the file shows is AV1-coded, or {@code null} to decode the file here
     * @throws X if reading the input fails
     * @throws MediaException.Unsupported.MissingProvider if the image is AV1-coded and the AVIF decoder is not at hand
     * @throws Y if the thread is interrupted while it waits for the input
     */
    private static <X extends Exception, Y extends Exception> HeifImageCodec foreign(Input<X, Y, ?> source,
            HeifFile file, MediaLimits limits) throws X, MediaException.Unsupported.MissingProvider, Y {
        return HeifImageCodec.formatOf(source, file, limits) == ImageFormat.AVIF
                ? HeifImageCodec.require(ImageFormat.AVIF) : null;
    }

    /**
     * Returns whether the sequence of a file has an HEVC or AVC color track.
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
     * Returns the primary item of a file.
     *
     * @param file the parsed file
     * @return the primary item
     * @throws MediaException.Malformed if the file has no primary item
     */
    private static HeifItem primary(HeifFile file) throws MediaException.Malformed {
        var primary = file.primaryItem();
        if (primary == null) {
            throw new MediaException.Malformed("heic: the file has neither a primary item nor an image sequence");
        }
        return primary;
    }

    /**
     * Returns the still image item a file shows in place of its primary item.
     *
     * @param file the parsed file
     * @param primary the primary item
     * @return the first item the alternatives group of the primary item lists before it that is
     * not a thumbnail and that this decoder reconstructs, or {@code primary}
     */
    private static HeifItem shown(HeifFile file, HeifItem primary) {
        for (var candidate : file.preferredAlternatives(primary.id())) {
            if (candidate.references("thmb").length > 0) {
                continue;
            }
            try {
                StillDecoder.requireDecodable(candidate);
                return candidate;
            } catch (MediaException.Unsupported exception) {
                // a reader skips an alternative it cannot reconstruct
            }
        }
        return primary;
    }

    /**
     * Reconstructs the item a file shows in place of its primary item, or the primary item when
     * that one cannot be reconstructed.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param file the parsed file
     * @param primary the primary item
     * @param limits the bounds of every item and picture
     * @param highBitDepth whether a source of more than 8 bits keeps its depth
     * @param region the region of the image after its clean aperture to decode, or {@code null} for the whole image
     * @return the image
     */
    private static <X extends Exception, Y extends Exception> HeifStill decodeShown(Input<X, Y, ?> source,
            HeifFile file, HeifItem primary, MediaLimits limits, boolean highBitDepth, Region region)
            throws X, MediaException, Y, InterruptedException {
        var shown = shown(file, primary);
        if (shown != primary) {
            try {
                return StillDecoder.decode(source, file, shown, limits, highBitDepth, region);
            } catch (MediaException.Malformed | MediaException.Unsupported exception) {
                // the primary item is the alternative every reader can show
            }
        }
        return StillDecoder.decode(source, file, primary, limits, highBitDepth, region);
    }

    /**
     * Summarizes a HEIC file without decoding pixels.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param limits the bounds
     * @return the summary; the size is the size after the clean aperture and before the
     * orientation
     * @throws X if reading the input fails
     * @throws MediaException.Malformed if the file structure is invalid or truncated
     * @throws MediaException.Unsupported if the file uses a feature this decoder lacks
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws Y if the thread is interrupted while it waits for the input
     * @throws InterruptedException if the thread is interrupted
     */
    public static <X extends Exception, Y extends Exception> ImageInfo probe(Input<X, Y, ?> source, MediaLimits limits)
            throws X, MediaException, Y, InterruptedException {
        var file = HeifFile.parse(source, limits, false);
        var foreign = foreign(source, file, limits);
        if (foreign != null) {
            return foreign.probe(source, limits);
        }
        if (showsSequence(file)) {
            var movie = HeifMovie.parse(source, file, limits);
            var color = SequenceReader.requireColorTrack(movie);
            var frames = (int) Math.min(Integer.MAX_VALUE, color.sampleCount());
            var alpha = SequenceReader.alphaTrack(movie, color.id()) != null;
            return source.throughSource(sequence -> {
                try (var reader = new SequenceReader(sequence, file, limits, false)) {
                    return new ImageInfo(ImageFormat.HEIC, reader.width(), reader.height(), alpha, frames > 1, frames,
                            reader.orientation());
                }
            });
        }
        var primary = primary(file);
        return stillInfo(source, file, shown(file, primary), limits);
    }

    /**
     * Summarizes an image item as {@link #probe(Input, MediaLimits)} summarizes the primary item: the
     * alternative its alternatives group prefers when this decoder reconstructs it, or the item.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param file the parsed file
     * @param item the image item
     * @param limits the bounds
     * @return the summary
     * @throws X if reading the input fails
     * @throws MediaException.Malformed if the item declares no valid size
     * @throws MediaException.Unsupported if the item cannot be reconstructed
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws Y if the thread is interrupted while it waits for the input
     */
    public static <X extends Exception, Y extends Exception> ImageInfo probeItem(Input<X, Y, ?> source, HeifFile file,
            HeifItem item, MediaLimits limits) throws X, MediaException, Y {
        return stillInfo(source, file, shown(file, item), limits);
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
     * @throws X if reading the input fails
     * @throws MediaException if the content cannot be handled
     * @throws Y if the thread is interrupted while it waits for the input
     * @throws InterruptedException if the thread is interrupted
     */
    public static <X extends Exception, Y extends Exception> DecodedImage decodeItem(Input<X, Y, ?> source,
            HeifFile file, HeifItem item, ImageDecoderOptions options)
                    throws X, MediaException, Y, InterruptedException {
        return finish(decodeStill(source, file, item, options), options);
    }

    /**
     * Rejects an item this decoder cannot reconstruct, as {@link StillDecoder} checks it.
     *
     * @param item the image item
     * @throws MediaException.Unsupported.Feature if the item is of another coding or has an essential property this
     * decoder does not implement
     */
    public static void requireDecodable(HeifItem item) throws MediaException.Unsupported.Feature {
        StillDecoder.requireDecodable(item);
    }

    /**
     * Summarizes a still image item.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param file the parsed file
     * @param primary the item the file shows
     * @param limits the bounds
     * @return the summary
     * @throws X if reading the input fails
     * @throws MediaException.Malformed if the item declares no valid size
     * @throws MediaException.Unsupported if the item cannot be reconstructed
     * @throws MediaException if the content cannot be handled for another reason
     * @throws Y if the thread is interrupted while it waits for the input
     */
    private static <X extends Exception, Y extends Exception> ImageInfo stillInfo(Input<X, Y, ?> source, HeifFile file,
            HeifItem primary, MediaLimits limits) throws X, MediaException, Y {
        StillDecoder.requireDecodable(primary);
        var geometry = geometry(source, file, primary, limits);
        return new ImageInfo(ImageFormat.HEIC, geometry.width(), geometry.height(),
                hasAlpha(source, file, primary, limits), false, 1, geometry.orientation());
    }

    /**
     * Returns whether an image item has an alpha plane or is composed from images that may have
     * one.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param file the parsed file
     * @param item the image item
     * @param limits the bounds of the data read
     * @return {@code true} when the item or a grid tile carries alpha of its own, an alpha auxiliary
     * image is found for the item or for every tile of a grid, or for an overlay
     */
    private static <X extends Exception, Y extends Exception> boolean hasAlpha(Input<X, Y, ?> source, HeifFile file,
            HeifItem item, MediaLimits limits) throws X, MediaException, Y {
        if (StillDecoder.alphaOf(source, file, item, limits) != null || StillDecoder.hasOwnAlpha(item)
                || item.type().equals("iovl")) {
            return true;
        }
        if (item.type().equals("grid")) {
            var ids = item.references("dimg");
            if (ids.length == 0) {
                return false;
            }
            var every = true;
            for (var id : ids) {
                var tile = file.item(id);
                if (tile != null && StillDecoder.hasOwnAlpha(tile)) {
                    return true;
                }
                every &= tile != null && StillDecoder.alphaOf(source, file, tile, limits) != null;
            }
            return every;
        }
        return false;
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
        long width;
        long height;
        var extent = item.property(HeifProperty.SpatialExtent.class);
        // a grid or an overlay decodes to the size of its payload, which takes precedence over its ispe
        if (item.type().equals("grid") && item.size() <= 12) {
            var grid = HeifGrid.parse(file.readItem(source, item, limits));
            width = grid.outputWidth();
            height = grid.outputHeight();
        } else if (item.type().equals("iovl") && item.size() <= 20 + 8L * item.references("dimg").length) {
            var overlay = HeifOverlay.parse(file.readItem(source, item, limits), item.references("dimg").length);
            width = overlay.outputWidth();
            height = overlay.outputHeight();
        } else if (extent != null) {
            width = extent.width();
            height = extent.height();
        } else {
            throw new MediaException.Malformed("heic: item " + item.id() + " has no ispe property");
        }
        if (width <= 0 || height <= 0 || width > Integer.MAX_VALUE || height > Integer.MAX_VALUE) {
            throw new MediaException.Malformed("heic: invalid image size " + width + "x" + height);
        }
        return HeifGeometry.resolve(item.properties(), (int) width, (int) height);
    }

    /**
     * Resolves the geometry a region or a reduced-size hint is planned on, {@code null} when the item declares none
     * this decoder can read, in which case the item is decoded whole first.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param file the parsed file
     * @param item the image item
     * @param limits the bounds
     * @return the geometry, or {@code null}
     * @throws X if the file cannot be read
     * @throws Y if the thread is interrupted while it waits for the input
     */
    private static <X extends Exception, Y extends Exception> HeifGeometry plannedGeometry(Input<X, Y, ?> source,
            HeifFile file, HeifItem item, MediaLimits limits) throws X, Y {
        try {
            return geometry(source, file, item, limits);
        } catch (MediaException exception) {
            return null;
        }
    }

    /**
     * Returns whether an item may decode to a layer of another size than its {@code ispe} property declares: a
     * layered HEVC item, or an item with a layer selector.
     *
     * @param item the item the region would be planned on
     * @return whether the decoded size can differ from the declared one
     */
    private static boolean layered(HeifItem item) {
        return item.type().equals("lhv1") || item.property(HeifProperty.LayerSelector.class) != null;
    }

    /**
     * Decodes the image a HEIC file shows.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param options the limits, the bit depth choice, the reduced-size hint and the color
     * conversion
     * @return the decoded image
     * @throws X if reading the input fails
     * @throws MediaException if the content cannot be handled
     * @throws Y if the thread is interrupted while it waits for the input
     * @throws InterruptedException if the thread is interrupted
     */
    public static <X extends Exception, Y extends Exception> DecodedImage decode(Input<X, Y, ?> source,
            ImageDecoderOptions options) throws X, MediaException, Y, InterruptedException {
        var limits = options.limits();
        var file = HeifFile.parse(source, limits, false, options.dataReferences());
        var foreign = foreign(source, file, limits);
        if (foreign != null) {
            return foreign.decode(source, options);
        }
        Still still;
        if (showsSequence(file)) {
            still = source.throughSource(sequence -> {
                try (var reader = new SequenceReader(sequence, file, limits, options.highBitDepth())) {
                    var picture = reader.readFirstPicture(options.highBitDepth());
                    var image = new DecodedImage(picture, ImageFormat.HEIC, reader.orientation(), picture.width(),
                            picture.height(), Optional.empty(), Optional.empty(),
                            HeifPictures.colorProfile(null, picture));
                    var region = options.region().orElse(null);
                    if (region != null) {
                        ImageRegions.check(region, picture.width(), picture.height());
                    }
                    return new Still(image, region);
                }
            });
        } else {
            still = decodeStill(source, file, primary(file), options);
        }
        return finish(still, options);
    }

    /**
     * Holds a decoded image whose picture still has to be cropped to the region asked for.
     *
     * @param image the decoded image, whose picture covers the region
     * @param crop the rectangle of the picture to keep, or {@code null} to keep the whole picture
     */
    private record Still(DecodedImage image, Region crop) {
    }

    /**
     * Converts a channel picture to packed RGBA without color management, as
     * {@link ImageOps#toRgba(Picture)} describes.
     *
     * @param channels the picture
     * @param highBitDepth whether a picture deeper than 8 bits keeps 16 bits
     * @return an {@link Rgba16Picture} when {@code highBitDepth} is set and the picture is deeper than 8 bits,
     * an {@link com.github.auties00.smalt.image.RgbaPicture} otherwise
     */
    private static Picture packed(ChannelPicture channels, boolean highBitDepth)
            throws MediaException.Unsupported, MediaException.CapacityExceeded {
        return highBitDepth && channels.bitDepth() > 8 ? ImageOps.toRgba16(channels) : ImageOps.toRgba(channels);
    }

    /**
     * {@return a picture converted with {@link #packed(ChannelPicture, boolean)} when it is a channel picture,
     * the picture itself otherwise}
     *
     * @param picture the decoded picture
     * @param highBitDepth whether a picture deeper than 8 bits keeps 16 bits
     */
    private static Picture unchanneled(Picture picture, boolean highBitDepth)
            throws MediaException.Unsupported, MediaException.CapacityExceeded {
        return picture instanceof ChannelPicture channels ? packed(channels, highBitDepth) : picture;
    }

    /**
     * Converts a decoded image to sRGB when the options ask, then crops its picture to the region.
     *
     * @param still the decoded image and the rectangle to keep
     * @param options the decoding options
     * @return the image
     */
    private static DecodedImage finish(Still still, ImageDecoderOptions options)
            throws MediaException {
        var image = options.convertToSrgb() ? ImageOps.toSrgb(still.image()) : still.image();
        if (still.crop() == null) {
            return image;
        }
        return ImageRegions.withPicture(image, ImageOps.crop(image.picture(), still.crop()));
    }

    /**
     * Decodes one view of the stereo pair a HEIC file shows.
     *
     * <p>The pair is the first stereo pair entity group ({@code ster}, ISO/IEC 23008-12) of two
     * entities that holds the primary item or the item the file shows in its place; its first
     * entity is the left view and its second the right view. The view decodes as
     * {@link #decode} decodes the primary item: the item its alternatives group prefers when that
     * one can be reconstructed, a thumbnail under a reduced-size hint, and its own metadata; an
     * AV1-coded view decodes with the AVIF {@link HeifImageCodec}.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param view 0 for the left view, 1 for the right view
     * @param options the limits, the bit depth choice, the reduced-size hint and the color
     * conversion
     * @return the decoded view, or empty when the file has no primary item or its primary item
     * belongs to no stereo pair
     * @throws X if reading the input fails
     * @throws MediaException.Malformed if the file is invalid, corrupt or truncated, or the pair
     * names an item the file lacks
     * @throws MediaException.Unsupported if the view uses a feature this decoder lacks
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws Y if the thread is interrupted while it waits for the input
     * @throws InterruptedException if the thread is interrupted
     */
    public static <X extends Exception, Y extends Exception> Optional<DecodedImage> decodeStereoView(Input<X, Y,
            ?> source, int view, ImageDecoderOptions options) throws X, MediaException, Y, InterruptedException {
        var file = HeifFile.parse(source, options.limits(), false, options.dataReferences());
        var primary = file.primaryItem();
        if (primary == null) {
            return Optional.empty();
        }
        var shown = HeifImageCodec.formatOf(file, primary) == ImageFormat.AVIF ? primary : shown(file, primary);
        for (var group : file.entityGroups()) {
            var entities = group.entities();
            if (!group.type().equals("ster") || entities.length != 2
                    || !holds(entities, primary.id()) && !holds(entities, shown.id())) {
                continue;
            }
            var item = file.item(entities[view]);
            if (item == null) {
                throw new MediaException.Malformed("heic: the stereo pair " + group.id() + " names the missing item "
                        + entities[view]);
            }
            if (HeifImageCodec.formatOf(file, item) == ImageFormat.AVIF) {
                return Optional.of(HeifImageCodec.require(ImageFormat.AVIF).decode(source, file, item, options));
            }
            return Optional.of(decodeItem(source, file, item, options));
        }
        return Optional.empty();
    }

    /**
     * Returns whether an entity group lists an item.
     *
     * @param entities the entity identifiers of the group
     * @param id the item identifier
     * @return {@code true} when one of {@code entities} is {@code id}
     */
    private static boolean holds(int[] entities, int id) {
        for (var entity : entities) {
            if (entity == id) {
                return true;
            }
        }
        return false;
    }

    /**
     * Decodes a still image item, or one of its thumbnails when the reduced-size hint allows, or the part of either
     * that the region of the options needs.
     *
     * <p>With a region, the primary item is decoded over the region grown by {@link ImageRegions#expand}, which a
     * grid decodes from the grid images it intersects, and a thumbnail is decoded whole; the result names the
     * rectangle of its picture that holds the region, to crop once the picture is converted.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param file the parsed file
     * @param primary the primary item
     * @param options the decoding options
     * @return the decoded image and the rectangle of its picture to keep
     */
    private static <X extends Exception, Y extends Exception> Still decodeStill(Input<X, Y, ?> source, HeifFile file,
            HeifItem primary, ImageDecoderOptions options) throws X, MediaException, Y, InterruptedException {
        var limits = options.limits();
        var region = options.region().orElse(null);
        var hinted = ImageRegions.hinted(options);
        HeifStill result = null;
        HeifGeometry full = null;
        Region crop = null;
        var planned = region == null ? primary : shown(file, primary);
        // a layered item may decode to a layer smaller than its ispe, so its region is planned on the decoded image
        if ((hinted || region != null) && !(region != null && layered(planned))) {
            full = plannedGeometry(source, file, planned, limits);
        }
        if (region != null && full != null) {
            ImageRegions.check(region, full.width(), full.height());
        }
        if (full != null && hinted) {
            var hint = region == null ? options : ImageRegions.scaledHint(options, region, full.width(), full.height());
            for (var thumbnail : thumbnails(source, file, primary, full, hint)) {
                try {
                    result = StillDecoder.decode(source, file, thumbnail, limits, options.highBitDepth());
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
            if (region != null && planned != primary) {
                try {
                    result = StillDecoder.decode(source, file, planned, limits, options.highBitDepth(), decoded);
                } catch (MediaException.Malformed | MediaException.Unsupported exception) {
                    // the primary item is the alternative every reader can show, and the region is planned again on it
                    full = layered(primary) ? null : plannedGeometry(source, file, primary, limits);
                    decoded = null;
                    crop = null;
                    if (full != null) {
                        ImageRegions.check(region, full.width(), full.height());
                        decoded = ImageRegions.expand(region, full.width(), full.height());
                        crop = ImageRegions.within(region, decoded);
                    }
                    result = StillDecoder.decode(source, file, primary, limits, options.highBitDepth(), decoded);
                }
            } else {
                result = decodeShown(source, file, primary, limits, options.highBitDepth(), decoded);
            }
            if (region != null && full == null) {
                ImageRegions.check(region, result.geometry().width(), result.geometry().height());
                crop = region;
            }
            full = null;
        }
        var picture = result.picture();
        var sourceWidth = full == null ? result.geometry().width() : full.width();
        var sourceHeight = full == null ? result.geometry().height() : full.height();
        var orientation = full == null ? result.geometry().orientation() : full.orientation();
        var icc = icc(file, primary, limits);
        Optional<ColorProfile> profile;
        if (picture instanceof ChannelPicture channels) {
            profile = HeifPictures.colorProfile(icc, channels, Colors.override(Colors.MIAF_DEFAULT, primary));
            var inks = channels.layout().colorModel() == ColorModel.CMYK;
            if (!options.keepChannels() && !(inks && options.convertToSrgb() && profile.isPresent())) {
                picture = packed(channels, options.highBitDepth());
                if (inks) {
                    profile = Optional.empty();
                }
            }
        } else {
            profile = HeifPictures.colorProfile(icc, picture);
        }
        var image = new DecodedImage(picture, ImageFormat.HEIC, orientation, sourceWidth, sourceHeight,
                Optional.ofNullable(icc == null ? null : icc.clone()), Optional.ofNullable(exif(source, file, primary, limits)),
                Optional.ofNullable(file.xmpOf(source, primary, limits)), profile);
        return new Still(image, crop);
    }

    /**
     * Lists the thumbnails that may be decoded instead of the primary image under a reduced-size
     * hint, smallest first.
     *
     * <p>A thumbnail qualifies when its size after its clean aperture is at least the hint and
     * smaller than the primary image's, its orientation is the primary image's, and its aspect
     * ratio is the primary image's within two pixels of rounding.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param file the parsed file
     * @param primary the primary item
     * @param full the geometry of the primary item
     * @param options the decoding options, with a reduced-size hint
     * @return the qualifying thumbnail items, empty to decode the primary image
     */
    private static <X extends Exception, Y extends Exception> List<HeifItem> thumbnails(Input<X, Y, ?> source,
            HeifFile file, HeifItem primary, HeifGeometry full, ImageDecoderOptions options) throws X, Y {
        var found = new ArrayList<HeifItem>();
        var areas = new HashMap<HeifItem, Long>();
        for (var candidate : file.thumbnailsOf(primary.id())) {
            if (StillDecoder.unsupportedEssential(candidate) != null) {
                continue;
            }
            HeifGeometry geometry;
            try {
                geometry = geometry(source, file, candidate, options.limits());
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
     * Returns the first property of a kind associated with an image item or, when the item has
     * none, with the first input of each derived image down to a coded item.
     *
     * @param file the parsed file
     * @param item the image item
     * @param kind the property to look for
     * @param limits the bound of the derivation
     * @param <T> the property type
     * @return the first such property found, or {@code null}
     */
    private static <T extends HeifProperty> T inherited(HeifFile file, HeifItem item, Class<T> kind,
                                                          MediaLimits limits) {
        for (var current : file.lineage(item, true, limits)) {
            var property = current.property(kind);
            if (property != null) {
                return property;
            }
        }
        return null;
    }

    /**
     * Returns the ICC profile of an image item.
     *
     * @param file the parsed file
     * @param item the image item
     * @param limits the bound of the derivation
     * @return the profile bytes of its {@code colr} property of type {@code prof} or {@code rICC},
     * or of the first input that has one, or {@code null}
     */
    private static byte[] icc(HeifFile file, HeifItem item, MediaLimits limits) {
        var icc = inherited(file, item, HeifProperty.ColorIcc.class, limits);
        return icc == null ? null : icc.profile();
    }

    /**
     * Reads the EXIF metadata that describes an image item, or the first input of a derived item
     * when the item itself has none.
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
        for (var current : file.lineage(item, true, limits)) {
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
     * Decodes the gain map of the primary image of a HEIC file: the gain map of its tone map item, or else its
     * Apple gain map auxiliary image converted to the ISO 21496-1 model.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param options the limits and the bit depth choice
     * @return the gain map, or empty when the file shows a sequence or has none
     * @throws X if reading the input fails
     * @throws MediaException if the content cannot be handled
     * @throws Y if the thread is interrupted while it waits for the input
     * @throws InterruptedException if the thread is interrupted
     */
    public static <X extends Exception, Y extends Exception> Optional<GainMap> decodeGainMap(Input<X, Y, ?> source,
            ImageDecoderOptions options) throws X, MediaException, Y, InterruptedException {
        var limits = options.limits();
        var file = HeifFile.parse(source, limits, false, options.dataReferences());
        var foreign = foreign(source, file, limits);
        if (foreign != null) {
            return foreign.decodeGainMap(source, options);
        }
        if (showsSequence(file) || file.primaryItem() == null) {
            return Optional.empty();
        }
        var primary = file.primaryItem();
        var toneMap = HeifToneMaps.find(source, file, primary, limits, false);
        if (toneMap != null) {
            var still = StillDecoder.decode(source, file, toneMap.gainMap(), limits, options.highBitDepth());
            return Optional.of(new GainMap(toneMap.metadata(), unchanneled(still.picture(), options.highBitDepth()),
                    toneMap.alternateProfile(),
                    toneMap.alternateLightLevel()));
        }
        for (var item : file.auxiliariesOf(primary.id())) {
            var type = item.property(HeifProperty.AuxiliaryType.class);
            if (type == null || !type.urn().equals(AppleGainMaps.URN)) {
                continue;
            }
            var xmp = new ArrayList<XmpPacket>();
            xmp.add(packet(file.xmpOf(source, item, limits), limits));
            xmp.add(packet(file.xmpOf(source, primary, limits), limits));
            var still = StillDecoder.decode(source, file, item, limits, options.highBitDepth());
            return AppleGainMaps.convert(unchanneled(still.picture(), options.highBitDepth()),
                    exif(source, file, primary, limits), xmp);
        }
        return Optional.empty();
    }

    /**
     * {@return a parsed XMP packet, or {@code null} when absent, invalid or above the limits}
     */
    private static XmpPacket packet(byte[] xmp, MediaLimits limits) {
        if (xmp == null) {
            return null;
        }
        try {
            return XmpPackets.parse(xmp, limits);
        } catch (MediaException exception) {
            return null;
        }
    }

    /**
     * Lists the auxiliary images of the primary image of a HEIC file, those this decoder reconstructs.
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
        var file = HeifFile.parse(source, limits, false);
        var foreign = foreign(source, file, limits);
        if (foreign != null) {
            return foreign.auxiliaryImages(source, limits);
        }
        return listed(source, file, limits).stream().map(Listed::description).toList();
    }

    /**
     * Decodes an auxiliary image of the primary image of a HEIC file.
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
        var file = HeifFile.parse(source, limits, false, options.dataReferences());
        var foreign = foreign(source, file, limits);
        if (foreign != null) {
            return foreign.decodeAuxiliaryImage(source, index, options);
        }
        var listed = listed(source, file, limits);
        if (index < 0 || index >= listed.size()) {
            return null;
        }
        var item = listed.get(index).item();
        var still = StillDecoder.decode(source, file, item, limits, options.highBitDepth());
        var picture = still.picture();
        var icc = item.property(HeifProperty.ColorIcc.class);
        var profile = icc == null ? null : icc.profile();
        Optional<ColorProfile> colorProfile;
        if (picture instanceof ChannelPicture channels) {
            colorProfile = HeifPictures.colorProfile(profile, channels, Colors.override(Colors.MIAF_DEFAULT, item));
            if (!options.keepChannels()) {
                picture = packed(channels, options.highBitDepth());
                if (channels.layout().colorModel() == ColorModel.CMYK) {
                    colorProfile = Optional.empty();
                }
            }
        } else {
            colorProfile = HeifPictures.colorProfile(profile, picture);
        }
        return new DecodedImage(picture, ImageFormat.HEIC, still.geometry().orientation(), picture.width(),
                picture.height(), Optional.ofNullable(profile == null ? null : profile.clone()), Optional.empty(),
                Optional.empty(), colorProfile);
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
        for (var auxiliary : HeifToneMaps.auxiliaries(source, file, file.primaryItem(), limits, false)) {
            var item = auxiliary.item();
            HeifGeometry geometry;
            try {
                StillDecoder.requireDecodable(item);
                geometry = geometry(source, file, item, limits);
            } catch (MediaException exception) {
                continue;
            }
            result.add(new Listed(item, new AuxiliaryImage(result.size(), auxiliary.type(), auxiliary.identifier(),
                    geometry.width(), geometry.height())));
        }
        return result;
    }

    /**
     * Opens a HEIC file as an animation.
     *
     * @param source the file
     * @param options the limits and the bit depth choice
     * @return the reader: the sequence when the file has an HEVC or AVC color track, otherwise the
     * shown still image as one frame shown for zero microseconds and played once; both can seek
     * @throws IOException if reading the source fails
     * @throws MediaException if the content cannot be handled
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static AnimationReader openAnimation(MediaSource source, ImageDecoderOptions options)
            throws IOException, MediaException, InterruptedException {
        var input = Input.of(source);
        var limits = options.limits();
        var highBitDepth = options.highBitDepth();
        var file = HeifFile.parse(source, limits, false);
        var foreign = foreign(input, file, limits);
        if (foreign != null) {
            return foreign.openAnimation(source, options);
        }
        if (file.hasMovie() && hasColorTrack(input, file, limits)) {
            return new SequenceReader(source, file, limits, highBitDepth);
        }
        var primary = primary(file);
        var info = stillInfo(input, file, shown(file, primary), limits);
        var frame = new IoSupplier<Picture, MediaException>() {
            private Picture decoded;

            @Override
            public Picture get() throws IOException, MediaException, InterruptedException {
                if (decoded == null) {
                    var picture = decodeShown(input, file, primary, limits, highBitDepth, null).picture();
                    if (picture instanceof ChannelPicture channels) {
                        decoded = packed(channels, highBitDepth);
                    } else {
                        decoded = picture instanceof Yuv16Picture || picture instanceof Rgba16Picture
                                ? ImageOps.toRgba16(picture) : ImageOps.toRgba(picture);
                    }
                }
                return decoded;
            }
        };
        return SeekableAnimationReader.of(() -> new StillReader(info.width(), info.height(), frame));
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
         * Creates the reader.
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

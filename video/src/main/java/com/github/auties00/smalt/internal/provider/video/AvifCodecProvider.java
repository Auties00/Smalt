package com.github.auties00.smalt.internal.provider.video;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.AnimationReader;
import com.github.auties00.smalt.image.AnimationWriter;
import com.github.auties00.smalt.image.DecodedImage;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.ImageEncoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.ImageInfo;
import com.github.auties00.smalt.image.PageReader;
import com.github.auties00.smalt.image.PageWriter;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.DataReferenceResolver;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.io.MemoryMediaSource;
import com.github.auties00.smalt.spi.ImageCodecProvider;
import com.github.auties00.smalt.image.avif.AvifDecoder;
import com.github.auties00.smalt.image.avif.AvifEncoder;
import com.github.auties00.smalt.image.avif.AvifEncoderOptions;
import com.github.auties00.smalt.image.avif.internal.AvifPageWriter;
import com.github.auties00.smalt.image.avif.internal.AvifStillEncoder;
import com.github.auties00.smalt.internal.check.LosslessDepth;
import com.github.auties00.smalt.internal.codec.EncodeMetadata;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

/**
 * Provides {@link AvifDecoder} to {@link Images} for AVIF images and image sequences, and
 * {@link AvifEncoder} for encoding them: still images losslessly or at the requested quality
 * (libavif's default, 60, when the options leave it to the format) with the
 * {@link AvifEncoderOptions#defaults()} otherwise, animations the same way with the requested
 * loop count, and the pages of an image collection the same way as still images.
 */
public final class AvifCodecProvider implements ImageCodecProvider {
    /**
     * Constructs the provider; {@link java.util.ServiceLoader} calls this constructor.
     */
    public AvifCodecProvider() {
    }

    @Override
    public boolean decodes(ImageFormat format) {
        return format == ImageFormat.AVIF;
    }

    @Override
    public ImageInfo probe(MediaSource source) throws IOException, MediaException, InterruptedException {
        return AvifDecoder.probe(source);
    }

    @Override
    public DecodedImage decode(MediaSource source, ImageDecoderOptions options) throws IOException, MediaException,
            InterruptedException {
        return AvifDecoder.decode(source, options);
    }

    // TODO: decode through internals generic over the input (the HEIF part of Exceptions S8), so that these two
    // methods need no AssertionError for the failures a source in memory cannot have
    @Override
    public ImageInfo probe(MemoryMediaSource source) throws MediaException {
        try {
            return AvifDecoder.probe(source);
        } catch (IOException | InterruptedException exception) {
            throw new AssertionError("a source in memory neither fails nor waits", exception);
        }
    }

    @Override
    public DecodedImage decode(MemoryMediaSource source, ImageDecoderOptions options) throws MediaException {
        try {
            // the files a data reference names are read only through MediaSource, never from memory
            return AvifDecoder.decode(source, options.toBuilder().dataReferences(DataReferenceResolver.none()).build());
        } catch (IOException | InterruptedException exception) {
            throw new AssertionError("a source in memory neither fails nor waits", exception);
        }
    }

    @Override
    public boolean decodesRegions(ImageFormat format) {
        return true;
    }

    @Override
    public Optional<AnimationReader> openAnimation(MediaSource source, ImageDecoderOptions options) throws IOException,
            MediaException, InterruptedException {
        return Optional.of(AvifDecoder.openAnimation(source, options));
    }

    @Override
    public Optional<PageReader> openPages(MediaSource source, ImageDecoderOptions options) throws IOException,
            MediaException, InterruptedException {
        return Optional.of(AvifDecoder.openPages(source, options));
    }

    @Override
    public boolean encodes(ImageFormat format) {
        return format == ImageFormat.AVIF;
    }

    @Override
    public void encode(Picture picture, ImageFormat format, ImageEncoderOptions options, MediaSink sink)
            throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
                   MediaException.CapacityExceeded, InterruptedException {
        var page = page(picture, options);
        AvifEncoder.encode(page.picture(), page.options(), sink);
    }

    @Override
    public boolean encodesPages(ImageFormat format) {
        return format == ImageFormat.AVIF;
    }

    @Override
    public PageWriter openPageWriter(ImageFormat format, ImageEncoderOptions options, MediaSink sink) {
        return new AvifPageWriter(sink, picture -> page(picture, options));
    }

    /**
     * Prepares a picture for encoding under the generic options: its color converted as they ask, its depth fitted
     * for lossless coding, and the AVIF options with their quality, metadata and color profile.
     *
     * @param picture the picture to encode
     * @param options the generic options
     * @return the page that encodes the picture
     */
    private static AvifStillEncoder.Page page(Picture picture, ImageEncoderOptions options)
            throws MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded {
        var prepared = EncodeMetadata.color(picture, options, EncodeMetadata::rgbOnly);
        picture = prepared.picture();
        if (options.isLossless()) {
            picture = LosslessDepth.fit(picture, 12, "avif");
        }
        var builder = metadata(settings(options).toBuilder(), options);
        if (prepared.profile() != null) {
            builder.colorProfile(prepared.profile());
        }
        return new AvifStillEncoder.Page(picture, builder.build(), List.of());
    }

    @Override
    public boolean encodesAnimation(ImageFormat format) {
        return format == ImageFormat.AVIF;
    }

    @Override
    public AnimationWriter openAnimationWriter(ImageFormat format, int width, int height, ImageEncoderOptions options,
                                               MediaSink sink) throws MediaException.Unsupported.Feature,
            MediaException.LimitExceeded {
        var color = EncodeMetadata.animationColor(options, true);
        var builder = metadata(settings(options).toBuilder().loopCount(options.loopCount()), options);
        if (color.profile() != null) {
            builder.colorProfile(color.profile());
        }
        return color.wrap(AvifEncoder.openAnimationWriter(width, height, builder.build(), sink));
    }

    /**
     * Adds the EXIF block, XMP packet and orientation of the generic options to the AVIF options: the
     * orientation as the {@code irot} and {@code imir} properties and in the EXIF block.
     *
     * @param builder the AVIF options
     * @param options the generic options
     * @return {@code builder}
     */
    private static AvifEncoderOptions.Builder metadata(AvifEncoderOptions.Builder builder,
                                                       ImageEncoderOptions options)
            throws MediaException.Unsupported.Feature {
        builder.orientation(EncodeMetadata.displayOrientation(options));
        EncodeMetadata.exif(options).ifPresent(builder::exif);
        EncodeMetadata.xmp(options).ifPresent(builder::xmp);
        return builder;
    }

    /**
     * Maps the generic encoder options onto the AVIF encoder's.
     *
     * @param options the generic options
     * @return the AVIF options
     */
    private static AvifEncoderOptions settings(ImageEncoderOptions options) {
        if (options.isLossless()) {
            return AvifEncoderOptions.lossless();
        }
        var quality = options.quality();
        return quality.isPresent() ? AvifEncoderOptions.lossy(quality.getAsInt()) : AvifEncoderOptions.defaults();
    }
}

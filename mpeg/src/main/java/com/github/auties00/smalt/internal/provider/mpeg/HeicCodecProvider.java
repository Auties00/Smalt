package com.github.auties00.smalt.internal.provider.mpeg;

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
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.heic.HeicDecoder;
import com.github.auties00.smalt.image.heic.HeicEncoder;
import com.github.auties00.smalt.image.heic.HeicEncoderOptions;
import com.github.auties00.smalt.internal.check.LosslessDepth;
import com.github.auties00.smalt.internal.codec.EncodeMetadata;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.DataReferenceResolver;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.io.MemoryMediaSource;
import com.github.auties00.smalt.spi.ImageCodecProvider;

import java.io.IOException;
import java.util.Optional;

/**
 * Provides {@link HeicDecoder} to {@link Images} for HEIC images and image sequences, and {@link HeicEncoder} for
 * encoding them: still images at the requested quality ({@link HeicEncoderOptions#defaults()} when the options
 * leave it to the format) or, for a lossless request, with {@link HeicEncoderOptions#forLossless()}, which codes
 * RGB pictures as 4:4:4 with the identity matrix, and animations the same way with the requested loop count. A
 * lossless request codes a picture of 11 or 12 bits at 12 bits, and raises {@link MediaException.Unsupported} for a
 * picture deeper than the 12 bits HEIC holds unless its samples are exactly 8-bit.
 */
public final class HeicCodecProvider implements ImageCodecProvider {
    /**
     * Constructs the provider; {@link java.util.ServiceLoader} calls this constructor.
     */
    public HeicCodecProvider() {
    }

    @Override
    public boolean decodes(ImageFormat format) {
        return format == ImageFormat.HEIC;
    }

    @Override
    public ImageInfo probe(MediaSource source) throws IOException, MediaException, InterruptedException {
        return HeicDecoder.probe(source);
    }

    @Override
    public DecodedImage decode(MediaSource source, ImageDecoderOptions options) throws IOException, MediaException,
            InterruptedException {
        return HeicDecoder.decode(source, options);
    }

    // TODO: decode through internals generic over the input (the HEIF part of Exceptions S8), so that these two
    // methods need no AssertionError for the failures a source in memory cannot have
    @Override
    public ImageInfo probe(MemoryMediaSource source) throws MediaException {
        try {
            return HeicDecoder.probe(source);
        } catch (IOException | InterruptedException exception) {
            throw new AssertionError("a source in memory neither fails nor waits", exception);
        }
    }

    @Override
    public DecodedImage decode(MemoryMediaSource source, ImageDecoderOptions options) throws MediaException {
        try {
            // the files a data reference names are read only through MediaSource, never from memory
            return HeicDecoder.decode(source, options.toBuilder().dataReferences(DataReferenceResolver.none()).build());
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
        return Optional.of(HeicDecoder.openAnimation(source, options));
    }

    @Override
    public Optional<PageReader> openPages(MediaSource source, ImageDecoderOptions options) throws IOException,
            MediaException, InterruptedException {
        return Optional.of(HeicDecoder.openPages(source, options));
    }

    @Override
    public boolean encodes(ImageFormat format) {
        return format == ImageFormat.HEIC;
    }

    @Override
    public void encode(Picture picture, ImageFormat format, ImageEncoderOptions options, MediaSink sink)
            throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
                   MediaException.CapacityExceeded, InterruptedException {
        var prepared = EncodeMetadata.color(picture, options, EncodeMetadata::rgbOnly);
        picture = prepared.picture();
        var builder = metadata(settings(options).toBuilder(), options);
        if (options.isLossless()) {
            picture = LosslessDepth.fit(picture, 12, "heic");
            if (picture.bitDepth() > 10) {
                builder.bitDepth(12);
            }
        }
        if (prepared.profile() != null) {
            builder.colorProfile(prepared.profile());
        }
        HeicEncoder.encode(picture, builder.build(), sink);
    }

    @Override
    public boolean encodesAnimation(ImageFormat format) {
        return format == ImageFormat.HEIC;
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
        return color.wrap(HeicEncoder.openAnimationWriter(width, height, builder.build(), sink));
    }

    /**
     * Adds the EXIF block, XMP packet and orientation of the generic options to the HEIC options: the orientation
     * as the {@code irot} and {@code imir} properties and in the EXIF block.
     *
     * @param builder the HEIC options
     * @param options the generic options
     * @return {@code builder}
     */
    private static HeicEncoderOptions.Builder metadata(HeicEncoderOptions.Builder builder,
                                                       ImageEncoderOptions options)
            throws MediaException.Unsupported.Feature {
        builder.orientation(EncodeMetadata.displayOrientation(options));
        EncodeMetadata.exif(options).ifPresent(builder::exif);
        EncodeMetadata.xmp(options).ifPresent(builder::xmp);
        return builder;
    }

    /**
     * Maps the generic encoder options onto the HEIC encoder's.
     *
     * @param options the generic options
     * @return the HEIC options
     */
    private static HeicEncoderOptions settings(ImageEncoderOptions options) {
        if (options.isLossless()) {
            return HeicEncoderOptions.forLossless();
        }
        var quality = options.quality();
        return quality.isPresent() ? HeicEncoderOptions.ofQuality(quality.getAsInt()) : HeicEncoderOptions.defaults();
    }
}

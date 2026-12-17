package com.github.auties00.smalt.internal.provider.image;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.DecodedImage;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.ImageEncoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.ImageInfo;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.PageReader;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.bmp.BmpDecoder;
import com.github.auties00.smalt.image.bmp.BmpEncoder;
import com.github.auties00.smalt.image.bmp.BmpEncoderOptions;
import com.github.auties00.smalt.internal.check.LosslessDepth;
import com.github.auties00.smalt.internal.codec.EncodeMetadata;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.io.MemoryMediaSource;
import com.github.auties00.smalt.spi.ImageCodecProvider;

import java.io.IOException;
import java.util.Objects;
import java.util.Optional;

/**
 * Provides {@link BmpDecoder} and {@link BmpEncoder} to {@link Images} for BMP images.
 *
 * <p>Every bitmap of an OS/2 bitmap array opens as a page. A picture is encoded with the
 * {@link BmpEncoderOptions#defaults()}, whose automatic layout keeps an 8-bit picture lossless, whatever
 * the quality; a lossless request for a deeper picture is honored only when narrowing it to 8 bits loses
 * nothing.
 */
public final class BmpCodecProvider implements ImageCodecProvider {
    /**
     * Constructs the provider; {@link java.util.ServiceLoader} calls this constructor.
     */
    public BmpCodecProvider() {
    }

    @Override
    public boolean decodes(ImageFormat format) {
        return format == ImageFormat.BMP;
    }

    @Override
    public ImageInfo probe(MediaSource source) throws IOException, MediaException, InterruptedException {
        return BmpDecoder.probe(source);
    }

    @Override
    public DecodedImage decode(MediaSource source, ImageDecoderOptions options) throws IOException, MediaException,
            InterruptedException {
        return BmpDecoder.decode(source, options);
    }

    @Override
    public ImageInfo probe(MemoryMediaSource source) throws MediaException, InterruptedException {
        return BmpDecoder.probe(source);
    }

    @Override
    public DecodedImage decode(MemoryMediaSource source, ImageDecoderOptions options)
            throws MediaException, InterruptedException {
        return BmpDecoder.decode(source, options);
    }

    @Override
    public Optional<PageReader> openPages(MediaSource source, ImageDecoderOptions options) throws IOException,
            MediaException, InterruptedException {
        return Optional.of(BmpDecoder.openPages(source, options));
    }

    @Override
    public boolean encodes(ImageFormat format) {
        return format == ImageFormat.BMP;
    }

    @Override
    public void encode(Picture picture, ImageFormat format, ImageEncoderOptions options, MediaSink sink)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(sink, "sink");
        var job = job(picture, options);
        BmpEncoder.encode(job.picture(), job.settings(), sink);
    }

    @Override
    public byte[] encode(Picture picture, ImageFormat format, ImageEncoderOptions options)
            throws MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded, InterruptedException {
        var job = job(picture, options);
        return BmpEncoder.encode(job.picture(), job.settings());
    }

    /**
     * A picture prepared for the BMP encoder, with its settings.
     *
     * @param picture the picture to encode
     * @param settings the encoder settings
     */
    private record Job(Picture picture, BmpEncoderOptions settings) {
    }

    /**
     * Prepares a picture for the BMP encoder: its color, its orientation and its depth.
     *
     * @param picture the picture to encode
     * @param options the encoding options
     * @return the picture and the settings to encode it with
     */
    private static Job job(Picture picture, ImageEncoderOptions options)
            throws MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded {
        var prepared = EncodeMetadata.color(picture, options, EncodeMetadata::rgbOnly);
        picture = EncodeMetadata.upright(prepared.picture(), options);
        if (options.isLossless()) {
            picture = LosslessDepth.fit(picture, 8, "bmp");
        }
        var builder = BmpEncoderOptions.builder();
        if (prepared.profile() != null) {
            builder.colorProfile(prepared.profile());
        }
        return new Job(picture, builder.build());
    }
}

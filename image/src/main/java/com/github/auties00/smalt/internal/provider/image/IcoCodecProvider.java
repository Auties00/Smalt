package com.github.auties00.smalt.internal.provider.image;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.DecodedImage;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.ImageEncoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.ImageInfo;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.PageReader;
import com.github.auties00.smalt.image.PageWriter;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.ico.IcoDecoder;
import com.github.auties00.smalt.image.ico.IcoEncoder;
import com.github.auties00.smalt.image.ico.IcoEncoderOptions;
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
 * Provides {@link IcoDecoder} and {@link IcoEncoder} to {@link Images} for icon and cursor files.
 *
 * <p>Decoding returns the largest entry (or the smallest one the size hint accepts), and every
 * entry opens as a page. An encoded picture becomes a one-entry icon at its own size, or, when it
 * is larger than 256 pixels on a side, a 256-pixel square entry it is scaled into; a page writer
 * writes one such entry per page.
 */
public final class IcoCodecProvider implements ImageCodecProvider {
    /**
     * Constructs the provider; {@link java.util.ServiceLoader} calls this constructor.
     */
    public IcoCodecProvider() {
    }

    @Override
    public boolean decodes(ImageFormat format) {
        return format == ImageFormat.ICO;
    }

    @Override
    public ImageInfo probe(MediaSource source) throws IOException, MediaException, InterruptedException {
        return IcoDecoder.probe(source);
    }

    @Override
    public DecodedImage decode(MediaSource source, ImageDecoderOptions options) throws IOException, MediaException,
            InterruptedException {
        return IcoDecoder.decode(source, options);
    }

    @Override
    public ImageInfo probe(MemoryMediaSource source) throws MediaException, InterruptedException {
        return IcoDecoder.probe(source);
    }

    @Override
    public DecodedImage decode(MemoryMediaSource source, ImageDecoderOptions options)
            throws MediaException, InterruptedException {
        return IcoDecoder.decode(source, options);
    }

    @Override
    public Optional<PageReader> openPages(MediaSource source, ImageDecoderOptions options) throws IOException,
            MediaException, InterruptedException {
        return Optional.of(IcoDecoder.openPages(source, options));
    }

    @Override
    public boolean encodes(ImageFormat format) {
        return format == ImageFormat.ICO;
    }

    @Override
    public void encode(Picture picture, ImageFormat format, ImageEncoderOptions options, MediaSink sink)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(sink, "sink");
        var prepared = prepare(picture, options);
        IcoEncoder.encode(prepared, settings(prepared), sink);
    }

    @Override
    public byte[] encode(Picture picture, ImageFormat format, ImageEncoderOptions options)
            throws MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded, InterruptedException {
        var prepared = prepare(picture, options);
        return IcoEncoder.encode(prepared, settings(prepared));
    }

    /**
     * Prepares a picture for the ICO encoder: its color, its orientation and its depth.
     *
     * @param picture the picture to encode
     * @param options the encoding options
     * @return the picture to encode
     */
    private static Picture prepare(Picture picture, ImageEncoderOptions options)
            throws MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded {
        picture = EncodeMetadata.upright(EncodeMetadata.color(picture, options, (profile, coded) -> false).picture(),
                options);
        if (options.isLossless()) {
            picture = LosslessDepth.fit(picture, 8, "ico");
        }
        return picture;
    }

    /**
     * {@return the ICO settings of a prepared picture: one entry, scaled to 256 pixels when larger}
     *
     * @param picture the prepared picture
     */
    private static IcoEncoderOptions settings(Picture picture) {
        return picture.width() > 256 || picture.height() > 256
                ? IcoEncoderOptions.builder().sizes(256).build()
                : IcoEncoderOptions.defaults();
    }

    @Override
    public boolean encodesPages(ImageFormat format) {
        return format == ImageFormat.ICO;
    }

    @Override
    public PageWriter openPageWriter(ImageFormat format, ImageEncoderOptions options, MediaSink sink) {
        return new IcoPageWriter(sink, options);
    }
}

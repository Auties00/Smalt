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
import com.github.auties00.smalt.image.tiff.TiffDecoder;
import com.github.auties00.smalt.image.tiff.TiffEncoder;
import com.github.auties00.smalt.image.tiff.TiffEncoderOptions;
import com.github.auties00.smalt.internal.codec.EncodeMetadata;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.io.MemoryMediaSource;
import com.github.auties00.smalt.spi.ImageCodecProvider;

import java.io.IOException;
import java.util.Objects;
import java.util.Optional;

/**
 * Provides {@link TiffDecoder} and {@link TiffEncoder} to {@link Images} for TIFF images.
 *
 * <p>Every TIFF opens as pages; an encoded picture is written with
 * {@link TiffEncoderOptions#defaults()} (LZW with the horizontal predictor), the quality being
 * irrelevant to a lossless format, and the pages of a page writer likewise, one directory each.
 */
public final class TiffCodecProvider implements ImageCodecProvider {
    /**
     * Constructs the provider; {@link java.util.ServiceLoader} calls this constructor.
     */
    public TiffCodecProvider() {
    }

    @Override
    public boolean decodes(ImageFormat format) {
        return format == ImageFormat.TIFF;
    }

    @Override
    public ImageInfo probe(MediaSource source) throws IOException, MediaException, InterruptedException {
        return TiffDecoder.probe(source);
    }

    @Override
    public DecodedImage decode(MediaSource source, ImageDecoderOptions options) throws IOException, MediaException,
            InterruptedException {
        return TiffDecoder.decode(source, options);
    }

    @Override
    public ImageInfo probe(MemoryMediaSource source) throws MediaException, InterruptedException {
        return TiffDecoder.probe(source);
    }

    @Override
    public DecodedImage decode(MemoryMediaSource source, ImageDecoderOptions options)
            throws MediaException, InterruptedException {
        return TiffDecoder.decode(source, options);
    }

    @Override
    public boolean decodesRegions(ImageFormat format) {
        return true;
    }

    @Override
    public Optional<PageReader> openPages(MediaSource source, ImageDecoderOptions options) throws IOException,
            MediaException, InterruptedException {
        return Optional.of(TiffDecoder.openPages(source, options));
    }

    @Override
    public boolean encodes(ImageFormat format) {
        return format == ImageFormat.TIFF;
    }

    @Override
    public void encode(Picture picture, ImageFormat format, ImageEncoderOptions options, MediaSink sink)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(sink, "sink");
        var prepared = EncodeMetadata.color(picture, options, EncoderMetadata::recordsCoded);
        TiffEncoder.encode(prepared.picture(), EncoderMetadata.tiff(TiffEncoderOptions.defaults(), options, prepared),
                sink);
    }

    @Override
    public byte[] encode(Picture picture, ImageFormat format, ImageEncoderOptions options)
            throws MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded, InterruptedException {
        var prepared = EncodeMetadata.color(picture, options, EncoderMetadata::recordsCoded);
        return TiffEncoder.encode(prepared.picture(),
                EncoderMetadata.tiff(TiffEncoderOptions.defaults(), options, prepared));
    }

    @Override
    public boolean encodesPages(ImageFormat format) {
        return format == ImageFormat.TIFF;
    }

    @Override
    public PageWriter openPageWriter(ImageFormat format, ImageEncoderOptions options, MediaSink sink) {
        return new TiffPageWriter(sink, options);
    }
}

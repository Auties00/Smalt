package com.github.auties00.smalt.internal.provider.video;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.image.AnimationReader;
import com.github.auties00.smalt.image.AuxiliaryImage;
import com.github.auties00.smalt.image.DecodedImage;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.ImageInfo;
import com.github.auties00.smalt.image.PageReader;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.gainmap.GainMap;
import com.github.auties00.smalt.image.avif.AvifDecoder;
import com.github.auties00.smalt.image.avif.internal.AvifFiles;
import com.github.auties00.smalt.internal.heif.HeifFile;
import com.github.auties00.smalt.internal.heif.HeifImageCodec;
import com.github.auties00.smalt.internal.heif.HeifItem;
import com.github.auties00.smalt.internal.io.Input;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.io.MediaSource;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

/**
 * Provides the AVIF decoder to the HEIF decoders of the other artifacts, for the AV1-coded images.
 */
public final class AvifImageCodec implements HeifImageCodec {
    /**
     * Constructs the codec; {@link java.util.ServiceLoader} calls this constructor.
     */
    public AvifImageCodec() {
    }

    @Override
    public ImageFormat format() {
        return ImageFormat.AVIF;
    }

    @Override
    public <X extends Exception, Y extends Exception> ImageInfo probe(Input<X, Y, ?> source, MediaLimits limits)
            throws X, MediaException, Y, InterruptedException {
        try (var _ = ParallelBands.operation()) {
            return AvifFiles.probe(source, limits);
        }
    }

    @Override
    public <X extends Exception, Y extends Exception> DecodedImage decode(Input<X, Y, ?> source,
                                                                          ImageDecoderOptions options)
            throws X, MediaException, Y, InterruptedException {
        try (var _ = ParallelBands.operation()) {
            return AvifFiles.decode(source, options);
        }
    }

    @Override
    public AnimationReader openAnimation(MediaSource source, ImageDecoderOptions options)
            throws IOException, MediaException, InterruptedException {
        return AvifDecoder.openAnimation(source, options);
    }

    @Override
    public PageReader openPages(MediaSource source, ImageDecoderOptions options)
            throws IOException, MediaException, InterruptedException {
        return AvifDecoder.openPages(source, options);
    }

    @Override
    public <X extends Exception, Y extends Exception> Optional<GainMap> decodeGainMap(Input<X, Y, ?> source,
                                                                                      ImageDecoderOptions options)
            throws X, MediaException, Y, InterruptedException {
        try (var _ = ParallelBands.operation()) {
            return AvifFiles.decodeGainMap(source, options);
        }
    }

    @Override
    public <X extends Exception, Y extends Exception> List<AuxiliaryImage> auxiliaryImages(Input<X, Y, ?> source,
                                                                                           MediaLimits limits)
            throws X, MediaException, Y {
        try (var _ = ParallelBands.operation()) {
            return List.copyOf(AvifFiles.auxiliaryImages(source, limits));
        }
    }

    @Override
    public <X extends Exception, Y extends Exception> DecodedImage decodeAuxiliaryImage(Input<X, Y, ?> source,
                                                                                        int index,
                                                                                        ImageDecoderOptions options)
            throws X, MediaException, Y, InterruptedException {
        try (var _ = ParallelBands.operation()) {
            return AvifFiles.decodeAuxiliaryImage(source, index, options);
        }
    }

    @Override
    public boolean showsSequence(HeifFile file) {
        return AvifFiles.showsSequence(file);
    }

    @Override
    public <X extends Exception, Y extends Exception> void requireDecodable(Input<X, Y, ?> source, HeifFile file,
                                                                            HeifItem item, MediaLimits limits)
            throws X, MediaException, Y {
        try (var _ = ParallelBands.operation()) {
            AvifFiles.requireDecodable(source, file, item, limits);
        }
    }

    @Override
    public <X extends Exception, Y extends Exception> ImageInfo probe(Input<X, Y, ?> source, HeifFile file,
                                                                      HeifItem item, MediaLimits limits)
            throws X, MediaException, Y {
        try (var _ = ParallelBands.operation()) {
            return AvifFiles.probeItem(source, file, item, limits);
        }
    }

    @Override
    public <X extends Exception, Y extends Exception> DecodedImage decode(Input<X, Y, ?> source, HeifFile file,
                                                                          HeifItem item, ImageDecoderOptions options)
            throws X, MediaException, Y, InterruptedException {
        try (var _ = ParallelBands.operation()) {
            return AvifFiles.decodeItem(source, file, item, options);
        }
    }

    @Override
    public <X extends Exception, Y extends Exception> Picture reconstructInput(Input<X, Y, ?> source, HeifFile file,
                                                                               HeifItem item, MediaLimits limits,
                                                                               boolean highBitDepth, int depth)
            throws X, MediaException, Y, InterruptedException {
        return AvifFiles.reconstructInput(source, file, item, limits, highBitDepth, depth);
    }
}

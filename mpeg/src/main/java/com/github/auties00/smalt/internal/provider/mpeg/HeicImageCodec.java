package com.github.auties00.smalt.internal.provider.mpeg;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.AnimationReader;
import com.github.auties00.smalt.image.AuxiliaryImage;
import com.github.auties00.smalt.image.DecodedImage;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.ImageInfo;
import com.github.auties00.smalt.image.PageReader;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.gainmap.GainMap;
import com.github.auties00.smalt.image.heic.HeicDecoder;
import com.github.auties00.smalt.image.heic.internal.HeicFiles;
import com.github.auties00.smalt.image.heic.internal.StillDecoder;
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
 * Provides the HEIC decoder to the HEIF decoders of the other artifacts, for the images coded with HEVC, AVC,
 * JPEG, JPEG 2000 or as uncompressed samples.
 */
public final class HeicImageCodec implements HeifImageCodec {
    /**
     * Constructs the codec; {@link java.util.ServiceLoader} calls this constructor.
     */
    public HeicImageCodec() {
    }

    @Override
    public ImageFormat format() {
        return ImageFormat.HEIC;
    }

    @Override
    public <X extends Exception, Y extends Exception> ImageInfo probe(Input<X, Y, ?> source, MediaLimits limits)
            throws X, MediaException, Y, InterruptedException {
        try (var _ = ParallelBands.operation()) {
            return HeicFiles.probe(source, limits);
        }
    }

    @Override
    public <X extends Exception, Y extends Exception> DecodedImage decode(Input<X, Y, ?> source,
                                                                          ImageDecoderOptions options)
            throws X, MediaException, Y, InterruptedException {
        try (var _ = ParallelBands.operation()) {
            return HeicFiles.decode(source, options);
        }
    }

    @Override
    public AnimationReader openAnimation(MediaSource source, ImageDecoderOptions options)
            throws IOException, MediaException, InterruptedException {
        return HeicDecoder.openAnimation(source, options);
    }

    @Override
    public PageReader openPages(MediaSource source, ImageDecoderOptions options)
            throws IOException, MediaException, InterruptedException {
        return HeicDecoder.openPages(source, options);
    }

    @Override
    public <X extends Exception, Y extends Exception> Optional<GainMap> decodeGainMap(Input<X, Y, ?> source,
                                                                                      ImageDecoderOptions options)
            throws X, MediaException, Y, InterruptedException {
        try (var _ = ParallelBands.operation()) {
            return HeicFiles.decodeGainMap(source, options);
        }
    }

    @Override
    public <X extends Exception, Y extends Exception> List<AuxiliaryImage> auxiliaryImages(Input<X, Y, ?> source,
                                                                                           MediaLimits limits)
            throws X, MediaException, Y {
        try (var _ = ParallelBands.operation()) {
            return List.copyOf(HeicFiles.auxiliaryImages(source, limits));
        }
    }

    @Override
    public <X extends Exception, Y extends Exception> DecodedImage decodeAuxiliaryImage(Input<X, Y, ?> source,
                                                                                        int index,
                                                                                        ImageDecoderOptions options)
            throws X, MediaException, Y, InterruptedException {
        try (var _ = ParallelBands.operation()) {
            return HeicFiles.decodeAuxiliaryImage(source, index, options);
        }
    }

    @Override
    public boolean showsSequence(HeifFile file) {
        return HeicFiles.showsSequence(file);
    }

    @Override
    public <X extends Exception, Y extends Exception> void requireDecodable(Input<X, Y, ?> source, HeifFile file,
                                                                            HeifItem item, MediaLimits limits)
            throws MediaException.Unsupported.Feature {
        HeicFiles.requireDecodable(item);
    }

    @Override
    public <X extends Exception, Y extends Exception> ImageInfo probe(Input<X, Y, ?> source, HeifFile file,
                                                                      HeifItem item, MediaLimits limits)
            throws X, MediaException, Y {
        try (var _ = ParallelBands.operation()) {
            return HeicFiles.probeItem(source, file, item, limits);
        }
    }

    @Override
    public <X extends Exception, Y extends Exception> DecodedImage decode(Input<X, Y, ?> source, HeifFile file,
                                                                          HeifItem item, ImageDecoderOptions options)
            throws X, MediaException, Y, InterruptedException {
        try (var _ = ParallelBands.operation()) {
            return HeicFiles.decodeItem(source, file, item, options);
        }
    }

    @Override
    public <X extends Exception, Y extends Exception> Picture reconstructInput(Input<X, Y, ?> source, HeifFile file,
                                                                               HeifItem item, MediaLimits limits,
                                                                               boolean highBitDepth, int depth)
            throws X, MediaException, Y, InterruptedException {
        return StillDecoder.reconstructInput(source, file, item, limits, highBitDepth, depth);
    }
}

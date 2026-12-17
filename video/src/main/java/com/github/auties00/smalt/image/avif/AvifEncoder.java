/* Ports libavif (src/write.c: the file layout and the quality scale of avifEncoderAddImage and
   avifEncoderFinish). Copyright 2019 Joe Drago; BSD 2-Clause License. Modified for Smalt. */
package com.github.auties00.smalt.image.avif;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.AnimationWriter;
import com.github.auties00.smalt.image.PageWriter;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.gainmap.GainMap;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.image.avif.internal.AvifAnimationWriter;
import com.github.auties00.smalt.image.avif.internal.AvifPageWriter;
import com.github.auties00.smalt.image.avif.internal.AvifStillEncoder;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Encodes AVIF images: still pictures as AV1 image items, and animations as AV1 image sequences.
 *
 * <p>A still picture is coded as one AV1 key frame at a constant quality, searched for the
 * smallest rate at that quality (the intra modes, chroma-from-luma, filter intra, every transform
 * size and type, the partitions down to 4x4 and the in-loop filters). The file holds the color
 * item and, for a picture with transparency, an alpha auxiliary item coded as a monochrome AV1
 * image; its properties describe the size, bit depth, color (an {@code nclx} description and an
 * optional ICC profile), the display orientation and, for high dynamic range content, the content
 * light level and mastering display. Pictures wider or taller than 8192 samples, or any picture
 * when the options ask for it, are split into an image grid of separately coded images. Exif and
 * XMP metadata become items that describe the primary item.
 *
 * <p>The options also add thumbnails ({@link AvifEncoderOptions#thumbnailSizes()}), code the color
 * image as a layered, progressive AV1 image ({@link AvifEncoderOptions#layers()}), code a 16-bit
 * picture as two images that an AVIF 1.2 sample transform item recombines
 * ({@link AvifEncoderOptions#bitDepthExtension()}), and write a single picture in the low-overhead
 * {@code mini} format ({@link AvifEncoderOptions#lowOverhead()}). Auxiliary images such as depth maps
 * go with a picture through {@link #encode(Picture, List, AvifEncoderOptions)}, and several pictures
 * make an image collection through {@link #encode(List, AvifEncoderOptions)} and
 * {@link #openPageWriter(AvifEncoderOptions, MediaSink)}.
 *
 * <p>Planar pictures are coded in their own chroma format, bit depth and color description
 * unless the options ask for others; RGB pictures are converted with the options' color
 * description, to 4:2:0 for lossy coding and to 4:4:4 in the identity matrix for lossless coding.
 *
 * <p>Encoding runs on the module's shared helper threads, the calling thread taking part, unless
 * the options ask for one thread; the file does not depend on the threading.
 *
 * @implNote This implementation follows libavif's {@code src/write.c} for the file layout and the
 * quality scale, and codes the AV1 images with the module's intra-only encoder, a port of libaom's
 * all-intra mode decisions.
 */
public final class AvifEncoder {
    /**
     * Prevents instantiation.
     */
    private AvifEncoder() {
        throw new AssertionError();
    }

    /**
     * Encodes a picture as an AVIF file with the {@link AvifEncoderOptions#defaults()}.
     *
     * @param picture the image to encode
     * @return the AVIF file
     * @throws MediaException.Unsupported if the picture's color description cannot be coded
     * @throws MediaException.LimitExceeded if the picture exceeds the default limits
     * @throws MediaException.CapacityExceeded if the picture needs a grid of more than 256 images per side, or the file
     * would exceed 2 GiB
     * @throws InterruptedException if the thread is interrupted
     * @see #encode(Picture, AvifEncoderOptions)
     */
    public static byte[] encode(Picture picture)
            throws MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
                    InterruptedException {
        try {
            return encode(picture, AvifEncoderOptions.defaults());
        } catch (MediaException.Malformed exception) {
            throw new AssertionError("the default options carry no color profile", exception);
        }
    }

    /**
     * Encodes a picture as an AVIF file.
     *
     * <p>An {@link com.github.auties00.smalt.image.RgbaPicture} or
     * {@link com.github.auties00.smalt.image.Rgba16Picture} contributes an alpha item only when it
     * reports alpha and is not fully opaque; so does a planar picture with an alpha plane.
     *
     * @param picture the image to encode
     * @param options the encoder settings
     * @return the AVIF file
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.Unsupported if the picture's color description cannot be coded
     * @throws MediaException.LimitExceeded if the picture exceeds the options' limits
     * @throws MediaException.CapacityExceeded if the picture needs a grid of more than 256 images per side, or the file
     * would exceed 2 GiB
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] encode(Picture picture, AvifEncoderOptions options)
            throws MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(picture, "picture");
        Objects.requireNonNull(options, "options");
        try (var _ = ParallelBands.operation()) {
            LimitChecks.checkPictureLimits(options.limits(), picture.width(), picture.height());
            return AvifStillEncoder.encode(picture, options);
        }
    }

    /**
     * Encodes a picture as an AVIF file and writes it to a sink, from its position.
     *
     * <p>The bytes written are those {@link #encode(Picture, AvifEncoderOptions)} returns.
     *
     * @param picture the image to encode
     * @param options the encoder settings
     * @param sink the output; not closed
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.Unsupported if the picture's color description cannot be coded
     * @throws MediaException.LimitExceeded if the picture exceeds the options' limits
     * @throws MediaException.CapacityExceeded if the picture needs a grid of more than 256 images per side, or the file
     * would exceed 2 GiB
     * @throws InterruptedException if the thread is interrupted
     */
    public static void encode(Picture picture, AvifEncoderOptions options, MediaSink sink)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(sink, "sink");
        sink.write(encode(picture, options));
    }

    /**
     * Encodes a picture with auxiliary images, such as a depth map, as an AVIF file.
     *
     * <p>The picture is encoded as {@link #encode(Picture, AvifEncoderOptions)} encodes it; each auxiliary
     * image becomes an AV1 image item of its {@linkplain AvifAuxiliaryPicture#type() type}, referencing the
     * picture's color item, as {@link AvifAuxiliaryPicture} describes.
     *
     * @param picture the image to encode
     * @param auxiliaryImages the auxiliary images, in item order
     * @param options the encoder settings, of the auxiliary images too
     * @return the AVIF file
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.Unsupported if a picture's color description cannot be coded
     * @throws MediaException.LimitExceeded if a picture exceeds the options' limits
     * @throws MediaException.CapacityExceeded if a picture needs a grid of more than 256 images per side, or the file
     * would exceed 2 GiB
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] encode(Picture picture, List<AvifAuxiliaryPicture> auxiliaryImages,
                                AvifEncoderOptions options)
            throws MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(picture, "picture");
        Objects.requireNonNull(auxiliaryImages, "auxiliaryImages");
        Objects.requireNonNull(options, "options");
        try (var _ = ParallelBands.operation()) {
            LimitChecks.checkPictureLimits(options.limits(), picture.width(), picture.height());
            for (var auxiliary : auxiliaryImages) {
                LimitChecks.checkPictureLimits(options.limits(), auxiliary.picture().width(), auxiliary.picture().height());
            }
            return AvifStillEncoder.encode(List.of(new AvifStillEncoder.Page(picture, options, auxiliaryImages)),
                    null, null);
        }
    }

    /**
     * Encodes pictures as an AVIF image collection: one master image item per picture, the first the primary
     * image.
     *
     * <p>Every picture is encoded as {@link #encode(Picture, AvifEncoderOptions)} encodes it, with its own alpha
     * and thumbnails and the options' color description, orientation and metadata; the pictures may differ in
     * size, depth and color type. {@link AvifDecoder#openPages(com.github.auties00.smalt.io.MediaSource)} reads
     * them back as pages, and readers that show one image show the first. The low-overhead format holds a single
     * picture only, so {@link AvifEncoderOptions#lowOverhead()} applies to a collection of one.
     *
     * @param pictures the images to encode, at least one
     * @param options the encoder settings of every picture
     * @return the AVIF file
     * @throws IllegalArgumentException if {@code pictures} is empty
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.Unsupported if a picture's color description cannot be coded
     * @throws MediaException.LimitExceeded if a picture exceeds the options' limits
     * @throws MediaException.CapacityExceeded if a picture needs a grid of more than 256 images per side, the file
     * would hold more than 65535 items, or it would exceed 2 GiB
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] encode(List<? extends Picture> pictures, AvifEncoderOptions options)
            throws MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(pictures, "pictures");
        Objects.requireNonNull(options, "options");
        if (pictures.isEmpty()) {
            throw new IllegalArgumentException("an image collection needs at least one picture");
        }
        var pages = new ArrayList<AvifStillEncoder.Page>(pictures.size());
        for (var picture : pictures) {
            Objects.requireNonNull(picture, "picture");
            pages.add(new AvifStillEncoder.Page(picture, options, List.of()));
        }
        return AvifStillEncoder.encodePages(pages);
    }

    /**
     * Encodes pictures as an AVIF image collection and writes it to a sink, from its position.
     *
     * <p>The bytes written are those {@link #encode(List, AvifEncoderOptions)} returns.
     *
     * @param pictures the images to encode, at least one
     * @param options the encoder settings of every picture
     * @param sink the output; not closed
     * @throws IllegalArgumentException if {@code pictures} is empty
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.Unsupported if a picture's color description cannot be coded
     * @throws MediaException.LimitExceeded if a picture exceeds the options' limits
     * @throws MediaException.CapacityExceeded if the picture needs a grid of more than 256 images per side, or the file
     * would exceed 2 GiB
     * @throws InterruptedException if the thread is interrupted
     */
    public static void encode(List<? extends Picture> pictures, AvifEncoderOptions options, MediaSink sink)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(sink, "sink");
        sink.write(encode(pictures, options));
    }

    /**
     * Creates a writer that encodes pictures one by one as the pages of an AVIF image collection into a sink.
     *
     * <p>The file is the one {@link #encode(List, AvifEncoderOptions)} writes for the pictures in the order
     * they are written; the writer holds them until it finishes, then encodes them and writes the file to the
     * sink.
     *
     * @param options the encoder settings of every picture
     * @param sink the output, written from its position when the writer finishes; not closed
     * @return the writer, which the caller finishes and closes
     */
    public static PageWriter openPageWriter(AvifEncoderOptions options, MediaSink sink) {
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(sink, "sink");
        return new AvifPageWriter(sink, picture -> new AvifStillEncoder.Page(picture, options, List.of()));
    }

    /**
     * Encodes a picture with its gain map as an AVIF file, with the {@link AvifEncoderOptions#defaults()} for both
     * images.
     *
     * @param picture the picture, the base rendition
     * @param gainMap the gain map of the picture
     * @return the AVIF file
     * @throws IllegalArgumentException if a metadata value is too large for a 32-bit fraction
     * @throws MediaException.Unsupported if the picture's color description cannot be coded
     * @throws MediaException.LimitExceeded if a picture exceeds the default limits
     * @throws MediaException.CapacityExceeded if the picture needs a grid of more than 256 images per side, or the file
     * would exceed 2 GiB
     * @throws InterruptedException if the thread is interrupted
     * @see #encode(Picture, GainMap, AvifEncoderOptions, AvifEncoderOptions)
     */
    public static byte[] encode(Picture picture, GainMap gainMap)
            throws MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
                    InterruptedException {
        try {
            return encode(picture, gainMap, AvifEncoderOptions.defaults(), AvifEncoderOptions.defaults());
        } catch (MediaException.Malformed exception) {
            throw new AssertionError("the default options carry no color profile", exception);
        }
    }

    /**
     * Encodes a picture with its gain map as an AVIF file (ISO/IEC 23008-12 tone map derived image item, with
     * ISO 21496-1 metadata), which readers without gain map support show as the picture alone.
     *
     * <p>The picture is encoded as {@link #encode(Picture, AvifEncoderOptions)} encodes it, and stays the primary
     * item. The gain map image is encoded with {@code gainMapOptions} as a hidden item: monochrome when it is a
     * gray picture, 4:4:4 with the identity matrix otherwise, full range, whatever the chroma format and color of
     * {@code gainMapOptions}, with the orientation of the picture. A tone map item ({@code tmap}) whose payload is
     * a version byte, 0, followed by the binary metadata
     * ({@link com.github.auties00.smalt.image.gainmap.GainMapMetadata#toByteArray()}) derives the alternate
     * rendition from the color item and the gain map item, in that order; it carries the size of the picture, the
     * {@linkplain GainMap#alternateProfile() alternate color} (an {@code nclx} property for a profile with a CICP
     * description, an ICC one otherwise) and the alternate light level, but no orientation, which its two inputs
     * carry, and an alternatives group ({@code altr}) prefers it to the color item. The file gains the
     * {@code tmap} brand.
     *
     * @param picture the picture, the base rendition
     * @param gainMap the gain map of the picture
     * @param options the encoder settings of the picture, including its metadata
     * @param gainMapOptions the encoder settings of the gain map image: quality, speed, bit depth, losslessness and
     * threads
     * @return the AVIF file
     * @throws IllegalArgumentException if a metadata value is too large for a 32-bit fraction
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.Unsupported if the picture's color description cannot be coded
     * @throws MediaException.LimitExceeded if a picture exceeds the limits of its options
     * @throws MediaException.CapacityExceeded if a picture needs a grid of more than 256 images per side, or the file
     * would exceed 2 GiB
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] encode(Picture picture, GainMap gainMap, AvifEncoderOptions options,
                                AvifEncoderOptions gainMapOptions)
            throws MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(picture, "picture");
        Objects.requireNonNull(gainMap, "gainMap");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(gainMapOptions, "gainMapOptions");
        try (var _ = ParallelBands.operation()) {
            LimitChecks.checkPictureLimits(options.limits(), picture.width(), picture.height());
            LimitChecks.checkPictureLimits(gainMapOptions.limits(), gainMap.image().width(), gainMap.image().height());
            return AvifStillEncoder.encode(picture, options, gainMap, gainMapOptions);
        }
    }

    /**
     * Encodes a picture with its gain map as an AVIF file and writes it to a sink, from its position.
     *
     * <p>The bytes written are those {@link #encode(Picture, GainMap, AvifEncoderOptions, AvifEncoderOptions)}
     * returns.
     *
     * @param picture the picture, the base rendition
     * @param gainMap the gain map of the picture
     * @param options the encoder settings of the picture
     * @param gainMapOptions the encoder settings of the gain map image
     * @param sink the output; not closed
     * @throws IllegalArgumentException if a metadata value is too large for a 32-bit fraction
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.Unsupported if the picture's color description cannot be coded
     * @throws MediaException.LimitExceeded if a picture exceeds the limits of its options
     * @throws MediaException.CapacityExceeded if the picture needs a grid of more than 256 images per side, or the file
     * would exceed 2 GiB
     * @throws InterruptedException if the thread is interrupted
     */
    public static void encode(Picture picture, GainMap gainMap, AvifEncoderOptions options,
                              AvifEncoderOptions gainMapOptions, MediaSink sink)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(sink, "sink");
        sink.write(encode(picture, gainMap, options, gainMapOptions));
    }

    /**
     * Creates a writer that encodes an animation as an AVIF image sequence into a sink.
     *
     * <p>The file also holds the first frame as its primary image, for readers that only show still
     * images, and transparent animations carry an alpha sequence. Whether the frames after the
     * first predict from other frames follows {@link AvifEncoderOptions#interFrames()}. The Exif and
     * XMP metadata of the options become items that describe the primary image, as for a still
     * picture.
     *
     * @param width the canvas width, positive
     * @param height the canvas height, positive
     * @param options the encoder settings, including the loop count
     * @param sink the output, written from its position when the writer finishes; not closed
     * @return the writer, which the caller finishes and closes
     * @throws IllegalArgumentException if a dimension is not positive
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.LimitExceeded if the canvas exceeds the options' limits; the writer's {@code finish}
     * throws {@link MediaException.CapacityExceeded} when the file would exceed 2 GiB
     */
    public static AnimationWriter openAnimationWriter(int width, int height, AvifEncoderOptions options,
                                                      MediaSink sink)
            throws MediaException.Malformed, MediaException.LimitExceeded {
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(sink, "sink");
        if (width < 1 || height < 1) {
            throw new IllegalArgumentException("invalid canvas size " + width + "x" + height);
        }
        LimitChecks.checkPictureLimits(options.limits(), width, height);
        return new AvifAnimationWriter(width, height, options, sink);
    }
}

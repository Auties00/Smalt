/* Ports libjpeg-turbo (jpegtran.c, transupp.c). Copyright (C) 1995-2019, Thomas G. Lane, Guido Vollbeding;
   Copyright (C) 2010-2024, D. R. Commander; IJG License. Modified for Smalt. */
package com.github.auties00.smalt.image.jpeg;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.image.jpeg.internal.JpegTranscoder;
import com.github.auties00.smalt.image.ops.Region;
import com.github.auties00.smalt.internal.io.SourceBytes;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.io.MemoryMediaSource;

import java.io.IOException;
import java.util.Objects;

/**
 * Transforms JPEG images losslessly, in the DCT coefficient domain: rotations by multiples of 90
 * degrees, flips, transposition, cropping on MCU boundaries and extension beyond the image, wiping a
 * region, dropping another JPEG image into one, conversion to grayscale, and transcoding between
 * sequential and progressive coding, Huffman coding with standard or optimized tables and arithmetic
 * coding.
 *
 * <p>No pixel is decoded or re-encoded: the quantized coefficients of the source are moved and
 * mirrored block by block, then entropy coded again with the source's quantization tables, so
 * the output loses nothing. Rotating four times by 90 degrees gives back the source's
 * coefficients. Blocks only move whole, so an image whose size is not a multiple of the MCU size
 * (8 or 16 pixels, by its chroma subsampling) has partial MCUs at its right or bottom edge that a
 * flip or rotation cannot move; {@link JpegTransformOptions#trim()} drops them (the default), and
 * {@link JpegTransformOptions#perfect()} rejects such images instead.
 *
 * <p>The source may be baseline, extended or progressive, 8-bit or 12-bit, Huffman or arithmetic
 * coded, gray, YCbCr, RGB, CMYK or YCCK, or of any other number of components (whose meaning JPEG leaves
 * open), with any sampling factors; the output has the source's precision, components and sampling
 * factors, and is Huffman coded (with optimized tables when it is 12-bit) or, on request, arithmetic coded.
 * Every DCT-coded image the {@link JpegDecoder} decodes can be transformed.
 * The marker segments the output keeps (EXIF, XMP, ICC, comments) are chosen by
 * {@link JpegTransformOptions#markerCopy()}; an EXIF thumbnail is transformed with the image and
 * {@link #autoOrient(MediaSource)} resets the EXIF orientation.
 *
 * <p>The secondary images that follow the source's end of image (the gain map of an Ultra HDR, ISO 21496-1 or
 * Apple HDR photo, depth maps, stereo views, every image a Multi-Picture Format index lists) go through the same
 * transformation, each on its own: rotated, flipped and transcoded as the primary image is, with its own marker
 * segments (its gain map metadata among them) and the same {@link JpegTransformOptions#trim()} and
 * {@link JpegTransformOptions#perfect()} rules on its own MCU grid. When the sizes of the base image and its gain
 * map are multiples of their MCU sizes, the transformed gain map covers the transformed base image exactly;
 * otherwise each loses its own partial edge MCUs under {@link JpegTransformOptions#trim()}. The Multi-Picture
 * Format index ({@code APP2 MPF}) and the {@code Item:Length} and {@code Item:Padding} fields of the XMP
 * container directory are rewritten to locate the transformed images. Data the container directory lists after
 * the last image (the video of a Google motion photo), whose items' lengths and paddings add up to the length of
 * the data after the last image, is copied unchanged after the transformed images. A grayscale conversion
 * applies to the primary image only. A crop is carried to each secondary image when it can cover exactly the area
 * of the cropped primary image: the edges of that area, scaled from the transformed primary image to the
 * transformed secondary image, fall on whole pixels of it and its left and top edges on its MCU grid, and the crop
 * neither extends the primary image nor comes with a geometric transform that is not perfect for either image
 * (a gain map of half the size of its base image follows any crop whose edges are even, with MCUs of half the
 * size). The secondary images are left out, and with them the index that locates them, when the transformation
 * wipes or drops an image into the source (which would leave a secondary image revealing the wiped content or
 * describing the replaced one), when it crops in a way a secondary image cannot follow exactly, when the copied
 * marker segments do not include that index, or when an image the index lists is missing or cannot be
 * transformed; under
 * {@link JpegTransformOptions#perfect()} a secondary image the transform is not perfect for fails the
 * transformation instead. When they are left out, together with the data after them, a copied XMP packet of the
 * primary image loses the properties that describe them: the container directory, the {@code hdrgm} properties
 * and the motion photo properties ({@code GCamera:MotionPhoto*} and {@code GCamera:MicroVideo*}).
 *
 * <p>Under {@link JpegTransformOptions#jpegtran()} the output is byte-identical to libjpeg-turbo's
 * {@code jpegtran} given the same transformation, image by image: the primary image is its output with the
 * index fields above rewritten, and each secondary image its output for that image alone. When the secondary images
 * are left out, the primary image also lacks their index segment and the XMP properties that describe them, which
 * {@code jpegtran -copy all} copies. Components that
 * cannot share one interleaved scan (more than four, or an MCU of more than 10 blocks), which {@code jpegtran}
 * refuses to write, are written one scan per component where its scan script would interleave them.
 *
 * <p>This class is thread-safe.
 */
public final class JpegTransforms {
    /**
     * The input, named in failure messages.
     */
    private static final String WHAT = "JPEG stream";

    /**
     * Prevents instantiation.
     */
    private JpegTransforms() {
        throw new AssertionError();
    }

    /**
     * Transforms a JPEG image.
     *
     * @param source the JPEG file
     * @param options the transformation
     * @return the transformed JPEG file
     * @throws IllegalArgumentException if the crop region neither fits the transformed image nor
     * extends it as {@link JpegTransformOptions#crop()} allows, or the wipe region or the dropped
     * image does not fit the image
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the source or the dropped image is not a valid JPEG stream
     * @throws MediaException.Unsupported if the source or the dropped image uses a coding feature
     * the lossless transforms lack (a lossless frame), if
     * {@link JpegTransformOptions#perfect()} is set and the transform is not perfect for the image or for a
     * secondary image it carries, if a grayscale
     * conversion is asked of an
     * image that is not YCbCr or gray, or if the dropped image's precision or sampling differs from the
     * source's
     * @throws MediaException.LimitExceeded if the image or the input exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] transform(MediaSource source, JpegTransformOptions options) throws IOException, MediaException,
            InterruptedException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(options, "options");
        try (var _ = ParallelBands.operation()) {
            return JpegTranscoder.transcode(
                    SourceBytes.readAll(source, options.limits(), true), options);
        }
    }

    /**
     * Transforms a JPEG image in memory, as {@link #transform(MediaSource, JpegTransformOptions)} does.
     *
     * @param source the JPEG file
     * @param options the transformation
     * @return the transformed JPEG file
     * @throws IllegalArgumentException if the crop region neither fits the transformed image nor
     * extends it as {@link JpegTransformOptions#crop()} allows, or the wipe region or the dropped
     * image does not fit the image
     * @throws MediaException.Malformed if the source or the dropped image is not a valid JPEG stream
     * @throws MediaException.Unsupported if the source or the dropped image uses an unsupported coding
     * feature, or the transformation is impossible for it
     * @throws MediaException.LimitExceeded if the image or the input exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] transform(MemoryMediaSource source, JpegTransformOptions options) throws MediaException,
            InterruptedException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(options, "options");
        try (var _ = ParallelBands.operation()) {
            return JpegTranscoder.transcode(SourceBytes.readAll(source, options.limits()), options);
        }
    }

    /**
     * Transforms a JPEG image into a sink.
     *
     * <p>Nothing is written to the sink when the transformation fails.
     *
     * @param source the JPEG file
     * @param sink the destination of the transformed file
     * @param options the transformation
     * @throws IllegalArgumentException if the crop region neither fits the transformed image nor
     * extends it as {@link JpegTransformOptions#crop()} allows, or the wipe region or the dropped
     * image does not fit the image
     * @throws MediaException.Malformed if the source or the dropped image is not a valid JPEG stream
     * @throws MediaException.Unsupported if the source or the dropped image uses an unsupported coding
     * feature, or the transformation is impossible for it
     * @throws MediaException.LimitExceeded if the image or the input exceeds the limits
     * @throws IOException if reading the source or writing the sink fails
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     * @see #transform(MediaSource, JpegTransformOptions)
     */
    public static void transform(MediaSource source, MediaSink sink, JpegTransformOptions options)
            throws IOException, MediaException, InterruptedException {
        Objects.requireNonNull(sink, "sink");
        sink.write(transform(source, options));
    }

    /**
     * Rotates a JPEG image clockwise by a multiple of 90 degrees, under the
     * {@link JpegTransformOptions#defaults()}.
     *
     * @param source the JPEG file
     * @param degrees the angle; negative angles rotate counter-clockwise
     * @return the rotated JPEG file
     * @throws IllegalArgumentException if {@code degrees} is not a multiple of 90
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the source is not a valid JPEG stream
     * @throws MediaException.Unsupported if the source uses an unsupported coding feature
     * @throws MediaException.LimitExceeded if the image or the input exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] rotate(MediaSource source, int degrees) throws IOException, MediaException,
            InterruptedException {
        if (degrees % 90 != 0) {
            throw new IllegalArgumentException("rotation " + degrees + " is not a multiple of 90 degrees");
        }
        return transform(source, JpegTransformOptions.of(Orientation.ofRotation(Math.floorMod(degrees, 360), false)));
    }

    /**
     * Rotates a JPEG image in memory clockwise by a multiple of 90 degrees, as {@link #rotate(MediaSource, int)}
     * does.
     *
     * @param source the JPEG file
     * @param degrees the angle; negative angles rotate counter-clockwise
     * @return the rotated JPEG file
     * @throws IllegalArgumentException if {@code degrees} is not a multiple of 90
     * @throws MediaException.Malformed if the source is not a valid JPEG stream
     * @throws MediaException.Unsupported if the source uses an unsupported coding feature
     * @throws MediaException.LimitExceeded if the image or the input exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] rotate(MemoryMediaSource source, int degrees) throws MediaException, InterruptedException {
        if (degrees % 90 != 0) {
            throw new IllegalArgumentException("rotation " + degrees + " is not a multiple of 90 degrees");
        }
        return transform(source, JpegTransformOptions.of(Orientation.ofRotation(Math.floorMod(degrees, 360), false)));
    }

    /**
     * Mirrors a JPEG image left to right, under the {@link JpegTransformOptions#defaults()}.
     *
     * @param source the JPEG file
     * @return the mirrored JPEG file
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the source is not a valid JPEG stream
     * @throws MediaException.Unsupported if the source uses an unsupported coding feature
     * @throws MediaException.LimitExceeded if the image or the input exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] flipHorizontal(MediaSource source) throws IOException, MediaException, InterruptedException {
        return transform(source, JpegTransformOptions.of(Orientation.FLIP_HORIZONTAL));
    }

    /**
     * Mirrors a JPEG image in memory left to right, as {@link #flipHorizontal(MediaSource)} does.
     *
     * @param source the JPEG file
     * @return the mirrored JPEG file
     * @throws MediaException.Malformed if the source is not a valid JPEG stream
     * @throws MediaException.Unsupported if the source uses an unsupported coding feature
     * @throws MediaException.LimitExceeded if the image or the input exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] flipHorizontal(MemoryMediaSource source) throws MediaException, InterruptedException {
        return transform(source, JpegTransformOptions.of(Orientation.FLIP_HORIZONTAL));
    }

    /**
     * Mirrors a JPEG image top to bottom, under the {@link JpegTransformOptions#defaults()}.
     *
     * @param source the JPEG file
     * @return the mirrored JPEG file
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the source is not a valid JPEG stream
     * @throws MediaException.Unsupported if the source uses an unsupported coding feature
     * @throws MediaException.LimitExceeded if the image or the input exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] flipVertical(MediaSource source) throws IOException, MediaException, InterruptedException {
        return transform(source, JpegTransformOptions.of(Orientation.FLIP_VERTICAL));
    }

    /**
     * Mirrors a JPEG image in memory top to bottom, as {@link #flipVertical(MediaSource)} does.
     *
     * @param source the JPEG file
     * @return the mirrored JPEG file
     * @throws MediaException.Malformed if the source is not a valid JPEG stream
     * @throws MediaException.Unsupported if the source uses an unsupported coding feature
     * @throws MediaException.LimitExceeded if the image or the input exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] flipVertical(MemoryMediaSource source) throws MediaException, InterruptedException {
        return transform(source, JpegTransformOptions.of(Orientation.FLIP_VERTICAL));
    }

    /**
     * Crops a JPEG image losslessly, under the {@link JpegTransformOptions#defaults()}.
     *
     * <p>The top-left corner of the region moves up and left to the nearest MCU boundary, so the
     * output covers the region plus at most one MCU less one pixel on its top and left sides. A
     * region wider or taller than the image extends it with gray instead, as
     * {@link JpegTransformOptions#crop()} describes.
     *
     * @param source the JPEG file
     * @param crop the region to keep
     * @return the cropped JPEG file
     * @throws IllegalArgumentException if the region neither fits the image nor extends it
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the source is not a valid JPEG stream
     * @throws MediaException.Unsupported if the source uses an unsupported coding feature
     * @throws MediaException.LimitExceeded if the image or the input exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] crop(MediaSource source, Region crop) throws IOException, MediaException,
            InterruptedException {
        Objects.requireNonNull(crop, "crop");
        return transform(source, JpegTransformOptions.builder().crop(crop).build());
    }

    /**
     * Crops a JPEG image in memory losslessly, as {@link #crop(MediaSource, Region)} does.
     *
     * @param source the JPEG file
     * @param crop the region to keep
     * @return the cropped JPEG file
     * @throws IllegalArgumentException if the region neither fits the image nor extends it
     * @throws MediaException.Malformed if the source is not a valid JPEG stream
     * @throws MediaException.Unsupported if the source uses an unsupported coding feature
     * @throws MediaException.LimitExceeded if the image or the input exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] crop(MemoryMediaSource source, Region crop) throws MediaException, InterruptedException {
        Objects.requireNonNull(crop, "crop");
        return transform(source, JpegTransformOptions.builder().crop(crop).build());
    }

    /**
     * Clears a region of a JPEG image to neutral gray, keeping the rest losslessly, under the
     * {@link JpegTransformOptions#defaults()}.
     *
     * <p>The region grows to the MCU grid so that it covers every pixel asked.
     *
     * @param source the JPEG file
     * @param region the region to clear
     * @return the wiped JPEG file
     * @throws IllegalArgumentException if the region does not fit the image
     * @throws MediaException.Malformed if the source is not a valid JPEG stream
     * @throws MediaException.Unsupported if the source uses an unsupported coding feature
     * @throws MediaException.LimitExceeded if the image or the input exceeds the limits
     * @throws IOException if reading the source fails
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     * @see JpegTransformOptions#wipe()
     */
    public static byte[] wipe(MediaSource source, Region region) throws IOException, MediaException,
            InterruptedException {
        Objects.requireNonNull(region, "region");
        return transform(source, JpegTransformOptions.builder().wipe(region).build());
    }

    /**
     * Clears a region of a JPEG image in memory to neutral gray, as {@link #wipe(MediaSource, Region)} does.
     *
     * @param source the JPEG file
     * @param region the region to clear
     * @return the wiped JPEG file
     * @throws IllegalArgumentException if the region does not fit the image
     * @throws MediaException.Malformed if the source is not a valid JPEG stream
     * @throws MediaException.Unsupported if the source uses an unsupported coding feature
     * @throws MediaException.LimitExceeded if the image or the input exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] wipe(MemoryMediaSource source, Region region) throws MediaException, InterruptedException {
        Objects.requireNonNull(region, "region");
        return transform(source, JpegTransformOptions.builder().wipe(region).build());
    }

    /**
     * Drops (inserts) another JPEG image into a JPEG image losslessly, under the
     * {@link JpegTransformOptions#defaults()}.
     *
     * <p>The offset moves right and down to the next MCU boundary. When the two images have different
     * quantization tables, the output gets tables that keep both exact.
     *
     * @param source the JPEG file
     * @param image the JPEG file to drop into it
     * @param x the horizontal offset in pixels, not negative
     * @param y the vertical offset in pixels, not negative
     * @return the JPEG file with the image dropped in
     * @throws IllegalArgumentException if an offset is negative or the image does not fit the source
     * at the offset
     * @throws MediaException.Malformed if the source or the image is not a valid JPEG stream
     * @throws MediaException.Unsupported if either uses an unsupported coding feature, or the image's
     * precision or sampling differs from the source's
     * @throws MediaException.LimitExceeded if an image or an input exceeds the limits
     * @throws IOException if reading the source or the image fails
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     * @see JpegTransformOptions#dropImage()
     */
    public static byte[] drop(MediaSource source, MediaSource image, int x, int y) throws IOException, MediaException,
            InterruptedException {
        Objects.requireNonNull(image, "image");
        var bytes = SourceBytes.readAll(image, JpegTransformOptions.defaults().limits(), true);
        return transform(source, JpegTransformOptions.builder().drop(bytes, x, y).build());
    }

    /**
     * Drops (inserts) a JPEG image in memory into another JPEG image in memory losslessly, as
     * {@link #drop(MediaSource, MediaSource, int, int)} does.
     *
     * @param source the JPEG file
     * @param image the JPEG file to drop into it
     * @param x the horizontal offset in pixels, not negative
     * @param y the vertical offset in pixels, not negative
     * @return the JPEG file with the image dropped in
     * @throws IllegalArgumentException if an offset is negative or the image does not fit the source
     * at the offset
     * @throws MediaException.Malformed if the source or the image is not a valid JPEG stream
     * @throws MediaException.Unsupported if either uses an unsupported coding feature, or the image's
     * precision or sampling differs from the source's
     * @throws MediaException.LimitExceeded if an image or an input exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] drop(MemoryMediaSource source, MemoryMediaSource image, int x, int y) throws MediaException,
            InterruptedException {
        Objects.requireNonNull(image, "image");
        var bytes = SourceBytes.readAll(image, JpegTransformOptions.defaults().limits());
        return transform(source, JpegTransformOptions.builder().drop(bytes, x, y).build());
    }

    /**
     * Converts a YCbCr JPEG image to grayscale losslessly by dropping its chroma, under the
     * {@link JpegTransformOptions#defaults()}.
     *
     * @param source the JPEG file
     * @return the grayscale JPEG file
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the source is not a valid JPEG stream
     * @throws MediaException.Unsupported if the source is not YCbCr or gray, or uses an unsupported
     * coding feature
     * @throws MediaException.LimitExceeded if the image or the input exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] grayscale(MediaSource source) throws IOException, MediaException, InterruptedException {
        return transform(source, JpegTransformOptions.builder().grayscale(true).build());
    }

    /**
     * Converts a YCbCr JPEG image in memory to grayscale losslessly, as {@link #grayscale(MediaSource)} does.
     *
     * @param source the JPEG file
     * @return the grayscale JPEG file
     * @throws MediaException.Malformed if the source is not a valid JPEG stream
     * @throws MediaException.Unsupported if the source is not YCbCr or gray, or uses an unsupported
     * coding feature
     * @throws MediaException.LimitExceeded if the image or the input exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] grayscale(MemoryMediaSource source) throws MediaException, InterruptedException {
        return transform(source, JpegTransformOptions.builder().grayscale(true).build());
    }

    /**
     * Transcodes a JPEG image to progressive coding, losslessly, under the
     * {@link JpegTransformOptions#defaults()}.
     *
     * @param source the JPEG file
     * @return the progressive JPEG file
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the source is not a valid JPEG stream
     * @throws MediaException.Unsupported if the source uses an unsupported coding feature
     * @throws MediaException.LimitExceeded if the image or the input exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] progressive(MediaSource source) throws IOException, MediaException, InterruptedException {
        return transform(source, JpegTransformOptions.builder().progressive(true).build());
    }

    /**
     * Transcodes a JPEG image in memory to progressive coding, losslessly, as {@link #progressive(MediaSource)}
     * does.
     *
     * @param source the JPEG file
     * @return the progressive JPEG file
     * @throws MediaException.Malformed if the source is not a valid JPEG stream
     * @throws MediaException.Unsupported if the source uses an unsupported coding feature
     * @throws MediaException.LimitExceeded if the image or the input exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] progressive(MemoryMediaSource source) throws MediaException, InterruptedException {
        return transform(source, JpegTransformOptions.builder().progressive(true).build());
    }

    /**
     * Transcodes a JPEG image to sequential coding with optimized Huffman tables, losslessly,
     * under the {@link JpegTransformOptions#defaults()}.
     *
     * @apiNote This also shrinks a sequential file written with the standard tables.
     * @param source the JPEG file
     * @return the sequential JPEG file
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the source is not a valid JPEG stream
     * @throws MediaException.Unsupported if the source uses an unsupported coding feature
     * @throws MediaException.LimitExceeded if the image or the input exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] sequential(MediaSource source) throws IOException, MediaException, InterruptedException {
        return transform(source, JpegTransformOptions.defaults());
    }

    /**
     * Transcodes a JPEG image in memory to sequential coding with optimized Huffman tables, losslessly, as
     * {@link #sequential(MediaSource)} does.
     *
     * @param source the JPEG file
     * @return the sequential JPEG file
     * @throws MediaException.Malformed if the source is not a valid JPEG stream
     * @throws MediaException.Unsupported if the source uses an unsupported coding feature
     * @throws MediaException.LimitExceeded if the image or the input exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] sequential(MemoryMediaSource source) throws MediaException, InterruptedException {
        return transform(source, JpegTransformOptions.defaults());
    }

    /**
     * Rotates or flips a JPEG image losslessly so that it displays upright without its EXIF
     * orientation, then records the normal orientation, under the
     * {@link JpegTransformOptions#defaults()}.
     *
     * <p>The EXIF thumbnail is transformed too. An image without an EXIF orientation, or with the
     * normal one, is only re-encoded.
     *
     * @param source the JPEG file
     * @return the upright JPEG file
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the source is not a valid JPEG stream
     * @throws MediaException.Unsupported if the source uses an unsupported coding feature
     * @throws MediaException.LimitExceeded if the image or the input exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] autoOrient(MediaSource source) throws IOException, MediaException, InterruptedException {
        return autoOrient(source, JpegTransformOptions.defaults());
    }

    /**
     * Rotates or flips a JPEG image in memory losslessly so that it displays upright without its EXIF
     * orientation, as {@link #autoOrient(MediaSource)} does.
     *
     * @param source the JPEG file
     * @return the upright JPEG file
     * @throws MediaException.Malformed if the source is not a valid JPEG stream
     * @throws MediaException.Unsupported if the source uses an unsupported coding feature
     * @throws MediaException.LimitExceeded if the image or the input exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] autoOrient(MemoryMediaSource source) throws MediaException, InterruptedException {
        return autoOrient(source, JpegTransformOptions.defaults());
    }

    /**
     * Rotates or flips a JPEG image losslessly so that it displays upright without its EXIF
     * orientation, then records the normal orientation.
     *
     * <p>The transform comes from the orientation of the first EXIF segment, overriding
     * {@link JpegTransformOptions#transform()}; {@link JpegTransformOptions#resetOrientation()}
     * is set. A crop region of the options applies to the upright image.
     *
     * @param source the JPEG file
     * @param options the other settings of the transformation
     * @return the upright JPEG file
     * @throws IllegalArgumentException if the crop region neither fits the upright image nor extends
     * it as {@link JpegTransformOptions#crop()} allows (which no image that needs a transform
     * allows), the wipe region or the dropped image does not fit it, or the options wipe or drop into
     * an image that is not upright
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the source or the dropped image is not a valid JPEG stream
     * @throws MediaException.Unsupported if the source or the dropped image uses an unsupported coding
     * feature, or the transformation is impossible for it
     * @throws MediaException.LimitExceeded if the image or the input exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] autoOrient(MediaSource source, JpegTransformOptions options) throws IOException,
            MediaException, InterruptedException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(options, "options");
        try (var _ = ParallelBands.operation()) {
            return JpegTranscoder.autoOrient(
                    SourceBytes.readAll(source, options.limits(), true), options);
        }
    }

    /**
     * Rotates or flips a JPEG image in memory losslessly so that it displays upright without its EXIF
     * orientation, as {@link #autoOrient(MediaSource, JpegTransformOptions)} does.
     *
     * @param source the JPEG file
     * @param options the other settings of the transformation
     * @return the upright JPEG file
     * @throws IllegalArgumentException if the crop region neither fits the upright image nor extends
     * it as {@link JpegTransformOptions#crop()} allows (which no image that needs a transform
     * allows), the wipe region or the dropped image does not fit it, or the options wipe or drop into
     * an image that is not upright
     * @throws MediaException.Malformed if the source or the dropped image is not a valid JPEG stream
     * @throws MediaException.Unsupported if the source or the dropped image uses an unsupported coding
     * feature, or the transformation is impossible for it
     * @throws MediaException.LimitExceeded if the image or the input exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] autoOrient(MemoryMediaSource source, JpegTransformOptions options) throws MediaException,
            InterruptedException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(options, "options");
        try (var _ = ParallelBands.operation()) {
            return JpegTranscoder.autoOrient(SourceBytes.readAll(source, options.limits()), options);
        }
    }
}

/* Ports libjpeg-turbo (jpegtran.c, jctrans.c, transupp.c). Copyright (C) 1995-2019, Thomas G. Lane, Guido
   Vollbeding; Copyright (C) 2010-2024, D. R. Commander; IJG License. Modified for Smalt. */
package com.github.auties00.smalt.image.jpeg.internal;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.image.exif.ExifReader;
import com.github.auties00.smalt.image.exif.ExifWriter;
import com.github.auties00.smalt.image.jpeg.JpegMarkerCopy;
import com.github.auties00.smalt.image.jpeg.JpegTransformOptions;
import com.github.auties00.smalt.image.ops.Region;
import com.github.auties00.smalt.internal.io.ByteArrays;
import com.github.auties00.smalt.internal.limits.LimitChecks;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Transforms a JPEG file losslessly: decodes its quantized DCT coefficients, rotates, flips, crops,
 * extends, wipes, replaces or drops them, and writes a new file from them with the source's
 * quantization tables (or, for a drop, tables that also fit the dropped image). Frames of any number of
 * components are transformed, each component on the grid of its own sampling factors; a frame of two or
 * more than four components, which has no color space, is written without a JFIF or Adobe header and with
 * every component on Huffman tables 0, as {@code jpegtran} writes it. The images that follow the primary image
 * (gain maps, depth maps, the other images of a Multi-Picture Format index) are transformed one by one as
 * {@link JpegSecondaries} describes.
 *
 * @implNote This implementation follows the sequence of jpegtran: the marker segments of
 * {@code jcopy_markers_setup}, the parameters of {@code jpeg_copy_critical_parameters} and
 * {@code jtransform_adjust_parameters} (with its update of the EXIF image size), the transform of
 * {@link LosslessTransform} and {@link LosslessEdit}, and the output of {@link CoefficientWriter}.
 */
public final class JpegTranscoder {
    /**
     * The largest data length of a marker segment.
     */
    private static final int MAX_SEGMENT_DATA = 65533;

    /**
     * Prevents instantiation.
     */
    private JpegTranscoder() {
        throw new AssertionError();
    }

    /**
     * Transforms a JPEG file.
     *
     * @param data the file
     * @param options the transformation
     * @return the transformed file
     * @throws IllegalArgumentException if the crop, wipe or drop region does not fit the image
     * @throws MediaException.Malformed if the file or the dropped image is not a valid JPEG stream
     * @throws MediaException.Unsupported if the file or the dropped image uses a coding feature the decoder does not
     * support, or the transformation is impossible for it
     * @throws MediaException.LimitExceeded if the image or the dropped image exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] transcode(byte[] data, JpegTransformOptions options) throws MediaException,
            InterruptedException {
        return transcode(data, options, false);
    }

    /**
     * Transforms a JPEG file so that it displays upright without its EXIF orientation: the
     * transform is the orientation of the file's first EXIF segment, replacing the options' one,
     * and the orientation is reset.
     *
     * @param data the file
     * @param options the other settings of the transformation
     * @return the upright file
     * @throws IllegalArgumentException if the crop region neither fits nor extends the upright image, the wipe region
     * or the dropped image does not fit it, or a wipe or a drop is asked of an image that is not upright
     * @throws MediaException.Malformed if the file or the dropped image is not a valid JPEG stream
     * @throws MediaException.Unsupported if the file or the dropped image uses a coding feature the decoder does not
     * support, or the transformation is impossible for it
     * @throws MediaException.LimitExceeded if the image or the dropped image exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] autoOrient(byte[] data, JpegTransformOptions options) throws MediaException,
            InterruptedException {
        return transcode(data, options, true);
    }

    /**
     * Transforms a JPEG file, taking the transform from its EXIF orientation when asked, with the images that
     * follow its primary image.
     *
     * @param data the file
     * @param options the transformation
     * @param autoOrient whether the transform is the EXIF orientation and the orientation is reset
     * @return the transformed file
     */
    private static byte[] transcode(byte[] data, JpegTransformOptions options, boolean autoOrient) throws MediaException,
            InterruptedException {
        var reader = new JpegReader(data, 0, data.length, options.limits());
        var coefficients = reader.decodeCoefficients();
        if (autoOrient) {
            options = options.toBuilder().transform(ExifReader.orientation(reader.exif())).resetOrientation(true)
                    .build();
        }
        var plan = plan(reader, coefficients, options);
        var secondaryOptions = options.toBuilder().grayscale(false).markerCopy(JpegMarkerCopy.ALL).build();
        var frame = coefficients.frame();
        var secondaries = JpegSecondaries.transform(data, options,
                image -> secondary(image, secondaryOptions, plan, frame.width, frame.height));
        // only a copied XMP segment can describe the images left out
        var leftOut = secondaries == null && options.markerCopy() == JpegMarkerCopy.ALL
                && JpegSecondaries.holdsSecondaries(data, options.limits());
        var primary = write(data, reader, coefficients, options, plan, secondaries, false, leftOut);
        return secondaries == null ? primary : secondaries.assemble(primary);
    }

    /**
     * Transforms a JPEG file holding one image.
     *
     * @param data the file
     * @param options the transformation
     * @param keepIndex whether a copied {@code APP2 MPF} segment is kept as it is
     * @return the transformed image
     */
    private static byte[] image(byte[] data, JpegTransformOptions options, boolean keepIndex) throws MediaException,
            InterruptedException {
        var reader = new JpegReader(data, 0, data.length, options.limits());
        var coefficients = reader.decodeCoefficients();
        return write(data, reader, coefficients, options, plan(reader, coefficients, options), null, keepIndex,
                false);
    }

    /**
     * Transforms an image that follows the primary image, with the transformation of the primary image.
     *
     * <p>Under a crop the image is cropped to the area of the output of the primary image: the edges of that
     * area in the transformed primary image, scaled to the size of the transformed image. The scaled edges must
     * fall on whole pixels and on the MCU grid of the image (the right and bottom edges may instead be those of
     * the image), and the crop must neither extend the primary image nor leave a partial edge MCU of either image
     * in place or trimmed by a geometric transform, so that the cropped image covers exactly what the cropped
     * primary image does; otherwise the image is not carried.
     *
     * @param data the image, as a file of its own
     * @param options the transformation of the images after the primary one
     * @param primary the plan of the transform of the primary image
     * @param primaryWidth the width of the source primary image
     * @param primaryHeight the height of the source primary image
     * @return the transformed image, or {@code null} when a crop cannot be carried to it exactly
     */
    private static byte[] secondary(byte[] data, JpegTransformOptions options, LosslessTransform primary,
                                    int primaryWidth, int primaryHeight) throws MediaException, InterruptedException {
        if (options.crop().isEmpty()) {
            return image(data, options, true);
        }
        var transposed = options.transform().swapsDimensions();
        var fullWidth = transposed ? primaryHeight : primaryWidth;
        var fullHeight = transposed ? primaryWidth : primaryHeight;
        var left = primary.cropLeft();
        var top = primary.cropTop();
        var width = primary.outputWidth();
        var height = primary.outputHeight();
        if (left + width > fullWidth || top + height > fullHeight || !primary.perfect()) {
            return null;
        }
        var reader = new JpegReader(data, 0, data.length, options.limits());
        var coefficients = reader.decodeCoefficients();
        var frame = coefficients.frame();
        var horizontal = scale(left, width, fullWidth, transposed ? frame.height : frame.width);
        var vertical = scale(top, height, fullHeight, transposed ? frame.width : frame.height);
        if (horizontal == null || vertical == null) {
            return null;
        }
        var region = new Region(horizontal[0], vertical[0], horizontal[1], vertical[1]);
        var cropped = options.toBuilder().crop(region).exactCropWidth(true).exactCropHeight(true).build();
        var plan = plan(reader, coefficients, cropped);
        if (!plan.perfect() || plan.cropLeft() != region.x() || plan.cropTop() != region.y()
                || plan.outputWidth() != region.width() || plan.outputHeight() != region.height()) {
            return null;
        }
        return write(data, reader, coefficients, cropped, plan, null, true, false);
    }

    /**
     * Scales a span of the transformed primary image to a transformed image of another size.
     *
     * @param start the start of the span
     * @param length the length of the span
     * @param full the size of the transformed primary image
     * @param size the size of the transformed image
     * @return the start and length of the scaled span, or {@code null} when an edge of it does not fall on a
     * whole pixel or the span vanishes
     */
    private static int[] scale(int start, int length, int full, int size) {
        var end = start + length;
        if ((long) start * size % full != 0 || end != full && (long) end * size % full != 0) {
            return null;
        }
        var scaledStart = (int) ((long) start * size / full);
        var scaledEnd = end == full ? size : (int) ((long) end * size / full);
        return scaledEnd > scaledStart ? new int[]{scaledStart, scaledEnd - scaledStart} : null;
    }

    /**
     * Plans the transform of an image.
     *
     * @param reader the reader of the image
     * @param coefficients the coefficients of the image
     * @param options the transformation
     * @return the plan
     * @throws IllegalArgumentException if the crop region does not fit the image
     * @throws MediaException.Unsupported.Feature if a grayscale conversion is asked of an image that cannot be
     * converted losslessly, or {@link JpegTransformOptions#perfect()} is set and the transform is not perfect for the
     * image
     */
    private static LosslessTransform plan(JpegReader reader, JpegCoefficients coefficients,
                                          JpegTransformOptions options) throws MediaException.Unsupported.Feature {
        var frame = coefficients.frame();
        var colorSpace = reader.colorSpace();
        var frameComponents = frame.components;
        var count = frameComponents.length;
        var grayscale = options.grayscale();
        if (grayscale) {
            var first = frameComponents[0];
            var valid = (colorSpace == JpegColorSpace.YCBCR && count == 3 || colorSpace == JpegColorSpace.GRAY && count == 1)
                    && first.h == frame.hMax && first.v == frame.vMax;
            if (!valid) {
                throw new MediaException.Unsupported.Feature("jpeg grayscale conversion",
                        "only a YCbCr or gray JPEG with full-resolution luma converts to grayscale losslessly");
            }
        }
        var outputCount = grayscale && colorSpace == JpegColorSpace.YCBCR && count == 3 ? 1 : count;
        var samplingX = new int[count];
        var samplingY = new int[count];
        for (var i = 0; i < count; i++) {
            samplingX[i] = frameComponents[i].h;
            samplingY[i] = frameComponents[i].v;
        }
        var crop = options.crop()
                .map(region -> new int[]{region.x(), region.y(), region.width(), region.height()})
                .orElse(null);
        return new LosslessTransform(options.transform(), frame.width, frame.height, samplingX, samplingY,
                outputCount, crop, options.exactCropWidth(), options.exactCropHeight(), options.fill(),
                options.perfect(), options.trim());
    }

    /**
     * Transforms the primary image of a JPEG file.
     *
     * @param data the file
     * @param reader the reader of the file
     * @param coefficients the coefficients of the primary image
     * @param options the transformation
     * @param plan the plan of the transform, from {@link #plan}
     * @param secondaries the images carried after the primary image, whose index the output keeps, or
     * {@code null} for none
     * @param keepIndex whether a copied {@code APP2 MPF} segment is kept as it is when {@code secondaries} is
     * {@code null}; otherwise it is dropped, as the images it locates are not written
     * @param leftOut whether the source holds images or data after the primary image that the output leaves out,
     * whose description a copied XMP segment then loses
     * @return the transformed primary image
     */
    private static byte[] write(byte[] data, JpegReader reader, JpegCoefficients coefficients,
                                JpegTransformOptions options, LosslessTransform plan, JpegSecondaries secondaries,
                                boolean keepIndex, boolean leftOut) throws MediaException, InterruptedException {
        var frame = coefficients.frame();
        var colorSpace = reader.colorSpace();
        var frameComponents = frame.components;
        var count = frameComponents.length;
        var transform = options.transform();
        var grayscale = options.grayscale();
        var outputCount = grayscale && colorSpace == JpegColorSpace.YCBCR && count == 3 ? 1 : count;
        var source = new CoefficientPlane[count];
        for (var i = 0; i < count; i++) {
            var component = frameComponents[i];
            source[i] = new CoefficientPlane(component.paddedBlocksWide, component.paddedBlocksHigh,
                    coefficients.coefficients(i));
        }
        var dropBytes = options.dropImage();
        JpegCoefficients drop = null;
        if (dropBytes.isPresent()) {
            var image = dropBytes.get();
            LimitChecks.checkAllocation(options.limits(), image.length);
            drop = new JpegReader(image, 0, image.length, options.limits()).decodeCoefficients();
            if (drop.frame().precision != frame.precision) {
                throw new MediaException.Unsupported.Feature("jpeg drop precision", "a " + drop.frame().precision
                        + "-bit image cannot be dropped into a " + frame.precision + "-bit one");
            }
        }
        var quantTables = new int[4][];
        var components = new CoefficientWriter.Component[outputCount];
        var planes = plan.execute(source, options.limits());
        var wipe = options.wipe();
        if (wipe.isPresent()) {
            var region = wipe.get();
            LosslessEdit.wipe(planes, plan, new int[]{region.x(), region.y(), region.width(), region.height()},
                    options.fill());
        }
        var transposed = transform.swapsDimensions();
        for (var i = 0; i < outputCount; i++) {
            var component = frameComponents[i];
            var slot = component.quantSelector;
            var table = coefficients.quantization(i).clone();
            if (transposed) {
                for (var row = 0; row < 8; row++) {
                    for (var column = 0; column < row; column++) {
                        var swap = table[row * 8 + column];
                        table[row * 8 + column] = table[column * 8 + row];
                        table[column * 8 + row] = swap;
                    }
                }
            }
            if (quantTables[slot] == null) {
                quantTables[slot] = table;
            } else if (!Arrays.equals(quantTables[slot], table)) {
                throw new MediaException.Unsupported.Feature("jpeg reused quantization slot",
                        "components sharing quantization slot " + slot + " were coded with different tables");
            }
            int id;
            int h;
            int v;
            if (outputCount == 1) {
                id = grayscale ? 1 : component.id;
                h = 1;
                v = 1;
            } else if (transposed) {
                id = component.id;
                h = component.v;
                v = component.h;
            } else {
                id = component.id;
                h = component.h;
                v = component.v;
            }
            var chroma = !grayscale && (colorSpace == JpegColorSpace.YCBCR || colorSpace == JpegColorSpace.YCCK)
                    && (i == 1 || i == 2);
            var huffman = chroma ? 1 : 0;
            components[i] = new CoefficientWriter.Component(id, h, v, slot, huffman, huffman, planes[i],
                    plan.blocksWide(i), plan.blocksHigh(i));
        }
        if (drop != null) {
            var sourceTables = new int[count][];
            for (var i = 0; i < count; i++) {
                sourceTables[i] = coefficients.quantization(i);
            }
            var dropFrame = drop.frame();
            var dropPlanes = new CoefficientPlane[dropFrame.components.length];
            var dropTables = new int[dropPlanes.length][];
            for (var i = 0; i < dropPlanes.length; i++) {
                var component = dropFrame.components[i];
                dropPlanes[i] = new CoefficientPlane(component.paddedBlocksWide, component.paddedBlocksHigh,
                        drop.coefficients(i));
                dropTables[i] = drop.quantization(i);
            }
            LosslessEdit.drop(new LosslessEdit.Image(frame, planes, sourceTables),
                    new LosslessEdit.Image(dropFrame, dropPlanes, dropTables), plan, quantTables, options.dropX(),
                    options.dropY(), options.requantizeDrop());
        }
        var outputSpace = grayscale ? JpegColorSpace.GRAY : colorSpace;
        var segments = segments(data);
        var markers = new ArrayList<MarkerSegment>();
        var jfifSeen = false;
        var jfifMajor = 1;
        var jfifMinor = 1;
        var densityUnit = 0;
        var densityX = 1;
        var densityY = 1;
        var copy = options.markerCopy();
        var indexKept = false;
        var xmpSeen = false;
        for (var segment : segments) {
            var marker = segment.marker();
            var bytes = segment.data();
            if (marker == 0xE0 && bytes.length >= 14 && segment.startsWith("JFIF\0")) {
                jfifSeen = true;
                jfifMajor = bytes[5] & 0xFF;
                jfifMinor = bytes[6] & 0xFF;
                densityUnit = bytes[7] & 0xFF;
                densityX = ByteArrays.u16be(bytes, 8);
                densityY = ByteArrays.u16be(bytes, 10);
            }
            var copied = switch (copy) {
                case NONE -> false;
                case COMMENTS -> marker == 0xFE;
                case ICC -> marker == 0xE2;
                case ALL -> true;
            };
            if (marker == 0xE2 && segment.startsWith("MPF\0")) {
                // the index locates the images after the primary one: kept for the carried images, which
                // JpegSecondaries locates again in the output, and dropped when they are not written
                copied = copied && (secondaries != null ? !indexKept : keepIndex);
                indexKept |= copied;
            } else if (copied && (secondaries != null || leftOut) && !xmpSeen && marker == 0xE1
                    && segment.startsWith("http://ns.adobe.com/xap/1.0/\0")) {
                xmpSeen = true;
                segment = secondaries != null ? secondaries.xmp(segment)
                        : JpegSecondaries.withoutDescription(segment, options.limits());
            }
            if (copied) {
                markers.add(segment);
            }
        }
        var outputMajor = 1;
        var outputMinor = 1;
        var outputUnit = 0;
        var outputX = 1;
        var outputY = 1;
        if (jfifSeen) {
            if (jfifMajor == 1) {
                outputMajor = jfifMajor;
                outputMinor = jfifMinor;
            }
            outputUnit = densityUnit;
            outputX = densityX;
            outputY = densityY;
        }
        var jfif = outputSpace == JpegColorSpace.GRAY || outputSpace == JpegColorSpace.YCBCR;
        var adobe = outputSpace == JpegColorSpace.RGB || outputSpace == JpegColorSpace.CMYK
                || outputSpace == JpegColorSpace.YCCK;
        var adobeTransform = outputSpace == JpegColorSpace.YCCK ? 2 : 0;
        if (!markers.isEmpty() && markers.getFirst().isExif()) {
            jfif = false;
            var resized = plan.outputWidth() != frame.width || plan.outputHeight() != frame.height;
            markers.set(0, editExif(markers.getFirst(), options, resized, plan.outputWidth(), plan.outputHeight()));
        } else {
            for (var i = 0; i < markers.size(); i++) {
                if (markers.get(i).isExif()) {
                    markers.set(i, editExif(markers.get(i), options, false, 0, 0));
                    break;
                }
            }
        }
        var header = new CoefficientWriter.Header(jfif, outputMajor, outputMinor, outputUnit, outputX, outputY, adobe,
                adobeTransform);
        var writer = new CoefficientWriter(plan.outputWidth(), plan.outputHeight(), components, quantTables,
                options.restartInterval(), options.restartRows(), frame.precision);
        return writer.write(header, markers, options.progressive(), options.arithmetic(), options.optimizeHuffman(),
                outputSpace == JpegColorSpace.YCBCR);
    }

    /**
     * Edits a copied EXIF segment: resets its orientation and transforms its thumbnail as the
     * options ask, and records a new image size in its {@code ExifImageWidth} and
     * {@code ExifImageHeight} tags.
     *
     * <p>An edit that fails, or that would not fit a marker segment, is skipped; a thumbnail that
     * cannot be transformed is removed rather than left with the wrong geometry.
     *
     * @param segment the copied segment
     * @param options the transformation
     * @param resized whether to record the new image size
     * @param width the new image width
     * @param height the new image height
     * @return the edited segment
     */
    private static MarkerSegment editExif(MarkerSegment segment, JpegTransformOptions options, boolean resized,
                                          int width, int height) throws InterruptedException {
        var data = segment.data();
        var tiff = Arrays.copyOfRange(data, JpegExif.PREFIX, data.length);
        var edited = tiff;
        try {
            if (options.resetOrientation() && ExifReader.orientation(edited) != Orientation.NORMAL) {
                edited = ExifWriter.withOrientation(edited, Orientation.NORMAL);
            }
            var thumbnailChange = options.transform() != Orientation.NORMAL || options.grayscale();
            if (options.transformThumbnail() && thumbnailChange) {
                var exif = ExifReader.parse(edited);
                var thumbnail = exif.thumbnail();
                if (exif.hasUncompressedThumbnail()) {
                    var updated = UncompressedThumbnail.transform(exif, options.transform(), options.grayscale(),
                            edited[0] == 'I');
                    edited = ExifWriter.rewrite(edited, updated != null ? updated : exif.withoutThumbnail());
                } else if (thumbnail.isPresent()) {
                    var thumbnailOptions = options.toBuilder()
                            .noCrop()
                            .noWipe()
                            .noDrop()
                            .arithmetic(false)
                            .markerCopy(JpegMarkerCopy.NONE)
                            .trim(true)
                            .perfect(false)
                            .resetOrientation(false)
                            .transformThumbnail(false)
                            .restartInterval(0)
                            .build();
                    byte[] transformed;
                    try {
                        transformed = image(thumbnail.get(), thumbnailOptions, false);
                    } catch (MediaException | IllegalArgumentException exception) {
                        transformed = null;
                    }
                    var updated = transformed != null ? exif.withThumbnail(transformed) : exif.withoutThumbnail();
                    edited = ExifWriter.rewrite(edited, updated);
                }
            }
        } catch (MediaException | IllegalArgumentException exception) {
            edited = tiff;
        }
        if (resized) {
            edited = edited == tiff ? tiff.clone() : edited;
            adjustImageSize(edited, width, height);
        }
        if (edited.length + JpegExif.PREFIX > MAX_SEGMENT_DATA) {
            return segment;
        }
        var result = Arrays.copyOf(data, JpegExif.PREFIX + edited.length);
        System.arraycopy(edited, 0, result, JpegExif.PREFIX, edited.length);
        return new MarkerSegment(segment.marker(), result);
    }

    /**
     * Records a new image size in the {@code ExifImageWidth} and {@code ExifImageHeight} tags of
     * the Exif private directory, rewriting each as a single {@code LONG}.
     *
     * @implNote This implementation ports {@code adjust_exif_parameters}, which only follows 16-bit
     * offsets.
     * @param data the EXIF block, starting with its byte-order mark; modified in place
     * @param width the image width
     * @param height the image height
     */
    private static void adjustImageSize(byte[] data, int width, int height) {
        var length = data.length;
        if (length < 12) {
            return;
        }
        boolean motorola;
        if (data[0] == 0x49 && data[1] == 0x49) {
            motorola = false;
        } else if (data[0] == 0x4D && data[1] == 0x4D) {
            motorola = true;
        } else {
            return;
        }
        if (motorola ? data[2] != 0 || data[3] != 0x2A : data[3] != 0 || data[2] != 0x2A) {
            return;
        }
        int first;
        if (motorola) {
            if (data[4] != 0 || data[5] != 0) {
                return;
            }
            first = ByteArrays.u16be(data, 6);
        } else {
            if (data[7] != 0 || data[6] != 0) {
                return;
            }
            first = ByteArrays.u16le(data, 4);
        }
        if (first > length - 2) {
            return;
        }
        var tags = ByteArrays.u16(data, first, !motorola);
        if (tags == 0) {
            return;
        }
        first += 2;
        while (true) {
            if (first > length - 12) {
                return;
            }
            if (ByteArrays.u16(data, first, !motorola) == 0x8769) {
                break;
            }
            if (--tags == 0) {
                return;
            }
            first += 12;
        }
        int offset;
        if (motorola) {
            if (data[first + 8] != 0 || data[first + 9] != 0) {
                return;
            }
            offset = ByteArrays.u16be(data, first + 10);
        } else {
            if (data[first + 11] != 0 || data[first + 10] != 0) {
                return;
            }
            offset = ByteArrays.u16le(data, first + 8);
        }
        if (offset > length - 2) {
            return;
        }
        tags = ByteArrays.u16(data, offset, !motorola);
        if (tags < 2) {
            return;
        }
        offset += 2;
        do {
            if (offset > length - 12) {
                return;
            }
            var tag = ByteArrays.u16(data, offset, !motorola);
            if (tag == 0xA002 || tag == 0xA003) {
                var value = tag == 0xA002 ? width : height;
                if (motorola) {
                    data[offset + 2] = 0;
                    data[offset + 3] = 4;
                    data[offset + 4] = 0;
                    data[offset + 5] = 0;
                    data[offset + 6] = 0;
                    data[offset + 7] = 1;
                    data[offset + 8] = 0;
                    data[offset + 9] = 0;
                    data[offset + 10] = (byte) (value >> 8);
                    data[offset + 11] = (byte) value;
                } else {
                    data[offset + 2] = 4;
                    data[offset + 3] = 0;
                    data[offset + 4] = 1;
                    data[offset + 5] = 0;
                    data[offset + 6] = 0;
                    data[offset + 7] = 0;
                    data[offset + 8] = (byte) value;
                    data[offset + 9] = (byte) (value >> 8);
                    data[offset + 10] = 0;
                    data[offset + 11] = 0;
                }
            }
            offset += 12;
        } while (--tags != 0);
    }

    /**
     * Collects the comment and application segments of a file in order, from the start of the
     * file to its EOI marker, skipping entropy-coded data.
     *
     * @param data the file
     * @return the segments, in file order
     */
    private static List<MarkerSegment> segments(byte[] data) {
        var segments = new ArrayList<MarkerSegment>();
        var length = data.length;
        if (length < 2 || (data[0] & 0xFF) != 0xFF || (data[1] & 0xFF) != 0xD8) {
            return segments;
        }
        var position = 2;
        while (position < length) {
            if ((data[position] & 0xFF) != 0xFF) {
                position++;
                continue;
            }
            while (position < length && (data[position] & 0xFF) == 0xFF) {
                position++;
            }
            if (position >= length) {
                break;
            }
            var marker = data[position++] & 0xFF;
            if (marker == 0xD9) {
                break;
            }
            if (marker == 0 || marker == 0x01 || marker == 0xD8 || marker >= 0xD0 && marker <= 0xD7) {
                continue;
            }
            if (position + 2 > length) {
                break;
            }
            var size = ((data[position] & 0xFF) << 8) | (data[position + 1] & 0xFF);
            if (size < 2 || position + size > length) {
                break;
            }
            if (marker == 0xFE || marker >= 0xE0 && marker <= 0xEF) {
                segments.add(new MarkerSegment(marker, Arrays.copyOfRange(data, position + 2, position + size)));
            }
            position += size;
            if (marker == 0xDA) {
                while (position + 1 < length) {
                    if ((data[position] & 0xFF) == 0xFF) {
                        var next = data[position + 1] & 0xFF;
                        if (next == 0 || next >= 0xD0 && next <= 0xD7) {
                            position += 2;
                            continue;
                        }
                        if (next != 0xFF) {
                            break;
                        }
                    }
                    position++;
                }
            }
        }
        return segments;
    }
}

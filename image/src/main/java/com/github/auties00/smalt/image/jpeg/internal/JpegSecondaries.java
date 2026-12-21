package com.github.auties00.smalt.image.jpeg.internal;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.gainmap.GainMapMetadata;
import com.github.auties00.smalt.image.jpeg.JpegMarkerCopy;
import com.github.auties00.smalt.image.jpeg.JpegTransformOptions;
import com.github.auties00.smalt.internal.codec.XmpPackets;
import com.github.auties00.smalt.internal.io.ByteArrays;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.metadata.XmpPacket;
import com.github.auties00.smalt.metadata.XmpProperty;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Carries the images a JPEG file holds after its primary image (the gain map of an Ultra HDR, ISO 21496-1 or Apple
 * file, a depth map, a stereo view, any image of a Multi-Picture Format index) through a lossless transform: each
 * image is transformed on its own, and the index that locates them, the {@code APP2 MPF} segment or the XMP
 * container directory of the primary image, is rewritten for the transformed sizes. Data the container directory
 * lists after the last image (the video of a Google motion photo) is carried unchanged after the transformed images.
 *
 * <p>Instances are immutable and thread-safe.
 */
final class JpegSecondaries {
    /**
     * Transforms one image that follows the primary image, as a file of its own.
     */
    @FunctionalInterface
    interface Transform {
        /**
         * Transforms an image.
         *
         * @param image the JPEG file to transform
         * @return the transformed image, or {@code null} when it cannot be carried
         * @throws MediaException if the image cannot be transformed
         * @throws InterruptedException if the thread is interrupted
         */
        byte[] apply(byte[] image) throws MediaException, InterruptedException;
    }

    /**
     * The RDF namespace, whose {@code li} elements are the items of the container directory.
     */
    private static final String RDF = "http://www.w3.org/1999/02/22-rdf-syntax-ns#";

    /**
     * The namespace of the Google camera properties, which hold the motion photo ones.
     */
    private static final String CAMERA = "http://ns.google.com/photos/1.0/camera/";

    /**
     * The largest data length of a marker segment.
     */
    private static final int MAX_SEGMENT_DATA = 65533;

    /**
     * The transformed images, in file order, without the primary image.
     */
    private final List<byte[]> images;

    /**
     * Whether a Multi-Picture Format index of the primary image locates the images.
     */
    private final boolean index;

    /**
     * The data the container directory lists after the last image, copied unchanged after the transformed images;
     * empty when there is none.
     */
    private final byte[] trailer;

    /**
     * The bounds of the assembled file.
     */
    private final MediaLimits limits;

    private JpegSecondaries(List<byte[]> images, boolean index, byte[] trailer, MediaLimits limits) {
        this.images = images;
        this.index = index;
        this.trailer = trailer;
        this.limits = limits;
    }

    /**
     * Transforms the images a file holds after its primary image.
     *
     * <p>The images are carried only when the transform neither wipes nor drops (a crop is carried when the
     * transform of each image can crop it to the area of the cropped primary image, and otherwise returns
     * {@code null}), when
     * the output keeps the segment that locates them ({@code APP2 MPF} under {@link JpegMarkerCopy#ICC} or
     * {@link JpegMarkerCopy#ALL}, the XMP container directory under {@link JpegMarkerCopy#ALL}), and when every image
     * that segment lists is present and transforms. The data after the last image is carried when the container
     * directory lists it in items after those of the images whose {@code Item:Padding} and {@code Item:Length} add
     * up to its length exactly (a Google motion photo, whose video is located from the end of the file); without
     * an index, the images are carried only then or when the directory lists the images alone.
     *
     * @param data the file
     * @param options the transformation of the primary image
     * @param transform transforms one image, given as a file of its own, or returns {@code null} when it cannot
     * transform it as the primary image is
     * @return the transformed images, or {@code null} when the output carries none
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.Unsupported if {@link JpegTransformOptions#perfect()} is set and the transform is not
     * perfect for an image
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws InterruptedException if the thread is interrupted
     */
    static JpegSecondaries transform(byte[] data, JpegTransformOptions options, Transform transform)
            throws MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
            InterruptedException {
        if (options.wipe().isPresent() || options.dropImage().isPresent()) {
            return null;
        }
        var headers = JpegContainer.headers(data, 0, data.length);
        JpegContainer.Segment mpf = null;
        JpegContainer.Segment xmp = null;
        for (var segment : headers) {
            if (mpf == null && segment.marker() == 0xE2 && segment.startsWith(data, JpegContainer.MPF_ID)) {
                mpf = segment;
            } else if (xmp == null && segment.marker() == 0xE1 && segment.startsWith(data, JpegXmp.XMP_ID)) {
                xmp = segment;
            }
        }
        var copy = options.markerCopy();
        var kept = mpf != null ? copy == JpegMarkerCopy.ICC || copy == JpegMarkerCopy.ALL : copy == JpegMarkerCopy.ALL;
        if (!kept) {
            return null;
        }
        var images = JpegContainer.images(data, JpegContainer.xmp(data, headers, options.limits()));
        if (images.size() < 2 || images.getFirst().offset() != 0) {
            return null;
        }
        var text = xmp == null ? null : new String(data, xmp.offset(), xmp.length(), StandardCharsets.ISO_8859_1);
        var directory = text == null ? null : Directory.of(text);
        var trailer = directory == null ? null : trailer(data, images, text, directory);
        if (mpf != null) {
            var entries = JpegContainer.entries(data, mpf);
            if (entries == null || entries.listed() != images.size()) {
                return null;
            }
        } else if (directory == null || (directory.items().size() != images.size() && trailer == null)) {
            return null;
        }
        var transformed = new ArrayList<byte[]>(images.size() - 1);
        for (var image : images.subList(1, images.size())) {
            var bytes = Arrays.copyOfRange(data, image.offset(), image.offset() + image.length());
            try {
                var output = transform.apply(bytes);
                if (output == null) {
                    return null;
                }
                transformed.add(output);
            } catch (MediaException.Unsupported exception) {
                if (options.perfect() && exception instanceof MediaException.Unsupported.Feature feature
                        && feature.feature().equals(LosslessTransform.IMPERFECT)) {
                    throw exception;
                }
                return null;
            } catch (MediaException | IllegalArgumentException exception) {
                return null;
            }
        }
        return new JpegSecondaries(List.copyOf(transformed), mpf != null, trailer == null ? new byte[0] : trailer,
                options.limits());
    }

    /**
     * Returns the data after the last image when the container directory lists it: when the directory has items
     * after those of the images, and their {@code Item:Padding} and {@code Item:Length} values add up to the length
     * of the data after the last image.
     *
     * @param data the file
     * @param images the images of the file
     * @param text the primary image's main XMP segment, one character per byte
     * @param directory the container directory of that segment
     * @return the data, or {@code null} when the directory lists none or does not match it
     */
    private static byte[] trailer(byte[] data, List<JpegContainer.Image> images, String text, Directory directory) {
        var last = images.getLast();
        var end = (long) last.offset() + last.length();
        if (directory.items().size() <= images.size() || end >= data.length) {
            return null;
        }
        var listed = 0L;
        for (var item = images.size(); item < directory.items().size(); item++) {
            var span = directory.items().get(item);
            var body = text.substring(span[0], span[1]);
            var length = value(body, directory.prefix(), "Length");
            var padding = value(body, directory.prefix(), "Padding");
            if (length <= 0 || padding < 0) {
                return null;
            }
            listed += length + padding;
        }
        return listed == data.length - end ? Arrays.copyOfRange(data, (int) end, data.length) : null;
    }

    /**
     * Rewrites the container directory of the primary image's XMP segment for the transformed images: the
     * {@code Item:Length} of each image after the primary one, and the {@code Item:Padding} of every image to zero,
     * as the images follow each other without padding. The directory items are the images in file order; items
     * after the last image (data that is not a JPEG image) are left as they are.
     *
     * @param segment the primary image's main XMP segment
     * @return the rewritten segment; the segment itself when it holds no directory with an item per image, or when
     * the rewritten one would not fit a marker segment
     */
    MarkerSegment xmp(MarkerSegment segment) {
        var text = new String(segment.data(), StandardCharsets.ISO_8859_1);
        var directory = Directory.of(text);
        if (directory == null || directory.items().size() <= images.size()) {
            return segment;
        }
        var result = new StringBuilder(text.length() + 16);
        var at = 0;
        for (var item = 0; item <= images.size(); item++) {
            var span = directory.items().get(item);
            result.append(text, at, span[0]);
            var body = replace(text.substring(span[0], span[1]), directory.prefix(), "Padding", "0");
            if (item > 0) {
                body = replace(body, directory.prefix(), "Length", Integer.toString(images.get(item - 1).length));
            }
            result.append(body);
            at = span[1];
        }
        result.append(text, at, text.length());
        var bytes = result.toString().getBytes(StandardCharsets.ISO_8859_1);
        return bytes.length > MAX_SEGMENT_DATA ? segment : new MarkerSegment(segment.marker(), bytes);
    }

    /**
     * Returns whether a file holds images after its primary image, or data after it that its XMP describes: the
     * images its Multi-Picture Format index or its XMP container directory lists, or a container directory or the
     * motion photo properties of the Google camera namespace.
     *
     * @param data the file
     * @param limits the bounds of the XMP packet
     * @return {@code true} when the file holds such images or data
     * @throws MediaException.Malformed if the file does not start with an SOI marker
     */
    static boolean holdsSecondaries(byte[] data, MediaLimits limits) throws MediaException.Malformed {
        XmpPacket xmp;
        try {
            xmp = JpegContainer.xmp(data, JpegContainer.headers(data, 0, data.length), limits);
        } catch (MediaException.LimitExceeded exception) {
            // a packet over the limits is copied as it is, as withoutDescription leaves it
            xmp = null;
        }
        if (JpegContainer.images(data, xmp).size() > 1) {
            return true;
        }
        return xmp != null && xmp.properties().stream().anyMatch(property -> describesSecondaries(property)
                && !property.namespace().equals(GainMapMetadata.XMP_NAMESPACE));
    }

    /**
     * Removes from the primary image's XMP segment the properties that describe the images and the data after it,
     * for an output that leaves them out: the container directory, the {@code hdrgm} properties of an Ultra HDR
     * file and the motion photo properties of the Google camera namespace.
     *
     * @param segment the primary image's main XMP segment
     * @param limits the bounds of the packet
     * @return the segment without those properties; the segment itself when it holds none, does not parse, exceeds
     * the limits, or would not fit a marker segment once serialized again
     */
    static MarkerSegment withoutDescription(MarkerSegment segment, MediaLimits limits) {
        var header = JpegXmp.XMP_ID.length;
        var data = segment.data();
        XmpPacket packet;
        try {
            packet = XmpPackets.parse(Arrays.copyOfRange(data, header, data.length), limits);
        } catch (MediaException.Malformed | MediaException.LimitExceeded exception) {
            return segment;
        }
        var described = packet.withoutIf(JpegSecondaries::describesSecondaries);
        if (described.equals(packet)) {
            return segment;
        }
        var xml = described.toBytes();
        if (header + xml.length > MAX_SEGMENT_DATA) {
            return segment;
        }
        var bytes = Arrays.copyOf(data, header + xml.length);
        System.arraycopy(xml, 0, bytes, header, xml.length);
        return new MarkerSegment(segment.marker(), bytes);
    }

    /**
     * {@return whether a top-level property of the primary image's XMP describes the images or the data after it}
     *
     * @param property a top-level property of the packet
     */
    private static boolean describesSecondaries(XmpProperty property) {
        return switch (property.namespace()) {
            case JpegContainer.CONTAINER, JpegContainer.ITEM, GainMapMetadata.XMP_NAMESPACE -> true;
            case CAMERA -> property.name().startsWith("MotionPhoto") || property.name().startsWith("MicroVideo");
            default -> false;
        };
    }

    /**
     * Appends the transformed images to the transformed primary image and records their sizes and offsets in its
     * Multi-Picture Format index.
     *
     * @param primary the transformed primary image, holding the source's index segment unchanged
     * @return the file
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.LimitExceeded if the file exceeds the limits
     */
    byte[] assemble(byte[] primary) throws MediaException.Malformed, MediaException.LimitExceeded {
        var total = (long) primary.length + trailer.length;
        for (var image : images) {
            total += image.length;
        }
        LimitChecks.checkAllocation(limits, total);
        var output = Arrays.copyOf(primary, (int) total);
        var at = primary.length;
        for (var image : images) {
            System.arraycopy(image, 0, output, at, image.length);
            at += image.length;
        }
        System.arraycopy(trailer, 0, output, at, trailer.length);
        if (index) {
            locate(output, primary.length);
        }
        return output;
    }

    /**
     * Records the size and offset of every image in the Multi-Picture Format index of the primary image.
     *
     * @param output the file, modified in place
     * @param primaryLength the length of the primary image
     */
    private void locate(byte[] output, int primaryLength) throws MediaException.Malformed {
        JpegContainer.MpEntries entries = null;
        for (var segment : JpegContainer.headers(output, 0, primaryLength)) {
            if (segment.marker() == 0xE2 && segment.startsWith(output, JpegContainer.MPF_ID)) {
                entries = JpegContainer.entries(output, segment);
                break;
            }
        }
        if (entries == null || entries.fields().length != images.size() + 1) {
            throw new IllegalStateException("the copied Multi-Picture Format index is missing");
        }
        var position = 0L;
        for (var image = 0; image < entries.fields().length; image++) {
            var field = entries.fields()[image];
            var size = image == 0 ? primaryLength : images.get(image - 1).length;
            ByteArrays.put32(output, field + 4, size, entries.little());
            ByteArrays.put32(output, field + 8, image == 0 ? 0 : position - entries.header(), entries.little());
            position += size;
        }
    }

    /**
     * Reads the value of a container item field, written as an attribute or as an element.
     *
     * @param item the text of the item
     * @param prefix the prefix of the item namespace
     * @param name the field name
     * @return the non-negative decimal value, 0 when the item has no such field, or {@code -1} when the value is
     * not a non-negative decimal integer
     */
    private static long value(String item, String prefix, String name) {
        var qualified = Pattern.quote(prefix + ":" + name);
        var attribute = Pattern.compile(qualified + "\\s*=\\s*([\"'])([^\"']*)\\1").matcher(item);
        var element = Pattern.compile("<" + qualified + ">([^<]*)</" + qualified + ">").matcher(item);
        String text;
        if (attribute.find()) {
            text = attribute.group(2);
        } else if (element.find()) {
            text = element.group(1);
        } else {
            return 0;
        }
        text = text.strip();
        if (text.isEmpty() || text.length() > 12 || !text.chars().allMatch(c -> c >= '0' && c <= '9')) {
            return -1;
        }
        return Long.parseLong(text);
    }

    /**
     * Replaces the value of a container item field, written as an attribute or as an element.
     *
     * @param item the text of the item
     * @param prefix the prefix of the item namespace
     * @param name the field name
     * @param value the new value
     * @return the text with the value replaced, the text itself when the item has no such field
     */
    private static String replace(String item, String prefix, String name, String value) {
        var qualified = Pattern.quote(prefix + ":" + name);
        var attribute = Pattern.compile("(" + qualified + "\\s*=\\s*([\"']))[^\"']*(\\2)").matcher(item);
        if (attribute.find()) {
            return attribute.replaceFirst("$1" + Matcher.quoteReplacement(value) + "$3");
        }
        var element = Pattern.compile("(<" + qualified + ">)[^<]*(</" + qualified + ">)").matcher(item);
        return element.find() ? element.replaceFirst("$1" + Matcher.quoteReplacement(value) + "$2") : item;
    }

    /**
     * The container directory of an XMP packet.
     *
     * @param prefix the prefix of the item namespace
     * @param items the start and end of the text of each directory item, in order
     */
    private record Directory(String prefix, List<int[]> items) {
        /**
         * Finds the container directory of an XMP packet.
         *
         * @param text the packet, one character per byte
         * @return the directory, or {@code null} when the packet declares none
         */
        static Directory of(String text) {
            var container = prefix(text, JpegContainer.CONTAINER);
            var item = prefix(text, JpegContainer.ITEM);
            var rdf = prefix(text, RDF);
            if (container == null || item == null || rdf == null) {
                return null;
            }
            var open = Pattern.compile("<" + Pattern.quote(container + ":Directory") + "[\\s>]").matcher(text);
            if (!open.find()) {
                return null;
            }
            var close = text.indexOf("</" + container + ":Directory>", open.end());
            if (close < 0) {
                return null;
            }
            var li = Pattern.compile("<" + Pattern.quote(rdf + ":li") + "[\\s/>]").matcher(text);
            li.region(open.end(), close);
            var starts = new ArrayList<Integer>();
            while (li.find()) {
                starts.add(li.start());
            }
            var items = new ArrayList<int[]>(starts.size());
            for (var i = 0; i < starts.size(); i++) {
                items.add(new int[]{starts.get(i), i + 1 < starts.size() ? starts.get(i + 1) : close});
            }
            return new Directory(item, items);
        }

        /**
         * {@return the prefix a packet declares for a namespace, or {@code null}}
         */
        private static String prefix(String text, String namespace) {
            var matcher = Pattern.compile("xmlns:([A-Za-z_][\\w.-]*)\\s*=\\s*([\"'])" + Pattern.quote(namespace)
                    + "\\2").matcher(text);
            return matcher.find() ? matcher.group(1) : null;
        }
    }
}

package com.github.auties00.smalt.internal.subtitle.bitmap;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.image.ops.ResizeFilter;
import com.github.auties00.smalt.internal.io.SourceBytes;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.internal.subtitle.TtmlDocument;
import com.github.auties00.smalt.io.DataReference;
import com.github.auties00.smalt.io.DataReferenceResolver;
import com.github.auties00.smalt.subtitle.BitmapRegion;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * Decodes the images of TTML documents of the IMSC image profile (and of SMPTE-TT) into screens.
 *
 * <p>Each packet is a whole document, possibly followed by the PNG images it references as
 * {@code urn:mpeg:14496-30:subs:N}, as an MP4 sample stores them; its images are those
 * {@link TtmlDocument#images()} finds. An image embedded in the document is decoded from its bytes, an MP4 sample
 * resource from the bytes after the document, and any other reference (the relative file name of an image beside
 * the document) from the source a {@link DataReferenceResolver} supplies for it as a
 * {@link DataReference.Kind#URL URL} reference; an image that none of these supplies fails with
 * {@link MediaException.Unsupported}. The images are PNG datastreams, as the profiles require, decoded by
 * {@link SubtitlePng} to 8-bit RGBA with straight alpha and, when their size is not that of their area, resized to
 * it with a bilinear filter, as a renderer stretches an image over its region.
 *
 * <p>The canvas is the root container, whose size is the root element's {@code tts:extent} in pixels (which the
 * image profile requires); a document without one takes it from its first image and that image's share of the
 * root container. The images shown at once are one screen, from one change of the shown images to the next; the
 * screen is forced when every image on it is.
 */
public final class TtmlImageStream implements BitmapStream {
    /**
     * The bounds of the documents and pictures.
     */
    private final MediaLimits limits;

    /**
     * Supplies the images stored outside the documents.
     */
    private final DataReferenceResolver resolver;

    /**
     * Constructs a stream.
     *
     * @param limits the bounds of the documents and pictures
     * @param resolver supplies the images stored outside the documents
     */
    public TtmlImageStream(MediaLimits limits, DataReferenceResolver resolver) {
        this.limits = limits;
        this.resolver = resolver;
    }

    @Override
    public void decode(byte[] data, long micros, Sink sink) throws IOException, MediaException.Malformed,
            MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
            InterruptedException {
        var document = TtmlDocument.parse(data, limits);
        var images = document.images();
        if (images.isEmpty()) {
            sink.clear(micros);
            return;
        }
        var resources = resources(data, TtmlDocument.documentLength(data));
        var pictures = new IdentityHashMap<TtmlDocument.Image, RgbaPicture>();
        var cache = new HashMap<String, RgbaPicture>();
        var width = document.pixelWidth();
        var height = document.pixelHeight();
        for (var image : images) {
            var picture = picture(image, resources, cache);
            if (width <= 0 || height <= 0) {
                width = (int) Math.max(1, Math.round(picture.width() / image.width()));
                height = (int) Math.max(1, Math.round(picture.height() / image.height()));
            }
            pictures.put(image, picture);
        }
        LimitChecks.checkPicture(limits, width, height);
        var times = new TreeSet<Long>();
        for (var image : images) {
            times.add(image.startMicros());
            times.add(image.endMicros());
        }
        Long start = null;
        for (var time : times) {
            if (start != null) {
                var regions = new ArrayList<BitmapRegion>();
                var forced = true;
                for (var image : images) {
                    if (image.startMicros() <= start && start < image.endMicros()) {
                        regions.add(region(image, pictures.get(image), width, height));
                        forced &= image.forced();
                    }
                }
                if (regions.isEmpty()) {
                    sink.clear(start);
                } else {
                    sink.show(start, new Screen(width, height, List.copyOf(regions), forced), time);
                }
            }
            start = time;
        }
    }

    @Override
    public void reset() {
        // every document is whole: no state carries from one packet to the next
    }

    /**
     * Places an image on the canvas, resized to its area.
     *
     * @param image the image element, with its region in fractions of the canvas
     * @param picture the decoded picture
     * @param width the canvas width in pixels
     * @param height the canvas height in pixels
     * @return the region
     */
    private static BitmapRegion region(TtmlDocument.Image image, RgbaPicture picture, int width, int height)
            throws MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded {
        var x = (int) Math.max(0, Math.round(image.x() * width));
        var y = (int) Math.max(0, Math.round(image.y() * height));
        var areaWidth = (int) Math.max(1, Math.round(image.width() * width));
        var areaHeight = (int) Math.max(1, Math.round(image.height() * height));
        if (picture.width() != areaWidth || picture.height() != areaHeight) {
            picture = ImageOps.toRgba(ImageOps.resize(picture, areaWidth, areaHeight, ResizeFilter.BILINEAR));
        }
        return new BitmapRegion(x, y, picture);
    }

    /**
     * Decodes the picture of an image.
     *
     * @param image the image element whose data or reference to decode
     * @param resources the resources that follow the document
     * @param cache the pictures decoded so far, by reference
     * @return the picture, 8-bit RGBA with alpha
     */
    private RgbaPicture picture(TtmlDocument.Image image, List<byte[]> resources, Map<String, RgbaPicture> cache)
            throws IOException, MediaException.Malformed, MediaException.Unsupported.Feature,
                   MediaException.LimitExceeded, InterruptedException {
        if (image.data() != null) {
            return decodePicture(image.data());
        }
        var cached = cache.get(image.reference());
        if (cached != null) {
            return cached;
        }
        byte[] bytes;
        var subsample = image.subsample();
        if (subsample > 0) {
            if (subsample > resources.size()) {
                throw new MediaException.Malformed("the TTML sample has no resource " + subsample);
            }
            bytes = resources.get(subsample - 1);
        } else {
            var reference = new DataReference(DataReference.Kind.URL, image.reference(), "");
            try (var source = resolver.resolve(reference).orElseThrow(() -> new MediaException.Unsupported.Feature(
                    "subtitles", "the TTML image " + image.reference() + " is stored outside the document and the "
                    + "data reference resolver does not supply it"))) {
                bytes = SourceBytes.readAll(source, limits, true);
            }
        }
        var picture = decodePicture(bytes);
        cache.put(image.reference(), picture);
        return picture;
    }

    /**
     * Decodes the bytes of an image into 8-bit RGBA with alpha.
     *
     * @param bytes the encoded image
     * @return the picture
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.Unsupported.Feature if the image is not a PNG datastream
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     */
    private RgbaPicture decodePicture(byte[] bytes) throws MediaException.Malformed, MediaException.Unsupported.Feature,
            MediaException.LimitExceeded {
        if (!SubtitlePng.isPng(bytes)) {
            throw new MediaException.Unsupported.Feature("subtitles",
                    "a TTML subtitle image that is not a PNG datastream");
        }
        return SubtitlePng.decode(bytes, limits);
    }

    /**
     * Splits the bytes after the document of a packet into its PNG resources, each from its signature to the end
     * of its {@code IEND} chunk; the bytes that do not form a whole PNG datastream are one last resource.
     *
     * @param data the packet bytes
     * @param offset the end of the document
     * @return the resources, in order
     */
    private static List<byte[]> resources(byte[] data, int offset) {
        var result = new ArrayList<byte[]>();
        var position = offset;
        while (position < data.length) {
            var end = pngEnd(data, position);
            var next = end > 0 ? end : data.length;
            result.add(Arrays.copyOfRange(data, position, next));
            position = next;
        }
        return result;
    }

    /**
     * Returns the end of the PNG datastream that starts at a position.
     *
     * @param data the bytes
     * @param start the index of the signature
     * @return the index after the {@code IEND} chunk, or {@code -1} when no whole datastream starts there
     */
    private static int pngEnd(byte[] data, int start) {
        var position = (long) start + 8;
        while (position + 12 <= data.length) {
            var length = (data[(int) position] & 0xFFL) << 24 | (data[(int) position + 1] & 0xFF) << 16
                    | (data[(int) position + 2] & 0xFF) << 8 | data[(int) position + 3] & 0xFF;
            var iend = data[(int) position + 4] == 'I' && data[(int) position + 5] == 'E'
                    && data[(int) position + 6] == 'N' && data[(int) position + 7] == 'D';
            position += 12 + length;
            if (iend) {
                return position <= data.length ? (int) position : -1;
            }
        }
        return -1;
    }
}

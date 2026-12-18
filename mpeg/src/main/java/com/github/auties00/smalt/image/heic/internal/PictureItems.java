package com.github.auties00.smalt.image.heic.internal;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.internal.heif.HeifFile;
import com.github.auties00.smalt.internal.heif.HeifItem;
import com.github.auties00.smalt.internal.heif.HeifProperty;
import com.github.auties00.smalt.internal.io.Input;

/**
 * Decodes the image items that are not coded with a video codec: JPEG items ({@code jpeg},
 * ISO/IEC 23008-12 Annex H).
 *
 * <p>JPEG items decode with the JPEG decoder the {@link Images} registry finds, provided by the
 * {@code smalt-image} artifact; without it such items raise {@link MediaException.Unsupported}. The data of a
 * JPEG item follows the bytes of its {@code jpgC} property, if any, to form the JPEG stream. Samples keep their
 * depth. Items of every other type are refused.
 */
final class PictureItems {
    /**
     * The format name, for messages.
     */
    private static final String FORMAT = "heic";

    /**
     * Prevents instantiation.
     */
    private PictureItems() {
        throw new AssertionError();
    }

    /**
     * Decodes an item.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the file
     * @param file the parsed file
     * @param item the item, of type {@code jpeg}
     * @param limits the bounds of the item data and of the picture
     * @return the decoded picture
     * @throws X if reading the input fails
     * @throws MediaException.Malformed if the item data is corrupt
     * @throws MediaException.Unsupported if the item uses a feature no decoder at hand implements
     * @throws MediaException.LimitExceeded if the picture exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws Y if the thread is interrupted while it waits for the input
     * @throws InterruptedException if the thread is interrupted
     */
    static <X extends Exception, Y extends Exception> CodedFrame decode(Input<X, Y, ?> source, HeifFile file,
            HeifItem item, MediaLimits limits) throws X, MediaException, Y, InterruptedException {
        if (!item.isLocated()) {
            throw new MediaException.Malformed(FORMAT + ": item " + item.id() + " has no data");
        }
        var data = file.readItem(source, item, limits);
        return switch (item.type()) {
            case "jpeg" -> jpeg(data, item, limits);
            default -> throw new MediaException.Unsupported.Feature(FORMAT, "item " + item.id() + " is coded as '"
                    + item.type() + "'");
        };
    }

    /**
     * Decodes a JPEG item.
     *
     * @param data the item data
     * @param item the {@code jpeg} item, with its optional {@code jpgC} property
     * @param limits the bounds of the picture
     * @return the decoded picture
     */
    private static PictureTile jpeg(byte[] data, HeifItem item, MediaLimits limits)
            throws MediaException, InterruptedException {
        var configuration = item.property(HeifProperty.JpegConfiguration.class);
        if (configuration != null && configuration.prefix().length > 0) {
            var prefix = configuration.prefix();
            var joined = new byte[prefix.length + data.length];
            System.arraycopy(prefix, 0, joined, 0, prefix.length);
            System.arraycopy(data, 0, joined, prefix.length, data.length);
            data = joined;
        }
        if (ImageFormat.detect(data, data.length).orElse(null) != ImageFormat.JPEG) {
            throw new MediaException.Malformed(FORMAT + ": JPEG item " + item.id() + " does not hold a JPEG stream");
        }
        if (!Images.isDecodable(ImageFormat.JPEG)) {
            throw new MediaException.Unsupported.MissingProvider(ImageFormat.JPEG,
                    "JPEG items need the smalt-image artifact", "smalt-image");
        }
        var image = Images.decode(data, ImageDecoderOptions.builder().limits(limits)
                .highBitDepth(true).build());
        return PictureTile.of(image.picture());
    }
}

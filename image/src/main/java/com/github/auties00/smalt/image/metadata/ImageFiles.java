package com.github.auties00.smalt.image.metadata;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.internal.edit.EditPlan;
import com.github.auties00.smalt.internal.io.IoSupplier;
import com.github.auties00.smalt.internal.limits.Guards;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.io.MediaSource;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Opens the {@link ImageFile} that matches the format of a source, and holds the helpers the
 * format handlers share.
 */
final class ImageFiles {
    /**
     * Prevents instantiation.
     */
    private ImageFiles() {
        throw new AssertionError();
    }

    /**
     * Detects the format of a source and parses its structure.
     *
     * @param source the image file
     * @param limits the resource bounds
     * @return the image file
     * @throws IOException if reading the source fails
     * @throws MediaException.Unsupported if the format is not recognized
     * @throws MediaException.Malformed if the structure is corrupt
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    static ImageFile open(MediaSource source, MediaLimits limits) throws IOException, InterruptedException {
        var format = Images.detect(source)
                .orElseThrow(() -> new MediaException.Unsupported.Feature("unknown",
                        "the input is not a recognized image"));
        return switch (format) {
            case JPEG -> new JpegFile(source, limits);
            case PNG -> new PngFile(source, limits);
            case WEBP -> new WebpFile(source, limits);
            case GIF -> new GifFile(source, limits);
            case HEIC, AVIF -> new HeifImageFile(source, limits, format);
            case TIFF -> new TiffFile(source, limits);
            case BMP -> new BmpFile(source, limits);
            case JXL -> new JxlFile(source, limits);
            default -> throw new MediaException.Unsupported.Feature(format.name().toLowerCase(Locale.ROOT),
                    "metadata of " + format.name().toLowerCase(Locale.ROOT) + " files cannot be read");
        };
    }

    /**
     * Runs an operation on an image file under the decoder policy of {@link Guards}: runtime
     * failures caused by corrupt input become {@link MediaException.Malformed}.
     *
     * @param operation the work to run
     * @param <T> the result type
     * @return the result
     */
    static <T> T guard(IoSupplier<T> operation) throws IOException, InterruptedException {
        return Guards.reading("image structure", operation);
    }

    /**
     * Reads a range into a new array after checking its size against the limits.
     *
     * @param source the image file
     * @param position the offset of the first byte
     * @param length the number of bytes
     * @param limits the resource bounds
     * @return the bytes
     * @throws IOException if reading the source fails
     * @throws MediaException.LimitExceeded if the length exceeds the allocation limit
     * @throws MediaException.Malformed if the source ends before the range does
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    static byte[] read(MediaSource source, long position, long length, MediaLimits limits) throws IOException,
            InterruptedException {
        LimitChecks.checkAllocation(limits, length);
        if (position < 0 || position + length > source.size()) {
            throw new MediaException.Malformed("range " + position + "+" + length + " runs past the end of the "
                    + source.size() + " byte input");
        }
        var bytes = new byte[(int) length];
        source.readFully(position, bytes, 0, bytes.length);
        return bytes;
    }

    /**
     * Reads up to {@code length} bytes, fewer when the source ends first.
     *
     * @param source the image file
     * @param position the offset of the first byte
     * @param length the largest number of bytes
     * @return the bytes read
     */
    static byte[] readAvailable(MediaSource source, long position, int length) throws IOException,
            InterruptedException {
        var available = (int) Math.max(0, Math.min(length, source.size() - position));
        var bytes = new byte[available];
        if (available > 0) {
            source.readFully(position, bytes, 0, available);
        }
        return bytes;
    }

    /**
     * Decodes text that may be UTF-8 or ISO-8859-1, dropping trailing NUL characters.
     *
     * @param data the bytes
     * @param offset the index of the first byte
     * @param length the number of bytes
     * @return the text, UTF-8 when the bytes are valid UTF-8
     */
    static String text(byte[] data, int offset, int length) {
        var end = offset + length;
        while (end > offset && data[end - 1] == 0) {
            end--;
        }
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(data, offset, end - offset)).toString();
        } catch (CharacterCodingException exception) {
            return new String(data, offset, end - offset, StandardCharsets.ISO_8859_1);
        }
    }

    /**
     * Parses the JUMBF superbox that starts a range, ignoring the bytes after it.
     *
     * @param data the bytes
     * @param offset the index of the superbox
     * @param length the length of the range
     * @param limits the bounds of the superbox
     * @return the superbox, or {@code null} when the range does not start with a well-formed one
     */
    static JumbfBox jumbf(byte[] data, int offset, int length, MediaLimits limits) {
        try {
            if (!JumbfBox.SUPERBOX.equals(JumbfBox.type(data, offset))) {
                return null;
            }
            var size = JumbfBox.length(data, offset, offset + length);
            return JumbfBox.parse(offset == 0 && size == data.length ? data
                    : Arrays.copyOfRange(data, offset, (int) (offset + size)), limits);
        } catch (MediaException.Malformed exception) {
            return null;
        }
    }

    /**
     * Parses the C2PA manifest store that starts a range of a box, chunk or entry the format
     * defines for it alone.
     *
     * @param data the bytes, or {@code null}
     * @param offset the index of the superbox
     * @param length the length of the range
     * @param limits the bounds of the superbox
     * @return the superbox in a list, or an empty list when the data is {@code null} or does not
     * start with a well-formed superbox of type {@link C2paManifestStore#TYPE}
     */
    static List<JumbfBox> c2pa(byte[] data, int offset, int length, MediaLimits limits) {
        var box = data == null ? null : jumbf(data, offset, length, limits);
        return box == null || !box.type().equals(C2paManifestStore.TYPE) ? List.of() : List.of(box);
    }

    /**
     * Parses the C2PA manifest store that fills or starts the data.
     *
     * @param data the bytes, or {@code null}
     * @param limits the bounds of the superbox
     * @return the superbox in a list, or an empty list when the data is {@code null} or does not
     * start with a well-formed superbox of type {@link C2paManifestStore#TYPE}
     */
    static List<JumbfBox> c2pa(byte[] data, MediaLimits limits) {
        return data == null ? List.of() : c2pa(data, 0, data.length, limits);
    }

    /**
     * Plans the edit of a format whose metadata is read only.
     *
     * @param format the detected image format
     * @param source the image file
     * @param target the metadata to write
     * @return the plan that copies the file, when the edit changes nothing
     * @throws MediaException.Unsupported if the edit changes anything
     */
    static EditPlan readOnly(ImageFormat format, MediaSource source, Resolved target) {
        if (!target.keepsAll()) {
            var name = format.name().toLowerCase(Locale.ROOT);
            throw new MediaException.Unsupported.Feature(name, "the metadata of " + name + " files cannot be edited");
        }
        return EditPlan.builder().copy(0, source.size()).build();
    }

    /**
     * Raises the failure of an edit a format cannot store.
     *
     * @param format the detected image format
     * @param what what cannot be stored
     * @return never returns
     * @throws MediaException.Unsupported always
     */
    static MediaException.Unsupported unsupported(ImageFormat format, String what) {
        var name = format.name().toLowerCase(Locale.ROOT);
        return new MediaException.Unsupported.Feature(name, name + " files cannot store " + what);
    }
}

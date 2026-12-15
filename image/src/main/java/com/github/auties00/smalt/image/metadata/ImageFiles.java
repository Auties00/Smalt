package com.github.auties00.smalt.image.metadata;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.internal.edit.EditPlan;
import com.github.auties00.smalt.internal.io.Input;
import com.github.auties00.smalt.internal.io.IoSupplier;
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
import java.util.Optional;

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
     * Parses the structure of an image file of a detected format.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param format the format {@code Images.detect} recognized, or empty
     * @param source the image file
     * @param limits the resource bounds
     * @return the image file
     * @throws X if reading the input fails
     * @throws MediaException.Malformed if the structure is corrupt
     * @throws MediaException.Unsupported if the format is not recognized
     * @throws MediaException if the content cannot be handled for another reason
     * @throws Y if the thread is interrupted while it waits for the input
     */
    static <X extends Exception, Y extends Exception> ImageFile<X, Y> open(Optional<ImageFormat> format,
                                                                           Input<X, Y, ?> source, MediaLimits limits)
            throws X, MediaException, Y {
        var detected = format.orElseThrow(() -> new MediaException.Unsupported.Feature("unknown",
                "the input is not a recognized image"));
        return switch (detected) {
            case JPEG -> new JpegFile<>(source, limits);
            case PNG -> new PngFile<>(source, limits);
            case WEBP -> new WebpFile<>(source, limits);
            case GIF -> new GifFile<>(source, limits);
            case HEIC, AVIF -> new HeifImageFile<>(source, limits, detected);
            case TIFF -> new TiffFile<>(source, limits);
            case BMP -> new BmpFile<>(source, limits);
            case JXL -> new JxlFile<>(source, limits);
            default -> throw new MediaException.Unsupported.Feature(detected.name().toLowerCase(Locale.ROOT),
                    "metadata of " + detected.name().toLowerCase(Locale.ROOT) + " files cannot be read");
        };
    }

    /**
     * Detects the format of a source and parses its structure.
     *
     * @param source the image file
     * @param limits the resource bounds
     * @return the image file
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the structure is corrupt
     * @throws MediaException.Unsupported if the format is not recognized
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    static ImageFile<IOException, InterruptedException> open(MediaSource source, MediaLimits limits)
            throws IOException, MediaException, InterruptedException {
        return open(Images.detect(source), Input.of(source), limits);
    }

    /**
     * Detects the format of an image in memory and parses its structure.
     *
     * @param image the image file
     * @param limits the resource bounds
     * @return the image file
     * @throws MediaException.Malformed if the structure is corrupt
     * @throws MediaException.Unsupported if the format is not recognized
     * @throws MediaException if the content cannot be handled for another reason
     */
    static ImageFile<RuntimeException, RuntimeException> open(byte[] image, MediaLimits limits)
            throws MediaException {
        return open(Images.detect(image), Input.of(MediaSource.of(image)), limits);
    }

    /**
     * Reads exactly {@code length} bytes at an offset.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the image file
     * @param position the offset of the first byte
     * @param buffer the destination
     * @param offset the index in {@code buffer} of the first byte
     * @param length the number of bytes
     * @throws X if reading the input fails
     * @throws MediaException.Malformed if the input ends before the range does
     * @throws Y if the thread is interrupted while it waits for the input
     */
    static <X extends Exception, Y extends Exception> void readFully(Input<X, Y, ?> source, long position,
                                                                     byte[] buffer, int offset, int length)
            throws X, MediaException.Malformed, Y {
        var read = source.readAvailable(position, buffer, offset, length);
        if (read < length) {
            throw new MediaException.Malformed("range " + position + "+" + length + " runs past the end of the input",
                    position + read);
        }
    }

    /**
     * Reads a range into a new array after checking its size against the limits.
     *
     * @param source the image file
     * @param position the offset of the first byte
     * @param length the number of bytes
     * @param limits the resource bounds
     * @return the bytes
     * @throws X if reading the input fails
     * @throws MediaException.Malformed if the source ends before the range does
     * @throws MediaException.LimitExceeded if the length exceeds the allocation limit
     * @throws Y if the thread is interrupted while it waits for the input
     */
    static <X extends Exception, Y extends Exception> byte[] read(Input<X, Y, ?> source, long position, long length,
            MediaLimits limits)
            throws X, MediaException.Malformed, MediaException.LimitExceeded, Y {
        LimitChecks.checkAllocation(limits, length);
        if (position < 0 || position + length > source.size()) {
            throw new MediaException.Malformed("range " + position + "+" + length + " runs past the end of the "
                    + source.size() + " byte input");
        }
        var bytes = new byte[(int) length];
        readFully(source, position, bytes, 0, bytes.length);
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
    static <X extends Exception, Y extends Exception> byte[] readAvailable(Input<X, Y, ?> source, long position,
            int length)
            throws X, Y {
        var available = (int) Math.max(0, Math.min(length, source.size() - position));
        var bytes = new byte[available];
        if (available > 0) {
            var read = source.readAvailable(position, bytes, 0, available);
            return read == available ? bytes : Arrays.copyOf(bytes, read);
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
    static JumbfBox jumbf(byte[] data, int offset, int length, MediaLimits limits) throws MediaException {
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
    static List<JumbfBox> c2pa(byte[] data, int offset, int length, MediaLimits limits) throws MediaException {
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
    static List<JumbfBox> c2pa(byte[] data, MediaLimits limits) throws MediaException {
        return data == null ? List.of() : c2pa(data, 0, data.length, limits);
    }

    /**
     * Plans the edit of a format whose metadata is read only.
     *
     * @param format the detected image format
     * @param source the image file
     * @param target the metadata to write
     * @return the plan that copies the file, when the edit changes nothing
     * @throws MediaException.Unsupported.Feature if the edit changes anything
     */
    static EditPlan readOnly(ImageFormat format, Input<?, ?, ?> source, Resolved target)
            throws MediaException.Unsupported.Feature {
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
     */
    static MediaException.Unsupported unsupported(ImageFormat format, String what) {
        var name = format.name().toLowerCase(Locale.ROOT);
        return new MediaException.Unsupported.Feature(name, name + " files cannot store " + what);
    }
}

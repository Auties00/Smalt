package com.github.auties00.smalt.internal.tags;

import com.github.auties00.smalt.Media;
import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.container.AttachedPicture;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.internal.io.Input;
import com.github.auties00.smalt.internal.task.Uninterruptible;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.probe.MediaInfo;
import com.github.auties00.smalt.probe.ProbeOptions;

import java.io.IOException;
import java.util.Arrays;
import java.util.Locale;

/**
 * Holds the helpers shared by the tag codecs: bounded reads, ASCII matching and the picture
 * facts that the tag formats store.
 */
public final class TagIo {
    private TagIo() {
        throw new AssertionError();
    }

    /**
     * Reads a range of a source into a new array after checking its size against the limits.
     *
     * @param source the input
     * @param position the offset of the first byte
     * @param length the number of bytes
     * @param limits the resource bounds
     * @return the bytes
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the source ends before the range does
     * @throws MediaException.LimitExceeded if {@code length} exceeds the allocation limit
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static byte[] read(MediaSource source, long position, long length, MediaLimits limits) throws IOException,
            MediaException.Malformed, MediaException.LimitExceeded, InterruptedException {
        return read(Input.of(source), position, length, limits);
    }

    /**
     * Reads a range of any input into a new array after checking its size against the limits.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the input
     * @param position the offset of the first byte
     * @param length the number of bytes
     * @param limits the resource bounds
     * @return the bytes
     * @throws X if reading the input fails
     * @throws MediaException.Malformed if the input ends before the range does
     * @throws MediaException.LimitExceeded if {@code length} exceeds the allocation limit
     * @throws Y if the thread is interrupted while it waits for the input
     */
    public static <X extends Exception, Y extends Exception> byte[] read(Input<X, Y, ?> source, long position,
                                                                         long length, MediaLimits limits)
            throws X, MediaException.Malformed, MediaException.LimitExceeded, Y {
        LimitChecks.checkAllocation(limits, length);
        var size = source.size();
        if (position < 0 || position + length > size) {
            throw new MediaException.Malformed("range " + position + "+" + length + " runs past the end of the "
                    + size + " byte input");
        }
        var bytes = new byte[(int) length];
        var read = source.readAvailable(position, bytes, 0, bytes.length);
        if (read < bytes.length) {
            throw new MediaException.Malformed("range " + position + "+" + length + " runs past the end of the input",
                    position + read);
        }
        return bytes;
    }

    /**
     * Reads up to {@code length} bytes, fewer when the source ends first.
     *
     * @param source the input
     * @param position the offset of the first byte
     * @param length the largest number of bytes
     * @return the bytes read, possibly fewer than requested
     * @throws IOException if reading the source fails
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static byte[] readAvailable(MediaSource source, long position, int length) throws IOException,
            InterruptedException {
        return readAvailable(Input.of(source), position, length);
    }

    /**
     * Reads up to {@code length} bytes of any input, fewer when the input ends first.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param source the input
     * @param position the offset of the first byte
     * @param length the largest number of bytes
     * @return the bytes read, possibly fewer than requested
     * @throws X if reading the input fails
     * @throws Y if the thread is interrupted while it waits for the input
     */
    public static <X extends Exception, Y extends Exception> byte[] readAvailable(Input<X, Y, ?> source,
                                                                                  long position, int length)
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
     * Returns whether bytes at an offset spell an ASCII string.
     *
     * @param data the bytes
     * @param offset the index of the first byte
     * @param text the expected characters
     * @return {@code true} on a match within the array
     */
    public static boolean matches(byte[] data, int offset, String text) {
        if (offset < 0 || offset + text.length() > data.length) {
            return false;
        }
        for (var i = 0; i < text.length(); i++) {
            if (data[offset + i] != (byte) text.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Returns whether a Lyrics3 block is a version 1 block, which ends in {@code "LYRICSEND"} and
     * is defined only right before an ID3v1 tag.
     *
     * @param block the bytes of the block, from {@code "LYRICSBEGIN"} on
     * @return {@code true} for a Lyrics3v1 block, {@code false} for a Lyrics3v2 block
     */
    public static boolean isLyrics3v1(byte[] block) {
        return matches(block, block.length - 9, "LYRICSEND");
    }

    /**
     * Describes the geometry of a picture for the FLAC {@code PICTURE} block.
     *
     * <p>The width, height and bits per pixel come from the picture's headers; a picture that
     * cannot be probed yields zeros, which readers accept.
     *
     * @param picture the picture to describe
     * @return width, height, bits per pixel and palette size, in this order
     */
    public static int[] geometry(AttachedPicture picture) {
        var data = picture.data();
        try {
            // reads a few header bytes in memory, for the callers that are in the middle of a write
            var info = Uninterruptible.<MediaInfo, MediaException>call(
                    () -> Media.probe(data, ProbeOptions.headersOnly()));
            var image = info.image();
            if (image.isEmpty()) {
                return new int[4];
            }
            var stream = image.get();
            var depth = stream.bitDepth().orElse(8);
            var channels = stream.format() == ImageFormat.GIF ? 1 : stream.hasAlpha() ? 4 : 3;
            return new int[]{stream.width(), stream.height(), depth * channels, 0};
        } catch (MediaException | IllegalArgumentException exception) {
            return new int[4];
        }
    }

    /**
     * Returns the media type of a picture, sniffing it from the data when the picture names none.
     *
     * @param picture the picture to describe
     * @return the media type, possibly empty when unknown
     */
    public static String mediaType(AttachedPicture picture) {
        if (!picture.mediaType().isEmpty()) {
            return picture.mediaType();
        }
        return picture.format().map(ImageFormat::mimeType).orElse("");
    }

    /**
     * Returns the usual file extension of a picture.
     *
     * @param picture the picture to describe
     * @return the extension without dot, such as {@code "jpg"}
     */
    public static String extension(AttachedPicture picture) {
        var format = picture.format();
        if (format.isPresent()) {
            return switch (format.get()) {
                case JPEG -> "jpg";
                default -> format.get().name().toLowerCase(Locale.ROOT);
            };
        }
        var type = mediaType(picture);
        var slash = type.indexOf('/');
        return slash >= 0 && slash + 1 < type.length() ? type.substring(slash + 1) : "bin";
    }
}

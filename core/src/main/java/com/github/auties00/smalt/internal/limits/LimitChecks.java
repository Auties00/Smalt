package com.github.auties00.smalt.internal.limits;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException.LimitExceeded.Limit;
import com.github.auties00.smalt.exception.MediaException;

/**
 * Checks the sizes an input declares against a {@link MediaLimits} before a decoder allocates.
 *
 * <p>This class is internal to Smalt: the decoders of every artifact call it, and it is not part
 * of the public API. Every method is a pure function of its arguments and is thread-safe.
 */
public final class LimitChecks {
    /**
     * The largest byte array this code allocates, a few bytes below {@link Integer#MAX_VALUE} as the JVM requires.
     */
    public static final long MAX_ARRAY_BYTES = Integer.MAX_VALUE - 16;

    /**
     * Limits that accept pictures, streams and buffers of every size, for header probes that allocate no pixel or
     * sample memory and must describe a file whatever its size. The number of entries and the nesting of a structure
     * stay within the default limits, because a probe builds and recurses into the structures it describes.
     */
    public static final MediaLimits UNLIMITED = MediaLimits.builder().maxDimension(Integer.MAX_VALUE)
            .maxPixels(Long.MAX_VALUE).maxFrames(Integer.MAX_VALUE).maxChannels(Integer.MAX_VALUE)
            .maxBytes(Long.MAX_VALUE).build();

    /**
     * Prevents instantiation.
     */
    private LimitChecks() {
        throw new AssertionError();
    }

    /**
     * Checks that a picture of the given size is within the limits.
     *
     * @param limits the bounds
     * @param width the declared width in pixels
     * @param height the declared height in pixels
     * @throws MediaException.Malformed if {@code width} or {@code height} is not positive
     * @throws MediaException.LimitExceeded if a side exceeds {@link MediaLimits#maxDimension()} or the area exceeds
     * {@link MediaLimits#maxPixels()}
     */
    public static void checkPicture(MediaLimits limits, int width, int height)
            throws MediaException.Malformed, MediaException.LimitExceeded {
        if (width <= 0 || height <= 0) {
            throw new MediaException.Malformed("invalid picture size " + width + "x" + height);
        }
        checkPictureLimits(limits, width, height);
    }

    /**
     * Checks that a picture of a size its caller has already validated, such as an encoder's or an image
     * operation's own arguments, is within the limits.
     *
     * @param limits the bounds
     * @param width the width in pixels, positive
     * @param height the height in pixels, positive
     * @throws IllegalArgumentException if {@code width} or {@code height} is not positive
     * @throws MediaException.LimitExceeded if a side exceeds {@link MediaLimits#maxDimension()} or the area exceeds
     * {@link MediaLimits#maxPixels()}
     */
    public static void checkPictureLimits(MediaLimits limits, int width, int height)
            throws MediaException.LimitExceeded {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("invalid picture size " + width + "x" + height);
        }
        var maxDimension = limits.maxDimension();
        if (width > maxDimension || height > maxDimension) {
            throw new MediaException.LimitExceeded(Limit.DIMENSION, Math.max(width, height), maxDimension,
                    "picture size " + width + "x" + height + " exceeds the " + maxDimension + " pixel side limit");
        }
        if ((long) width * height > limits.maxPixels()) {
            throw new MediaException.LimitExceeded(Limit.PIXELS, (long) width * height, limits.maxPixels(),
                    "picture size " + width + "x" + height + " exceeds the " + limits.maxPixels() + " pixel area limit");
        }
    }

    /**
     * Checks that a video encoder can convert the pictures it is constructed for: their RGBA form, the largest one a
     * conversion passes through, fits one Java array. An encoder that passed this check never fails for the size of a
     * picture it accepts.
     *
     * @param width the picture width, positive
     * @param height the picture height, positive
     * @throws IllegalArgumentException if a conversion of such a picture cannot fit
     */
    public static void checkEncoderSize(int width, int height) {
        if (4L * width * height > MAX_ARRAY_BYTES) {
            throw new IllegalArgumentException("a " + width + "x" + height + " picture is too large to encode");
        }
    }

    /**
     * Checks that an output fits one Java array.
     *
     * @param bytes the size of the output in bytes
     * @param what the output, a noun phrase for the message, such as {@code "coded frame"}
     * @throws MediaException.CapacityExceeded if the output exceeds {@link #MAX_ARRAY_BYTES}
     */
    public static void checkCapacity(long bytes, String what) throws MediaException.CapacityExceeded {
        if (bytes > MAX_ARRAY_BYTES) {
            throw new MediaException.CapacityExceeded("the " + what + " of " + bytes
                    + " bytes exceeds the largest Java array");
        }
    }

    /**
     * Checks that the area of a picture or mask is within the limits, whatever its sides are.
     *
     * @param limits the bounds
     * @param width the width in pixels, not negative
     * @param height the height in pixels, not negative
     * @param what the picture, a noun phrase for the message, such as {@code "subtitle mask"}
     * @throws MediaException.LimitExceeded if the area exceeds {@link MediaLimits#maxPixels()} or an array
     */
    public static void checkArea(MediaLimits limits, int width, int height, String what)
            throws MediaException.LimitExceeded {
        var pixels = (long) width * height;
        var allowed = Math.min(limits.maxPixels(), MAX_ARRAY_BYTES);
        if (pixels > allowed) {
            throw new MediaException.LimitExceeded(Limit.PIXELS, pixels, allowed, what + " of " + width + "x" + height
                    + " exceeds the " + allowed + " pixel limit");
        }
    }

    /**
     * Checks that a frame count is within the limits.
     *
     * @param limits the bounds
     * @param frames the declared or observed number of frames
     * @throws MediaException.LimitExceeded if {@code frames} exceeds {@link MediaLimits#maxFrames()}
     */
    public static void checkFrames(MediaLimits limits, long frames) throws MediaException.LimitExceeded {
        if (frames > limits.maxFrames()) {
            throw new MediaException.LimitExceeded(Limit.FRAMES, frames, limits.maxFrames(),
                    "frame count " + frames + " exceeds the " + limits.maxFrames() + " frame limit");
        }
    }

    /**
     * Checks that a channel count is within the limits.
     *
     * @param limits the bounds
     * @param channels the declared number of audio channels
     * @throws MediaException.Malformed if {@code channels} is not positive
     * @throws MediaException.LimitExceeded if {@code channels} exceeds {@link MediaLimits#maxChannels()}
     */
    public static void checkChannels(MediaLimits limits, int channels)
            throws MediaException.Malformed, MediaException.LimitExceeded {
        if (channels <= 0) {
            throw new MediaException.Malformed("invalid channel count " + channels);
        }
        if (channels > limits.maxChannels()) {
            throw new MediaException.LimitExceeded(Limit.CHANNELS, channels, limits.maxChannels(),
                    "channel count " + channels + " exceeds the " + limits.maxChannels() + " channel limit");
        }
    }

    /**
     * Checks that a single allocation is within the limits.
     *
     * @param limits the bounds
     * @param bytes the number of bytes about to be allocated
     * @throws MediaException.Malformed if {@code bytes} is negative
     * @throws MediaException.LimitExceeded if {@code bytes} exceeds {@link MediaLimits#maxBytes()} or
     * {@link #MAX_ARRAY_BYTES}
     */
    public static void checkAllocation(MediaLimits limits, long bytes)
            throws MediaException.Malformed, MediaException.LimitExceeded {
        if (bytes < 0) {
            throw new MediaException.Malformed("negative allocation size " + bytes);
        }
        checkAllocationLimits(limits, bytes);
    }

    /**
     * Checks that a single allocation whose size its caller computed from validated values, such as an encoder's
     * own picture size, is within the limits.
     *
     * @param limits the bounds
     * @param bytes the number of bytes about to be allocated, not negative
     * @throws IllegalArgumentException if {@code bytes} is negative
     * @throws MediaException.LimitExceeded if {@code bytes} exceeds {@link MediaLimits#maxBytes()} or
     * {@link #MAX_ARRAY_BYTES}
     */
    public static void checkAllocationLimits(MediaLimits limits, long bytes) throws MediaException.LimitExceeded {
        if (bytes < 0) {
            throw new IllegalArgumentException("negative allocation size " + bytes);
        }
        var allowed = Math.min(limits.maxBytes(), MAX_ARRAY_BYTES);
        if (bytes > allowed) {
            throw new MediaException.LimitExceeded(Limit.BYTES, bytes, allowed,
                    "allocation of " + bytes + " bytes exceeds the " + allowed + " byte limit");
        }
    }

    /**
     * Checks that the number of entries of one structure is within the limits.
     *
     * @param limits the bounds
     * @param entries the number of entries, counting the one about to be added
     * @param what the structure and its entries, a noun phrase for the message, such as {@code "tracks of the movie"}
     * @throws MediaException.LimitExceeded if {@code entries} exceeds {@link MediaLimits#maxEntries()}
     */
    public static void checkEntries(MediaLimits limits, long entries, String what) throws MediaException.LimitExceeded {
        if (entries > limits.maxEntries()) {
            throw new MediaException.LimitExceeded(Limit.ENTRIES, entries, limits.maxEntries(),
                    "more than " + limits.maxEntries() + " " + what);
        }
    }

    /**
     * Checks that a nesting depth of one structure is within the limits.
     *
     * @param limits the bounds
     * @param depth the depth about to be entered, 1 for the outermost level
     * @param what the structure, a noun phrase for the message, such as {@code "XML elements"}
     * @throws MediaException.LimitExceeded if {@code depth} exceeds {@link MediaLimits#maxDepth()}
     */
    public static void checkDepth(MediaLimits limits, int depth, String what) throws MediaException.LimitExceeded {
        if (depth > limits.maxDepth()) {
            throw new MediaException.LimitExceeded(Limit.DEPTH, depth, limits.maxDepth(),
                    what + " nest deeper than " + limits.maxDepth() + " levels");
        }
    }

    /**
     * Returns the number of samples a decoder of a composed image (a grid, an overlay or a derivation) may produce
     * in total: four times {@link MediaLimits#maxPixels()}, saturated at {@link Long#MAX_VALUE}.
     *
     * @param limits the bounds
     * @return the budget, in samples
     */
    public static long pixelBudget(MediaLimits limits) {
        return limits.maxPixels() > Long.MAX_VALUE / 4 ? Long.MAX_VALUE : limits.maxPixels() * 4;
    }
}

package com.github.auties00.smalt.track;

/**
 * Describes the region of the coded pictures of a video track that a player shows: the number of
 * pixels to remove from each edge of a coded picture before it is displayed.
 *
 * <p>A container declares it apart from the bitstream's own cropping (the H.264 and HEVC conformance
 * window), which a decoder has already applied: the MP4 and QuickTime clean aperture box
 * ({@code clap}, ISO/IEC 14496-12 clause 12.1.4) and the Matroska {@code PixelCropTop},
 * {@code PixelCropBottom}, {@code PixelCropLeft} and {@code PixelCropRight} elements (RFC 9559 clause
 * 5.1.4.1.28). The edges are those of the coded picture, before the track's
 * {@linkplain VideoTrack#orientation() orientation} is applied.
 *
 * <p>Instances are immutable and thread-safe.
 *
 * @param top the rows removed from the top; non-negative
 * @param bottom the rows removed from the bottom; non-negative
 * @param left the columns removed from the left; non-negative
 * @param right the columns removed from the right; non-negative
 */
public record VideoCrop(int top, int bottom, int left, int right) {
    /**
     * Validates the amounts.
     *
     * @throws IllegalArgumentException if an amount is negative
     */
    public VideoCrop {
        if (top < 0 || bottom < 0 || left < 0 || right < 0) {
            throw new IllegalArgumentException("invalid crop " + top + "/" + bottom + "/" + left + "/" + right);
        }
    }

    /**
     * Returns whether the crop removes nothing.
     *
     * @return {@code true} when every amount is zero
     */
    public boolean isEmpty() {
        return top == 0 && bottom == 0 && left == 0 && right == 0;
    }

    /**
     * Returns whether the crop leaves at least one pixel of a picture of the given size.
     *
     * @param width the coded picture width
     * @param height the coded picture height
     * @return {@code true} when the shown region is not empty
     */
    public boolean fits(int width, int height) {
        return (long) left + right < width && (long) top + bottom < height;
    }
}

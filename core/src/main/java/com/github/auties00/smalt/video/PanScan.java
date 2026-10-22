package com.github.auties00.smalt.video;

import java.util.List;
import java.util.Objects;

/**
 * Describes the rectangles a display of another aspect ratio may show of a frame instead of the whole frame, as the
 * pan-scan rectangle SEI message of ITU-T H.264 (D.2.4) and H.265 (D.3.4) signals them.
 *
 * <p>Each rectangle is given by the offsets of its edges from the edges of the frame (the cropped frame the decoder
 * outputs), in units of 1/16 of a luma sample: the left edge lies {@code leftOffset / 16} samples right of the
 * frame's left edge, the right edge {@code rightOffset / 16} samples right of the frame's right edge, and likewise
 * downwards for the top and bottom edges. A rectangle inside the frame has a non-negative left and top offset and a
 * non-positive right and bottom offset. A frame of a stream coded as field pictures carries one rectangle for each
 * field, in output order, and a frame shown for three fields one for each of them.
 *
 * <p>Instances are immutable and thread-safe.
 *
 * @param rectangles the rectangles, one to three
 */
public record PanScan(List<Rectangle> rectangles) {
    /**
     * Validates the rectangles.
     *
     * @throws IllegalArgumentException if there are no rectangles or more than three
     */
    public PanScan {
        rectangles = List.copyOf(rectangles);
        if (rectangles.isEmpty() || rectangles.size() > 3) {
            throw new IllegalArgumentException("pan-scan rectangle count outside 1 to 3: " + rectangles.size());
        }
    }

    /**
     * One pan-scan rectangle, as the offsets of its edges in units of 1/16 of a luma sample.
     *
     * @param leftOffset the offset of the left edge from the frame's left edge, positive to the right
     * @param rightOffset the offset of the right edge from the frame's right edge, positive to the right
     * @param topOffset the offset of the top edge from the frame's top edge, positive downwards
     * @param bottomOffset the offset of the bottom edge from the frame's bottom edge, positive downwards
     */
    public record Rectangle(int leftOffset, int rightOffset, int topOffset, int bottomOffset) {
    }

    /**
     * Returns pan-scan data of one rectangle.
     *
     * @param rectangle the one display rectangle, as offsets from the frame's edges
     * @return the pan-scan data
     */
    public static PanScan of(Rectangle rectangle) {
        return new PanScan(List.of(Objects.requireNonNull(rectangle, "rectangle")));
    }
}

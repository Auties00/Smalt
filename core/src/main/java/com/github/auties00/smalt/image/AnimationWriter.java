package com.github.auties00.smalt.image;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ops.ImageOps;
import java.io.IOException;

/**
 * Encodes an animation frame by frame into a sink, the writing counterpart of
 * {@link AnimationReader}.
 *
 * <p>Frames are full-canvas pictures of {@link #width()} by {@link #height()} pixels, written in
 * display order with their display durations through {@link #write(RgbaPicture, long)} or
 * {@link #write(AnimationFrame)}; the frames of an {@link AnimationReader} can be written as they
 * are read. {@link #finish()} completes the file and writes whatever the format holds back to the
 * sink; an instance that is closed without finishing leaves the output incomplete, so it is
 * typically used as:
 * {@snippet :
 * try (var writer = Images.openAnimationWriter(ImageFormat.WEBP, width, height, sink)) {
 *     for (var frame = reader.read(); frame != null; frame = reader.read()) {
 *         writer.write(frame);
 *     }
 *     writer.finish();
 * }
 * }
 *
 * <p>Interrupts: a call that ends with {@link InterruptedException} had no effect: the frame is not taken, the file is
 * not finished, nothing of the call reaches the sink, and the same call or another one can follow. A call that an
 * interrupt reaches after it handed the sink a part of its bytes returns normally instead, with the interrupt status
 * set: it had its whole effect, and the next call writes first what it still owes the sink, so the file is that of a
 * run that was never interrupted. A failed write leaves an incomplete file behind: every later call but {@link
 * #close()} then throws {@link IllegalStateException}.
 *
 * <p>An instance is single-use and not thread-safe.
 *
 * @implSpec Implementations must reject a frame of another size with
 * {@link IllegalArgumentException}, a write or a finish after {@link #finish()} with
 * {@link IllegalStateException}, and must translate output failures into
 * {@link IOException}. A format that stores durations at a coarser precision than
 * microseconds rounds the running end time of each frame, not each duration, so the rounding
 * never accumulates over the animation.
 */
public interface AnimationWriter extends AutoCloseable {
    /**
     * Returns the canvas width.
     *
     * @return the width in pixels
     */
    int width();

    /**
     * Returns the canvas height.
     *
     * @return the height in pixels
     */
    int height();

    /**
     * Adds a frame.
     *
     * <p>The frame's alpha channel is used only when {@link RgbaPicture#hasAlpha()} is set.
     *
     * @param picture        the frame, of the canvas size
     * @param durationMicros the display time in microseconds
     * @throws NullPointerException         if {@code picture} is {@code null}
     * @throws IllegalArgumentException     if the picture size differs from the canvas size, or
     *                                      the duration is negative or exceeds what the format
     *                                      stores
     * @throws IllegalStateException        if the writer is finished
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.Unsupported   if the format cannot code the frame under the writer's options
     * @throws MediaException.LimitExceeded if the frame exceeds the limits the format's encoder codes under
     * @throws MediaException.CapacityExceeded if the file would exceed what the format addresses
     * @throws InterruptedException if the thread is interrupted
     */
    void write(RgbaPicture picture, long durationMicros)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded, InterruptedException;

    /**
     * Adds a frame, using its picture and duration; its timestamp is ignored, since frames are
     * shown back to back.
     *
     * @implSpec The default implementation calls {@link #write(RgbaPicture, long)} with
     * {@link AnimationFrame#picture()}, reduced to 8 bits with {@link ImageOps#toRgba(Picture)} when
     * it is an {@link Rgba16Picture}, and {@link AnimationFrame#durationMicros()}.
     *
     * @param frame the frame, of the canvas size
     * @throws NullPointerException         if {@code frame} is {@code null}
     * @throws IllegalArgumentException     if the picture size differs from the canvas size, or
     *                                      the duration exceeds what the format stores
     * @throws IllegalStateException        if the writer is finished
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.Unsupported   if the format cannot code the frame under the writer's options
     * @throws MediaException.LimitExceeded if the frame exceeds the limits the format's encoder codes under
     * @throws MediaException.CapacityExceeded if the file would exceed what the format addresses
     * @throws InterruptedException if the thread is interrupted
     */
    default void write(AnimationFrame frame)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded, InterruptedException {
        write(ImageOps.toRgba(frame.picture()), frame.durationMicros());
    }

    /**
     * Completes the animation and writes the rest of the file to the sink.
     *
     * @throws IllegalStateException if no frame was written or the writer is already finished
     * @throws IOException     if writing the sink fails
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.Unsupported if the format cannot code the frames held back under the writer's options
     * @throws MediaException.LimitExceeded if the format codes frames when it is finished and one exceeds the limits
     * its encoder codes under
     * @throws MediaException.CapacityExceeded if the file would exceed what the format addresses
     * @throws InterruptedException if the thread is interrupted
     */
    void finish()
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded, InterruptedException;

    /**
     * Releases the writer's resources; the sink is not closed, and an unfinished file is left
     * incomplete.
     */
    @Override
    void close();
}

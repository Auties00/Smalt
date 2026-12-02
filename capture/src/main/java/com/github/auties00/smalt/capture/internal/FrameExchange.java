package com.github.auties00.smalt.capture.internal;

import com.github.auties00.smalt.capture.VideoCaptureSession;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ColorRange;
import com.github.auties00.smalt.image.YuvPicture;

import java.util.Arrays;
import java.util.function.LongSupplier;

/**
 * Hands the newest captured 8-bit 4:2:0 picture from the thread that captures it to the reader of a
 * {@link VideoCaptureSession}, as {@link PictureExchange} describes. The pictures start black.
 */
public final class FrameExchange extends PictureExchange<YuvPicture, VideoCaptureSession.Frame> {
    /**
     * Constructs an exchange that never repeats on the reader's side and times frames with
     * {@link System#nanoTime()} from now.
     *
     * @param width the width of the pictures, positive and even
     * @param height the height of the pictures, positive and even
     * @param color the color of the pictures
     */
    public FrameExchange(int width, int height, ColorInfo color) {
        this(width, height, color, 0, System::nanoTime, System.nanoTime());
    }

    /**
     * Constructs an exchange.
     *
     * @param width the width of the pictures, positive and even
     * @param height the height of the pictures, positive and even
     * @param color the color of the pictures until a frame says otherwise
     * @param repeatNanos the reader-side repeat interval in nanoseconds, or 0 to never repeat
     * @param clock the monotonic nanosecond clock, normally {@link System#nanoTime()}
     * @param originNanos the clock reading at which timestamp zero falls
     * @throws IllegalArgumentException if {@code repeatNanos} is negative
     */
    public FrameExchange(int width, int height, ColorInfo color, long repeatNanos, LongSupplier clock, long originNanos) {
        super(black(width, height, color), repeatNanos, clock, originNanos);
    }

    /**
     * Allocates the black pictures of an exchange.
     *
     * @param width the width in pixels
     * @param height the height in pixels
     * @param color the color description, whose range sets the black level
     * @return the pictures
     */
    private static YuvPicture[] black(int width, int height, ColorInfo color) {
        var slots = new YuvPicture[SLOTS];
        var black = (byte) (color.range() == ColorRange.LIMITED ? 16 : 0);
        for (var i = 0; i < SLOTS; i++) {
            var picture = YuvPicture.allocate(width, height, ChromaFormat.YUV420, false, color);
            Arrays.fill(picture.y(), black);
            slots[i] = picture;
        }
        return slots;
    }

    @Override
    Object luma(YuvPicture picture) {
        return picture.y();
    }

    @Override
    VideoCaptureSession.Frame frame(YuvPicture picture, long timestampMicros) {
        return new VideoCaptureSession.Frame(picture, timestampMicros);
    }
}

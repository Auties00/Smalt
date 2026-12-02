package com.github.auties00.smalt.capture.internal;

import com.github.auties00.smalt.capture.HdrCaptureSession;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.Yuv16Picture;

import java.util.Arrays;

/**
 * Hands the newest captured 10-bit picture from the thread that captures it to the reader of an
 * {@link HdrCaptureSession}, as {@link PictureExchange} describes. The pictures are 4:2:0 in the color of
 * {@link HdrCaptureSession#COLOR} and start black (luma 64).
 */
public final class HdrFrameExchange extends PictureExchange<Yuv16Picture, HdrCaptureSession.Frame> {
    /**
     * Constructs an exchange that times frames with {@link System#nanoTime()} from a given origin.
     *
     * @param width the width of the pictures, positive and even
     * @param height the height of the pictures, positive and even
     * @param repeatNanos the reader-side repeat interval in nanoseconds, or 0 to never repeat
     * @param originNanos the {@link System#nanoTime()} reading at which timestamp zero falls
     * @throws IllegalArgumentException if {@code repeatNanos} is negative
     */
    public HdrFrameExchange(int width, int height, long repeatNanos, long originNanos) {
        super(black(width, height), repeatNanos, System::nanoTime, originNanos);
    }

    /**
     * Allocates the black pictures of an exchange.
     *
     * @param width the width in pixels
     * @param height the height in pixels
     * @return the pictures
     */
    private static Yuv16Picture[] black(int width, int height) {
        var slots = new Yuv16Picture[SLOTS];
        for (var i = 0; i < SLOTS; i++) {
            var picture = Yuv16Picture.allocate(width, height, ChromaFormat.YUV420, HdrCaptureSession.BIT_DEPTH, false,
                    HdrCaptureSession.COLOR);
            Arrays.fill(picture.y(), (short) (16 << (HdrCaptureSession.BIT_DEPTH - 8)));
            slots[i] = picture;
        }
        return slots;
    }

    @Override
    Object luma(Yuv16Picture picture) {
        return picture.y();
    }

    @Override
    HdrCaptureSession.Frame frame(Yuv16Picture picture, long timestampMicros) {
        return new HdrCaptureSession.Frame(picture, timestampMicros);
    }
}

package com.github.auties00.smalt.capture.internal.macos;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.capture.CaptureDevice;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.CaptureLimits;
import com.github.auties00.smalt.capture.internal.FrameExchange;
import com.github.auties00.smalt.capture.internal.HdrFrameExchange;
import com.github.auties00.smalt.capture.internal.PictureExchange;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.Picture;

import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Implements the frame delivery and the close protocol shared by the macOS sessions.
 *
 * <p>A session owns a {@link PictureExchange} of three pictures: a {@link FrameExchange} of 8-bit pictures,
 * or the {@link HdrFrameExchange} of a high-dynamic-range stream. The native side captures into the
 * exchange from its own thread; {@link #read()} takes frames from it and, while waiting, checks
 * every {@link #HEALTH_CHECK_NANOS} whether the device is still {@link #alive() alive}.
 * {@link #close()} first closes the exchange, which wakes a blocked reader, then releases the
 * native resources exactly once, under a lock that also guards the health checks so that no
 * native call runs on a released object. The subclasses implement the public session interface whose
 * frames they deliver.
 *
 * @param <P> the kind of picture
 * @param <F> the kind of frame
 */
abstract sealed class MacCaptureSession<P extends Picture, F>
        permits MacCameraSession, MacStreamSession, MacSnapshotSession {
    /**
     * How often a waiting reader checks the device.
     */
    private static final long HEALTH_CHECK_NANOS = TimeUnit.MILLISECONDS.toNanos(250);

    /**
     * The captured device.
     */
    private final CaptureDevice device;

    /**
     * The width of the delivered pictures.
     */
    private final int width;

    /**
     * The height of the delivered pictures.
     */
    private final int height;

    /**
     * The exchange between the capturing thread and the reader.
     */
    final PictureExchange<P, F> exchange;

    /**
     * The {@link System#nanoTime()} reading at which the timestamp zero of the exchange falls.
     */
    final long originNanos;

    /**
     * Guards {@link #released} and the native calls of health checks and release.
     */
    private final ReentrantLock state;

    /**
     * Whether the native resources were released.
     */
    private boolean released;

    /**
     * Takes over the exchange of the pictures.
     *
     * @param device the captured device
     * @param exchange the exchange, made by {@link #exchange} or {@link #hdrExchange}
     * @param originNanos the {@link System#nanoTime()} reading at which the timestamp zero of the exchange
     * falls
     */
    MacCaptureSession(CaptureDevice device, PictureExchange<P, F> exchange, long originNanos) {
        this.device = Objects.requireNonNull(device, "device");
        this.width = exchange.width();
        this.height = exchange.height();
        this.exchange = exchange;
        this.originNanos = originNanos;
        this.state = new ReentrantLock();
    }

    /**
     * Allocates the exchange of 8-bit pictures.
     *
     * @param width the picture width, even and positive
     * @param height the picture height, even and positive
     * @param repeatNanos the repeat interval of the exchange, or {@code 0}
     * @param originNanos the {@link System#nanoTime()} reading at which timestamp zero falls
     * @return the exchange
     * @throws IllegalArgumentException if a dimension is odd or not positive
     * @throws CaptureException.Unsupported if the pictures would exceed {@link MediaLimits#DEFAULT}
     */
    static FrameExchange exchange(int width, int height, long repeatNanos, long originNanos)
            throws CaptureException.Unsupported {
        checkSize(width, height, 1);
        return new FrameExchange(width, height, ColorInfo.BT709_LIMITED, repeatNanos, System::nanoTime, originNanos);
    }

    /**
     * Allocates the exchange of 10-bit pictures.
     *
     * @param width the picture width, even and positive
     * @param height the picture height, even and positive
     * @param repeatNanos the repeat interval of the exchange, or {@code 0}
     * @param originNanos the {@link System#nanoTime()} reading at which timestamp zero falls
     * @return the exchange
     * @throws IllegalArgumentException if a dimension is odd or not positive
     * @throws CaptureException.Unsupported if the pictures would exceed {@link MediaLimits#DEFAULT}
     */
    static HdrFrameExchange hdrExchange(int width, int height, long repeatNanos, long originNanos)
            throws CaptureException.Unsupported {
        checkSize(width, height, 2);
        return new HdrFrameExchange(width, height, repeatNanos, originNanos);
    }

    /**
     * Checks the size of the pictures of an exchange.
     *
     * @param width the picture width
     * @param height the picture height
     * @param sampleBytes the bytes of a sample
     * @throws IllegalArgumentException if a dimension is odd or not positive
     * @throws CaptureException.Unsupported if the three pictures would exceed {@link MediaLimits#DEFAULT}
     */
    private static void checkSize(int width, int height, int sampleBytes) throws CaptureException.Unsupported {
        if (width <= 0 || height <= 0 || (width & 1) != 0 || (height & 1) != 0) {
            throw new IllegalArgumentException("invalid capture size " + width + "x" + height);
        }
        CaptureLimits.checkPicture("the capture", width, height);
        CaptureLimits.checkAllocation("the capture", 3L * width * height * 3 / 2 * sampleBytes);
    }

    /**
     * {@return the captured device}
     */
    public CaptureDevice device() {
        return device;
    }

    /**
     * {@return the width of the delivered pictures}
     */
    public int width() {
        return width;
    }

    /**
     * {@return the height of the delivered pictures}
     */
    public int height() {
        return height;
    }

    /**
     * Returns the next frame, waiting for it and checking the health of the device meanwhile.
     *
     * @return the frame, or {@code null} once the session is closed or the device stopped
     * @throws CaptureException if the device fails
     * @throws InterruptedException if the calling thread is interrupted while waiting
     */
    public F read() throws CaptureException, InterruptedException {
        while (true) {
            var frame = exchange.poll(HEALTH_CHECK_NANOS);
            if (frame != null || exchange.isDone()) {
                return frame;
            }
            checkHealth();
        }
    }

    /**
     * Ends the exchange when the device stopped.
     */
    private void checkHealth() {
        state.lock();
        try {
            if (!released && !alive()) {
                exchange.finish();
            }
        } finally {
            state.unlock();
        }
    }

    /**
     * Closes the exchange and releases the native resources once.
     */
    public void close() {
        exchange.close();
        state.lock();
        try {
            if (released) {
                return;
            }
            released = true;
            PlatformThreads.run(this::release);
        } finally {
            state.unlock();
        }
    }

    /**
     * Returns whether the device still delivers frames.
     *
     * <p>Called with the state lock held and the resources not released; may call native code.
     *
     * @return whether the device is running
     */
    boolean alive() {
        return true;
    }

    /**
     * Stops capturing and releases every native resource.
     *
     * <p>Called once, with the state lock held, on a platform thread inside an autorelease pool.
     *
     * @implSpec
     * Implementations must tolerate resources that were never created, since a session that
     * failed to start is released too, and must not throw.
     */
    abstract void release();
}

package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.CaptureDevice;
import com.github.auties00.smalt.capture.ScreenCaptureOptions;
import com.github.auties00.smalt.capture.VideoCaptureSession;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.FramePacing;
import com.github.auties00.smalt.capture.internal.Pictures;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.track.Rational;

import java.util.Objects;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Captures a screen at a fixed frame rate by grabbing it when a frame is due.
 *
 * <p>Frame {@code n} is due one period after frame {@code n - 1} was due. {@link #read()} waits
 * until the next frame is due and grabs the screen then, so a reader that keeps up receives
 * frames at the requested rate, and a reader slower than the rate grabs immediately and always
 * receives the current content. A read that comes more than one period late restarts the cadence
 * from its grab. The wait is a {@link Condition} wait, so {@link #close()} from another thread
 * ends it at once and the read returns {@code null}; the grab and the close are serialized by one
 * lock, so the grabber is never released during a grab. Timestamps are taken from
 * {@link System#nanoTime()} after each grab, relative to the creation of the session, and are
 * strictly increasing. A session with an output size scales each grabbed picture to it, as
 * {@link Pictures#fit(YuvPicture, YuvPicture)} does.
 */
final class PacedCaptureSession implements VideoCaptureSession {
    /**
     * The captured device.
     */
    private final CaptureDevice device;

    /**
     * The source of the pictures.
     */
    private final ScreenGrabber grabber;

    /**
     * The frame period in nanoseconds.
     */
    private final long periodNanos;

    /**
     * The time the session was created, the origin of the timestamps.
     */
    private final long originNanos;

    /**
     * Serializes reads, grabs and the close.
     */
    private final ReentrantLock lock = new ReentrantLock();

    /**
     * Signaled when the session closes.
     */
    private final Condition closing = lock.newCondition();

    /**
     * The time the next frame is due; guarded by {@link #lock}.
     */
    private long nextDue;

    /**
     * Whether a frame was grabbed; guarded by {@link #lock}.
     */
    private boolean started;

    /**
     * The timestamp of the last frame; guarded by {@link #lock}.
     */
    private long lastTimestamp = -1;

    /**
     * Whether the session is closed; guarded by {@link #lock}.
     */
    private boolean closed;

    /**
     * Whether the screen disappeared; guarded by {@link #lock}.
     */
    private boolean stopped;

    /**
     * The size of the delivered pictures, or {@code null} for the grabber's.
     */
    private final ScreenCaptureOptions.Size output;

    /**
     * The scaled picture of the last read, or {@code null}; guarded by {@link #lock}.
     */
    private YuvPicture scaled;

    /**
     * Creates a session over a grabber that delivers the grabber's pictures as they are.
     *
     * @param device  the captured device
     * @param grabber the grabber, owned by the session from now on
     * @param frameRate the frames per second
     * @throws NullPointerException if an argument is {@code null}
     */
    PacedCaptureSession(CaptureDevice device, ScreenGrabber grabber, Rational frameRate) {
        this(device, grabber, frameRate, null);
    }

    /**
     * Creates a session over a grabber.
     *
     * @param device  the captured device
     * @param grabber the grabber, owned by the session from now on
     * @param frameRate the frames per second
     * @param output the size of the delivered pictures, or {@code null} for the grabber's
     * @throws NullPointerException if an argument other than {@code output} is {@code null}
     */
    PacedCaptureSession(CaptureDevice device, ScreenGrabber grabber, Rational frameRate, ScreenCaptureOptions.Size output) {
        this.device = Objects.requireNonNull(device, "device");
        this.grabber = Objects.requireNonNull(grabber, "grabber");
        this.periodNanos = FramePacing.periodNanos(Objects.requireNonNull(frameRate, "frameRate"));
        this.output = output;
        this.originNanos = System.nanoTime();
    }

    /**
     * {@return the {@link System#nanoTime()} reading at which timestamp zero falls}
     */
    long originNanos() {
        return originNanos;
    }

    @Override
    public CaptureDevice device() {
        return device;
    }

    @Override
    public int width() {
        return output == null ? grabber.width() : output.width();
    }

    @Override
    public int height() {
        return output == null ? grabber.height() : output.height();
    }

    @Override
    public Frame read() throws MediaException.LimitExceeded, MediaException.Unsupported,
            MediaException.CapacityExceeded, CaptureException.DeviceFailure, CaptureException.Unsupported,
            InterruptedException {
        lock.lockInterruptibly();
        try {
            if (started) {
                long remaining;
                while (!closed && (remaining = nextDue - System.nanoTime()) > 0) {
                    closing.awaitNanos(remaining);
                }
            }
            if (closed || stopped) {
                return null;
            }
            var picture = grabber.grab();
            var grabbed = System.nanoTime();
            if (picture == null) {
                stopped = true;
                return null;
            }
            var due = started ? nextDue : grabbed;
            nextDue = due + periodNanos;
            if (nextDue <= grabbed) {
                nextDue = grabbed + periodNanos;
            }
            started = true;
            var timestamp = Math.max((grabbed - originNanos) / 1_000, lastTimestamp + 1);
            lastTimestamp = timestamp;
            if (output != null) {
                scaled = Pictures.reuse(scaled, output.width(), output.height(), picture.color());
                Pictures.fit(picture, scaled);
                picture = scaled;
            }
            return new Frame(picture, timestamp);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() {
        lock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            closing.signalAll();
            grabber.close();
        } finally {
            lock.unlock();
        }
    }
}

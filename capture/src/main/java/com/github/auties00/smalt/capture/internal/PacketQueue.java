package com.github.auties00.smalt.capture.internal;

import com.github.auties00.smalt.capture.CameraPixelFormat;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.convert.CompressedFrames;
import com.github.auties00.smalt.track.Packet;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * Hands the compressed frames of a camera from the capture thread to the reader of a
 * {@link com.github.auties00.smalt.capture.CompressedCaptureSession}.
 *
 * <p>Frames are queued in order, up to a capacity. A frame offered to a full queue drops the queued frames
 * and the queue then refuses every frame that is not a key frame, so that the reader resumes on a frame it
 * can decode. The queue has the end-of-stream semantics of {@link FrameExchange}: {@link #take()} returns
 * {@code null} after {@link #close()} and, once the queued frames are read, after {@link #finish()}, and
 * throws the failure of {@link #fail(Throwable)} once. Timestamps are microseconds since the queue was
 * created, on the monotonic clock. This class is thread-safe.
 */
public final class PacketQueue {
    /**
     * The number of frames queued by default, a few seconds of a camera.
     */
    public static final int DEFAULT_CAPACITY = 120;

    /**
     * Guards the state.
     */
    private final ReentrantLock lock = new ReentrantLock();

    /**
     * Signals a new frame or the end.
     */
    private final Condition changed = lock.newCondition();

    /**
     * The queued frames, oldest first.
     */
    private final ArrayDeque<Packet> queue = new ArrayDeque<>();

    /**
     * The compressed format of the frames.
     */
    private final CameraPixelFormat format;

    /**
     * The largest number of queued frames.
     */
    private final int capacity;

    /**
     * The monotonic clock, in nanoseconds.
     */
    private final LongSupplier clock;

    /**
     * The clock reading timestamps count from.
     */
    private final long originNanos;

    /**
     * Whether frames are refused until the next key frame.
     */
    private boolean resyncing;

    /**
     * The number of frames dropped.
     */
    private long dropped;

    /**
     * Whether {@link #close()} was called.
     */
    private boolean closed;

    /**
     * Whether the camera stopped.
     */
    private boolean finished;

    /**
     * The failure not yet thrown by {@link #take()}, or {@code null}.
     */
    private Throwable failure;

    /**
     * Creates a queue of the default capacity on the system's monotonic clock.
     *
     * @param format the compressed format of the frames
     */
    public PacketQueue(CameraPixelFormat format) {
        this(format, DEFAULT_CAPACITY, System::nanoTime, System.nanoTime());
    }

    /**
     * Creates a queue.
     *
     * @param format the compressed format of the frames
     * @param capacity the largest number of queued frames, positive
     * @param clock the monotonic clock, in nanoseconds
     * @param originNanos the clock reading timestamps count from
     * @throws IllegalArgumentException if {@code format} is not compressed or {@code capacity} is not positive
     */
    public PacketQueue(CameraPixelFormat format, int capacity, LongSupplier clock, long originNanos) {
        this.format = Objects.requireNonNull(format, "format");
        if (!format.compressed()) {
            throw new IllegalArgumentException(format + " is not a compressed format");
        }
        if (capacity <= 0) {
            throw new IllegalArgumentException("invalid capacity " + capacity);
        }
        this.capacity = capacity;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.originNanos = originNanos;
    }

    /**
     * Returns the compressed format of the frames.
     *
     * @return the format
     */
    public CameraPixelFormat format() {
        return format;
    }

    /**
     * Returns the time since the queue was created.
     *
     * @return the microseconds
     */
    public long micros() {
        return (clock.getAsLong() - originNanos) / 1_000;
    }

    /**
     * Queues a frame.
     *
     * @param data the frame's bytes, copied
     * @param length the number of bytes of the frame
     * @param timestampMicros the capture time, from {@link #micros()} or a device clock anchored to it
     * @return whether the frame was queued
     */
    public boolean offer(byte[] data, int length, long timestampMicros) {
        var copy = Arrays.copyOf(data, Math.min(length, data.length));
        var key = CompressedFrames.keyFrame(format, copy, copy.length);
        lock.lock();
        try {
            if (closed || finished) {
                return false;
            }
            if (queue.size() >= capacity) {
                dropped += queue.size();
                queue.clear();
                resyncing = true;
            }
            if (resyncing && !key) {
                dropped++;
                return false;
            }
            resyncing = false;
            queue.addLast(new Packet(0, copy, timestampMicros, timestampMicros, Packet.UNKNOWN_DURATION, key));
            changed.signalAll();
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns the oldest queued frame, blocking until one arrives.
     *
     * @return the frame, or {@code null} once the queue is closed, or finished and empty
     * @throws CaptureException the failure of {@link #fail(Throwable)}, once, after the queued frames
     * @throws InterruptedException if the calling thread is interrupted while waiting
     */
    public Packet take() throws CaptureException, InterruptedException {
        lock.lockInterruptibly();
        try {
            while (true) {
                if (closed) {
                    return null;
                }
                var next = queue.pollFirst();
                if (next != null) {
                    return next;
                }
                if (failure != null) {
                    var error = failure;
                    failure = null;
                    throw Native.raise(error);
                }
                if (finished) {
                    return null;
                }
                changed.await();
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns the number of frames dropped because the queue was full.
     *
     * @return the count
     */
    public long dropped() {
        lock.lock();
        try {
            return dropped;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns whether the queue no longer accepts frames.
     *
     * @return whether it is closed or finished
     */
    public boolean isStopped() {
        lock.lock();
        try {
            return closed || finished;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Marks the end of the camera's frames; the queued frames are still read.
     */
    public void finish() {
        lock.lock();
        try {
            finished = true;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Ends the frames with a failure, thrown by {@link #take()} after the queued frames.
     *
     * @param error the failure: a {@link CaptureException}, or the unchecked exception or error of a
     * defect
     */
    public void fail(Throwable error) {
        lock.lock();
        try {
            if (!closed && !finished) {
                failure = error;
                finished = true;
                changed.signalAll();
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Closes the queue, discarding the queued frames; a blocked {@link #take()} returns {@code null}.
     */
    public void close() {
        lock.lock();
        try {
            closed = true;
            queue.clear();
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }
}

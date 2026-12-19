package com.github.auties00.smalt.capture.internal.audio;

import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.Native;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Queues interleaved float frames between a device thread and the caller of a session, without a lock on the
 * device's side.
 *
 * <p>The ring holds up to {@link #capacity()} frames of {@link #channels()} samples each. Frames
 * are counted from the start of the stream: {@link #head()} is the number of frames ever
 * appended, {@link #tail()} the number ever consumed or dropped, and their difference the frames
 * queued. A capture session's device thread {@linkplain #append(float[], int, int, long) appends},
 * dropping the oldest frames when full, and its reader {@linkplain #read(float[], int, int)
 * reads}, blocking; a playback session's writer {@linkplain #write(float[], int, int) writes},
 * blocking while full, and its device thread {@linkplain #poll(float[], int, int) polls}. The
 * device side never blocks and never allocates.
 *
 * <p>Only the producer moves {@link #head()}, with a release store after its samples. Both sides move
 * {@link #tail()}, by compare-and-set: the consumer after it copied frames out, and a capture producer that finds the
 * ring full, before it overwrites the oldest frames. A consumer whose compare-and-set fails copied frames that may
 * have been overwritten meanwhile, so it discards them and copies again from the new tail: frames are dropped whole,
 * never torn. A suspended playback ring drops frames the same way from the writer's side. Two device threads may
 * deliver at once while a unit is replaced: the second producer of a capture ring finds the first one appending and
 * drops its block (counted as dropped) rather than wait, and two consumers of a playback ring race on the tail as a
 * consumer and a producer do. Readers of a capture ring take turns through a lock the device never takes, and so do
 * writers of a playback ring.
 *
 * <p>A reader or writer that has to wait parks, and the other side unparks it after it moved its index; the wait is
 * also bounded by {@link #WAIT_NANOS}, so a missed wake-up costs at most that. Nothing spins.
 *
 * <p>The ring ends in one of three ways: {@link #close()} by the session (blocked and later
 * reads and writes return at once), {@link #end()} when the device stops, or
 * {@link #fail(Throwable)} when it fails, whose exception the next read or write throws
 * once, after the frames queued before the failure have been read. The ring is thread-safe.
 *
 * <p>While the device of a playback session is away for a moment, the ring is {@linkplain #suspend(int) suspended}: it
 * drops its oldest frames as fast as the device would have played them, so a writer goes on at its pace and the queue
 * is no longer afterwards than it was before.
 */
public final class AudioRing {
    /**
     * The longest park of a waiting reader or writer before it looks again, in nanoseconds: a bound on a missed
     * wake-up, and the pace at which a writer of a full suspended ring looks for dropped frames.
     */
    private static final long WAIT_NANOS = 5_000_000L;

    /**
     * The handles of the indices and the flags.
     */
    private static final VarHandle HEAD, TAIL, APPENDING, DROPPED, FAILURE;

    static {
        try {
            var lookup = MethodHandles.lookup();
            HEAD = lookup.findVarHandle(AudioRing.class, "head", long.class);
            TAIL = lookup.findVarHandle(AudioRing.class, "tail", long.class);
            APPENDING = lookup.findVarHandle(AudioRing.class, "appending", boolean.class);
            DROPPED = lookup.findVarHandle(AudioRing.class, "dropped", long.class);
            FAILURE = lookup.findVarHandle(AudioRing.class, "failure", Throwable.class);
        } catch (ReflectiveOperationException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    /**
     * The number of samples of one frame.
     */
    private final int channels;

    /**
     * The capacity in frames.
     */
    private final int capacity;

    /**
     * The samples, {@code capacity * channels} long; frame {@code n} of the stream lives at
     * {@code (n % capacity) * channels}.
     */
    private final float[] data;

    /**
     * Lets readers of a capture ring take turns, and writers of a playback ring; never taken by a device thread.
     */
    private final ReentrantLock turns = new ReentrantLock();

    /**
     * The number of frames ever appended; written by the producer only, with release.
     */
    @SuppressWarnings("unused")
    private volatile long head;

    /**
     * The number of frames ever consumed or dropped; moved by compare-and-set.
     */
    @SuppressWarnings("unused")
    private volatile long tail;

    /**
     * Whether a capture producer is appending.
     */
    @SuppressWarnings("unused")
    private volatile boolean appending;

    /**
     * The frames a capture producer dropped: overwritten, skipped or refused.
     */
    private volatile long dropped;

    /**
     * The stream position of the first frame of the newest appended block and its stamp.
     */
    private final StampCell anchor = new StampCell();

    /**
     * The tail position at which the last {@link #read(float[], int, int)} started.
     */
    private volatile long readStart;

    /**
     * The thread parked for frames, or {@code null}.
     */
    private volatile Thread reader;

    /**
     * The thread parked for room or for the ring to drain, or {@code null}.
     */
    private volatile Thread writer;

    /**
     * Whether the session closed the ring.
     */
    private volatile boolean closed;

    /**
     * Whether the device stopped or failed.
     */
    private volatile boolean ended;

    /**
     * The failure to report once, or {@code null}.
     */
    @SuppressWarnings("unused")
    private volatile Throwable failure;

    /**
     * The frames dropped per second while the ring is suspended, or {@code 0}.
     */
    private volatile int dropRate;

    /**
     * The {@link System#nanoTime()} up to which a suspended ring has dropped frames; writer side only.
     */
    private volatile long droppedUntil;

    /**
     * Creates an empty ring.
     *
     * @param channels the number of samples of one frame; positive
     * @param capacity the capacity in frames; positive
     * @throws IllegalArgumentException if an argument is not positive or the ring would exceed
     *                                  the largest array
     */
    public AudioRing(int channels, int capacity) {
        if (channels <= 0 || capacity <= 0 || (long) channels * capacity > Integer.MAX_VALUE - 8) {
            throw new IllegalArgumentException("invalid ring of " + capacity + " frames of " + channels + " channels");
        }
        this.channels = channels;
        this.capacity = capacity;
        this.data = new float[channels * capacity];
    }

    /**
     * Returns the number of samples of one frame.
     *
     * @return the channel count
     */
    public int channels() {
        return channels;
    }

    /**
     * Returns the capacity.
     *
     * @return the capacity in frames
     */
    public int capacity() {
        return capacity;
    }

    /**
     * Returns the number of frames ever appended.
     *
     * @return the head position
     */
    public long head() {
        return (long) HEAD.getAcquire(this);
    }

    /**
     * Returns the number of frames ever consumed or dropped.
     *
     * @return the tail position
     */
    public long tail() {
        return (long) TAIL.getAcquire(this);
    }

    /**
     * Returns the position of the first frame the last successful {@link #read(float[], int, int)}
     * returned.
     *
     * @return the stream position, in frames
     */
    public long readStart() {
        return readStart;
    }

    /**
     * Returns the frames a capture producer dropped so far: the oldest queued ones it overwrote, those of a block
     * larger than the ring, and those of a block it refused while another producer appended.
     *
     * @return the frames
     */
    public long dropped() {
        return dropped;
    }

    /**
     * Reads the stamp of the newest appended block with the stream position of its first frame.
     *
     * @param into receives the position at index 0 and the stamp at index 1
     * @return whether a block was appended with a stamp
     */
    public boolean anchor(long[] into) {
        return anchor.read(into);
    }

    /**
     * Returns the number of frames queued.
     *
     * @return the frames between tail and head
     */
    public int size() {
        dropDue();
        var tail = (long) TAIL.getAcquire(this);
        return (int) Math.max(0, Math.min(capacity, (long) HEAD.getAcquire(this) - tail));
    }

    /**
     * Appends frames without blocking or allocating, dropping the oldest queued frames when the ring is full; called
     * by the device thread of a capture session.
     *
     * <p>When more frames are appended than the ring holds, only the newest {@link #capacity()}
     * are kept. Frames appended after the ring ended are discarded, and so are those of a block appended while
     * another device thread appends (the frames are counted as dropped then).
     *
     * @param source the interleaved samples
     * @param offset the index of the first sample
     * @param frames the number of frames; non-negative
     * @param stamp the stamp of the first frame, which {@link #anchor(long[])} returns with its position
     * @return the number of frames dropped, queued ones and appended ones
     */
    public long append(float[] source, int offset, int frames, long stamp) {
        if (closed || ended || frames == 0) {
            return 0;
        }
        if (!APPENDING.compareAndSet(this, false, true)) {
            DROPPED.getAndAdd(this, (long) frames);
            return frames;
        }
        try {
            var head = (long) HEAD.getOpaque(this);
            var skip = Math.max(0, frames - capacity);
            // the oldest frame that stays; the tail moves past every frame the block overwrites or skips before any
            // is written, so a reader copying them fails its compare-and-set and copies again
            var keep = head + frames - capacity;
            var lost = 0L;
            var tail = (long) TAIL.getAcquire(this);
            while (tail < keep) {
                if (TAIL.compareAndSet(this, tail, keep)) {
                    lost = keep - tail;
                    break;
                }
                tail = (long) TAIL.getAcquire(this);
            }
            anchor.write(head + skip, stamp);
            copyIn(source, offset + skip * channels, head + skip, frames - skip);
            HEAD.setRelease(this, head + frames);
            if (lost != 0) {
                DROPPED.getAndAdd(this, lost);
            }
            wakeReader();
            return lost;
        } finally {
            APPENDING.setRelease(this, false);
        }
    }

    /**
     * Removes up to {@code frames} frames without blocking or allocating; called by the device thread of a playback
     * session.
     *
     * @param target receives the interleaved samples
     * @param offset the index of the first sample written
     * @param frames the largest number of frames to remove
     * @return the number of frames removed
     */
    public int poll(float[] target, int offset, int frames) {
        while (true) {
            var tail = (long) TAIL.getAcquire(this);
            var count = (int) Math.min(frames, Math.min(capacity, (long) HEAD.getAcquire(this) - tail));
            if (count <= 0) {
                return 0;
            }
            copyOut(target, offset, tail, count);
            if (TAIL.compareAndSet(this, tail, tail + count)) {
                wakeWriter();
                return count;
            }
        }
    }

    /**
     * Reads frames, blocking until {@code frames} are queued or the ring ends.
     *
     * <p>A read of at most half the capacity takes its frames at once, when they are all queued. A
     * longer read, which the ring cannot hold at once, takes them in chunks of at least half the
     * capacity as they arrive. Readers take turns.
     *
     * @param target receives the interleaved samples
     * @param offset the index of the first sample written
     * @param frames the number of frames; non-negative
     * @return the number of frames read: {@code frames}; fewer when the ring ended meanwhile, or
     *         when the thread was interrupted after part of a long read was taken, in which case
     *         its interrupt status is set; or {@code -1} when it had ended with nothing queued
     * @throws CaptureException the device's failure, once, when no frame is left
     * @throws InterruptedException if the calling thread is interrupted before any frame was
     *                              taken; nothing is consumed then
     */
    public int read(float[] target, int offset, int frames) throws CaptureException, InterruptedException {
        turns.lockInterruptibly();
        try {
            var copied = 0;
            var chunk = Math.max(1, capacity / 2);
            while (true) {
                if (closed) {
                    return copied > 0 ? copied : -1;
                }
                var remaining = frames - copied;
                var ended = this.ended;
                var tail = (long) TAIL.getAcquire(this);
                var head = (long) HEAD.getAcquire(this);
                // a tail read before an overrun and a head read after it may lie more than the ring apart
                var queued = Math.min(capacity, head - tail);
                if (queued >= Math.min(remaining, chunk) || (ended && queued > 0)) {
                    var count = (int) Math.min(remaining, queued);
                    copyOut(target, offset + copied * channels, tail, count);
                    if (!TAIL.compareAndSet(this, tail, tail + count)) {
                        // the producer overwrote the oldest frames meanwhile: copy again from the new tail
                        continue;
                    }
                    if (copied == 0) {
                        readStart = tail;
                    }
                    copied += count;
                    if (copied == frames) {
                        return copied;
                    }
                    continue;
                }
                if (ended) {
                    if (copied > 0) {
                        return copied;
                    }
                    throwFailure();
                    return frames == 0 ? 0 : -1;
                }
                if (!await(true, head)) {
                    if (copied == 0) {
                        throw new InterruptedException();
                    }
                    Thread.currentThread().interrupt();
                    return copied;
                }
            }
        } finally {
            turns.unlock();
        }
    }

    /**
     * Writes frames, blocking while the ring is full. Writers take turns.
     *
     * @param source the interleaved samples
     * @param offset the index of the first sample
     * @param frames the number of frames; non-negative
     * @return the number of frames written: {@code frames}, or fewer when the ring ended
     *         meanwhile
     * @throws CaptureException the device's failure, once
     * @throws InterruptedException if the calling thread is interrupted while waiting; the frames
     *                              written so far stay queued
     */
    public int write(float[] source, int offset, int frames) throws CaptureException, InterruptedException {
        turns.lockInterruptibly();
        try {
            var written = 0;
            while (written < frames) {
                if (closed) {
                    return written;
                }
                if (ended) {
                    throwFailure();
                    return written;
                }
                dropDue();
                var head = (long) HEAD.getOpaque(this);
                var tail = (long) TAIL.getAcquire(this);
                var free = (int) (capacity - (head - tail));
                if (free <= 0) {
                    if (!await(false, tail)) {
                        throw new InterruptedException();
                    }
                    continue;
                }
                var count = Math.min(free, frames - written);
                copyIn(source, offset + written * channels, head, count);
                HEAD.setRelease(this, head + count);
                written += count;
                wakeReader();
            }
            return written;
        } finally {
            turns.unlock();
        }
    }

    /**
     * Waits until every queued frame has been consumed or the ring ends.
     *
     * @throws CaptureException the device's failure, once
     * @throws InterruptedException if the calling thread is interrupted while waiting
     */
    public void awaitEmpty() throws CaptureException, InterruptedException {
        while (true) {
            dropDue();
            var tail = (long) TAIL.getAcquire(this);
            if ((long) HEAD.getAcquire(this) <= tail || closed || ended) {
                break;
            }
            if (!await(false, tail)) {
                throw new InterruptedException();
            }
        }
        if (ended && !closed) {
            throwFailure();
        }
    }

    /**
     * Closes the ring: waiting readers and writers return at once, and later calls report the end.
     */
    public void close() {
        closed = true;
        wakeAll();
    }

    /**
     * Marks the device as stopped: readers receive the queued frames, then the end.
     */
    public void end() {
        ended = true;
        wakeAll();
    }

    /**
     * Marks the device as failed and stopped.
     *
     * @param exception the failure, thrown once by a read or write: a {@link CaptureException}, or the unchecked
     * exception or error of a defect
     */
    public void fail(Throwable exception) {
        if (!closed && !ended) {
            FAILURE.compareAndSet(this, null, exception);
        }
        ended = true;
        wakeAll();
    }

    /**
     * Returns whether the ring was closed or the device stopped.
     *
     * @return whether the device thread should stop
     */
    public boolean stopped() {
        return closed || ended;
    }

    /**
     * Starts dropping the oldest frames as time passes, because the device cannot take them now.
     *
     * @param framesPerSecond the frames to drop per second, the stream's rate
     */
    public void suspend(int framesPerSecond) {
        droppedUntil = System.nanoTime();
        dropRate = framesPerSecond;
        wakeWriter();
    }

    /**
     * Stops dropping frames: the device takes them again.
     */
    public void resume() {
        dropDue();
        dropRate = 0;
    }

    /**
     * Parks the calling reader or writer until the other side moves its index from what the caller saw, the ring
     * ends or {@link #WAIT_NANOS} pass.
     *
     * @param reading whether the caller waits for frames, rather than for room
     * @param seen the head a reader saw, or the tail a writer saw
     * @return {@code false} when the thread was interrupted, its status cleared
     */
    private boolean await(boolean reading, long seen) {
        var self = Thread.currentThread();
        if (reading) {
            reader = self;
        } else {
            writer = self;
        }
        // the volatile store above and the loads below pair with the other side's index store and fence
        var moved = (long) (reading ? HEAD.getVolatile(this) : TAIL.getVolatile(this)) != seen;
        if (!moved && !closed && !ended) {
            LockSupport.parkNanos(this, WAIT_NANOS);
        }
        if (reading) {
            reader = null;
        } else {
            writer = null;
        }
        return !Thread.interrupted();
    }

    /**
     * Unparks a parked reader, after the caller moved the head; never waits, and allocates nothing for a platform
     * thread.
     */
    private void wakeReader() {
        VarHandle.fullFence();
        var waiting = reader;
        if (waiting != null) {
            LockSupport.unpark(waiting);
        }
    }

    /**
     * Unparks a parked writer, after the caller moved the tail; never waits, and allocates nothing for a platform
     * thread.
     */
    private void wakeWriter() {
        VarHandle.fullFence();
        var waiting = writer;
        if (waiting != null) {
            LockSupport.unpark(waiting);
        }
    }

    /**
     * Unparks every waiting thread.
     */
    private void wakeAll() {
        VarHandle.fullFence();
        var waitingReader = reader;
        if (waitingReader != null) {
            LockSupport.unpark(waitingReader);
        }
        var waitingWriter = writer;
        if (waitingWriter != null) {
            LockSupport.unpark(waitingWriter);
        }
    }

    /**
     * Drops the frames a suspended ring owes since the last call, as far as it holds them; called on the writer's
     * side.
     */
    private void dropDue() {
        var rate = dropRate;
        if (rate == 0) {
            return;
        }
        var until = droppedUntil;
        var due = (System.nanoTime() - until) * rate / 1_000_000_000L;
        if (due <= 0) {
            return;
        }
        droppedUntil = until + due * 1_000_000_000L / rate;
        while (true) {
            var tail = (long) TAIL.getAcquire(this);
            var drop = Math.min(due, (long) HEAD.getAcquire(this) - tail);
            if (drop <= 0 || TAIL.compareAndSet(this, tail, tail + drop)) {
                break;
            }
        }
        wakeWriter();
    }

    /**
     * Throws the pending failure, clearing it.
     *
     * @throws CaptureException the failure, if one is pending
     */
    private void throwFailure() throws CaptureException {
        var pending = (Throwable) FAILURE.getAndSet(this, null);
        if (pending != null) {
            throw Native.raise(pending);
        }
    }

    /**
     * Copies frames in from a stream position on, which the caller made room for.
     *
     * @param source the interleaved samples
     * @param offset the index of the first sample
     * @param position the stream position of the first frame
     * @param frames the number of frames
     */
    private void copyIn(float[] source, int offset, long position, int frames) {
        var slot = (int) (position % capacity);
        var first = Math.min(frames, capacity - slot);
        System.arraycopy(source, offset, data, slot * channels, first * channels);
        if (first < frames) {
            System.arraycopy(source, offset + first * channels, data, 0, (frames - first) * channels);
        }
    }

    /**
     * Copies frames out from a stream position on.
     *
     * @param target receives the interleaved samples
     * @param offset the index of the first sample written
     * @param position the stream position of the first frame
     * @param frames the number of frames
     */
    private void copyOut(float[] target, int offset, long position, int frames) {
        var slot = (int) (position % capacity);
        var first = Math.min(frames, capacity - slot);
        System.arraycopy(data, slot * channels, target, offset, first * channels);
        if (first < frames) {
            System.arraycopy(data, 0, target, offset + first * channels, (frames - first) * channels);
        }
    }
}

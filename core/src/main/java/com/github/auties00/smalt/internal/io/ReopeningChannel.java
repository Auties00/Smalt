package com.github.auties00.smalt.internal.io;

import com.github.auties00.smalt.internal.task.Uninterruptible;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.util.Objects;

/**
 * A file of this module's own that stays usable after an interrupt: the JDK closes a {@link FileChannel} when a thread
 * is interrupted in one of its calls, for every thread that uses it, and this class opens the file again then.
 *
 * <p>Reads and writes state their position and are safe for concurrent calls.
 */
public final class ReopeningChannel implements AutoCloseable {
    /**
     * Opens the file again after an interrupt.
     */
    @FunctionalInterface
    public interface Opener {
        /**
         * Opens the file.
         *
         * @return the open channel
         * @throws IOException if the file cannot be opened, or is no longer the one it was
         */
        FileChannel open() throws IOException;
    }

    /**
     * Opens the file again.
     */
    private final Opener opener;

    /**
     * Guards {@link #channel} while the file is opened again or closed.
     */
    private final Object lock;

    /**
     * The channel in use, closed if an interrupt hit it since.
     */
    private volatile FileChannel channel;

    /**
     * Whether {@link #close()} ran.
     */
    private volatile boolean closed;

    /**
     * Takes over an open file.
     *
     * @param channel the open channel
     * @param opener opens the file again
     */
    public ReopeningChannel(FileChannel channel, Opener opener) {
        this.channel = Objects.requireNonNull(channel, "channel");
        this.opener = Objects.requireNonNull(opener, "opener");
        this.lock = new Object();
    }

    /**
     * Reads bytes at a position, as {@link FileChannel#read(ByteBuffer, long)} does.
     *
     * @param target the buffer to read into
     * @param position the offset in the file
     * @return the number of bytes read, or {@code -1} at the end of the file
     * @throws IOException if the read fails, or the file cannot be opened again after an interrupt
     * @throws InterruptedException if the thread is interrupted; the next call opens the file again
     */
    public int read(ByteBuffer target, long position) throws IOException, InterruptedException {
        while (true) {
            var channel = current();
            try {
                return channel.read(target, position);
            } catch (ClosedByInterruptException exception) {
                throw interrupted(exception, "interrupted while reading " + target.remaining() + " bytes at offset "
                        + position);
            } catch (ClosedChannelException exception) {
                // another thread was interrupted in the channel, unless close() ran
                if (closed) {
                    throw exception;
                }
            }
        }
    }

    /**
     * Reads bytes at a position until the buffer is full or the file ends, whatever interrupts the thread: the
     * interrupt status stays set.
     *
     * @param target the buffer to fill
     * @param position the offset in the file
     * @throws IOException if a read fails, or the file cannot be opened again after an interrupt
     */
    public void readUninterruptibly(ByteBuffer target, long position) throws IOException {
        transferUninterruptibly(target, position, FileChannel::read);
    }

    /**
     * Writes a whole buffer at a position, whatever interrupts the thread: the interrupt status stays set.
     *
     * @param source the bytes to write
     * @param position the offset in the file
     * @throws IOException if a write fails, or the file cannot be opened again after an interrupt
     */
    public void writeUninterruptibly(ByteBuffer source, long position) throws IOException {
        transferUninterruptibly(source, position, FileChannel::write);
    }

    /**
     * Runs an operation that can be made again whole, such as a truncation or a flush, whatever interrupts the thread:
     * the interrupt status stays set.
     *
     * @param operation the operation, made on the open channel
     * @throws IOException if the operation fails, or the file cannot be opened again after an interrupt
     */
    public void runUninterruptibly(Operation operation) throws IOException {
        // an interrupt that is already pending would close the channel at once
        var interrupted = Thread.interrupted();
        try {
            while (true) {
                try {
                    operation.run(current());
                    return;
                } catch (ClosedChannelException exception) {
                    interrupted |= Thread.interrupted();
                    if (closed) {
                        throw exception;
                    }
                }
            }
        } finally {
            Uninterruptible.restore(interrupted);
        }
    }

    /**
     * An operation on the channel that can be made again whole.
     */
    @FunctionalInterface
    public interface Operation {
        /**
         * Makes the operation.
         *
         * @param channel the open channel
         * @throws IOException if the operation fails
         */
        void run(FileChannel channel) throws IOException;
    }

    private void transferUninterruptibly(ByteBuffer buffer, long position, Transfer transfer) throws IOException {
        // an interrupt that is already pending would close the channel at once
        var interrupted = Thread.interrupted();
        var start = position - buffer.position();
        try {
            while (buffer.hasRemaining()) {
                try {
                    if (transfer.run(current(), buffer, start + buffer.position()) < 0) {
                        return;
                    }
                } catch (ClosedChannelException exception) {
                    interrupted |= Thread.interrupted();
                    if (closed) {
                        throw exception;
                    }
                }
            }
        } finally {
            Uninterruptible.restore(interrupted);
        }
    }

    private FileChannel current() throws IOException {
        var channel = this.channel;
        if (channel.isOpen()) {
            return channel;
        }
        synchronized (lock) {
            if (closed) {
                throw new ClosedChannelException();
            }
            if (!this.channel.isOpen()) {
                this.channel = opener.open();
            }
            return this.channel;
        }
    }

    @Override
    public void close() throws IOException {
        synchronized (lock) {
            closed = true;
            channel.close();
        }
    }

    private static InterruptedException interrupted(ClosedByInterruptException closed, String message) {
        Thread.interrupted();
        var interrupted = new InterruptedException(message);
        interrupted.initCause(closed);
        return interrupted;
    }

    /**
     * A read or a write of a channel.
     */
    @FunctionalInterface
    private interface Transfer {
        int run(FileChannel channel, ByteBuffer buffer, long position) throws IOException;
    }
}

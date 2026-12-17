package com.github.auties00.smalt.io;

import com.github.auties00.smalt.internal.task.Uninterruptible;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Objects;

/**
 * Implements {@link MediaSink} over a file the sink opened, which an interrupt neither closes nor leaves half written.
 *
 * <p>The JDK closes a {@link FileChannel} when a thread is interrupted in one of its calls. A write that finds its
 * thread interrupted at the start throws before it touches the file. One that is interrupted later opens the file
 * again, completes and leaves the interrupt status set: it may have replaced earlier bytes, which nothing could
 * bring back, and a file does not keep its writer waiting.
 */
final class PathMediaSink implements MediaSink {
    /**
     * The file written.
     */
    private final Path path;

    /**
     * What identifies the file in its file system, or {@code null} where the file system has no such key.
     */
    private final Object key;

    /**
     * The open file, closed if an interrupt hit it since.
     */
    private FileChannel channel;

    /**
     * The position of the next write.
     */
    private long position;

    /**
     * The position of {@link #channel}, or -1 when it is not known.
     */
    private long channelPosition;

    /**
     * Whether {@link #close()} already ran.
     */
    private boolean closed;

    /**
     * Opens a file, creating it or truncating it.
     *
     * @param path the file to write
     * @throws NullPointerException if {@code path} is {@code null}
     * @throws IOException if the file cannot be opened
     */
    PathMediaSink(Path path) throws IOException {
        this.path = Objects.requireNonNull(path, "path");
        this.channel = FileChannel.open(path, StandardOpenOption.WRITE, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING);
        try {
            this.key = key();
        } catch (Throwable exception) {
            closeAfter(exception);
            throw exception;
        }
    }

    @Override
    public long position() {
        return position;
    }

    @Override
    public void position(long position) {
        if (position < 0) {
            throw new IllegalArgumentException("negative position " + position);
        }
        this.position = position;
    }

    /**
     * Returns {@code true}: a file can be repositioned.
     *
     * @return {@code true}
     */
    @Override
    public boolean isSeekable() {
        return true;
    }

    @Override
    public void write(ByteBuffer data) throws IOException, InterruptedException {
        Objects.requireNonNull(data, "data");
        if (Thread.interrupted()) {
            throw new InterruptedException("interrupted before writing " + data.remaining() + " bytes to " + path);
        }
        // the position in the file that the start of the buffer has
        var start = position - data.position();
        var interrupted = false;
        try {
            while (data.hasRemaining()) {
                interrupted |= step(start, data);
            }
        } finally {
            position = start + data.position();
            Uninterruptible.restore(interrupted);
        }
    }

    @Override
    public void truncate(long size) throws IOException {
        if (size < 0) {
            throw new IllegalArgumentException("negative size " + size);
        }
        var interrupted = Thread.interrupted();
        try {
            while (step(size, null)) {
                interrupted = true;
            }
        } finally {
            position = Math.min(position, size);
            Uninterruptible.restore(interrupted);
        }
    }

    /**
     * Writes a part of a buffer, or cuts the file when there is none.
     *
     * @param offset the position in the file of the start of the buffer, or the size of the file
     * @param data the buffer, or {@code null}
     * @return whether an interrupt closed the channel, so that the step is made again; the interrupt status is clear
     * @throws IOException if the file cannot be written, or opened again
     */
    private boolean step(long offset, ByteBuffer data) throws IOException {
        if (closed) {
            throw new ClosedChannelException();
        }
        if (!channel.isOpen()) {
            channel = reopen();
            channelPosition = 0;
        }
        try {
            if (data == null) {
                channelPosition = -1;
                channel.truncate(offset);
                return false;
            }
            var target = offset + data.position();
            if (channelPosition != target) {
                channel.position(target);
            }
            channelPosition = target + channel.write(data);
            return false;
        } catch (ClosedByInterruptException _) {
            Thread.interrupted();
            return true;
        } catch (IOException exception) {
            channelPosition = -1;
            throw exception;
        }
    }

    private FileChannel reopen() throws IOException {
        var again = FileChannel.open(path, StandardOpenOption.WRITE);
        channel = again;
        try {
            if (!Objects.equals(key(), key)) {
                throw new IOException(path + " is no longer the file its sink opened, so it cannot be written on after an"
                        + " interrupt");
            }
            return again;
        } catch (Throwable exception) {
            closeAfter(exception);
            throw exception;
        }
    }

    private Object key() throws IOException {
        return Files.readAttributes(path, BasicFileAttributes.class).fileKey();
    }

    private void closeAfter(Throwable failure) {
        try {
            channel.close();
        } catch (IOException closeFailure) {
            failure.addSuppressed(closeFailure);
        }
    }

    @Override
    public void close() throws IOException {
        closed = true;
        channel.close();
    }
}

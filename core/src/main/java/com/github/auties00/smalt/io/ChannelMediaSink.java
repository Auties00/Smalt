package com.github.auties00.smalt.io;

import com.github.auties00.smalt.internal.task.Uninterruptible;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.SeekableByteChannel;
import java.util.Objects;

/**
 * Implements {@link MediaSink} over a {@link SeekableByteChannel} of the caller.
 *
 * <p>Writes and repositioning go straight to the channel, whose position is the sink's position. The JDK closes most
 * channels when a thread is interrupted in one of their calls, or makes a call with the interrupt status set, so every
 * call keeps the status an interrupt that came before it left from the channel.
 */
final class ChannelMediaSink implements MediaSink {
    /**
     * The channel written by this sink.
     */
    private final SeekableByteChannel channel;

    /**
     * The size of the channel before the first write, or -1 before it is known.
     */
    private long sizeBefore;

    /**
     * Constructs a sink over {@code channel}.
     *
     * @param channel the channel to write
     * @throws NullPointerException if {@code channel} is {@code null}
     */
    ChannelMediaSink(SeekableByteChannel channel) {
        this.channel = Objects.requireNonNull(channel, "channel");
        this.sizeBefore = -1;
    }

    @Override
    public long position() throws IOException {
        var interrupted = Thread.interrupted();
        try {
            return channel.position();
        } finally {
            Uninterruptible.restore(interrupted);
        }
    }

    @Override
    public void position(long position) throws IOException, InterruptedException {
        if (position < 0) {
            throw new IllegalArgumentException("negative position " + position);
        }
        var interrupted = Thread.interrupted();
        try {
            channel.position(position);
        } catch (ClosedByInterruptException exception) {
            interrupted = false;
            throw Interrupts.ofWrite(exception);
        } finally {
            Uninterruptible.restore(interrupted);
        }
    }

    /**
     * Returns {@code true}: a channel can be repositioned.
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
            throw new InterruptedException("interrupted before writing " + data.remaining() + " bytes");
        }
        var start = data.position();
        try {
            if (sizeBefore < 0) {
                sizeBefore = channel.size();
            }
            while (data.hasRemaining()) {
                channel.write(data);
            }
        } catch (IOException exception) {
            var interrupt = Interrupts.ofWrite(exception);
            if (interrupt == null) {
                throw exception;
            }
            // a channel that the interrupt did not close goes back to where the write began
            if (channel.isOpen() && data.position() != start) {
                channel.position(channel.position() - (data.position() - start));
            }
            data.position(start);
            throw interrupt;
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>The channel keeps the size it had before the first write.
     */
    @Override
    public void truncate(long size) throws IOException, InterruptedException {
        if (size < 0) {
            throw new IllegalArgumentException("negative size " + size);
        }
        var interrupted = Thread.interrupted();
        try {
            if (sizeBefore < 0) {
                sizeBefore = channel.size();
            }
            channel.truncate(Math.max(size, sizeBefore));
            if (channel.position() > size) {
                channel.position(size);
            }
        } catch (ClosedByInterruptException exception) {
            interrupted = false;
            throw Interrupts.ofWrite(exception);
        } finally {
            Uninterruptible.restore(interrupted);
        }
    }

    /**
     * Releases nothing: the channel belongs to the caller.
     */
    @Override
    public void close() {
    }
}

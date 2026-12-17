package com.github.auties00.smalt.io;

import com.github.auties00.smalt.internal.task.Uninterruptible;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.PipedOutputStream;
import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * Implements a streaming {@link MediaSink} over an {@link OutputStream}.
 *
 * <p>The sink only appends: its position counts the bytes written, and a repositioning to any
 * other position fails. A write that an interrupt ends after the stream took a part of it counts as made: the rest is
 * {@linkplain #owed owed} and goes to the stream before anything else.
 */
final class StreamMediaSink implements MediaSink {
    /**
     * The size of the scratch array that carries the bytes of a buffer without a backing array.
     */
    private static final int CHUNK = 64 * 1024;

    /**
     * The stream written by this sink.
     */
    private final OutputStream stream;

    /**
     * The number of bytes written, the owed ones included.
     */
    private long position;

    /**
     * The scratch array for direct buffers, allocated on first use.
     */
    private byte[] scratch;

    /**
     * The bytes of the last write that the stream did not take before an interrupt, or {@code null} for none.
     */
    private ByteBuffer owed;

    /**
     * The interrupt that ended the last {@link #send}, or {@code null} when it sent everything.
     */
    private InterruptedException interrupt;

    /**
     * Constructs a sink over {@code stream}.
     *
     * @param stream the stream to write; not closed by this sink
     * @throws NullPointerException if {@code stream} is {@code null}
     */
    StreamMediaSink(OutputStream stream) {
        this.stream = Objects.requireNonNull(stream, "stream");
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
        if (position != this.position) {
            throw new UnsupportedOperationException("the output is a stream at offset " + this.position + " and cannot move to offset " + position);
        }
    }

    /**
     * Returns {@code false}: a stream only appends.
     *
     * @return {@code false}
     */
    @Override
    public boolean isSeekable() {
        return false;
    }

    @Override
    public void write(ByteBuffer data) throws IOException, InterruptedException {
        Objects.requireNonNull(data, "data");
        if (Thread.interrupted()) {
            throw new InterruptedException("interrupted before writing " + data.remaining() + " bytes");
        }
        settle();
        var start = data.position();
        var length = data.remaining();
        send(data);
        if (interrupt != null) {
            if (data.position() == start) {
                throw interrupt;
            }
            owed = ByteBuffer.allocate(data.remaining()).put(data).flip();
            Uninterruptible.restore(true);
        }
        position += length;
    }

    /**
     * Writes the owed bytes.
     */
    private void settle() throws IOException, InterruptedException {
        if (owed == null) {
            return;
        }
        send(owed);
        if (interrupt != null) {
            throw interrupt;
        }
        owed = null;
    }

    /**
     * Writes the remaining bytes of a buffer and moves its position past those the stream took: all of them, unless
     * {@link #interrupt} is set.
     *
     * @param data the bytes
     * @throws IOException if writing the stream fails
     */
    private void send(ByteBuffer data) throws IOException {
        interrupt = null;
        while (data.hasRemaining() && interrupt == null) {
            if (data.hasArray()) {
                var count = data.remaining();
                data.position(data.position() + send(data.array(), data.arrayOffset() + data.position(), count));
            } else {
                if (scratch == null) {
                    scratch = new byte[CHUNK];
                }
                var count = Math.min(scratch.length, data.remaining());
                data.get(data.position(), scratch, 0, count);
                data.position(data.position() + send(scratch, 0, count));
            }
        }
    }

    private int send(byte[] data, int offset, int length) throws IOException {
        var count = 0;
        try {
            if (stream instanceof PipedOutputStream) {
                // a pipe that is interrupted does not tell how much of an array it took
                for (; count < length; count++) {
                    stream.write(data[offset + count]);
                }
            } else {
                stream.write(data, offset, length);
            }
            return length;
        } catch (IOException exception) {
            interrupt = Interrupts.ofWrite(exception);
            if (interrupt == null) {
                throw exception;
            }
            return exception instanceof InterruptedIOException io
                    ? Math.clamp((long) count + io.bytesTransferred, 0, length) : count;
        }
    }

    /**
     * Writes what an interrupted write left and flushes the stream without closing it.
     */
    @Override
    public void finish() throws IOException, InterruptedException {
        settle();
        try {
            stream.flush();
        } catch (IOException exception) {
            interrupt = Interrupts.ofWrite(exception);
            if (interrupt == null) {
                throw exception;
            }
            throw interrupt;
        }
    }

    /**
     * Releases nothing: the stream belongs to the caller.
     */
    @Override
    public void close() {
    }
}

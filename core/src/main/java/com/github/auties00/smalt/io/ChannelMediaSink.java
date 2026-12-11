package com.github.auties00.smalt.io;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.SeekableByteChannel;
import java.util.Objects;

/**
 * Implements {@link MediaSink} over a {@link SeekableByteChannel}.
 *
 * <p>Writes and repositioning go straight to the channel, whose position is the sink's position.
 */
final class ChannelMediaSink implements MediaSink {
    /**
     * The channel written by this sink.
     */
    private final SeekableByteChannel channel;

    /**
     * Whether {@link #close()} closes {@link #channel}.
     */
    private final boolean owned;

    /**
     * Whether {@link #close()} already ran.
     */
    private boolean closed;

    /**
     * Constructs a sink over {@code channel}.
     *
     * @param channel the channel to write
     * @param owned   whether {@link #close()} closes the channel
     * @throws NullPointerException if {@code channel} is {@code null}
     */
    ChannelMediaSink(SeekableByteChannel channel, boolean owned) {
        this.channel = Objects.requireNonNull(channel, "channel");
        this.owned = owned;
    }

    @Override
    public long position() throws IOException {
        return channel.position();
    }

    @Override
    public void position(long position) throws IOException {
        if (position < 0) {
            throw new IllegalArgumentException("negative position " + position);
        }
        channel.position(position);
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
        try {
            while (data.hasRemaining()) {
                channel.write(data);
            }
        } catch (ClosedByInterruptException exception) {
            throw Interrupts.of(exception, "interrupted while writing the output; the channel is closed");
        }
    }

    @Override
    public void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        if (owned) {
            channel.close();
        }
    }
}

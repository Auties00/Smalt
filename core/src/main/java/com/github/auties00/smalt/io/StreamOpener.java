package com.github.auties00.smalt.io;

import java.io.IOException;
import java.io.InputStream;

/**
 * Opens the stream a {@link MediaSource} reads, on the first read that needs it.
 *
 * @see MediaSource#of(StreamOpener, long, StreamSourceOptions)
 */
@FunctionalInterface
public interface StreamOpener {
    /**
     * Opens the stream, positioned at the first byte of the media.
     *
     * <p>The source calls this once, and again only after a call that an interrupt ended: one that threw
     * {@link java.io.InterruptedIOException} with the interrupt status set.
     *
     * @return the stream, which the source closes when it is closed
     * @throws IOException if the stream cannot be opened
     */
    InputStream open() throws IOException;
}

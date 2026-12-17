package com.github.auties00.smalt.io;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.ClosedByInterruptException;

/**
 * Normalizes the interrupt of a channel to {@link InterruptedException}, the one representation of an interrupt
 * that sources and sinks throw.
 */
final class Interrupts {
    private Interrupts() {
        throw new AssertionError("no instances");
    }

    /**
     * Returns the {@link InterruptedException} that reports a channel closed by an interrupt, clearing the interrupt
     * status the channel set, as a thrown {@link InterruptedException} carries it.
     *
     * @param closed the exception of the channel
     * @param message the message of the result
     * @return the exception to throw, caused by {@code closed}
     */
    static InterruptedException of(ClosedByInterruptException closed, String message) {
        Thread.interrupted();
        var interrupted = new InterruptedException(message);
        interrupted.initCause(closed);
        return interrupted;
    }

    /**
     * Returns the {@link InterruptedException} that a failed read of a stream stands for, clearing the interrupt
     * status.
     *
     * <p>That is a {@link ClosedByInterruptException}, and an {@link InterruptedIOException} that transferred nothing,
     * either with the interrupt status still set, or without a message as {@link java.io.PipedInputStream} throws it.
     * Other ones are timeouts, such as {@link java.net.SocketTimeoutException}.
     *
     * @param failure what the stream threw
     * @return the exception to throw, caused by {@code failure}, or {@code null} when the failure is no interrupt
     */
    static InterruptedException of(IOException failure) {
        if (failure instanceof ClosedByInterruptException closed) {
            return of(closed, "interrupted while reading the stream, which the interrupt closed");
        }
        if (!(failure instanceof InterruptedIOException io) || io.bytesTransferred != 0
                || !Thread.interrupted()
                        && (io.getClass() != InterruptedIOException.class || io.getMessage() != null)) {
            return null;
        }
        var interrupted = new InterruptedException("interrupted while reading the stream");
        interrupted.initCause(io);
        return interrupted;
    }
}

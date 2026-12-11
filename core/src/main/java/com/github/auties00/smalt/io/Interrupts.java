package com.github.auties00.smalt.io;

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
}

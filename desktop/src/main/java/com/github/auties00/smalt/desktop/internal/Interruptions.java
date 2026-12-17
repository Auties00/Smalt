package com.github.auties00.smalt.desktop.internal;

import java.io.InterruptedIOException;

/**
 * Reports an interrupt through the JDK service interfaces this module implements, which cannot declare
 * {@link InterruptedException}: the interrupt status is restored and the JDK's own form,
 * {@link InterruptedIOException}, is thrown.
 */
public final class Interruptions {
    private Interruptions() {
        throw new AssertionError("no instances");
    }

    /**
     * Restores the interrupt status of the current thread and returns the exception that reports the interrupt.
     *
     * @param interrupted the interrupt
     * @return the exception to throw, caused by {@code interrupted}
     */
    public static InterruptedIOException restore(InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        var failure = new InterruptedIOException("interrupted while it read, wrote or coded the media");
        failure.initCause(interrupted);
        return failure;
    }
}

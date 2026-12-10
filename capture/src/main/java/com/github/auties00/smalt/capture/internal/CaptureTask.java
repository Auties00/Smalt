package com.github.auties00.smalt.capture.internal;

import com.github.auties00.smalt.capture.exception.CaptureException;

/**
 * Work on a device that a backend passes to another thread or to a later moment.
 *
 * @param <T> the type of the result
 * @param <X> what the work throws besides {@link CaptureException}: {@link InterruptedException} for work that
 * waits on a device or on the user, else inferred as an unchecked exception
 */
@FunctionalInterface
public interface CaptureTask<T, X extends Exception> {
    /**
     * Runs the work.
     *
     * @return the result
     * @throws CaptureException if the device or the platform fails
     * @throws X as the work declares
     */
    T run() throws CaptureException, X;
}

package com.github.auties00.smalt.capture.internal.windows;

import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.CaptureTask;
import com.github.auties00.smalt.capture.internal.Native;

/**
 * Runs native work on a dedicated platform thread that belongs to the COM multithreaded
 * apartment and uses physical pixel coordinates.
 *
 * <p>COM initialization and DPI awareness are properties of an operating system thread, and a
 * virtual thread may move between carrier threads between two native calls, so enumeration never
 * runs on the caller's thread: it runs on a short-lived platform thread that initializes COM,
 * performs the work and uninitializes COM.
 */
final class Apartment {
    private Apartment() {
        throw new AssertionError();
    }

    /**
     * Runs a task on a new apartment thread and waits for its result.
     *
     * <p>Whatever the task throws is rethrown on the calling thread. An interrupt of the calling
     * thread does not abandon the task: the call still waits for it and returns with the interrupt
     * status set.
     *
     * @param name the name of the thread
     * @param task the work
     * @param <T> the type of the result
     * @return the task's result
     * @throws CaptureException the capture failure of the task, or if COM cannot be initialized
     */
    static <T> T call(String name, CaptureTask<T, RuntimeException> task) throws CaptureException {
        return Native.callOnPlatformThread(name, () -> {
            Gdi.usePhysicalPixels();
            var initialized = Com.initialize();
            try {
                return task.run();
            } finally {
                if (initialized) {
                    Com.uninitialize();
                }
            }
        });
    }
}

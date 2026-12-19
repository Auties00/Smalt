package com.github.auties00.smalt.capture.internal.macos;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.LockSupport;

/**
 * The one thread of this process that stops, starts and rebuilds CoreAudio streams on their behalf: the restarts of
 * playback units, and the rebuilds and watchdog of process taps.
 *
 * <p>An I/O callback only asks: it sets a flag of its stream and {@linkplain #wake() wakes} this thread, which
 * neither allocates nor locks on the callback's real-time thread. Stopping or destroying a device's I/O from its own
 * I/O thread can hang the HAL, and so can doing it from the thread that delivers its property notifications, so
 * neither ever does. The thread runs each registered task after every wake and at least every
 * {@link #PERIOD_NANOS}, one task at a time, so two streams never reconfigure the HAL at once. A task must not
 * throw; should it, the thread ends and the next {@link #add(Runnable)} starts a new one.
 */
final class CoreAudioControl {
    /**
     * The longest time between two runs of the tasks, in nanoseconds.
     */
    static final long PERIOD_NANOS = 250_000_000L;

    /**
     * Guards {@link #tasks} and {@link #thread}.
     */
    private static final Object LOCK = new Object();

    /**
     * The registered tasks, replaced as a whole.
     */
    private static volatile Runnable[] tasks = new Runnable[0];

    /**
     * The control thread, or {@code null} before the first task.
     */
    private static volatile Thread thread;

    private CoreAudioControl() {
    }

    /**
     * Registers a task, and starts the control thread when none runs.
     *
     * @param task the task, run on the control thread until {@link #remove(Runnable)}
     */
    static void add(Runnable task) {
        synchronized (LOCK) {
            var list = new ArrayList<>(List.of(tasks));
            list.add(task);
            tasks = list.toArray(Runnable[]::new);
            var current = thread;
            if (current == null || !current.isAlive()) {
                thread = Thread.ofPlatform().daemon().name("smalt-coreaudio-control").start(CoreAudioControl::run);
            }
        }
    }

    /**
     * Unregisters a task; a run under way finishes.
     *
     * @param task the task to stop running
     */
    static void remove(Runnable task) {
        synchronized (LOCK) {
            var list = new ArrayList<>(List.of(tasks));
            list.remove(task);
            tasks = list.toArray(Runnable[]::new);
        }
    }

    /**
     * Wakes the control thread to run the tasks now. Called on I/O and notification threads: it neither allocates
     * nor waits.
     */
    static void wake() {
        var current = thread;
        if (current != null) {
            LockSupport.unpark(current);
        }
    }

    /**
     * Runs the tasks after every wake and at least every {@link #PERIOD_NANOS}, for the life of the process.
     */
    private static void run() {
        while (true) {
            LockSupport.parkNanos(PERIOD_NANOS);
            for (var task : tasks) {
                task.run();
            }
        }
    }
}

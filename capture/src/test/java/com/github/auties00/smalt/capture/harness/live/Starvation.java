package com.github.auties00.smalt.capture.harness.live;

/**
 * Measures how long this machine keeps a thread waiting that asks to sleep a millisecond: a
 * busy machine, and not the library under test, loses sound once that exceeds what the device holds.
 */
final class Starvation implements AutoCloseable {
    private final Thread thread;

    private volatile boolean stop;

    private volatile long longest;

    /** Starts measuring for a thread of the highest priority, as those of the sound devices are. */
    Starvation() {
        this(Thread.MAX_PRIORITY, 0);
    }

    /**
     * Starts measuring.
     *
     * @param priority the priority of the threads that matter
     * @param work the bytes to copy each time, for threads that compute, whose turn a busy machine takes away too
     */
    Starvation(int priority, int work) {
        var from = new byte[work];
        var to = new byte[work];
        thread = Thread.ofPlatform().daemon().priority(priority).name("starvation").start(() -> {
            var last = System.nanoTime();
            while (!stop) {
                try {
                    Thread.sleep(1);
                } catch (InterruptedException stopped) {
                    return;
                }
                System.arraycopy(from, 0, to, 0, work);
                var now = System.nanoTime();
                longest = Math.max(longest, now - last);
                last = now;
            }
        });
    }

    /** {@return the longest wait so far, in milliseconds} */
    long millis() {
        return longest / 1_000_000;
    }

    @Override
    public void close() throws InterruptedException {
        stop = true;
        thread.join();
    }
}

package com.github.auties00.smalt.capture.harness.live;

/**
 * Measures how long this machine keeps a thread of the highest priority waiting that asks to sleep a millisecond: a
 * busy machine, and not the library under test, loses sound once that exceeds what the device holds.
 */
final class Starvation implements AutoCloseable {
    private final Thread thread;

    private volatile boolean stop;

    private volatile long longest;

    Starvation() {
        thread = Thread.ofPlatform().daemon().priority(Thread.MAX_PRIORITY).name("starvation").start(() -> {
            var last = System.nanoTime();
            while (!stop) {
                try {
                    Thread.sleep(1);
                } catch (InterruptedException stopped) {
                    return;
                }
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

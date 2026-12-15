package com.github.auties00.smalt.internal.task;

import com.github.auties00.smalt.exception.MediaException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks the stop of interruptible work: the interrupt of the calling thread seen at a unit boundary or while it
 * waits stops every participant at its next unit, the call joins them and throws {@link InterruptedException} with
 * the interrupt status clear, and plain work keeps its uninterruptible behavior.
 */
@DisplayName("interruptible work of the shared pool")
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class InterruptibleWorkTest {
    /** The units a band runs when nothing stops it, enough to outlast any test by far. */
    private static final int ENDLESS = 1_000_000;

    @AfterEach
    void clearStatus() {
        Thread.interrupted();
    }

    /** Runs units of work until the stop of the work is requested, and throws then. */
    private static void spinUntilStopped() throws InterruptedException {
        for (var i = 0; i < ENDLESS; i++) {
            ParallelBands.checkStop();
            unit();
        }
        throw new AssertionError("the work was never stopped");
    }

    /**
     * Starts a thread that interrupts another once a latch opens and a delay has passed, or never when the latch
     * stays closed.
     */
    private static Thread interruptAfter(Thread target, CountDownLatch latch, long millis) {
        return Thread.ofPlatform().start(() -> {
            try {
                if (!latch.await(10, TimeUnit.SECONDS)) {
                    return;
                }
                Thread.sleep(millis);
            } catch (InterruptedException exception) {
                return;
            }
            target.interrupt();
        });
    }

    /** Spins for about a tenth of a millisecond, a unit of work. */
    private static void unit() {
        var end = System.nanoTime() + 100_000;
        while (System.nanoTime() < end) {
            Thread.onSpinWait();
        }
    }

    @Nested
    @DisplayName("checkStop")
    class CheckStop {
        @Test
        @DisplayName("outside any work, reads and clears the interrupt status")
        void outside() throws Exception {
            ParallelBands.checkStop();
            Thread.currentThread().interrupt();
            assertThrows(InterruptedException.class, ParallelBands::checkStop);
            assertFalse(Thread.currentThread().isInterrupted());
            ParallelBands.checkStop();
        }

        @Test
        @DisplayName("a call interrupted before it starts throws at its first unit and runs no other band inline")
        void interruptedBefore() {
            var ran = new AtomicInteger();
            Thread.currentThread().interrupt();
            assertThrows(InterruptedException.class, () -> ParallelBands.<RuntimeException>runInterruptibly(1,
                    band -> {
                        for (var i = 0; i < ENDLESS; i++) {
                            ParallelBands.checkStop();
                            ran.incrementAndGet();
                            unit();
                        }
                    }));
            assertEquals(0, ran.get());
            assertFalse(Thread.currentThread().isInterrupted(), "the status is clear after the throw");
        }
    }

    @Nested
    @DisplayName("runInterruptibly")
    class Run {
        @Test
        @DisplayName("stops every band at its next unit once the caller sees its interrupt, and joins them")
        void stopsEveryBand() throws Exception {
            for (var round = 0; round < 20; round++) {
                var running = new AtomicInteger();
                var started = new CountDownLatch(1);
                var interrupter = interruptAfter(Thread.currentThread(), started, 5);
                try {
                    var thrown = assertThrows(InterruptedException.class,
                            () -> ParallelBands.<RuntimeException>runInterruptibly(4, band -> {
                                running.incrementAndGet();
                                started.countDown();
                                try {
                                    spinUntilStopped();
                                } finally {
                                    running.decrementAndGet();
                                }
                            }));
                    assertTrue(thrown.getMessage() != null);
                } finally {
                    interrupter.join();
                }
                assertEquals(0, running.get(), "a band still ran after the call returned");
                assertFalse(Thread.currentThread().isInterrupted(), "the status is clear after the throw");
            }
        }

        @Test
        @DisplayName("an interrupt while the caller waits for the helpers stops them, and the call throws")
        void interruptWhileWaiting() throws Exception {
            if (!ParallelBands.enabled()) {
                return;
            }
            for (var round = 0; round < 20; round++) {
                var caller = Thread.currentThread();
                var helperStarted = new CountDownLatch(1);
                var interrupter = interruptAfter(caller, helperStarted, 20);
                try {
                    assertThrows(InterruptedException.class, () -> ParallelBands.<RuntimeException>runInterruptibly(2,
                            band -> {
                                if (Thread.currentThread() == caller) {
                                    // the caller's band ends once a helper runs the other, so that the caller then
                                    // waits for the helper and the interrupt reaches it while it waits
                                    while (helperStarted.getCount() > 0) {
                                        Thread.onSpinWait();
                                    }
                                    return;
                                }
                                helperStarted.countDown();
                                spinUntilStopped();
                            }));
                } finally {
                    interrupter.join();
                }
                assertFalse(Thread.currentThread().isInterrupted());
            }
        }

        @Test
        @DisplayName("reports the stop over a checked failure, suppressing it")
        void stopWinsOverChecked() throws Exception {
            var checked = new IOException("checked");
            var started = new CountDownLatch(1);
            var interrupter = interruptAfter(Thread.currentThread(), started, 5);
            InterruptedException thrown;
            try {
                thrown = assertThrows(InterruptedException.class, () -> ParallelBands.<IOException>runInterruptibly(3,
                        band -> {
                            started.countDown();
                            if (band == 1) {
                                throw checked;
                            }
                            spinUntilStopped();
                        }));
            } finally {
                interrupter.join();
            }
            assertFalse(Thread.currentThread().isInterrupted());
            for (var suppressed : thrown.getSuppressed()) {
                assertTrue(suppressed == checked || suppressed instanceof InterruptedException, suppressed.toString());
            }
        }

        @Test
        @DisplayName("a band's own InterruptedException without a stop is reported as itself")
        void ownInterrupt() {
            var own = new InterruptedException("own");
            var thrown = assertThrows(InterruptedException.class,
                    () -> ParallelBands.<RuntimeException>runInterruptibly(3, band -> {
                        if (band == 1) {
                            throw own;
                        }
                    }));
            assertSame(own, thrown);
        }

        @Test
        @DisplayName("nested interruptible work stops with the call")
        void nested() throws Exception {
            var caller = Thread.currentThread();
            var inner = new AtomicInteger();
            var interrupter = Thread.ofPlatform().start(() -> {
                var end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (inner.get() == 0 && System.nanoTime() < end) {
                    Thread.onSpinWait();
                }
                caller.interrupt();
            });
            assertThrows(InterruptedException.class, () -> ParallelBands.<RuntimeException>runInterruptibly(2,
                    outer -> ParallelBands.<RuntimeException>runInterruptibly(2, band -> {
                        inner.incrementAndGet();
                        for (var i = 0; i < ENDLESS; i++) {
                            ParallelBands.checkStop();
                            unit();
                        }
                    })));
            interrupter.join();
            assertFalse(Thread.currentThread().isInterrupted());
        }

        @Test
        @DisplayName("input bands report the stop, their media failures as themselves otherwise")
        void input() {
            var malformed = new MediaException.Malformed("bad");
            assertSame(malformed, assertThrows(MediaException.Malformed.class,
                    () -> ParallelBands.<IOException, InterruptedException>runInput(3, band -> {
                        if (band == 2) {
                            throw malformed;
                        }
                    })));
            Thread.currentThread().interrupt();
            assertThrows(InterruptedException.class,
                    () -> ParallelBands.<RuntimeException, RuntimeException>runInput(3, band -> {
                        ParallelBands.checkStop();
                    }));
            assertFalse(Thread.currentThread().isInterrupted());
        }
    }

    @Nested
    @DisplayName("plain work")
    class Plain {
        @Test
        @DisplayName("runs to its end and keeps an interrupt in the status")
        void keepsStatus() {
            var ran = new AtomicInteger();
            Thread.currentThread().interrupt();
            ParallelBands.run(4, band -> {
                unit();
                ran.incrementAndGet();
            });
            assertEquals(4, ran.get());
            assertTrue(Thread.interrupted(), "the interrupt stays in the status");
        }

        @Test
        @DisplayName("a plain wait inside interruptible work requests the stop of that work")
        void plainInsideInterruptible() throws Exception {
            var caller = Thread.currentThread();
            assertThrows(InterruptedException.class, () -> ParallelBands.<RuntimeException>runInterruptibly(1,
                    band -> {
                        caller.interrupt();
                        ParallelBands.run(2, inner -> unit());
                        ParallelBands.checkStop();
                    }));
            assertFalse(Thread.currentThread().isInterrupted());
        }
    }

    @Nested
    @DisplayName("started computations")
    class Started {
        @Test
        @DisplayName("cancel stops a running interruptible computation and waits for it")
        void cancel() throws Exception {
            var running = new CountDownLatch(1);
            var ended = new AtomicBoolean();
            var pending = ParallelBands.<RuntimeException>startInterruptibly(() -> {
                running.countDown();
                try {
                    for (var i = 0; i < ENDLESS; i++) {
                        ParallelBands.checkStop();
                        unit();
                    }
                } finally {
                    ended.set(true);
                }
            });
            if (ParallelBands.enabled()) {
                assertTrue(running.await(10, TimeUnit.SECONDS));
            }
            pending.cancel();
            assertTrue(ended.get() || !pending.started());
            assertFalse(Thread.currentThread().isInterrupted());
        }

        @Test
        @DisplayName("an interrupt of the joining thread stops the computation and the join throws")
        void join() throws Exception {
            var pending = ParallelBands.<RuntimeException>startInterruptibly(() -> {
                for (var i = 0; i < ENDLESS; i++) {
                    ParallelBands.checkStop();
                    unit();
                }
            });
            Thread.currentThread().interrupt();
            assertThrows(InterruptedException.class, pending::join);
            assertFalse(Thread.currentThread().isInterrupted());
        }

        @Test
        @DisplayName("invokeAllInterruptibly returns results in order without a stop")
        void invokeAll() throws Exception {
            List<ParallelBands.InterruptibleTask<Integer, RuntimeException>> tasks = List.of(() -> 1, () -> 2, () -> 3);
            assertEquals(List.of(1, 2, 3), ParallelBands.invokeAllInterruptibly(tasks));
        }
    }

    @Nested
    @DisplayName("wavefronts")
    class Waves {
        /** The abort signal of the test wavefront. */
        static final class Aborted extends Exception {
            Aborted() {
                super("aborted", null, false, false);
            }
        }

        @Test
        @DisplayName("a stopped participant aborts the waiting ones, every one is joined and the call throws")
        void stop() throws Exception {
            if (!ParallelBands.enabled()) {
                return;
            }
            var aborted = new AtomicBoolean();
            var running = new AtomicInteger();
            ParallelBands.InterruptiblePending<Void, Aborted>[] slots = ParallelBands.InterruptiblePending.array(3);
            var caller = Thread.currentThread();
            assertThrows(InterruptedException.class, () -> Wavefronts.run(3, index -> {
                running.incrementAndGet();
                try {
                    for (var i = 0; i < 50; i++) {
                        unit();
                    }
                    caller.interrupt();
                    ParallelBands.checkStop();
                } finally {
                    running.decrementAndGet();
                }
            }, index -> {
                running.incrementAndGet();
                try {
                    // waits for a row that never progresses, until the wavefront is aborted
                    while (!aborted.get()) {
                        ParallelBands.checkStop();
                        Thread.onSpinWait();
                    }
                    throw new Aborted();
                } finally {
                    running.decrementAndGet();
                }
            }, () -> aborted.set(true), Aborted.class, slots));
            assertEquals(0, running.get());
            assertFalse(Thread.currentThread().isInterrupted());
            for (var slot : slots) {
                assertEquals(null, slot);
            }
        }

        @Test
        @DisplayName("reports a participant's own failure over the aborts and the stop")
        void ownFailure() {
            if (!ParallelBands.enabled()) {
                return;
            }
            var bug = new IllegalStateException("bug");
            var aborted = new AtomicBoolean();
            ParallelBands.InterruptiblePending<Void, Aborted>[] slots = ParallelBands.InterruptiblePending.array(2);
            assertSame(bug, assertThrows(IllegalStateException.class, () -> Wavefronts.run(2, index -> {
                while (!aborted.get()) {
                    Thread.onSpinWait();
                }
                throw new Aborted();
            }, index -> {
                throw bug;
            }, () -> aborted.set(true), Aborted.class, slots)));
        }
    }
}

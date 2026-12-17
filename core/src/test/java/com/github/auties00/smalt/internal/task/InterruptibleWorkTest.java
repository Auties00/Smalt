package com.github.auties00.smalt.internal.task;

import com.github.auties00.smalt.exception.MediaException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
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

    /** More bands than there are threads to run them. */
    private static final int BANDS = 2 * ParallelBands.THREADS + 2;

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
        @DisplayName("stops a band of the call that another thread posted and the caller runs while it waits")
        void nestedWhileWaiting() throws Exception {
            for (var signaled : new boolean[]{false, true}) {
                var caller = Thread.currentThread();
                var signal = new ParallelBands.StopSignal();
                var helping = new CountDownLatch(1);
                var running = new AtomicInteger();
                // more bands than threads: the caller, which waits for the computation that posted them, takes one
                var pending = ParallelBands.<RuntimeException>startInterruptibly(
                        () -> ParallelBands.<RuntimeException>runInterruptibly(BANDS, _ -> {
                            if (Thread.currentThread() == caller) {
                                helping.countDown();
                            }
                            running.incrementAndGet();
                            try {
                                spinUntilStopped();
                            } finally {
                                running.decrementAndGet();
                            }
                        }));
                var interrupter = Thread.ofPlatform().start(() -> {
                    if (!Uninterruptible.await(helping, Duration.ofSeconds(60))) {
                        return;
                    }
                    if (signaled) {
                        signal.request();
                    } else {
                        caller.interrupt();
                    }
                });
                try (var _ = ParallelBands.heed(signal)) {
                    // once the bands are posted, the first look of the waiting caller finds one
                    while (ParallelBands.enabled() && running.get() == 0) {
                        Thread.onSpinWait();
                    }
                    assertThrows(InterruptedException.class, pending::join);
                }
                interrupter.join();
                assertEquals(0, running.get());
                assertEquals(0, helping.getCount(), "the caller ran a band while it waited");
                assertFalse(Thread.currentThread().isInterrupted());
            }
        }

        @Test
        @DisplayName("a caller that waits does not run the bands of another call, which its interrupt cannot stop")
        void foreignBands() throws Exception {
            if (!ParallelBands.enabled()) {
                return;
            }
            var caller = Thread.currentThread();
            var claimed = new CountDownLatch(1);
            var posted = new CountDownLatch(1);
            var release = new AtomicBoolean();
            var helped = new AtomicBoolean();
            var other = Thread.ofPlatform().start(() -> {
                Uninterruptible.await(claimed);
                ParallelBands.run(BANDS, _ -> {
                    posted.countDown();
                    if (Thread.currentThread() == caller) {
                        helped.set(true);
                        return;
                    }
                    while (!release.get()) {
                        Thread.onSpinWait();
                    }
                });
            });
            try {
                var interrupter = interruptAfter(caller, posted, 50);
                assertThrows(InterruptedException.class, () -> ParallelBands.<RuntimeException>runInterruptibly(2, _ -> {
                    if (Thread.currentThread() == caller) {
                        // a helper has the other band, and the other call's bands are on the board
                        Uninterruptible.await(posted);
                        return;
                    }
                    claimed.countDown();
                    spinUntilStopped();
                }));
                interrupter.join();
                assertFalse(helped.get());
            } finally {
                release.set(true);
                other.join();
            }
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
        @DisplayName("an interrupt of a thread that cancels a computation stays in the status")
        void cancelKeepsInterrupt() throws Exception {
            var running = new CountDownLatch(1);
            var pending = ParallelBands.<RuntimeException>startInterruptibly(() -> {
                running.countDown();
                try {
                    spinUntilStopped();
                } finally {
                    // the canceling thread waits for this and parks
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
                }
            });
            if (ParallelBands.enabled()) {
                assertTrue(running.await(10, TimeUnit.SECONDS));
            }
            Thread.currentThread().interrupt();
            pending.cancel();
            assertTrue(Thread.interrupted(), "canceling reports no stop, so it keeps the interrupt");
        }

        @Test
        @DisplayName("a computation another thread started stops for the interrupt of the thread that joins it")
        void joinFromAnotherThread() throws Exception {
            var caller = Thread.currentThread();
            var release = new AtomicBoolean();
            var helpers = new java.util.ArrayList<ParallelBands.Pending<Void, RuntimeException>>();
            // keeps the helpers busy, so that the join runs the computation itself
            for (var i = 1; i < ParallelBands.THREADS; i++) {
                var busy = new CountDownLatch(1);
                helpers.add(ParallelBands.startDetached(() -> {
                    busy.countDown();
                    while (!release.get()) {
                        Thread.onSpinWait();
                    }
                }));
                Uninterruptible.await(busy);
            }
            try {
                var ranBy = new AtomicReference<Thread>();
                var pending = new AtomicReference<ParallelBands.InterruptiblePending<Void, RuntimeException>>();
                Thread.ofPlatform().start(() -> pending.set(ParallelBands.startInterruptibly(() -> {
                    ranBy.set(Thread.currentThread());
                    caller.interrupt();
                    spinUntilStopped();
                }))).join();
                assertThrows(InterruptedException.class, pending.get()::join);
                assertSame(caller, ranBy.get());
                assertFalse(Thread.currentThread().isInterrupted());
            } finally {
                release.set(true);
                for (var helper : helpers) {
                    helper.join();
                }
            }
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
        @DisplayName("awaitFailure reports a stopped computation's checked failure suppressed in an InterruptedException")
        void awaitFailureStopped() {
            var failure = new IOException("read failed");
            var pending = ParallelBands.<IOException>startInterruptibly(() -> {
                try {
                    spinUntilStopped();
                } catch (InterruptedException stopped) {
                    throw failure;
                }
            });
            Thread.currentThread().interrupt();
            var reported = pending.awaitFailure();
            var interrupted = assertInstanceOf(InterruptedException.class, reported);
            assertSame(failure, interrupted.getSuppressed()[0]);
            assertFalse(Thread.currentThread().isInterrupted());
        }

        @Test
        @DisplayName("detached work never sees the stop of the work that started it, plain work does")
        void detached() throws Exception {
            var detachedSaw = new AtomicBoolean(true);
            var plainSaw = new AtomicBoolean();
            var capturedSaw = new AtomicBoolean(true);
            var release = new CountDownLatch(1);
            List<ParallelBands.Pending<Void, RuntimeException>> started = new java.util.ArrayList<>();
            var failure = ParallelBands.captureInterruptibly(() -> {
                started.add(ParallelBands.startDetached(() -> {
                    Uninterruptible.await(release);
                    detachedSaw.set(ParallelBands.stopRequested());
                }));
                started.add(ParallelBands.start(() -> {
                    Uninterruptible.await(release);
                    plainSaw.set(ParallelBands.stopRequested());
                }));
                Thread.currentThread().interrupt();
                try {
                    ParallelBands.checkStop();
                } finally {
                    ParallelBands.capture(() -> capturedSaw.set(ParallelBands.stopRequested()));
                }
            });
            assertInstanceOf(InterruptedException.class, failure);
            release.countDown();
            for (var pending : started) {
                pending.join();
            }
            assertFalse(detachedSaw.get());
            assertTrue(plainSaw.get());
            assertFalse(capturedSaw.get());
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
            var team = new Wavefronts.Team<>(() -> aborted.set(true), Aborted.class);
            var caller = Thread.currentThread();
            assertThrows(InterruptedException.class, () -> team.run(3, index -> {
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
            }));
            assertEquals(0, running.get());
            assertFalse(Thread.currentThread().isInterrupted());
            // the next run of the same participants is a whole one
            var callers = new AtomicInteger();
            var helpers = new AtomicInteger();
            team.run(3, _ -> callers.incrementAndGet(), _ -> helpers.incrementAndGet());
            assertEquals(1, callers.get());
            assertTrue(helpers.get() <= 3);
        }

        @Test
        @DisplayName("an interrupt of the caller waiting for a row stops every participant waiting for rows")
        void interruptWhileWaitingForRows() throws Exception {
            if (!ParallelBands.enabled()) {
                return;
            }
            var rows = new RowProgress();
            rows.begin(4);
            var running = new AtomicInteger();
            var waiting = new CountDownLatch(3);
            var team = new Wavefronts.Team<>(rows::fail, Aborted.class);
            var interrupter = interruptAfter(Thread.currentThread(), waiting, 20);
            Wavefronts.Participant<Aborted> participant = index -> {
                running.incrementAndGet();
                try {
                    waiting.countDown();
                    // row 3 never progresses: only a stop or an abort ends the wait
                    if (!rows.await(3, 1)) {
                        throw new Aborted();
                    }
                } finally {
                    running.decrementAndGet();
                }
            };
            var stopped = assertThrows(InterruptedException.class,
                    () -> team.run(2, participant, participant));
            interrupter.join();
            assertEquals(0, running.get());
            assertFalse(Thread.currentThread().isInterrupted());
            assertEquals("the computation was stopped", stopped.getMessage());
        }

        @Test
        @DisplayName("prefer ranks a bug over a stop over an own failure over an abort")
        void prefer() {
            var bug = new IllegalStateException("bug");
            var stop = new InterruptedException("stop");
            var own = new MediaException.Malformed("corrupt");
            var abort = new Aborted();
            assertSame(own, Wavefronts.prefer(abort, own, Aborted.class));
            assertSame(stop, Wavefronts.prefer(own, stop, Aborted.class));
            assertSame(own, stop.getSuppressed()[0]);
            assertSame(bug, Wavefronts.prefer(stop, bug, Aborted.class));
            assertSame(stop, bug.getSuppressed()[0]);
            assertSame(bug, Wavefronts.prefer(bug, null, Aborted.class));
            var first = new MediaException.Malformed("first");
            assertSame(first, Wavefronts.prefer(first, new MediaException.Malformed("second"), Aborted.class));
        }

        @Test
        @DisplayName("reports a participant's own failure over the aborts and the stop")
        void ownFailure() {
            if (!ParallelBands.enabled()) {
                return;
            }
            var bug = new IllegalStateException("bug");
            var aborted = new AtomicBoolean();
            var team = new Wavefronts.Team<>(() -> aborted.set(true), Aborted.class);
            assertSame(bug, assertThrows(IllegalStateException.class, () -> team.run(2, index -> {
                while (!aborted.get()) {
                    Thread.onSpinWait();
                }
                throw new Aborted();
            }, index -> {
                throw bug;
            })));
        }

        @Test
        @DisplayName("without helpers, an interrupt ends the calling thread's part at its next check")
        void alone() throws Exception {
            var aborts = new AtomicInteger();
            var team = new Wavefronts.Team<>(aborts::incrementAndGet, Aborted.class);
            var units = new AtomicInteger();
            Wavefronts.Participant<Aborted> part = _ -> {
                for (var i = 0; i < 10; i++) {
                    ParallelBands.checkStop();
                    units.incrementAndGet();
                }
            };
            ParallelBands.interruptAt(4);
            assertThrows(InterruptedException.class, () -> team.run(0, part, part));
            assertEquals(3, units.get());
            assertEquals(1, aborts.get());
            assertFalse(Thread.currentThread().isInterrupted());
            team.run(0, part, part);
            assertEquals(13, units.get());
            assertThrows(AssertionError.class, () -> team.run(0, _ -> {
                throw new Aborted();
            }, part));
        }
    }

    @Nested
    @DisplayName("a stop signal")
    class Signals {
        /**
         * Requests the stop once {@code started} work began.
         */
        private static void requestWhen(CountDownLatch started, ParallelBands.StopSignal signal) {
            Thread.ofPlatform().start(() -> {
                Uninterruptible.await(started);
                signal.request();
            });
        }

        @Test
        @Timeout(60)
        @DisplayName("stops the bands of the calling thread and its helpers, once")
        void bands() throws Exception {
            var signal = new ParallelBands.StopSignal();
            var started = new CountDownLatch(1);
            var running = new AtomicInteger();
            requestWhen(started, signal);
            try (var _ = ParallelBands.heed(signal)) {
                assertThrows(InterruptedException.class, () -> ParallelBands.runInterruptibly(4, _ -> {
                    running.incrementAndGet();
                    started.countDown();
                    try {
                        while (true) {
                            ParallelBands.checkStop();
                            Thread.onSpinWait();
                        }
                    } finally {
                        running.decrementAndGet();
                    }
                }));
                assertEquals(0, running.get());
                assertTrue(signal.delivered());
                assertFalse(Thread.currentThread().isInterrupted());
                ParallelBands.runInterruptibly(4, _ -> ParallelBands.checkStop());
            }
        }

        @Test
        @Timeout(60)
        @DisplayName("ends the wait for a computation of a helper")
        void waits() throws Exception {
            for (var detached : new boolean[]{false, true}) {
                var signal = new ParallelBands.StopSignal();
                var started = new CountDownLatch(1);
                var release = new AtomicBoolean();
                requestWhen(started, signal);
                try (var _ = ParallelBands.heed(signal)) {
                    if (detached && ParallelBands.enabled()) {
                        var pending = ParallelBands.<RuntimeException>startDetached(() -> {
                            started.countDown();
                            while (!release.get()) {
                                Thread.onSpinWait();
                            }
                        });
                        Uninterruptible.await(started);
                        assertThrows(InterruptedException.class, pending::awaitInterruptibly);
                        release.set(true);
                        pending.join();
                    } else {
                        var pending = ParallelBands.<RuntimeException>startInterruptibly(() -> {
                            started.countDown();
                            while (true) {
                                ParallelBands.checkStop();
                                Thread.onSpinWait();
                            }
                        });
                        assertThrows(InterruptedException.class, pending::join);
                    }
                    assertTrue(signal.delivered());
                }
            }
        }

        @Test
        @DisplayName("is not seen by work no interrupt ends")
        void shielded() throws Exception {
            var signal = new ParallelBands.StopSignal();
            signal.request();
            try (var _ = ParallelBands.heed(signal)) {
                Uninterruptible.run(ParallelBands::checkStop);
                assertFalse(signal.delivered());
                assertThrows(InterruptedException.class, ParallelBands::checkStop);
            }
        }
    }
}

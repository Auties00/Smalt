package com.github.auties00.smalt.internal.task;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The stop signal another thread stops a thread's codec work with, the shield of the parts of a call no interrupt
 * ends, and the uninterruptible waits for a thread or a latch, which never throw for an interrupt and keep it.
 */
@DisplayName("stop signals, shields and uninterruptible waits")
final class StopSignalAndShieldTest {
    @AfterEach
    void clear() {
        Thread.interrupted();
    }

    @Nested
    @DisplayName("a stop signal")
    final class Signals {
        @Test
        @DisplayName("is heeded only inside its scope, where a nested scope hides it until closed")
        void heeds() {
            var signal = new ParallelBands.StopSignal();
            var other = new ParallelBands.StopSignal();
            assertFalse(ParallelBands.heeds(signal));
            try (var _ = ParallelBands.heed(signal)) {
                assertTrue(ParallelBands.heeds(signal));
                assertFalse(ParallelBands.heeds(other));
                try (var _ = ParallelBands.heed(other)) {
                    assertTrue(ParallelBands.heeds(other));
                    assertFalse(ParallelBands.heeds(signal));
                }
                assertTrue(ParallelBands.heeds(signal));
            }
            assertFalse(ParallelBands.heeds(signal));
        }

        @Test
        @DisplayName("is delivered once to a wait of its thread after its request, and never inside a shield")
        void deliver() throws Exception {
            var signal = new ParallelBands.StopSignal();
            try (var _ = ParallelBands.heed(signal)) {
                assertFalse(ParallelBands.deliver(signal), "no request yet");
                signal.request();
                assertTrue(signal.requested());
                var shield = new ParallelBands.Shield();
                shield.enter();
                try {
                    assertFalse(ParallelBands.heeds(signal), "a shield hides the signal");
                    assertFalse(ParallelBands.deliver(signal), "a shield keeps the request back");
                    assertDoesNotThrow(ParallelBands::checkStop, "a check inside a shield answers no request");
                } finally {
                    shield.exit();
                }
                assertFalse(ParallelBands.deliver(new ParallelBands.StopSignal()), "another signal");
                assertTrue(ParallelBands.deliver(signal), "the request is delivered");
                assertTrue(signal.delivered());
                assertFalse(ParallelBands.deliver(signal), "and seen once only");
                assertDoesNotThrow(ParallelBands::checkStop, "a delivered request does not stop the next check");
            }
            assertFalse(ParallelBands.deliver(signal), "outside its scope");
        }

        @Test
        @DisplayName("stops the next check of its thread as an interrupt does, once")
        void checks() throws Exception {
            var signal = new ParallelBands.StopSignal();
            try (var _ = ParallelBands.heed(signal)) {
                signal.request();
                assertThrows(InterruptedException.class, ParallelBands::checkStop);
                assertDoesNotThrow(ParallelBands::checkStop);
                assertFalse(Thread.currentThread().isInterrupted(), "a signal does not touch the interrupt status");
            }
        }
    }

    @Nested
    @DisplayName("a shield")
    final class Shields {
        @Test
        @DisplayName("lets checks inside it ignore the interrupt status, which it keeps for the code after it")
        void keepsTheStatus() throws Exception {
            var shield = new ParallelBands.Shield();
            Thread.currentThread().interrupt();
            shield.enter();
            try {
                ParallelBands.checkStop();
                ParallelBands.checkStop();
            } finally {
                shield.exit();
            }
            assertThrows(InterruptedException.class, ParallelBands::checkStop);
            assertFalse(Thread.currentThread().isInterrupted(), "the check took the status");
        }

        @Test
        @DisplayName("can be left without being entered, and cannot be entered twice")
        void misuse() {
            var shield = new ParallelBands.Shield();
            assertDoesNotThrow(shield::exit);
            shield.enter();
            try {
                assertThrows(AssertionError.class, shield::enter);
            } finally {
                shield.exit();
            }
            shield.enter();
            shield.exit();
        }
    }

    @Nested
    @DisplayName("an uninterruptible wait")
    final class Waits {
        @Test
        @DisplayName("for a thread outlasts the interrupt of the waiting thread and sets its status again")
        void join() throws Exception {
            var release = new CountDownLatch(1);
            var waited = Thread.ofPlatform().start(() -> Uninterruptible.await(release));
            var releaser = Thread.ofPlatform().start(() -> {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException _) {
                    // the test does not interrupt this thread
                }
                release.countDown();
            });
            Thread.currentThread().interrupt();
            Uninterruptible.join(waited);
            assertFalse(waited.isAlive());
            assertTrue(Thread.interrupted(), "the interrupt is kept");
            Uninterruptible.join(releaser);
        }

        @Test
        @DisplayName("for a thread with a timeout gives up at the deadline, keeping the interrupt")
        void joinWithTimeout() throws Exception {
            var release = new CountDownLatch(1);
            var waited = Thread.ofPlatform().start(() -> Uninterruptible.await(release));
            try {
                Thread.currentThread().interrupt();
                assertFalse(Uninterruptible.join(waited, Duration.ofMillis(30)));
                assertTrue(Thread.interrupted(), "the interrupt is kept");
                assertFalse(Uninterruptible.join(waited, Duration.ZERO), "a deadline already past");
            } finally {
                release.countDown();
            }
            assertTrue(Uninterruptible.join(waited, Duration.ofSeconds(60)));
            assertFalse(Thread.currentThread().isInterrupted());
        }

        @Test
        @DisplayName("for a latch outlasts the interrupt of the waiting thread and sets its status again")
        void await() throws Exception {
            var latch = new CountDownLatch(1);
            var releaser = Thread.ofPlatform().start(() -> {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException _) {
                    // the test does not interrupt this thread
                }
                latch.countDown();
            });
            Thread.currentThread().interrupt();
            Uninterruptible.await(latch);
            assertTrue(Thread.interrupted(), "the interrupt is kept");
            Uninterruptible.join(releaser);
            Thread.currentThread().interrupt();
            assertFalse(Uninterruptible.await(new CountDownLatch(1), Duration.ofMillis(20)));
            assertTrue(Thread.interrupted(), "the interrupt is kept after a timeout");
        }

        @Test
        @DisplayName("of a shielded computation runs its checks unanswered, and an interrupt it throws itself is a bug")
        void runAll() {
            Thread.currentThread().interrupt();
            assertDoesNotThrow(() -> Uninterruptible.runAll(ParallelBands::checkStop));
            assertTrue(Thread.interrupted(), "the status is left alone");
            assertThrows(AssertionError.class, () -> Uninterruptible.runAll(() -> {
                throw new InterruptedException("thrown by the computation itself");
            }));
        }
    }
}

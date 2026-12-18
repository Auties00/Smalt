package com.github.auties00.smalt.internal.task;

import com.github.auties00.smalt.exception.MediaException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("Wavefronts failure choice and report")
class WavefrontReportTest {
    private static final class Abort extends Exception {
        Abort() {
            super("abort", null, false, false);
        }
    }

    @AfterEach
    void clearInterrupt() {
        Thread.interrupted();
    }

    @Nested
    @DisplayName("prefer")
    class Prefer {
        @Test
        @DisplayName("keeps the one failure there is, and a failure met twice once")
        void single() {
            var failure = new IllegalStateException();
            assertNull(Wavefronts.prefer(null, null, Abort.class));
            assertSame(failure, Wavefronts.prefer(failure, null, Abort.class));
            assertSame(failure, Wavefronts.prefer(null, failure, Abort.class));
            assertSame(failure, Wavefronts.prefer(failure, failure, Abort.class));
            assertEquals(0, failure.getSuppressed().length);
        }

        @Test
        @DisplayName("ranks a bug before an interrupt before a participant's own failure before the abort signal")
        void ranks() {
            var bug = new IllegalStateException();
            var error = new AssertionError();
            var interrupt = new InterruptedException();
            var own = new MediaException.Malformed("corrupt");
            var abort = new Abort();
            assertSame(bug, Wavefronts.prefer(interrupt, bug, Abort.class));
            assertSame(error, Wavefronts.prefer(error, new InterruptedException(), Abort.class));
            assertSame(interrupt, Wavefronts.prefer(own, interrupt, Abort.class));
            assertSame(own, Wavefronts.prefer(abort, own, Abort.class));
            assertSame(own, Wavefronts.prefer(own, new Abort(), Abort.class));
        }

        @Test
        @DisplayName("keeps the first of two failures of the same rank")
        void sameRank() {
            var first = new IllegalStateException("first");
            var second = new IllegalArgumentException("second");
            assertSame(first, Wavefronts.prefer(first, second, Abort.class));
            var own = new MediaException.Malformed("first");
            assertSame(own, Wavefronts.prefer(own, new IOException("second"), Abort.class));
            assertEquals(0, first.getSuppressed().length);
            assertEquals(0, own.getSuppressed().length);
        }

        @Test
        @DisplayName("suppresses an interrupt in a bug and a participant's own failure in an interrupt, nothing else")
        void suppression() {
            var bug = new IllegalStateException();
            var interrupt = new InterruptedException();
            assertSame(bug, Wavefronts.prefer(interrupt, bug, Abort.class));
            assertArrayEquals(new Throwable[]{interrupt}, bug.getSuppressed());
            var stop = new InterruptedException();
            var own = new MediaException.Malformed("corrupt");
            assertSame(stop, Wavefronts.prefer(own, stop, Abort.class));
            assertArrayEquals(new Throwable[]{own}, stop.getSuppressed());
            var other = new IllegalStateException();
            assertSame(other, Wavefronts.prefer(other, new MediaException.Malformed("dropped"), Abort.class));
            assertEquals(0, other.getSuppressed().length);
            var plain = new InterruptedException();
            assertSame(plain, Wavefronts.prefer(plain, new Abort(), Abort.class));
            assertEquals(0, plain.getSuppressed().length);
        }
    }

    @Nested
    @DisplayName("report and reportMedia")
    class Report {
        @Test
        @DisplayName("return for no failure and throw a bug or an interrupt as it is")
        void rethrow() {
            assertDoesNotThrow(() -> Wavefronts.report(null, Abort.class));
            assertDoesNotThrow(() -> Wavefronts.reportMedia(null, Abort.class));
            var bug = new IllegalStateException();
            assertSame(bug, assertThrows(IllegalStateException.class, () -> Wavefronts.report(bug, Abort.class)));
            assertSame(bug, assertThrows(IllegalStateException.class, () -> Wavefronts.reportMedia(bug, Abort.class)));
            var error = new StackOverflowError();
            assertSame(error, assertThrows(StackOverflowError.class, () -> Wavefronts.report(error, Abort.class)));
            assertSame(error, assertThrows(StackOverflowError.class, () -> Wavefronts.reportMedia(error, Abort.class)));
            var interrupt = new InterruptedException();
            assertSame(interrupt, assertThrows(InterruptedException.class,
                    () -> Wavefronts.report(interrupt, Abort.class)));
            assertSame(interrupt, assertThrows(InterruptedException.class,
                    () -> Wavefronts.reportMedia(interrupt, Abort.class)));
            assertFalse(Thread.currentThread().isInterrupted());
        }

        @Test
        @DisplayName("set the interrupt status again when a bug carries the interrupt it replaced")
        void restoresInterrupt() {
            var bug = new IllegalStateException();
            bug.addSuppressed(new InterruptedException());
            assertThrows(IllegalStateException.class, () -> Wavefronts.report(bug, Abort.class));
            assertTrue(Thread.interrupted());
            var error = new AssertionError();
            error.addSuppressed(new InterruptedException());
            assertThrows(AssertionError.class, () -> Wavefronts.reportMedia(error, Abort.class));
            assertTrue(Thread.interrupted());
            var plain = new IllegalStateException();
            plain.addSuppressed(new IOException());
            assertThrows(IllegalStateException.class, () -> Wavefronts.report(plain, Abort.class));
            assertFalse(Thread.interrupted());
        }

        @Test
        @DisplayName("reportMedia throws a media failure, report takes it for a bug")
        void media() {
            var corrupt = new MediaException.Malformed("corrupt");
            assertSame(corrupt, assertThrows(MediaException.Malformed.class,
                    () -> Wavefronts.reportMedia(corrupt, Abort.class)));
            var bug = assertThrows(AssertionError.class, () -> Wavefronts.report(corrupt, Abort.class));
            assertSame(corrupt, bug.getCause());
            assertEquals("a wavefront failed with an undeclared exception", bug.getMessage());
        }

        @Test
        @DisplayName("take the abort signal alone, or an undeclared checked failure, for a bug")
        void bugs() {
            var abort = new Abort();
            for (var media : new boolean[]{false, true}) {
                var bug = assertThrows(AssertionError.class, () -> {
                    if (media) {
                        Wavefronts.reportMedia(abort, Abort.class);
                    } else {
                        Wavefronts.report(abort, Abort.class);
                    }
                });
                assertEquals("a wavefront aborted without a failure", bug.getMessage());
                assertSame(abort, bug.getCause());
                var undeclared = new IOException();
                var other = assertThrows(AssertionError.class, () -> {
                    if (media) {
                        Wavefronts.reportMedia(undeclared, Abort.class);
                    } else {
                        Wavefronts.report(undeclared, Abort.class);
                    }
                });
                assertEquals("a wavefront failed with an undeclared exception", other.getMessage());
            }
        }
    }
}

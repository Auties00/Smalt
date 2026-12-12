package com.github.auties00.smalt.capture.internal;

import com.github.auties00.smalt.capture.exception.CaptureException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.OptionalInt;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("capture failures across threads")
class CaptureFailuresTest {
    private static final Duration LONG = Duration.ofMinutes(1);

    @Test
    @DisplayName("a device failure carries its operation and, when there is one, its code")
    void deviceFailure() {
        var coded = new CaptureException.DeviceFailure("snd_pcm_open", 0, "m");
        assertEquals("snd_pcm_open", coded.operation());
        assertEquals(OptionalInt.of(0), coded.code(), "zero is a code too");
        var cause = new IllegalArgumentException();
        var plain = new CaptureException.DeviceFailure("read", "m", cause);
        assertEquals(OptionalInt.empty(), plain.code());
        assertSame(cause, plain.getCause());
        assertThrows(NullPointerException.class, () -> new CaptureException.DeviceFailure(null, "m"));
        assertThrows(NullPointerException.class, () -> new CaptureException.Unsupported(null, "m"));
    }

    @Test
    @DisplayName("the opener throws what the pump failed with, as its own type, after abandoning the device")
    void openFailure() {
        for (var failure : new Throwable[]{new CaptureException.DeviceBusy("busy"), new IllegalStateException("defect"),
                new StackOverflowError()}) {
            var pump = new PumpThread("smalt-test-pump", Thread.NORM_PRIORITY);
            pump.start(() -> {
                pump.failOpen(failure);
                pump.markOpen();
            });
            var abandoned = new AtomicBoolean();
            assertSame(failure, assertThrows(failure.getClass(), () -> pump.awaitOpen(LONG, "the device", () -> abandoned.set(true))));
            assertTrue(abandoned.get());
        }
    }

    @Test
    @DisplayName("a device that never opens is a device failure")
    void openTimeout() {
        var pump = new PumpThread("smalt-test-pump", Thread.NORM_PRIORITY);
        var abandoned = new AtomicBoolean();
        assertThrows(CaptureException.DeviceFailure.class,
                () -> pump.awaitOpen(Duration.ofMillis(10), "the device", () -> abandoned.set(true)));
        assertTrue(abandoned.get());
    }

    @Test
    @DisplayName("an interrupted opener abandons the device and receives the interrupt itself")
    void interruptedOpen() throws InterruptedException {
        var pump = new PumpThread("smalt-test-pump", Thread.NORM_PRIORITY);
        var abandoned = new AtomicBoolean();
        var thrown = new AtomicReference<Throwable>();
        var flag = new AtomicBoolean(true);
        var opener = Thread.ofPlatform().start(() -> {
            try {
                pump.awaitOpen(LONG, "the device", () -> abandoned.set(true));
            } catch (Throwable failure) {
                thrown.set(failure);
                flag.set(Thread.currentThread().isInterrupted());
            }
        });
        opener.interrupt();
        opener.join();
        assertInstanceOf(InterruptedException.class, thrown.get());
        assertTrue(abandoned.get());
        assertFalse(flag.get());
    }

    @Test
    @DisplayName("work that ignores the interrupt of its caller returns its result and leaves the interrupt set")
    void interruptedCaller() throws InterruptedException {
        var result = new AtomicReference<Integer>();
        var flag = new AtomicBoolean();
        var working = new CountDownLatch(1);
        var caller = Thread.ofPlatform().start(() -> {
            try {
                result.set(Native.<Integer, RuntimeException>callOnPlatformThread("smalt-test-work", () -> {
                    working.countDown();
                    while (!Thread.interrupted()) {
                        Thread.onSpinWait();
                    }
                    return 7;
                }));
            } catch (CaptureException exception) {
                throw new AssertionError(exception);
            }
            flag.set(Thread.currentThread().isInterrupted());
        });
        working.await();
        caller.interrupt();
        caller.join();
        assertEquals(7, result.get());
        assertTrue(flag.get());
    }

    @Test
    @DisplayName("sizes outside the default limits are unsupported capture sizes")
    void limits() throws CaptureException.Unsupported {
        CaptureLimits.checkPicture("the screen", 1920, 1080);
        var wide = assertThrows(CaptureException.Unsupported.class, () -> CaptureLimits.checkPicture("the screen", 1 << 20, 2));
        assertEquals("capture size", wide.feature());
        assertTrue(wide.getMessage().startsWith("the screen is 1048576x2"), wide.getMessage());
        assertNull(wide.getCause(), "a media failure is never the cause of a capture failure");
        assertThrows(CaptureException.Unsupported.class, () -> CaptureLimits.checkPicture("the screen", 0, 2));
        assertThrows(CaptureException.Unsupported.class, () -> CaptureLimits.checkAllocation("the frame", Long.MAX_VALUE));
    }
}

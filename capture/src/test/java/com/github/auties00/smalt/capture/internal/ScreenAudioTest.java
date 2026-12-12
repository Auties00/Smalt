package com.github.auties00.smalt.capture.internal;

import com.github.auties00.smalt.capture.CaptureDevice;
import com.github.auties00.smalt.capture.VideoCaptureSession;
import com.github.auties00.smalt.capture.audio.AudioDevice;
import com.github.auties00.smalt.capture.audio.AudioStreamOptions;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.audio.RingCaptureSession;
import com.github.auties00.smalt.capture.internal.audio.StreamPlan;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks how the sound of a capture is attached to its video session: ownership, failure handling and the
 * shared clock.
 */
@DisplayName("screen capture sound")
class ScreenAudioTest {
    private static final CaptureDevice.Screen SCREEN = new CaptureDevice.Screen("s", "s", 0, 0, 2, 2, true);

    private static final AudioDevice.Output OUTPUT = new AudioDevice.Output("out", "out", true, List.of());

    /** A video session that counts its closes. */
    private static final class Video implements VideoCaptureSession {
        final AtomicInteger closes = new AtomicInteger();

        @Override
        public CaptureDevice device() {
            return SCREEN;
        }

        @Override
        public int width() {
            return 2;
        }

        @Override
        public int height() {
            return 2;
        }

        @Override
        public Frame read() {
            return null;
        }

        @Override
        public Optional<String> restoreToken() {
            return Optional.of("token");
        }

        @Override
        public void close() {
            closes.incrementAndGet();
        }
    }

    private static RingCaptureSession sound() {
        return new RingCaptureSession(OUTPUT, StreamPlan.resolve(AudioStreamOptions.defaults(), 48_000, 2));
    }

    @Test
    @DisplayName("the attached session delivers the video, exposes the sound and closes both")
    void attach() throws CaptureException, InterruptedException {
        var video = new Video();
        var sound = sound();
        var session = ScreenAudio.attach(video, () -> sound);
        assertSame(SCREEN, session.device());
        assertEquals(2, session.width());
        assertEquals(Optional.of("token"), session.restoreToken());
        assertSame(sound, session.audio().orElseThrow());
        session.close();
        assertEquals(1, video.closes.get());
        assertTrue(sound.stopped(), "closing the video session closes the sound");
    }

    @Test
    @DisplayName("a sound that fails to open closes the video session and propagates the failure")
    void failure() {
        var video = new Video();
        var failure = new CaptureException.DeviceUnavailable("no sound");
        assertSame(failure, assertThrows(CaptureException.DeviceUnavailable.class, () -> ScreenAudio.attach(video, () -> {
            throw failure;
        })));
        assertEquals(1, video.closes.get());
    }

    @Test
    @DisplayName("aligned sound is timed from the video's origin")
    void align() throws CaptureException, InterruptedException {
        var sound = sound();
        var origin = System.nanoTime() - 5_000_000_000L;
        assertSame(sound, ScreenAudio.align(sound, origin));
        var frames = sound.periodFrames();
        sound.deliver(new float[2 * frames], frames, origin + 1_234_000_000L);
        assertEquals(frames, sound.read(new float[2 * frames], 0, frames));
        assertEquals(1_234_000, sound.timestampMicros(), "the capture time on the video's clock");
        sound.close();
    }
}

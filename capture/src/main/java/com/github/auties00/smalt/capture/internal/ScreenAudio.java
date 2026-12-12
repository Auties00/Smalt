package com.github.auties00.smalt.capture.internal;

import com.github.auties00.smalt.capture.CaptureDevice;
import com.github.auties00.smalt.capture.ScreenCaptureOptions;
import com.github.auties00.smalt.capture.VideoCaptureSession;
import com.github.auties00.smalt.capture.audio.AudioCaptureSession;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.audio.AudioBackend;
import com.github.auties00.smalt.capture.internal.audio.RingCaptureSession;

import java.util.Objects;
import java.util.Optional;

/**
 * Opens the sound of a screen or window capture and attaches it to the video session, for the backends
 * whose sound comes from an audio stream of its own rather than from the stream of the picture.
 *
 * <p>The audio session's timestamps are moved onto the clock of the frames, so a frame and the sound
 * captured at the same instant carry the same timestamp.
 */
public final class ScreenAudio {
    /**
     * Prevents instantiation.
     */
    private ScreenAudio() {
        throw new AssertionError();
    }

    /**
     * Moves the timestamps of an audio session onto the clock of a video session.
     *
     * @param session the audio session, not yet handed to its reader
     * @param originNanos the {@link System#nanoTime()} reading at which the video's timestamp zero falls
     * @return {@code session}
     */
    public static AudioCaptureSession align(AudioCaptureSession session, long originNanos) {
        if (session instanceof RingCaptureSession ring) {
            ring.alignTo(originNanos);
        }
        return session;
    }

    /**
     * Opens the loopback of the default output, the mix of what every application plays.
     *
     * @param options the options of the capture, whose {@link ScreenCaptureOptions#audioOptions()} apply
     * @param originNanos the {@link System#nanoTime()} reading at which the video's timestamp zero falls
     * @return the audio session
     * @throws CaptureException if there is no default output or its loopback cannot be opened
     * @throws CaptureException.Unsupported if the output has no loopback
     * @throws InterruptedException if the thread is interrupted while it waits for the device
     */
    public static AudioCaptureSession defaultLoopback(ScreenCaptureOptions options, long originNanos)
            throws CaptureException, InterruptedException {
        var backend = AudioBackend.current();
        var output = backend.defaultOutput().orElseThrow(() -> new CaptureException.DeviceUnavailable(
                "there is no default audio output whose sound the screen capture could record"));
        return align(backend.openLoopback(output, options.audioOptions()), originNanos);
    }

    /**
     * Opens the sound of a capture and attaches it to its video session; when the sound fails to open, the
     * video session is closed.
     *
     * @param video the open video session
     * @param audio opens the audio session
     * @return a session that delivers the frames of {@code video}, has the audio session as its
     * {@link VideoCaptureSession#audio()} and closes both
     * @throws CaptureException if the audio session cannot be opened
     * @throws InterruptedException if the thread is interrupted while the audio session opens
     */
    public static VideoCaptureSession attach(VideoCaptureSession video,
                                             CaptureTask<AudioCaptureSession, InterruptedException> audio)
            throws CaptureException, InterruptedException {
        AudioCaptureSession opened;
        try {
            opened = Objects.requireNonNull(audio.run(), "audio");
        } catch (Throwable failure) {
            video.close();
            throw failure;
        }
        return new WithAudio(video, opened);
    }

    /**
     * A video session with the audio session of its sound.
     *
     * @param video the video session
     * @param sound the audio session
     */
    private record WithAudio(VideoCaptureSession video, AudioCaptureSession sound) implements VideoCaptureSession {
        @Override
        public CaptureDevice device() {
            return video.device();
        }

        @Override
        public int width() {
            return video.width();
        }

        @Override
        public int height() {
            return video.height();
        }

        @Override
        public Frame read() throws CaptureException, InterruptedException {
            return video.read();
        }

        @Override
        public Optional<String> restoreToken() {
            return video.restoreToken();
        }

        @Override
        public Optional<AudioCaptureSession> audio() {
            return Optional.of(sound);
        }

        @Override
        public void close() {
            try {
                sound.close();
            } finally {
                video.close();
            }
        }
    }
}

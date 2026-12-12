package com.github.auties00.smalt.capture.internal.audio;

import com.github.auties00.smalt.capture.audio.AudioCaptureSession;
import com.github.auties00.smalt.capture.audio.AudioDevice;
import com.github.auties00.smalt.capture.audio.AudioDeviceEvent;
import com.github.auties00.smalt.capture.audio.AudioPlaybackSession;
import com.github.auties00.smalt.capture.audio.AudioStreamOptions;
import com.github.auties00.smalt.capture.audio.ProcessLoopbackMode;
import com.github.auties00.smalt.capture.exception.CaptureException;

import java.util.List;
import java.util.function.Consumer;

/**
 * Serves platforms without an audio backend: it lists no device, opens none, controls no volume
 * and reports no change.
 *
 * @param platform the name of the running operating system, reported in failures
 */
public record UnsupportedAudioBackend(String platform) implements AudioBackend {
    /**
     * Returns no input.
     *
     * @return an empty list
     */
    @Override
    public List<AudioDevice.Input> inputs() {
        return List.of();
    }

    /**
     * Returns no output.
     *
     * @return an empty list
     */
    @Override
    public List<AudioDevice.Output> outputs() {
        return List.of();
    }

    /**
     * Fails: audio devices are not available.
     *
     * @throws CaptureException.Unsupported always
     */
    @Override
    public AudioCaptureSession openCapture(AudioDevice.Input device, AudioStreamOptions options)
            throws CaptureException.Unsupported {
        throw unsupported();
    }

    /**
     * Fails: audio devices are not available.
     *
     * @throws CaptureException.Unsupported always
     */
    @Override
    public AudioPlaybackSession openPlayback(AudioDevice.Output device, AudioStreamOptions options)
            throws CaptureException.Unsupported {
        throw unsupported();
    }

    /**
     * Fails: audio devices are not available.
     *
     * @throws CaptureException.Unsupported always
     */
    @Override
    public AudioCaptureSession openLoopback(AudioDevice.Output device, AudioStreamOptions options)
            throws CaptureException.Unsupported {
        throw unsupported();
    }

    /**
     * Fails: audio devices are not available.
     *
     * @throws CaptureException.Unsupported always
     */
    @Override
    public AudioCaptureSession openProcessLoopback(long processId, ProcessLoopbackMode mode, AudioStreamOptions options)
            throws CaptureException.Unsupported {
        throw unsupported();
    }

    /**
     * Fails: audio devices are not available.
     *
     * @throws CaptureException.Unsupported always
     */
    @Override
    public float volume(AudioDevice device) throws CaptureException.Unsupported {
        throw unsupported();
    }

    /**
     * Fails: audio devices are not available.
     *
     * @throws CaptureException.Unsupported always
     */
    @Override
    public void setVolume(AudioDevice device, float volume) throws CaptureException.Unsupported {
        throw unsupported();
    }

    /**
     * Fails: audio devices are not available.
     *
     * @throws CaptureException.Unsupported always
     */
    @Override
    public boolean muted(AudioDevice device) throws CaptureException.Unsupported {
        throw unsupported();
    }

    /**
     * Fails: audio devices are not available.
     *
     * @throws CaptureException.Unsupported always
     */
    @Override
    public void setMuted(AudioDevice device, boolean muted) throws CaptureException.Unsupported {
        throw unsupported();
    }

    /**
     * Returns a watch that reports nothing.
     *
     * @param sink ignored
     * @return a watch whose close does nothing
     */
    @Override
    public DeviceWatch watch(Consumer<AudioDeviceEvent> sink) {
        return () -> {
        };
    }

    /**
     * Returns the failure raised by every open.
     *
     * @return the failure
     */
    private CaptureException.Unsupported unsupported() {
        return new CaptureException.Unsupported("audio devices", "audio devices are not available on "
                + platform);
    }
}

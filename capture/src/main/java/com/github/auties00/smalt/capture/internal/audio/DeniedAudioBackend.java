package com.github.auties00.smalt.capture.internal.audio;

import com.github.auties00.smalt.capture.audio.AudioCaptureSession;
import com.github.auties00.smalt.capture.audio.AudioDevice;
import com.github.auties00.smalt.capture.audio.AudioDeviceEvent;
import com.github.auties00.smalt.capture.audio.AudioPlaybackSession;
import com.github.auties00.smalt.capture.audio.AudioStreamOptions;
import com.github.auties00.smalt.capture.audio.ProcessLoopbackMode;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.NativeAccess;

import java.util.List;
import java.util.function.Consumer;

/**
 * The audio backend of a JVM that denies native access to this module: every call throws
 * {@link CaptureException.Unsupported} naming the launch flag.
 */
public record DeniedAudioBackend() implements AudioBackend {
    @Override
    public List<AudioDevice.Input> inputs() throws CaptureException.Unsupported {
        throw unsupported();
    }

    @Override
    public List<AudioDevice.Output> outputs() throws CaptureException.Unsupported {
        throw unsupported();
    }

    @Override
    public AudioCaptureSession openCapture(AudioDevice.Input device, AudioStreamOptions options)
            throws CaptureException.Unsupported {
        throw unsupported();
    }

    @Override
    public AudioPlaybackSession openPlayback(AudioDevice.Output device, AudioStreamOptions options)
            throws CaptureException.Unsupported {
        throw unsupported();
    }

    @Override
    public AudioCaptureSession openLoopback(AudioDevice.Output device, AudioStreamOptions options)
            throws CaptureException.Unsupported {
        throw unsupported();
    }

    @Override
    public AudioCaptureSession openProcessLoopback(long processId, ProcessLoopbackMode mode, AudioStreamOptions options)
            throws CaptureException.Unsupported {
        throw unsupported();
    }

    @Override
    public float volume(AudioDevice device) throws CaptureException.Unsupported {
        throw unsupported();
    }

    @Override
    public void setVolume(AudioDevice device, float volume) throws CaptureException.Unsupported {
        throw unsupported();
    }

    @Override
    public boolean muted(AudioDevice device) throws CaptureException.Unsupported {
        throw unsupported();
    }

    @Override
    public void setMuted(AudioDevice device, boolean muted) throws CaptureException.Unsupported {
        throw unsupported();
    }

    @Override
    public DeviceWatch watch(Consumer<AudioDeviceEvent> sink) throws CaptureException.Unsupported {
        throw unsupported();
    }

    /**
     * {@return the failure of every call}
     */
    private static CaptureException.Unsupported unsupported() {
        return NativeAccess.unsupported("audio devices");
    }
}

package com.github.auties00.smalt.capture.audio;

import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.audio.ProcessLoopbackDevice;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the checks {@link AudioDevices} makes before a request reaches the platform's backend, so they
 * hold on every operating system: voice processing applies to shared captures only, a process loopback is
 * shared, a volume lies in {@code [0, 1]}, and the device of a process loopback has no volume or mute.
 */
@DisplayName("audio device requests checked before the backend")
class AudioDevicesApiTest {
    private static final AudioDevice.Output OUTPUT = new AudioDevice.Output("test-output", "Test output", false, List.of());

    private static final AudioDevice.Input INPUT = new AudioDevice.Input("test-input", "Test input", false, List.of());

    private static final AudioStreamOptions VOICE = AudioStreamOptions.forVoice().toBuilder().voiceProcessing(true).build();

    @Test
    @DisplayName("voice processing is refused on a playback, a loopback and an exclusive capture")
    void voiceProcessingScope() {
        assertThrows(CaptureException.Unsupported.class, () -> AudioDevices.openPlayback(OUTPUT, VOICE));
        assertThrows(CaptureException.Unsupported.class, () -> AudioDevices.openLoopback(OUTPUT, VOICE));
        var exclusive = VOICE.toBuilder().shareMode(AudioShareMode.EXCLUSIVE).build();
        assertThrows(CaptureException.Unsupported.class, () -> AudioDevices.openCapture(INPUT, exclusive));
    }

    @Test
    @DisplayName("a process loopback is shared, without voice processing, and needs a process and a mode")
    void processLoopbackChecks() {
        var self = ProcessHandle.current();
        var exclusive = AudioStreamOptions.builder().shareMode(AudioShareMode.EXCLUSIVE).build();
        assertThrows(CaptureException.Unsupported.class,
                () -> AudioDevices.openProcessLoopback(self, ProcessLoopbackMode.INCLUDE_TREE, exclusive));
        assertThrows(CaptureException.Unsupported.class,
                () -> AudioDevices.openProcessLoopback(self, ProcessLoopbackMode.EXCLUDE_TREE, VOICE));
        assertThrows(NullPointerException.class,
                () -> AudioDevices.openProcessLoopback(null, ProcessLoopbackMode.INCLUDE_TREE, AudioStreamOptions.defaults()));
        assertThrows(NullPointerException.class, () -> AudioDevices.openProcessLoopback(self, null, AudioStreamOptions.defaults()));
        assertThrows(NullPointerException.class, () -> AudioDevices.openProcessLoopback(self, ProcessLoopbackMode.INCLUDE_TREE, null));
    }

    @ParameterizedTest
    @ValueSource(floats = {-0.01f, 1.01f, Float.NaN, Float.POSITIVE_INFINITY})
    @DisplayName("a volume outside [0, 1] is rejected")
    void volumeRange(float volume) {
        assertThrows(IllegalArgumentException.class, () -> AudioDevices.setVolume(OUTPUT, volume));
    }

    @Test
    @DisplayName("the device of a process loopback names what it records and has no volume or mute")
    void processLoopbackDevice() {
        var include = ProcessLoopbackDevice.of(42, true);
        var exclude = ProcessLoopbackDevice.of(42, false);
        assertEquals("process-loopback:include:42", include.id());
        assertEquals("process-loopback:exclude:42", exclude.id());
        assertTrue(include.formats().isEmpty());
        assertEquals(AudioDevice.Direction.OUTPUT, exclude.direction());
        assertThrows(CaptureException.Unsupported.class, () -> AudioDevices.volume(include));
        assertThrows(CaptureException.Unsupported.class, () -> AudioDevices.setVolume(include, 0.5f));
        assertThrows(CaptureException.Unsupported.class, () -> AudioDevices.muted(exclude));
        assertThrows(CaptureException.Unsupported.class, () -> AudioDevices.setMuted(exclude, true));
    }

    @Test
    @DisplayName("null devices are rejected")
    void nulls() {
        assertThrows(NullPointerException.class, () -> AudioDevices.volume(null));
        assertThrows(NullPointerException.class, () -> AudioDevices.setVolume(null, 0.5f));
        assertThrows(NullPointerException.class, () -> AudioDevices.muted(null));
        assertThrows(NullPointerException.class, () -> AudioDevices.setMuted(null, false));
    }
}

package com.github.auties00.smalt.capture;

import com.github.auties00.smalt.capture.audio.AudioDevices;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.track.Rational;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the argument checks of the capture facades, which run before any operating system call.
 */
@DisplayName("capture facades")
class VideoDevicesTest {
    private static final CaptureDevice.Screen SCREEN = new CaptureDevice.Screen("screen", "Screen", 0, 0, 64, 32, true);

    private static final CaptureDevice.Camera CAMERA = new CaptureDevice.Camera("camera", "Camera", List.of());

    @Test
    @DisplayName("the lookups by id reject a null id")
    void lookups() {
        assertThrows(NullPointerException.class, () -> VideoDevices.camera(null));
        assertThrows(NullPointerException.class, () -> VideoDevices.screen(null));
    }

    @Test
    @DisplayName("the openCapture verbs reject null arguments and a non-positive rate")
    void openCapture() {
        assertThrows(NullPointerException.class, () -> VideoDevices.openCapture((CaptureDevice.Camera) null));
        assertThrows(NullPointerException.class, () -> VideoDevices.openCapture(null, CaptureMode.of(640, 480, 30)));
        assertThrows(NullPointerException.class, () -> VideoDevices.openCapture(CAMERA, null));
        assertThrows(NullPointerException.class, () -> VideoDevices.openCapture(null, 30));
        assertThrows(IllegalArgumentException.class, () -> VideoDevices.openCapture(SCREEN, 0));
        assertThrows(NullPointerException.class, () -> VideoDevices.openCapture(null, new Rational(30, 1)));
        assertThrows(NullPointerException.class, () -> VideoDevices.openCapture(SCREEN, (Rational) null));
    }

    @Test
    @DisplayName("the default-options loopback rejects a null device")
    void loopback() {
        assertThrows(NullPointerException.class, () -> AudioDevices.openLoopback(null));
    }

    @Test
    @DisplayName("openVirtualCamera rejects null arguments and a size that is not positive and even")
    void openVirtualCamera() {
        var camera = new VirtualCamera("/dev/video99", "Virtual");
        var rate = new Rational(30, 1);
        assertThrows(NullPointerException.class, () -> VideoDevices.openVirtualCamera(null, 64, 48, rate));
        assertThrows(NullPointerException.class, () -> VideoDevices.openVirtualCamera(camera, 64, 48, null));
        assertThrows(IllegalArgumentException.class, () -> VideoDevices.openVirtualCamera(camera, 0, 48, rate));
        assertThrows(IllegalArgumentException.class, () -> VideoDevices.openVirtualCamera(camera, 64, -2, rate));
        assertThrows(IllegalArgumentException.class, () -> VideoDevices.openVirtualCamera(camera, 63, 48, rate));
        assertThrows(IllegalArgumentException.class, () -> VideoDevices.openVirtualCamera(camera, 64, 47, rate));
        assertThrows(NullPointerException.class, () -> new VirtualCamera(null, "Virtual"));
    }

    @Test
    @EnabledOnOs(value = OS.WINDOWS, disabledReason = "[platform:windows] the refusal of the Windows backend")
    @DisplayName("Windows lists no virtual camera and refuses to open one, naming MFCreateVirtualCamera")
    void windowsVirtualCamera() throws CaptureException {
        assertTrue(VideoDevices.virtualCameras().isEmpty());
        var failure = assertThrows(CaptureException.Unsupported.class, () -> VideoDevices.openVirtualCamera(
                new VirtualCamera("camera", "Camera"), 64, 48, new Rational(30, 1)));
        assertTrue(failure.getMessage().contains("MFCreateVirtualCamera"), failure.getMessage());
    }
}

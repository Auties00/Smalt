package com.github.auties00.smalt.capture.internal.macos;

import com.github.auties00.smalt.capture.CameraPosition;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Checks how the AVFoundation device type of a camera without a reported face becomes its position.
 */
@DisplayName("camera position on macOS")
class MacCamerasTest {
    @Test
    @DisplayName("external and Continuity device types are external; built-in and unknown types are unknown")
    void deviceTypes() {
        assertEquals(CameraPosition.EXTERNAL, MacCameras.position("AVCaptureDeviceTypeExternal"));
        assertEquals(CameraPosition.EXTERNAL, MacCameras.position("AVCaptureDeviceTypeExternalUnknown"));
        assertEquals(CameraPosition.EXTERNAL, MacCameras.position("AVCaptureDeviceTypeContinuityCamera"));
        assertEquals(CameraPosition.UNKNOWN, MacCameras.position("AVCaptureDeviceTypeBuiltInWideAngleCamera"));
        assertEquals(CameraPosition.UNKNOWN, MacCameras.position((String) null));
    }
}

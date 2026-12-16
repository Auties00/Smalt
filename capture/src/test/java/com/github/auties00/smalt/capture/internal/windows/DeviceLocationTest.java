package com.github.auties00.smalt.capture.internal.windows;

import com.github.auties00.smalt.capture.CameraPosition;
import com.github.auties00.smalt.capture.VideoDevices;
import com.github.auties00.smalt.capture.exception.CaptureException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks how the configuration manager's physical location becomes a camera position.
 */
@DisplayName("camera position on Windows")
class DeviceLocationTest {
    /**
     * Builds a {@code _PLD} revision 2 buffer with a panel.
     */
    private static byte[] pld(int panel, boolean userVisible) {
        var buffer = new byte[20];
        buffer[0] = 2;
        buffer[8] = (byte) (panel << 3 | (userVisible ? 1 : 0));
        return buffer;
    }

    @Test
    @DisplayName("the front and back panels of the ACPI location are the front and back positions")
    void panels() {
        assertEquals(CameraPosition.FRONT, DeviceLocation.position(pld(DeviceLocation.PANEL_FRONT, false)));
        assertEquals(CameraPosition.BACK, DeviceLocation.position(pld(DeviceLocation.PANEL_BACK, false)));
        for (var panel : new int[]{0, 1, 2, 3, 6, 7}) {
            assertEquals(CameraPosition.UNKNOWN, DeviceLocation.position(pld(panel, true)), "panel " + panel);
        }
        // the location of a USB port on the top of this machine's case, as Windows reports it
        var port = new byte[]{1, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 5, 0, 0, 0, 0, -1, -1, -1, -1};
        assertEquals(CameraPosition.UNKNOWN, DeviceLocation.position(port));
        assertEquals(CameraPosition.UNKNOWN, DeviceLocation.position(new byte[8]));
    }

    @Test
    @EnabledOnOs(value = OS.WINDOWS, disabledReason = "[platform:windows] the configuration manager exists only on Windows")
    @DisplayName("an interface that is no device is missing, every listed camera is present, and both resolve without failing")
    void live() throws CaptureException, InterruptedException {
        assertEquals(CameraPosition.UNKNOWN, DeviceLocation.of("\\\\?\\no#such#device#{e5323777-f976-4f5b-9b55-b94699c46e44}"));
        for (var camera : VideoDevices.cameras()) {
            assertNotNull(camera.position(), camera.name());
            assertEquals(DeviceLocation.of(camera.id()), camera.position(), camera.name());
            assertFalse(DeviceLocation.missing(camera.id()), camera.name());
        }
        for (var link : new String[]{"\\\\?\\no#such#camera", "\\\\?\\no#such#device#{e5323777-f976-4f5b-9b55-b94699c46e44}",
                "\\\\?\\usb#vid_046d&pid_ffff&mi_00#7&deadbeef&0&0000#{e5323777-f976-4f5b-9b55-b94699c46e44}\\global"}) {
            assertTrue(DeviceLocation.missing(link), link);
        }
    }
}

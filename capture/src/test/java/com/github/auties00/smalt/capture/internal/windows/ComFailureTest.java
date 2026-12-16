package com.github.auties00.smalt.capture.internal.windows;

import com.github.auties00.smalt.capture.exception.CaptureException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.util.OptionalInt;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledOnOs(value = OS.WINDOWS, disabledReason = "[platform:windows] COM exists only on Windows")
@DisplayName("failed COM calls")
class ComFailureTest {
    private static CaptureException failure(int result) {
        return Com.failure("IAudioClient::Start", "IAudioClient::Start failed", result);
    }

    @Test
    @DisplayName("a result that names a forbidden, busy or missing device becomes that failure")
    void identified() {
        assertInstanceOf(CaptureException.AccessDenied.class, failure(Com.E_ACCESSDENIED));
        for (var busy : new int[]{Wasapi.E_DEVICE_IN_USE, 0xC00D3704, 0xC00D3EA3, 0x80070020, 0x800700AA}) {
            assertInstanceOf(CaptureException.DeviceBusy.class, failure(busy));
        }
        for (var gone : new int[]{Wasapi.E_DEVICE_INVALIDATED, 0xC00D3EA2, 0x8007048F, 0x80070651}) {
            assertInstanceOf(CaptureException.DeviceUnavailable.class, failure(gone));
        }
        // a denied camera is forbidden when it is present, and unavailable when it is missing
        var present = CameraDevices.openFailure("\\\\?\\camera", Com.E_ACCESSDENIED, false);
        assertInstanceOf(CaptureException.AccessDenied.class, present);
        assertTrue(present.getMessage().contains("0x80070005"), present.getMessage());
        assertInstanceOf(CaptureException.DeviceUnavailable.class,
                CameraDevices.openFailure("\\\\?\\camera", Com.E_ACCESSDENIED, true));
        for (var missing : new int[]{0x80070002, 0x80070003}) {
            assertInstanceOf(CaptureException.DeviceUnavailable.class,
                    CameraDevices.openFailure("\\\\?\\camera", missing, false));
        }
    }

    @Test
    @DisplayName("any other result is a device failure with the call and the result")
    void other() {
        var failure = assertThrows(CaptureException.DeviceFailure.class, () -> Com.check(0x80004005, "IMFSample::Lock"));
        assertEquals("IMFSample::Lock", failure.operation());
        assertEquals(OptionalInt.of(0x80004005), failure.code());
        assertTrue(failure.getMessage().contains("0x80004005"), failure.getMessage());
        assertDoesNotThrow(() -> Com.check(1, "S_FALSE is a success"));
    }
}

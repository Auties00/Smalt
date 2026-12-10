package com.github.auties00.smalt.capture.internal;

import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.ScreenCaptureOptions;
import com.github.auties00.smalt.capture.VideoCaptureSession;
import com.github.auties00.smalt.capture.CaptureDevice;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks the behavior a backend and a session inherit when the platform has no window picker and never
 * asks the user to approve a share.
 */
@DisplayName("capture backend defaults")
class CaptureBackendDefaultsTest {
    @Test
    @DisplayName("a backend without a desktop window picker refuses a picked window capture")
    void pickedWindow() {
        var backend = new UnsupportedCaptureBackend("TestOS");
        var failure = assertThrows(CaptureException.Unsupported.class,
                () -> backend.openPickedWindow(ScreenCaptureOptions.defaults()));
        assertTrue(failure.getMessage().contains("window picker"), failure.getMessage());
    }

    @Test
    @DisplayName("a backend without HDR screen capture refuses it")
    void hdr() {
        var backend = new UnsupportedCaptureBackend("TestOS");
        var failure = assertThrows(CaptureException.Unsupported.class, () -> backend.openHdr(
                new CaptureDevice.Screen("s", "s", 0, 0, 2, 2, true), ScreenCaptureOptions.defaults()));
        assertTrue(failure.getMessage().contains("HDR"), failure.getMessage());
    }

    @Test
    @DisplayName("a session of a platform that never asks has no restore token and no sound")
    void restoreToken() {
        VideoCaptureSession session = new VideoCaptureSession() {
            @Override
            public CaptureDevice device() {
                return new CaptureDevice.Screen("s", "s", 0, 0, 2, 2, true);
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
            public void close() {
            }
        };
        assertEquals(Optional.empty(), session.restoreToken());
        assertEquals(Optional.empty(), session.audio());
    }
}

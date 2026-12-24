package com.github.auties00.smalt.capture.internal.windows;

import com.github.auties00.smalt.capture.CaptureDevice;
import com.github.auties00.smalt.capture.ScreenCaptureOptions;
import com.github.auties00.smalt.capture.VideoCaptureSession;
import com.github.auties00.smalt.capture.exception.CaptureException;

/** Opens the sessions of the fallbacks, which the public API takes only where the first choice does not work. */
public final class Grabbers {
    private Grabbers() {
        throw new AssertionError();
    }

    /** Captures a screen with GDI. */
    public static VideoCaptureSession gdi(CaptureDevice.Screen screen, ScreenCaptureOptions options)
            throws CaptureException, InterruptedException {
        return ScreenSession.open(screen, options, true);
    }

    /** Captures a window with {@code PrintWindow}. */
    public static VideoCaptureSession print(CaptureDevice.Window window, ScreenCaptureOptions options)
            throws CaptureException, InterruptedException {
        return ScreenSession.open(window, options, true);
    }

    /** {@return the API a session of a screen or window runs on} */
    public static String name(VideoCaptureSession session) {
        var screen = (ScreenSession) session;
        return screen.duplicating() ? "duplication" : screen.graphicsCapture() ? "graphics-capture" : "fallback";
    }
}

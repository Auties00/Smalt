package com.github.auties00.smalt.capture.internal.macos;

import com.github.auties00.smalt.capture.audio.AudioCaptureSession;

/** Hands the trace of a process tap to the live checks of the harness: its callbacks and why it was rebuilt. */
public final class TapTrace {
    private TapTrace() {
    }

    /** Has the taps opened from here on traced; only before the first one. */
    public static void on() {
        System.setProperty("smalt.capture.tap.trace", "true");
    }

    /** {@return the trace of a running session, empty for one that is no traced tap} */
    public static String of(AudioCaptureSession session) {
        return CoreAudioTap.trace(session);
    }
}

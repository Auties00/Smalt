package com.github.auties00.smalt.capture.internal.windows;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.capture.CaptureDevice;
import com.github.auties00.smalt.capture.ScreenCaptureOptions;
import com.github.auties00.smalt.capture.VideoCaptureSession;
import com.github.auties00.smalt.capture.audio.AudioCaptureSession;
import com.github.auties00.smalt.capture.internal.FrameExchange;
import com.github.auties00.smalt.capture.internal.convert.YuvCoefficients;
import com.github.auties00.smalt.image.YuvPicture;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Captures a monitor or a window at a fixed frame rate, as {@link ScreenCapture} describes, into 8-bit
 * 4:2:0 pictures converted from sRGB to BT.709 limited range ({@link YuvCoefficients#BT709_LIMITED}).
 */
final class ScreenSession implements VideoCaptureSession {
    /**
     * The monitor or window.
     */
    private final CaptureDevice device;

    /**
     * The capture.
     */
    private final ScreenCapture<YuvPicture, Frame> capture;

    private ScreenSession(CaptureDevice device, ScreenCapture<YuvPicture, Frame> capture) {
        this.device = device;
        this.capture = capture;
    }

    /**
     * Opens a monitor with desktop duplication, falling back to GDI.
     *
     * @param screen the monitor
     * @param options the capture options
     * @return the session
     * @throws MediaException.Io if the monitor does not exist or it or its sound cannot be captured
     * @throws MediaException.Unsupported if the captured area is smaller than 2x2 pixels, or the options
     * leave out windows or ask for sound the system cannot honor
     */
    static VideoCaptureSession open(CaptureDevice.Screen screen, ScreenCaptureOptions options) {
        return open(screen, options, false);
    }

    /**
     * Opens a monitor.
     *
     * @param screen the monitor
     * @param options the capture options; a frame rate above 1000 is served at 1000
     * @param gdi whether to use GDI without trying desktop duplication
     * @return the session
     * @throws MediaException.Io if the monitor does not exist or it or its sound cannot be captured
     * @throws MediaException.Unsupported if the captured area is smaller than 2x2 pixels, or the options
     * leave out windows or ask for sound the system cannot honor
     */
    static ScreenSession open(CaptureDevice.Screen screen, ScreenCaptureOptions options, boolean gdi) {
        Supplier<ScreenGrabber> primary = gdi || !Dxgi.available() ? null : () -> new DuplicationGrabber(screen.id(), false);
        return start(screen, MemorySegment.NULL, options, primary, () -> new GdiGrabber(screen.id(), null));
    }

    /**
     * Opens a window with Windows Graphics Capture, falling back to {@code PrintWindow}.
     *
     * @param window the window to capture, as listed
     * @param options the capture options; a frame rate above 1000 is served at 1000
     * @param print whether to use {@code PrintWindow} without trying Windows Graphics Capture
     * @return the session
     * @throws MediaException.Io if the window no longer exists or it or its sound cannot be captured
     * @throws MediaException.Unsupported if the captured area is smaller than 2x2 pixels, or the system
     * cannot capture the window's sound
     */
    static ScreenSession open(CaptureDevice.Window window, ScreenCaptureOptions options, boolean print) {
        var handle = TopWindows.handle(window.id());
        if (handle.equals(MemorySegment.NULL) || !TopWindows.exists(handle)) {
            throw new MediaException.Io("the window " + window.name() + " no longer exists",
                    new IOException("IsWindow(" + window.id() + ") is false"));
        }
        Supplier<ScreenGrabber> primary = print || !GraphicsCapture.linked() ? null : () -> new WgcGrabber(handle);
        return start(window, handle, options, primary, () -> new PrintWindowGrabber(handle));
    }

    /**
     * Starts the capture of a source.
     *
     * @param window the handle of a captured window, or {@link MemorySegment#NULL} for a monitor
     * @param primary opens the preferred grabber, or {@code null} to use the fallback only
     * @param fallback opens the fallback grabber
     */
    private static ScreenSession start(CaptureDevice device, MemorySegment window, ScreenCaptureOptions options,
                                       Supplier<ScreenGrabber> primary, Supplier<ScreenGrabber> fallback) {
        var color = YuvCoefficients.BT709_LIMITED.color();
        return new ScreenSession(device, ScreenCapture.start(device, window, options, primary, fallback,
                ScreenGrabber::grab, (width, height) -> new FrameExchange(width, height, color)));
    }

    @Override
    public CaptureDevice device() {
        return device;
    }

    @Override
    public int width() {
        return capture.width();
    }

    @Override
    public int height() {
        return capture.height();
    }

    @Override
    public Frame read() throws InterruptedException {
        return capture.take();
    }

    @Override
    public Optional<AudioCaptureSession> audio() {
        return capture.audio();
    }

    /**
     * Returns whether the session captures with desktop duplication.
     *
     * @return {@code true} for desktop duplication
     */
    boolean duplicating() {
        return capture.grabber() instanceof DuplicationGrabber;
    }

    /**
     * Returns whether the session captures with Windows Graphics Capture.
     *
     * @return {@code true} for Windows Graphics Capture
     */
    boolean graphicsCapture() {
        return capture.grabber() instanceof WgcGrabber;
    }

    @Override
    public void close() {
        capture.close();
    }
}

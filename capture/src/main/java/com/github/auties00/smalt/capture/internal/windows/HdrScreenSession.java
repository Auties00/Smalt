package com.github.auties00.smalt.capture.internal.windows;

import com.github.auties00.smalt.capture.CaptureDevice;
import com.github.auties00.smalt.capture.HdrCaptureSession;
import com.github.auties00.smalt.capture.ScreenCaptureOptions;
import com.github.auties00.smalt.capture.audio.AudioCaptureSession;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.CaptureTask;
import com.github.auties00.smalt.capture.internal.HdrFrameExchange;
import com.github.auties00.smalt.image.Yuv16Picture;

import java.lang.foreign.MemorySegment;
import java.util.Optional;

/**
 * Captures a monitor in high dynamic range at a fixed frame rate, as {@link ScreenCapture} describes, into
 * 10-bit BT.2100 PQ pictures converted by {@link HdrConverter}: desktop duplication in floating point,
 * falling back to GDI, whose 8-bit sRGB copy is converted the same way.
 */
final class HdrScreenSession implements HdrCaptureSession {
    /**
     * The monitor.
     */
    private final CaptureDevice.Screen device;

    /**
     * The capture.
     */
    private final ScreenCapture<Yuv16Picture, Frame> capture;

    private HdrScreenSession(CaptureDevice.Screen device, ScreenCapture<Yuv16Picture, Frame> capture) {
        this.device = device;
        this.capture = capture;
    }

    /**
     * Opens a monitor.
     *
     * @param screen the monitor
     * @param options the capture options; a frame rate above 1000 is served at 1000
     * @param gdi whether to use GDI without trying desktop duplication
     * @return the session
     * @throws CaptureException if the monitor does not exist or it or its sound cannot be captured
     * @throws CaptureException.Unsupported if the captured area is smaller than 2x2 pixels, or the options
     * leave out windows or ask for sound the system cannot honor
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    static HdrScreenSession open(CaptureDevice.Screen screen, ScreenCaptureOptions options, boolean gdi)
            throws CaptureException, InterruptedException {
        CaptureTask<ScreenGrabber, RuntimeException> primary = gdi || !Dxgi.available() ? null : () -> new DuplicationGrabber(screen.id(), true);
        return new HdrScreenSession(screen, ScreenCapture.start(screen, MemorySegment.NULL, options,
                primary, () -> new GdiGrabber(screen.id(), null), ScreenGrabber::grabHdr,
                (width, height) -> new HdrFrameExchange(width, height, 0, System.nanoTime())));
    }

    @Override
    public CaptureDevice.Screen device() {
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
    public Frame read() throws CaptureException, InterruptedException {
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

    @Override
    public void close() {
        capture.close();
    }
}

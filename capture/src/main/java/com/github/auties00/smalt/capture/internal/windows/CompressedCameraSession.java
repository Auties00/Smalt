package com.github.auties00.smalt.capture.internal.windows;

import com.github.auties00.smalt.capture.CameraControls;
import com.github.auties00.smalt.capture.CaptureDevice;
import com.github.auties00.smalt.capture.CaptureMode;
import com.github.auties00.smalt.capture.CompressedCaptureSession;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.track.Packet;

/**
 * Passes the compressed samples of a Media Foundation camera through undecoded.
 *
 * <p>The session owns a {@link CameraSession} opened by
 * {@link CameraSession#openCompressed(CaptureDevice.Camera, CaptureMode)}, whose capture thread
 * queues every sample; reads take the frames from that queue.
 */
final class CompressedCameraSession implements CompressedCaptureSession {
    /**
     * The capture session that fills the queue.
     */
    private final CameraSession session;

    /**
     * Wraps a capture session.
     *
     * @param session the session, opened for passed-through samples
     */
    CompressedCameraSession(CameraSession session) {
        this.session = session;
    }

    @Override
    public CaptureDevice.Camera device() {
        return session.device();
    }

    @Override
    public CaptureMode mode() {
        return session.mode();
    }

    @Override
    public CameraControls controls() {
        return session.controls();
    }

    @Override
    public Packet read() throws CaptureException, InterruptedException {
        return session.packets().take();
    }

    @Override
    public long dropped() {
        return session.packets().dropped();
    }

    @Override
    public void close() {
        session.close();
    }
}

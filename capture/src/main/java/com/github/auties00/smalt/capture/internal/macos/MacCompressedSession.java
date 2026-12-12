package com.github.auties00.smalt.capture.internal.macos;

import com.github.auties00.smalt.capture.CameraControls;
import com.github.auties00.smalt.capture.CaptureDevice;
import com.github.auties00.smalt.capture.CaptureMode;
import com.github.auties00.smalt.capture.CompressedCaptureSession;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.track.Packet;

/**
 * Passes the compressed samples of an AVFoundation camera through undecoded.
 *
 * <p>The session owns a {@link MacCameraSession} opened by
 * {@link MacCameraSession#openCompressed(ObjcBridge, CaptureDevice.Camera, CaptureMode)}, whose
 * delegate queues every sample; reads take the frames from that queue.
 */
final class MacCompressedSession implements CompressedCaptureSession {
    /**
     * The capture session that fills the queue.
     */
    private final MacCameraSession session;

    /**
     * Wraps a capture session.
     *
     * @param session the session, opened for passed-through samples
     */
    MacCompressedSession(MacCameraSession session) {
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
    public void close() throws CaptureException {
        session.packets().close();
        session.close();
    }
}

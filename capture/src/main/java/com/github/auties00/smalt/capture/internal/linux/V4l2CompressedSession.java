package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.CameraControls;
import com.github.auties00.smalt.capture.CaptureDevice;
import com.github.auties00.smalt.capture.CaptureMode;
import com.github.auties00.smalt.capture.CompressedCaptureSession;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.track.Packet;

/**
 * Passes the compressed frames of a Video4Linux2 camera through undecoded.
 *
 * <p>The session owns a {@link V4l2CameraSession} opened by
 * {@link V4l2CameraSession#openCompressed(CaptureDevice.Camera, CaptureMode)}, whose capture thread
 * queues every filled buffer; reads take the frames from that queue.
 */
final class V4l2CompressedSession implements CompressedCaptureSession {
    /**
     * The streaming session that fills the queue.
     */
    private final V4l2CameraSession session;

    /**
     * The mode the camera captures in.
     */
    private final CaptureMode mode;

    /**
     * Wraps a streaming session.
     *
     * @param session the session, opened for passed-through frames
     */
    V4l2CompressedSession(V4l2CameraSession session) {
        this.session = session;
        this.mode = session.mode();
    }

    @Override
    public CaptureDevice.Camera device() {
        return session.device();
    }

    @Override
    public CaptureMode mode() {
        return mode;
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

package com.github.auties00.smalt.capture;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.YuvPicture;

import java.io.IOException;

/**
 * Delivers the frames of an open camera and adjusts its settings.
 *
 * <p>The frames follow the contract of {@link VideoCaptureSession}; {@link #controls()} reads and adjusts
 * the camera's exposure, focus, zoom, white balance and the other {@link CameraControl}s while the session
 * is open.
 */
public interface CameraCaptureSession extends VideoCaptureSession {
    /**
     * {@inheritDoc}
     *
     * @return the camera
     */
    @Override
    CaptureDevice.Camera device();

    /**
     * Returns the settings of the camera.
     *
     * @return the controls, the same instance on every call; their capabilities are empty when the camera
     * or the platform offers no control
     */
    CameraControls controls();

    /**
     * Takes a photo: waits for the next frame and copies it into a picture the caller owns.
     *
     * <p>Unlike the picture of a {@link Frame}, the photo is not recycled by the session, so it stays valid
     * after later reads and after {@link #close()}. It has the session's size and color; see
     * {@link VideoDevices#capturePhoto(CaptureDevice.Camera)} for a photo at the camera's largest size.
     *
     * @implSpec The default implementation copies the picture of the next {@link #read()}.
     *
     * @return the photo
     * @throws InterruptedException if the calling thread is interrupted while waiting
     * @throws MediaException.Io if the camera fails, stops or the session is closed before a frame arrives
     */
    default YuvPicture capturePhoto() throws InterruptedException {
        var frame = read();
        if (frame == null) {
            var message = "the camera " + device().name() + " stopped before delivering a frame";
            throw new MediaException.Io(message, new IOException(message));
        }
        var picture = frame.picture();
        var builder = picture.toBuilder().luma(picture.y().clone(), picture.yStride());
        if (picture.u() != null) {
            builder.chroma(picture.u().clone(), picture.v().clone(), picture.uvStride());
        }
        if (picture.alpha() != null) {
            builder.alpha(picture.alpha().clone(), picture.alphaStride());
        }
        return builder.build();
    }
}

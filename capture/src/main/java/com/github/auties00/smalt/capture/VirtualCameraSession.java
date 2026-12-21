package com.github.auties00.smalt.capture;

import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.track.Rational;

/**
 * Supplies the pictures of an open {@link VirtualCamera}, which other applications receive as the frames of
 * a camera.
 *
 * <p>Each {@link #write(YuvPicture)} hands one 8-bit 4:2:0 picture of {@link #width()} by {@link #height()}
 * pixels to the device, which shows it until the next one. The caller paces the writes: the device
 * announces {@link #frameRate()} to its readers, and a picture written faster is shown in place of the one
 * before it. The samples are passed on as they are, without a conversion of matrix or range; readers
 * interpret them as the device's format describes (Video4Linux2's default color space on Linux, the
 * defaults of the sink's pixel format on macOS). A macOS sink that takes only {@code BGRA} gets them converted
 * to R'G'B' with the matrix and range of the picture's color description. A session is {@link AutoCloseable}
 * and is closed in a
 * {@code try}-with-resources block:
 * {@snippet :
 * var camera = VideoDevices.virtualCameras().getFirst();
 * try (var session = VideoDevices.openVirtualCamera(camera, 1280, 720, new Rational(30, 1))) {
 *     for (var picture : pictures) {
 *         session.write(picture);
 *         Thread.sleep(33);
 *     }
 * }
 * }
 *
 * <p>A session is written by one thread at a time; {@link #close()} may be called from any thread, also
 * while another thread is in {@link #write(YuvPicture)}, and the other methods are safe from any thread.
 *
 * @implSpec
 * Implementations must be safe for a {@link #close()} from any thread while another thread writes;
 * {@link #close()} must be idempotent and release the device so another session can open it.
 */
public interface VirtualCameraSession extends AutoCloseable {
    /**
     * Returns the device this session feeds.
     *
     * @return the device
     */
    VirtualCamera device();

    /**
     * Returns the width of the pictures the session accepts.
     *
     * @return the width in pixels, even
     */
    int width();

    /**
     * Returns the height of the pictures the session accepts.
     *
     * @return the height in pixels, even
     */
    int height();

    /**
     * Returns the frame rate the device announces to its readers.
     *
     * @return the frames per second
     */
    Rational frameRate();

    /**
     * Hands a picture to the device.
     *
     * <p>The picture is copied before this method returns, so the caller may reuse it. On macOS a picture written
     * while the sink still holds the pictures before it unread is dropped, and nothing reports the drop.
     *
     * @param picture the picture, 8-bit 4:2:0 of {@link #width()} by {@link #height()} pixels; an alpha
     * plane is ignored
     * @throws IllegalArgumentException if the picture's size or chroma format differs from the session's
     * @throws IllegalStateException if the session is closed
     * @throws CaptureException if the device fails or was removed
     */
    void write(YuvPicture picture) throws CaptureException;

    /**
     * Stops feeding the device and releases it; does nothing when the session is already closed.
     */
    @Override
    void close();
}

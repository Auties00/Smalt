package com.github.auties00.smalt.capture;

import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.track.Packet;

/**
 * Delivers the compressed frames of a camera undecoded: Motion-JPEG, H.264 or HEVC, as the camera sends
 * them.
 *
 * <p>Passing the camera's own bitstream through costs no decode and no re-encode, so a recorder or a
 * streamer can mux it as is. Frames are pulled with {@link #read()}, which blocks until the camera produces
 * the next one, and returns each as a {@link Packet} that the caller owns:
 * <ul>
 *   <li>{@link Packet#data()} holds one frame: a JPEG image for {@link CameraPixelFormat#MJPEG}, an access
 *   unit in the Annex B byte-stream format (start codes before each NAL unit) for {@link CameraPixelFormat#H264}
 *   and {@link CameraPixelFormat#HEVC}, with the parameter sets the camera repeats before its key frames;</li>
 *   <li>{@link Packet#pts()} and {@link Packet#dts()} are the capture time on the session's monotonic clock,
 *   in microseconds (a time base of {@link com.github.auties00.smalt.track.Rational#MICROSECONDS}), starting
 *   near zero when the session opens;</li>
 *   <li>{@link Packet#keyframe()} is set on every Motion-JPEG frame, on H.264 access units holding an IDR
 *   slice and on HEVC access units holding an IRAP picture;</li>
 *   <li>{@link Packet#trackId()} is {@code 0} and the duration is unknown.</li>
 * </ul>
 *
 * <p>Unlike a picture session, which skips to the newest frame, a compressed session queues the frames,
 * because the frames of an H.264 or HEVC stream depend on each other. When a reader falls so far behind that
 * the queue fills, the session drops the queued frames and every later frame up to the next key frame, so
 * the stream stays decodable from where it resumes.
 *
 * <p>{@link #read()} returns {@code null} once the session is closed or the camera stopped, and every later
 * call returns {@code null} too. A session is read by one thread at a time; {@link #close()} may be called
 * from any thread, also while another thread is blocked in {@link #read()}, and the other methods are safe
 * from any thread.
 */
public interface CompressedCaptureSession extends AutoCloseable {
    /**
     * Returns the camera this session captures.
     *
     * @return the camera
     */
    CaptureDevice.Camera device();

    /**
     * Returns the mode the camera captures in.
     *
     * @return the mode, whose {@link CaptureMode#format() format} is {@link CameraPixelFormat#MJPEG},
     * {@link CameraPixelFormat#H264} or {@link CameraPixelFormat#HEVC}
     */
    CaptureMode mode();

    /**
     * Returns the settings of the camera.
     *
     * @return the controls, the same instance on every call; their capabilities are empty when the camera
     * or the platform offers no control
     */
    CameraControls controls();

    /**
     * Returns the next compressed frame, blocking until the camera produces it.
     *
     * @return the frame, owned by the caller, or {@code null} once the session is closed or the camera
     * stopped
     * @throws CaptureException if the camera fails
     * @throws InterruptedException if the calling thread is interrupted while waiting
     */
    Packet read() throws CaptureException, InterruptedException;

    /**
     * Returns the number of frames the session dropped because the reader fell behind.
     *
     * @return the count since the session opened
     */
    long dropped();

    /**
     * Stops capturing and releases the camera; a {@link #read()} blocked in another thread returns
     * {@code null}. Closing a closed session does nothing.
     */
    @Override
    void close();
}

package com.github.auties00.smalt.capture.internal;

import com.github.auties00.smalt.capture.CameraCaptureSession;
import com.github.auties00.smalt.capture.CaptureDevice;
import com.github.auties00.smalt.capture.CaptureMode;
import com.github.auties00.smalt.capture.CompressedCaptureSession;
import com.github.auties00.smalt.capture.HdrCaptureSession;
import com.github.auties00.smalt.capture.ScreenCaptureOptions;
import com.github.auties00.smalt.capture.VideoCaptureSession;
import com.github.auties00.smalt.capture.VideoDeviceEvent;
import com.github.auties00.smalt.capture.VirtualCamera;
import com.github.auties00.smalt.capture.VirtualCameraSession;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.linux.LinuxCaptureBackend;
import com.github.auties00.smalt.capture.internal.macos.MacCaptureBackend;
import com.github.auties00.smalt.capture.internal.windows.WindowsCaptureBackend;
import com.github.auties00.smalt.track.Rational;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Implements camera and screen capture for one operating system through its native APIs, called
 * with the Foreign Function and Memory API.
 *
 * <p>Implementations must not load any library that is not part of the operating system, must
 * return empty lists rather than fail when the platform has no device of a kind, and must raise
 * {@link CaptureException} when a device cannot be opened or fails, and
 * {@link CaptureException.Unsupported} when a requested mode cannot be honored. The arguments are
 * checked by the public API before they reach a backend.
 */
public interface CaptureBackend {
    /**
     * Lists the cameras with their modes.
     *
     * @return the cameras, the default one first
     * @throws CaptureException if the platform's device enumeration fails
     * @throws InterruptedException if the thread is interrupted while it waits for the user to allow the cameras
     */
    List<CaptureDevice.Camera> cameras() throws CaptureException, InterruptedException;

    /**
     * Returns the system's default camera.
     *
     * @implSpec The default implementation returns the first of {@link #cameras()}.
     *
     * @return the camera, or empty when there is none
     * @throws CaptureException if the platform's device enumeration fails
     * @throws InterruptedException if the thread is interrupted while it waits for the user to allow the cameras
     */
    default Optional<CaptureDevice.Camera> defaultCamera() throws CaptureException, InterruptedException {
        return cameras().stream().findFirst();
    }

    /**
     * Returns the camera with an identifier.
     *
     * @implSpec The default implementation searches {@link #cameras()}.
     *
     * @param id the identifier, as {@link CaptureDevice#id()} returns it
     * @return the camera, or empty when no camera has that identifier
     * @throws CaptureException if the platform's device enumeration fails
     * @throws InterruptedException if the thread is interrupted while it waits for the user to allow the cameras
     */
    default Optional<CaptureDevice.Camera> camera(String id) throws CaptureException, InterruptedException {
        return cameras().stream().filter(camera -> camera.id().equals(id)).findFirst();
    }

    /**
     * Lists the identifiers of the cameras without reading their modes.
     *
     * @implSpec The default implementation maps {@link #cameras()}.
     *
     * @return the identifiers, the default camera's first
     * @throws CaptureException if the platform's device enumeration fails
     * @throws InterruptedException if the thread is interrupted while it waits for the user to allow the cameras
     */
    default List<String> cameraIds() throws CaptureException, InterruptedException {
        return cameras().stream().map(CaptureDevice.Camera::id).toList();
    }

    /**
     * Lists the screens.
     *
     * @return the screens, the primary one first
     * @throws CaptureException if the platform's display enumeration fails
     */
    List<CaptureDevice.Screen> screens() throws CaptureException;

    /**
     * Lists the top-level windows that can be captured.
     *
     * @implSpec The default implementation returns an empty list.
     *
     * @return the windows, front to back where the platform knows the order
     * @throws CaptureException if the platform's window enumeration fails
     * @throws InterruptedException if the thread is interrupted while it waits for the system to list the windows
     */
    default List<CaptureDevice.Window> windows() throws CaptureException.DeviceFailure, CaptureException,
            InterruptedException {
        return List.of();
    }

    /**
     * Returns the window with an identifier.
     *
     * @implSpec The default implementation searches {@link #windows()}.
     *
     * @param id the identifier, as {@link CaptureDevice#id()} returns it
     * @return the window, or empty when no window has that identifier
     * @throws CaptureException if the platform's window enumeration fails
     * @throws InterruptedException if the thread is interrupted while it waits for the system to list the windows
     */
    default Optional<CaptureDevice.Window> window(String id) throws CaptureException.DeviceFailure, CaptureException,
            InterruptedException {
        return windows().stream().filter(window -> window.id().equals(id)).findFirst();
    }

    /**
     * Starts watching the cameras and screens for changes.
     *
     * @implSpec The default implementation polls: it lists the screens every second and the cameras
     * every five seconds.
     *
     * @param sink receives the events, on a thread of the watch
     * @return what stops the watch
     * @throws CaptureException if the watch cannot be started
     * @throws InterruptedException if the thread is interrupted while it waits for the first listing of the cameras
     */
    default AutoCloseable watch(Consumer<VideoDeviceEvent> sink) throws InterruptedException {
        return new VideoDeviceWatch(this::cameraIds, this::screens, sink, Duration.ofSeconds(1), 5);
    }

    /**
     * Opens a camera.
     *
     * @param mode the requested mode, or {@code null} for the camera's default
     * @return the session
     * @throws CaptureException if the camera cannot be opened
     * @throws CaptureException.Unsupported if the camera cannot capture in {@code mode}
     * @throws InterruptedException if the thread is interrupted while it waits for the camera or the user
     */
    CameraCaptureSession open(CaptureDevice.Camera camera, CaptureMode mode) throws CaptureException,
            CaptureException.Unsupported, InterruptedException;

    /**
     * Opens a camera in a compressed mode whose frames are delivered undecoded.
     *
     * @param mode the requested mode, whose format is Motion-JPEG, H.264 or HEVC
     * @return the session
     * @throws CaptureException if the camera cannot be opened
     * @throws CaptureException.Unsupported if the camera cannot capture in {@code mode}
     * @throws InterruptedException if the thread is interrupted while it waits for the camera or the user
     */
    CompressedCaptureSession openCompressed(CaptureDevice.Camera camera, CaptureMode mode) throws CaptureException,
            CaptureException.Unsupported, InterruptedException;

    /**
     * Opens a screen.
     *
     * @param options the frame rate, region and pointer settings; a region was checked to overlap the
     * screen's listed size
     * @return the session
     * @throws CaptureException if the screen cannot be captured
     * @throws CaptureException.Unsupported if screen capture is unavailable, as in a pure Wayland session
     * @throws InterruptedException if the thread is interrupted while it waits for the screen or the user
     */
    VideoCaptureSession open(CaptureDevice.Screen screen, ScreenCaptureOptions options)
            throws CaptureException.Unsupported, CaptureException, InterruptedException;

    /**
     * Opens a screen in high dynamic range.
     *
     * @implSpec The default implementation throws {@link CaptureException.Unsupported}.
     *
     * @param options the frame rate, region, output size, pointer, window and sound settings; a region was
     * checked to overlap the screen's listed size
     * @return the session
     * @throws CaptureException if the screen cannot be captured
     * @throws CaptureException.Unsupported if HDR screen capture is unavailable
     * @throws InterruptedException if the thread is interrupted while it waits for the screen or the user
     */
    default HdrCaptureSession openHdr(CaptureDevice.Screen screen, ScreenCaptureOptions options)
            throws CaptureException.Unsupported, CaptureException, InterruptedException {
        throw new CaptureException.Unsupported("HDR screen capture", "HDR screen capture is not available on "
                + Platform.osName());
    }

    /**
     * Opens a window.
     *
     * @implSpec The default implementation throws {@link CaptureException.Unsupported}.
     *
     * @param options the frame rate, region and pointer settings; a region was checked to overlap the
     * window's listed size
     * @return the session
     * @throws CaptureException if the window no longer exists or cannot be captured
     * @throws CaptureException.Unsupported if window capture is unavailable
     * @throws InterruptedException if the thread is interrupted while it waits for the window
     */
    default VideoCaptureSession open(CaptureDevice.Window window, ScreenCaptureOptions options)
            throws CaptureException.Unsupported, CaptureException, InterruptedException {
        throw new CaptureException.Unsupported("window capture", "window capture is not available on " + Platform.osName());
    }

    /**
     * Asks the user to pick a window in the desktop's dialog and captures it.
     *
     * @implSpec The default implementation throws {@link CaptureException.Unsupported}.
     *
     * @param options the frame rate, region, pointer and persistence settings
     * @return the session
     * @throws CaptureException if the user dismisses the dialog or the share fails
     * @throws CaptureException.Unsupported if the platform has no window picker
     * @throws InterruptedException if the thread is interrupted while it waits for the user to pick a window
     */
    default VideoCaptureSession openPickedWindow(ScreenCaptureOptions options) throws CaptureException.Unsupported,
            CaptureException, InterruptedException {
        throw new CaptureException.Unsupported("picked window capture",
                "no desktop window picker is available on "
                + Platform.osName());
    }

    /**
     * Lists the virtual cameras this process can feed.
     *
     * @implSpec The default implementation returns an empty list.
     *
     * @return the virtual cameras, in the platform's order
     * @throws CaptureException if the platform's device enumeration fails
     */
    default List<VirtualCamera> virtualCameras() throws CaptureException.DeviceFailure, CaptureException {
        return List.of();
    }

    /**
     * Opens a virtual camera to feed it pictures.
     *
     * @implSpec The default implementation throws {@link CaptureException.Unsupported}.
     *
     * @param camera the virtual camera
     * @param width the picture width, positive and even
     * @param height the picture height, positive and even
     * @param frameRate the frame rate announced to the readers
     * @return the session
     * @throws CaptureException if the device cannot be opened
     * @throws CaptureException.Unsupported if the platform has no virtual camera, or the device does not take
     * pictures of that size
     */
    default VirtualCameraSession openVirtualCamera(VirtualCamera camera, int width, int height, Rational frameRate)
            throws CaptureException.Unsupported, CaptureException {
        throw new CaptureException.Unsupported("virtual camera", "virtual cameras are not available on "
                + Platform.osName());
    }

    /**
     * Returns the backend of the running operating system, created on first use.
     *
     * @return the backend; one that finds no device and opens none on an unsupported platform
     */
    static CaptureBackend current() {
        return Holder.INSTANCE;
    }

    /**
     * Holds the backend of the running operating system.
     */
    final class Holder {
        private static final CaptureBackend INSTANCE = switch (Platform.current()) {
            case WINDOWS -> new WindowsCaptureBackend();
            case MACOS -> new MacCaptureBackend();
            case LINUX -> new LinuxCaptureBackend();
            case UNSUPPORTED -> new UnsupportedCaptureBackend(Platform.osName());
        };

        private Holder() {
            throw new AssertionError();
        }
    }
}

package com.github.auties00.smalt.capture;

import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.CaptureBackend;
import com.github.auties00.smalt.capture.internal.VideoEventHub;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.internal.check.Checks;
import com.github.auties00.smalt.track.Rational;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Lists and opens the cameras, screens and windows of the running computer, and reports cameras and
 * screens as they come and go.
 *
 * <p>Video capture talks to the operating system's own APIs through the Foreign Function and Memory API
 * and loads no bundled native library: Media Foundation, DXGI desktop duplication and Windows Graphics
 * Capture on Windows, AVFoundation, ScreenCaptureKit and CoreGraphics on macOS, Video4Linux2, PipeWire
 * (for the cameras of {@code libcamera}, and every camera in a Flatpak or Snap sandbox, through the
 * {@code xdg-desktop-portal} camera portal there), X11 (with the Composite and XFixes extensions) and, in
 * a Wayland session, the {@code xdg-desktop-portal} screen cast portal with PipeWire on Linux. On a
 * platform without a backend the lists are
 * empty and opening a device raises {@link CaptureException.Unsupported}. {@link #virtualCameras()} lists the
 * virtual cameras this process can feed ({@code v4l2loopback} on Linux, camera extension sinks on macOS).
 * This class is thread-safe.
 *
 * <p>The {@link CaptureException} of a camera, screen or window that cannot be opened tells the reasons a
 * caller can act on apart: it is gone ({@link CaptureException.DeviceUnavailable}), another application holds
 * it ({@link CaptureException.DeviceBusy}), the system or the user refused access, also by dismissing the
 * dialog that asks ({@link CaptureException.AccessDenied}), or the request cannot be served
 * ({@link CaptureException.Unsupported}); anything else is a {@link CaptureException.DeviceFailure}. A session
 * never continues on another camera, screen or window than the one it was opened on, so it ends when that goes away.
 *
 * <p>Listing the cameras asks every camera for its modes, which on Windows activates each camera's media
 * source; {@link #defaultCamera()} and {@link #camera(String)} ask only the camera they return.
 * Microphones and speakers are listed and opened the same way by
 * {@link com.github.auties00.smalt.capture.audio.AudioDevices AudioDevices}. A camera has a system
 * default, as an audio device does; a screen has none, and the first screen listed is the primary one
 * ({@link CaptureDevice.Screen#primary()}).
 */
public final class VideoDevices {
    private VideoDevices() {
        throw new AssertionError();
    }

    /**
     * Lists the cameras with their modes.
     *
     * <p>On Linux the Video4Linux2 cameras come first, then the PipeWire cameras Video4Linux2 does not
     * reach, such as those of {@code libcamera}; their identifiers start with {@code pipewire:}. In a
     * Flatpak or Snap sandbox the PipeWire cameras are those the camera portal shares, and the first
     * listing may ask the user to allow the camera.
     *
     * @return the cameras, the system's default one first; empty when there is none
     * @throws CaptureException if the platform's device enumeration fails
     * @throws InterruptedException if the thread is interrupted while it waits for the user to allow the cameras
     */
    public static List<CaptureDevice.Camera> cameras() throws CaptureException, InterruptedException {
        return CaptureBackend.current().cameras();
    }

    /**
     * Lists the screens.
     *
     * @return the screens, the primary one first; empty when capture is unavailable
     * @throws CaptureException if the platform's display enumeration fails
     */
    public static List<CaptureDevice.Screen> screens() throws CaptureException {
        return CaptureBackend.current().screens();
    }

    /**
     * Returns the system's default camera.
     *
     * @return the camera, or empty when there is none
     * @throws CaptureException if the platform's device enumeration fails
     * @throws InterruptedException if the thread is interrupted while it waits for the user to allow the cameras
     */
    public static Optional<CaptureDevice.Camera> defaultCamera() throws CaptureException, InterruptedException {
        return CaptureBackend.current().defaultCamera();
    }

    /**
     * Returns the primary screen.
     *
     * @return the screen, or empty when capture is unavailable
     * @throws CaptureException if the platform's display enumeration fails
     */
    public static Optional<CaptureDevice.Screen> primaryScreen() throws CaptureException {
        return screens().stream().findFirst();
    }

    /**
     * Returns the camera with an identifier.
     *
     * @param id the identifier, as returned by {@link CaptureDevice#id()}
     * @return the camera, or empty when no camera has that identifier
     * @throws CaptureException if the platform's device enumeration fails
     * @throws InterruptedException if the thread is interrupted while it waits for the user to allow the cameras
     */
    public static Optional<CaptureDevice.Camera> camera(String id) throws CaptureException, InterruptedException {
        Objects.requireNonNull(id, "id");
        return CaptureBackend.current().camera(id);
    }

    /**
     * Returns the screen with an identifier.
     *
     * @param id the identifier, as returned by {@link CaptureDevice#id()}
     * @return the screen, or empty when no screen has that identifier
     * @throws CaptureException if the platform's display enumeration fails
     */
    public static Optional<CaptureDevice.Screen> screen(String id) throws CaptureException {
        Objects.requireNonNull(id, "id");
        return screens().stream().filter(screen -> screen.id().equals(id)).findFirst();
    }

    /**
     * Lists the top-level windows of the applications that can be captured.
     *
     * <p>The list holds the visible windows that have a size, front to back where the platform knows
     * the order; it leaves out the desktop itself and minimized windows, and on Windows the windows that
     * have no title, are cloaked (on another virtual desktop), are tool windows or belong to another window
     * without asking for a taskbar button. On Linux it needs an X11 display; without one it is empty. The
     * native windows of a Wayland session cannot be listed: the compositor shares one only after the user
     * picks it, through {@link #openPickedWindowCapture(ScreenCaptureOptions)}.
     *
     * @return the windows; empty when window capture is unavailable
     * @throws CaptureException if the platform's window enumeration fails
     * @throws InterruptedException if the thread is interrupted while it waits for the system to list the windows
     */
    public static List<CaptureDevice.Window> windows() throws CaptureException, InterruptedException {
        return CaptureBackend.current().windows();
    }

    /**
     * Returns the window with an identifier.
     *
     * @param id the identifier, as returned by {@link CaptureDevice#id()}
     * @return the window as it is now, or empty when no window has that identifier
     * @throws CaptureException if the platform's window enumeration fails
     * @throws InterruptedException if the thread is interrupted while it waits for the system to list the windows
     */
    public static Optional<CaptureDevice.Window> window(String id) throws CaptureException, InterruptedException {
        Objects.requireNonNull(id, "id");
        return CaptureBackend.current().window(id);
    }

    /**
     * Registers a listener of camera and screen changes.
     *
     * <p>The watch starts with the first listener and stops when the last one is removed; events report
     * only the changes after the watch started. Adding a listener twice delivers each event to it twice.
     *
     * @implNote This implementation reacts to the operating system's device notifications where it
     * subscribes to them (the device interface notifications of Windows, the {@code /dev} directory on
     * Linux) and lists the devices again at a fixed interval besides, which also catches the changes of
     * screen arrangement no notification reports.
     *
     * @param listener the listener, called on the dispatch thread
     * @throws CaptureException if the watch cannot be started
     * @throws InterruptedException if the thread is interrupted while it waits for the first listing of the cameras
     */
    public static void addListener(VideoDeviceListener listener) throws CaptureException, InterruptedException {
        VideoEventHub.instance().add(Objects.requireNonNull(listener, "listener"));
    }

    /**
     * Unregisters a listener of camera and screen changes; an unknown listener is ignored.
     *
     * @param listener the listener to remove
     */
    public static void removeListener(VideoDeviceListener listener) {
        VideoEventHub.instance().remove(Objects.requireNonNull(listener, "listener"));
    }

    /**
     * Opens a camera in its default mode.
     *
     * @param camera the camera to open
     * @return the session, which the caller closes
     * @throws CaptureException if the camera cannot be opened
     * @throws CaptureException.Unsupported if capture is unavailable on this platform
     * @throws InterruptedException if the thread is interrupted while it waits for the camera or the user
     */
    public static CameraCaptureSession openCapture(CaptureDevice.Camera camera)
            throws CaptureException, InterruptedException {
        return CaptureBackend.current().open(Objects.requireNonNull(camera, "camera"), null);
    }

    /**
     * Opens a camera in a mode.
     *
     * <p>A mode whose {@link CaptureMode#format() format} is {@code null} lets the session choose the pixel
     * format at the mode's size and rate; a format picks that family of the camera's pixel formats. Every
     * family except {@link CameraPixelFormat#H264} and {@link CameraPixelFormat#HEVC} is converted to
     * 4:2:0 pictures; those two are delivered undecoded by
     * {@link #openCompressedCapture(CaptureDevice.Camera, CaptureMode)}.
     *
     * @param camera the camera to open
     * @param mode the mode, normally one of {@link CaptureDevice.Camera#modes()}
     * @return the session, which the caller closes
     * @throws CaptureException if the camera cannot be opened
     * @throws CaptureException.Unsupported if capture is unavailable on this platform, the camera cannot
     * capture in {@code mode}, or the mode's format is {@link CameraPixelFormat#H264} or
     * {@link CameraPixelFormat#HEVC}
     * @throws InterruptedException if the thread is interrupted while it waits for the camera or the user
     */
    public static CameraCaptureSession openCapture(CaptureDevice.Camera camera, CaptureMode mode)
            throws CaptureException, InterruptedException {
        Objects.requireNonNull(camera, "camera");
        Objects.requireNonNull(mode, "mode");
        if (mode.format() != null && !mode.format().decodable()) {
            throw new CaptureException.Unsupported("camera pixel format", "a picture session cannot decode "
                    + mode.format() + "; open it with openCompressedCapture to receive the stream undecoded");
        }
        return CaptureBackend.current().open(camera, mode);
    }

    /**
     * Opens a camera in a compressed mode and delivers its frames undecoded.
     *
     * <p>The camera sends Motion-JPEG, H.264 or HEVC as its {@code mode} names, and the session hands each
     * frame on as it arrives, without decoding it (see {@link CompressedCaptureSession}).
     *
     * @param camera the camera to open
     * @param mode the mode, normally one of {@link CaptureDevice.Camera#modes()} whose format is
     * {@linkplain CameraPixelFormat#compressed() compressed}
     * @return the session, which the caller closes
     * @throws IllegalArgumentException if the mode's format is {@code null} or not compressed
     * @throws CaptureException if the camera cannot be opened
     * @throws CaptureException.Unsupported if capture is unavailable on this platform or the camera cannot
     * capture in {@code mode}
     * @throws InterruptedException if the thread is interrupted while it waits for the camera or the user
     */
    public static CompressedCaptureSession openCompressedCapture(CaptureDevice.Camera camera, CaptureMode mode)
            throws CaptureException, InterruptedException {
        Objects.requireNonNull(camera, "camera");
        Objects.requireNonNull(mode, "mode");
        if (mode.format() == null || !mode.format().compressed()) {
            throw new IllegalArgumentException("a compressed capture needs an MJPEG, H264 or HEVC mode, not " + mode);
        }
        return CaptureBackend.current().openCompressed(camera, mode);
    }

    /**
     * Takes a photo with a camera at the largest size it captures.
     *
     * <p>The camera is opened in the listed mode of the largest area whose pixel format a picture session
     * decodes (the default mode when the camera lists none), the first frame is copied into a picture the
     * caller owns, and the camera is closed again. The photo is a frame of the camera's video stream: none
     * of the operating systems' still-image pipelines is used, so a camera whose stills exceed its largest
     * video mode yields the video size.
     *
     * @param camera the camera to take the photo with
     * @return the photo, a planar 4:2:0 picture owned by the caller
     * @throws CaptureException if the camera cannot be opened or stops before delivering a frame
     * @throws CaptureException.Unsupported if capture is unavailable on this platform
     * @throws InterruptedException if the calling thread is interrupted while waiting for the frame
     */
    public static YuvPicture capturePhoto(CaptureDevice.Camera camera) throws CaptureException, InterruptedException {
        Objects.requireNonNull(camera, "camera");
        var mode = camera.modes().stream()
                .filter(candidate -> candidate.format() == null || candidate.format().decodable())
                .max(Comparator.comparingLong((CaptureMode candidate) -> (long) candidate.width() * candidate.height()))
                .orElse(null);
        try (var session = CaptureBackend.current().open(camera, mode)) {
            return session.capturePhoto();
        }
    }

    /**
     * Opens a screen at an integer frame rate, capturing the whole screen with the pointer drawn.
     *
     * @param screen the screen to capture
     * @param fps the frames per second to capture at, positive
     * @return the session, which the caller closes
     * @throws IllegalArgumentException if {@code fps} is not positive
     * @throws CaptureException if the screen cannot be captured
     * @throws CaptureException.Unsupported if capture is unavailable on this platform
     * @throws InterruptedException if the thread is interrupted while it waits for the screen or the user
     */
    public static VideoCaptureSession openCapture(CaptureDevice.Screen screen, int fps)
            throws CaptureException, InterruptedException {
        Objects.requireNonNull(screen, "screen");
        Checks.positive("frame rate", fps);
        return CaptureBackend.current().open(screen, ScreenCaptureOptions.builder().frameRate(fps).build());
    }

    /**
     * Opens a screen at a fractional frame rate, such as {@code 30000/1001} for 29.97 frames per second,
     * capturing the whole screen with the pointer drawn.
     *
     * <p>An integer rate {@code n/1} captures exactly as {@link #openCapture(CaptureDevice.Screen, int)} with
     * {@code n}.
     *
     * @param screen the screen to capture
     * @param frameRate the frames per second to capture at
     * @return the session, which the caller closes
     * @throws CaptureException if the screen cannot be captured
     * @throws CaptureException.Unsupported if capture is unavailable on this platform
     * @throws InterruptedException if the thread is interrupted while it waits for the screen or the user
     */
    public static VideoCaptureSession openCapture(CaptureDevice.Screen screen, Rational frameRate)
            throws CaptureException, InterruptedException {
        Objects.requireNonNull(screen, "screen");
        Objects.requireNonNull(frameRate, "frameRate");
        return CaptureBackend.current().open(screen, ScreenCaptureOptions.builder().frameRate(frameRate).build());
    }

    /**
     * Opens a screen with a set of options: a frame rate, a region, an output size, whether the pointer is
     * drawn, the windows left out and whether the sound is captured.
     *
     * <p>The pictures have the size of the captured area (the screen, or the part of the region that lies
     * on it, cropped to even dimensions), or the {@linkplain ScreenCaptureOptions#outputSize() output size}
     * the area is scaled to. With {@linkplain ScreenCaptureOptions#capturesAudio() sound}, the session's
     * {@link VideoCaptureSession#audio()} records what the system plays.
     *
     * <p>In a Wayland session the screen cast portal decides what is captured: the desktop may ask the
     * user which monitor to share, and the session captures the monitor chosen there, at its size. The
     * options can ask the desktop to {@linkplain ScreenCaptureOptions#persistence() remember} the choice
     * and pass the {@linkplain ScreenCaptureOptions#restoreToken() restore token} of an earlier session,
     * which shares the same monitor again without asking.
     *
     * @param screen the screen to capture
     * @param options the frame rate, region, output size, pointer, window, sound and persistence settings
     * @return the session, which the caller closes
     * @throws IllegalArgumentException if the region of {@code options} lies outside the screen
     * @throws CaptureException if the screen or its sound cannot be captured, or the user declines to share
     * it
     * @throws CaptureException.Unsupported if capture is unavailable on this platform, the captured area
     * is smaller than 2x2 pixels, or the platform cannot leave out the windows or capture the sound as the
     * options ask
     * @throws InterruptedException if the thread is interrupted while it waits for the screen or the user
     */
    public static VideoCaptureSession openCapture(CaptureDevice.Screen screen, ScreenCaptureOptions options)
            throws CaptureException, InterruptedException {
        Objects.requireNonNull(screen, "screen");
        Objects.requireNonNull(options, "options");
        checkRegion(options, screen.width(), screen.height(), "the screen " + screen.name());
        return CaptureBackend.current().open(screen, options);
    }

    /**
     * Opens a screen in high dynamic range: 10-bit BT.2100 PQ pictures that keep the highlights of an HDR
     * desktop; see {@link HdrCaptureSession} for the format and the systems that offer it.
     *
     * <p>The options apply as they do to {@link #openCapture(CaptureDevice.Screen, ScreenCaptureOptions)}:
     * frame rate, region, output size, pointer, left-out windows and sound. The restore settings of a
     * Wayland share do not apply, since Linux has no HDR capture.
     *
     * @param screen the screen to capture
     * @param options the frame rate, region, output size, pointer, window and sound settings
     * @return the session, which the caller closes
     * @throws IllegalArgumentException if the region of {@code options} lies outside the screen
     * @throws CaptureException if the screen or its sound cannot be captured
     * @throws CaptureException.Unsupported if the platform has no HDR screen capture (Linux, Windows before
     * 10 1703, macOS before 15), the captured area is smaller than 2x2 pixels, or the platform cannot leave
     * out the windows or capture the sound as the options ask
     * @throws InterruptedException if the thread is interrupted while it waits for the screen or the user
     */
    public static HdrCaptureSession openHdrCapture(CaptureDevice.Screen screen, ScreenCaptureOptions options)
            throws CaptureException, InterruptedException {
        Objects.requireNonNull(screen, "screen");
        Objects.requireNonNull(options, "options");
        checkRegion(options, screen.width(), screen.height(), "the screen " + screen.name());
        return CaptureBackend.current().openHdr(screen, options);
    }

    /**
     * Opens a window with a set of options: a frame rate, a region of the window, an output size, whether
     * the pointer is drawn and whether the sound of the window's application is captured.
     *
     * <p>The session captures the window's own image, also while other windows cover it where the platform
     * allows it (Windows Graphics Capture, ScreenCaptureKit, the X11 Composite extension); the platform
     * decides whether the frame and title bar are part of that image. The pictures keep the size of the
     * captured area when the session opened, cropped to even dimensions, or the
     * {@linkplain ScreenCaptureOptions#outputSize() output size}; a window resized later is rescaled to it.
     * When the window is closed, {@link VideoCaptureSession#read()} returns {@code null}. With
     * {@linkplain ScreenCaptureOptions#capturesAudio() sound}, the session's
     * {@link VideoCaptureSession#audio()} records the sound of the application that owns the window.
     *
     * @param window the window to capture
     * @param options the frame rate, region, output size, pointer and sound settings
     * @return the session, which the caller closes
     * @throws IllegalArgumentException if the region of {@code options} lies outside the window's listed
     * size
     * @throws CaptureException if the window no longer exists, or it or its sound cannot be captured
     * @throws CaptureException.Unsupported if window capture is unavailable on this platform, the captured
     * area is smaller than 2x2 pixels, or the platform cannot capture the window's sound
     * @throws InterruptedException if the thread is interrupted while it waits for the window
     */
    public static VideoCaptureSession openCapture(CaptureDevice.Window window, ScreenCaptureOptions options)
            throws CaptureException, InterruptedException {
        Objects.requireNonNull(window, "window");
        Objects.requireNonNull(options, "options");
        checkRegion(options, window.width(), window.height(), "the window " + window.name());
        return CaptureBackend.current().open(window, options);
    }

    /**
     * Asks the user to pick a window in the desktop's own dialog and captures it.
     *
     * <p>This is how a Wayland session shares a window: its compositor lists no windows to its clients, so
     * the {@code xdg-desktop-portal} screen cast portal shows a dialog where the user picks the window to
     * share, and the session captures it through PipeWire. The dialog is skipped when the options carry the
     * {@linkplain ScreenCaptureOptions#restoreToken() restore token} of an earlier share the desktop still
     * remembers; a share {@linkplain ScreenCaptureOptions#persistence() remembered} by these options gives
     * the session a {@linkplain VideoCaptureSession#restoreToken() token} of its own. This call blocks until
     * the user picks a window or dismisses the dialog.
     *
     * <p>The session's {@link VideoCaptureSession#device() device} is a {@link CaptureDevice.Window} whose
     * identifier names the shared PipeWire node and whose size is the window's when the share started; the
     * portal does not tell the title or the application, which are empty. The pictures keep that size, or
     * the size of the part of the options' region that lies on the window; a window resized later is
     * rescaled to it. When the window is closed or the user stops the share,
     * {@link VideoCaptureSession#read()} returns {@code null}.
     *
     * @param options the frame rate, region, pointer and persistence settings
     * @return the session, which the caller closes
     * @throws CaptureException if the user dismisses the dialog or the share fails
     * @throws CaptureException.Unsupported if no screen cast portal that shares windows answers on the session
     * bus, which is the case outside Linux, PipeWire is not installed, or the captured area of the picked
     * window is smaller than 2x2 pixels (as when the region of {@code options} lies outside it)
     * @throws InterruptedException if the thread is interrupted while it waits for the user to pick a window
     */
    public static VideoCaptureSession openPickedWindowCapture(ScreenCaptureOptions options)
            throws CaptureException, InterruptedException {
        Objects.requireNonNull(options, "options");
        return CaptureBackend.current().openPickedWindow(options);
    }

    /**
     * Lists the virtual cameras this process can feed with pictures, which other applications then open
     * as cameras.
     *
     * <p>The devices belong to the operating system or to a driver or extension installed on it; this
     * library creates none:
     * <ul>
     * <li>On Linux, the output nodes of the {@code v4l2loopback} kernel module that no other process feeds
     * (with its {@code exclusive_caps} option, a node becomes a camera, and is no longer listed here, once a
     * producer has written its first picture).</li>
     * <li>On macOS 12.3 and later, the devices of the Core Media I/O camera extensions that offer a sink
     * stream, such as the virtual camera of OBS Studio once it is installed.</li>
     * <li>Windows has none: its only virtual camera API, {@code MFCreateVirtualCamera}, runs a media source
     * that must be a COM library the Frame Server service loads, and this library bundles no native
     * library.</li>
     * </ul>
     *
     * @return the virtual cameras; empty when there is none or the platform has none
     * @throws CaptureException if the platform's device enumeration fails
     */
    public static List<VirtualCamera> virtualCameras() throws CaptureException {
        return CaptureBackend.current().virtualCameras();
    }

    /**
     * Opens a virtual camera to feed it pictures of a size at a frame rate.
     *
     * <p>On Linux the node is set to planar 4:2:0 ({@code YU12}) of the size and announces the rate; the
     * readers that open it as a camera receive each picture unchanged. On macOS the sink's format of the
     * size is chosen among those the extension offers, of the planar or semi-planar 4:2:0 or packed 4:2:2
     * formats Core Video names {@code y420}, {@code 420v}, {@code 420f}, {@code 2vuy} or {@code yuvs}, and
     * each picture is sent as an IOSurface-backed sample buffer stamped with the host clock.
     *
     * @param camera the virtual camera, one of {@link #virtualCameras()}
     * @param width the width of the pictures, positive and even
     * @param height the height of the pictures, positive and even
     * @param frameRate the frames per second the device announces to its readers
     * @return the session, which the caller closes
     * @throws IllegalArgumentException if a dimension is not positive or odd
     * @throws CaptureException if the device cannot be opened, is no longer present, or another process
     * feeds it
     * @throws CaptureException.Unsupported if the platform has no virtual camera, or the device does not take
     * pictures of that size in a format listed above
     */
    public static VirtualCameraSession openVirtualCamera(VirtualCamera camera, int width, int height,
                                                         Rational frameRate) throws CaptureException {
        Objects.requireNonNull(camera, "camera");
        Objects.requireNonNull(frameRate, "frameRate");
        Checks.positive("width", width);
        Checks.positive("height", height);
        if ((width & 1) != 0 || (height & 1) != 0) {
            throw new IllegalArgumentException("a virtual camera takes 4:2:0 pictures of even size, not "
                    + width + "x" + height);
        }
        return CaptureBackend.current().openVirtualCamera(camera, width, height, frameRate);
    }

    /**
     * Checks that the region of a set of options overlaps a source of a size.
     *
     * @throws IllegalArgumentException if it does not
     */
    private static void checkRegion(ScreenCaptureOptions options, int width, int height, String what) {
        var region = options.region();
        if (region.isPresent() && region.get().clip(width, height).isEmpty()) {
            throw new IllegalArgumentException("the region " + region.get() + " lies outside " + what
                    + " (" + width + "x" + height + ")");
        }
    }
}

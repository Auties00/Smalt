package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.CameraCaptureSession;
import com.github.auties00.smalt.capture.CaptureDevice;
import com.github.auties00.smalt.capture.CaptureMode;
import com.github.auties00.smalt.capture.CompressedCaptureSession;
import com.github.auties00.smalt.capture.ScreenCaptureOptions;
import com.github.auties00.smalt.capture.VideoCaptureSession;
import com.github.auties00.smalt.capture.VideoDeviceEvent;
import com.github.auties00.smalt.capture.VirtualCamera;
import com.github.auties00.smalt.capture.VirtualCameraSession;
import com.github.auties00.smalt.capture.audio.AudioCaptureSession;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.CaptureBackend;
import com.github.auties00.smalt.capture.internal.CaptureLimits;
import com.github.auties00.smalt.capture.internal.FramePacing;
import com.github.auties00.smalt.capture.internal.ScreenAudio;
import com.github.auties00.smalt.capture.internal.VideoDeviceWatch;
import com.github.auties00.smalt.capture.internal.audio.ProcessLoopbackDevice;
import com.github.auties00.smalt.track.Rational;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Captures cameras with Video4Linux2 or PipeWire, screens with the Wayland screen cast portal or X11, and
 * windows with X11 or the screen cast portal on 64-bit Linux.
 *
 * <p>The cameras Video4Linux2 cannot reach, such as those of {@code libcamera} or, in a Flatpak or Snap
 * sandbox, every camera, are PipeWire camera nodes ({@link PipeWireCameras}), reached directly or through
 * the camera portal and captured through a PipeWire stream ({@link PipeWireCameraSession}).
 *
 * <p>Cameras are the {@code /dev/videoN} single-planar and multi-planar capture nodes
 * ({@link V4l2Cameras}), captured with memory-mapped streaming I/O in any field order and converted to
 * 4:2:0 from planar, semi-planar and packed Y'CbCr, R'G'B', luma-only or Motion-JPEG frames
 * ({@link V4l2CameraSession}, {@link V4l2FrameLayout}, {@link FrameConverter}), with their controls
 * read and written through {@link V4l2Controls}. In a Wayland session ({@code WAYLAND_DISPLAY} set)
 * screens are the compositor's outputs ({@link WaylandOutputs}), captured through the
 * {@code xdg-desktop-portal} screen cast portal and PipeWire ({@link PortalScreenSession}); otherwise
 * they are the RandR monitors of the display named by {@code DISPLAY} ({@link X11Screens}), grabbed
 * through MIT-SHM or {@code XGetImage} ({@link X11ScreenGrabber}) from TrueColor visuals of 16, 24 or 32
 * bits per pixel. Windows are listed by {@link X11Windows} and grabbed through the Composite extension
 * ({@link X11WindowGrabber}); X11 screens and windows are paced to the requested rate
 * ({@link PacedCaptureSession}) with the pointer drawn through XFixes. Device changes are watched through
 * the {@code /dev} directory ({@link DevWatch}) and a listing every second. Everything is called through
 * the Foreign Function and Memory API: the C library from the process's default lookup,
 * {@code libX11.so.6}, {@code libXext.so.6}, {@code libXrandr.so.2}, {@code libXcomposite.so.1},
 * {@code libXfixes.so.3} and {@code libpipewire-0.3.so.0} by name; the D-Bus and Wayland protocols are
 * spoken directly over their sockets. No library is bundled.
 *
 * <p>Windows of Wayland clients cannot be listed: the screen cast portal shares one only after the user
 * picks it in the desktop's dialog ({@link #openPickedWindow}), and a share can be remembered with the
 * portal's restore tokens; X11 clients of a Wayland session (XWayland) are also listed and captured as X11
 * windows.
 *
 * @implNote This implementation calls restricted methods of the Foreign Function and Memory API,
 * so the JVM warns once unless the module is granted native access
 * ({@code --enable-native-access=com.github.auties00.smalt.capture}); a JVM that denies it gets another backend
 * ({@link com.github.auties00.smalt.capture.internal.NativeAccess}).
 */
public final class LinuxCaptureBackend implements CaptureBackend {
    /**
     * The number of screen listings between two camera listings without a change of {@code /dev}.
     */
    private static final int CAMERA_EVERY = 10;

    /**
     * The highest frame rate a screen or window session paces itself at.
     */
    private static final int MAX_RATE = 1_000;

    /**
     * Constructs the backend; the libraries are bound on first use.
     */
    public LinuxCaptureBackend() {
    }

    /**
     * {@inheritDoc}
     *
     * @implNote This implementation lists the Video4Linux2 cameras, then the PipeWire cameras that
     * Video4Linux2 does not reach, such as those of {@code libcamera} or, in a sandbox, those the camera
     * portal shares.
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    @Override
    public List<CaptureDevice.Camera> cameras() throws CaptureException.DeviceFailure, InterruptedException {
        var v4l2 = V4l2Cameras.list();
        var all = new ArrayList<>(v4l2);
        all.addAll(PipeWireCameras.list(nodes(v4l2.stream().map(CaptureDevice.Camera::id).toList())));
        return List.copyOf(all);
    }

    /**
     * {@inheritDoc}
     *
     * @implNote This implementation queries the nodes in order up to the first camera, and lists the
     * PipeWire cameras only when there is none.
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    @Override
    public Optional<CaptureDevice.Camera> defaultCamera() throws CaptureException.DeviceFailure, InterruptedException {
        var first = V4l2Cameras.first();
        if (first.isPresent()) {
            return first;
        }
        return PipeWireCameras.list(Set.of()).stream().findFirst();
    }

    /**
     * {@inheritDoc}
     *
     * @implNote This implementation queries only the node the identifier resolves to, or the PipeWire
     * node of a PipeWire camera's identifier.
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    @Override
    public Optional<CaptureDevice.Camera> camera(String id) throws InterruptedException {
        return id.startsWith(PipeWireCameras.PREFIX) ? PipeWireCameras.find(id) : V4l2Cameras.find(id);
    }

    @Override
    public List<String> cameraIds() throws CaptureException.DeviceFailure, InterruptedException {
        var v4l2 = V4l2Cameras.ids();
        var all = new ArrayList<>(v4l2);
        all.addAll(PipeWireCameras.ids(nodes(v4l2)));
        return List.copyOf(all);
    }

    /**
     * Resolves the identifiers of Video4Linux2 cameras to their device nodes.
     *
     * @param ids the identifiers
     * @return the real paths of the nodes that still exist
     */
    private static Set<String> nodes(List<String> ids) {
        var nodes = new HashSet<String>();
        for (var id : ids) {
            try {
                nodes.add(V4l2Cameras.nodePath(id));
            } catch (CaptureException unresolved) {
                // the camera went away since it was listed
            }
        }
        return nodes;
    }

    /**
     * {@inheritDoc}
     *
     * @implNote This implementation lists the outputs of the Wayland compositor in a Wayland
     * session ({@code WAYLAND_DISPLAY} set), else the RandR monitors of the X11 display.
     */
    @Override
    public List<CaptureDevice.Screen> screens() throws CaptureException.DeviceFailure {
        return screens(WaylandOutputs.socket());
    }

    /**
     * Lists the screens of a Wayland compositor, or of the X11 display when there is none.
     *
     * @param wayland the compositor's socket, or {@code null} outside a Wayland session
     * @return the compositor's outputs when it answers with at least one, else the RandR monitors
     */
    List<CaptureDevice.Screen> screens(Path wayland) throws CaptureException.DeviceFailure {
        if (wayland != null) {
            var outputs = WaylandOutputs.list(wayland);
            if (!outputs.isEmpty()) {
                return outputs;
            }
        }
        return X11Screens.list();
    }

    @Override
    public List<CaptureDevice.Window> windows() throws CaptureException.DeviceFailure {
        return X11Windows.list();
    }

    @Override
    public Optional<CaptureDevice.Window> window(String id) throws CaptureException.DeviceFailure {
        return X11Windows.find(id);
    }

    /**
     * {@inheritDoc}
     *
     * @implNote This implementation lists the cameras again as soon as a {@code video} node appears in or
     * disappears from {@code /dev}, and every ten seconds besides.
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    @Override
    public AutoCloseable watch(Consumer<VideoDeviceEvent> sink) throws InterruptedException {
        var watch = new VideoDeviceWatch(this::cameraIds, this::screens, sink, Duration.ofSeconds(1), CAMERA_EVERY);
        var dev = DevWatch.start(watch::poke);
        return () -> {
            if (dev != null) {
                dev.close();
            }
            watch.close();
        };
    }

    /**
     * {@inheritDoc}
     *
     * @implNote This implementation captures a Video4Linux2 camera with memory-mapped streaming I/O and
     * a PipeWire camera through a PipeWire stream.
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    @Override
    public CameraCaptureSession open(CaptureDevice.Camera camera, CaptureMode mode)
            throws CaptureException, InterruptedException {
        if (camera.id().startsWith(PipeWireCameras.PREFIX)) {
            return PipeWireCameraSession.open(camera, mode);
        }
        return V4l2CameraSession.open(camera, mode);
    }

    /**
     * {@inheritDoc}
     *
     * @implNote This implementation streams the camera's {@code MJPG}, {@code JPEG}, {@code H264} or
     * {@code HEVC} buffers through Video4Linux2 as the driver fills them.
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    @Override
    public CompressedCaptureSession openCompressed(CaptureDevice.Camera camera, CaptureMode mode)
            throws CaptureException, InterruptedException {
        if (camera.id().startsWith(PipeWireCameras.PREFIX)) {
            return PipeWireCameraSession.openCompressed(camera, mode);
        }
        return new V4l2CompressedSession(V4l2CameraSession.openCompressed(camera, mode));
    }

    /**
     * {@inheritDoc}
     *
     * @implNote This implementation lists the {@code v4l2loopback} nodes that offer video output
     * ({@link V4l2VirtualCameras}).
     */
    @Override
    public List<VirtualCamera> virtualCameras() throws CaptureException.DeviceFailure {
        return V4l2VirtualCameras.list();
    }

    /**
     * {@inheritDoc}
     *
     * @implNote This implementation sets the {@code v4l2loopback} node to {@code YU12} output and writes
     * each picture as one frame ({@link V4l2VirtualCameraSession}).
     */
    @Override
    public VirtualCameraSession openVirtualCamera(VirtualCamera camera, int width, int height, Rational frameRate)
            throws CaptureException {
        return V4l2VirtualCameras.open(camera, width, height, frameRate);
    }

    /**
     * {@inheritDoc}
     *
     * @implNote This implementation captures a Wayland output through the screen cast portal,
     * where the desktop may ask the user which monitor to share, and an X11 monitor through
     * MIT-SHM or {@code XGetImage}. The sound is the monitor source of the sound server's default
     * sink, or, leaving the calling process out, the sound server's playback streams of every other
     * process ({@link PulseRecorder}); neither X11 nor the portal can leave a window out.
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    @Override
    public VideoCaptureSession open(CaptureDevice.Screen screen, ScreenCaptureOptions options)
            throws CaptureException, InterruptedException {
        if (!options.excludedWindows().isEmpty()) {
            throw new CaptureException.Unsupported("excluded windows",
                    "neither X11 nor the screen cast portal can"
                    + " leave a window out of a screen capture");
        }
        if (screen.id().startsWith(WaylandOutputs.PREFIX)) {
            var session = PortalScreenSession.open(screen, ScreenCastPortal.SOURCE_MONITOR, options);
            return options.capturesAudio() ? ScreenAudio.attach(session, () -> screenSound(options, session.originNanos())) : session;
        }
        var x11 = requireDisplay("screen capture");
        checkOutput(options);
        var session = new PacedCaptureSession(screen, X11ScreenGrabber.open(x11, screen, options),
                FramePacing.atMost(options.frameRate(), MAX_RATE), options.outputSize().orElse(null));
        return options.capturesAudio() ? ScreenAudio.attach(session, () -> screenSound(options, session.originNanos())) : session;
    }

    /**
     * Checks the output size of an X11 capture, which the session scales the captured pictures to.
     *
     * @param options the capture options
     * @throws CaptureException.Unsupported if the output size exceeds the default limits
     */
    private static void checkOutput(ScreenCaptureOptions options) throws CaptureException.Unsupported {
        var output = options.outputSize().orElse(null);
        if (output != null) {
            CaptureLimits.checkPicture("the output of the capture", output.width(), output.height());
        }
    }

    /**
     * Opens the sound of a screen: the loopback of the default output, or the playback streams of every
     * process but the calling one.
     *
     * @param options the capture options
     * @param originNanos the {@link System#nanoTime()} reading at which the video's timestamp zero falls
     * @return the audio session
     */
    private static AudioCaptureSession screenSound(ScreenCaptureOptions options, long originNanos)
            throws CaptureException, InterruptedException {
        if (!options.excludesCurrentProcessAudio()) {
            return ScreenAudio.defaultLoopback(options, originNanos);
        }
        var self = ProcessHandle.current().pid();
        return ScreenAudio.align(PulseRecorder.openProcesses(ProcessLoopbackDevice.of(self, false), self, false,
                options.audioOptions()), originNanos);
    }

    /**
     * {@inheritDoc}
     *
     * @implNote This implementation shares a window through the screen cast portal, whose dialog lists
     * the windows of the session, Wayland and X11 alike, and captures it through PipeWire. The portal
     * does not say which process owns the picked window, so its sound cannot be recorded.
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    @Override
    public VideoCaptureSession openPickedWindow(ScreenCaptureOptions options) throws CaptureException,
            InterruptedException {
        if (options.capturesAudio()) {
            throw new CaptureException.Unsupported("window sound",
                    "the screen cast portal does not say which application"
                    + " owns the window the user picks, so its sound cannot be told from the others'");
        }
        return PortalScreenSession.open(null, ScreenCastPortal.SOURCE_WINDOW, options);
    }

    /**
     * {@inheritDoc}
     *
     * @implNote This implementation records, as the sound of an X11 window, the sound server's playback
     * streams of the process tree its {@code _NET_WM_PID} names ({@link PulseRecorder}).
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    @Override
    public VideoCaptureSession open(CaptureDevice.Window window, ScreenCaptureOptions options)
            throws CaptureException, InterruptedException {
        requireDisplay("window capture");
        var windowing = X11Windowing.instance();
        if (windowing == null) {
            throw new CaptureException.Unsupported("window capture", "window capture needs libX11");
        }
        var process = options.capturesAudio() ? X11Windows.processId(window.id()).orElseThrow(() -> new CaptureException.Unsupported(
                "window sound", "the window " + window.name() + " does not name its process (_NET_WM_PID), so its sound"
                + " cannot be told from the others'")) : -1;
        checkOutput(options);
        var session = new PacedCaptureSession(window, X11WindowGrabber.open(windowing, window, options),
                FramePacing.atMost(options.frameRate(), MAX_RATE), options.outputSize().orElse(null));
        return options.capturesAudio() ? ScreenAudio.attach(session, () -> ScreenAudio.align(PulseRecorder.openProcesses(
                ProcessLoopbackDevice.of(process, true), process, true, options.audioOptions()), session.originNanos())) : session;
    }

    /**
     * Returns the Xlib bindings when an X11 display is configured.
     *
     * @param what the capture, named in the failure
     * @throws CaptureException.Unsupported if {@code DISPLAY} is not set or {@code libX11.so.6} is missing
     */
    private static X11 requireDisplay(String what) throws CaptureException.Unsupported {
        var display = System.getenv("DISPLAY");
        var x11 = X11.instance();
        if (display == null || display.isEmpty() || x11 == null) {
            throw new CaptureException.Unsupported(what, what + " needs an X11 display");
        }
        return x11;
    }
}

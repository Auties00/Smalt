package com.github.auties00.smalt.capture.internal.macos;

import com.github.auties00.smalt.capture.CameraCaptureSession;
import com.github.auties00.smalt.capture.CaptureDevice;
import com.github.auties00.smalt.capture.CaptureMode;
import com.github.auties00.smalt.capture.CompressedCaptureSession;
import com.github.auties00.smalt.capture.HdrCaptureSession;
import com.github.auties00.smalt.capture.ScreenCaptureOptions;
import com.github.auties00.smalt.capture.VideoCaptureSession;
import com.github.auties00.smalt.capture.VirtualCamera;
import com.github.auties00.smalt.capture.VirtualCameraSession;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.CaptureBackend;
import com.github.auties00.smalt.capture.internal.CaptureTask;
import com.github.auties00.smalt.track.Rational;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Implements capture on macOS 12 and later, on Apple silicon and Intel, with the system
 * frameworks only.
 *
 * <p>Cameras are enumerated and captured with AVFoundation ({@link MacCameras},
 * {@link MacCameraSession}), and their focus, exposure, white balance and zoom set through
 * {@link AvFoundationControls}; screens are enumerated with CoreGraphics ({@link MacDisplays}) and
 * captured with ScreenCaptureKit ({@link MacStreamSession}) from macOS 12.3, or with
 * {@code CGDisplayCreateImage} snapshots ({@link MacSnapshotSession}) before; windows are listed
 * ({@link MacWindows}) and captured with ScreenCaptureKit only. Virtual cameras are the sink streams of
 * Core Media I/O camera extensions ({@link MacVirtualCameras}). Device changes are found by listing the
 * devices again at a fixed interval. Every framework is
 * reached through the Foreign Function and Memory API: plain C functions directly, Objective-C
 * through {@code objc_msgSend}, delegates through a class built at run time
 * ({@link ObjcBridge}) and completion handlers through hand-built block literals
 * ({@link BlockLayout}). Nothing is loaded until the first call, and all Objective-C work runs on
 * platform threads inside autorelease pools ({@link PlatformThreads}).
 *
 * <p>The process needs the Camera and Screen Recording permissions, which macOS grants to the
 * application that launched the JVM (the terminal, the IDE, or a bundled application whose
 * {@code Info.plist} carries {@code NSCameraUsageDescription}), and native access enabled for
 * this module ({@code --enable-native-access}).
 */
public final class MacCaptureBackend implements CaptureBackend {
    /**
     * Guards the lazy creation of {@link #bridge}.
     */
    private final ReentrantLock lock;

    /**
     * The Objective-C bridge, created on first use.
     */
    private ObjcBridge bridge;

    /**
     * Constructs the backend; the frameworks are bound on first use.
     */
    public MacCaptureBackend() {
        this.lock = new ReentrantLock();
    }

    @Override
    public List<CaptureDevice.Camera> cameras() throws CaptureException {
        return guard("cannot list the cameras", () -> PlatformThreads.call(MacCameras::list));
    }

    /**
     * {@inheritDoc}
     *
     * @implNote This implementation reads the formats of the returned camera only.
     */
    @Override
    public Optional<CaptureDevice.Camera> defaultCamera() throws CaptureException {
        return guard("cannot list the cameras", () -> PlatformThreads.call(MacCameras::first));
    }

    /**
     * {@inheritDoc}
     *
     * @implNote This implementation reads the formats of the returned camera only.
     */
    @Override
    public Optional<CaptureDevice.Camera> camera(String id) throws CaptureException {
        return guard("cannot list the cameras", () -> PlatformThreads.call(() -> MacCameras.find(id)));
    }

    @Override
    public List<CaptureDevice.Screen> screens() throws CaptureException {
        return guard("cannot list the screens", () -> PlatformThreads.call(MacDisplays::list));
    }

    @Override
    public CameraCaptureSession open(CaptureDevice.Camera camera, CaptureMode mode) throws CaptureException,
            InterruptedException {
        return guard("cannot open the camera " + camera.name(), () -> {
            var objc = bridge();
            return PlatformThreads.call(() -> MacCameraSession.open(objc, camera, mode));
        });
    }

    /**
     * {@inheritDoc}
     *
     * @implNote This implementation selects the camera's Motion-JPEG, H.264 or HEVC format and reads
     * its samples in the device's native format.
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    @Override
    public CompressedCaptureSession openCompressed(CaptureDevice.Camera camera, CaptureMode mode)
            throws CaptureException, InterruptedException {
        return guard("cannot open the camera " + camera.name(), () -> {
            var objc = bridge();
            return new MacCompressedSession(PlatformThreads.call(() -> MacCameraSession.openCompressed(objc, camera, mode)));
        });
    }

    @Override
    public VideoCaptureSession open(CaptureDevice.Screen screen, ScreenCaptureOptions options) throws CaptureException,
            InterruptedException {
        return guard("cannot open the screen " + screen.name(), () -> {
            if (!isDisplayId(screen)) {
                throw new CaptureException.DeviceUnavailable("the screen " + screen.name() + " is not a macOS display");
            }
            if (ScreenCaptureKit.AVAILABLE) {
                var objc = bridge();
                return PlatformThreads.call(() -> MacStreamSession.open(objc, screen, options));
            }
            if (CoreGraphics.canSnapshot()) {
                if (!options.excludedWindows().isEmpty()) {
                    throw new CaptureException.Unsupported("excluded windows",
                            "leaving windows out of a screen capture"
                            + " needs ScreenCaptureKit (macOS 12.3 or later)");
                }
                if (options.capturesAudio()) {
                    throw new CaptureException.Unsupported("screen sound", "ScreenCaptureKit captures sound from macOS 13");
                }
                return PlatformThreads.call(() -> MacSnapshotSession.open(screen, options));
            }
            throw new CaptureException.Unsupported("screen capture",
                    "this macOS version offers neither ScreenCaptureKit nor CGDisplayCreateImage");
        });
    }

    /**
     * {@inheritDoc}
     *
     * @implNote This implementation streams the display with ScreenCaptureKit in its HDR range, as 10-bit
     * BT.2100 PQ.
     *
     * @throws CaptureException.Unsupported if this macOS is older than 15
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    @Override
    public HdrCaptureSession openHdr(CaptureDevice.Screen screen, ScreenCaptureOptions options)
            throws CaptureException, InterruptedException {
        if (!ScreenCaptureKit.AVAILABLE) {
            throw new CaptureException.Unsupported("HDR screen capture",
                    "ScreenCaptureKit captures in high dynamic range"
                    + " from macOS 15");
        }
        return guard("cannot open the screen " + screen.name(), () -> {
            if (!isDisplayId(screen)) {
                throw new CaptureException.DeviceUnavailable("the screen " + screen.name() + " is not a macOS display");
            }
            var objc = bridge();
            return PlatformThreads.call(() -> MacStreamSession.openHdr(objc, screen, options));
        });
    }

    @Override
    public List<CaptureDevice.Window> windows() throws CaptureException, InterruptedException {
        if (!ScreenCaptureKit.AVAILABLE) {
            return List.of();
        }
        return guard("cannot list the windows", () -> {
            var objc = bridge();
            return PlatformThreads.call(() -> MacWindows.list(objc));
        });
    }

    /**
     * {@inheritDoc}
     *
     * @throws CaptureException.Unsupported if ScreenCaptureKit is missing (macOS before 12.3)
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    @Override
    public VideoCaptureSession open(CaptureDevice.Window window, ScreenCaptureOptions options)
            throws CaptureException, InterruptedException {
        if (!ScreenCaptureKit.AVAILABLE) {
            throw new CaptureException.Unsupported("window capture", "window capture needs ScreenCaptureKit (macOS 12.3 or later)");
        }
        return guard("cannot open the window " + window.name(), () -> {
            var objc = bridge();
            return PlatformThreads.call(() -> MacStreamSession.open(objc, window, options));
        });
    }

    /**
     * {@inheritDoc}
     *
     * @implNote This implementation lists the Core Media I/O devices that have a sink stream, as the camera
     * extensions made to be fed declare ({@link MacVirtualCameras}).
     */
    @Override
    public List<VirtualCamera> virtualCameras() throws CaptureException {
        return guard("cannot list the virtual cameras", () -> PlatformThreads.call(MacVirtualCameras::list));
    }

    /**
     * {@inheritDoc}
     *
     * @implNote This implementation selects a sink format of the size and enqueues IOSurface-backed sample
     * buffers on the sink stream ({@link MacVirtualCameraSession}).
     */
    @Override
    public VirtualCameraSession openVirtualCamera(VirtualCamera camera, int width, int height, Rational frameRate)
            throws CaptureException {
        return guard("cannot open the virtual camera " + camera.name(),
                () -> PlatformThreads.call(() -> MacVirtualCameras.open(camera, width, height, frameRate)));
    }

    /**
     * Returns whether a screen's id is a display identifier.
     *
     * @return whether the id parses as an unsigned 32-bit number
     */
    private static boolean isDisplayId(CaptureDevice.Screen screen) {
        try {
            MacDisplays.displayId(screen);
            return true;
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    /**
     * Returns the bridge, creating it on first use.
     *
     * @return the bridge
     */
    private ObjcBridge bridge() throws CaptureException {
        lock.lock();
        try {
            if (bridge == null) {
                bridge = PlatformThreads.call(ObjcBridge::new);
            }
            return bridge;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Runs a backend operation, turning a system framework or function this macOS lacks into
     * {@link CaptureException.Unsupported}.
     *
     * @param message what failed, in words
     * @param body the operation
     * @param <T> the type of the result
     * @param <X> what the operation throws besides {@link CaptureException}
     * @return the result
     * @throws CaptureException the capture failure of the operation
     * @throws X the other failure of the operation
     * @throws IllegalCallerException if native access is denied to this module
     */
    private static <T, X extends Exception> T guard(String message, CaptureTask<T, X> body) throws CaptureException, X {
        try {
            return body.run();
        } catch (LinkageError failure) {
            if (failure.getCause() instanceof IllegalCallerException denied) {
                throw denied;
            }
            throw new CaptureException.Unsupported("macos frameworks", message
                    + ": this macOS lacks a framework or function the capture needs", failure);
        }
    }
}

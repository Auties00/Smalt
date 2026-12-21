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
import com.github.auties00.smalt.track.Rational;

import java.util.List;
import java.util.function.Consumer;

/**
 * The backend of a JVM that denies native access to this module: every listing and opening throws
 * {@link CaptureException.Unsupported} naming the launch flag, and device changes are never reported.
 */
record DeniedCaptureBackend() implements CaptureBackend {
    @Override
    public List<CaptureDevice.Camera> cameras() throws CaptureException.Unsupported {
        throw NativeAccess.unsupported("video capture");
    }

    @Override
    public List<CaptureDevice.Screen> screens() throws CaptureException.Unsupported {
        throw NativeAccess.unsupported("video capture");
    }

    @Override
    public List<CaptureDevice.Window> windows() throws CaptureException.Unsupported {
        throw NativeAccess.unsupported("video capture");
    }

    @Override
    public CameraCaptureSession open(CaptureDevice.Camera camera, CaptureMode mode)
            throws CaptureException.Unsupported {
        throw NativeAccess.unsupported("video capture");
    }

    @Override
    public CompressedCaptureSession openCompressed(CaptureDevice.Camera camera, CaptureMode mode)
            throws CaptureException.Unsupported {
        throw NativeAccess.unsupported("video capture");
    }

    @Override
    public VideoCaptureSession open(CaptureDevice.Screen screen, ScreenCaptureOptions options)
            throws CaptureException.Unsupported {
        throw NativeAccess.unsupported("video capture");
    }

    @Override
    public VideoCaptureSession open(CaptureDevice.Window window, ScreenCaptureOptions options)
            throws CaptureException.Unsupported {
        throw NativeAccess.unsupported("video capture");
    }

    @Override
    public VideoCaptureSession openPickedWindow(ScreenCaptureOptions options) throws CaptureException.Unsupported {
        throw NativeAccess.unsupported("video capture");
    }

    @Override
    public HdrCaptureSession openHdr(CaptureDevice.Screen screen, ScreenCaptureOptions options)
            throws CaptureException.Unsupported {
        throw NativeAccess.unsupported("HDR screen capture");
    }

    @Override
    public List<VirtualCamera> virtualCameras() throws CaptureException.Unsupported {
        throw NativeAccess.unsupported("virtual cameras");
    }

    @Override
    public VirtualCameraSession openVirtualCamera(VirtualCamera camera, int width, int height, Rational frameRate)
            throws CaptureException.Unsupported {
        throw NativeAccess.unsupported("virtual cameras");
    }

    @Override
    public AutoCloseable watch(Consumer<VideoDeviceEvent> sink) {
        return () -> {
        };
    }
}

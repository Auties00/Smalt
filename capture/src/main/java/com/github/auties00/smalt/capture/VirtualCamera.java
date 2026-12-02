package com.github.auties00.smalt.capture;

import java.util.Objects;

/**
 * A virtual camera: a camera device that other applications open as they open any camera, and whose
 * pictures this process supplies.
 *
 * <p>Virtual cameras are listed by {@link VideoDevices#virtualCameras()} and fed by a
 * {@link VirtualCameraSession} that {@link VideoDevices#openVirtualCamera(VirtualCamera, int, int,
 * com.github.auties00.smalt.track.Rational)} opens. The operating system, or a driver or extension installed
 * on it, owns the device; this library creates none. On Linux a virtual camera is an output node of the
 * {@code v4l2loopback} kernel module; on macOS it is the sink stream of a Core Media I/O camera extension
 * (as installed by OBS Studio, or any other application that ships one). Instances are immutable and
 * thread-safe.
 *
 * @param id the operating system's identifier of the device: the device path (or its persistent
 * {@code /dev/v4l/by-id} link) on Linux, the device's unique id on macOS
 * @param name the device's label, as the applications that open it as a camera show it
 */
public record VirtualCamera(String id, String name) {
    /**
     * Validates the description.
     *
     * @throws NullPointerException if a component is {@code null}
     */
    public VirtualCamera {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(name, "name");
    }
}

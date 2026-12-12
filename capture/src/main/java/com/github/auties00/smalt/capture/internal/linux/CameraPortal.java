package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.exception.CaptureException;

/**
 * Opens a PipeWire connection to the cameras through the {@code org.freedesktop.portal.Camera}
 * interface of {@code xdg-desktop-portal}, the way a sandboxed application (Flatpak, Snap) reaches a
 * camera.
 *
 * <p>The portal's {@code IsCameraPresent} property tells whether the session has a camera at all.
 * {@code AccessCamera} is a request ({@link PortalClient}) that asks the user, once per application, to
 * allow the camera; its response is a success when the user allows it, {@code 1} when the user denies
 * it. {@code OpenPipeWireRemote} then returns a descriptor of a PipeWire connection on which the camera
 * nodes, and only those, are visible.
 */
final class CameraPortal {
    /**
     * The camera interface.
     */
    static final String CAMERA = "org.freedesktop.portal.Camera";

    private CameraPortal() {
        throw new AssertionError();
    }

    /**
     * Asks for the cameras through the portal of the session bus.
     *
     * @return the descriptor of the PipeWire connection, which the caller owns, or {@code -1} when the
     * portal reports no camera
     * @throws CaptureException.Unsupported if no session bus or camera portal is reachable
     * @throws CaptureException if the portal fails
     * @throws CaptureException.AccessDenied if the user denies the camera
     * @throws InterruptedException if the thread is interrupted while it waits for the user to allow the cameras
     */
    static int open() throws CaptureException, InterruptedException {
        return open(DBusConnection.session(PortalClient.CALL_TIMEOUT));
    }

    /**
     * Asks for the cameras through the portal of a bus.
     *
     * @param bus the connection, closed before this method returns
     * @return the descriptor of the PipeWire connection, which the caller owns, or {@code -1} when the
     * portal reports no camera
     * @throws CaptureException.Unsupported if no camera portal answers
     * @throws CaptureException if the portal fails
     * @throws CaptureException.AccessDenied if the user denies the camera
     * @throws InterruptedException if the thread is interrupted while it waits for the user to allow the cameras
     */
    static int open(PortalBus bus) throws CaptureException, InterruptedException {
        try (var portal = new PortalClient(bus, CAMERA, "camera")) {
            if (!(portal.property("IsCameraPresent") instanceof Boolean present)) {
                throw new CaptureException.Unsupported("camera",
                        "the camera portal does not report IsCameraPresent");
            }
            if (!present) {
                return -1;
            }
            portal.request("AccessCamera", "a{sv}", null, options -> {
            });
            return portal.openPipeWireRemote(null);
        }
    }
}

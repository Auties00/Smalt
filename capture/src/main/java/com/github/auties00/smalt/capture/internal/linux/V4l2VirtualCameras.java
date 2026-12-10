package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.capture.VirtualCamera;
import com.github.auties00.smalt.capture.VirtualCameraSession;
import com.github.auties00.smalt.track.Rational;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static java.lang.foreign.ValueLayout.JAVA_INT;

/**
 * Finds and opens the virtual cameras of the {@code v4l2loopback} kernel module.
 *
 * <p>A loopback node is a Video4Linux2 device whose {@code VIDIOC_QUERYCAP} driver name is
 * {@code v4l2 loopback}: what a producer writes to it as a video output, the readers that open it receive as
 * the frames of a capture device. A node is listed while it offers {@code V4L2_CAP_VIDEO_OUTPUT}; with the
 * module's {@code exclusive_caps} option a node a producer is feeding offers capture only, so it is then a
 * camera and no longer a virtual camera. Identifiers are the node's persistent {@code /dev/v4l/by-id} link
 * when udev created one, otherwise the node path, as for the cameras ({@link V4l2Cameras}).
 *
 * <p>A producer sets the output format with {@code VIDIOC_S_FMT} on {@code V4L2_BUF_TYPE_VIDEO_OUTPUT},
 * announces its frame interval with {@code VIDIOC_S_PARM}, and then {@code write}s whole frames
 * ({@link V4l2VirtualCameraSession}); the Video4Linux2 specification defines these requests for every output
 * device (the {@code read}/{@code write} I/O method).
 */
final class V4l2VirtualCameras {
    /**
     * The driver name a {@code v4l2loopback} node reports.
     */
    static final String LOOPBACK_DRIVER = "v4l2 loopback";

    /**
     * Prevents instantiation.
     */
    private V4l2VirtualCameras() {
        throw new AssertionError();
    }

    /**
     * Lists the loopback nodes that take a producer.
     *
     * @return the virtual cameras in node order
     * @throws MediaException.Io if {@code /dev} cannot be listed
     */
    static List<VirtualCamera> list() {
        var stableIds = V4l2Cameras.stableIds();
        var posix = new Posix();
        var cameras = new ArrayList<VirtualCamera>();
        for (var node : V4l2Cameras.nodes()) {
            var fd = posix.open(node.toString(), Posix.O_RDWR | Posix.O_NONBLOCK | Posix.O_CLOEXEC);
            if (fd < 0) {
                continue;
            }
            try {
                var id = stableIds.getOrDefault(node.toString(), node.toString());
                probe((request, argument) -> posix.ioctl(fd, request, argument))
                        .ifPresent(card -> cameras.add(new VirtualCamera(id, card)));
            } finally {
                posix.close(fd);
            }
        }
        return List.copyOf(cameras);
    }

    /**
     * Reads a node as a virtual camera.
     *
     * @param device the node's requests
     * @return the node's label when it is a loopback node that offers video output, otherwise empty (also when
     * the node fails the query)
     */
    static Optional<String> probe(V4l2Device device) {
        return query(device).filter(Node::takesProducer).map(Node::card);
    }

    /**
     * Reads a node's {@code VIDIOC_QUERYCAP} answer.
     *
     * @param device the node's requests
     * @return the answer, or empty when the node fails the query
     */
    private static Optional<Node> query(V4l2Device device) {
        try (var arena = Arena.ofConfined()) {
            var capability = arena.allocate(V4l2.CAPABILITY);
            if (device.ioctl(V4l2.VIDIOC_QUERYCAP, capability) != 0) {
                return Optional.empty();
            }
            var capabilities = capability.get(JAVA_INT, V4l2.CAPABILITY_CAPABILITIES);
            if ((capabilities & V4l2.CAP_DEVICE_CAPS) != 0) {
                capabilities = capability.get(JAVA_INT, V4l2.CAPABILITY_DEVICE_CAPS);
            }
            var driver = V4l2Formats.cString(capability, V4l2.CAPABILITY_DRIVER, V4l2.CAPABILITY_DRIVER_SIZE);
            var card = V4l2Formats.cString(capability, V4l2.CAPABILITY_CARD, V4l2.CAPABILITY_CARD_SIZE);
            return Optional.of(new Node(driver, card.isEmpty() ? "Virtual Camera" : card, capabilities));
        }
    }

    /**
     * Opens a virtual camera.
     *
     * @param camera the virtual camera
     * @param width the picture width, positive and even
     * @param height the picture height, positive and even
     * @param frameRate the frame rate to announce
     * @return the session
     * @throws MediaException.Io if the node cannot be opened, or another process feeds it
     * @throws MediaException.Unsupported if the node is not a loopback output or refuses the format
     */
    static VirtualCameraSession open(VirtualCamera camera, int width, int height, Rational frameRate) {
        var path = V4l2Cameras.nodePath(camera.id());
        var posix = new Posix();
        var fd = posix.open(path, Posix.O_RDWR | Posix.O_NONBLOCK | Posix.O_CLOEXEC);
        if (fd < 0) {
            var error = posix.errno();
            throw error == Posix.ENOENT || error == Posix.ENODEV || error == Posix.ENXIO
                    ? ioFailure("the virtual camera " + camera.id() + " is not connected")
                    : ioFailure("cannot open the virtual camera " + path + ": " + Posix.describe(error));
        }
        try {
            V4l2Device device = (request, argument) -> posix.ioctl(fd, request, argument);
            var node = query(device).orElseThrow(() -> ioFailure("VIDIOC_QUERYCAP failed on " + path));
            if (!node.loopback()) {
                throw new MediaException.Unsupported.Feature("virtual camera", path + " is not a v4l2loopback node (its driver is "
                        + node.driver() + ")");
            }
            if (!node.takesProducer()) {
                throw ioFailure("the virtual camera " + path + " is busy: another process feeds it");
            }
            var format = V4l2VirtualCameraSession.negotiate(device, path, width, height, frameRate);
            return new V4l2VirtualCameraSession(camera, posix, fd, width, height, format);
        } catch (RuntimeException | Error failure) {
            posix.close(fd);
            throw failure;
        }
    }

    /**
     * Builds the failure of a device operation.
     *
     * @param message what failed
     * @return the failure
     */
    private static MediaException.Io ioFailure(String message) {
        return new MediaException.Io(message, new IOException(message));
    }

    /**
     * Summarizes a node's {@code VIDIOC_QUERYCAP} answer.
     *
     * @param driver the driver name
     * @param card the device's label, never empty
     * @param capabilities the capabilities of the opened node
     */
    private record Node(String driver, String card, int capabilities) {
        /**
         * Returns whether the node belongs to {@code v4l2loopback}.
         *
         * @return whether the driver name is {@link #LOOPBACK_DRIVER}
         */
        boolean loopback() {
            return driver.equals(LOOPBACK_DRIVER);
        }

        /**
         * Returns whether the node is a loopback node that takes a producer now.
         *
         * @return whether it is a loopback node offering video output
         */
        boolean takesProducer() {
            return loopback() && (capabilities & V4l2.CAP_VIDEO_OUTPUT) != 0;
        }
    }
}

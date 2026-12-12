package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.CaptureDevice;
import com.github.auties00.smalt.capture.exception.CaptureException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Lists the cameras PipeWire offers: the cameras of {@code libcamera}, such as the sensors of
 * phones, single-board computers and recent laptops that have no Video4Linux2 node an application can
 * capture from, and, in a sandbox, every camera.
 *
 * <p>The connection depends on where the process runs. In a Flatpak ({@code /.flatpak-info} exists) or
 * Snap ({@code SNAP} set) sandbox, which hides {@code /dev/video*} and filters what PipeWire shows, it is
 * the one the camera portal opens ({@link CameraPortal}), and the first listing may ask the user to allow
 * the camera. Elsewhere it is a direct connection to the user's PipeWire daemon. The cameras are the
 * camera nodes the connection sees ({@link PipeWireGraph}), less those of PipeWire's {@code v4l2} plugin
 * whose device Video4Linux2 already lists, so that each camera appears once. A camera's identifier is
 * {@value #PREFIX} followed by its node name, which the session manager derives from the device and keeps
 * across restarts; its modes are those of its {@code EnumFormat} parameters
 * ({@link PipeWireCameraFormats#offers}).
 */
final class PipeWireCameras {
    /**
     * The prefix of a PipeWire camera's identifier.
     */
    static final String PREFIX = "pipewire:";

    private PipeWireCameras() {
        throw new AssertionError();
    }

    /**
     * Returns whether the process runs in a sandbox that reaches cameras through the camera portal.
     *
     * @return whether {@code /.flatpak-info} exists or {@code SNAP} is set
     */
    static boolean sandboxed() {
        var snap = System.getenv("SNAP");
        return Files.exists(Path.of("/.flatpak-info")) || snap != null && !snap.isEmpty();
    }

    /**
     * Opens the connection the cameras are listed and captured through.
     *
     * @return the connection, or {@code null} when PipeWire is missing, no daemon answers, no camera
     * portal answers in a sandbox, or the portal reports no camera
     * @throws CaptureException if the connection fails
     * @throws CaptureException.AccessDenied if the user denies the camera
     * @throws InterruptedException if the thread is interrupted while it waits for the user to allow the cameras
     */
    static PipeWireGraph connect() throws CaptureException, InterruptedException {
        if (!PipeWire.graphAvailable()) {
            return null;
        }
        var fd = -1;
        if (sandboxed()) {
            try {
                fd = CameraPortal.open();
            } catch (CaptureException.Unsupported unsupported) {
                return null;
            }
            if (fd < 0) {
                return null;
            }
        }
        return PipeWireGraph.open(fd);
    }

    /**
     * Lists the identifiers of the cameras without enumerating their modes.
     *
     * @param v4l2 the real paths of the Video4Linux2 nodes listed as cameras
     * @return the identifiers, in the order PipeWire announced the nodes
     * @throws InterruptedException if the thread is interrupted while it waits for the user to allow the cameras
     */
    static List<String> ids(Set<String> v4l2) throws InterruptedException {
        try (var graph = connect()) {
            if (graph == null) {
                return List.of();
            }
            return nodes(graph, v4l2).stream().map(node -> PREFIX + node.properties().get("node.name")).toList();
        } catch (CaptureException failure) {
            return List.of();
        }
    }

    /**
     * Lists the cameras with their modes.
     *
     * @param v4l2 the real paths of the Video4Linux2 nodes listed as cameras
     * @return the cameras, in the order PipeWire announced the nodes
     * @throws InterruptedException if the thread is interrupted while it waits for the user to allow the cameras
     */
    static List<CaptureDevice.Camera> list(Set<String> v4l2) throws InterruptedException {
        try (var graph = connect()) {
            if (graph == null) {
                return List.of();
            }
            var cameras = new ArrayList<CaptureDevice.Camera>();
            for (var node : nodes(graph, v4l2)) {
                cameras.add(camera(node, graph.enumFormats(node.id())));
            }
            return List.copyOf(cameras);
        } catch (CaptureException failure) {
            return List.of();
        }
    }

    /**
     * Returns the camera {@link #list} reports with an identifier.
     *
     * @param id the identifier
     * @return the camera, or empty when no PipeWire camera has that identifier
     * @throws InterruptedException if the thread is interrupted while it waits for the user to allow the cameras
     */
    static Optional<CaptureDevice.Camera> find(String id) throws InterruptedException {
        if (!id.startsWith(PREFIX)) {
            return Optional.empty();
        }
        try (var graph = connect()) {
            if (graph == null) {
                return Optional.empty();
            }
            var node = node(graph, id);
            return node == null ? Optional.empty() : Optional.of(camera(node, graph.enumFormats(node.id())));
        } catch (CaptureException failure) {
            return Optional.empty();
        }
    }

    /**
     * Describes a camera node.
     *
     * @param node the PipeWire node of the camera, with its properties
     * @param params its {@code EnumFormat} parameters
     * @return the camera
     * @throws CaptureException.DeviceFailure if a parameter is malformed
     */
    static CaptureDevice.Camera camera(PipeWireGraph.Node node, List<byte[]> params)
            throws CaptureException.DeviceFailure {
        var properties = node.properties();
        return new CaptureDevice.Camera(PREFIX + properties.get("node.name"), PipeWireCameraFormats.name(properties),
                PipeWireCameraFormats.modes(PipeWireCameraFormats.offers(params)), PipeWireCameraFormats.position(properties));
    }

    /**
     * Returns the camera node with an identifier.
     *
     * @param graph the connection
     * @param id the identifier
     * @return the node, or {@code null}
     */
    static PipeWireGraph.Node node(PipeWireGraph graph, String id) {
        for (var node : graph.cameras()) {
            if (id.equals(PREFIX + node.properties().get("node.name"))) {
                return node;
            }
        }
        return null;
    }

    /**
     * Returns the camera nodes that Video4Linux2 does not list.
     *
     * @param graph the connection
     * @param v4l2 the real paths of the Video4Linux2 nodes listed as cameras
     * @return the nodes
     */
    private static List<PipeWireGraph.Node> nodes(PipeWireGraph graph, Set<String> v4l2) {
        return graph.cameras().stream().filter(node -> !listed(PipeWireCameraFormats.v4l2Path(node.properties()), v4l2)).toList();
    }

    /**
     * Returns whether a device path is one of the Video4Linux2 nodes listed.
     *
     * @param path the device path of a node of PipeWire's {@code v4l2} plugin, or {@code null}
     * @param v4l2 the real paths of the listed nodes
     * @return whether the path resolves to one of them
     */
    static boolean listed(String path, Set<String> v4l2) {
        if (path == null) {
            return false;
        }
        if (v4l2.contains(path)) {
            return true;
        }
        try {
            return v4l2.contains(Path.of(path).toRealPath().toString());
        } catch (IOException | InvalidPathException unresolved) {
            return false;
        }
    }
}

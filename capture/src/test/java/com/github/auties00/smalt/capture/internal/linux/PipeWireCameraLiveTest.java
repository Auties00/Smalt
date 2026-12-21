package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.CameraControl;
import com.github.auties00.smalt.capture.CameraControls;
import com.github.auties00.smalt.capture.CaptureDevice;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.testkit.Skip;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Lists and captures a camera node of the user's PipeWire daemon: a {@code libcamera} camera, or a
 * Video4Linux2 camera the session manager's {@code v4l2} monitor publishes (such as CI's loopback and
 * vivid cameras when PipeWire and WirePlumber run). The node is the one {@code SMALT_TEST_PIPEWIRE_CAMERA} names, since
 * a session manager may list a camera it cannot stream, else the first. It is reached directly, as outside a sandbox;
 * its {@code EnumFormat} parameters must yield modes, and the default mode must stream converted frames
 * of its size until the session closes. The controls of every node of PipeWire's {@code v4l2} plugin must be those
 * the Video4Linux2 backend reads from the same device, and the brightness set through the node must reach the device:
 * {@code SMALT_TEST_CAMERA_CONTROLS} names the vivid camera this is required of when the session manager publishes it.
 */
@DisplayName("PipeWire cameras (live)")
@EnabledOnOs(value = OS.LINUX, disabledReason = "[platform:linux] the Linux backend runs only on Linux")
class PipeWireCameraLiveTest {
    @Test
    @DisplayName("a camera node is listed with modes and streams frames of the chosen mode")
    void capture() {
        Skip.unlessDevice(PipeWire.graphAvailable(), "pipewire-camera", "libpipewire-0.3.so.0 is not installed");
        assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
            CaptureDevice.Camera camera;
            try (var graph = PipeWireGraph.open(-1)) {
                Skip.unlessDevice(graph != null && !graph.cameras().isEmpty(), "pipewire-camera",
                        "no PipeWire daemon with a camera node answers");
                var name = Skip.setting("smalt.test.pipewireCamera", "SMALT_TEST_PIPEWIRE_CAMERA");
                var node = name.isEmpty() ? graph.cameras().getFirst() : graph.cameras().stream()
                        .filter(candidate -> name.equals(candidate.properties().get("node.name"))).findFirst().orElseThrow();
                assertTrue(PipeWireCameraFormats.isCamera(node.properties()), node.properties().toString());
                camera = PipeWireCameras.camera(node, graph.enumFormats(node.id()));
            }
            assertFalse(camera.modes().isEmpty(), "the node offers no format this backend reads: " + camera);
            assertTrue(camera.id().startsWith(PipeWireCameras.PREFIX), camera.id());
            var session = PipeWireCameraSession.open(camera, null);
            try {
                assertEquals(camera, session.device());
                var mode = session.mode();
                assertTrue(camera.modes().contains(mode), mode + " is not among " + camera.modes());
                var previous = -1L;
                for (var index = 0; index < 5; index++) {
                    var frame = session.read();
                    assertNotNull(frame);
                    assertEquals(ChromaFormat.YUV420, frame.picture().chromaFormat());
                    assertEquals(mode.width() & ~1, frame.picture().width());
                    assertEquals(mode.height() & ~1, frame.picture().height());
                    assertTrue(frame.timestampMicros() > previous);
                    previous = frame.timestampMicros();
                }
            } finally {
                session.close();
            }
            assertNull(session.read(), "a closed session reads nothing");
        });
    }

    @Test
    @DisplayName("a camera node of the v4l2 plugin offers the controls of its device, and a change reaches the device")
    void controls() {
        Skip.unlessDevice(PipeWire.graphAvailable(), "pipewire-camera", "libpipewire-0.3.so.0 is not installed");
        assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
            try (var graph = PipeWireGraph.open(-1)) {
                Skip.unlessDevice(graph != null && graph.cameras().stream()
                                .anyMatch(node -> PipeWireCameraFormats.v4l2Path(node.properties()) != null), "pipewire-camera",
                        "no PipeWire daemon with a camera node of the v4l2 plugin answers");
                var reference = Skip.setting("smalt.test.cameraControls", "SMALT_TEST_CAMERA_CONTROLS");
                var posix = new Posix();
                var compared = new ArrayList<String>();
                var written = new ArrayList<String>();
                for (var node : graph.cameras()) {
                    var path = PipeWireCameraFormats.v4l2Path(node.properties());
                    var fd = path == null ? -1 : posix.open(path, Posix.O_RDWR | Posix.O_CLOEXEC);
                    if (fd < 0) {
                        continue;
                    }
                    try {
                        var direct = V4l2Controls.query((V4l2Device) (request, argument) -> posix.ioctl(fd, request, argument));
                        var piped = PipeWireCameraControls.query(PipeWireCameraControls.of(graph, node), node.properties(),
                                graph.version());
                        assertTrue(node.writable(), "a direct connection may change the node of " + path);
                        for (var capability : piped.capabilities()) {
                            assertEquals(direct.capability(capability.control()), Optional.of(capability), path);
                        }
                        for (var control : List.of(CameraControl.BRIGHTNESS, CameraControl.CONTRAST, CameraControl.SATURATION,
                                CameraControl.HUE)) {
                            assertEquals(direct.capability(control).isPresent(), piped.capability(control).isPresent(),
                                    path + " " + control + ", which every PipeWire release publishes as a video property");
                        }
                        compared.add(path);
                        var range = piped.capability(CameraControl.BRIGHTNESS).flatMap(CameraControls.Capability::range);
                        if (range.isPresent()) {
                            var before = direct.get(CameraControl.BRIGHTNESS).value().orElseThrow();
                            var target = before == range.get().maximum() ? range.get().minimum() : range.get().maximum();
                            try {
                                piped.set(CameraControl.BRIGHTNESS, target);
                                assertEquals(target, direct.get(CameraControl.BRIGHTNESS).value().orElseThrow(), path);
                                written.add(path);
                            } finally {
                                direct.set(CameraControl.BRIGHTNESS, before);
                            }
                        }
                    } finally {
                        posix.close(fd);
                    }
                }
                assertFalse(compared.isEmpty(), "no camera node of the v4l2 plugin could be compared with its device");
                var published = graph.cameras().stream()
                        .anyMatch(node -> PipeWireCameras.listed(PipeWireCameraFormats.v4l2Path(node.properties()), Set.of(reference)));
                if (!reference.isEmpty() && published) {
                    assertTrue(written.stream().anyMatch(path -> PipeWireCameras.listed(path, Set.of(reference))),
                            "the brightness of " + reference + " was not set through PipeWire: " + written);
                }
            }
        });
    }
}

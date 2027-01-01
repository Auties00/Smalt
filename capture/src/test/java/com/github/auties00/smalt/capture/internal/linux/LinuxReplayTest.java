package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.CameraControl;
import com.github.auties00.smalt.capture.CameraControls;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.harness.sim.SimLoader;
import com.github.auties00.smalt.capture.internal.macos.MacVirtualCameraScenario;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.Check;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;

/** Replays what cameras do with writes: controls that refuse them, and pictures nobody takes in time. */
@Tag("harness")
@Tag("harness-replay")
@DisplayName("Camera controls and virtual cameras, replayed")
class LinuxReplayTest {
    /**
     * A node of PipeWire's v4l2 plugin, as its source has it (spa/plugins/v4l2/v4l2-utils.c, MIT): it publishes a
     * read-only control as any other, takes every write without an error, and reads each control again from the driver
     * when its properties are listed.
     */
    private static final class PluginNode implements PipeWireCameraControls.Node {
        private final Map<Integer, Integer> driver = new HashMap<>(Map.of(PropPods.BRIGHTNESS, 10, PropPods.CONTRAST, 32,
                PropPods.SATURATION, 64));
        private final Set<Integer> readOnly;

        private PluginNode(Set<Integer> readOnly) {
            this.readOnly = readOnly;
        }

        @Override
        public List<byte[]> params(int id) {
            return switch (id) {
                case PropPods.PARAM_PROP_INFO -> List.of(
                        PropPods.integer(PropPods.BRIGHTNESS, "Brightness", 0, -64, 64, 1),
                        PropPods.integer(PropPods.CONTRAST, "Contrast", 32, 0, 95, 1),
                        PropPods.integer(PropPods.SATURATION, "Saturation", 64, 0, 128, 1));
                case PropPods.PARAM_PROPS -> List.of(PropPods.props(PropPods.BRIGHTNESS, driver.get(PropPods.BRIGHTNESS),
                        PropPods.CONTRAST, driver.get(PropPods.CONTRAST), PropPods.SATURATION, driver.get(PropPods.SATURATION)));
                default -> List.of();
            };
        }

        @Override
        public void setProps(byte[] pod) throws CaptureException {
            SpaPod.readProps(pod).forEach((id, value) -> {
                if (!readOnly.contains(id)) {
                    driver.put(id, value.fixed()[0]);
                }
            });
        }

        @Override
        public boolean writable() {
            return true;
        }
    }

    @TestFactory
    @DisplayName("a control either has the value set, or the change throws")
    Stream<DynamicTest> controls() throws Exception {
        return Check.of(LinuxReplayTest.class).cases("control", List.of(
                new Case<>("linux/pipewire-v4l2", "writable", new PluginNode(Set.of())),
                new Case<>("linux/pipewire-v4l2", "read-only", new PluginNode(Set.of(PropPods.CONTRAST, PropPods.SATURATION)))),
                (node, run) -> {
                    var controls = PipeWireCameraControls.query(node, Map.of("api.v4l2.path", "/dev/video0"), "1.0.5");
                    for (var control : List.of(CameraControl.BRIGHTNESS, CameraControl.CONTRAST, CameraControl.SATURATION)) {
                        run.expect("taken-or-refused", takenOrRefused(controls, control, 50),
                                control + " took 50 without an exception and is " + controls.get(control));
                    }
                });
    }

    private static boolean takenOrRefused(CameraControls controls, CameraControl control, long value) throws CaptureException {
        try {
            controls.set(control, value);
        } catch (CaptureException refused) {
            return true;
        }
        return controls.get(control).value().orElse(Long.MIN_VALUE) == value;
    }

    @TestFactory
    @DisplayName("every picture written to a virtual camera is read, or reported as dropped")
    Stream<DynamicTest> drops() throws Exception {
        return Check.of(LinuxReplayTest.class).cases("virtual-camera", List.of(
                new Case<Class<? extends Supplier<Map<String, Object>>>>("linux/v4l2loopback", "fast-writer", VirtualCameraScenario.class),
                new Case<Class<? extends Supplier<Map<String, Object>>>>("macos/sink", "fast-writer", MacVirtualCameraScenario.class)),
                (scenario, run) -> {
                    var result = SimLoader.run(scenario);
                    result.forEach(run::measure);
                    var written = ((Number) result.get("written")).longValue();
                    var read = ((Number) result.get("read")).longValue();
                    var reported = ((Number) result.get("reported")).longValue();
                    run.expect("some-read", read > 0, "the simulated reader read nothing");
                    run.expect("pictures", result.get("wrong").equals(0), result.get("wrong") + " pictures are not the ones written");
                    run.expect("accounted", written == read + reported, written + " pictures written, " + read
                            + " read and " + reported + " reported as dropped");
                });
    }
}

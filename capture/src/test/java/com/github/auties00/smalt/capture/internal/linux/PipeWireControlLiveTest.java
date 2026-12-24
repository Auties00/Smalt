package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.harness.live.ControlRules;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.Check;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.util.List;
import java.util.stream.Stream;

/** Sets every control of the cameras a PipeWire daemon publishes, read-only ones among them. */
@Tag("harness")
@Tag("harness-live")
@DisplayName("Controls of PipeWire cameras")
class PipeWireControlLiveTest {
    @TestFactory
    @DisplayName("a control either has the value set, or the change throws")
    Stream<DynamicTest> controls() throws Exception {
        return Check.of(PipeWireControlLiveTest.class).cases("pipewire-control", List.of(new Case<>("linux/pipewire-v4l2", "every-control", 0)),
                (_, run) -> {
                    Skip.unless(Boolean.parseBoolean(Skip.setting("smalt.harness.live", "SMALT_HARNESS_LIVE")), "opt-in:capture-live",
                            "set -Dsmalt.harness.live=true to change the controls of cameras");
                    Skip.unlessDevice(PipeWire.graphAvailable(), "pipewire-camera", "libpipewire-0.3.so.0 is not installed");
                    try (var graph = PipeWireGraph.open(-1)) {
                        Skip.unlessDevice(graph != null && !graph.cameras().isEmpty(), "pipewire-camera", "no PipeWire camera");
                        for (var node : graph.cameras()) {
                            var name = node.properties().getOrDefault("node.name", "camera " + node.id());
                            ControlRules.takenOrRefused(run, name, PipeWireCameraControls.query(PipeWireCameraControls.of(graph, node),
                                    node.properties(), graph.version()));
                        }
                    }
                });
    }
}

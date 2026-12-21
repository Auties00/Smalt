package com.github.auties00.smalt.capture.internal.linux;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Chooses the input of the echo canceller a capture with voice processing runs on PipeWire's sound server, from the
 * server's devices as {@code pipewire-pulse} lists them, and writes the module's arguments.
 */
@DisplayName("PipeWire echo canceller")
class PipeWireEchoCancelTest {
    private static final String PIPEWIRE = "PulseAudio (on PipeWire 1.0.5)";

    private static final PulseServer.Device MIC = source("alsa_input.pci-0000_00_1f.3.analog-stereo", null, null, false, 1);

    private static final PulseServer.Device MONITOR = source("smalt.monitor", "smalt", null, false, 2);

    private static final PulseServer.Device FILTER = source("echo-cancel-source", null, MIC.name(), false, 3);

    private static final PulseServer.Device SMART = source("smart-filter", null, null, true, 4);

    private static final PulseServer.Device OWN = source(PipeWireEchoCancel.PREFIX + "1-1", null, null, false, 5);

    private static final PulseServer.Device CANCELLER = new PulseServer.Device("echo-cancel-source", "Echo-Cancel Source", 48_000, 1,
            null, null, null, true, null, false, 6, null, PulseServer.Processing.ECHO_CANCELLER);

    private static PulseServer.Device source(String name, String monitor, String master, boolean smart, int index) {
        return new PulseServer.Device(name, name, 48_000, 2, monitor, null, null, true, master, smart, index, null);
    }

    private static PulseServer.Snapshot snapshot(String server, String defaultSource) {
        return new PulseServer.Snapshot(server, List.of(), List.of(MIC, MONITOR, FILTER, SMART, OWN, CANCELLER), null, defaultSource);
    }

    @Test
    @DisplayName("PipeWire's server processes a named input, or the default one, recording a sink's monitor through the sink")
    void input() {
        var snapshot = snapshot(PIPEWIRE, MONITOR.name());
        assertEquals(new PipeWireEchoCancel.Input(MIC.name(), MIC.name(), false), PipeWireEchoCancel.input(snapshot, MIC.name()));
        assertEquals(new PipeWireEchoCancel.Input(MONITOR.name(), "smalt", true), PipeWireEchoCancel.input(snapshot, MONITOR.name()));
        assertEquals(new PipeWireEchoCancel.Input(MONITOR.name(), "smalt", true),
                PipeWireEchoCancel.input(snapshot, Pulse.DEFAULT_SOURCE));
        assertEquals(new PipeWireEchoCancel.Input(MIC.name(), MIC.name(), false),
                PipeWireEchoCancel.input(snapshot(PIPEWIRE, MIC.name()), Pulse.DEFAULT_SOURCE));
    }

    @Test
    @DisplayName("PulseAudio, an unlisted input, a filter and an echo canceller's source, its own or another, are not processed")
    void none() {
        assertNull(PipeWireEchoCancel.input(snapshot("pulseaudio", MIC.name()), MIC.name()));
        assertNull(PipeWireEchoCancel.input(snapshot("pulseaudio", MIC.name()), Pulse.DEFAULT_SOURCE));
        var snapshot = snapshot(PIPEWIRE, null);
        assertNull(PipeWireEchoCancel.input(snapshot, Pulse.DEFAULT_SOURCE), "no default source");
        assertNull(PipeWireEchoCancel.input(snapshot, "gone"));
        assertNull(PipeWireEchoCancel.input(snapshot, FILTER.name()));
        assertNull(PipeWireEchoCancel.input(snapshot, SMART.name()));
        assertNull(PipeWireEchoCancel.input(snapshot, OWN.name()));
        assertNull(PipeWireEchoCancel.input(snapshot, CANCELLER.name()), "a canceller the user runs, which has no master");
        assertNull(PipeWireEchoCancel.input(snapshot(PIPEWIRE, CANCELLER.name()), Pulse.DEFAULT_SOURCE));
    }

    @Test
    @DisplayName("the module runs in monitor mode, its capture tied to the input, its nodes named after its source")
    void arguments() {
        assertEquals("{ monitor.mode = true"
                        + " capture.props = { node.name = \"smalt-echo-cancel-7-1-capture\" target.object = \"mic\""
                        + " node.dont-reconnect = true node.dont-fallback = true node.dont-move = true }"
                        + " source.props = { node.name = \"smalt-echo-cancel-7-1\" node.description = \"Echo cancellation of Smalt\""
                        + " priority.session = 0 }"
                        + " sink.props = { node.name = \"smalt-echo-cancel-7-1-echo\" } }",
                PipeWireEchoCancel.arguments("smalt-echo-cancel-7-1", new PipeWireEchoCancel.Input("mic", "mic", false)));
        var monitor = PipeWireEchoCancel.arguments("s", new PipeWireEchoCancel.Input("my \"sink\\.monitor", "my \"sink\\", true));
        assertEquals(true, monitor.contains(" target.object = \"my \\\"sink\\\\\" stream.capture.sink = true "), monitor);
        assertEquals(String.join(" ", List.of(PipeWire.ONLY_TARGET.split(" ")).stream().map(property -> property.replace("=", " = "))
                .toList()), "node.dont-reconnect = true node.dont-fallback = true node.dont-move = true",
                "the capture stream is tied to its target as every stream of this backend");
    }
}

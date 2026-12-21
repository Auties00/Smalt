package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.audio.AudioDevice;
import com.github.auties00.smalt.capture.audio.AudioDeviceFormat;
import com.github.auties00.smalt.capture.audio.AudioSampleFormat;
import com.github.auties00.smalt.capture.audio.VoiceProcessingState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Maps a synthetic sound-server snapshot (two ALSA cards, a Bluetooth sink and a null sink) to audio
 * devices, defaults and loopback sources.
 */
@DisplayName("sound-server devices")
class PulseDevicesTest {
    private static final PulseServer.Device ANALOG = new PulseServer.Device("alsa_output.pci-0000_00_1f.3.analog-stereo",
            "Built-in Audio Analog Stereo", 48_000, 2, "alsa_output.pci-0000_00_1f.3.analog-stereo.monitor", "0", "0", false, null, false, 1, null);
    private static final PulseServer.Device HDMI = new PulseServer.Device("alsa_output.pci-0000_01_00.1.hdmi-stereo",
            "HDMI Audio", 48_000, 2, "alsa_output.pci-0000_01_00.1.hdmi-stereo.monitor", "1", "3", false, null, false, 2, null);
    private static final PulseServer.Device BLUETOOTH = new PulseServer.Device("bluez_output.00_11_22_33_44_55.1",
            "Headphones", 44_100, 2, null, null, null, false, null, false, 3, "00:11:22:33:44:55");
    private static final PulseServer.Device NULL_SINK = new PulseServer.Device("smalt", "Smalt", 44_100, 2, "smalt.monitor",
            null, null, false, null, false, 4, null);
    private static final PulseServer.Device MIC = new PulseServer.Device("alsa_input.pci-0000_00_1f.3.analog-stereo",
            "Built-in Audio Analog Stereo", 48_000, 2, null, "0", "0", true, null, false, 5, null);
    private static final PulseServer.Device MONITOR = new PulseServer.Device("smalt.monitor", "Monitor of Smalt", 44_100, 2,
            "smalt", null, null, true, null, false, 6, null);
    private static final PulseServer.Device BROKEN = new PulseServer.Device("odd", "Odd", 0, 0, null, null, null, true, null, false, 7, null);

    private static final PulseServer.Snapshot SNAPSHOT = new PulseServer.Snapshot("pulseaudio",
            List.of(ANALOG, HDMI, BLUETOOTH, NULL_SINK), List.of(MIC, MONITOR, BROKEN), "smalt", "smalt.monitor");

    private static final Map<String, Integer> CARDS = Map.of("PCH", 0, "NVidia", 1);

    @Test
    @DisplayName("a sound-server device is its sink or source, the server aliases the default ones, a card device none")
    void serverTarget() {
        assertEquals(Optional.of("smalt"), PulseDevices.serverTarget(new AudioDevice.Output("pulse:smalt", "Smalt", true, List.of())));
        assertEquals(Optional.of("smalt.monitor"),
                PulseDevices.serverTarget(new AudioDevice.Input("pulse:smalt.monitor", "Monitor", false, List.of())));
        assertEquals(Optional.of(Pulse.DEFAULT_SINK), PulseDevices.serverTarget(new AudioDevice.Output("default", "Default", false, List.of())));
        assertEquals(Optional.of(Pulse.DEFAULT_SOURCE), PulseDevices.serverTarget(new AudioDevice.Input("pipewire", "PipeWire", false, List.of())));
        assertEquals(Optional.empty(), PulseDevices.serverTarget(new AudioDevice.Output("hw:CARD=PCH,DEV=0", "HDA", false, List.of())));
    }

    private static PulseServer.Device sink(int index, String name, int rate, int channels, Map<String, String> properties) {
        return new PulseServer.Device(name, "Headphones", rate, channels, name + ".monitor", null, null, false,
                properties.get("device.master_device"), false, index, PulseDevices.headset(properties::get));
    }

    private static PulseServer.Snapshot sinks(PulseServer.Device... sinks) {
        return new PulseServer.Snapshot("pulseaudio", List.of(sinks), List.of(), null, null);
    }

    /** The properties PulseAudio's module-bluez5-device gives a sink, with a made-up address. */
    private static Map<String, String> pulseAudio(String address, String protocol) {
        return Map.of("bluetooth.protocol", protocol, "device.description", "Headphones", "device.string", address, "device.api", "bluez",
                "device.class", "sound", "device.bus", "bluetooth", "device.form_factor", "headset",
                "bluez.path", "/org/bluez/hci0/dev_" + address.replace(':', '_'), "bluez.alias", "Headphones");
    }

    /** The properties pipewire-pulse gives a sink: those of WirePlumber's node and of its card, with a made-up address. */
    private static Map<String, String> pipeWire(String address, String profile) {
        return Map.of("api.bluez5.address", address, "api.bluez5.profile", profile, "device.api", "bluez5", "device.bus", "bluetooth",
                "device.id", "57", "media.class", "Audio/Sink", "node.name", "bluez_output." + address.replace(':', '_') + ".1");
    }

    @Test
    @DisplayName("a Bluetooth sink is identified by the address of its headset, other sinks by none")
    void headset() {
        assertEquals("02:00:5E:10:00:01", PulseDevices.headset(pulseAudio("02:00:5E:10:00:01", "a2dp_sink")::get));
        assertEquals("02:00:5E:10:00:01", PulseDevices.headset(pipeWire("02:00:5e:10:00:01", "headset-head-unit")::get));
        assertNull(PulseDevices.headset(Map.of("device.string", "front:0", "device.api", "alsa", "device.bus", "pci")::get));
        assertNull(PulseDevices.headset(Map.of("device.string", "02:00:5E:10:00:01", "device.bus", "usb")::get), "not a Bluetooth device");
        assertNull(PulseDevices.headset(Map.of("device.bus", "bluetooth")::get));
        assertNull(PulseDevices.headset(_ -> null));
    }

    @Test
    @DisplayName("a headset that switched its profile is found by its address, whatever its sink is called now")
    void headsetSink() {
        var stereo = sink(3, "bluez_sink.02_00_5E_10_00_01.a2dp_sink", 44_100, 2, pulseAudio("02:00:5E:10:00:01", "a2dp_sink"));
        var handsFree = sink(4, "bluez_sink.02_00_5E_10_00_01.headset_head_unit", 16_000, 1,
                pulseAudio("02:00:5E:10:00:01", "headset_head_unit"));
        var other = sink(5, "bluez_sink.02_00_5E_10_00_02.a2dp_sink", 44_100, 2, pulseAudio("02:00:5E:10:00:02", "a2dp_sink"));
        var headset = PulseDevices.headsetOf(sinks(ANALOG, stereo, other), stereo.name());
        assertEquals("02:00:5E:10:00:01", headset);
        assertEquals(Optional.of(handsFree.name()), PulseDevices.headsetSink(sinks(ANALOG, other, handsFree), headset, stereo.name()));
        assertEquals(Optional.empty(), PulseDevices.headsetSink(sinks(ANALOG, other), headset, stereo.name()),
                "a headset of the same name and model is another device");
        assertEquals(Optional.of(stereo.name()), PulseDevices.headsetSink(sinks(handsFree, stereo), headset, stereo.name()));
    }

    @Test
    @DisplayName("a new sink under the name of the old one has another index, and the filter of a headset is not the headset")
    void headsetSinkReplaced() {
        var stereo = sink(60, "bluez_output.02_00_5E_10_00_01.1", 48_000, 2, pipeWire("02:00:5E:10:00:01", "a2dp-sink"));
        var handsFree = sink(75, stereo.name(), 16_000, 1, pipeWire("02:00:5E:10:00:01", "headset-head-unit"));
        assertTrue(PulseDevices.listsSink(sinks(stereo), 60));
        assertFalse(PulseDevices.listsSink(sinks(handsFree), 60));
        assertFalse(PulseDevices.listsSink(sinks(handsFree), -1));
        var filter = sink(80, "filter", 48_000, 2, Map.of("device.bus", "bluetooth", "device.string", "02:00:5E:10:00:01",
                "device.master_device", stereo.name()));
        assertNull(PulseDevices.headsetOf(sinks(stereo, filter), "filter"));
        assertNull(PulseDevices.headsetOf(sinks(stereo), "filter"));
        assertEquals(Optional.empty(), PulseDevices.headsetSink(sinks(filter), "02:00:5E:10:00:01", stereo.name()));
    }

    private static PulseServer.Processing processing(String name, boolean source, String monitor, String master, boolean smart,
                                                     String driver, Map<String, String> properties) {
        return PulseDevices.processing(name, source, monitor, master, smart, driver, properties::get);
    }

    @Test
    @DisplayName("an echo canceller of PulseAudio or PipeWire is told apart from a device, a monitor and another filter")
    void processing() {
        var canceller = PulseServer.Processing.ECHO_CANCELLER;
        assertEquals(canceller, processing("mic.echo-cancel", true, null, "mic", false, "module-echo-cancel.c",
                Map.of("device.class", "filter")), "PulseAudio's module-echo-cancel");
        assertEquals(canceller, processing("ec", true, null, "mic", false, "../src/modules/echo-cancel/module-echo-cancel.c",
                Map.of("device.class", "filter")), "PulseAudio's module-echo-cancel, built with its path");
        assertEquals(canceller, processing("echo-cancel-source", true, null, null, false, "PipeWire",
                Map.of("node.link-group", "echo-cancel-42", "node.virtual", "true")), "PipeWire's echo canceller");
        assertEquals(canceller, processing("echo-cancel-source", true, null, null, false, "PipeWire",
                Map.of("node.group", "echo-cancel-4242-7")), "PipeWire's echo canceller, named after its process");
        assertEquals(canceller, processing("ec", true, null, null, false, null, Map.of("node.group", "echo-cancel-7")),
                "PipeWire's echo canceller by its node group");
        assertEquals(canceller, processing(PipeWireEchoCancel.PREFIX + "1-1", true, null, null, false, "PipeWire", Map.of()),
                "this process's own");
        var none = PulseServer.Processing.NONE;
        assertEquals(none, processing("alsa_input.pci-0000_00_1f.3.analog-stereo", true, null, null, false, "module-alsa-card.c",
                Map.of("device.class", "sound")), "a microphone");
        assertEquals(none, processing("smalt.monitor", true, "smalt", null, false, "module-null-sink.c",
                Map.of("device.class", "monitor", "node.virtual", "true")), "the monitor of a virtual sink");
        assertEquals(none, processing("speakers", false, "speakers.monitor", null, false, "PipeWire", Map.of()), "a sink");
        assertEquals(none, processing("mic.echo-cancel.monitor", true, "mic.echo-cancel", null, false, "module-echo-cancel.c",
                Map.of("device.class", "monitor")), "the monitor of PulseAudio's echo canceller's sink");
        assertEquals(none, processing("echo-cancel-sink.monitor", true, "echo-cancel-sink", null, false, "PipeWire",
                Map.of("node.group", "echo-cancel-12-3", "node.virtual", "true")), "the monitor of PipeWire's echo canceller's sink");
        assertEquals(none, processing(PipeWireEchoCancel.PREFIX + "1-1-echo.monitor", true, PipeWireEchoCancel.PREFIX + "1-1-echo",
                null, false, "PipeWire", Map.of()), "the monitor of this process's own canceller's sink");
        var other = PulseServer.Processing.OTHER;
        assertEquals(other, processing("mic.remapped", true, null, "mic", false, "module-remap-source.c", Map.of()), "a remapped source");
        assertEquals(other, processing("eq", false, "eq.monitor", "speakers", false, "PipeWire", Map.of()), "a filter sink");
        assertEquals(other, processing("noise", true, null, null, true, "PipeWire", Map.of()), "a smart filter");
        assertEquals(other, processing("virtual-mic", true, null, null, false, "PipeWire", Map.of("node.virtual", "true")),
                "a virtual source");
        assertEquals(other, processing("ladspa", true, null, null, false, "module-ladspa-source.c",
                Map.of("device.class", "filter")), "a filter without a master");
        assertEquals(other, processing("group", true, null, null, false, "PipeWire",
                Map.of("node.link-group", "filter-chain-3", "node.virtual", "true")), "PipeWire's filter chain");
    }

    @Test
    @DisplayName("a voice capture is processed on an echo canceller, not on a device or a monitor, and unknown on another filter")
    void voiceProcessing() {
        var canceller = new PulseServer.Device(MIC.name() + ".echo-cancel", "Echo canceled", 48_000, 1, null, null, null, true,
                MIC.name(), false, 8, null, PulseServer.Processing.ECHO_CANCELLER);
        var remapped = new PulseServer.Device("remapped", "Remapped", 48_000, 1, null, null, null, true, MIC.name(), false, 9, null);
        var snapshot = new PulseServer.Snapshot("pulseaudio", List.of(NULL_SINK), List.of(MIC, MONITOR, canceller, remapped),
                "smalt", MIC.name());
        assertEquals(VoiceProcessingState.APPLIED, PulseDevices.voiceProcessing(snapshot, canceller.name()));
        assertEquals(VoiceProcessingState.NOT_APPLIED, PulseDevices.voiceProcessing(snapshot, MIC.name()));
        assertEquals(VoiceProcessingState.NOT_APPLIED, PulseDevices.voiceProcessing(snapshot, MONITOR.name()));
        assertEquals(VoiceProcessingState.UNKNOWN, PulseDevices.voiceProcessing(snapshot, remapped.name()));
        assertEquals(VoiceProcessingState.UNKNOWN, PulseDevices.voiceProcessing(snapshot, null), "a server that does not say");
        assertEquals(VoiceProcessingState.UNKNOWN, PulseDevices.voiceProcessing(snapshot, "unplugged"));
        assertEquals(VoiceProcessingState.UNKNOWN, PulseDevices.voiceProcessing(snapshot, NULL_SINK.name()), "a sink is no source");
    }

    @Test
    @DisplayName("a stream of a named device goes on only on it or on a filter of it, one of a default device also on another")
    void serves() {
        var mic = MIC.name();
        var other = new PulseServer.Device("webcam", "Webcam", 48_000, 1, null, null, null, true, null, false, 8, null);
        var cancelled = new PulseServer.Device(mic + ".echo-cancel", "Echo canceled", 48_000, 1, null, null, null, true, mic, false, 9, null);
        var smart = new PulseServer.Device("effect", "Effect", 48_000, 2, null, null, null, false, null, true, 10, null);
        var snapshot = new PulseServer.Snapshot("pulseaudio", List.of(ANALOG, NULL_SINK, smart),
                List.of(MIC, MONITOR, other, cancelled), "smalt", mic);
        assertTrue(PulseDevices.serves(snapshot, false, mic, mic));
        assertTrue(PulseDevices.serves(snapshot, false, cancelled.name(), mic));
        assertTrue(PulseDevices.serves(snapshot, false, null, mic), "a server that does not say");
        assertFalse(PulseDevices.serves(snapshot, false, "webcam", mic));
        assertFalse(PulseDevices.serves(snapshot, false, cancelled.name(), "webcam"), "the filter of another source");
        assertFalse(PulseDevices.serves(snapshot, false, mic, "smalt.monitor"), "a microphone in place of a loopback");
        assertFalse(PulseDevices.serves(snapshot, false, "unplugged", mic));
        assertTrue(PulseDevices.serves(snapshot, true, "effect", "smalt"));
        assertFalse(PulseDevices.serves(snapshot, true, ANALOG.name(), "smalt"));
        assertTrue(PulseDevices.serves(snapshot, true, ANALOG.name(), Pulse.DEFAULT_SINK));
        assertTrue(PulseDevices.serves(snapshot, false, "webcam", Pulse.DEFAULT_SOURCE));
        assertTrue(PulseDevices.serves(snapshot, false, "smalt.monitor", Pulse.DEFAULT_MONITOR));
        assertFalse(PulseDevices.serves(snapshot, false, mic, Pulse.DEFAULT_MONITOR), "a microphone in place of the default output");
    }

    private static Optional<String> monitor(String id) {
        return PulseDevices.monitorOf(id, SNAPSHOT, card -> Optional.ofNullable(CARDS.get(card)));
    }

    @Test
    @DisplayName("sinks and sources become prefixed devices with the server's defaults and native formats")
    void devices() {
        var outputs = PulseDevices.outputs(SNAPSHOT);
        assertEquals(List.of("pulse:alsa_output.pci-0000_00_1f.3.analog-stereo", "pulse:alsa_output.pci-0000_01_00.1.hdmi-stereo",
                "pulse:bluez_output.00_11_22_33_44_55.1", "pulse:smalt"), outputs.stream().map(AudioDevice::id).toList());
        assertEquals(List.of(false, false, false, true), outputs.stream().map(AudioDevice::defaultDevice).toList());
        assertEquals(List.of(new AudioDeviceFormat(44_100, 2, AudioSampleFormat.FLOAT32)), outputs.get(2).formats());
        assertEquals("Headphones", outputs.get(2).name());
        var inputs = PulseDevices.inputs(SNAPSHOT);
        assertEquals(List.of("pulse:alsa_input.pci-0000_00_1f.3.analog-stereo", "pulse:smalt.monitor", "pulse:odd"),
                inputs.stream().map(AudioDevice::id).toList());
        assertTrue(inputs.get(1).defaultDevice());
        assertEquals(List.of(), inputs.get(2).formats(), "a device without a rate has no format");
        assertTrue(PulseDevices.owns("pulse:smalt"));
        assertFalse(PulseDevices.owns("pulse"));
        assertEquals("smalt.monitor", PulseDevices.serverName("pulse:smalt.monitor"));
    }

    @Test
    @DisplayName("the server's default comes first, and the ALSA default keeps its place and flag only without one")
    void merge() {
        var alsa = List.of(new AudioDevice.Output("default", "Default", true, List.of()),
                new AudioDevice.Output("hw:CARD=PCH,DEV=0", "PCH", false, List.of()));
        var unflag = (java.util.function.Function<AudioDevice.Output, AudioDevice.Output>)
                device -> new AudioDevice.Output(device.id(), device.name(), false, device.formats());
        var merged = PulseDevices.merge(alsa, PulseDevices.outputs(SNAPSHOT), unflag);
        assertEquals(6, merged.size());
        assertEquals(List.of("pulse:smalt", "default", "hw:CARD=PCH,DEV=0"),
                merged.stream().limit(3).map(AudioDevice::id).toList());
        assertEquals(6, merged.stream().map(AudioDevice::id).distinct().count());
        assertEquals(List.of("pulse:smalt"), merged.stream().filter(AudioDevice::defaultDevice).map(AudioDevice::id).toList());
        var noDefault = new PulseServer.Snapshot("pulseaudio", List.of(ANALOG), List.of(), null, null);
        var kept = PulseDevices.merge(alsa, PulseDevices.outputs(noDefault), unflag);
        assertEquals(List.of("default"), kept.stream().filter(AudioDevice::defaultDevice).map(AudioDevice::id).toList());
        assertEquals("default", kept.getFirst().id());
    }

    @Test
    @DisplayName("the loopback of an output is the monitor of the sink it plays to")
    void loopback() {
        assertEquals(Optional.of("smalt.monitor"), monitor("pulse:smalt"));
        assertEquals(Optional.of("bluez_output.00_11_22_33_44_55.1.monitor"), monitor("pulse:bluez_output.00_11_22_33_44_55.1"),
                "a sink without a reported monitor uses the server's naming");
        assertEquals(Optional.empty(), monitor("pulse:gone"));
        for (var alias : List.of("default", "pulse", "pipewire")) {
            assertEquals(Optional.of(Pulse.DEFAULT_MONITOR), monitor(alias), alias);
        }
        assertEquals(Optional.of(ANALOG.monitor()), monitor("hw:CARD=PCH,DEV=0"));
        assertEquals(Optional.of(ANALOG.monitor()), monitor("plughw:CARD=PCH,DEV=0"));
        assertEquals(Optional.of(ANALOG.monitor()), monitor("sysdefault:CARD=PCH"));
        assertEquals(Optional.of(ANALOG.monitor()), monitor("hw:CARD=0,DEV=0"), "a numeric card");
        assertEquals(Optional.empty(), monitor("hw:CARD=PCH,DEV=1"), "no sink drives device 1");
        assertEquals(Optional.of(HDMI.monitor()), monitor("hdmi:CARD=NVidia,DEV=0"), "an HDMI index is not a PCM number");
        assertEquals(Optional.empty(), monitor("hw:CARD=USB,DEV=0"), "an unknown card");
        assertEquals(Optional.empty(), monitor("null"));
        assertEquals(Optional.empty(), monitor("hw:CARD=99999999999999,DEV=0"), "a card number beyond int");
    }
}

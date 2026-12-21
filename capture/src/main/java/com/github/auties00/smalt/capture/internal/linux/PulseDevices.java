package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.audio.AudioDevice;
import com.github.auties00.smalt.capture.audio.AudioDeviceFormat;
import com.github.auties00.smalt.capture.audio.AudioSampleFormat;
import com.github.auties00.smalt.capture.audio.VoiceProcessingState;
import com.github.auties00.smalt.capture.internal.audio.BluetoothHeadset;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * Turns the sinks and sources of the sound server into audio devices and finds the monitor
 * source that is the loopback of an output.
 *
 * <p>A sound-server device has the identifier {@value #PREFIX} followed by the server's name of
 * the sink or source, so it never collides with an ALSA device name. While a server answers, its
 * default sink and source are the default devices, so a change of the server's default is a change
 * of the default device; the ALSA {@code default} device, which follows the server's default by
 * itself, stays listed but is not flagged. Sources include the monitor source of every sink.
 *
 * <p>The loopback of an output is the monitor source of the sink it plays to: of the named sink
 * for a sound-server device, of the server's default sink ({@value Pulse#DEFAULT_MONITOR}) for the
 * ALSA {@code default}, {@code pulse} and {@code pipewire} devices, and for an ALSA device naming a
 * card ({@code hw:CARD=X,DEV=N}, {@code plughw:...}, {@code sysdefault:CARD=X}, {@code hdmi:...})
 * of the sink the server drives that card with, its {@code alsa.card} (or PipeWire's
 * {@code api.alsa.card}) property matching the card's number and, when the name gives one,
 * {@code alsa.device} the device number.
 */
final class PulseDevices {
    /**
     * The prefix of the identifiers of sound-server devices.
     */
    static final String PREFIX = "pulse:";

    /**
     * The ALSA devices that reach the sound server's defaults.
     */
    private static final List<String> SERVER_ALIASES = List.of(AlsaDevices.DEFAULT, "pulse", "pipewire");

    /**
     * The {@code CARD=} argument of an ALSA device name.
     */
    private static final Pattern CARD = Pattern.compile("[:,]CARD=([^,]+)");

    /**
     * The {@code DEV=} argument of an ALSA device name.
     */
    private static final Pattern DEV = Pattern.compile("[:,]DEV=(\\d+)");

    /**
     * The target of a {@code /proc/asound} card link, {@code cardN}.
     */
    private static final Pattern CARD_LINK = Pattern.compile("card(\\d+)");

    /**
     * What names an echo canceller: the {@code driver} of PulseAudio's {@code module-echo-cancel} (its source file) and
     * the {@code node.group} and {@code node.link-group} PipeWire's {@code libpipewire-module-echo-cancel} gives its
     * nodes ({@code echo-cancel-<id>}).
     */
    private static final String ECHO_CANCEL = "echo-cancel";

    private PulseDevices() {
        throw new AssertionError();
    }

    /**
     * Returns whether an identifier names a sound-server device.
     *
     * @param id the identifier
     * @return whether it starts with {@value #PREFIX}
     */
    static boolean owns(String id) {
        return id.startsWith(PREFIX);
    }

    /**
     * Returns whether a name is that of a default device, which the server may change.
     *
     * @param name the name of a sink or source
     * @return whether it is {@link Pulse#DEFAULT_SINK}, {@link Pulse#DEFAULT_SOURCE} or {@link Pulse#DEFAULT_MONITOR}
     */
    static boolean isDefault(String name) {
        return name.equals(Pulse.DEFAULT_SINK) || name.equals(Pulse.DEFAULT_SOURCE) || name.equals(Pulse.DEFAULT_MONITOR);
    }

    /**
     * Returns whether the server has a sink or source.
     *
     * @param snapshot the server's devices
     * @param sink whether the name is a sink's rather than a source's
     * @param name the server's name of the device
     * @return whether the server lists it
     */
    static boolean lists(PulseServer.Snapshot snapshot, boolean sink, String name) {
        return find(snapshot, sink, name) != null;
    }

    /**
     * Returns the Bluetooth headset a sink belongs to.
     *
     * @param snapshot the server's devices
     * @param name the server's name of the sink
     * @return the hardware address of the headset, or {@code null} when the sink is not listed or of no headset
     */
    static String headsetOf(PulseServer.Snapshot snapshot, String name) {
        var sink = find(snapshot, true, name);
        return sink == null || sink.master() != null ? null : sink.headset();
    }

    /**
     * Returns whether the server has the sink with an index.
     *
     * @param snapshot the server's devices
     * @param index the index, or {@code -1} for none
     * @return whether the server lists it
     */
    static boolean listsSink(PulseServer.Snapshot snapshot, int index) {
        return index != -1 && snapshot.sinks().stream().anyMatch(sink -> sink.index() == index);
    }

    /**
     * Finds the sink a Bluetooth headset has now, whose name and format differ between its profiles.
     *
     * @param snapshot the server's devices
     * @param headset the hardware address of the headset
     * @param name the name the headset's sink had, preferred when the headset has several
     * @return the server's name of the sink, or empty while the headset has none
     */
    static Optional<String> headsetSink(PulseServer.Snapshot snapshot, String headset, String name) {
        var sinks = snapshot.sinks().stream().filter(sink -> headset.equals(sink.headset()) && sink.master() == null)
                .map(PulseServer.Device::name).toList();
        return sinks.contains(name) ? Optional.of(name) : sinks.stream().findFirst();
    }

    /**
     * Reads the hardware address of the Bluetooth headset a sink or source belongs to: the
     * {@code api.bluez5.address} of PipeWire, or the {@code device.string} of a device on PulseAudio's
     * {@code bluetooth} bus.
     *
     * @param property returns a property of the sink or source, or {@code null}
     * @return the address, or {@code null} when the device is not a Bluetooth one
     */
    static String headset(UnaryOperator<String> property) {
        var address = BluetoothHeadset.address(property.apply("api.bluez5.address"));
        if (address != null) {
            return address;
        }
        return "bluetooth".equals(property.apply("device.bus")) ? BluetoothHeadset.address(property.apply("device.string")) : null;
    }

    /**
     * Returns what a sink or source does to the audio that passes it.
     *
     * <p>The monitor of a sink processes nothing, even that of an echo canceller's sink, which carries the
     * canceller's driver and node group and records what plays on the sink. Otherwise an echo canceller is a source of
     * this process's own canceller ({@link PipeWireEchoCancel#PREFIX}), one whose driver is PulseAudio's
     * {@code module-echo-cancel}, or one in the node group of PipeWire's {@code libpipewire-module-echo-cancel}; and a
     * filter (a master device, a smart filter, the {@code filter} device class) or a virtual node
     * ({@code node.virtual}) does what the server does not describe.
     *
     * @param name the server's name of the device
     * @param source whether the device is a source
     * @param monitor the name of the sink a source monitors, or of a sink's monitor source, or {@code null}
     * @param master the name of the device this one filters, or {@code null}
     * @param smartFilter whether the device is a smart filter of PipeWire's session manager
     * @param driver the device's driver, or {@code null}
     * @param property returns a property of the device, or {@code null}
     * @return the processing
     */
    static PulseServer.Processing processing(String name, boolean source, String monitor, String master, boolean smartFilter,
                                             String driver, UnaryOperator<String> property) {
        if (source && monitor != null) {
            // the monitor of an echo canceller's sink has its driver and node group, and records the far end
            return PulseServer.Processing.NONE;
        }
        if (name.startsWith(PipeWireEchoCancel.PREFIX) || driver != null && driver.contains(ECHO_CANCEL)
            || echoGroup(property.apply("node.group")) || echoGroup(property.apply("node.link-group"))) {
            return PulseServer.Processing.ECHO_CANCELLER;
        }
        if (master != null || smartFilter || "filter".equals(property.apply("device.class"))
            || "true".equals(property.apply("node.virtual"))) {
            return PulseServer.Processing.OTHER;
        }
        return PulseServer.Processing.NONE;
    }

    /**
     * Returns whether a node group is one of PipeWire's echo canceller.
     */
    private static boolean echoGroup(String group) {
        return group != null && group.startsWith(ECHO_CANCEL + "-");
    }

    /**
     * Returns whether an echo canceller of the sound server processes what a capture stream records.
     *
     * @param snapshot the server's devices
     * @param connected the name of the source the stream is connected to, or {@code null} when the server did not
     * say
     * @return {@link VoiceProcessingState#APPLIED} for an echo canceller, {@link VoiceProcessingState#NOT_APPLIED}
     * for a device or a monitor, {@link VoiceProcessingState#UNKNOWN} for another filter or virtual source, or a
     * source the server does not name or list
     */
    static VoiceProcessingState voiceProcessing(PulseServer.Snapshot snapshot, String connected) {
        var source = connected == null ? null : find(snapshot, false, connected);
        if (source == null) {
            return VoiceProcessingState.UNKNOWN;
        }
        return switch (source.processing()) {
            case ECHO_CANCELLER -> VoiceProcessingState.APPLIED;
            case NONE -> VoiceProcessingState.NOT_APPLIED;
            case OTHER -> VoiceProcessingState.UNKNOWN;
        };
    }

    private static PulseServer.Device find(PulseServer.Snapshot snapshot, boolean sink, String name) {
        return (sink ? snapshot.sinks() : snapshot.sources()).stream().filter(device -> device.name().equals(name)).findFirst().orElse(null);
    }

    /**
     * Returns whether a stream is on the device it was opened for.
     *
     * <p>A named device is served by itself, by a filter of it that the server moved the stream to, and by a
     * smart filter, which PipeWire's session manager places between a stream and its target. The monitor of the
     * default sink may become that of another sink, but not a microphone; the default sink or source may become
     * any other.
     *
     * @param snapshot the server's devices
     * @param playback whether the stream plays
     * @param connected the name of the sink or source the stream is connected to, or {@code null} when the
     * server did not say, which is accepted
     * @param target the name the stream was opened with
     * @return whether the stream may go on
     */
    static boolean serves(PulseServer.Snapshot snapshot, boolean playback, String connected, String target) {
        if (connected == null || connected.equals(target) || target.equals(Pulse.DEFAULT_SINK) || target.equals(Pulse.DEFAULT_SOURCE)) {
            return true;
        }
        var device = find(snapshot, playback, connected);
        if (device == null) {
            return false;
        }
        return target.equals(Pulse.DEFAULT_MONITOR) ? device.monitor() != null
                : target.equals(device.master()) || device.smartFilter();
    }

    /**
     * Returns the server's name of a sound-server device.
     *
     * @param id the identifier, which {@link #owns(String)}
     * @return the sink or source name
     */
    static String serverName(String id) {
        return id.substring(PREFIX.length());
    }

    /**
     * Returns the sink or source of the sound server a device is: the named one for a sound-server
     * device, the server's default one ({@value Pulse#DEFAULT_SINK}, {@value Pulse#DEFAULT_SOURCE}) for
     * the ALSA {@code default}, {@code pulse} and {@code pipewire} devices.
     *
     * @param device the device to map
     * @return the server's name of the sink or source, or empty for an ALSA device the server does not
     * stand behind
     */
    static Optional<String> serverTarget(AudioDevice device) {
        if (owns(device.id())) {
            return Optional.of(serverName(device.id()));
        }
        if (SERVER_ALIASES.contains(device.id())) {
            return Optional.of(device.direction() == AudioDevice.Direction.INPUT ? Pulse.DEFAULT_SOURCE : Pulse.DEFAULT_SINK);
        }
        return Optional.empty();
    }

    /**
     * Lists the sources as inputs, the default source flagged.
     *
     * @param snapshot the server's devices
     * @return the inputs
     */
    static List<AudioDevice.Input> inputs(PulseServer.Snapshot snapshot) {
        return snapshot.sources().stream().map(source -> new AudioDevice.Input(PREFIX + source.name(), source.description(),
                source.name().equals(snapshot.defaultSource()), formats(source))).toList();
    }

    /**
     * Lists the sinks as outputs, the default sink flagged.
     *
     * @param snapshot the server's devices
     * @return the outputs
     */
    static List<AudioDevice.Output> outputs(PulseServer.Snapshot snapshot) {
        return snapshot.sinks().stream().map(sink -> new AudioDevice.Output(PREFIX + sink.name(), sink.description(),
                sink.name().equals(snapshot.defaultSink()), formats(sink))).toList();
    }

    /**
     * Returns the native format of a sink or source.
     *
     * @param device the sink or source
     * @return its sample rate and channel count in 32-bit floats, or nothing when the server reported none
     */
    private static List<AudioDeviceFormat> formats(PulseServer.Device device) {
        if (device.sampleRate() <= 0 || device.channels() <= 0) {
            return List.of();
        }
        return List.of(new AudioDeviceFormat(device.sampleRate(), device.channels(), AudioSampleFormat.FLOAT32));
    }

    /**
     * Merges the ALSA devices with the server's, clearing the default flag of the ALSA devices when
     * the server has a default.
     *
     * @param alsa the ALSA devices
     * @param server the server's devices
     * @param unflag rebuilds an ALSA device without its default flag
     * @param <D> the device type
     * @return the server's default device, if it has one, then the ALSA devices and the server's others
     */
    static <D extends AudioDevice> List<D> merge(List<D> alsa, List<D> server, Function<D, D> unflag) {
        var merged = new ArrayList<D>(alsa.size() + server.size());
        var serverDefault = server.stream().filter(AudioDevice::defaultDevice).findFirst();
        serverDefault.ifPresent(merged::add);
        for (var device : alsa) {
            merged.add(serverDefault.isPresent() && device.defaultDevice() ? unflag.apply(device) : device);
        }
        for (var device : server) {
            if (serverDefault.isEmpty() || device != serverDefault.get()) {
                merged.add(device);
            }
        }
        return List.copyOf(merged);
    }

    /**
     * Finds the source that is the loopback of an output.
     *
     * @param id the output's identifier
     * @param snapshot the server's devices
     * @param cards resolves an ALSA card identifier to its number
     * @return the source name, or empty when no sink of the server plays to the output
     */
    static Optional<String> monitorOf(String id, PulseServer.Snapshot snapshot, Function<String, Optional<Integer>> cards) {
        if (owns(id)) {
            var name = serverName(id);
            return snapshot.sinks().stream().filter(sink -> sink.name().equals(name)).findFirst()
                    .map(sink -> sink.monitor() != null ? sink.monitor() : sink.name() + ".monitor");
        }
        if (SERVER_ALIASES.contains(id)) {
            return Optional.of(Pulse.DEFAULT_MONITOR);
        }
        var card = CARD.matcher(id);
        if (!card.find()) {
            return Optional.empty();
        }
        var cardId = card.group(1);
        Optional<Integer> number;
        if (cardId.chars().allMatch(digit -> digit >= '0' && digit <= '9')) {
            if (cardId.length() > 9) {
                return Optional.empty();
            }
            number = Optional.of(Integer.parseInt(cardId));
        } else {
            number = cards.apply(cardId);
        }
        if (number.isEmpty()) {
            return Optional.empty();
        }
        var dev = DEV.matcher(id);
        var device = dev.find() && !id.startsWith("hdmi:") ? dev.group(1) : null;
        var cardNumber = Integer.toString(number.get());
        return snapshot.sinks().stream()
                .filter(sink -> cardNumber.equals(sink.alsaCard()) && (device == null || device.equals(sink.alsaDevice())))
                .findFirst()
                .map(sink -> sink.monitor() != null ? sink.monitor() : sink.name() + ".monitor");
    }

    /**
     * Resolves an ALSA card identifier to its number through {@code /proc/asound}.
     *
     * @param id the card identifier, such as {@code PCH}
     * @return the card number, or empty when no such card exists
     */
    static Optional<Integer> cardNumber(String id) {
        try {
            var link = Files.readSymbolicLink(Path.of("/proc/asound").resolve(id)).getFileName().toString();
            var matcher = CARD_LINK.matcher(link);
            return matcher.matches() ? Optional.of(Integer.parseInt(matcher.group(1))) : Optional.empty();
        } catch (IOException | IllegalArgumentException exception) {
            return Optional.empty();
        }
    }
}

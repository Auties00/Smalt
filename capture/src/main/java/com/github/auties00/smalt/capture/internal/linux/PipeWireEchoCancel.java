package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.exception.CaptureException;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Cancels the echo of what the default output plays in an input, for a capture with voice processing on PipeWire's
 * sound server ({@code pipewire-pulse}), which inserts no filter a stream asks for.
 *
 * <p>Loading connects to the user's PipeWire daemon ({@link PipeWireGraph}) and loads
 * {@code libpipewire-module-echo-cancel} into this process in its monitor mode: the module records the input with a
 * capture stream tied to it ({@link PipeWire#ONLY_TARGET}), takes what the default sink plays from that sink's
 * monitor as the echo to remove, and publishes the processed input as a source of its own, named with
 * {@value #PREFIX}, which the session records through the sound server as it records any source. When the input goes
 * away the module unloads itself, and its source goes away with it. Closing the connection unloads the module; a
 * process that ends without closing it leaves nothing behind, since the daemon removes the nodes of a client that
 * disconnects.
 */
final class PipeWireEchoCancel implements AutoCloseable {
    /**
     * The prefix of the names of the module's nodes.
     */
    static final String PREFIX = "smalt-echo-cancel-";

    /**
     * The module loaded.
     */
    private static final String MODULE = "libpipewire-module-echo-cancel";

    /**
     * The number of the next echo canceller of this process.
     */
    private static final AtomicInteger NEXT = new AtomicInteger();

    /**
     * The connection that runs the module.
     */
    private final PipeWireGraph graph;

    /**
     * The input processed.
     */
    private final Input input;

    /**
     * The name of the module's source.
     */
    private final String source;

    private PipeWireEchoCancel(PipeWireGraph graph, Input input, String source) {
        this.graph = graph;
        this.input = input;
        this.source = source;
    }

    /**
     * What the module's capture stream records.
     *
     * @param source the sound server's name of the source processed
     * @param target the node the stream records: the source, or the sink whose monitor the source is
     * @param sinkMonitor whether {@code target} is a sink whose monitor is recorded
     */
    record Input(String source, String target, boolean sinkMonitor) {
    }

    /**
     * Returns the input an echo canceller of this class records for a capture with voice processing.
     *
     * @param snapshot the sound server's devices
     * @param source the server's name of the source the capture records, or {@link Pulse#DEFAULT_SOURCE}
     * @return the input, or {@code null} when the server is not PipeWire's, the source is not listed, or it is a filter
     * or an echo canceller already
     */
    static Input input(PulseServer.Snapshot snapshot, String source) {
        if (!snapshot.server().contains("PipeWire")) {
            return null;
        }
        var name = source.equals(Pulse.DEFAULT_SOURCE) ? snapshot.defaultSource() : source;
        if (name == null || name.startsWith(PREFIX)) {
            return null;
        }
        for (var device : snapshot.sources()) {
            if (device.name().equals(name)) {
                if (device.master() != null || device.smartFilter() || device.processing() == PulseServer.Processing.ECHO_CANCELLER) {
                    return null;
                }
                return device.monitor() != null ? new Input(name, device.monitor(), true) : new Input(name, name, false);
            }
        }
        return null;
    }

    /**
     * Loads an echo canceller of an input.
     *
     * @param input the source to process and the node the module records for it
     * @return the echo canceller, or {@code null} when PipeWire's library, its daemon or the module is missing
     */
    static PipeWireEchoCancel load(Input input) {
        PipeWireGraph graph;
        try {
            graph = PipeWireGraph.open(-1);
        } catch (CaptureException.Unsupported | CaptureException.DeviceFailure unavailable) {
            return null;
        }
        if (graph == null) {
            return null;
        }
        var source = PREFIX + ProcessHandle.current().pid() + "-" + NEXT.incrementAndGet();
        if (!graph.loadModule(MODULE, arguments(source, input))) {
            graph.close();
            return null;
        }
        return new PipeWireEchoCancel(graph, input, source);
    }

    /**
     * Returns the module's arguments: the monitor mode, which takes the echo from the default sink's monitor, the
     * capture stream tied to the input, and the names of the nodes. The source has the lowest session priority, so
     * that the session manager never makes it the default.
     *
     * @param source the name of the module's source, from which the other nodes are named
     * @param input the node the module's capture stream records
     * @return the arguments, an object in PipeWire's JSON dialect
     */
    static String arguments(String source, Input input) {
        return "{ monitor.mode = true"
                + " capture.props = { node.name = " + quote(source + "-capture") + " target.object = " + quote(input.target())
                + (input.sinkMonitor() ? " stream.capture.sink = true" : "")
                + " node.dont-reconnect = true node.dont-fallback = true node.dont-move = true }"
                + " source.props = { node.name = " + quote(source) + " node.description = \"Echo cancellation of Smalt\""
                + " priority.session = 0 }"
                + " sink.props = { node.name = " + quote(source + "-echo") + " } }";
    }

    /**
     * Quotes a string of PipeWire's JSON dialect.
     */
    private static String quote(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    /**
     * {@return the input processed}
     */
    Input input() {
        return input;
    }

    /**
     * Returns the source the module publishes.
     *
     * @return the server's name of the source
     */
    String source() {
        return source;
    }

    /**
     * Unloads the module and closes the connection.
     */
    @Override
    public void close() {
        graph.close();
    }
}

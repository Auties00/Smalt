package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.Native;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/**
 * A connection to the PulseAudio-protocol sound server of the session: PulseAudio, or PipeWire
 * through {@code pipewire-pulse}.
 *
 * <p>The connection runs a {@code pa_threaded_mainloop}, whose thread runs the callbacks; every
 * request is issued with the loop's lock held and waits, releasing the lock, until its callback
 * signals. A connection either lists the server's sinks, sources and defaults
 * ({@link #snapshot()}), or reports their changes ({@link #subscribe(Runnable)}), or both; it also
 * lists the playback streams and the sinks' monitors ({@link #sinkInputs()}, {@link #sinkMonitors()})
 * for the streams of a {@link PulseRecorder}, reports the changes of the playback streams
 * ({@link #subscribeSinkInputs(Runnable)}), and reads and sets the volume and mute of a sink or source
 * ({@link #level(boolean, String)}). The server is never spawned: without a running server
 * {@link #connect()} returns {@code null}.
 * Instances are thread-safe; {@link #close()} stops the loop before it frees the callbacks.
 */
final class PulseServer implements AutoCloseable {
    /**
     * The client name the server shows.
     */
    private static final String CLIENT_NAME = "Smalt";

    /**
     * The arena of the callback stubs, closed after the loop stopped.
     */
    private final Arena arena = Arena.ofShared();

    /**
     * The main loop.
     */
    private final MemorySegment mainloop;

    /**
     * The context.
     */
    private final MemorySegment context;

    /**
     * The callback of the sink and source lists.
     */
    private final MemorySegment infoCallback;

    /**
     * The callback of the server information.
     */
    private final MemorySegment serverCallback;

    /**
     * The callback of subscribed events.
     */
    private final MemorySegment subscribeCallback;

    /**
     * The callback of an accepted subscription or a finished volume request.
     */
    private final MemorySegment successCallback;

    /**
     * The callback of the playback stream list.
     */
    private final MemorySegment sinkInputCallback;

    /**
     * The callback of the sink list read for the monitors.
     */
    private final MemorySegment monitorCallback;

    /**
     * The callback of a sink or source read by name for its volume.
     */
    private final MemorySegment levelCallback;

    /**
     * The volume of the sink or source last read by name, a {@code pa_cvolume}; guarded by the loop's lock.
     */
    private final MemorySegment volume;

    /**
     * The playback streams of the list being received; guarded by the loop's lock.
     */
    private List<SinkInput> receivedInputs;

    /**
     * The monitors of the sink list being received; guarded by the loop's lock.
     */
    private Map<Integer, String> receivedMonitors;

    /**
     * The mute of the sink or source last read by name, or {@code null} when none was found; guarded by
     * the loop's lock.
     */
    private Boolean mute;

    /**
     * Whether the last volume request succeeded; guarded by the loop's lock.
     */
    private boolean succeeded;

    /**
     * Serializes the requests and the close, so that no request runs on a freed loop.
     */
    private final Object lock = new Object();

    /**
     * The devices of the list being received; guarded by the loop's lock.
     */
    private List<Device> received;

    /**
     * Whether the list being received is of sources; guarded by the loop's lock.
     */
    private boolean receivingSources;

    /**
     * The default sink of the last server information; guarded by the loop's lock.
     */
    private String defaultSink;

    /**
     * The default source of the last server information; guarded by the loop's lock.
     */
    private String defaultSource;

    /**
     * The server's name; guarded by the loop's lock.
     */
    private String serverName;

    /**
     * The listener of subscribed changes, or {@code null}.
     */
    private volatile Runnable listener;

    /**
     * Whether the connection is closed; guarded by {@link #lock}.
     */
    private boolean closed;

    /**
     * Creates the loop and context, without connecting.
     */
    private PulseServer() throws CaptureException.DeviceFailure {
        var lookup = MethodHandles.lookup();
        try {
            var state = lookup.findVirtual(PulseServer.class, "onState", MethodType.methodType(void.class,
                    MemorySegment.class, MemorySegment.class)).bindTo(this);
            var info = lookup.findVirtual(PulseServer.class, "onInfo", MethodType.methodType(void.class,
                    MemorySegment.class, MemorySegment.class, int.class, MemorySegment.class)).bindTo(this);
            var server = lookup.findVirtual(PulseServer.class, "onServer", MethodType.methodType(void.class,
                    MemorySegment.class, MemorySegment.class, MemorySegment.class)).bindTo(this);
            var subscribe = lookup.findVirtual(PulseServer.class, "onEvent", MethodType.methodType(void.class,
                    MemorySegment.class, int.class, int.class, MemorySegment.class)).bindTo(this);
            var success = lookup.findVirtual(PulseServer.class, "onSuccess", MethodType.methodType(void.class,
                    MemorySegment.class, int.class, MemorySegment.class)).bindTo(this);
            var infoType = MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class, int.class, MemorySegment.class);
            var sinkInput = lookup.findVirtual(PulseServer.class, "onSinkInput", infoType).bindTo(this);
            var monitor = lookup.findVirtual(PulseServer.class, "onMonitor", infoType).bindTo(this);
            var level = lookup.findVirtual(PulseServer.class, "onLevel", infoType).bindTo(this);
            this.mainloop = Pulse.mainloopNew();
            if (mainloop.equals(MemorySegment.NULL)) {
                throw new CaptureException.DeviceFailure("pa_threaded_mainloop_new", "cannot create a PulseAudio main loop");
            }
            this.context = Pulse.contextNew(Pulse.api(mainloop), CLIENT_NAME);
            if (context.equals(MemorySegment.NULL)) {
                Pulse.mainloopFree(mainloop);
                throw new CaptureException.DeviceFailure("pa_context_new", "cannot create a PulseAudio context");
            }
            var linker = Native.LINKER;
            Pulse.setStateCallback(context, linker.upcallStub(state, Pulse.NOTIFY_CALLBACK, arena));
            this.infoCallback = linker.upcallStub(info, Pulse.INFO_CALLBACK, arena);
            this.serverCallback = linker.upcallStub(server, Pulse.SERVER_CALLBACK, arena);
            this.subscribeCallback = linker.upcallStub(subscribe, Pulse.SUBSCRIBE_CALLBACK, arena);
            this.successCallback = linker.upcallStub(success, Pulse.SUCCESS_CALLBACK, arena);
            this.sinkInputCallback = linker.upcallStub(sinkInput, Pulse.INFO_CALLBACK, arena);
            this.monitorCallback = linker.upcallStub(monitor, Pulse.INFO_CALLBACK, arena);
            this.levelCallback = linker.upcallStub(level, Pulse.INFO_CALLBACK, arena);
            this.volume = arena.allocate(Pulse.CVOLUME);
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
    }

    /**
     * Connects to the session's server.
     *
     * @return the connection, or {@code null} when the libraries are missing or no server answers
     */
    static PulseServer connect() {
        if (!Pulse.available()) {
            return null;
        }
        PulseServer server;
        try {
            server = new PulseServer();
        } catch (CaptureException exception) {
            return null;
        }
        if (!server.open()) {
            server.close();
            return null;
        }
        return server;
    }

    /**
     * Connects the context and waits until it is ready or failed.
     *
     * @return whether the context is ready
     */
    private boolean open() {
        if (Pulse.connect(context) < 0 || Pulse.mainloopStart(mainloop) < 0) {
            return false;
        }
        Pulse.lock(mainloop);
        try {
            while (true) {
                var state = Pulse.state(context);
                if (state == Pulse.CONTEXT_READY) {
                    return true;
                }
                if (state == Pulse.CONTEXT_FAILED || state == Pulse.CONTEXT_TERMINATED) {
                    return false;
                }
                Pulse.await(mainloop);
            }
        } finally {
            Pulse.unlock(mainloop);
        }
    }

    /**
     * Returns whether the connection still works.
     *
     * @return whether the context is ready
     */
    boolean ready() {
        synchronized (lock) {
            if (closed) {
                return false;
            }
            Pulse.lock(mainloop);
            try {
                return Pulse.state(context) == Pulse.CONTEXT_READY;
            } finally {
                Pulse.unlock(mainloop);
            }
        }
    }

    /**
     * Lists the server's sinks, sources and defaults.
     *
     * @return the snapshot, or {@code null} when the connection failed
     */
    Snapshot snapshot() {
        synchronized (lock) {
            if (closed) {
                return null;
            }
            Pulse.lock(mainloop);
            try {
                if (Pulse.state(context) != Pulse.CONTEXT_READY) {
                    return null;
                }
                var sinks = list(false);
                var sources = list(true);
                if (sinks == null || sources == null || !run(Pulse.serverInfo(context, serverCallback))) {
                    return null;
                }
                return new Snapshot(serverName == null ? "PulseAudio" : serverName, sinks, sources, defaultSink, defaultSource);
            } finally {
                Pulse.unlock(mainloop);
            }
        }
    }

    /**
     * Lists the sinks or the sources; called with the lock held.
     *
     * @param sources whether to list the sources
     * @return the devices, or {@code null} when the request failed
     */
    private List<Device> list(boolean sources) {
        received = new ArrayList<>();
        receivingSources = sources;
        var operation = sources ? Pulse.sources(context, infoCallback) : Pulse.sinks(context, infoCallback);
        if (!run(operation)) {
            return null;
        }
        var devices = List.copyOf(received);
        received = null;
        return devices;
    }

    /**
     * Waits for an operation to finish and releases it; called with the lock held.
     *
     * @param operation the operation, or {@link MemorySegment#NULL} when the request failed
     * @return whether the operation ran
     */
    private boolean run(MemorySegment operation) {
        if (operation.equals(MemorySegment.NULL)) {
            return false;
        }
        try {
            while (Pulse.operationState(operation) == Pulse.OPERATION_RUNNING) {
                if (Pulse.state(context) != Pulse.CONTEXT_READY) {
                    return false;
                }
                Pulse.await(mainloop);
            }
            return true;
        } finally {
            Pulse.operationUnref(operation);
        }
    }

    /**
     * Subscribes to the changes of the sinks, sources, cards and server defaults.
     *
     * @param listener called on the loop's thread after every change, also when the connection
     * fails; it must return quickly and must not call this connection
     * @return whether the subscription was accepted
     */
    boolean subscribe(Runnable listener) {
        this.listener = Objects.requireNonNull(listener, "listener");
        synchronized (lock) {
            if (closed) {
                return false;
            }
            Pulse.lock(mainloop);
            try {
                return run(Pulse.subscribe(context, subscribeCallback, successCallback));
            } finally {
                Pulse.unlock(mainloop);
            }
        }
    }

    /**
     * Subscribes to the changes of the playback streams and the sinks.
     *
     * @param listener called on the loop's thread after every change, also when the connection
     * fails; it must return quickly and must not call this connection
     * @return whether the subscription was accepted
     */
    boolean subscribeSinkInputs(Runnable listener) {
        this.listener = Objects.requireNonNull(listener, "listener");
        synchronized (lock) {
            if (closed) {
                return false;
            }
            Pulse.lock(mainloop);
            try {
                Pulse.setSubscribeCallback(context, subscribeCallback);
                return run(Pulse.subscribe(context, Pulse.SUBSCRIPTION_MASK_SINK_INPUT | Pulse.SUBSCRIPTION_MASK_SINK, successCallback));
            } finally {
                Pulse.unlock(mainloop);
            }
        }
    }

    /**
     * Lists the playback streams (sink inputs).
     *
     * @return the streams, or {@code null} when the connection failed
     */
    List<SinkInput> sinkInputs() {
        synchronized (lock) {
            if (closed) {
                return null;
            }
            Pulse.lock(mainloop);
            try {
                receivedInputs = new ArrayList<>();
                if (!run(Pulse.sinkInputs(context, sinkInputCallback))) {
                    return null;
                }
                return List.copyOf(receivedInputs);
            } finally {
                receivedInputs = null;
                Pulse.unlock(mainloop);
            }
        }
    }

    /**
     * Lists the monitor source of every sink.
     *
     * @return the name of each sink's monitor source, by the sink's index; or {@code null} when the
     * connection failed
     */
    Map<Integer, String> sinkMonitors() {
        synchronized (lock) {
            if (closed) {
                return null;
            }
            Pulse.lock(mainloop);
            try {
                receivedMonitors = new HashMap<>();
                if (!run(Pulse.sinks(context, monitorCallback))) {
                    return null;
                }
                return Map.copyOf(receivedMonitors);
            } finally {
                receivedMonitors = null;
                Pulse.unlock(mainloop);
            }
        }
    }

    /**
     * Reads the volume and mute of a sink or source.
     *
     * @param source whether {@code name} is a source
     * @param name the device's name, or {@link Pulse#DEFAULT_SINK} or {@link Pulse#DEFAULT_SOURCE}
     * @return the level, or {@code null} when no such device exists or the connection failed
     */
    Level level(boolean source, String name) {
        synchronized (lock) {
            if (closed) {
                return null;
            }
            Pulse.lock(mainloop);
            try {
                mute = null;
                if (!run(Pulse.deviceByName(context, source, name, levelCallback)) || mute == null) {
                    return null;
                }
                return new Level((float) Pulse.maxVolume(volume) / Pulse.VOLUME_NORM, mute);
            } finally {
                Pulse.unlock(mainloop);
            }
        }
    }

    /**
     * Sets the volume of a sink or source, keeping the balance of its channels.
     *
     * @param source whether {@code name} is a source
     * @param name the device's name, or {@link Pulse#DEFAULT_SINK} or {@link Pulse#DEFAULT_SOURCE}
     * @param level the loudest channel's new volume relative to the normal level
     * @return whether the server changed it; {@code false} when no such device exists
     */
    boolean setVolume(boolean source, String name, float level) {
        synchronized (lock) {
            if (closed) {
                return false;
            }
            Pulse.lock(mainloop);
            try {
                mute = null;
                if (!run(Pulse.deviceByName(context, source, name, levelCallback)) || mute == null) {
                    return false;
                }
                Pulse.scaleVolume(volume, Math.round(level * Pulse.VOLUME_NORM));
                succeeded = false;
                return run(Pulse.setVolume(context, source, name, volume, successCallback)) && succeeded;
            } finally {
                Pulse.unlock(mainloop);
            }
        }
    }

    /**
     * Mutes or unmutes a sink or source.
     *
     * @param source whether {@code name} is a source
     * @param name the device's name, or {@link Pulse#DEFAULT_SINK} or {@link Pulse#DEFAULT_SOURCE}
     * @param muted whether the device is muted
     * @return whether the server changed it; {@code false} when no such device exists
     */
    boolean setMute(boolean source, String name, boolean muted) {
        synchronized (lock) {
            if (closed) {
                return false;
            }
            Pulse.lock(mainloop);
            try {
                succeeded = false;
                return run(Pulse.setMute(context, source, name, muted, successCallback)) && succeeded;
            } finally {
                Pulse.unlock(mainloop);
            }
        }
    }

    /**
     * Returns why the last request failed.
     *
     * @return the error code
     */
    int error() {
        Pulse.lock(mainloop);
        try {
            return Pulse.error(context);
        } finally {
            Pulse.unlock(mainloop);
        }
    }

    /**
     * Returns the main loop, whose lock guards the streams a {@link PulseStream} or {@link PulseRecorder} creates
     * on this connection's context.
     *
     * @return the {@code pa_threaded_mainloop}
     */
    MemorySegment mainloop() {
        return mainloop;
    }

    /**
     * Returns the context, on which a {@link PulseStream} or {@link PulseRecorder} creates its streams.
     *
     * @return the {@code pa_context}
     */
    MemorySegment context() {
        return context;
    }

    /**
     * Receives one entry of the playback stream list on the loop's thread.
     */
    private void onSinkInput(MemorySegment context, MemorySegment info, int eol, MemorySegment userdata) {
        try {
            if (eol == 0 && !info.equals(MemorySegment.NULL) && receivedInputs != null) {
                var view = info.reinterpret(Pulse.SINK_INPUT_INFO.byteSize());
                var process = Pulse.property(view.get(ADDRESS, Pulse.INPUT_PROPLIST), "application.process.id");
                receivedInputs.add(new SinkInput(view.get(JAVA_INT, Pulse.INPUT_INDEX), view.get(JAVA_INT, Pulse.INPUT_SINK),
                        processId(process)));
            }
            if (eol != 0) {
                Pulse.signal(mainloop);
            }
        } catch (Throwable ignored) {
            // a failure must not unwind into the native loop
        }
    }

    /**
     * Parses a process id property.
     *
     * @param value the property, or {@code null}
     * @return the process id, or {@code -1} when it is absent or not a number
     */
    static long processId(String value) {
        if (value == null) {
            return -1;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException exception) {
            return -1;
        }
    }

    /**
     * Receives one entry of the sink list read for the monitors on the loop's thread.
     */
    private void onMonitor(MemorySegment context, MemorySegment info, int eol, MemorySegment userdata) {
        try {
            if (eol == 0 && !info.equals(MemorySegment.NULL) && receivedMonitors != null) {
                var view = info.reinterpret(Pulse.DEVICE_INFO.byteSize());
                var monitor = Pulse.string(view.get(ADDRESS, Pulse.INFO_MONITOR_NAME));
                if (monitor != null) {
                    receivedMonitors.put(view.get(JAVA_INT, Pulse.INFO_INDEX), monitor);
                }
            }
            if (eol != 0) {
                Pulse.signal(mainloop);
            }
        } catch (Throwable ignored) {
            // a failure must not unwind into the native loop
        }
    }

    /**
     * Receives the sink or source read by name on the loop's thread.
     */
    private void onLevel(MemorySegment context, MemorySegment info, int eol, MemorySegment userdata) {
        try {
            if (eol == 0 && !info.equals(MemorySegment.NULL)) {
                var view = info.reinterpret(Pulse.DEVICE_INFO.byteSize());
                MemorySegment.copy(view, Pulse.INFO_VOLUME, volume, 0, Pulse.CVOLUME.byteSize());
                mute = view.get(JAVA_INT, Pulse.INFO_MUTE) != 0;
            }
            if (eol != 0) {
                Pulse.signal(mainloop);
            }
        } catch (Throwable ignored) {
            // a failure must not unwind into the native loop
        }
    }

    /**
     * Receives a context state change on the loop's thread.
     */
    private void onState(MemorySegment context, MemorySegment userdata) {
        try {
            Pulse.signal(mainloop);
            var state = Pulse.state(context);
            var current = listener;
            if (current != null && (state == Pulse.CONTEXT_FAILED || state == Pulse.CONTEXT_TERMINATED)) {
                current.run();
            }
        } catch (Throwable ignored) {
            // a failure must not unwind into the native loop
        }
    }

    /**
     * Receives one entry of a sink or source list on the loop's thread.
     */
    private void onInfo(MemorySegment context, MemorySegment info, int eol, MemorySegment userdata) {
        try {
            if (eol == 0 && !info.equals(MemorySegment.NULL) && received != null) {
                var view = info.reinterpret(Pulse.DEVICE_INFO.byteSize());
                var name = Pulse.string(view.get(ADDRESS, Pulse.INFO_NAME));
                if (name != null) {
                    var proplist = view.get(ADDRESS, Pulse.INFO_PROPLIST);
                    var card = Pulse.property(proplist, "alsa.card");
                    if (card == null) {
                        card = Pulse.property(proplist, "api.alsa.card");
                    }
                    var device = Pulse.property(proplist, "alsa.device");
                    if (device == null) {
                        device = Pulse.property(proplist, "api.alsa.pcm.device");
                    }
                    var monitor = Pulse.string(view.get(ADDRESS, Pulse.INFO_MONITOR_NAME));
                    var master = Pulse.property(proplist, "device.master_device");
                    var smart = "true".equals(Pulse.property(proplist, "filter.smart"));
                    received.add(new Device(name, Objects.requireNonNullElse(Pulse.string(view.get(ADDRESS, Pulse.INFO_DESCRIPTION)), name),
                            view.get(JAVA_INT, Pulse.INFO_RATE), Byte.toUnsignedInt(view.get(JAVA_BYTE, Pulse.INFO_CHANNELS)),
                            monitor, card, device, receivingSources, master, smart, view.get(JAVA_INT, Pulse.INFO_INDEX),
                            PulseDevices.headset(key -> Pulse.property(proplist, key)),
                            PulseDevices.processing(name, receivingSources, monitor, master, smart,
                                    Pulse.string(view.get(ADDRESS, Pulse.INFO_DRIVER)), key -> Pulse.property(proplist, key))));
                }
            }
            if (eol != 0) {
                Pulse.signal(mainloop);
            }
        } catch (Throwable ignored) {
            // a failure must not unwind into the native loop
        }
    }

    /**
     * Receives the server information on the loop's thread.
     */
    private void onServer(MemorySegment context, MemorySegment info, MemorySegment userdata) {
        try {
            if (!info.equals(MemorySegment.NULL)) {
                var view = info.reinterpret(Pulse.SERVER_INFO.byteSize());
                serverName = Pulse.string(view.get(ADDRESS, Pulse.SERVER_NAME));
                defaultSink = Pulse.string(view.get(ADDRESS, Pulse.SERVER_DEFAULT_SINK));
                defaultSource = Pulse.string(view.get(ADDRESS, Pulse.SERVER_DEFAULT_SOURCE));
            }
            Pulse.signal(mainloop);
        } catch (Throwable ignored) {
            // a failure must not unwind into the native loop
        }
    }

    /**
     * Receives the server's answer to the subscription on the loop's thread.
     */
    private void onSuccess(MemorySegment context, int success, MemorySegment userdata) {
        try {
            succeeded = success != 0;
            Pulse.signal(mainloop);
        } catch (Throwable ignored) {
            // a failure must not unwind into the native loop
        }
    }

    /**
     * Receives a subscribed event on the loop's thread.
     */
    private void onEvent(MemorySegment context, int type, int index, MemorySegment userdata) {
        try {
            var current = listener;
            if (current != null) {
                current.run();
            }
        } catch (Throwable ignored) {
            // a failure must not unwind into the native loop
        }
    }

    @Override
    public void close() {
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            listener = null;
            Pulse.mainloopStop(mainloop);
            Pulse.contextFree(context);
            Pulse.mainloopFree(mainloop);
            arena.close();
        }
    }

    /**
     * Describes a sink or a source.
     *
     * @param name the server's name of the device
     * @param description the name shown to users
     * @param sampleRate the device's sample rate
     * @param channels the device's channel count
     * @param monitor the name of the sink's monitor source, or of the sink a source monitors, or
     * {@code null}
     * @param alsaCard the number of the ALSA card behind the device, or {@code null}
     * @param alsaDevice the number of the ALSA PCM device behind the device, or {@code null}
     * @param source whether the device is a source
     * @param master the name of the device this one filters ({@code device.master_device}), or {@code null}
     * @param smartFilter whether PipeWire's session manager places this filter before its target by itself
     * ({@code filter.smart})
     * @param index the server's index of the device, which it never gives to another
     * @param headset the hardware address of the Bluetooth headset the device belongs to, as
     * {@link PulseDevices#headset} reads it, or {@code null}
     * @param processing what the device does to the audio that passes it, as {@link PulseDevices#processing} reads it
     */
    record Device(String name, String description, int sampleRate, int channels, String monitor, String alsaCard,
                  String alsaDevice, boolean source, String master, boolean smartFilter, int index, String headset,
                  Processing processing) {
        /**
         * Describes a device whose processing its master and smart filter flag tell: {@link Processing#OTHER} for a
         * filter, {@link Processing#NONE} otherwise. The server's devices are described with their processing; this
         * form serves the tests of what does not depend on it.
         */
        Device(String name, String description, int sampleRate, int channels, String monitor, String alsaCard,
               String alsaDevice, boolean source, String master, boolean smartFilter, int index, String headset) {
            this(name, description, sampleRate, channels, monitor, alsaCard, alsaDevice, source, master, smartFilter, index,
                    headset, master != null || smartFilter ? Processing.OTHER : Processing.NONE);
        }
    }

    /**
     * What a sink or source does to the audio that passes it, as far as the server describes it.
     */
    enum Processing {
        /**
         * Nothing: a device, or the monitor of a sink.
         */
        NONE,

        /**
         * Cancels the echo: a source of PulseAudio's {@code module-echo-cancel} or of PipeWire's
         * {@code libpipewire-module-echo-cancel}.
         */
        ECHO_CANCELLER,

        /**
         * Another filter or virtual device, whose processing the server does not describe.
         */
        OTHER
    }

    /**
     * Describes a playback stream (a sink input).
     *
     * @param index the server's index of the stream
     * @param sink the index of the sink it plays to
     * @param processId the process that plays it ({@code application.process.id}), or {@code -1} when the
     * client did not say
     */
    record SinkInput(int index, int sink, long processId) {
    }

    /**
     * Holds the volume and mute of a sink or source.
     *
     * @param volume the loudest channel's volume relative to the normal level
     * @param muted whether it is muted
     */
    record Level(float volume, boolean muted) {
    }

    /**
     * Holds the server's devices and defaults at one moment.
     *
     * @param server the server's name, such as {@code pulseaudio} or {@code PulseAudio (on PipeWire 1.0.5)}
     * @param sinks the playback devices
     * @param sources the sources, monitors included
     * @param defaultSink the default sink's name, or {@code null}
     * @param defaultSource the default source's name, or {@code null}
     */
    record Snapshot(String server, List<Device> sinks, List<Device> sources, String defaultSink, String defaultSource) {
    }
}

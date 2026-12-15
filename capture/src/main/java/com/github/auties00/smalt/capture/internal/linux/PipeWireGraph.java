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

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/**
 * A connection to PipeWire that lists the camera nodes and their formats, and on which a camera
 * stream is created.
 *
 * <p>The connection runs a thread loop. Opening connects a core, to the user's PipeWire daemon or
 * through the descriptor the camera portal returned, listens for the core's {@code done} and
 * {@code error} events, gets the registry and listens for its {@code global} events, then makes a
 * round trip ({@code pw_core_sync}, answered by {@code done} once the daemon has handled every earlier
 * request and sent their events), after which every global object the connection may see has been
 * announced. The camera nodes among them ({@link PipeWireCameraFormats#isCamera}) are kept with their
 * properties. {@link #enumFormats} binds a node, asks for its {@code EnumFormat} parameters and makes
 * another round trip, during which the node's {@code param} events deliver them.
 *
 * <p>The interface methods are the library's inline wrappers, called here through the method tables of
 * the objects ({@link PipeWire#addListener}, {@link PipeWire#sync}); every call is made with the loop's
 * lock held, and the events arrive on the loop's thread, which holds the lock while it runs them.
 */
final class PipeWireGraph implements AutoCloseable {
    /**
     * How long a round trip may take.
     */
    private static final int ROUND_TRIP_SECONDS = 5;

    /**
     * The largest parameter pod copied.
     */
    private static final int MAX_POD = 64 * 1024;

    /**
     * A camera node.
     *
     * @param id the node's global id
     * @param properties the node's properties
     */
    record Node(int id, Map<String, String> properties) {
    }

    /**
     * The arena of the hooks, events and callbacks, closed after the loop stopped.
     */
    private final Arena arena = Arena.ofShared();

    /**
     * The thread loop.
     */
    private final MemorySegment loop;

    /**
     * The context, or {@link MemorySegment#NULL}.
     */
    private MemorySegment context = MemorySegment.NULL;

    /**
     * The core, or {@link MemorySegment#NULL}.
     */
    private MemorySegment core = MemorySegment.NULL;

    /**
     * The registry, or {@link MemorySegment#NULL}.
     */
    private MemorySegment registry = MemorySegment.NULL;

    /**
     * The core's events, alive as long as the core.
     */
    private MemorySegment coreEvents;

    /**
     * The registry's events, alive as long as the registry.
     */
    private MemorySegment registryEvents;

    /**
     * The nodes' events, alive as long as the nodes.
     */
    private MemorySegment nodeEvents;

    /**
     * The camera nodes announced; written on the loop's thread.
     */
    private final List<Node> cameras = new ArrayList<>();

    /**
     * The parameters received for each bound node, by the index passed as the events' data; written
     * on the loop's thread.
     */
    private final Map<Long, List<byte[]>> params = new HashMap<>();

    /**
     * The bound node proxies.
     */
    private final List<MemorySegment> nodes = new ArrayList<>();

    /**
     * The sequence number of the last {@code done} event; written on the loop's thread.
     */
    private volatile int done = Integer.MIN_VALUE;

    /**
     * The message of a fatal error of the core, or {@code null}; written on the loop's thread.
     */
    private volatile String error;

    /**
     * Whether the loop thread runs.
     */
    private boolean started;

    /**
     * Creates the loop.
     */
    private PipeWireGraph() throws CaptureException.DeviceFailure {
        this.loop = PipeWire.loopNew("smalt-pipewire-camera");
        if (loop.equals(MemorySegment.NULL)) {
            throw new CaptureException.DeviceFailure("pw_thread_loop_new", "cannot create a PipeWire loop");
        }
    }

    /**
     * Connects and lists the camera nodes.
     *
     * @param fd the descriptor of a connection the camera portal opened, which this method takes over,
     * or {@code -1} to connect to the user's PipeWire daemon
     * @return the connection, or {@code null} when no daemon answers a direct connection
     * @throws CaptureException.Unsupported if {@code libpipewire-0.3.so.0} is missing
     * @throws CaptureException.DeviceFailure if the connection fails or does not answer
     */
    static PipeWireGraph open(int fd) throws CaptureException.Unsupported, CaptureException.DeviceFailure {
        if (!PipeWire.graphAvailable()) {
            if (fd >= 0) {
                new Posix().close(fd);
            }
            throw new CaptureException.Unsupported("pipewire camera",
                    "PipeWire cameras need libpipewire-0.3.so.0");
        }
        var graph = new PipeWireGraph();
        try {
            if (!graph.connect(fd)) {
                graph.close();
                return null;
            }
            return graph;
        } catch (Throwable failure) {
            graph.close();
            throw failure;
        }
    }

    /**
     * Connects the core and the registry and waits for the globals.
     *
     * @return whether a daemon answered
     */
    private boolean connect(int fd) throws CaptureException.DeviceFailure, CaptureException.Unsupported {
        var lookup = MethodHandles.lookup();
        try {
            var linker = Native.LINKER;
            coreEvents = arena.allocate(PipeWire.CORE_EVENTS);
            coreEvents.set(ADDRESS, PipeWire.CORE_EVENTS_DONE, linker.upcallStub(lookup.findVirtual(PipeWireGraph.class, "onDone",
                    MethodType.methodType(void.class, MemorySegment.class, int.class, int.class)).bindTo(this), PipeWire.CORE_DONE, arena));
            coreEvents.set(ADDRESS, PipeWire.CORE_EVENTS_ERROR, linker.upcallStub(lookup.findVirtual(PipeWireGraph.class, "onError",
                    MethodType.methodType(void.class, MemorySegment.class, int.class, int.class, int.class, MemorySegment.class))
                    .bindTo(this), PipeWire.CORE_ERROR, arena));
            registryEvents = arena.allocate(PipeWire.REGISTRY_EVENTS);
            registryEvents.set(ADDRESS, PipeWire.REGISTRY_EVENTS_GLOBAL, linker.upcallStub(lookup.findVirtual(PipeWireGraph.class,
                    "onGlobal", MethodType.methodType(void.class, MemorySegment.class, int.class, int.class, MemorySegment.class,
                            int.class, MemorySegment.class)).bindTo(this), PipeWire.REGISTRY_GLOBAL, arena));
            nodeEvents = arena.allocate(PipeWire.NODE_EVENTS);
            nodeEvents.set(ADDRESS, PipeWire.NODE_EVENTS_PARAM, linker.upcallStub(lookup.findVirtual(PipeWireGraph.class, "onParam",
                    MethodType.methodType(void.class, MemorySegment.class, int.class, int.class, int.class, int.class,
                            MemorySegment.class)).bindTo(this), PipeWire.NODE_PARAM, arena));
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
        PipeWire.lock(loop);
        try {
            context = PipeWire.contextNew(PipeWire.loopOf(loop));
            if (context.equals(MemorySegment.NULL)) {
                if (fd >= 0) {
                    new Posix().close(fd);
                }
                throw new CaptureException.DeviceFailure("pw_context_new", "cannot create a PipeWire context");
            }
            core = fd >= 0 ? PipeWire.connect(context, fd) : PipeWire.connect(context);
            if (core.equals(MemorySegment.NULL)) {
                if (fd >= 0) {
                    throw new CaptureException.DeviceFailure("pw_context_connect_fd", "cannot connect to PipeWire through the camera portal");
                }
                return false;
            }
            PipeWire.addListener(core, PipeWire.CORE_ADD_LISTENER, arena.allocate(PipeWire.HOOK), coreEvents, MemorySegment.NULL);
            registry = PipeWire.registry(core);
            if (registry.equals(MemorySegment.NULL)) {
                throw new CaptureException.DeviceFailure("pw_core_get_registry", "cannot list the PipeWire objects");
            }
            PipeWire.addListener(registry, PipeWire.REGISTRY_ADD_LISTENER, arena.allocate(PipeWire.HOOK), registryEvents,
                    MemorySegment.NULL);
            if (PipeWire.loopStart(loop) < 0) {
                throw new CaptureException.DeviceFailure("pw_thread_loop_start", "cannot start the PipeWire loop");
            }
            started = true;
            roundTrip();
            return true;
        } finally {
            PipeWire.unlock(loop);
        }
    }

    /**
     * Waits, with the lock held, until the daemon handled every earlier request.
     *
     * @throws CaptureException.DeviceFailure if the core fails or the daemon does not answer in time
     * @throws CaptureException.Unsupported if the device lacks the capability
     */
    private void roundTrip() throws CaptureException.DeviceFailure, CaptureException.Unsupported {
        var pending = PipeWire.sync(core);
        var deadline = System.nanoTime() + ROUND_TRIP_SECONDS * 1_000_000_000L;
        while (done != pending && error == null) {
            var left = (deadline - System.nanoTime()) / 1_000_000_000L;
            if (left <= 0) {
                throw new CaptureException.DeviceFailure("pw_core_sync", "PipeWire did not answer within "
                        + ROUND_TRIP_SECONDS + " seconds");
            }
            PipeWire.timedWait(loop, (int) Math.max(1, left));
        }
        if (error != null) {
            throw new CaptureException.DeviceFailure("pw_core", "the PipeWire connection failed: " + error);
        }
    }

    /**
     * Returns the camera nodes the connection sees.
     *
     * @return the nodes, in the order PipeWire announced them
     */
    List<Node> cameras() {
        PipeWire.lock(loop);
        try {
            return List.copyOf(cameras);
        } finally {
            PipeWire.unlock(loop);
        }
    }

    /**
     * Returns the {@code EnumFormat} parameters of a node.
     *
     * @param node the node's global id
     * @return the parameters' pods, in native byte order and the node's order
     * @throws CaptureException.DeviceFailure if the node cannot be bound or the daemon does not answer
     * @throws CaptureException.Unsupported if the device lacks the capability
     */
    List<byte[]> enumFormats(int node) throws CaptureException.DeviceFailure, CaptureException.Unsupported {
        PipeWire.lock(loop);
        try {
            var proxy = PipeWire.bindNode(registry, node);
            if (proxy.equals(MemorySegment.NULL)) {
                throw new CaptureException.DeviceFailure("pw_registry_bind", "cannot bind the PipeWire node " + node);
            }
            var index = (long) nodes.size();
            nodes.add(proxy);
            params.put(index, new ArrayList<>());
            PipeWire.addListener(proxy, PipeWire.NODE_ADD_LISTENER, arena.allocate(PipeWire.HOOK), nodeEvents,
                    MemorySegment.ofAddress(index));
            PipeWire.enumParams(proxy, SpaPod.PARAM_ENUM_FORMAT);
            roundTrip();
            return List.copyOf(params.get(index));
        } finally {
            PipeWire.unlock(loop);
        }
    }

    /**
     * Returns the thread loop, for a stream created on {@link #core()}.
     *
     * @return the {@code pw_thread_loop}
     */
    MemorySegment loop() {
        return loop;
    }

    /**
     * Returns the connected core, for a stream.
     *
     * @return the {@code pw_core}
     */
    MemorySegment core() {
        return core;
    }

    /**
     * Receives the answer of a round trip on the loop's thread.
     */
    private void onDone(MemorySegment data, int id, int seq) {
        try {
            if (id == PipeWire.ID_CORE) {
                done = seq;
                PipeWire.signal(loop);
            }
        } catch (Throwable ignored) {
            // a failure must not unwind into the native loop
        }
    }

    /**
     * Receives an error on the loop's thread; an error of the core ends the connection.
     */
    private void onError(MemorySegment data, int id, int seq, int res, MemorySegment message) {
        try {
            if (id == PipeWire.ID_CORE) {
                error = (message.equals(MemorySegment.NULL) ? "error" : message.reinterpret(4096).getString(0)) + " (" + res + ")";
                PipeWire.signal(loop);
            }
        } catch (Throwable ignored) {
            // a failure must not unwind into the native loop
        }
    }

    /**
     * Receives an announced global object on the loop's thread and keeps the camera nodes.
     */
    private void onGlobal(MemorySegment data, int id, int permissions, MemorySegment type, int version, MemorySegment props) {
        try {
            if (type.equals(MemorySegment.NULL) || !PipeWire.TYPE_NODE.equals(type.reinterpret(256).getString(0))) {
                return;
            }
            var properties = PipeWire.dict(props);
            if (PipeWireCameraFormats.isCamera(properties)) {
                cameras.add(new Node(id, Map.copyOf(properties)));
            }
        } catch (Throwable ignored) {
            // a failure must not unwind into the native loop
        }
    }

    /**
     * Receives a parameter of a bound node on the loop's thread and copies its pod.
     */
    private void onParam(MemorySegment data, int seq, int id, int index, int next, MemorySegment param) {
        try {
            var received = params.get(data.address());
            if (received == null || id != SpaPod.PARAM_ENUM_FORMAT || param.equals(MemorySegment.NULL)) {
                return;
            }
            var size = Integer.toUnsignedLong(param.reinterpret(8).get(JAVA_INT, 0));
            if (size > MAX_POD) {
                return;
            }
            received.add(param.reinterpret(8 + size).toArray(JAVA_BYTE));
        } catch (Throwable ignored) {
            // a failure must not unwind into the native loop
        }
    }

    /**
     * Stops the loop thread, after which no event arrives; a stream created on {@link #core()} is
     * destroyed after this and before {@link #close()}. Never call it with the lock held.
     */
    void stop() {
        if (started) {
            PipeWire.loopStop(loop);
            started = false;
        }
    }

    /**
     * Stops the loop and destroys the proxies, the core, the context and the loop.
     */
    @Override
    public void close() {
        stop();
        for (var node : nodes) {
            PipeWire.proxyDestroy(node);
        }
        nodes.clear();
        if (!registry.equals(MemorySegment.NULL)) {
            PipeWire.proxyDestroy(registry);
            registry = MemorySegment.NULL;
        }
        if (!core.equals(MemorySegment.NULL)) {
            PipeWire.disconnect(core);
            core = MemorySegment.NULL;
        }
        if (!context.equals(MemorySegment.NULL)) {
            PipeWire.contextDestroy(context);
            context = MemorySegment.NULL;
        }
        PipeWire.loopDestroy(loop);
        arena.close();
    }
}

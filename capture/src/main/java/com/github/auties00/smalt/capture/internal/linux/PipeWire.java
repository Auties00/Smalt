package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.Native;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.invoke.MethodHandle;
import java.util.LinkedHashMap;
import java.util.Map;

import static java.lang.foreign.MemoryLayout.PathElement.groupElement;
import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BOOLEAN;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/**
 * Binds the parts of {@code libpipewire-0.3.so.0} a capture stream calls: the thread loop, the
 * context connected to a portal's descriptor or to the user's daemon, the stream with its events and
 * buffers, and the core, registry and node methods that list the camera nodes and their formats.
 *
 * <p>The core, registry and node methods are inline functions of the library's headers, which call
 * through the method table of the object's {@code spa_interface}; they are called here the same way,
 * at the offsets of the version 0 method tables ({@code pw_core_methods}, {@code pw_registry_methods},
 * {@code pw_node_methods}), which every PipeWire 0.3 and 1.x release keeps.
 *
 * <p>The structure layouts are those of a 64-bit Linux (LP64) process: {@code spa_hook} and the
 * stream events, which the library reads, and the leading fields of {@code pw_buffer},
 * {@code spa_buffer}, {@code spa_data} and {@code spa_chunk}, which it fills; every PipeWire 0.3 and 1.x
 * release shares them. The library is looked up by name on first use; without it
 * {@link #available()} is {@code false}.
 */
@SuppressWarnings("restricted")
final class PipeWire {
    /**
     * The {@code PW_DIRECTION_INPUT} direction of a consumer.
     */
    static final int DIRECTION_INPUT = 0;

    /**
     * The {@code PW_VERSION_STREAM_EVENTS} version of the {@code pw_stream_events} this backend fills.
     */
    static final int VERSION_STREAM_EVENTS = 2;

    /**
     * The {@code PW_STREAM_FLAG_AUTOCONNECT} and {@code PW_STREAM_FLAG_MAP_BUFFERS} flags.
     */
    static final int FLAGS_AUTOCONNECT_MAP = 1 | 4;

    /**
     * The {@code PW_STREAM_STATE_ERROR} state.
     */
    static final int STATE_ERROR = -1;

    /**
     * The {@code PW_STREAM_STATE_UNCONNECTED} state.
     */
    static final int STATE_UNCONNECTED = 0;

    /**
     * The {@code PW_STREAM_STATE_STREAMING} state.
     */
    static final int STATE_STREAMING = 3;

    /**
     * The {@code SPA_DATA_MemPtr}, {@code SPA_DATA_MemFd} and {@code SPA_DATA_DmaBuf} data types.
     */
    static final int DATA_MEM_PTR = 1, DATA_MEM_FD = 2, DATA_DMA_BUF = 3;

    /**
     * The {@code SPA_CHUNK_FLAG_CORRUPTED} flag.
     */
    static final int CHUNK_CORRUPTED = 1;

    /**
     * The {@code SPA_CHUNK_FLAG_EMPTY} flag.
     */
    static final int CHUNK_EMPTY = 2;

    /**
     * The layout of {@code struct spa_hook}: a list link, the callbacks, {@code removed} and
     * {@code priv}; the library owns its content.
     */
    static final StructLayout HOOK = MemoryLayout.structLayout(
            ADDRESS.withName("next"),
            ADDRESS.withName("prev"),
            ADDRESS.withName("funcs"),
            ADDRESS.withName("data"),
            ADDRESS.withName("removed"),
            ADDRESS.withName("priv")).withName("spa_hook");

    /**
     * The layout of {@code struct pw_stream_events} up to {@code trigger_done}.
     */
    static final StructLayout STREAM_EVENTS = MemoryLayout.structLayout(
            JAVA_INT.withName("version"),
            MemoryLayout.paddingLayout(4),
            ADDRESS.withName("destroy"),
            ADDRESS.withName("state_changed"),
            ADDRESS.withName("control_info"),
            ADDRESS.withName("io_changed"),
            ADDRESS.withName("param_changed"),
            ADDRESS.withName("add_buffer"),
            ADDRESS.withName("remove_buffer"),
            ADDRESS.withName("process"),
            ADDRESS.withName("drained"),
            ADDRESS.withName("command"),
            ADDRESS.withName("trigger_done")).withName("pw_stream_events");

    /**
     * The offset of {@code pw_stream_events.state_changed}.
     */
    static final long EVENTS_STATE_CHANGED = STREAM_EVENTS.byteOffset(groupElement("state_changed"));

    /**
     * The offset of {@code pw_stream_events.param_changed}.
     */
    static final long EVENTS_PARAM_CHANGED = STREAM_EVENTS.byteOffset(groupElement("param_changed"));

    /**
     * The offset of {@code pw_stream_events.process}.
     */
    static final long EVENTS_PROCESS = STREAM_EVENTS.byteOffset(groupElement("process"));

    /**
     * The offset of {@code pw_stream_events.remove_buffer}.
     */
    static final long EVENTS_REMOVE_BUFFER = STREAM_EVENTS.byteOffset(groupElement("remove_buffer"));

    /**
     * The layout of the leading fields of {@code struct spa_buffer}.
     */
    static final StructLayout SPA_BUFFER = MemoryLayout.structLayout(
            JAVA_INT.withName("n_metas"),
            JAVA_INT.withName("n_datas"),
            ADDRESS.withName("metas"),
            ADDRESS.withName("datas")).withName("spa_buffer");

    /**
     * The offset of {@code spa_buffer.n_datas}.
     */
    static final long BUFFER_N_DATAS = SPA_BUFFER.byteOffset(groupElement("n_datas"));

    /**
     * The offset of {@code spa_buffer.n_metas}.
     */
    static final long BUFFER_N_METAS = SPA_BUFFER.byteOffset(groupElement("n_metas"));

    /**
     * The offset of {@code spa_buffer.metas}.
     */
    static final long BUFFER_METAS = SPA_BUFFER.byteOffset(groupElement("metas"));

    /**
     * The offset of {@code spa_buffer.datas}.
     */
    static final long BUFFER_DATAS = SPA_BUFFER.byteOffset(groupElement("datas"));

    /**
     * The layout of {@code struct spa_meta}.
     */
    static final StructLayout SPA_META = MemoryLayout.structLayout(
            JAVA_INT.withName("type"),
            JAVA_INT.withName("size"),
            ADDRESS.withName("data")).withName("spa_meta");

    /**
     * The offset of {@code spa_meta.type}.
     */
    static final long META_TYPE = SPA_META.byteOffset(groupElement("type"));

    /**
     * The offset of {@code spa_meta.size}.
     */
    static final long META_SIZE = SPA_META.byteOffset(groupElement("size"));

    /**
     * The offset of {@code spa_meta.data}.
     */
    static final long META_DATA = SPA_META.byteOffset(groupElement("data"));

    /**
     * The layout of {@code struct spa_data}.
     */
    static final StructLayout SPA_DATA = MemoryLayout.structLayout(
            JAVA_INT.withName("type"),
            JAVA_INT.withName("flags"),
            JAVA_LONG.withName("fd"),
            JAVA_INT.withName("mapoffset"),
            JAVA_INT.withName("maxsize"),
            ADDRESS.withName("data"),
            ADDRESS.withName("chunk")).withName("spa_data");

    /**
     * The offset of {@code spa_data.type}.
     */
    static final long DATA_TYPE = SPA_DATA.byteOffset(groupElement("type"));

    /**
     * The offset of {@code spa_data.fd}.
     */
    static final long DATA_FD = SPA_DATA.byteOffset(groupElement("fd"));

    /**
     * The offset of {@code spa_data.mapoffset}.
     */
    static final long DATA_MAPOFFSET = SPA_DATA.byteOffset(groupElement("mapoffset"));

    /**
     * The offset of {@code spa_data.maxsize}.
     */
    static final long DATA_MAXSIZE = SPA_DATA.byteOffset(groupElement("maxsize"));

    /**
     * The offset of {@code spa_data.data}.
     */
    static final long DATA_DATA = SPA_DATA.byteOffset(groupElement("data"));

    /**
     * The offset of {@code spa_data.chunk}.
     */
    static final long DATA_CHUNK = SPA_DATA.byteOffset(groupElement("chunk"));

    /**
     * The layout of {@code struct spa_chunk}.
     */
    static final StructLayout SPA_CHUNK = MemoryLayout.structLayout(
            JAVA_INT.withName("offset"),
            JAVA_INT.withName("size"),
            JAVA_INT.withName("stride"),
            JAVA_INT.withName("flags")).withName("spa_chunk");

    /**
     * The descriptor of the {@code state_changed} event:
     * {@code void (void *data, enum pw_stream_state old, enum pw_stream_state state, const char *error)}.
     */
    static final FunctionDescriptor STATE_CHANGED = FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT, JAVA_INT, ADDRESS);

    /**
     * The descriptor of the {@code param_changed} event:
     * {@code void (void *data, uint32_t id, const struct spa_pod *param)}.
     */
    static final FunctionDescriptor PARAM_CHANGED = FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT, ADDRESS);

    /**
     * The descriptor of the {@code process} event: {@code void (void *data)}.
     */
    static final FunctionDescriptor PROCESS = FunctionDescriptor.ofVoid(ADDRESS);

    /**
     * The descriptor of the {@code remove_buffer} event: {@code void (void *data, struct pw_buffer *buffer)}.
     */
    static final FunctionDescriptor REMOVE_BUFFER = FunctionDescriptor.ofVoid(ADDRESS, ADDRESS);

    /**
     * The {@code PW_ID_CORE} id of the core object.
     */
    static final int ID_CORE = 0;

    /**
     * The {@code PW_VERSION_REGISTRY} and {@code PW_VERSION_NODE} interface versions bound.
     */
    static final int VERSION_REGISTRY = 3, VERSION_NODE = 3;

    /**
     * The {@code PW_TYPE_INTERFACE_Node} interface type.
     */
    static final String TYPE_NODE = "PipeWire:Interface:Node";

    /**
     * The {@code PW_TYPE_INTERFACE_Core} interface type, whose global object is the daemon's core.
     */
    static final String TYPE_CORE = "PipeWire:Interface:Core";

    /**
     * The layout of {@code struct spa_interface}: its type, its version and the {@code spa_callbacks}
     * of its implementation, a method table and the object passed to its methods. Every proxy, the core
     * and the registry included, starts with one, which the library's inline method wrappers call
     * through.
     */
    static final StructLayout SPA_INTERFACE = MemoryLayout.structLayout(
            ADDRESS.withName("type"),
            JAVA_INT.withName("version"),
            MemoryLayout.paddingLayout(4),
            ADDRESS.withName("funcs"),
            ADDRESS.withName("data")).withName("spa_interface");

    /**
     * The offsets of the methods of {@code struct pw_core_methods} called: {@code add_listener},
     * {@code sync} and {@code get_registry}.
     */
    static final long CORE_ADD_LISTENER = 8, CORE_SYNC = 24, CORE_GET_REGISTRY = 48;

    /**
     * The offsets of the methods of {@code struct pw_registry_methods} called: {@code add_listener} and
     * {@code bind}.
     */
    static final long REGISTRY_ADD_LISTENER = 8, REGISTRY_BIND = 16;

    /**
     * The offsets of the methods of {@code struct pw_node_methods} called: {@code add_listener},
     * {@code enum_params} and {@code set_param}.
     */
    static final long NODE_ADD_LISTENER = 8, NODE_ENUM_PARAMS = 24, NODE_SET_PARAM = 32;

    /**
     * The {@code PW_PERM_W} permission of a global object, which the daemon requires of a client that calls a method
     * changing the object, such as {@code set_param} of a node.
     */
    static final int PERM_W = 0200;

    /**
     * The layout of {@code struct pw_core_events} of version 0, whose {@code done} and {@code error}
     * events this backend receives.
     */
    static final StructLayout CORE_EVENTS = MemoryLayout.structLayout(
            JAVA_INT.withName("version"),
            MemoryLayout.paddingLayout(4),
            ADDRESS.withName("info"),
            ADDRESS.withName("done"),
            ADDRESS.withName("ping"),
            ADDRESS.withName("error"),
            ADDRESS.withName("remove_id"),
            ADDRESS.withName("bound_id"),
            ADDRESS.withName("add_mem"),
            ADDRESS.withName("remove_mem")).withName("pw_core_events");

    /**
     * The offset of {@code pw_core_events.done}.
     */
    static final long CORE_EVENTS_DONE = CORE_EVENTS.byteOffset(groupElement("done"));

    /**
     * The offset of {@code pw_core_events.error}.
     */
    static final long CORE_EVENTS_ERROR = CORE_EVENTS.byteOffset(groupElement("error"));

    /**
     * The layout of {@code struct pw_registry_events} of version 0.
     */
    static final StructLayout REGISTRY_EVENTS = MemoryLayout.structLayout(
            JAVA_INT.withName("version"),
            MemoryLayout.paddingLayout(4),
            ADDRESS.withName("global"),
            ADDRESS.withName("global_remove")).withName("pw_registry_events");

    /**
     * The offset of {@code pw_registry_events.global}.
     */
    static final long REGISTRY_EVENTS_GLOBAL = REGISTRY_EVENTS.byteOffset(groupElement("global"));

    /**
     * The layout of {@code struct pw_node_events} of version 0.
     */
    static final StructLayout NODE_EVENTS = MemoryLayout.structLayout(
            JAVA_INT.withName("version"),
            MemoryLayout.paddingLayout(4),
            ADDRESS.withName("info"),
            ADDRESS.withName("param")).withName("pw_node_events");

    /**
     * The offset of {@code pw_node_events.param}.
     */
    static final long NODE_EVENTS_PARAM = NODE_EVENTS.byteOffset(groupElement("param"));

    /**
     * The layout of {@code struct spa_dict}: flags, the number of items and the items.
     */
    static final StructLayout SPA_DICT = MemoryLayout.structLayout(
            JAVA_INT.withName("flags"),
            JAVA_INT.withName("n_items"),
            ADDRESS.withName("items")).withName("spa_dict");

    /**
     * The layout of {@code struct spa_dict_item}: a key and a value, both strings.
     */
    static final StructLayout SPA_DICT_ITEM = MemoryLayout.structLayout(
            ADDRESS.withName("key"),
            ADDRESS.withName("value")).withName("spa_dict_item");

    /**
     * The descriptor of the core's {@code done} event: {@code void (void *data, uint32_t id, int seq)}.
     */
    static final FunctionDescriptor CORE_DONE = FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT, JAVA_INT);

    /**
     * The descriptor of the core's {@code error} event:
     * {@code void (void *data, uint32_t id, int seq, int res, const char *message)}.
     */
    static final FunctionDescriptor CORE_ERROR = FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS);

    /**
     * The descriptor of the registry's {@code global} event: {@code void (void *data, uint32_t id,
     * uint32_t permissions, const char *type, uint32_t version, const struct spa_dict *props)}.
     */
    static final FunctionDescriptor REGISTRY_GLOBAL = FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT, JAVA_INT, ADDRESS,
            JAVA_INT, ADDRESS);

    /**
     * The descriptor of the node's {@code param} event: {@code void (void *data, int seq, uint32_t id,
     * uint32_t index, uint32_t next, const struct spa_pod *param)}.
     */
    static final FunctionDescriptor NODE_PARAM = FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT,
            ADDRESS);

    /**
     * The method {@code int add_listener(void *object, struct spa_hook *listener, const void *events,
     * void *data)} of every interface, called through its address.
     */
    private static final MethodHandle ADD_LISTENER = Native.LINKER.downcallHandle(
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS));

    /**
     * The core method {@code int sync(void *object, uint32_t id, int seq)}, called through its address.
     */
    private static final MethodHandle SYNC = Native.LINKER.downcallHandle(
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT));

    /**
     * The core method {@code struct pw_registry *get_registry(void *object, uint32_t version,
     * size_t user_data_size)}, called through its address.
     */
    private static final MethodHandle GET_REGISTRY = Native.LINKER.downcallHandle(
            FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT, JAVA_LONG));

    /**
     * The registry method {@code void *bind(void *object, uint32_t id, const char *type, uint32_t version,
     * size_t user_data_size)}, called through its address.
     */
    private static final MethodHandle BIND = Native.LINKER.downcallHandle(
            FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, JAVA_LONG));

    /**
     * The node method {@code int enum_params(void *object, int seq, uint32_t id, uint32_t start,
     * uint32_t num, const struct spa_pod *filter)}, called through its address.
     */
    private static final MethodHandle ENUM_PARAMS = Native.LINKER.downcallHandle(
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS));

    /**
     * The node method {@code int set_param(void *object, uint32_t id, uint32_t flags, const struct spa_pod *param)},
     * called through its address.
     */
    private static final MethodHandle SET_PARAM = Native.LINKER.downcallHandle(
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS));

    /**
     * The most items read from a dictionary.
     */
    private static final int MAX_DICT_ITEMS = 4096;

    /**
     * The longest key or value read from a dictionary, in bytes.
     */
    private static final int MAX_STRING = 64 * 1024;

    private static final Functions FUNCTIONS = Functions.load();

    /**
     * The functions of a connection that lists objects, or {@code null} when the library is missing.
     */
    private static final GraphFunctions GRAPH = GraphFunctions.load();

    private PipeWire() {
        throw new AssertionError();
    }

    /**
     * The properties that tie a stream to the target {@link #connectStream} names, as {@link #streamNew} takes them.
     * The session manager links a stream to its target, but one that finds the target missing or unusable may take the
     * default source instead, at once or when the target goes away; WirePlumber 0.4 does not with
     * {@code node.dont-reconnect}, and WirePlumber 0.5 with {@code node.dont-fallback}. {@code node.dont-move} keeps a
     * stored choice from overriding the target.
     */
    static final String ONLY_TARGET = "node.dont-reconnect=true node.dont-fallback=true node.dont-move=true";

    /**
     * What the session manager's error says to a stream whose target is missing.
     */
    private static final String TARGET_MISSING = "target not found";

    /**
     * The bound functions, or {@code null} when the library is missing.
     */
    private record Functions(MethodHandle init, MethodHandle loopNew, MethodHandle loopStart, MethodHandle loopStop,
                             MethodHandle loopDestroy, MethodHandle loopLock, MethodHandle loopUnlock,
                             MethodHandle loopTimedWait, MethodHandle loopSignal, MethodHandle loopGetLoop,
                             MethodHandle contextNew, MethodHandle contextDestroy, MethodHandle connectFd,
                             MethodHandle propertiesNewString, MethodHandle streamNew, MethodHandle streamAddListener,
                             MethodHandle streamConnect, MethodHandle streamDisconnect, MethodHandle streamDestroy,
                             MethodHandle streamUpdateParams, MethodHandle dequeue, MethodHandle queue) {
        static Functions load() {
            var library = Native.library("libpipewire-0.3.so.0").orElse(null);
            if (library == null) {
                return null;
            }
            try {
                var functions = new Functions(
                        Native.function(library, "pw_init", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS)),
                        Native.function(library, "pw_thread_loop_new", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS)),
                        Native.function(library, "pw_thread_loop_start", FunctionDescriptor.of(JAVA_INT, ADDRESS)),
                        Native.function(library, "pw_thread_loop_stop", FunctionDescriptor.ofVoid(ADDRESS)),
                        Native.function(library, "pw_thread_loop_destroy", FunctionDescriptor.ofVoid(ADDRESS)),
                        Native.function(library, "pw_thread_loop_lock", FunctionDescriptor.ofVoid(ADDRESS)),
                        Native.function(library, "pw_thread_loop_unlock", FunctionDescriptor.ofVoid(ADDRESS)),
                        Native.function(library, "pw_thread_loop_timed_wait", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT)),
                        Native.function(library, "pw_thread_loop_signal", FunctionDescriptor.ofVoid(ADDRESS, JAVA_BOOLEAN)),
                        Native.function(library, "pw_thread_loop_get_loop", FunctionDescriptor.of(ADDRESS, ADDRESS)),
                        Native.function(library, "pw_context_new", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, JAVA_LONG)),
                        Native.function(library, "pw_context_destroy", FunctionDescriptor.ofVoid(ADDRESS)),
                        Native.function(library, "pw_context_connect_fd", FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT, ADDRESS, JAVA_LONG)),
                        Native.function(library, "pw_properties_new_string", FunctionDescriptor.of(ADDRESS, ADDRESS)),
                        Native.function(library, "pw_stream_new", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, ADDRESS)),
                        Native.function(library, "pw_stream_add_listener", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, ADDRESS, ADDRESS)),
                        Native.function(library, "pw_stream_connect", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT,
                                JAVA_INT, ADDRESS, JAVA_INT)),
                        Native.function(library, "pw_stream_disconnect", FunctionDescriptor.of(JAVA_INT, ADDRESS)),
                        Native.function(library, "pw_stream_destroy", FunctionDescriptor.ofVoid(ADDRESS)),
                        Native.function(library, "pw_stream_update_params", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT)),
                        Native.function(library, "pw_stream_dequeue_buffer", FunctionDescriptor.of(ADDRESS, ADDRESS)),
                        Native.function(library, "pw_stream_queue_buffer", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS)));
                functions.init.invokeExact(MemorySegment.NULL, MemorySegment.NULL);
                return functions;
            } catch (Throwable failure) {
                return null;
            }
        }
    }

    /**
     * The bound functions of a connection that lists objects: {@code pw_context_connect},
     * {@code pw_proxy_destroy}, {@code pw_core_disconnect} and {@code pw_context_load_module}.
     */
    private record GraphFunctions(MethodHandle contextConnect, MethodHandle proxyDestroy, MethodHandle coreDisconnect,
                                  MethodHandle loadModule) {
        static GraphFunctions load() {
            if (FUNCTIONS == null) {
                return null;
            }
            var library = Native.library("libpipewire-0.3.so.0").orElse(null);
            if (library == null) {
                return null;
            }
            try {
                return new GraphFunctions(
                        Native.function(library, "pw_context_connect", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, JAVA_LONG)),
                        Native.function(library, "pw_proxy_destroy", FunctionDescriptor.ofVoid(ADDRESS)),
                        Native.function(library, "pw_core_disconnect", FunctionDescriptor.of(JAVA_INT, ADDRESS)),
                        Native.function(library, "pw_context_load_module", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS,
                                ADDRESS, ADDRESS)));
            } catch (Throwable failure) {
                return null;
            }
        }
    }

    /**
     * Returns whether the library was found.
     *
     * @return whether PipeWire streams can be opened
     */
    static boolean available() {
        return FUNCTIONS != null;
    }

    /**
     * Returns whether the library has the functions of a connection that lists objects.
     *
     * @return whether {@link PipeWireGraph} connections can be opened
     */
    static boolean graphAvailable() {
        return FUNCTIONS != null && GRAPH != null;
    }

    /**
     * Returns the bound functions; callers check {@link #available()} first.
     *
     * @throws IllegalStateException if the library is missing
     */
    private static Functions functions() {
        if (FUNCTIONS == null) {
            throw new IllegalStateException("libpipewire-0.3.so.0 is not installed");
        }
        return FUNCTIONS;
    }

    /**
     * Calls {@code pw_thread_loop_new}.
     *
     * @param name the loop thread's name
     * @return the loop, or {@link MemorySegment#NULL}
     */
    static MemorySegment loopNew(String name) {
        try (var arena = Arena.ofConfined()) {
            return (MemorySegment) functions().loopNew.invokeExact(arena.allocateFrom(name), MemorySegment.NULL);
        } catch (Throwable throwable) {
            throw Native.rethrow(throwable);
        }
    }

    /**
     * Calls {@code pw_thread_loop_start}.
     *
     * @return {@code 0}, or a negative error
     */
    static int loopStart(MemorySegment loop) {
        try {
            return (int) functions().loopStart.invokeExact(loop);
        } catch (Throwable throwable) {
            throw Native.rethrow(throwable);
        }
    }

    /**
     * Calls {@code pw_thread_loop_stop}, which waits for the loop thread; never call it with the lock held.
     */
    static void loopStop(MemorySegment loop) {
        try {
            functions().loopStop.invokeExact(loop);
        } catch (Throwable throwable) {
            throw Native.rethrow(throwable);
        }
    }

    /**
     * Calls {@code pw_thread_loop_destroy}.
     */
    static void loopDestroy(MemorySegment loop) {
        try {
            functions().loopDestroy.invokeExact(loop);
        } catch (Throwable throwable) {
            throw Native.rethrow(throwable);
        }
    }

    /**
     * Calls {@code pw_thread_loop_lock}.
     */
    static void lock(MemorySegment loop) {
        try {
            functions().loopLock.invokeExact(loop);
        } catch (Throwable throwable) {
            throw Native.rethrow(throwable);
        }
    }

    /**
     * Calls {@code pw_thread_loop_unlock}.
     */
    static void unlock(MemorySegment loop) {
        try {
            functions().loopUnlock.invokeExact(loop);
        } catch (Throwable throwable) {
            throw Native.rethrow(throwable);
        }
    }

    /**
     * Calls {@code pw_thread_loop_timed_wait}, which releases the lock until a signal or the timeout.
     *
     * @param seconds the longest wait
     * @return {@code 0}, or a negative error such as {@code -ETIMEDOUT}
     */
    static int timedWait(MemorySegment loop, int seconds) {
        try {
            return (int) functions().loopTimedWait.invokeExact(loop, seconds);
        } catch (Throwable throwable) {
            throw Native.rethrow(throwable);
        }
    }

    /**
     * Calls {@code pw_thread_loop_signal} without waiting for an accept.
     */
    static void signal(MemorySegment loop) {
        try {
            functions().loopSignal.invokeExact(loop, false);
        } catch (Throwable throwable) {
            throw Native.rethrow(throwable);
        }
    }

    /**
     * Calls {@code pw_thread_loop_get_loop}.
     *
     * @return the {@code pw_loop}
     */
    static MemorySegment loopOf(MemorySegment loop) {
        try {
            return (MemorySegment) functions().loopGetLoop.invokeExact(loop);
        } catch (Throwable throwable) {
            throw Native.rethrow(throwable);
        }
    }

    /**
     * Calls {@code pw_context_new} without properties.
     *
     * @return the context, or {@link MemorySegment#NULL}
     */
    static MemorySegment contextNew(MemorySegment loop) {
        try {
            return (MemorySegment) functions().contextNew.invokeExact(loop, MemorySegment.NULL, 0L);
        } catch (Throwable throwable) {
            throw Native.rethrow(throwable);
        }
    }

    /**
     * Calls {@code pw_context_destroy}, which also disconnects its cores.
     */
    static void contextDestroy(MemorySegment context) {
        try {
            functions().contextDestroy.invokeExact(context);
        } catch (Throwable throwable) {
            throw Native.rethrow(throwable);
        }
    }

    /**
     * Calls {@code pw_context_connect_fd}, which takes the descriptor over.
     *
     * @return the core, or {@link MemorySegment#NULL}
     */
    static MemorySegment connect(MemorySegment context, int fd) {
        try {
            return (MemorySegment) functions().connectFd.invokeExact(context, fd, MemorySegment.NULL, 0L);
        } catch (Throwable throwable) {
            throw Native.rethrow(throwable);
        }
    }

    /**
     * Calls {@code pw_stream_new} with properties parsed by {@code pw_properties_new_string}.
     *
     * @param properties the properties, {@code key=value} pairs separated by spaces
     * @return the stream, or {@link MemorySegment#NULL}
     */
    static MemorySegment streamNew(MemorySegment core, String name, String properties) {
        try (var arena = Arena.ofConfined()) {
            var parsed = (MemorySegment) functions().propertiesNewString.invokeExact(arena.allocateFrom(properties));
            return (MemorySegment) functions().streamNew.invokeExact(core, arena.allocateFrom(name), parsed);
        } catch (Throwable throwable) {
            throw Native.rethrow(throwable);
        }
    }

    /**
     * Calls {@code pw_stream_add_listener}.
     *
     * @param hook a zeroed {@link #HOOK}, alive as long as the stream
     * @param events the {@link #STREAM_EVENTS}, alive as long as the stream
     */
    static void addListener(MemorySegment stream, MemorySegment hook, MemorySegment events) {
        try {
            functions().streamAddListener.invokeExact(stream, hook, events, MemorySegment.NULL);
        } catch (Throwable throwable) {
            throw Native.rethrow(throwable);
        }
    }

    /**
     * Returns what a stream's state change says went wrong.
     *
     * @param state the new state
     * @param message the error the state change carries, or {@link MemorySegment#NULL}
     * @return the error, or {@code null} for a change that is none
     */
    static String errorMessage(int state, MemorySegment message) {
        if (!message.equals(MemorySegment.NULL)) {
            return message.reinterpret(4096).getString(0);
        }
        return state == STATE_ERROR ? "unknown error" : null;
    }

    /**
     * Returns whether a stream failed because its target is missing.
     *
     * @param error the error of the stream's state, or {@code null}
     * @return whether the session manager reported the target of an {@link #ONLY_TARGET} stream missing
     */
    static boolean targetMissing(String error) {
        return error != null && error.contains(TARGET_MISSING);
    }

    /**
     * Calls {@code pw_stream_connect} as a consumer of a node, the buffers mapped.
     *
     * @param target the node id
     * @param params an array of pod pointers, the formats offered, preferred first
     * @param count the number of pods
     * @return {@code 0}, or a negative error
     */
    static int connectStream(MemorySegment stream, long target, MemorySegment params, int count) {
        try {
            return (int) functions().streamConnect.invokeExact(stream, DIRECTION_INPUT, (int) target, FLAGS_AUTOCONNECT_MAP,
                    params, count);
        } catch (Throwable throwable) {
            throw Native.rethrow(throwable);
        }
    }

    /**
     * Calls {@code pw_stream_update_params}, which copies the pods.
     *
     * @param params an array of pod pointers
     * @param count the number of pods
     * @return {@code 0}, or a negative error
     */
    static int updateParams(MemorySegment stream, MemorySegment params, int count) {
        try {
            return (int) functions().streamUpdateParams.invokeExact(stream, params, count);
        } catch (Throwable throwable) {
            throw Native.rethrow(throwable);
        }
    }

    /**
     * Calls {@code pw_stream_disconnect} and {@code pw_stream_destroy}.
     */
    static void streamDestroy(MemorySegment stream) {
        try {
            var ignored = (int) functions().streamDisconnect.invokeExact(stream);
            functions().streamDestroy.invokeExact(stream);
        } catch (Throwable throwable) {
            throw Native.rethrow(throwable);
        }
    }

    /**
     * Calls {@code pw_stream_dequeue_buffer}.
     *
     * @return the {@code pw_buffer}, or {@link MemorySegment#NULL} when none is filled
     */
    static MemorySegment dequeue(MemorySegment stream) {
        try {
            return (MemorySegment) functions().dequeue.invokeExact(stream);
        } catch (Throwable throwable) {
            throw Native.rethrow(throwable);
        }
    }

    /**
     * Calls {@code pw_stream_queue_buffer}.
     */
    static void queue(MemorySegment stream, MemorySegment buffer) {
        try {
            var ignored = (int) functions().queue.invokeExact(stream, buffer);
        } catch (Throwable throwable) {
            throw Native.rethrow(throwable);
        }
    }

    /**
     * Returns the bound functions of a connection that lists objects; callers check
     * {@link #graphAvailable()} first.
     *
     * @throws IllegalStateException if the library is missing
     */
    private static GraphFunctions graph() {
        if (GRAPH == null) {
            throw new IllegalStateException("libpipewire-0.3.so.0 is not installed");
        }
        return GRAPH;
    }

    /**
     * Calls {@code pw_context_connect} without properties, which connects to the PipeWire daemon of the
     * user ({@code PIPEWIRE_REMOTE}, else {@code pipewire-0} in {@code XDG_RUNTIME_DIR}).
     *
     * @return the core, or {@link MemorySegment#NULL} when no daemon answers
     */
    static MemorySegment connect(MemorySegment context) {
        return call(() -> (MemorySegment) graph().contextConnect.invokeExact(context, MemorySegment.NULL, 0L));
    }

    /**
     * Calls {@code pw_core_disconnect}, which destroys the proxies of the core.
     */
    static void disconnect(MemorySegment core) {
        call(() -> (int) graph().coreDisconnect.invokeExact(core));
    }

    /**
     * Calls {@code pw_proxy_destroy}.
     */
    static void proxyDestroy(MemorySegment proxy) {
        call(() -> {
            graph().proxyDestroy.invokeExact(proxy);
            return null;
        });
    }

    /**
     * Calls {@code pw_context_load_module}, which loads a module into the context of this process; the context's
     * destruction unloads it.
     *
     * @param name the module's name, such as {@code libpipewire-module-echo-cancel}
     * @param arguments the module's arguments, an object in PipeWire's JSON dialect
     * @return the module, or {@link MemorySegment#NULL} when it is missing or refuses the arguments
     */
    static MemorySegment loadModule(MemorySegment context, String name, String arguments) {
        try (var arena = Arena.ofConfined()) {
            var module = arena.allocateFrom(name);
            var parameters = arena.allocateFrom(arguments);
            return call(() -> (MemorySegment) graph().loadModule.invokeExact(context, module, parameters, MemorySegment.NULL));
        }
    }

    /**
     * A call of a bound function, which throws only what a downcall can.
     *
     * @param <T> the result
     */
    @FunctionalInterface
    private interface Downcall<T> {
        /**
         * Makes the call.
         *
         * @return the result
         * @throws Throwable if the call fails, which a downcall reports only with errors and unchecked exceptions
         */
        T call() throws Throwable;
    }

    /**
     * Makes a call off a stream's path, which may allocate its lambda, rethrowing what it throws as
     * {@link Native#rethrow} does.
     *
     * @return the call's result
     */
    private static <T> T call(Downcall<T> downcall) {
        try {
            return downcall.call();
        } catch (Throwable throwable) {
            throw Native.rethrow(throwable);
        }
    }

    /**
     * Finds a method of an interface as the library's inline wrappers do: in the method table of the
     * object's {@code spa_interface}, called with the implementation's object first.
     *
     * @param object the proxy, which starts with its {@code spa_interface}
     * @param offset the offset of the method in the table
     * @return the method's address and the object to pass first
     * @throws CaptureException.Unsupported if the implementation has no such method
     */
    private static MemorySegment[] method(MemorySegment object, long offset) throws CaptureException.Unsupported {
        var iface = object.reinterpret(SPA_INTERFACE.byteSize());
        var funcs = iface.get(ADDRESS, SPA_INTERFACE.byteOffset(groupElement("funcs")));
        var data = iface.get(ADDRESS, SPA_INTERFACE.byteOffset(groupElement("data")));
        var function = funcs.equals(MemorySegment.NULL) ? MemorySegment.NULL
                : funcs.reinterpret(offset + ADDRESS.byteSize()).get(ADDRESS, offset);
        if (function.equals(MemorySegment.NULL)) {
            throw new CaptureException.Unsupported("pipewire", "the PipeWire interface has no method at offset " + offset);
        }
        return new MemorySegment[]{function, data};
    }

    /**
     * Calls the {@code add_listener} method of an interface.
     *
     * @param object the core, registry or node proxy
     * @param offset the method's offset: {@link #CORE_ADD_LISTENER}, {@link #REGISTRY_ADD_LISTENER} or
     * {@link #NODE_ADD_LISTENER}
     * @param hook a zeroed {@link #HOOK}, alive as long as the object
     * @param events the events, alive as long as the object
     * @param data the value the events receive first
     */
    static void addListener(MemorySegment object, long offset, MemorySegment hook, MemorySegment events, MemorySegment data)
            throws CaptureException.Unsupported {
        var method = method(object, offset);
        try {
            var ignored = (int) ADD_LISTENER.invokeExact(method[0], method[1], hook, events, data);
        } catch (Throwable throwable) {
            throw Native.rethrow(throwable);
        }
    }

    /**
     * Calls {@code pw_core_sync} on the core object.
     *
     * @return the sequence number the {@code done} event will carry
     */
    static int sync(MemorySegment core) throws CaptureException.Unsupported {
        var method = method(core, CORE_SYNC);
        try {
            return (int) SYNC.invokeExact(method[0], method[1], ID_CORE, 0);
        } catch (Throwable throwable) {
            throw Native.rethrow(throwable);
        }
    }

    /**
     * Calls {@code pw_core_get_registry}.
     *
     * @return the registry proxy, or {@link MemorySegment#NULL}
     */
    static MemorySegment registry(MemorySegment core) throws CaptureException.Unsupported {
        var method = method(core, CORE_GET_REGISTRY);
        try {
            return (MemorySegment) GET_REGISTRY.invokeExact(method[0], method[1], VERSION_REGISTRY, 0L);
        } catch (Throwable throwable) {
            throw Native.rethrow(throwable);
        }
    }

    /**
     * Calls {@code pw_registry_bind} for a node.
     *
     * @param id the node's global id
     * @return the node proxy, or {@link MemorySegment#NULL}
     */
    static MemorySegment bindNode(MemorySegment registry, int id) throws CaptureException.Unsupported {
        var method = method(registry, REGISTRY_BIND);
        try (var arena = Arena.ofConfined()) {
            return (MemorySegment) BIND.invokeExact(method[0], method[1], id, arena.allocateFrom(TYPE_NODE), VERSION_NODE, 0L);
        } catch (Throwable throwable) {
            throw Native.rethrow(throwable);
        }
    }

    /**
     * Calls {@code pw_node_enum_params} for every parameter of an id, without a filter.
     *
     * @param id the parameter id, such as {@code SPA_PARAM_EnumFormat}
     * @return the sequence number, or a negative error
     */
    static int enumParams(MemorySegment node, int id) throws CaptureException.Unsupported {
        var method = method(node, NODE_ENUM_PARAMS);
        try {
            return (int) ENUM_PARAMS.invokeExact(method[0], method[1], 0, id, 0, -1, MemorySegment.NULL);
        } catch (Throwable throwable) {
            throw Native.rethrow(throwable);
        }
    }

    /**
     * Calls {@code pw_node_set_param}.
     *
     * @param id the parameter id, such as {@code SPA_PARAM_Props}
     * @param param the parameter's pod, in native memory
     * @return the sequence number, or a negative error
     */
    static int setParam(MemorySegment node, int id, MemorySegment param) throws CaptureException.Unsupported {
        var method = method(node, NODE_SET_PARAM);
        return call(() -> (int) SET_PARAM.invokeExact(method[0], method[1], id, 0, param));
    }

    /**
     * Reads a {@code struct spa_dict} of strings.
     *
     * @param dict the dictionary, or {@link MemorySegment#NULL}
     * @return its items in order; a {@code NULL} value reads as an empty string
     */
    static Map<String, String> dict(MemorySegment dict) {
        var items = new LinkedHashMap<String, String>();
        if (dict.equals(MemorySegment.NULL)) {
            return items;
        }
        var header = dict.reinterpret(SPA_DICT.byteSize());
        var count = header.get(JAVA_INT, SPA_DICT.byteOffset(groupElement("n_items")));
        var array = header.get(ADDRESS, SPA_DICT.byteOffset(groupElement("items")));
        if (count <= 0 || count > MAX_DICT_ITEMS || array.equals(MemorySegment.NULL)) {
            return items;
        }
        array = array.reinterpret(SPA_DICT_ITEM.byteSize() * count);
        for (var index = 0; index < count; index++) {
            var key = array.get(ADDRESS, index * SPA_DICT_ITEM.byteSize());
            var value = array.get(ADDRESS, index * SPA_DICT_ITEM.byteSize() + ADDRESS.byteSize());
            if (!key.equals(MemorySegment.NULL)) {
                items.put(key.reinterpret(MAX_STRING).getString(0),
                        value.equals(MemorySegment.NULL) ? "" : value.reinterpret(MAX_STRING).getString(0));
            }
        }
        return items;
    }
}

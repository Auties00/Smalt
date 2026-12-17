package com.github.auties00.smalt.capture.internal.windows;

import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.internal.task.Uninterruptible;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.function.Consumer;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/**
 * Finds the render endpoint a Bluetooth headset plays on in its current profile.
 *
 * <p>The endpoints of one headset share a container ({@code PKEY_Device_ContainerId}). Windows 11 gives a headset one
 * render endpoint for both profiles and converts its streams; before, the stereo and the hands-free profile have an
 * endpoint each, both stay active, and Windows discards what plays on the stereo one while the hands-free one is in
 * use, that is while a stream records from the headset's microphone. No error tells the stream, so a {@link Watch}
 * looks for such a recording, of any process.
 */
final class WasapiHeadset {
    /**
     * The start of the names of the buses that find Bluetooth devices: {@code BTHENUM}, {@code BTHHFENUM},
     * {@code BTHLEENUM}.
     */
    private static final String BLUETOOTH = "BTH";

    /**
     * The bus of the hands-free endpoints.
     */
    private static final String HANDS_FREE = "BTHHFENUM";

    /**
     * The container of the devices built into the computer, {@code {00000000-0000-0000-FFFF-FFFFFFFFFFFF}}.
     */
    private static final String COMPUTER = "0000000000000000ffffffffffffffff";

    private static final String NO_CONTAINER = "0".repeat(32);

    /**
     * The pause between two looks of a {@link Watch}.
     */
    private static final Duration PAUSE = Duration.ofMillis(500);

    private WasapiHeadset() {
        throw new AssertionError();
    }

    /**
     * Describes an active endpoint.
     *
     * @param id the identifier
     * @param container the container as {@link WasapiDevices#property} reads it, or {@code null}
     * @param enumerator the name of the bus that found the endpoint, or {@code null}
     * @param render whether the endpoint plays
     * @param recording whether a stream records from the endpoint; looked up only for hands-free endpoints
     */
    record Endpoint(String id, String container, String enumerator, boolean render, boolean recording) {
        private boolean bluetooth() {
            return enumerator != null && enumerator.startsWith(BLUETOOTH);
        }

        private boolean handsFree() {
            return HANDS_FREE.equals(enumerator);
        }
    }

    /**
     * Returns the Bluetooth headset an endpoint belongs to.
     *
     * @param endpoints the active endpoints
     * @param id the endpoint
     * @return the container of the headset, or {@code null} when the endpoint is not listed or of no Bluetooth device
     */
    static String containerOf(List<Endpoint> endpoints, String id) {
        var container = endpoints.stream().filter(endpoint -> endpoint.id().equals(id) && endpoint.container() != null)
                .map(Endpoint::container).findFirst().orElse(null);
        if (container == null || container.equals(COMPUTER) || container.equals(NO_CONTAINER)) {
            return null;
        }
        return endpoints.stream().anyMatch(endpoint -> endpoint.bluetooth() && container.equals(endpoint.container())) ? container : null;
    }

    /**
     * Chooses the render endpoint a headset is heard on.
     *
     * @param endpoints the active endpoints
     * @param container the headset's container
     * @param opened the endpoint the session was opened on, preferred unless the headset discards what plays there
     * @return the identifier of the endpoint, or empty while the headset has none
     */
    static Optional<String> choose(List<Endpoint> endpoints, String container, String opened) {
        var own = endpoints.stream().filter(endpoint -> container.equals(endpoint.container())).toList();
        var renders = own.stream().filter(Endpoint::render).toList();
        if (own.stream().anyMatch(endpoint -> !endpoint.render() && endpoint.handsFree() && endpoint.recording())) {
            var handsFree = renders.stream().filter(Endpoint::handsFree).map(Endpoint::id).findFirst();
            if (handsFree.isPresent()) {
                return handsFree;
            }
        }
        return renders.stream().map(Endpoint::id).filter(opened::equals).findFirst()
                .or(() -> renders.stream().map(Endpoint::id).findFirst());
    }

    /**
     * Returns whether a headset has separate endpoints for its profiles, between which a playback must move.
     *
     * @param endpoints the active endpoints
     * @param container the headset's container
     * @return whether one of its render endpoints is the hands-free one and another is not
     */
    static boolean separate(List<Endpoint> endpoints, String container) {
        var renders = endpoints.stream().filter(endpoint -> endpoint.render() && container.equals(endpoint.container())).toList();
        return renders.stream().anyMatch(Endpoint::handsFree) && !renders.stream().allMatch(Endpoint::handsFree);
    }

    /**
     * Lists the active endpoints; called on a thread of the multithreaded apartment.
     *
     * @return the endpoints of both data flows
     * @throws CaptureException if the enumeration fails
     */
    static List<Endpoint> endpoints() throws CaptureException {
        try (var arena = Arena.ofConfined()) {
            var enumerator = Wasapi.createEnumerator(arena);
            try {
                var endpoints = new ArrayList<Endpoint>();
                for (var flow : new int[]{Wasapi.E_RENDER, Wasapi.E_CAPTURE}) {
                    list(enumerator, flow, arena, endpoints);
                }
                return endpoints;
            } finally {
                Com.release(enumerator);
            }
        }
    }

    private static void list(MemorySegment enumerator, int flow, Arena arena, List<Endpoint> endpoints) throws CaptureException {
        var slot = arena.allocate(ADDRESS);
        Wasapi.check(Com.call(enumerator, Wasapi.ENUM_AUDIO_ENDPOINTS, flow, Wasapi.DEVICE_STATE_ACTIVE, slot),
                "IMMDeviceEnumerator::EnumAudioEndpoints");
        var collection = slot.get(ADDRESS, 0);
        try {
            var count = arena.allocate(JAVA_INT);
            Wasapi.check(Com.call(collection, Wasapi.COLLECTION_GET_COUNT, count), "IMMDeviceCollection::GetCount");
            for (var i = 0; i < count.get(JAVA_INT, 0); i++) {
                Wasapi.check(Com.call(collection, Wasapi.COLLECTION_ITEM, i, slot), "IMMDeviceCollection::Item");
                var device = slot.get(ADDRESS, 0);
                try {
                    var bus = WasapiDevices.property(device, Wasapi.PKEY_DEVICE_ENUMERATOR_NAME, arena);
                    var render = flow == Wasapi.E_RENDER;
                    endpoints.add(new Endpoint(WasapiDevices.id(device, arena),
                            WasapiDevices.property(device, Wasapi.PKEY_DEVICE_CONTAINER_ID, arena), bus, render,
                            !render && HANDS_FREE.equals(bus) && inUse(device, arena)));
                } finally {
                    Com.release(device);
                }
            }
        } finally {
            Com.release(collection);
        }
    }

    /**
     * Returns whether a stream of any process runs on an endpoint; an endpoint that does not tell is not in use.
     *
     * @param device the {@code IMMDevice}
     * @param arena the arena of the calling thread
     * @return whether one of the endpoint's audio sessions is active
     */
    static boolean inUse(MemorySegment device, Arena arena) {
        MemorySegment manager;
        try {
            manager = Wasapi.activate(device, Wasapi.IID_AUDIO_SESSION_MANAGER2, arena);
        } catch (CaptureException refused) {
            return false;
        }
        var sessions = MemorySegment.NULL;
        try {
            var slot = arena.allocate(ADDRESS);
            if (Com.call(manager, Wasapi.SESSIONS_GET_ENUMERATOR, slot) < 0) {
                return false;
            }
            sessions = slot.get(ADDRESS, 0);
            var value = arena.allocate(JAVA_INT);
            if (Com.call(sessions, Wasapi.SESSIONS_GET_COUNT, value) < 0) {
                return false;
            }
            var count = value.get(JAVA_INT, 0);
            for (var i = 0; i < count; i++) {
                if (Com.call(sessions, Wasapi.SESSIONS_GET_SESSION, i, slot) < 0) {
                    continue;
                }
                var session = slot.get(ADDRESS, 0);
                try {
                    if (Com.call(session, Wasapi.SESSION_GET_STATE, value) >= 0 && value.get(JAVA_INT, 0) == Wasapi.SESSION_STATE_ACTIVE) {
                        return true;
                    }
                } finally {
                    Com.release(session);
                }
            }
            return false;
        } finally {
            Com.release(sessions);
            Com.release(manager);
        }
    }

    /**
     * Reports, from a thread of its own, the endpoint a headset with {@linkplain #separate separate} endpoints is
     * heard on.
     */
    static final class Watch implements AutoCloseable {
        private final CountDownLatch closed = new CountDownLatch(1);

        /**
         * Starts the watch.
         *
         * @param container the headset's container
         * @param opened the endpoint the session was opened on
         * @param sink receives the endpoint to play on, every time the watch looks
         */
        Watch(String container, String opened, Consumer<String> sink) {
            Thread.ofPlatform().name("smalt-audio-headset").daemon().start(() -> {
                var initialized = false;
                try {
                    initialized = Com.initialize();
                    while (!Uninterruptible.await(closed, PAUSE)) {
                        look(container, opened, sink);
                    }
                } catch (CaptureException unavailable) {
                    // without COM there is no stream to move
                } finally {
                    if (initialized) {
                        Com.uninitialize();
                    }
                }
            });
        }

        private static void look(String container, String opened, Consumer<String> sink) {
            try {
                choose(endpoints(), container, opened).ifPresent(sink);
            } catch (CaptureException changing) {
                // the endpoints are changing: the next look sees them
            }
        }

        @Override
        public void close() {
            closed.countDown();
        }
    }
}

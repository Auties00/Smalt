package com.github.auties00.smalt.capture.harness.sim;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static java.lang.foreign.ValueLayout.JAVA_SHORT;

/**
 * The Windows audio service with the endpoints and faults a scenario gives it, at the level of the COM methods: the
 * device enumerator and its notifications, audio clients, endpoint volumes, and the events and waits of the kernel.
 *
 * <p>Its answers are those Microsoft documents for the Core Audio APIs. A device that goes away answers every call of
 * its clients with {@code AUDCLNT_E_DEVICE_INVALIDATED} and signals no event any more; a format change does the same
 * to the streams that were open, and so does a restart of the audio service, with its own codes.
 */
public final class SimWindows {
    /** The device was removed, disabled, or its format changed. */
    public static final int DEVICE_INVALIDATED = 0x88890004;

    /** The audio service stopped. */
    public static final int SERVICE_NOT_RUNNING = 0x88890010;

    /** The audio engine lost its resources. */
    public static final int RESOURCES_INVALIDATED = 0x88890026;

    /** AUDCLNT_E_WRONG_ENDPOINT_TYPE. */
    private static final int WRONG_ENDPOINT = 0x88890003;

    /** AUDCLNT_STREAMFLAGS_LOOPBACK. */
    private static final int LOOPBACK = 0x00020000;

    private static final int NOT_FOUND = 0x80070490;

    private static final int NO_INTERFACE = 0x80004002;

    /** The flag of a packet that does not follow the one before it. */
    private static final int DATA_DISCONTINUITY = 1;

    /** The flag of a packet whose samples count as zeros, whatever they are. */
    private static final int SILENT = 2;

    private static final int RATE = 48_000;

    private static final int PACKET = 480;

    /** An audio endpoint. */
    public static final class Endpoint {
        public final String id;
        public final boolean render;
        /** What the volume control holds, as the system's slider shows it. */
        public float volume = 1;
        public boolean muted;
        private boolean active = true;
        private long silentFrom;
        private long silentTo;
        private final List<Client> clients = new ArrayList<>();

        private Endpoint(String id, boolean render) {
            this.id = id;
            this.render = render;
            ENDPOINTS.add(this);
        }

        /** {@return the frames its clients played so far} */
        public List<float[]> played() {
            return clients.stream().flatMap(client -> client.played.stream()).toList();
        }

        /**
         * Has the next frames silent: their packets say so with a flag and hold something else, which nobody may read
         * (AUDCLNT_BUFFERFLAGS_SILENT).
         */
        public void silence(int frames) {
            silentFrom = clients.stream().mapToLong(client -> client.position).max().orElse(0);
            silentTo = silentFrom + frames;
        }

        /** Returns the sample it records, or as an output plays, at a frame of a channel. */
        public float sample(long frame, int channel) {
            return frame >= silentFrom && frame < silentTo ? 0 : SimWindows.sample(this, frame, channel);
        }

        /** Returns when its first running stream records a frame. */
        public long timeOf(long frame) {
            return clients.stream().filter(client -> client.starts > 0).findFirst().orElseThrow().startedNanos
                   + frame * 1_000_000_000L / RATE;
        }

        /** {@return the times its clients were started} */
        public int starts() {
            return clients.stream().mapToInt(client -> client.starts).sum();
        }

        /** Loses the packets of the next frames, a multiple of 480: the first one after them does not follow the last. */
        public void lose(int frames) {
            clients.forEach(client -> client.lost += frames);
        }
    }

    private static final class Client {
        private final Endpoint endpoint;
        private int channels;
        private int bufferFrames;
        private MemorySegment event = MemorySegment.NULL;
        private boolean running;
        private int starts;
        private int failure;
        private int lost;
        private boolean glitch;
        private boolean loopback;
        private long position;
        private long startedNanos;
        private final ArrayDeque<Packet> packets = new ArrayDeque<>();
        private final List<float[]> played = new ArrayList<>();
        private long written;
        private MemorySegment buffer;
        private int granted;

        private Client(Endpoint endpoint) {
            this.endpoint = endpoint;
            endpoint.clients.add(this);
        }

        private long consumed() {
            return running ? Math.min(written, (VirtualTime.nanoTime() - startedNanos) * RATE / 1_000_000_000L) : 0;
        }
    }

    private record Packet(MemorySegment samples, int flags, long position, long hundredNanos) {
    }

    private static final Arena MEMORY = Arena.ofAuto();

    private static final List<Endpoint> ENDPOINTS = new ArrayList<>();

    private static final Map<Boolean, Endpoint> DEFAULTS = new HashMap<>();

    private static final Set<MemorySegment> WATCHES = new HashSet<>();

    private static final Set<Long> SIGNALLED = new HashSet<>();

    static {
        defineKernel();
        SimLinker.define("CoInitializeEx", _ -> 0);
        SimLinker.define("CoUninitialize", _ -> null);
        SimLinker.define("CoTaskMemFree", _ -> null);
        SimLinker.define("CoIncrementMTAUsage", _ -> 0);
        SimLinker.define("PropVariantClear", _ -> 0);
        SimLinker.define("AvSetMmThreadCharacteristicsW", _ -> MemorySegment.NULL);
        SimLinker.define("SetThreadDpiAwarenessContext", _ -> MemorySegment.NULL);
        SimLinker.define("CoCreateInstance", arguments -> give(arguments[4], enumerator()));
    }

    private SimWindows() {
        throw new AssertionError();
    }

    /** Adds an endpoint; the first of its direction becomes the default. */
    public static Endpoint add(String id, boolean render) {
        var endpoint = new Endpoint(id, render);
        DEFAULTS.putIfAbsent(render, endpoint);
        watches(3, id, 1);
        return endpoint;
    }

    /** Disables an endpoint, as unplugging it or turning it off does. */
    public static void remove(Endpoint endpoint) {
        endpoint.active = false;
        fail(endpoint, DEVICE_INVALIDATED);
        // not present
        watches(3, endpoint.id, 4);
        if (DEFAULTS.get(endpoint.render) == endpoint) {
            var next = ENDPOINTS.stream().filter(other -> other.active && other.render == endpoint.render).findFirst();
            DEFAULTS.remove(endpoint.render);
            next.ifPresent(SimWindows::makeDefault);
        }
    }

    /** Ends the streams of an endpoint, whose calls give a code from now on. */
    public static void fail(Endpoint endpoint, int code) {
        endpoint.clients.forEach(client -> client.failure = code);
    }

    /** Makes an endpoint the default of its direction for every role. */
    public static void makeDefault(Endpoint endpoint) {
        DEFAULTS.put(endpoint.render, endpoint);
        for (var role = 0; role < 3; role++) {
            var id = wide(endpoint.id);
            for (var watch : WATCHES) {
                call(watch, 6, endpoint.render ? 0 : 1, role, id);
            }
        }
    }

    /** Returns the sample at a frame: each channel of each endpoint has a sound of its own. */
    private static float sample(Endpoint endpoint, long frame, int channel) {
        var hash = VirtualTime.hash(frame, channel + 2 * ENDPOINTS.indexOf(endpoint));
        return (float) (0.8 * ((hash & 0xFFFF) / 32768.0 - 1));
    }

    private static void watches(int method, String id, int state) {
        for (var watch : WATCHES) {
            call(watch, method, wide(id), state);
        }
    }

    private static void call(MemorySegment object, int method, Object... arguments) {
        var table = object.reinterpret(8).get(ADDRESS, 0).reinterpret(8L * (method + 1));
        var passed = new Object[arguments.length + 1];
        passed[0] = object;
        System.arraycopy(arguments, 0, passed, 1, arguments.length);
        SimLinker.call(table.getAtIndex(ADDRESS, method), passed);
    }

    private static MemorySegment wide(String text) {
        return MEMORY.allocateFrom(text, StandardCharsets.UTF_16LE);
    }

    private static MemorySegment view(Object pointer, long size) {
        return ((MemorySegment) pointer).reinterpret(size);
    }

    private static int give(Object slot, MemorySegment value) {
        view(slot, 8).set(ADDRESS, 0, value);
        return 0;
    }

    private static int give(Object slot, int value) {
        view(slot, 4).set(JAVA_INT, 0, value);
        return 0;
    }

    private static int give(Object slot, long value) {
        view(slot, 8).set(JAVA_LONG, 0, value);
        return 0;
    }

    private static int data1(Object guid) {
        return view(guid, 16).get(JAVA_INT.withByteAlignment(1), 0);
    }

    /** Creates a COM object of the methods given by their place in the table; another one fails the scenario. */
    private static MemorySegment object(String name, Map<Integer, SimLinker.Function> methods) {
        var table = MEMORY.allocate(ADDRESS, 32);
        for (var slot = 0; slot < 32; slot++) {
            var index = slot;
            table.setAtIndex(ADDRESS, slot, SimLinker.pointer(methods.getOrDefault(slot, slot == 1 || slot == 2 ? _ -> 1
                    : arguments -> {
                        throw new UnsupportedOperationException("the simulation has no method " + index + " of " + name);
                    })));
        }
        var object = MEMORY.allocate(ADDRESS);
        object.set(ADDRESS, 0, table);
        return object;
    }

    private static void defineKernel() {
        SimLinker.define("CreateEventW", _ -> MEMORY.allocate(8));
        SimLinker.define("SetEvent", arguments -> {
            signal((MemorySegment) arguments[0]);
            return 1;
        });
        SimLinker.define("CloseHandle", _ -> 1);
        SimLinker.define("WaitForSingleObject", arguments -> {
            var event = ((MemorySegment) arguments[0]).address();
            VirtualTime.block(VirtualTime.nanoTime() + (int) arguments[1] * 1_000_000L, () -> SIGNALLED.contains(event));
            synchronized (SIGNALLED) {
                return SIGNALLED.remove(event) ? 0 : 258;
            }
        });
        SimLinker.define("QueryPerformanceCounter", arguments -> {
            give(arguments[0], VirtualTime.nanoTime() / 100);
            return 1;
        });
        SimLinker.define("QueryPerformanceFrequency", arguments -> {
            give(arguments[0], 10_000_000L);
            return 1;
        });
    }

    private static void signal(MemorySegment event) {
        synchronized (SIGNALLED) {
            SIGNALLED.add(event.address());
        }
    }

    private static MemorySegment enumerator() {
        return object("IMMDeviceEnumerator", Map.of(
                3, arguments -> {
                    var found = ENDPOINTS.stream().filter(endpoint -> endpoint.active
                            && endpoint.render == ((int) arguments[1] == 0)).toList();
                    return give(arguments[3], object("IMMDeviceCollection", Map.of(
                            3, count -> give(count[1], found.size()),
                            4, item -> give(item[2], device(found.get((int) item[1]))))));
                },
                4, arguments -> {
                    var endpoint = DEFAULTS.get((int) arguments[1] == 0);
                    return endpoint == null ? NOT_FOUND : give(arguments[3], device(endpoint));
                },
                5, arguments -> {
                    var id = view(arguments[1], Long.MAX_VALUE).getString(0, StandardCharsets.UTF_16LE);
                    var endpoint = ENDPOINTS.stream().filter(found -> found.id.equals(id)).findFirst();
                    return endpoint.isEmpty() ? NOT_FOUND : give(arguments[2], device(endpoint.get()));
                },
                6, arguments -> {
                    WATCHES.add((MemorySegment) arguments[1]);
                    return 0;
                },
                7, arguments -> {
                    WATCHES.removeIf(watch -> watch.address() == ((MemorySegment) arguments[1]).address());
                    return 0;
                }));
    }

    private static MemorySegment device(Endpoint endpoint) {
        return object("IMMDevice", Map.of(
                3, arguments -> {
                    if (!endpoint.active) {
                        return DEVICE_INVALIDATED;
                    }
                    return switch (data1(arguments[1])) {
                        case 0x1CB9AD4C -> give(arguments[4], client(new Client(endpoint)));
                        case 0x5CDF2C82 -> give(arguments[4], volume(endpoint));
                        default -> NO_INTERFACE;
                    };
                },
                4, arguments -> give(arguments[2], object("IPropertyStore", Map.of(5, value -> {
                    var key = view(value[1], 20);
                    var variant = view(value[2], 24);
                    // the friendly name; the container and the bus of a device are not known
                    if (data1(key) == 0xA45C254E && key.get(JAVA_INT.withByteAlignment(1), 16) == 14) {
                        variant.set(JAVA_SHORT, 0, (short) 31);
                        variant.set(ADDRESS, 8, wide(endpoint.id));
                    } else {
                        variant.set(JAVA_SHORT, 0, (short) 0);
                    }
                    return 0;
                }))),
                5, arguments -> give(arguments[1], wide(endpoint.id)),
                6, arguments -> give(arguments[1], endpoint.active ? 1 : 4)));
    }

    private static MemorySegment volume(Endpoint endpoint) {
        return object("IAudioEndpointVolume", Map.of(
                7, arguments -> {
                    endpoint.volume = (float) arguments[1];
                    return 0;
                },
                9, arguments -> {
                    view(arguments[1], 4).set(JAVA_FLOAT, 0, endpoint.volume);
                    return 0;
                },
                14, arguments -> {
                    endpoint.muted = (int) arguments[1] != 0;
                    return 0;
                },
                15, arguments -> give(arguments[1], endpoint.muted ? 1 : 0)));
    }

    private static MemorySegment client(Client client) {
        return object("IAudioClient", Map.ofEntries(
                Map.entry(0, _ -> NO_INTERFACE),
                Map.entry(3, arguments -> {
                    client.loopback = ((int) arguments[2] & LOOPBACK) != 0;
                    if (client.loopback && !client.endpoint.render) {
                        return WRONG_ENDPOINT;
                    }
                    client.channels = view(arguments[5], 16).get(JAVA_SHORT, 2);
                    client.bufferFrames = (int) ((long) arguments[3] * RATE / 10_000_000);
                    if (view(arguments[5], 16).get(JAVA_INT, 4) != RATE) {
                        throw new UnsupportedOperationException("the simulated endpoints run at " + RATE + " Hz only");
                    }
                    return client.failure;
                }),
                Map.entry(4, arguments -> give(arguments[1], client.bufferFrames)),
                Map.entry(5, arguments -> give(arguments[1], 0L)),
                Map.entry(6, arguments -> client.failure != 0 ? client.failure
                        : give(arguments[1], (int) (client.written - client.consumed()))),
                Map.entry(7, _ -> 0x88890008),
                Map.entry(8, arguments -> client.failure != 0 ? client.failure : give(arguments[1], mixFormat())),
                Map.entry(9, arguments -> {
                    give(arguments[1], 100_000L);
                    return give(arguments[2], 30_000L);
                }),
                Map.entry(10, _ -> {
                    client.running = true;
                    client.starts++;
                    client.startedNanos = VirtualTime.nanoTime();
                    cycle(client);
                    return client.failure;
                }),
                Map.entry(11, _ -> {
                    client.running = false;
                    return client.failure;
                }),
                Map.entry(13, arguments -> {
                    client.event = (MemorySegment) arguments[1];
                    return client.failure;
                }),
                Map.entry(14, arguments -> switch (data1(arguments[1])) {
                    // an output records only its loopback, and nothing plays to an input
                    case 0xC8ADBD64 -> client.endpoint.render && !client.loopback ? WRONG_ENDPOINT : give(arguments[2], recorder(client));
                    case 0xF294ACFC -> !client.endpoint.render || client.loopback ? WRONG_ENDPOINT : give(arguments[2], player(client));
                    case 0xCD63314F -> give(arguments[2], clock(client));
                    default -> NO_INTERFACE;
                })));
    }

    private static MemorySegment mixFormat() {
        var format = MEMORY.allocate(40, 8);
        format.set(JAVA_SHORT, 0, (short) 0xFFFE);
        format.set(JAVA_SHORT, 2, (short) 2);
        format.set(JAVA_INT, 4, RATE);
        format.set(JAVA_INT, 8, RATE * 8);
        format.set(JAVA_SHORT, 12, (short) 8);
        format.set(JAVA_SHORT, 14, (short) 32);
        format.set(JAVA_SHORT, 16, (short) 22);
        format.set(JAVA_SHORT, 18, (short) 32);
        format.set(JAVA_INT, 20, 3);
        // KSDATAFORMAT_SUBTYPE_IEEE_FLOAT
        MemorySegment.copy(MemorySegment.ofArray(new byte[]{3, 0, 0, 0, 0, 0, 0x10, 0, (byte) 0x80, 0, 0, (byte) 0xAA, 0, 0x38,
                (byte) 0x9B, 0x71}), JAVA_BYTE, 0, format, JAVA_BYTE, 24, 16);
        return format;
    }

    /** Runs the engine of a stream every ten milliseconds, as the shared mode does. */
    private static void cycle(Client client) {
        VirtualTime.at(VirtualTime.nanoTime() + PACKET * 1_000_000_000L / RATE, () -> {
            if (!client.running || client.failure != 0) {
                return;
            }
            if (client.lost > 0) {
                client.lost -= PACKET;
                client.position += PACKET;
                client.glitch = true;
                cycle(client);
                return;
            }
            // a loopback client of a render endpoint records what it plays, here the same known sound
            var samples = MEMORY.allocate(JAVA_FLOAT, (long) PACKET * client.channels);
            for (var i = 0; i < PACKET; i++) {
                for (var channel = 0; channel < client.channels; channel++) {
                    samples.setAtIndex(JAVA_FLOAT, (long) i * client.channels + channel, sample(client.endpoint, client.position + i, channel));
                }
            }
            synchronized (client) {
                client.packets.add(new Packet(samples, (client.glitch ? DATA_DISCONTINUITY : 0)
                        | (client.position >= client.endpoint.silentFrom && client.position < client.endpoint.silentTo ? SILENT : 0),
                        client.position,
                        (VirtualTime.nanoTime() - PACKET * 1_000_000_000L / RATE) / 100));
            }
            client.glitch = false;
            client.position += PACKET;
            // now and then the engine tells late: the stamp of a packet is when it was recorded, not when it came
            VirtualTime.at(VirtualTime.nanoTime() + (client.position / PACKET % 7 == 3 ? 4_000_000 : 0), () -> signal(client.event));
            cycle(client);
        });
    }

    private static MemorySegment recorder(Client client) {
        return object("IAudioCaptureClient", Map.of(
                3, arguments -> {
                    if (client.failure != 0) {
                        return client.failure;
                    }
                    var packet = client.packets.getFirst();
                    give(arguments[1], packet.samples);
                    give(arguments[2], PACKET);
                    give(arguments[3], packet.flags);
                    give(arguments[4], packet.position);
                    return give(arguments[5], packet.hundredNanos);
                },
                4, _ -> {
                    synchronized (client) {
                        client.packets.removeFirst();
                    }
                    return client.failure;
                },
                5, arguments -> {
                    synchronized (client) {
                        return client.failure != 0 ? client.failure : give(arguments[1], client.packets.isEmpty() ? 0 : PACKET);
                    }
                }));
    }

    private static MemorySegment player(Client client) {
        return object("IAudioRenderClient", Map.of(
                3, arguments -> {
                    if (client.failure != 0) {
                        return client.failure;
                    }
                    client.granted = (int) arguments[1];
                    client.buffer = MEMORY.allocate(JAVA_FLOAT, (long) client.granted * client.channels);
                    return give(arguments[2], client.buffer);
                },
                4, arguments -> {
                    for (var i = 0; i < (int) arguments[1]; i++) {
                        client.played.add(client.buffer.asSlice(4L * i * client.channels, 4L * client.channels).toArray(JAVA_FLOAT));
                    }
                    client.written += (int) arguments[1];
                    return client.failure;
                }));
    }

    private static MemorySegment clock(Client client) {
        return object("IAudioClock", Map.of(
                3, arguments -> give(arguments[1], (long) RATE),
                4, arguments -> {
                    give(arguments[1], client.consumed());
                    return client.failure != 0 ? client.failure : give(arguments[2], VirtualTime.nanoTime() / 100);
                }));
    }
}

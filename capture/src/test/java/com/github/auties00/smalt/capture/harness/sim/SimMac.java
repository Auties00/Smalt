package com.github.auties00.smalt.capture.harness.sim;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.LongPredicate;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_CHAR;
import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/**
 * CoreAudio's hardware layer with the devices, applications and faults a scenario gives it, at the level of the C
 * functions: devices with properties and listeners, process taps, aggregate devices, I/O callbacks and output units.
 *
 * <p>What it takes for granted, each from Apple's headers or from what CI's Macs logged:
 * <ul>
 *   <li>a tap made with a device's UID hears only what plays to that device ({@code CATapDescription});</li>
 *   <li>an application that plays to the default output goes on, on the new one, when the default changes;</li>
 *   <li>a tap's callback runs only while a client keeps the tapped device running;</li>
 *   <li>after a late cycle of a client, a tap reads that client's sound cut short by zeros, until the client starts
 *   again; a new tap does not cure it ({@code .github/scripts/tap-reference.swift}, the tap soaks);</li>
 *   <li>the voice processing unit takes the echo of the device bound to its output element.</li>
 * </ul>
 */
public final class SimMac {
    /** What an application plays: whether it sounds at a frame, or is exactly zero. */
    public static final class App {
        public final int object;
        public final long pid;
        /** The device it plays to, or {@code null} for the default output. */
        public Device device;
        public LongPredicate gate = _ -> true;
        public boolean playing;
        /** The frames at the end of each tapped block that are zeros, after a late cycle. */
        public int cutShort;
        public final double amplitude;

        private App(long pid, double amplitude) {
            this.object = nextObject++;
            this.pid = pid;
            this.amplitude = amplitude;
            APPS.add(this);
        }

        /** Returns the sample at a frame: never zero while the gate is open. */
        public float sample(long frame) {
            // the bits of the frame number make every stretch of the sound unlike any other
            var hash = (frame * 0x9E3779B97F4A7C15L + object) >>> 40;
            return gate.test(frame) ? (float) (amplitude * (0.25 + 0.75 * (hash & 0xFFFF) / 65535.0)) : 0f;
        }
    }

    /** An audio device. */
    public static final class Device {
        public final int object = nextObject++;
        public final String uid;
        public final int inputs;
        public final int outputs;
        public int rate = 48_000;
        public int bufferFrames = 512;
        public boolean alive = true;
        /** The sound of the input. */
        public LongPredicate voice = _ -> true;

        private Device(String uid, int inputs, int outputs) {
            this.uid = uid;
            this.inputs = inputs;
            this.outputs = outputs;
            DEVICES.add(this);
        }

        /** Returns the sample of the input's sound at a frame. */
        public float input(long frame) {
            return voice.test(frame) ? (float) (0.1 + 0.3 * ((frame * 0x9E3779B97F4A7C15L >>> 40 & 0xFFFF) / 65535.0)) : 0f;
        }
    }

    /** A tap description, as a tap was created or changed with. */
    public static final class Tap {
        private final int object = nextObject++;
        private final String uid = "tap-" + object;
        private Description description;
        private final int rate;

        private Tap(Description description) {
            this.description = description;
            this.rate = device(description.deviceUid).rate;
        }
    }

    private static final class Description {
        private boolean include;
        private List<Integer> processes = List.of();
        private String deviceUid;
    }

    private static final class Aggregate {
        private final int object = nextObject++;
        private final String uid;
        private final Tap tap;
        private int bufferFrames = 512;
        private MemorySegment callback;
        private MemorySegment client;
        private boolean running;
        /** The frame after the last block delivered. */
        private long position;

        private Aggregate(String uid, Tap tap) {
            this.uid = uid;
            this.tap = tap;
        }
    }

    /** An output unit of the product. */
    public static final class Unit {
        private final boolean voice;
        private final Map<Integer, Integer> devices = new HashMap<>();
        private final Map<Integer, MemorySegment> callbacks = new HashMap<>();
        private boolean running;
        private int starts;
        private int channels = 2;
        private int rate = 48_000;
        /** What it rendered, one channel, by the frame of its device. */
        private final TreeMap<Long, Float> played = new TreeMap<>();
        /** The frames the device skipped, a late cycle, before the next callback. */
        private int skip;
        private long skipped;
        /** The frame of the next cycle, and the block the cycle under way moves. */
        private long position;
        private long recorded;
        public int cutShort;

        private Unit(boolean voice) {
            this.voice = voice;
        }

        /** {@return how often the product started it} */
        public int starts() {
            return starts;
        }

        /** {@return the device bound to its output element, or 0} */
        public int output() {
            return devices.getOrDefault(0, 0);
        }

        /** {@return the first channel of what it rendered, in order} */
        public List<Float> played() {
            return List.copyOf(played.values());
        }

        /** Makes the next cycle late, after which taps read the unit's sound cut short. */
        public void lateCycle(int frames, int cutShort) {
            skip = frames;
            this.cutShort = cutShort;
        }
    }

    private record Listener(int object, int selector, MemorySegment callback, MemorySegment client) {
    }

    private static final Arena MEMORY = Arena.ofAuto();

    /** The latency and the safety offset of every device, in frames. */
    private static final int LATENCY = 96;

    private static final int SAFETY = 32;

    private static final int NOT_FOUND = code("who?");

    private static final int BAD_OBJECT = code("!obj");

    private static int nextObject = 100;

    private static final List<Device> DEVICES = new ArrayList<>();

    private static final List<App> APPS = new ArrayList<>();

    private static final Map<Integer, Tap> TAPS = new LinkedHashMap<>();

    private static final Map<Integer, Aggregate> AGGREGATES = new LinkedHashMap<>();

    private static final Map<Long, Unit> UNITS = new LinkedHashMap<>();

    private static final List<Listener> LISTENERS = new ArrayList<>();

    /** The Objective-C and CoreFoundation objects, selectors and classes, by address. */
    private static final Map<Long, Object> OBJECTS = new HashMap<>();

    private static final Map<String, MemorySegment> NAMES = new HashMap<>();

    private static Device defaultInput;

    private static Device defaultOutput;

    /** The process taps created so far. */
    public static int tapsCreated;

    /** What the user answered to the permission prompt: 0 granted, 1 refused, 2 not asked. */
    public static int permission;

    /** What the voice processing unit says of its bypass, or -1 when it does not answer. */
    public static int bypass;

    /** Whether the callbacks of taps stay away although the device runs. */
    public static boolean tapsStalled;

    /** The process object of this process, which has one while it plays. */
    private static final App SELF = new App(ProcessHandle.current().pid(), 0);

    static {
        defineAudio();
        defineUnits();
        defineObjects();
    }

    private SimMac() {
        throw new AssertionError();
    }

    /** Returns the code of four characters. */
    public static int code(String text) {
        return text.charAt(0) << 24 | text.charAt(1) << 16 | text.charAt(2) << 8 | text.charAt(3);
    }

    /** Adds a device; the first with an input or an output becomes the default one. */
    public static Device addDevice(String uid, int inputs, int outputs) {
        var device = new Device(uid, inputs, outputs);
        defaultInput = defaultInput == null && inputs > 0 ? device : defaultInput;
        defaultOutput = defaultOutput == null && outputs > 0 ? device : defaultOutput;
        notify(1, code("dev#"));
        return device;
    }

    /** Adds an application that is not playing yet. */
    public static App addApp(long pid, double amplitude) {
        var app = new App(pid, amplitude);
        notify(1, code("prs#"));
        return app;
    }

    /** Ends an application. */
    public static void exit(App app) {
        app.playing = false;
        APPS.remove(app);
        notify(1, code("prs#"));
    }

    /** Makes a device the default output, as the user does. */
    public static void defaultOutput(Device device) {
        defaultOutput = device;
        notify(1, code("dOut"));
    }

    /** Makes a device the default input, as the user does. */
    public static void defaultInput(Device device) {
        defaultInput = device;
        notify(1, code("dIn "));
    }

    /** Takes a device away, as unplugging it does. */
    public static void remove(Device device) {
        device.alive = false;
        DEVICES.remove(device);
        if (defaultOutput == device) {
            defaultOutput(DEVICES.stream().filter(other -> other.outputs > 0).findFirst().orElse(null));
        }
        if (defaultInput == device) {
            defaultInput(DEVICES.stream().filter(other -> other.inputs > 0).findFirst().orElse(null));
        }
        notify(device.object, code("livn"));
        notify(1, code("dev#"));
    }

    /** Changes the nominal rate of a device. */
    public static void rate(Device device, int rate) {
        device.rate = rate;
        notify(device.object, code("nsrt"));
    }

    /** {@return the units of the product that exist, the oldest first} */
    public static List<Unit> units() {
        return List.copyOf(UNITS.values());
    }

    /** {@return the frame a device is at} */
    public static long frame(Device device) {
        return VirtualTime.elapsed() / 1_000 * device.rate / 1_000_000;
    }

    /** Returns when the sound of a frame was in the air, before it went through the device. */
    public static long recordedAt(Device device, long frame) {
        return timeOf(device, frame - LATENCY - SAFETY);
    }

    /** Returns when a device reaches a frame, never before it. */
    private static long timeOf(Device device, long frame) {
        return VirtualTime.nanoTime() - VirtualTime.elapsed() + (frame * 1_000_000_000L + device.rate - 1) / device.rate;
    }

    /** Returns the next position of a client, on its device's clock again after a pause or a change of the rate. */
    private static long next(Device device, long position, int frames) {
        var now = frame(device);
        return Math.abs(now - position) > 2L * frames ? now + frames : position + frames;
    }

    private static void notify(int object, int selector) {
        // CoreAudio calls the listeners on a thread of its own, after the change
        VirtualTime.at(VirtualTime.nanoTime(), () -> {
            for (var listener : List.copyOf(LISTENERS)) {
                if (listener.object == object && listener.selector == selector) {
                    var address = ints(selector, code("glob"), 0);
                    SimLinker.call(listener.callback, object, 1, address, listener.client);
                }
            }
        });
    }

    private static Device device(String uid) {
        return DEVICES.stream().filter(device -> device.uid.equals(uid)).findFirst().orElse(null);
    }

    private static Device device(int object) {
        return DEVICES.stream().filter(device -> device.object == object).findFirst().orElse(null);
    }

    private static Device playsTo(App app) {
        return app.device != null ? app.device : defaultOutput;
    }

    private static boolean running(Device device) {
        return APPS.stream().anyMatch(app -> app.playing && playsTo(app) == device)
               || UNITS.values().stream().anyMatch(unit -> unit.running && (unit.output() == device.object
                       || unit.devices.getOrDefault(1, 0) == device.object));
    }

    private static MemorySegment ints(int... values) {
        return MEMORY.allocateFrom(JAVA_INT, values);
    }

    private static MemorySegment string(String value) {
        var slot = MEMORY.allocate(ADDRESS);
        slot.set(ADDRESS, 0, object(value));
        return slot;
    }

    private static MemorySegment real(double value) {
        return MEMORY.allocateFrom(JAVA_DOUBLE, value);
    }

    private static MemorySegment streams(int channels) {
        var list = MEMORY.allocate(channels == 0 ? 8 : 24, 8);
        list.set(JAVA_INT, 0, channels == 0 ? 0 : 1);
        if (channels > 0) {
            list.set(JAVA_INT, 8, channels);
        }
        return list;
    }

    /** Returns the value of a property, or {@code null} when the object has none. */
    private static MemorySegment property(int object, int selector, int scope) {
        var name = new String(new char[]{(char) (selector >>> 24), (char) (selector >>> 16 & 0xFF),
                (char) (selector >>> 8 & 0xFF), (char) (selector & 0xFF)});
        if (object == 1) {
            return switch (name) {
                case "dev#" -> ints(java.util.stream.IntStream.concat(DEVICES.stream().mapToInt(device -> device.object),
                        AGGREGATES.values().stream().mapToInt(aggregate -> aggregate.object)).toArray());
                case "dIn " -> ints(defaultInput == null ? 0 : defaultInput.object);
                case "dOut" -> ints(defaultOutput == null ? 0 : defaultOutput.object);
                case "prs#" -> ints(APPS.stream().filter(app -> app != SELF
                        || UNITS.values().stream().anyMatch(unit -> unit.running)).mapToInt(app -> app.object).toArray());
                default -> null;
            };
        }
        var app = APPS.stream().filter(found -> found.object == object).findFirst();
        if (app.isPresent()) {
            return name.equals("ppid") ? ints((int) app.get().pid) : null;
        }
        if (TAPS.get(object) instanceof Tap tap) {
            return switch (name) {
                case "tuid" -> string(tap.uid);
                case "tfmt" -> format(tap.rate, 2);
                default -> null;
            };
        }
        if (AGGREGATES.get(object) instanceof Aggregate aggregate) {
            var tapped = device(aggregate.tap.description.deviceUid);
            return switch (name) {
                case "uid ", "lnam" -> string(aggregate.uid);
                case "nsrt" -> real(tapped == null ? aggregate.tap.rate : tapped.rate);
                case "fsiz" -> ints(aggregate.bufferFrames);
                case "ltnc" -> ints(LATENCY);
                case "saft" -> ints(SAFETY);
                case "slay" -> streams(scope == code("inpt") ? 2 : 0);
                case "livn" -> ints(1);
                default -> null;
            };
        }
        var device = device(object);
        if (device == null) {
            return name.equals("livn") ? ints(0) : null;
        }
        return switch (name) {
            case "uid ", "lnam" -> string(device.uid);
            case "slay" -> streams(scope == code("inpt") ? device.inputs : device.outputs);
            case "nsrt" -> real(device.rate);
            case "nsr#" -> MEMORY.allocateFrom(JAVA_DOUBLE, 44_100, 44_100, 48_000, 48_000);
            case "fsiz" -> ints(device.bufferFrames);
            case "ltnc" -> ints(LATENCY);
            case "saft" -> ints(SAFETY);
            case "tran" -> ints(0);
            case "livn" -> ints(1);
            case "gone" -> ints(running(device) ? 1 : 0);
            case "oink" -> ints(-1);
            default -> null;
        };
    }

    private static MemorySegment format(double rate, int channels) {
        var format = MEMORY.allocate(40, 8);
        format.set(JAVA_DOUBLE, 0, rate);
        format.set(JAVA_INT, 8, code("lpcm"));
        // a packed float
        format.set(JAVA_INT, 12, 9);
        format.set(JAVA_INT, 16, 4 * channels);
        format.set(JAVA_INT, 20, 1);
        format.set(JAVA_INT, 24, 4 * channels);
        format.set(JAVA_INT, 28, channels);
        format.set(JAVA_INT, 32, 32);
        return format;
    }

    private static MemorySegment view(Object pointer, long size) {
        return ((MemorySegment) pointer).reinterpret(size);
    }

    private static void defineAudio() {
        SimLinker.define("AudioObjectGetPropertyDataSize", arguments -> {
            var address = view(arguments[1], 12);
            var value = property((int) arguments[0], address.get(JAVA_INT, 0), address.get(JAVA_INT, 4));
            if (value == null) {
                return NOT_FOUND;
            }
            view(arguments[4], 4).set(JAVA_INT, 0, (int) value.byteSize());
            return 0;
        });
        SimLinker.define("AudioObjectGetPropertyData", arguments -> {
            var address = view(arguments[1], 12);
            var value = property((int) arguments[0], address.get(JAVA_INT, 0), address.get(JAVA_INT, 4));
            if (value == null) {
                return NOT_FOUND;
            }
            var size = view(arguments[4], 4);
            var bytes = Math.min(value.byteSize(), size.get(JAVA_INT, 0));
            MemorySegment.copy(value, 0, view(arguments[5], bytes), 0, bytes);
            size.set(JAVA_INT, 0, (int) bytes);
            return 0;
        });
        SimLinker.define("AudioObjectSetPropertyData", arguments -> {
            var object = (int) arguments[0];
            var selector = view(arguments[1], 12).get(JAVA_INT, 0);
            var data = view(arguments[5], (int) arguments[4]);
            if (selector == code("fsiz")) {
                if (AGGREGATES.get(object) instanceof Aggregate aggregate) {
                    aggregate.bufferFrames = data.get(JAVA_INT, 0);
                } else if (device(object) instanceof Device device) {
                    device.bufferFrames = data.get(JAVA_INT, 0);
                }
                return 0;
            }
            if (selector == code("tdsc") && TAPS.get(object) instanceof Tap tap) {
                tap.description = (Description) OBJECTS.get(data.get(ADDRESS, 0).address());
                return 0;
            }
            if (selector == code("dOut") && object == 1) {
                defaultOutput(device(data.get(JAVA_INT, 0)));
                return 0;
            }
            return NOT_FOUND;
        });
        SimLinker.define("AudioObjectAddPropertyListener", arguments -> {
            LISTENERS.add(new Listener((int) arguments[0], view(arguments[1], 12).get(JAVA_INT, 0),
                    (MemorySegment) arguments[2], (MemorySegment) arguments[3]));
            return 0;
        });
        SimLinker.define("AudioObjectRemovePropertyListener", arguments -> {
            var selector = view(arguments[1], 12).get(JAVA_INT, 0);
            LISTENERS.removeIf(listener -> listener.object == (int) arguments[0] && listener.selector == selector
                                           && listener.client.address() == ((MemorySegment) arguments[3]).address());
            return 0;
        });
        SimLinker.define("AudioHardwareCreateProcessTap", arguments -> {
            var description = (Description) OBJECTS.get(((MemorySegment) arguments[0]).address());
            if (device(description.deviceUid) == null) {
                return BAD_OBJECT;
            }
            var tap = new Tap(description);
            tapsCreated++;
            TAPS.put(tap.object, tap);
            view(arguments[1], 4).set(JAVA_INT, 0, tap.object);
            return 0;
        });
        SimLinker.define("AudioHardwareDestroyProcessTap", arguments -> TAPS.remove((int) arguments[0]) == null ? BAD_OBJECT : 0);
        SimLinker.define("AudioHardwareCreateAggregateDevice", arguments -> {
            @SuppressWarnings("unchecked")
            var description = (Map<String, Object>) OBJECTS.get(((MemorySegment) arguments[0]).address());
            @SuppressWarnings("unchecked")
            var entry = (Map<String, Object>) ((List<Object>) description.get("taps")).getFirst();
            var tap = TAPS.values().stream().filter(found -> found.uid.equals(entry.get("uid"))).findFirst().orElseThrow();
            var aggregate = new Aggregate((String) description.get("uid"), tap);
            AGGREGATES.put(aggregate.object, aggregate);
            view(arguments[1], 4).set(JAVA_INT, 0, aggregate.object);
            return 0;
        });
        SimLinker.define("AudioHardwareDestroyAggregateDevice", arguments -> {
            var aggregate = AGGREGATES.remove((int) arguments[0]);
            aggregate.running = false;
            return 0;
        });
        SimLinker.define("AudioDeviceCreateIOProcID", arguments -> {
            var aggregate = AGGREGATES.get((int) arguments[0]);
            aggregate.callback = (MemorySegment) arguments[1];
            aggregate.client = (MemorySegment) arguments[2];
            view(arguments[3], 8).set(ADDRESS, 0, aggregate.callback);
            return 0;
        });
        SimLinker.define("AudioDeviceDestroyIOProcID", _ -> 0);
        SimLinker.define("AudioDeviceStart", arguments -> {
            var aggregate = AGGREGATES.get((int) arguments[0]);
            aggregate.running = true;
            cycle(aggregate);
            return 0;
        });
        SimLinker.define("AudioDeviceStop", arguments -> {
            AGGREGATES.get((int) arguments[0]).running = false;
            return 0;
        });
        SimLinker.define("TCCAccessPreflight", _ -> permission);
        SimLinker.define("mach_absolute_time", _ -> VirtualTime.nanoTime());
        SimLinker.define("mach_timebase_info", arguments -> {
            view(arguments[0], 8).copyFrom(ints(1, 1));
            return 0;
        });
    }

    /** Runs the I/O callback of an aggregate once every buffer. */
    private static void cycle(Aggregate aggregate) {
        var frames = aggregate.bufferFrames;
        var clock = device(aggregate.tap.description.deviceUid);
        if (clock == null) {
            return;
        }
        var end = next(clock, aggregate.position, frames);
        VirtualTime.at(timeOf(clock, end), () -> {
            if (!aggregate.running) {
                return;
            }
            aggregate.position = end;
            var device = device(aggregate.tap.description.deviceUid);
            if (device != null && running(device) && !tapsStalled && permission == 0) {
                try (var arena = Arena.ofConfined()) {
                    var samples = arena.allocate(JAVA_FLOAT, 2L * frames);
                    // a tap keeps the format it was made with, and delivers silence once the device runs in another
                    var audible = device.rate == aggregate.tap.rate;
                    for (var i = 0; i < frames && audible; i++) {
                        var value = tapped(aggregate.tap.description, device, end - frames + i, i, frames);
                        samples.setAtIndex(JAVA_FLOAT, 2L * i, value);
                        // the second channel is told from the first by its sign and its level
                        samples.setAtIndex(JAVA_FLOAT, 2L * i + 1, -value / 2);
                    }
                    SimLinker.call(aggregate.callback, aggregate.object, MemorySegment.NULL,
                            bufferList(arena, samples, 2, frames),
                            time(arena, end - frames, VirtualTime.nanoTime() - frames * 1_000_000_000L / device.rate),
                            MemorySegment.NULL, MemorySegment.NULL, aggregate.client);
                }
            }
            cycle(aggregate);
        });
    }

    private static float tapped(Description description, Device device, long frame, int index, int frames) {
        var sum = 0f;
        for (var app : APPS) {
            if (app.playing && playsTo(app) == device && description.include == description.processes.contains(app.object)
                && index < frames - app.cutShort) {
                sum += app.sample(frame);
            }
        }
        if (description.include == description.processes.contains(SELF.object)) {
            for (var unit : UNITS.values()) {
                if (unit.output() == device.object && !unit.voice && index < frames - unit.cutShort) {
                    sum += unit.played.getOrDefault(frame, 0f);
                }
            }
        }
        return sum;
    }

    private static MemorySegment bufferList(Arena arena, MemorySegment samples, int channels, int frames) {
        var list = arena.allocate(24, 8);
        list.set(JAVA_INT, 0, 1);
        list.set(JAVA_INT, 8, channels);
        list.set(JAVA_INT, 12, frames * channels * 4);
        list.set(ADDRESS, 16, samples);
        return list;
    }

    private static MemorySegment time(Arena arena, double sampleTime, long hostNanos) {
        var time = arena.allocate(64, 8);
        time.set(JAVA_DOUBLE, 0, sampleTime);
        time.set(JAVA_LONG, 8, hostNanos);
        // the sample time and the host time are valid
        time.set(JAVA_INT, 56, 3);
        return time;
    }

    private static Unit unit(Object pointer) {
        return UNITS.get(((MemorySegment) pointer).address());
    }

    private static void defineUnits() {
        SimLinker.define("AudioComponentFindNext", arguments -> object(view(arguments[1], 20).get(JAVA_INT, 4)));
        SimLinker.define("AudioComponentInstanceNew", arguments -> {
            var unit = new Unit(OBJECTS.get(((MemorySegment) arguments[0]).address()).equals(code("vpio")));
            var address = MEMORY.allocate(8);
            UNITS.put(address.address(), unit);
            view(arguments[1], 8).set(ADDRESS, 0, address);
            return 0;
        });
        SimLinker.define("AudioComponentInstanceDispose", arguments -> {
            UNITS.remove(((MemorySegment) arguments[0]).address()).running = false;
            return 0;
        });
        SimLinker.define("AudioUnitInitialize", _ -> 0);
        SimLinker.define("AudioUnitUninitialize", _ -> 0);
        SimLinker.define("AudioUnitSetProperty", arguments -> {
            var unit = unit(arguments[0]);
            var element = (int) arguments[3];
            var value = view(arguments[4], (int) arguments[5]);
            switch ((int) arguments[1]) {
                // the current device: element 0 plays, element 1 records, and one device serves an input alone
                case 2000 -> unit.devices.put(element, value.get(JAVA_INT, 0));
                case 8 -> {
                    unit.rate = (int) value.get(JAVA_DOUBLE, 0);
                    unit.channels = value.get(JAVA_INT, 28);
                }
                case 23, 2005 -> unit.callbacks.put((int) arguments[1], value);
                case 2003 -> {
                    // which elements run follows from the callbacks
                }
                default -> throw new UnsupportedOperationException("unit property " + arguments[1]);
            }
            return 0;
        });
        SimLinker.define("AudioUnitGetProperty", arguments -> {
            var value = view(arguments[4], 4);
            switch ((int) arguments[1]) {
                case 14 -> value.set(JAVA_INT, 0, 4_096);
                case 2100 -> {
                    if (bypass < 0) {
                        return NOT_FOUND;
                    }
                    value.set(JAVA_INT, 0, bypass);
                }
                default -> throw new UnsupportedOperationException("unit property " + arguments[1]);
            }
            return 0;
        });
        SimLinker.define("AudioOutputUnitStart", arguments -> {
            var unit = unit(arguments[0]);
            unit.running = true;
            unit.starts++;
            unit.cutShort = 0;
            cycle(unit, unit.starts);
            return 0;
        });
        SimLinker.define("AudioOutputUnitStop", arguments -> {
            var unit = unit(arguments[0]);
            unit.running = false;
            return 0;
        });
        SimLinker.define("AudioUnitRender", arguments -> {
            var unit = unit(arguments[0]);
            var device = device(input(unit));
            var frames = (int) arguments[4];
            var data = view(arguments[5], 24).get(ADDRESS, 16).reinterpret(4L * frames * unit.channels);
            var end = unit.recorded;
            for (var i = 0; i < frames; i++) {
                for (var channel = 0; channel < unit.channels; channel++) {
                    var value = device.input(end - frames + i);
                    data.setAtIndex(JAVA_FLOAT, (long) i * unit.channels + channel, channel == 0 ? value : -value / 2);
                }
            }
            return 0;
        });
    }

    private static int input(Unit unit) {
        return unit.voice ? unit.devices.getOrDefault(1, 0) : unit.output();
    }

    private static void cycle(Unit unit, int start) {
        var recording = unit.callbacks.containsKey(2005);
        var device = device(recording ? input(unit) : unit.output());
        if (device == null) {
            return;
        }
        var frames = device.bufferFrames;
        var at = next(device, unit.position, frames);
        VirtualTime.at(timeOf(device, at), () -> {
            if (!unit.running || unit.starts != start || !device.alive) {
                return;
            }
            unit.position = at;
            if (unit.skip > 0) {
                unit.skipped += unit.skip;
                unit.skip = 0;
            }
            try (var arena = Arena.ofConfined()) {
                var flags = arena.allocate(JAVA_INT);
                if (recording) {
                    unit.recorded = at;
                    var callback = unit.callbacks.get(2005);
                    SimLinker.call(callback.get(ADDRESS, 0), callback.get(ADDRESS, 8), flags, time(arena, at - frames,
                            VirtualTime.nanoTime() - frames * 1_000_000_000L / device.rate), 1, frames, MemorySegment.NULL);
                } else {
                    var samples = arena.allocate(JAVA_FLOAT, (long) frames * unit.channels);
                    var callback = unit.callbacks.get(23);
                    SimLinker.call(callback.get(ADDRESS, 0), callback.get(ADDRESS, 8), flags,
                            time(arena, at + unit.skipped, VirtualTime.nanoTime()), 0, frames,
                            bufferList(arena, samples, unit.channels, frames));
                    for (var i = 0; i < frames; i++) {
                        unit.played.put(at + i, samples.getAtIndex(JAVA_FLOAT, (long) i * unit.channels));
                    }
                }
            }
            cycle(unit, start);
        });
    }

    /** Returns the address of an object, one for each. */
    private static MemorySegment object(Object value) {
        var address = MEMORY.allocate(8);
        OBJECTS.put(address.address(), value);
        return address;
    }

    private static MemorySegment named(String kind, Object pointer) {
        var name = ((MemorySegment) pointer).reinterpret(Long.MAX_VALUE).getString(0, StandardCharsets.UTF_8);
        return NAMES.computeIfAbsent(kind + name, _ -> object(name));
    }

    private static void defineObjects() {
        SimLinker.define("objc_getClass", arguments -> named("class ", arguments[0]));
        SimLinker.define("sel_registerName", arguments -> named("selector ", arguments[0]));
        SimLinker.define("objc_autoreleasePoolPush", _ -> object("pool"));
        SimLinker.define("objc_autoreleasePoolPop", _ -> null);
        SimLinker.define("objc_msgSend", arguments -> send(OBJECTS.get(((MemorySegment) arguments[0]).address()),
                (MemorySegment) arguments[0], (String) OBJECTS.get(((MemorySegment) arguments[1]).address()), arguments));
        SimLinker.define("CFRelease", _ -> null);
        SimLinker.define("CFStringCreateWithCharacters", arguments -> {
            var length = (int) (long) arguments[2];
            return object(new String(view(arguments[1], 2L * length).toArray(JAVA_CHAR)));
        });
        SimLinker.define("CFStringGetLength", arguments -> (long) ((String) OBJECTS.get(((MemorySegment) arguments[0]).address())).length());
        SimLinker.define("CFStringGetCharacters", arguments -> {
            var text = ((String) OBJECTS.get(((MemorySegment) arguments[0]).address())).toCharArray();
            MemorySegment.copy(text, 0, view(arguments[2], 2L * text.length), JAVA_CHAR, 0, text.length);
            return null;
        });
    }

    @SuppressWarnings("unchecked")
    private static Object send(Object receiver, MemorySegment self, String selector, Object[] arguments) {
        return switch (selector) {
            case "alloc" -> object(receiver.equals("CATapDescription") ? new Description() : receiver);
            case "retain" -> self;
            case "release", "setName:", "setPrivate:", "setUUID:" -> null;
            case "respondsToSelector:" -> (byte) 1;
            case "initWithUUIDString:" -> self;
            case "array" -> object(new ArrayList<>());
            case "dictionary" -> object(new LinkedHashMap<String, Object>());
            case "arrayWithObject:" -> object(new ArrayList<>(List.of(value(arguments[2]))));
            case "numberWithUnsignedInt:", "numberWithBool:" -> object(arguments[2]);
            case "addObject:" -> {
                ((List<Object>) receiver).add(value(arguments[2]));
                yield null;
            }
            case "setObject:forKey:" -> {
                ((Map<String, Object>) receiver).put((String) value(arguments[3]), value(arguments[2]));
                yield null;
            }
            case "initWithProcesses:andDeviceUID:withStream:", "initExcludingProcesses:andDeviceUID:withStream:" -> {
                var description = (Description) receiver;
                description.include = selector.startsWith("initWithProcesses");
                description.processes = ((List<Object>) value(arguments[2])).stream().map(Integer.class::cast).toList();
                description.deviceUid = (String) value(arguments[3]);
                yield self;
            }
            default -> throw new UnsupportedOperationException("[" + receiver + " " + selector + "] "
                                                               + Arrays.toString(arguments));
        };
    }

    private static Object value(Object pointer) {
        return OBJECTS.get(((MemorySegment) pointer).address());
    }
}

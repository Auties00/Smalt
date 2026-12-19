package com.github.auties00.smalt.capture.internal.macos;

import java.time.Duration;
import com.github.auties00.smalt.internal.task.Uninterruptible;
import com.github.auties00.smalt.capture.audio.AudioCaptureSession;
import com.github.auties00.smalt.capture.audio.AudioDevice;
import com.github.auties00.smalt.capture.audio.AudioShareMode;
import com.github.auties00.smalt.capture.audio.AudioStreamOptions;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.Native;
import com.github.auties00.smalt.capture.internal.audio.DeviceEngine;
import com.github.auties00.smalt.capture.internal.audio.RateConverter;
import com.github.auties00.smalt.capture.internal.audio.RingCaptureSession;
import com.github.auties00.smalt.capture.internal.audio.StreamPlan;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/**
 * Captures what an output device plays through a CoreAudio process tap, present from macOS 14.2.
 *
 * <p>The stream creates a private tap of every process's audio on the device's first output stream
 * (a device loopback), or of the audio of some processes only, or of every process but those (a
 * process loopback), and a private aggregate device holding only that tap, whose input is the
 * tapped audio, and reads the aggregate with an {@code AudioDeviceIOProc} on CoreAudio's real-time
 * I/O thread. Both objects
 * exist only inside this process and for the life of the session; the operating system destroys them
 * if the process dies. The tap leaves the audio audible. The tap's clock is the device's, so the
 * callback runs only while some client keeps the device running, and delivers silence while that
 * client plays nothing.
 *
 * <p>The tap's rate and channel count are the device's. A session asking for others converts them
 * itself, the channels with {@link TapFrames} and the rate with a {@link RateConverter}. The session
 * keeps the rate it opened at when the device's changes, by converting from then on. Captured
 * audio is stamped with the host time of the input buffer, less the aggregate's latency and safety
 * offset and the converter's look-ahead.
 *
 * <p>The user grants tapping under System Audio Recording (the {@code kTCCServiceAudioCapture}
 * service), which the operating system asks for when the aggregate first starts; an application
 * bundle declares {@code NSAudioCaptureUsageDescription}. No callback runs until the user answers,
 * and until then the operating system also holds the creation and the teardown of these objects for a
 * time it bounds, so opening waits and {@link #stop()} waits only a bounded time of its own for a
 * stream that has not had a callback.
 */
@SuppressWarnings("restricted")
final class CoreAudioTap implements DeviceEngine {
    /**
     * The registry resolving callback keys to streams.
     */
    private static final CallbackRegistry REGISTRY = new CallbackRegistry();

    /**
     * The upcall stub of the I/O callback.
     */
    private static final MemorySegment IO_PROC = stub("onIo", MethodType.methodType(int.class, int.class,
            MemorySegment.class, MemorySegment.class, MemorySegment.class, MemorySegment.class, MemorySegment.class, MemorySegment.class),
            CoreAudio.IO_PROC);

    /**
     * The upcall stub of the device-alive listener.
     */
    private static final MemorySegment ALIVE_LISTENER = stub("onAliveChanged", MethodType.methodType(int.class,
            int.class, int.class, MemorySegment.class, MemorySegment.class), CoreAudio.PROPERTY_LISTENER);

    /**
     * The upcall stub of the rate listener.
     */
    private static final MemorySegment RATE_LISTENER = stub("onRateChanged", MethodType.methodType(int.class,
            int.class, int.class, MemorySegment.class, MemorySegment.class), CoreAudio.PROPERTY_LISTENER);

    /**
     * The prefix of the names and identifiers of the objects a stream creates.
     */
    static final String NAME_PREFIX = "com.github.auties00.smalt.capture.tap.";

    /**
     * The offset of {@code mFlags} in {@code AudioTimeStamp}.
     */
    private static final long TIMESTAMP_FLAGS = 56;

    /**
     * {@code kAudioTimeStampHostTimeValid}.
     */
    private static final int HOST_TIME_VALID = 2;

    /**
     * The offset of {@code mFormatFlags} in {@code AudioStreamBasicDescription}.
     */
    private static final long ASBD_FORMAT_FLAGS = 12;

    /**
     * The offset of {@code mFormatID} in {@code AudioStreamBasicDescription}.
     */
    private static final long ASBD_FORMAT_ID = 8;

    /**
     * The offset of {@code mChannelsPerFrame} in {@code AudioStreamBasicDescription}.
     */
    private static final long ASBD_CHANNELS = 28;

    /**
     * The offset of {@code mBitsPerChannel} in {@code AudioStreamBasicDescription}.
     */
    private static final long ASBD_BITS = 32;

    /**
     * {@code kAudioFormatFlagIsFloat}.
     */
    private static final int FLAG_FLOAT = 0x1;

    /**
     * The longest wait of {@link #stop()} for the teardown of a stream that has not had a callback, in
     * milliseconds. A running or idle device tears down in far less; a stream waiting for the user's
     * answer takes until the operating system gives up the request.
     */
    private static final int TEARDOWN_WAIT_MILLIS = 2_000;

    /**
     * How the aggregate is clocked, from the internal property {@code smalt.capture.tap.aggregate}, which
     * only the tap soak (.github/workflows/tap-soak.yml) sets: {@code plain}, the tap alone;
     * {@code clock}, the tapped device as the aggregate's clock; {@code main}, the tapped device as its
     * main and only sub-device, as Apple's sample and AudioCap set it up.
     */
    private static final String AGGREGATE = System.getProperty("smalt.capture.tap.aggregate", "plain");

    /**
     * Whether the aggregate compensates the tap's drift; the internal property {@code smalt.capture.tap.drift},
     * which only the tap soak sets to {@code false}.
     */
    private static final boolean DRIFT = !"false".equals(System.getProperty("smalt.capture.tap.drift"));

    /**
     * The extra input latency of the tap in the aggregate, in frames; the internal property
     * {@code smalt.capture.tap.latency}, which only the tap soak sets.
     */
    private static final int EXTRA_LATENCY = Integer.getInteger("smalt.capture.tap.latency", 0);

    /**
     * How a stream recovers once its tap reads ahead of the tap's writer; the internal property
     * {@code smalt.capture.tap.recover}, which only the tap soak sets: {@code io}, the aggregate's I/O stopped and
     * started again; {@code rebuild}, the tap and the aggregate built again; {@code none}, not at all.
     */
    private static final String RECOVER = System.getProperty("smalt.capture.tap.recover", "none");

    /**
     * The blocks in a row that end in zeros after sound before a stream recovers.
     */
    private static final int ZERO_TAIL_BLOCKS = 3;

    /**
     * The zero frames that end a block after sound for it to count among {@link #ZERO_TAIL_BLOCKS}; a single zero
     * is a sample of the stream's own.
     */
    private static final int MIN_ZERO_TAIL = 2;

    /**
     * Whether the I/O callbacks of each stream are recorded for {@link #trace(AudioCaptureSession)}; the
     * internal property {@code smalt.capture.tap.trace}, which only the tests set.
     */
    private static final boolean TRACE = Boolean.getBoolean("smalt.capture.tap.trace");

    /**
     * The callbacks a trace records, from the first: five seconds at the shortest period.
     */
    private static final int TRACE_CALLBACKS = 2_048;

    /**
     * The longs a trace records of a callback: its time, the input's sample time, frames and buffers,
     * and its peak.
     */
    private static final int TRACE_STRIDE = 4;

    /**
     * {@code kAudioTimeStampSampleTimeValid}.
     */
    private static final int SAMPLE_TIME_VALID = 1;

    /**
     * {@code kAudioFormatFlagIsNonInterleaved}.
     */
    private static final int FLAG_NON_INTERLEAVED = 0x20;

    /**
     * The traced streams by session, while they run.
     */
    private static final Map<AudioCaptureSession, CoreAudioTap> TRACED = new ConcurrentHashMap<>();

    /**
     * The device of the session: the tapped device, or the description of a process loopback.
     */
    private final AudioDevice device;

    /**
     * The tapped device's audio object.
     */
    private final int object;

    /**
     * The tapped device's UID.
     */
    private final String uid;

    /**
     * The process objects a process loopback records or leaves out; empty for a device loopback.
     */
    private final int[] processes;

    /**
     * Whether the tap records {@link #processes} only, rather than every process but them.
     */
    private final boolean include;

    /**
     * The memory of the property address and the I/O callback's identifier.
     */
    private final Arena arena = Arena.ofShared();

    /**
     * Whether {@link #stop()} was called.
     */
    private final AtomicBoolean stopped = new AtomicBoolean();

    /**
     * The callback key of this stream.
     */
    private final long key;

    /**
     * Whether the I/O callback has run.
     */
    private volatile boolean called;

    /**
     * The tap's audio object, or {@code 0}.
     */
    private int tap;

    /**
     * The aggregate device's audio object, or {@code 0}.
     */
    private int aggregate;

    /**
     * The I/O callback's identifier.
     */
    private MemorySegment ioProc = MemorySegment.NULL;

    /**
     * The address of the device-alive property, while the listener is registered.
     */
    private MemorySegment aliveAddress = MemorySegment.NULL;

    /**
     * The session; set before the I/O callback starts.
     */
    private RingCaptureSession session;

    /**
     * The channel conversion of the I/O thread.
     */
    private TapFrames frames;

    /**
     * The address of the nominal rate property, while its listeners are registered.
     */
    private MemorySegment rateAddress = MemorySegment.NULL;

    /**
     * The geometry of the session.
     */
    private StreamPlan plan;

    /**
     * What the I/O thread needs of the aggregate's current rate; replaced as a whole by the rate
     * listener, so the I/O thread allocates nothing when the rate changes.
     */
    private volatile Clock clock;

    /**
     * The trace of the I/O callbacks, or {@code null} when not traced; written by the I/O thread.
     */
    private final long[] trace = TRACE ? new long[TRACE_CALLBACKS * TRACE_STRIDE] : null;

    /**
     * The callbacks {@link #trace} holds, published after their entries.
     */
    private volatile int traced;

    /**
     * When {@link #start(AudioStreamOptions)} began and when the aggregate started, from {@link System#nanoTime()}.
     */
    private long openedNanos, startedNanos;

    /**
     * The aggregate's input buffers before the tap's.
     */
    private int leading;

    /**
     * The sample time the next block should have, or {@code -1} after a start; I/O thread only.
     */
    private long nextSampleTime = -1;

    /**
     * The callbacks since the aggregate's I/O last started, whose first may jump by a period; I/O thread only.
     */
    private int startedCallbacks;

    /**
     * The blocks in a row that ended in zeros after sound; I/O thread only.
     */
    private int zeroTailBlocks;

    /**
     * Whether a recovery was asked for and has not ended.
     */
    private final AtomicBoolean recovering = new AtomicBoolean();

    /**
     * The recoveries of this stream so far.
     */
    private volatile int recoveries;

    /**
     * What a block of tapped audio depends on at one rate of the aggregate.
     *
     * @param rate the aggregate's rate in hertz
     * @param converter the conversion to the session's rate, which only the I/O thread runs
     * @param latencyNanos the aggregate's latency plus its safety offset, in nanoseconds
     */
    private record Clock(int rate, RateConverter converter, long latencyNanos) {
    }

    /**
     * Creates a stream.
     *
     * @param device the device of the session
     * @param object the tapped device's audio object
     * @param uid the tapped device's UID
     * @param processes the process objects recorded or left out
     * @param include whether only {@code processes} are recorded, rather than every process but them
     */
    private CoreAudioTap(AudioDevice device, int object, String uid, int[] processes, boolean include) {
        this.device = device;
        this.object = object;
        this.uid = uid;
        this.processes = processes;
        this.include = include;
        this.key = REGISTRY.register(this);
    }

    /**
     * Opens the loopback of an output device.
     *
     * @param device the output device
     * @param options the stream options
     * @return the session
     * @throws CaptureException if no device has the UID or the tap cannot be created
     * @throws CaptureException.Unsupported if the options ask for the exclusive mode
     */
    static AudioCaptureSession open(AudioDevice.Output device, AudioStreamOptions options)
            throws CaptureException {
        if (options.shareMode() != AudioShareMode.SHARED) {
            throw new CaptureException.Unsupported("exclusive loopback", "a loopback capture shares its device; use AudioShareMode.SHARED");
        }
        var object = CoreAudioDevices.resolve(device.id());
        if (object == 0) {
            throw new CaptureException.DeviceUnavailable("cannot open the audio device " + device.name() + ": no such device");
        }
        return start(new CoreAudioTap(device, object, device.id(), new int[0], false), options);
    }

    /**
     * Opens a process loopback on the default output.
     *
     * @param device the description of the loopback, the session's device
     * @param output the default output, whose first stream is tapped
     * @param processes the process objects of the target's tree
     * @param include whether the tree is recorded, rather than every process but the tree
     * @param options the stream options, in the shared mode
     * @return the session
     * @throws CaptureException if the default output is gone or the tap cannot be created
     */
    static AudioCaptureSession openProcesses(AudioDevice.Output device, AudioDevice.Output output, int[] processes,
                                             boolean include, AudioStreamOptions options)
            throws CaptureException {
        var object = CoreAudioDevices.resolve(output.id());
        if (object == 0) {
            throw new CaptureException.DeviceUnavailable("cannot open the audio device " + output.name() + ": no such device");
        }
        return start(new CoreAudioTap(device, object, output.id(), processes, include), options);
    }

    /**
     * Starts a stream, stopping it again if that fails.
     *
     * @param stream the tap stream to start
     * @param options the stream options
     * @return its session
     */
    private static AudioCaptureSession start(CoreAudioTap stream, AudioStreamOptions options)
            throws CaptureException {
        try {
            stream.start(options);
        } catch (Throwable failure) {
            stream.stop();
            throw failure;
        }
        return stream.session;
    }

    /**
     * Creates the tap and the aggregate and starts the I/O callback.
     *
     * @param options the stream options
     */
    private void start(AudioStreamOptions options) throws CaptureException {
        openedNanos = System.nanoTime();
        var name = NAME_PREFIX + UUID.randomUUID();
        var pool = ObjC.pushPool();
        try {
            createTap(name);
            createAggregate(name);
        } finally {
            ObjC.popPool(pool);
        }
        var format = arena.allocate(CoreAudio.ASBD_SIZE, 8);
        var read = CoreAudio.property(tap, CoreAudio.address(arena, CoreAudio.TAP_FORMAT, CoreAudio.SCOPE_GLOBAL), format, arena);
        if (read != CoreAudio.ASBD_SIZE) {
            throw new CaptureException.DeviceFailure("AudioObjectGetPropertyData(TapFormat)",
                    "cannot read the format of the tap of the audio device " + device.name());
        }
        if (format.get(JAVA_INT, ASBD_FORMAT_ID) != CoreAudio.FORMAT_LINEAR_PCM
            || (format.get(JAVA_INT, ASBD_FORMAT_FLAGS) & FLAG_FLOAT) == 0
            || format.get(JAVA_INT, ASBD_BITS) != 32) {
            throw new CaptureException.Unsupported("loopback capture", "the tap of the audio device " + device.name() + " does not deliver 32-bit floats");
        }
        var tapRate = (int) Math.round(format.get(JAVA_DOUBLE, 0));
        var rate = (int) Math.round(CoreAudio.doubleProperty(aggregate, CoreAudio.NOMINAL_SAMPLE_RATE, CoreAudio.SCOPE_GLOBAL, tapRate));
        var tapChannels = Math.max(1, format.get(JAVA_INT, ASBD_CHANNELS));
        plan = StreamPlan.resolve(options, rate, tapChannels);
        var periodFrames = (int) Math.max(1, (long) plan.periodFrames() * rate / plan.sampleRate());
        CoreAudio.setIntProperty(aggregate, CoreAudio.BUFFER_FRAME_SIZE, CoreAudio.SCOPE_GLOBAL, periodFrames);
        leading = leadingBuffers((format.get(JAVA_INT, ASBD_FORMAT_FLAGS) & FLAG_NON_INTERLEAVED) != 0 ? tapChannels : 1);
        frames = new TapFrames(tapChannels, plan.channels(), leading);
        var current = clockAt(rate);
        clock = current;
        var granted = CoreAudio.intProperty(aggregate, CoreAudio.BUFFER_FRAME_SIZE, CoreAudio.SCOPE_GLOBAL, periodFrames);
        var captureSession = new RingCaptureSession(device, plan);
        captureSession.attach(this, granted * 1_000_000_000L / Math.max(1, rate) + current.latencyNanos());
        session = captureSession;
        if (TRACE) {
            TRACED.put(captureSession, this);
        }
        var address = CoreAudio.address(arena, CoreAudio.DEVICE_IS_ALIVE, CoreAudio.SCOPE_GLOBAL);
        if (CoreAudio.addListener(object, address, ALIVE_LISTENER, MemorySegment.ofAddress(key)) == 0) {
            aliveAddress = address;
        }
        var nominal = CoreAudio.address(arena, CoreAudio.NOMINAL_SAMPLE_RATE, CoreAudio.SCOPE_GLOBAL);
        if (CoreAudio.addListener(aggregate, nominal, RATE_LISTENER, MemorySegment.ofAddress(key)) == 0) {
            rateAddress = nominal;
        }
        var slot = arena.allocate(ADDRESS);
        CoreAudio.check(CoreAudio.createIoProc(aggregate, IO_PROC, MemorySegment.ofAddress(key), slot), "AudioDeviceCreateIOProcID");
        ioProc = slot.get(ADDRESS, 0);
        CoreAudio.check(CoreAudio.startDevice(aggregate, ioProc), "AudioDeviceStart");
        startedNanos = System.nanoTime();
    }

    /**
     * Returns the aggregate's input buffers before the tap's: those of a sub-device, which come first.
     *
     * @param tapBuffers the buffers of the tap
     * @return the count, {@code 0} for an aggregate of the tap alone
     */
    private int leadingBuffers(int tapBuffers) {
        var address = CoreAudio.address(arena, CoreAudio.STREAM_CONFIGURATION, CoreAudio.SCOPE_INPUT);
        var size = CoreAudio.propertySize(aggregate, address, arena);
        if (size < 4) {
            return 0;
        }
        var list = arena.allocate(size, 8);
        if (CoreAudio.property(aggregate, address, list, arena) < 4) {
            return 0;
        }
        return Math.max(0, list.get(JAVA_INT, 0) - tapBuffers);
    }

    /**
     * Builds the state of the I/O thread at a rate of the aggregate.
     *
     * @param rate the aggregate's rate in hertz
     * @return the state
     */
    private Clock clockAt(int rate) {
        var latency = Math.max(0, CoreAudio.intProperty(aggregate, CoreAudio.LATENCY, CoreAudio.SCOPE_INPUT, 0))
                      + Math.max(0, CoreAudio.intProperty(aggregate, CoreAudio.SAFETY_OFFSET, CoreAudio.SCOPE_INPUT, 0));
        return new Clock(rate, new RateConverter(rate, plan.sampleRate(), plan.channels()), latency * 1_000_000_000L / Math.max(1, rate));
    }

    /**
     * Follows a change of the aggregate's rate, which follows the tapped device's.
     */
    private void rateChanged() {
        var rate = (int) Math.round(CoreAudio.doubleProperty(aggregate, CoreAudio.NOMINAL_SAMPLE_RATE, CoreAudio.SCOPE_GLOBAL, 0));
        if (rate > 0 && rate != clock.rate()) {
            clock = clockAt(rate);
        }
    }

    /**
     * Creates the private tap of the device's first output stream: of every process's audio, of the
     * audio of {@link #processes} ({@code initWithProcesses:andDeviceUID:withStream:}), or of every
     * process's but theirs ({@code initExcludingProcesses:andDeviceUID:withStream:}).
     *
     * @param name the tap's name
     */
    private void createTap(String name) throws CaptureException {
        var deviceUid = CoreFoundation.createString(uid);
        var label = CoreFoundation.createString(name);
        var description = MemorySegment.NULL;
        try {
            // TODO: tap every output stream of a device that has several and mix them; the runners' devices have one
            var list = ObjC.id(ObjC.objcClass("NSMutableArray"), ObjC.selector("array"));
            for (var process : processes) {
                var number = ObjC.idWithInt(ObjC.objcClass("NSNumber"), ObjC.selector("numberWithUnsignedInt:"), process);
                ObjC.call(list, ObjC.selector("addObject:"), number);
            }
            var initializer = include ? "initWithProcesses:andDeviceUID:withStream:" : "initExcludingProcesses:andDeviceUID:withStream:";
            description = ObjC.idWithLong(ObjC.id(ObjC.objcClass("CATapDescription"), ObjC.ALLOC),
                    ObjC.selector(initializer), list, deviceUid, 0L);
            if (ObjC.isNull(description)) {
                throw new CaptureException.DeviceFailure(initializer, "cannot describe a tap of the audio device " + device.name());
            }
            ObjC.call(description, ObjC.selector("setName:"), label);
            var setPrivate = ObjC.selector("setPrivate:");
            if (ObjC.bool(description, ObjC.selector("respondsToSelector:"), setPrivate)) {
                ObjC.callWithBool(description, setPrivate, true);
            }
            var slot = arena.allocate(JAVA_INT);
            CoreAudio.check(CoreAudio.createProcessTap(description, slot), "AudioHardwareCreateProcessTap");
            tap = slot.get(JAVA_INT, 0);
        } finally {
            ObjC.release(description);
            CoreFoundation.release(label);
            CoreFoundation.release(deviceUid);
        }
    }

    /**
     * Creates the private aggregate device holding the tap.
     *
     * @param name the device's name and identifier
     */
    private void createAggregate(String name) throws CaptureException {
        var tapUid = CoreAudio.stringProperty(tap, CoreAudio.TAP_UID);
        if (tapUid == null) {
            throw new CaptureException.DeviceFailure("AudioObjectGetPropertyData(TapUID)",
                    "cannot read the identifier of the tap of the audio device " + device.name());
        }
        var yes = ObjC.idWithInt(ObjC.objcClass("NSNumber"), ObjC.selector("numberWithBool:"), 1);
        var subTap = dictionary();
        put(subTap, "uid", tapUid);
        put(subTap, "drift", DRIFT ? yes : ObjC.idWithInt(ObjC.objcClass("NSNumber"), ObjC.selector("numberWithBool:"), 0));
        if (EXTRA_LATENCY > 0) {
            // kAudioSubTapExtraInputLatencyKey
            put(subTap, "latency-in", ObjC.idWithInt(ObjC.objcClass("NSNumber"), ObjC.selector("numberWithInt:"), EXTRA_LATENCY));
        }
        var taps = ObjC.id(ObjC.objcClass("NSArray"), ObjC.selector("arrayWithObject:"), subTap);
        var description = dictionary();
        put(description, "name", name);
        put(description, "uid", name);
        put(description, "private", yes);
        put(description, "tapautostart", yes);
        put(description, "taps", taps);
        switch (AGGREGATE) {
            case "clock" -> put(description, "clock", uid);
            case "main" -> {
                var subDevice = dictionary();
                put(subDevice, "uid", uid);
                put(description, "subdevices", ObjC.id(ObjC.objcClass("NSArray"), ObjC.selector("arrayWithObject:"), subDevice));
                put(description, "master", uid);
                put(description, "stacked", ObjC.idWithInt(ObjC.objcClass("NSNumber"), ObjC.selector("numberWithBool:"), 0));
            }
            default -> {
                // the tap alone
            }
        }
        var slot = arena.allocate(JAVA_INT);
        CoreAudio.check(CoreAudio.createAggregateDevice(description, slot), "AudioHardwareCreateAggregateDevice");
        aggregate = slot.get(JAVA_INT, 0);
    }

    /**
     * Creates an empty mutable dictionary in the current autorelease pool.
     *
     * @return the {@code NSMutableDictionary}
     */
    private static MemorySegment dictionary() {
        return ObjC.id(ObjC.objcClass("NSMutableDictionary"), ObjC.selector("dictionary"));
    }

    /**
     * Sets a string value of a dictionary.
     *
     * @param dictionary the {@code NSMutableDictionary}
     * @param key the name of the entry
     * @param value the entry
     */
    private static void put(MemorySegment dictionary, String key, String value) {
        var string = CoreFoundation.createString(value);
        try {
            put(dictionary, key, string);
        } finally {
            CoreFoundation.release(string);
        }
    }

    /**
     * Sets an object value of a dictionary, which retains it.
     *
     * @param dictionary the {@code NSMutableDictionary}
     * @param key the name of the entry
     * @param value the entry
     */
    private static void put(MemorySegment dictionary, String key, MemorySegment value) {
        var string = CoreFoundation.createString(key);
        try {
            ObjC.call(dictionary, ObjC.selector("setObject:forKey:"), value, string);
        } finally {
            CoreFoundation.release(string);
        }
    }

    @Override
    public void stop() {
        if (!stopped.compareAndSet(false, true)) {
            return;
        }
        REGISTRY.unregister(key);
        if (called || ObjC.isNull(ioProc)) {
            release();
            return;
        }
        var teardown = Thread.ofPlatform().daemon().name("smalt-tap-teardown").start(this::release);
        Uninterruptible.join(teardown, Duration.ofMillis(TEARDOWN_WAIT_MILLIS));
    }

    /**
     * Destroys what the stream created and ends the session; the callbacks no longer find the stream. Holds the
     * stream's lock, so a recovery under way ends first.
     */
    private synchronized void release() {
        if (session != null) {
            TRACED.remove(session);
        }
        if (!ObjC.isNull(aliveAddress)) {
            CoreAudio.removeListener(object, aliveAddress, ALIVE_LISTENER, MemorySegment.ofAddress(key));
            aliveAddress = MemorySegment.NULL;
        }
        if (!ObjC.isNull(rateAddress)) {
            CoreAudio.removeListener(aggregate, rateAddress, RATE_LISTENER, MemorySegment.ofAddress(key));
            rateAddress = MemorySegment.NULL;
        }
        if (!ObjC.isNull(ioProc)) {
            CoreAudio.stopDevice(aggregate, ioProc);
            CoreAudio.destroyIoProc(aggregate, ioProc);
            ioProc = MemorySegment.NULL;
        }
        if (aggregate != 0) {
            CoreAudio.destroyAggregateDevice(aggregate);
            aggregate = 0;
        }
        if (tap != 0) {
            CoreAudio.destroyProcessTap(tap);
            tap = 0;
        }
        if (session != null) {
            session.end();
        }
        arena.close();
    }

    /**
     * Delivers one block of tapped audio; called on the I/O thread.
     *
     * @param data the {@code AudioBufferList} of the input
     * @param time the {@code AudioTimeStamp} of the input
     */
    private void input(MemorySegment data, MemorySegment time) {
        if (!called) {
            called = true;
        }
        var captureSession = session;
        if (captureSession == null || stopped.get()) {
            return;
        }
        var count = frames.convert(data);
        if (trace != null) {
            record(data, time, count);
        }
        if (count == 0) {
            return;
        }
        if (!"none".equals(RECOVER) && misread(time, count)) {
            recover();
        }
        var age = 0L;
        if (time.address() != 0) {
            var stamp = time.reinterpret(CoreAudio.TIMESTAMP_SIZE);
            if ((stamp.get(JAVA_INT, TIMESTAMP_FLAGS) & HOST_TIME_VALID) != 0) {
                age = Math.max(0, CoreAudio.hostNanos() - CoreAudio.hostToNanos(stamp.get(JAVA_LONG, CoreAudio.TIMESTAMP_HOST_TIME)));
            }
        }
        var current = clock;
        var captured = System.nanoTime() - age - current.latencyNanos();
        var converter = current.converter();
        if (converter.identity()) {
            captureSession.deliver(frames.output(), count, captured);
        } else {
            var produced = converter.convert(frames.output(), count);
            captureSession.deliver(converter.output(), produced, converter.outputNanos(captured));
        }
    }

    /**
     * Returns whether the tap reads, or may read, ahead of the tap's writer: the input's sample time jumped
     * (a late callback, after which the aggregate resynchronizes), or {@link #ZERO_TAIL_BLOCKS} blocks in a row
     * ended in zeros after sound (frames the writer had not written when they were read; a stream's own silence
     * does not end block after block). Called on the I/O thread.
     *
     * @param time the {@code AudioTimeStamp} of the input
     * @param count the frames of the block in {@link TapFrames#output()}
     * @return whether the stream should recover
     */
    private boolean misread(MemorySegment time, int count) {
        startedCallbacks++;
        var jumped = false;
        if (time.address() != 0) {
            var stamp = time.reinterpret(CoreAudio.TIMESTAMP_SIZE);
            if ((stamp.get(JAVA_INT, TIMESTAMP_FLAGS) & SAMPLE_TIME_VALID) != 0) {
                var sampleTime = (long) stamp.get(JAVA_DOUBLE, 0);
                jumped = nextSampleTime >= 0 && sampleTime != nextSampleTime && startedCallbacks > 2;
                nextSampleTime = sampleTime + count;
            }
        }
        var samples = frames.output();
        var channels = plan.channels();
        var end = count * channels;
        var last = end;
        while (last > 0 && samples[last - 1] == 0f) {
            last--;
        }
        var tail = last > 0 && last < end ? (end - last) / channels : 0;
        zeroTailBlocks = tail >= MIN_ZERO_TAIL ? zeroTailBlocks + 1 : 0;
        return jumped || zeroTailBlocks >= ZERO_TAIL_BLOCKS;
    }

    /**
     * Restarts the aggregate's I/O, or builds the tap and the aggregate again, on a thread of its own unless a
     * recovery is under way: a start aligns the tap's reader with its writer again. Called on the I/O thread.
     */
    private void recover() {
        if (!recovering.compareAndSet(false, true)) {
            return;
        }
        Thread.ofVirtual().name("smalt-tap-recovery").start(() -> {
            try {
                synchronized (this) {
                    if (stopped.get() || ObjC.isNull(ioProc)) {
                        return;
                    }
                    CoreAudio.stopDevice(aggregate, ioProc);
                    // the I/O thread does not run until the start
                    nextSampleTime = -1;
                    startedCallbacks = 0;
                    zeroTailBlocks = 0;
                    if ("rebuild".equals(RECOVER)) {
                        rebuild();
                    } else {
                        CoreAudio.check(CoreAudio.startDevice(aggregate, ioProc), "AudioDeviceStart");
                    }
                    recoveries++;
                }
            } catch (CaptureException failure) {
                session.fail(failure);
            } finally {
                recovering.set(false);
            }
        });
    }

    /**
     * Destroys the stopped aggregate and the tap and creates and starts them again, with the I/O callback, the
     * period and the rate listener of the first ones. Called under the stream's lock.
     */
    private void rebuild() throws CaptureException {
        var period = CoreAudio.intProperty(aggregate, CoreAudio.BUFFER_FRAME_SIZE, CoreAudio.SCOPE_GLOBAL, plan.periodFrames());
        CoreAudio.destroyIoProc(aggregate, ioProc);
        ioProc = MemorySegment.NULL;
        if (!ObjC.isNull(rateAddress)) {
            CoreAudio.removeListener(aggregate, rateAddress, RATE_LISTENER, MemorySegment.ofAddress(key));
            rateAddress = MemorySegment.NULL;
        }
        CoreAudio.destroyAggregateDevice(aggregate);
        aggregate = 0;
        CoreAudio.destroyProcessTap(tap);
        tap = 0;
        var name = NAME_PREFIX + UUID.randomUUID();
        var pool = ObjC.pushPool();
        try {
            createTap(name);
            createAggregate(name);
        } finally {
            ObjC.popPool(pool);
        }
        CoreAudio.setIntProperty(aggregate, CoreAudio.BUFFER_FRAME_SIZE, CoreAudio.SCOPE_GLOBAL, period);
        rateChanged();
        var nominal = CoreAudio.address(arena, CoreAudio.NOMINAL_SAMPLE_RATE, CoreAudio.SCOPE_GLOBAL);
        if (CoreAudio.addListener(aggregate, nominal, RATE_LISTENER, MemorySegment.ofAddress(key)) == 0) {
            rateAddress = nominal;
        }
        var slot = arena.allocate(ADDRESS);
        CoreAudio.check(CoreAudio.createIoProc(aggregate, IO_PROC, MemorySegment.ofAddress(key), slot), "AudioDeviceCreateIOProcID");
        ioProc = slot.get(ADDRESS, 0);
        CoreAudio.check(CoreAudio.startDevice(aggregate, ioProc), "AudioDeviceStart");
    }

    /**
     * Records a callback in {@link #trace}.
     *
     * @param data the {@code AudioBufferList} of the input
     * @param time the {@code AudioTimeStamp} of the input
     * @param count the frames of the block
     */
    private void record(MemorySegment data, MemorySegment time, int count) {
        var index = traced;
        if (index >= TRACE_CALLBACKS) {
            return;
        }
        var sampleTime = -1L;
        if (time.address() != 0) {
            var stamp = time.reinterpret(CoreAudio.TIMESTAMP_SIZE);
            if ((stamp.get(JAVA_INT, TIMESTAMP_FLAGS) & SAMPLE_TIME_VALID) != 0) {
                sampleTime = (long) stamp.get(JAVA_DOUBLE, 0);
            }
        }
        var buffers = data.address() == 0 ? 0 : data.reinterpret(4).get(JAVA_INT, 0);
        var peak = 0f;
        var samples = frames.output();
        for (var i = 0; i < count * plan.channels(); i++) {
            peak = Math.max(peak, Math.abs(samples[i]));
        }
        var at = index * TRACE_STRIDE;
        trace[at] = System.nanoTime();
        trace[at + 1] = sampleTime;
        trace[at + 2] = (long) buffers << 32 | count;
        trace[at + 3] = Float.floatToRawIntBits(peak);
        traced = index + 1;
    }

    /**
     * Summarizes the I/O callbacks of a traced session so far: when they began after the stream was opened,
     * their periods, their gaps and the jumps of the input's sample time, and when the first block that is not
     * silence arrived, and the first jumps with when they came after the start (the start's {@link System#nanoTime()}
     * lines them up with a log of the JVM's pauses). For the tests only.
     *
     * @param session the traced session, which is running
     * @return the summary, or an empty string for a session not traced
     */
    static String trace(AudioCaptureSession session) {
        var stream = TRACED.get(session);
        if (stream == null) {
            return "";
        }
        var count = stream.traced;
        var trace = stream.trace;
        var opened = stream.openedNanos;
        var started = stream.startedNanos;
        var text = new StringBuilder(String.format(Locale.ROOT, "tap trace (aggregate %s, drift %s, extra latency %d, %d leading buffers): started %.1f ms after the open",
                AGGREGATE, DRIFT, EXTRA_LATENCY, stream.leading, (started - opened) / 1e6));
        if (count == 0) {
            return text.append(", no callback").toString();
        }
        var frames = 0L;
        var sound = -1;
        var soundFrames = 0L;
        var silentAfter = 0;
        var maxGap = 0L;
        var maxGapAt = 0;
        var jumps = 0;
        var firstJump = -1;
        var firstJumpBy = 0L;
        var jumpList = new StringBuilder();
        for (var i = 0; i < count; i++) {
            var at = i * TRACE_STRIDE;
            var blockFrames = (int) trace[at + 2];
            var loud = Float.intBitsToFloat((int) trace[at + 3]) >= 0.001f;
            if (loud && sound < 0) {
                sound = i;
                soundFrames = frames;
            } else if (!loud && sound >= 0) {
                silentAfter++;
            }
            if (i > 0) {
                var gap = trace[at] - trace[at - TRACE_STRIDE];
                if (gap > maxGap) {
                    maxGap = gap;
                    maxGapAt = i;
                }
                var previous = trace[at - TRACE_STRIDE + 1];
                var expected = previous + (int) trace[at - TRACE_STRIDE + 2];
                if (previous >= 0 && trace[at + 1] >= 0 && trace[at + 1] != expected) {
                    jumps++;
                    if (firstJump < 0) {
                        firstJump = i;
                        firstJumpBy = trace[at + 1] - expected;
                    }
                    if (jumps <= 4) {
                        jumpList.append(String.format(Locale.ROOT, "%s%d at %.1f ms by %d after a gap of %.1f ms",
                                jumpList.isEmpty() ? "" : ", ", i, (trace[at] - started) / 1e6, trace[at + 1] - expected, gap / 1e6));
                    }
                }
            }
            frames += blockFrames;
        }
        text.append(String.format(Locale.ROOT, ", first callback %.1f ms after the start, %d callbacks of %d frames in %d buffers",
                (trace[0] - started) / 1e6, count, (int) trace[2], (int) (trace[2] >>> 32)));
        if (sound < 0) {
            text.append(String.format(Locale.ROOT, ", all silent (%d frames)", frames));
        } else {
            text.append(String.format(Locale.ROOT, ", first sound in callback %d, %.1f ms after the start, after %d silent frames, then %d silent callbacks",
                    sound, (trace[sound * TRACE_STRIDE] - started) / 1e6, soundFrames, silentAfter));
        }
        text.append(String.format(Locale.ROOT, ", longest gap %.1f ms before callback %d, %d sample time jumps", maxGap / 1e6, maxGapAt, jumps));
        if (firstJump >= 0) {
            text.append(String.format(Locale.ROOT, ", the first before callback %d by %d frames", firstJump, firstJumpBy));
        }
        if (!jumpList.isEmpty()) {
            text.append(" (callbacks ").append(jumpList).append(')');
        }
        text.append(String.format(Locale.ROOT, ", first sample time %d, started at System.nanoTime %d, %d recoveries (%s)",
                trace[1], started, stream.recoveries, RECOVER));
        return text.toString();
    }

    /**
     * Fails the session after the device disappeared.
     */
    private void lost() {
        session.fail(new CaptureException.DeviceUnavailable("the audio device " + device.name() + " was removed"));
    }

    /**
     * Implements the I/O callback.
     *
     * @param device the aggregate
     * @param now the current time
     * @param input the captured buffers
     * @param inputTime the time of the captured buffers
     * @param output the output buffers, which stay empty
     * @param outputTime the time of the output buffers
     * @param client the stream's key
     * @return {@code noErr}
     */
    private static int onIo(int device, MemorySegment now, MemorySegment input, MemorySegment inputTime, MemorySegment output,
                            MemorySegment outputTime, MemorySegment client) {
        try {
            var stream = REGISTRY.lookup(client.address(), CoreAudioTap.class);
            if (stream != null) {
                stream.input(input, inputTime);
            }
        } catch (Throwable ignored) {
            // an upcall must never throw into CoreAudio's I/O thread
        }
        return 0;
    }

    /**
     * Implements the device-alive listener.
     *
     * @param object the device
     * @param count the number of changed properties
     * @param addresses the changed properties
     * @param client the stream's key
     * @return {@code noErr}
     */
    private static int onAliveChanged(int object, int count, MemorySegment addresses, MemorySegment client) {
        try {
            var stream = REGISTRY.lookup(client.address(), CoreAudioTap.class);
            if (stream != null && CoreAudio.intProperty(object, CoreAudio.DEVICE_IS_ALIVE, CoreAudio.SCOPE_GLOBAL, 1) == 0) {
                stream.lost();
            }
        } catch (Throwable ignored) {
            // an upcall must never throw into CoreAudio
        }
        return 0;
    }

    /**
     * Implements the rate listener.
     *
     * @param object the aggregate
     * @param count the number of changed properties
     * @param addresses the changed properties
     * @param client the stream's key
     * @return {@code noErr}
     */
    private static int onRateChanged(int object, int count, MemorySegment addresses, MemorySegment client) {
        try {
            var stream = REGISTRY.lookup(client.address(), CoreAudioTap.class);
            if (stream != null) {
                stream.rateChanged();
            }
        } catch (Throwable ignored) {
            // an upcall must never throw into CoreAudio
        }
        return 0;
    }

    /**
     * Creates the upcall stub of a static method of this class.
     *
     * @param name the method name
     * @param type the method type
     * @param descriptor the native signature
     * @return the stub, in process-lifetime memory
     */
    private static MemorySegment stub(String name, MethodType type, FunctionDescriptor descriptor) {
        try {
            var handle = MethodHandles.lookup().findStatic(CoreAudioTap.class, name, type);
            return Native.LINKER.upcallStub(handle, descriptor, Arena.global());
        } catch (ReflectiveOperationException exception) {
            throw new IllegalStateException(exception);
        }
    }
}

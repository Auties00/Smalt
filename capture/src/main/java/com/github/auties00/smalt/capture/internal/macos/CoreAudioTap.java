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
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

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
 * offset and the converter's look-ahead. After a late I/O cycle the input's sample time jumps: the
 * frames between are lost, and the next block's stamp, from its own host time, moves on past them.
 *
 * <p>After a late I/O cycle of a client playing to the device, the tap may go on reading that client's audio ahead
 * of what the client wrote, for as long as the client runs: each block then ends in zeros, or is silent, while the
 * device plays the client's audio whole. Starting the tap or its aggregate again does not align them; starting the
 * client does. So a stream that hears this process, while a playback of this process on the device plays sound
 * without a pause, and gets {@link #REALIGN_BLOCKS} blocks ending in zeros or silent within
 * {@link #REALIGN_WINDOW_NANOS}, has that playback start again ({@link CoreAudioStream#realign(int)}); if broken blocks
 * come back, or blocks of sound end in zeros while no playback of this process plays, it rebuilds the tap and the
 * aggregate. The blocks of a restart or a rebuild are lost, as those of a late cycle are.
 *
 * <p>The tap's format is fixed when it is created, so a change of the tapped device's nominal rate rebuilds the tap
 * and the aggregate too, and a stream whose callbacks stop for {@link #STALL_NANOS} while the tapped device runs
 * rebuilds them and fails its session after {@link #STALL_TRIES} rebuilds that brought no callback, so a read never
 * waits for good. Every rebuild runs on the control thread ({@link CoreAudioControl}), never on the I/O thread or a
 * notification thread, which can hang the HAL.
 *
 * <p>A process loopback follows its tree: whenever the system's list of audio clients changes, the control thread
 * reads the tree's process objects again and, when they differ, sets them on the live tap
 * ({@code kAudioTapPropertyDescription}), or rebuilds the tap with them when the tap refuses the new description.
 *
 * <p>The user grants tapping under System Audio Recording (the {@code kTCCServiceAudioCapture}
 * service), which the operating system asks for when the aggregate first starts; an application
 * bundle declares {@code NSAudioCaptureUsageDescription}. No callback runs until the user answers,
 * and until then the operating system also holds the creation and the teardown of these objects for a
 * time it bounds, so opening waits and {@link #stop()} waits only a bounded time of its own for a
 * stream that has not had a callback. A refusal while a stream has not had a callback fails its session with
 * {@link CaptureException.AccessDenied}.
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
     * The upcall stub of the listener of the rates and of the process list.
     */
    private static final MemorySegment CHANGE_LISTENER = stub("onChanged", MethodType.methodType(int.class,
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
     * only the tap soak (.github/workflows/tap-soak.yml) sets and no API exposes: {@code plain}, the tap
     * alone, the default; {@code clock}, the tapped device as the aggregate's clock; {@code main}, the
     * tapped device as its main and only sub-device, as Apple's sample and AudioCap set it up. The soak
     * kept plain: with the device as clock or sub-device the aggregate stops delivering across a change of
     * the device's rate, and its drift compensation resamples the tap's audio.
     */
    private static final String AGGREGATE = System.getProperty("smalt.capture.tap.aggregate", "plain");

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
     * Whether a stream has a playback of this process that it hears nothing of start again; the internal property
     * {@code smalt.capture.tap.realign}, which only the tap soak (.github/workflows/tap-soak.yml) turns off, to
     * compare.
     */
    private static final boolean REALIGN = !"false".equals(System.getProperty("smalt.capture.tap.realign"));

    /**
     * The blocks, each ending in at least {@link #ZERO_TAIL} frames of zeros or silent, within
     * {@link #REALIGN_WINDOW_NANOS} after which a stream asks the playback it should hear to start again; not in a
     * row, as a tap read ahead by less than a period may give such blocks between whole ones.
     */
    static final int REALIGN_BLOCKS = 3;

    /**
     * The time within which {@link #REALIGN_BLOCKS} broken blocks ask for a restart, in nanoseconds: about fifteen
     * blocks at the shortest period.
     */
    private static final long REALIGN_WINDOW_NANOS = 150_000_000L;

    /**
     * How long without a broken block answers a request, in nanoseconds.
     */
    private static final long ANSWERED_NANOS = 500_000_000L;

    /**
     * How long without a callback, while the tapped device runs, makes a stream rebuild its tap, in
     * nanoseconds: longer than a change of the device's rate takes.
     */
    private static final long STALL_NANOS = 2_000_000_000L;

    /**
     * The rebuilds of a stalled tap that brought no callback after which the session fails.
     */
    private static final int STALL_TRIES = 2;

    /**
     * How often the watchdog of a stream looks at its callbacks, in nanoseconds.
     */
    private static final long WATCHDOG_NANOS = 500_000_000L;

    /**
     * How long after the last notification of the tapped device's rate the tap is rebuilt, in nanoseconds, so a
     * change that notifies more than once rebuilds once.
     */
    private static final long REBUILD_SETTLE_NANOS = 200_000_000L;

    /**
     * The frames of exact zeros, in every channel, that end a block the tap read ahead of the client's audio;
     * one zero frame is a waveform's crossing.
     */
    private static final int ZERO_TAIL = 2;

    /**
     * How long before the first of those blocks the playback must have played sound without a pause, in
     * nanoseconds: more than the time its audio takes to reach the tap, a few I/O cycles.
     */
    private static final long REALIGN_HEARD_NANOS = 100_000_000L;

    /**
     * The shortest time between two requests of a stream, in nanoseconds; doubled after each request that no
     * block of sound answered. A playback restart can take the device down for most of a second on the macOS
     * runners, when the playback is the device's only client.
     */
    private static final long REALIGN_WAIT_NANOS = 1_000_000_000L;

    /**
     * The requests in a row that no block of sound answered after which a stream asks no more until one does: the
     * tap of a muted device, say, may be silent for another reason.
     */
    private static final int REALIGN_TRIES = 3;

    /**
     * How long after a change of the aggregate's rate a stream asks for nothing, in nanoseconds: the device
     * reconfigures and its clients' audio may pause meanwhile.
     */
    private static final long RATE_CHANGE_QUIET_NANOS = 1_000_000_000L;

    /**
     * The rebuilds after blocks ending in zeros, of every stream; for {@link #tailRebuilds()}.
     */
    private static final AtomicLong TAIL_REBUILDS = new AtomicLong();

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
     * The root of the process tree of a process loopback, or {@code -1} for a device loopback.
     */
    private final long root;

    /**
     * The process objects a process loopback records or leaves out, sorted; empty for a device loopback. Replaced
     * as a whole when the tree's audio clients change.
     */
    private volatile int[] processes;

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
    private volatile int aggregate;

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
     * Whether the tap hears this process: a device loopback, or a process loopback of a tree with it or of every
     * process but a tree without it.
     */
    private volatile boolean hearsSelf;

    /**
     * The address of the system object's process list, while its listener is registered.
     */
    private MemorySegment processListAddress = MemorySegment.NULL;

    /**
     * Whether the process list may have changed since the control thread last read it.
     */
    private volatile boolean processesChanged;

    /**
     * The changes of the tree's process objects set on the live tap, and those that rebuilt it.
     */
    private volatile int processSets, processRebuilds;

    /**
     * When the last {@link #REALIGN_BLOCKS} blocks ending in zeros or silent came, from {@link System#nanoTime()}, a
     * ring; I/O thread only.
     */
    private final long[] broken = new long[REALIGN_BLOCKS];

    /**
     * Whether each block of {@link #broken} had sound before its zeros, rather than none; I/O thread only.
     */
    private final boolean[] partial = new boolean[REALIGN_BLOCKS];

    /**
     * The broken blocks the ring has seen since the last request; I/O thread only.
     */
    private int brokenCount;

    /**
     * When the last broken block came, from {@link System#nanoTime()}; I/O thread only.
     */
    private long brokenNanos;

    /**
     * When the last callback came, from {@link System#nanoTime()}.
     */
    private volatile long calledNanos;

    /**
     * The rebuilds after the callbacks stalled.
     */
    private volatile int stallRestarts;

    /**
     * The rate of the tap's format when it was created, which the tap keeps whatever the device does.
     */
    private int tapRate;

    /**
     * The name the tap was created with.
     */
    private String tapName;

    /**
     * The address of the tapped device's nominal rate property, while its listener is registered.
     */
    private MemorySegment deviceRateAddress = MemorySegment.NULL;

    /**
     * When the control thread should rebuild the tap and the aggregate, from {@link System#nanoTime()}, or {@code 0}.
     */
    private volatile long rebuildNanos;

    /**
     * Whether that rebuild happens whatever the device's rate, rather than only when the tap's format is out of date.
     */
    private volatile boolean rebuildAnyway;

    /**
     * The rebuilds after a change of the device's rate, and after blocks ending in zeros.
     */
    private volatile int rateRebuilds, tailRebuilds;

    /**
     * The task of this stream on the control thread.
     */
    private final Runnable control = this::control;

    /**
     * Whether the permission was granted when the stream started, so its first callback is not waiting for the
     * user; control thread only after the start.
     */
    private boolean granted;

    /**
     * The watchdog's rebuilds since the last callback, its last rebuild, the last time it saw the device idle and
     * its last look, from {@link System#nanoTime()}; control thread only.
     */
    private long watchTries, watchRebuiltNanos, watchIdleNanos, watchedNanos;

    /**
     * When the stream may ask for a restart again, from {@link System#nanoTime()}; I/O thread only.
     */
    private long realignAfterNanos;

    /**
     * The requests since the last block of sound; I/O thread only.
     */
    private int unanswered;

    /**
     * When the aggregate's rate last changed, from {@link System#nanoTime()}.
     */
    private volatile long rateChangedNanos = System.nanoTime() - RATE_CHANGE_QUIET_NANOS;

    /**
     * The playback restarts this stream asked for.
     */
    private volatile int realigns;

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
     * @param root the root of the process tree, or {@code -1} for a device loopback
     * @param processes the process objects recorded or left out
     * @param include whether only {@code processes} are recorded, rather than every process but them
     */
    private CoreAudioTap(AudioDevice device, int object, String uid, long root, int[] processes, boolean include) {
        this.device = device;
        this.object = object;
        this.uid = uid;
        this.root = root;
        this.processes = sorted(processes);
        this.include = include;
        this.hearsSelf = hearsSelf(processes, include);
        this.key = REGISTRY.register(this);
    }

    /**
     * Returns whether a tap of process objects hears this process.
     *
     * @param processes the process objects recorded or left out
     * @param include whether only {@code processes} are recorded, rather than every process but them
     * @return whether this process is among them and they are recorded, or is not and they are left out
     */
    private static boolean hearsSelf(int[] processes, boolean include) {
        var self = false;
        for (var process : processes) {
            self |= CoreAudio.intProperty(process, CoreAudio.PROCESS_PID, CoreAudio.SCOPE_GLOBAL, -1) == ProcessHandle.current().pid();
        }
        return include == self;
    }

    /**
     * Returns a sorted copy of process objects.
     *
     * @param processes the process objects
     * @return the copy
     */
    private static int[] sorted(int[] processes) {
        var copy = processes.clone();
        Arrays.sort(copy);
        return copy;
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
        return start(new CoreAudioTap(device, object, device.id(), -1, new int[0], false), options);
    }

    /**
     * Opens a process loopback on the default output, which follows the process objects the tree gains and loses
     * while it runs.
     *
     * @param device the description of the loopback, the session's device
     * @param output the default output, whose first stream is tapped
     * @param root the root of the target's tree
     * @param processes the process objects of the target's tree
     * @param include whether the tree is recorded, rather than every process but the tree
     * @param options the stream options, in the shared mode
     * @return the session
     * @throws CaptureException if the default output is gone or the tap cannot be created
     */
    static AudioCaptureSession openProcesses(AudioDevice.Output device, AudioDevice.Output output, long root,
                                             int[] processes, boolean include, AudioStreamOptions options)
            throws CaptureException {
        var object = CoreAudioDevices.resolve(output.id());
        if (object == 0) {
            throw new CaptureException.DeviceUnavailable("cannot open the audio device " + output.name() + ": no such device");
        }
        return start(new CoreAudioTap(device, object, output.id(), root, processes, include), options);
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
        var format = build();
        var rate = aggregateRate(format);
        plan = StreamPlan.resolve(options, rate, format.channels());
        var bufferFrames = configure(format, rate);
        var captureSession = new RingCaptureSession(device, plan);
        captureSession.attach(this, bufferFrames * 1_000_000_000L / Math.max(1, rate) + clock.latencyNanos());
        session = captureSession;
        if (TRACE) {
            TRACED.put(captureSession, this);
        }
        var address = CoreAudio.address(arena, CoreAudio.DEVICE_IS_ALIVE, CoreAudio.SCOPE_GLOBAL);
        if (CoreAudio.addListener(object, address, ALIVE_LISTENER, MemorySegment.ofAddress(key)) == 0) {
            aliveAddress = address;
        }
        var deviceRate = CoreAudio.address(arena, CoreAudio.NOMINAL_SAMPLE_RATE, CoreAudio.SCOPE_GLOBAL);
        if (CoreAudio.addListener(object, deviceRate, CHANGE_LISTENER, MemorySegment.ofAddress(key)) == 0) {
            deviceRateAddress = deviceRate;
        }
        if (root >= 0) {
            var processList = CoreAudio.address(arena, CoreAudio.PROCESS_OBJECT_LIST, CoreAudio.SCOPE_GLOBAL);
            if (CoreAudio.addListener(CoreAudio.SYSTEM_OBJECT, processList, CHANGE_LISTENER, MemorySegment.ofAddress(key)) == 0) {
                processListAddress = processList;
            }
            // a process of the tree may have opened audio since the caller listed the clients
            processesChanged = true;
        }
        run();
        startedNanos = System.nanoTime();
        calledNanos = startedNanos;
        granted = CoreAudio.tapPermission() == 0;
        CoreAudioControl.add(control);
    }

    /**
     * The format of a tap.
     *
     * @param rate the rate in hertz
     * @param channels the channel count
     * @param planar whether each channel has a buffer of its own
     */
    private record Format(int rate, int channels, boolean planar) {
    }

    /**
     * Creates the tap and the aggregate and reads the tap's format, which must be 32-bit floats.
     *
     * @return the format
     */
    private Format build() throws CaptureException {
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
        tapRate = (int) Math.round(format.get(JAVA_DOUBLE, 0));
        return new Format(tapRate, Math.max(1, format.get(JAVA_INT, ASBD_CHANNELS)),
                (format.get(JAVA_INT, ASBD_FORMAT_FLAGS) & FLAG_NON_INTERLEAVED) != 0);
    }

    /**
     * Returns the aggregate's rate, the tap's when it cannot be read.
     *
     * @param format the tap's format
     * @return the rate in hertz
     */
    private int aggregateRate(Format format) {
        return (int) Math.round(CoreAudio.doubleProperty(aggregate, CoreAudio.NOMINAL_SAMPLE_RATE, CoreAudio.SCOPE_GLOBAL, format.rate()));
    }

    /**
     * Asks the aggregate for an I/O buffer of one period and builds what the I/O thread converts with.
     *
     * @param format the tap's format
     * @param rate the aggregate's rate in hertz
     * @return the I/O buffer's frames, as granted
     */
    private int configure(Format format, int rate) {
        var periodFrames = (int) Math.max(1, (long) plan.periodFrames() * rate / plan.sampleRate());
        CoreAudio.setIntProperty(aggregate, CoreAudio.BUFFER_FRAME_SIZE, CoreAudio.SCOPE_GLOBAL, periodFrames);
        leading = leadingBuffers(format.planar() ? format.channels() : 1);
        frames = new TapFrames(format.channels(), plan.channels(), leading);
        clock = clockAt(rate);
        return CoreAudio.intProperty(aggregate, CoreAudio.BUFFER_FRAME_SIZE, CoreAudio.SCOPE_GLOBAL, periodFrames);
    }

    /**
     * Listens to the aggregate's rate and starts its I/O callback.
     */
    private void run() throws CaptureException {
        var nominal = CoreAudio.address(arena, CoreAudio.NOMINAL_SAMPLE_RATE, CoreAudio.SCOPE_GLOBAL);
        if (CoreAudio.addListener(aggregate, nominal, CHANGE_LISTENER, MemorySegment.ofAddress(key)) == 0) {
            rateAddress = nominal;
        }
        var slot = arena.allocate(ADDRESS);
        CoreAudio.check(CoreAudio.createIoProc(aggregate, IO_PROC, MemorySegment.ofAddress(key), slot), "AudioDeviceCreateIOProcID");
        ioProc = slot.get(ADDRESS, 0);
        CoreAudio.check(CoreAudio.startDevice(aggregate, ioProc), "AudioDeviceStart");
    }

    /**
     * Stops the I/O callback and destroys it, the aggregate and the tap.
     */
    private void teardown() {
        if (!ObjC.isNull(rateAddress)) {
            CoreAudio.removeListener(aggregate, rateAddress, CHANGE_LISTENER, MemorySegment.ofAddress(key));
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
    }

    /**
     * Destroys the tap, the aggregate and the I/O callback and creates them again, on the control thread: after a
     * change of the device's rate, which the tap's format keeps from its creation, and after blocks that ended in
     * zeros or a stall that a restart did not cure. Restarting the callback alone, or recreating the aggregate alone,
     * does not recover such a tap. The frames meanwhile are lost; the session goes on at its format, converting from
     * the new rate. A rebuild that fails fails the session.
     *
     * @param anyway whether to rebuild whatever the rates, rather than only when the device's rate is not the tap's
     * @return whether it rebuilt
     */
    private synchronized boolean rebuild(boolean anyway) {
        if (stopped.get() || ObjC.isNull(ioProc)) {
            return false;
        }
        if (!anyway) {
            var deviceRate = (int) Math.round(CoreAudio.doubleProperty(object, CoreAudio.NOMINAL_SAMPLE_RATE, CoreAudio.SCOPE_GLOBAL, 0));
            if (deviceRate <= 0 || deviceRate == tapRate) {
                return false;
            }
        }
        teardown();
        try {
            var format = build();
            configure(format, aggregateRate(format));
            run();
        } catch (CaptureException failure) {
            session.fail(failure);
            return false;
        }
        return true;
    }

    /**
     * Runs on the control thread: the rebuild asked for once it is due, and the watchdog.
     */
    private void control() {
        if (stopped.get()) {
            return;
        }
        var now = System.nanoTime();
        var due = rebuildNanos;
        if (due != 0 && now - due >= 0) {
            rebuildNanos = 0;
            var anyway = rebuildAnyway;
            if (rebuild(anyway)) {
                if (anyway) {
                    tailRebuilds++;
                    TAIL_REBUILDS.incrementAndGet();
                } else {
                    rateRebuilds++;
                }
            }
        }
        // the HAL holds tap calls until the permission is answered: the list is followed once it is
        if (processesChanged && (called || granted)) {
            processesChanged = false;
            followProcesses();
        }
        if (now - watchedNanos >= WATCHDOG_NANOS) {
            watchedNanos = now;
            watchdog(now);
        }
    }

    /**
     * Has the control thread read the process list again; called on a notification thread.
     */
    private void processesChanged() {
        processesChanged = true;
        CoreAudioControl.wake();
    }

    /**
     * Follows the audio clients of the tree of a process loopback, on the control thread: when the tree's process
     * objects are not those the tap records or leaves out, as when a process of the tree opens audio after the open,
     * sets them on the live tap, and rebuilds the tap with them when it refuses that. A rebuild loses the frames
     * meanwhile, as one after a change of the rate does.
     */
    private void followProcesses() {
        var current = sorted(CoreAudioBackend.processObjects(root, CoreAudio.processObjects()));
        if (Arrays.equals(current, processes)) {
            return;
        }
        var self = hearsSelf(current, include);
        synchronized (this) {
            if (stopped.get() || tap == 0) {
                return;
            }
            processes = current;
            hearsSelf = self;
            if (describe(current) == 0) {
                processSets++;
            } else if (rebuild(true)) {
                processRebuilds++;
            }
        }
    }

    /**
     * Sets process objects on the live tap, which keeps the tap, its aggregate and the I/O callback running: writes
     * {@code kAudioTapPropertyDescription}, a description made as the tap's was, with the tap's UUID.
     *
     * @param current the process objects to record or leave out
     * @return the status of the write, {@code 0} on success, or {@code -1} when no such description can be made
     */
    private int describe(int[] current) {
        var tapUid = CoreAudio.stringProperty(tap, CoreAudio.TAP_UID);
        if (tapUid == null) {
            return -1;
        }
        var uidString = CoreFoundation.createString(tapUid);
        var pool = ObjC.pushPool();
        var description = MemorySegment.NULL;
        var uuid = MemorySegment.NULL;
        try (var local = Arena.ofConfined()) {
            description = description(tapName, current);
            uuid = ObjC.id(ObjC.id(ObjC.objcClass("NSUUID"), ObjC.ALLOC), ObjC.selector("initWithUUIDString:"), uidString);
            var setUuid = ObjC.selector("setUUID:");
            if (ObjC.isNull(uuid) || !ObjC.bool(description, ObjC.selector("respondsToSelector:"), setUuid)) {
                return -1;
            }
            ObjC.call(description, setUuid, uuid);
            var value = local.allocate(ADDRESS);
            value.set(ADDRESS, 0, description);
            return CoreAudio.setProperty(tap, CoreAudio.address(local, CoreAudio.TAP_DESCRIPTION, CoreAudio.SCOPE_GLOBAL), value);
        } catch (CaptureException.DeviceFailure failure) {
            return -1;
        } finally {
            ObjC.release(uuid);
            ObjC.release(description);
            ObjC.popPool(pool);
            CoreFoundation.release(uidString);
        }
    }

    /**
     * Lists process objects for a tap description.
     *
     * @param current the process objects
     * @return an {@code NSMutableArray} of {@code NSNumber}, in the current autorelease pool
     */
    private static MemorySegment processList(int[] current) {
        var list = ObjC.id(ObjC.objcClass("NSMutableArray"), ObjC.selector("array"));
        for (var process : current) {
            var number = ObjC.idWithInt(ObjC.objcClass("NSNumber"), ObjC.selector("numberWithUnsignedInt:"), process);
            ObjC.call(list, ObjC.selector("addObject:"), number);
        }
        return list;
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
     * Has the control thread rebuild the tap once the tapped device's rate settles; called on a notification thread.
     */
    private void deviceRateChanged() {
        var now = System.nanoTime();
        rateChangedNanos = now;
        rebuildAnyway = false;
        rebuildNanos = now + REBUILD_SETTLE_NANOS;
        CoreAudioControl.wake();
    }

    /**
     * Follows a change of the aggregate's rate, which follows the tapped device's.
     */
    private void rateChanged() {
        rateChangedNanos = System.nanoTime();
        var rate = (int) Math.round(CoreAudio.doubleProperty(aggregate, CoreAudio.NOMINAL_SAMPLE_RATE, CoreAudio.SCOPE_GLOBAL, 0));
        if (rate > 0 && rate != clock.rate()) {
            clock = clockAt(rate);
        }
    }

    /**
     * Creates the private tap of the device's first output stream, as {@link #description(String, int[])} describes
     * it.
     *
     * @param name the tap's name
     */
    private void createTap(String name) throws CaptureException {
        var description = description(name, processes);
        try {
            var slot = arena.allocate(JAVA_INT);
            CoreAudio.check(CoreAudio.createProcessTap(description, slot), "AudioHardwareCreateProcessTap");
            tap = slot.get(JAVA_INT, 0);
            tapName = name;
        } finally {
            ObjC.release(description);
        }
    }

    /**
     * Describes a private tap of the device's first output stream: of every process's audio, of the audio of some
     * processes ({@code initWithProcesses:andDeviceUID:withStream:}), or of every process's but theirs
     * ({@code initExcludingProcesses:andDeviceUID:withStream:}). Runs inside an autorelease pool.
     *
     * @param name the tap's name
     * @param current the process objects recorded or left out
     * @return the {@code CATapDescription}, which the caller releases
     * @throws CaptureException.DeviceFailure if the description cannot be made
     */
    private MemorySegment description(String name, int[] current) throws CaptureException.DeviceFailure {
        var deviceUid = CoreFoundation.createString(uid);
        var label = CoreFoundation.createString(name);
        try {
            // TODO: tap every output stream of a device that has several and mix them; the runners' devices have one
            var list = processList(current);
            var initializer = include ? "initWithProcesses:andDeviceUID:withStream:" : "initExcludingProcesses:andDeviceUID:withStream:";
            var description = ObjC.idWithLong(ObjC.id(ObjC.objcClass("CATapDescription"), ObjC.ALLOC),
                    ObjC.selector(initializer), list, deviceUid, 0L);
            if (ObjC.isNull(description)) {
                throw new CaptureException.DeviceFailure(initializer, "cannot describe a tap of the audio device " + device.name());
            }
            ObjC.call(description, ObjC.selector("setName:"), label);
            var setPrivate = ObjC.selector("setPrivate:");
            if (ObjC.bool(description, ObjC.selector("respondsToSelector:"), setPrivate)) {
                ObjC.callWithBool(description, setPrivate, true);
            }
            return description;
        } finally {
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
        put(subTap, "drift", yes);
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
     * stream's lock, so a rebuild under way ends first.
     */
    private synchronized void release() {
        CoreAudioControl.remove(control);
        if (session != null) {
            TRACED.remove(session);
        }
        if (!ObjC.isNull(aliveAddress)) {
            CoreAudio.removeListener(object, aliveAddress, ALIVE_LISTENER, MemorySegment.ofAddress(key));
            aliveAddress = MemorySegment.NULL;
        }
        if (!ObjC.isNull(deviceRateAddress)) {
            CoreAudio.removeListener(object, deviceRateAddress, CHANGE_LISTENER, MemorySegment.ofAddress(key));
            deviceRateAddress = MemorySegment.NULL;
        }
        if (!ObjC.isNull(processListAddress)) {
            CoreAudio.removeListener(CoreAudio.SYSTEM_OBJECT, processListAddress, CHANGE_LISTENER, MemorySegment.ofAddress(key));
            processListAddress = MemorySegment.NULL;
        }
        teardown();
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
        calledNanos = System.nanoTime();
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
        if (REALIGN) {
            watch(count);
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
     * Follows the blocks that end in zeros or are silent. When a playback of this process on the device plays sound
     * meanwhile, which the tap must hear, it asks that playback to start again, and has the control thread rebuild
     * the tap if broken blocks come back after that; when no such playback plays, only blocks of sound that end in
     * zeros ask for a rebuild, as silence may be what is played. Requests wait {@link #REALIGN_WAIT_NANOS}, doubled
     * each time, stop after {@link #REALIGN_TRIES} until the blocks are whole again, and never come within
     * {@link #RATE_CHANGE_QUIET_NANOS} of a change of the rate. Called on the I/O thread; it neither allocates nor
     * locks.
     *
     * @param count the frames of the block
     */
    private void watch(int count) {
        var now = System.nanoTime();
        var last = frames.lastSound(count);
        if (last >= count - ZERO_TAIL) {
            if (now - brokenNanos > ANSWERED_NANOS) {
                unanswered = 0;
            }
            return;
        }
        brokenNanos = now;
        var slot = brokenCount++ % REALIGN_BLOCKS;
        broken[slot] = now;
        partial[slot] = last >= 0;
        if (brokenCount < REALIGN_BLOCKS) {
            return;
        }
        // the oldest of the last broken blocks: the playback must have played sound since a little before it
        var first = broken[brokenCount % REALIGN_BLOCKS];
        if (now - first > REALIGN_WINDOW_NANOS || unanswered >= REALIGN_TRIES || now < realignAfterNanos
            || now - rateChangedNanos < RATE_CHANGE_QUIET_NANOS) {
            return;
        }
        var heard = hearsSelf && CoreAudioStream.heard(object, first - REALIGN_HEARD_NANOS);
        if (heard && unanswered % 2 == 0) {
            if (CoreAudioStream.realign(object) == 0) {
                return;
            }
            realigns++;
        } else if (heard || partial[0] && partial[1] && partial[2]) {
            // a restart of the playback did not cure the tap, or what it misses is not this process's
            rebuildAnyway = true;
            rebuildNanos = now;
            CoreAudioControl.wake();
        } else {
            return;
        }
        realignAfterNanos = now + (REALIGN_WAIT_NANOS << unanswered);
        unanswered++;
        brokenCount = 0;
    }

    /**
     * Watches the callbacks of a started stream, on the control thread: after {@link #STALL_NANOS} without one while
     * the tapped device runs, rebuilds the tap, and fails the session after {@link #STALL_TRIES} rebuilds in a row
     * that brought none, so a read never waits for good. Before the first callback it counts from the start if the
     * permission was granted, and otherwise only fails the session once the user refused the permission, as the first
     * callback waits for the user's answer to the permission prompt. The time counts from the last moment the device
     * was idle, too, and a device whose running state cannot be read counts as running.
     *
     * @param now the time, from {@link System#nanoTime()}
     */
    private void watchdog(long now) {
        var last = calledNanos;
        if (!(called || granted)) {
            if (!session.stopped() && CoreAudio.tapPermission() == CoreAudio.TAP_PERMISSION_DENIED) {
                session.fail(CoreAudioBackend.refused());
            }
            return;
        }
        if (CoreAudio.intProperty(object, CoreAudio.DEVICE_IS_RUNNING_SOMEWHERE, CoreAudio.SCOPE_GLOBAL, 1) == 0) {
            watchIdleNanos = now;
            return;
        }
        if (last > watchRebuiltNanos) {
            watchTries = 0;
        }
        if (now - Math.max(Math.max(last, watchRebuiltNanos), watchIdleNanos) < STALL_NANOS) {
            return;
        }
        if (watchTries >= STALL_TRIES) {
            session.fail(new CaptureException.DeviceFailure("AudioDeviceStart", "the tap of the audio device "
                    + device.name() + " delivers nothing while the device runs, after " + watchTries + " rebuilds"));
            return;
        }
        if (rebuild(true)) {
            watchTries++;
            stallRestarts++;
            watchRebuiltNanos = System.nanoTime();
        }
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
        var text = new StringBuilder(String.format(Locale.ROOT, "tap trace (aggregate %s, %d leading buffers): started %.1f ms after the open",
                AGGREGATE, stream.leading, (started - opened) / 1e6));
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
        text.append(String.format(Locale.ROOT, ", first sample time %d, started at System.nanoTime %d, %d playback restarts asked for, %d rebuilds after a stall,"
                + " %d after a rate change, %d after zero tails, %d process list changes set on the tap and %d rebuilt", trace[1],
                started, stream.realigns, stream.stallRestarts, stream.rateRebuilds, stream.tailRebuilds, stream.processSets,
                stream.processRebuilds));
        return text.toString();
    }

    /**
     * Returns the rebuilds after blocks ending in zeros of every stream of this process so far. For the tests only.
     *
     * @return the count
     */
    static long tailRebuilds() {
        return TAIL_REBUILDS.get();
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
     * Implements the listener of the rates of the tapped device and the aggregate, and of the process list of the
     * system object.
     *
     * @param object the tapped device, the aggregate or the system object
     * @param count the number of changed properties
     * @param addresses the changed properties
     * @param client the stream's key
     * @return {@code noErr}
     */
    private static int onChanged(int object, int count, MemorySegment addresses, MemorySegment client) {
        try {
            var stream = REGISTRY.lookup(client.address(), CoreAudioTap.class);
            if (stream != null && object == CoreAudio.SYSTEM_OBJECT) {
                stream.processesChanged();
            } else if (stream != null && object == stream.object) {
                stream.deviceRateChanged();
            } else if (stream != null) {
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

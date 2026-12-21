package com.github.auties00.smalt.capture.internal.macos;

import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.audio.AudioCaptureSession;
import com.github.auties00.smalt.capture.audio.AudioDevice;
import com.github.auties00.smalt.capture.audio.AudioPlaybackSession;
import com.github.auties00.smalt.capture.audio.AudioSampleFormat;
import com.github.auties00.smalt.capture.audio.AudioShareMode;
import com.github.auties00.smalt.capture.audio.AudioStreamOptions;
import com.github.auties00.smalt.capture.audio.VoiceProcessingState;
import com.github.auties00.smalt.capture.internal.Native;
import com.github.auties00.smalt.capture.internal.audio.BluetoothHeadset;
import com.github.auties00.smalt.capture.internal.audio.DeviceEngine;
import com.github.auties00.smalt.capture.internal.audio.RingCaptureSession;
import com.github.auties00.smalt.capture.internal.audio.RingPlaybackSession;
import com.github.auties00.smalt.capture.internal.audio.SampleCodec;
import com.github.auties00.smalt.capture.internal.audio.RateConverter;
import com.github.auties00.smalt.capture.internal.audio.StreamPlan;
import com.github.auties00.smalt.internal.task.Uninterruptible;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/**
 * Streams one CoreAudio device through a HAL output audio unit ({@code kAudioUnitSubType_HALOutput}).
 *
 * <p>A capture stream enables the unit's input element, binds it to the device and receives
 * {@code kAudioOutputUnitProperty_SetInputCallback} notifications on CoreAudio's real-time I/O
 * thread, where it pulls the captured audio with {@code AudioUnitRender} as packed 32-bit floats
 * at the caller's channel count. The unit converts the channels but not the rate on its input
 * side, so a stream whose rate differs from the device's nominal rate converts it with a
 * {@link RateConverter}. A playback stream sets the caller's format on the output element's
 * input scope, which the unit converts entirely, and fills each {@code AURenderCallback} from the
 * session. The device's I/O buffer is set to the period. Callbacks reach their unit through a
 * key in a {@link CallbackRegistry} passed as the callback's reference constant, so a late
 * callback after {@link #stop()} finds nothing.
 *
 * <p>A playback unit whose output buffer's sample time jumps, after an I/O cycle that came late, stops and starts
 * again from the control thread ({@link CoreAudioControl}), and so does one that a process tap of its device hears
 * nothing of, or each block's end as zeros, while it plays sound ({@link #realign(int)}): after a late I/O cycle of a
 * playing client, a process tap may otherwise go on reading the client's audio ahead of what the client wrote, for as
 * long as the client runs.
 *
 * <p>Captured audio is stamped with the host time CoreAudio gives the callback, less the device's
 * latency and safety offset and, when the rate is converted, the converter's look-ahead; a playback
 * stream reports the host time at which its buffer will be output, plus the same device latency.
 *
 * <p>A unit is built for the rate and channel count its device has then. When they change, as those of a Bluetooth
 * headset do when its microphone opens or closes, a shared stream replaces its unit with a new one on the same
 * device, from a thread of its own, and the session keeps its format. A device that disappears
 * ({@code kAudioDevicePropertyDeviceIsAlive}) fails the session, but for a shared playback on a Bluetooth headset,
 * which waits for an output of the same headset ({@link CoreAudioDevices#headsetOutput}).
 *
 * <p>A capture with {@linkplain AudioStreamOptions#voiceProcessing() voice processing} runs through
 * the voice processing unit ({@code kAudioUnitSubType_VoiceProcessingIO}) instead, which cancels on its
 * input element the echo of what the system plays on the output element's device, the default output,
 * and suppresses noise and controls the gain. That unit's output element cannot be disabled, so the
 * stream renders silence to it; the unit delivers mono voice, so the device's channel count of such a
 * stream is one. It keeps its unit, which manages the formats of both devices itself. Its session reports the
 * echo cancelled ({@link AudioCaptureSession#voiceProcessing()}) while the system's default output is the device
 * the output element was bound to, which a listener of the default output follows, and unless the unit says it is
 * bypassed ({@code kAUVoiceIOProperty_BypassVoiceProcessing}), which the stream never asks for.
 *
 * <p>An exclusive stream first takes the device's hog mode ({@link CoreAudioHog}), which keeps
 * every other process off the device, and runs the device at the stream's own rate and channel
 * count, so nothing converts its audio.
 */
@SuppressWarnings("restricted")
final class CoreAudioStream implements DeviceEngine {
    /**
     * The registry resolving callback keys to units.
     */
    private static final CallbackRegistry REGISTRY = new CallbackRegistry();

    /**
     * The upcall stub of the input callback.
     */
    private static final MemorySegment INPUT_CALLBACK = stub("onInput", MethodType.methodType(int.class,
            MemorySegment.class, MemorySegment.class, MemorySegment.class, int.class, int.class, MemorySegment.class), true);

    /**
     * The upcall stub of the render callback.
     */
    private static final MemorySegment RENDER_CALLBACK = stub("onRender", MethodType.methodType(int.class,
            MemorySegment.class, MemorySegment.class, MemorySegment.class, int.class, int.class, MemorySegment.class), true);

    /**
     * The upcall stub of the listener of the device's properties.
     */
    private static final MemorySegment DEVICE_LISTENER = stub("onDeviceChanged", MethodType.methodType(int.class,
            int.class, int.class, MemorySegment.class, MemorySegment.class), false);

    /**
     * The smallest number of frames the native buffer of a capture stream holds.
     */
    private static final int MIN_CAPACITY = 4_096;

    /**
     * The offset of {@code mFlags} in {@code AudioTimeStamp}.
     */
    private static final long TIMESTAMP_FLAGS = 56;

    /**
     * {@code kAudioTimeStampSampleTimeValid}.
     */
    private static final int SAMPLE_TIME_VALID = 1;

    /**
     * {@code kAudioTimeStampHostTimeValid}.
     */
    private static final int HOST_TIME_VALID = 2;

    /**
     * The shortest time between two restarts of a playback unit after a late output buffer, in nanoseconds, so a
     * device whose buffers jump on their own does not keep the unit restarting.
     */
    private static final long MIN_RESTART_INTERVAL_NANOS = 1_000_000_000L;

    /**
     * How long after a change of the device's rate, channels or presence a playback unit does not restart, in
     * nanoseconds: a restart while the device reconfigures can leave a process tap of the device without callbacks.
     */
    private static final long CHANGE_QUIET_NANOS = 1_000_000_000L;

    /**
     * The restarts of playback units after a late output buffer, of every stream; for {@link #restarts()}.
     */
    private static final AtomicLong RESTARTS = new AtomicLong();

    /**
     * The restarts of playback units that a tap asked for, of every stream; for {@link #realigns()}.
     */
    private static final AtomicLong REALIGNS = new AtomicLong();

    /**
     * The longest time since a playback unit's last buffer for {@link #heard(int, long)} to count it as playing, in
     * nanoseconds: a few I/O cycles.
     */
    private static final long PLAYING_NANOS = 100_000_000L;

    /**
     * The playback units of every stream, from their configuration to their release; replaced as a whole, so a tap's
     * I/O thread reads it without a lock or an allocation.
     */
    private static volatile Unit[] playing = new Unit[0];

    /**
     * Guards the replacement of {@link #playing}.
     */
    private static final Object PLAYING_LOCK = new Object();

    /**
     * The output buffer of each playback unit that is held up and for how long, from the internal property
     * {@code smalt.capture.playback.stall} ({@code buffer:milliseconds}, the buffer counted from 1 over the unit's
     * life), which only the tap soak (.github/workflows/tap-soak.yml) sets to make a unit's I/O cycle late on purpose.
     */
    private static final long[] STALL = stall(System.getProperty("smalt.capture.playback.stall", ""));

    /**
     * {@code kAudioUnitRenderAction_OutputIsSilence}.
     */
    private static final int OUTPUT_IS_SILENCE = 1 << 4;

    /**
     * The pause between two attempts to replace the unit.
     */
    private static final Duration RETRY = Duration.ofMillis(BluetoothHeadset.RETRY_MILLIS);

    /**
     * Whether the stream plays rather than captures.
     */
    private final boolean playback;

    /**
     * The device.
     */
    private final AudioDevice device;

    /**
     * Whether the stream captures through the voice processing unit.
     */
    private final boolean voice;

    /**
     * Whether the stream takes the device's hog mode.
     */
    private final boolean exclusive;

    /**
     * Whether {@link #stop()} was called.
     */
    private final AtomicBoolean stopped = new AtomicBoolean();

    /**
     * Reaches zero when {@link #stop()} is called, which ends the pauses of {@link #replace()}.
     */
    private final CountDownLatch stopping = new CountDownLatch(1);

    /**
     * Whether a thread runs {@link #replace()}, or the session ended while one did.
     */
    private final AtomicBoolean replacing = new AtomicBoolean();

    /**
     * Guards the replacement of {@link #unit}.
     */
    private final Object unitLock = new Object();

    /**
     * The unit that streams, or {@code null} once released.
     */
    private volatile Unit unit;

    /**
     * The Bluetooth headset played on, as {@link CoreAudioDevices#headset} returns it, or {@code null} when the
     * session ends with the device.
     */
    private String headset;

    /**
     * The changes of the device; used by the thread of {@link #replace()} only.
     */
    private final BluetoothHeadset switches = new BluetoothHeadset();

    /**
     * The hog mode this stream holds, when it is exclusive.
     */
    private CoreAudioHog.Hold hold;

    /**
     * The stream geometry.
     */
    private StreamPlan plan;

    /**
     * The capture session.
     */
    private volatile RingCaptureSession captureSession;

    /**
     * The playback session.
     */
    private volatile RingPlaybackSession playbackSession;

    /**
     * The task of a playback stream on the control thread, which runs the restarts its units ask for.
     */
    private final Runnable control = this::control;

    /**
     * Creates a stream.
     *
     * @param playback whether the stream plays
     */
    private CoreAudioStream(boolean playback, AudioDevice device, AudioStreamOptions options) {
        this.playback = playback;
        this.device = device;
        this.voice = !playback && options.voiceProcessing();
        this.exclusive = options.shareMode() == AudioShareMode.EXCLUSIVE;
    }

    /**
     * Opens an input device.
     *
     * @param options the stream options
     * @return the session
     * @throws CaptureException.Unsupported if the device cannot run exclusively in the asked format
     * @throws CaptureException if the device cannot be opened, or another stream owns it exclusively
     * @throws InterruptedException if the thread is interrupted while it waits for the device
     */
    static AudioCaptureSession openCapture(AudioDevice.Input device, AudioStreamOptions options)
            throws CaptureException, InterruptedException {
        var stream = new CoreAudioStream(false, device, options);
        stream.open(options);
        return stream.captureSession;
    }

    /**
     * Opens an output device.
     *
     * @param options the stream options
     * @return the session
     * @throws CaptureException.Unsupported if the device cannot run exclusively in the asked format
     * @throws CaptureException if the device cannot be opened, or another stream owns it exclusively
     * @throws InterruptedException if the thread is interrupted while it waits for the device
     */
    static AudioPlaybackSession openPlayback(AudioDevice.Output device, AudioStreamOptions options)
            throws CaptureException, InterruptedException {
        var stream = new CoreAudioStream(true, device, options);
        stream.open(options);
        return stream.playbackSession;
    }

    /**
     * Opens the device and starts its first unit, or releases everything.
     */
    private void open(AudioStreamOptions options) throws CaptureException, InterruptedException {
        try {
            start(options);
        } catch (Throwable failure) {
            stop();
            throw failure;
        }
    }

    /**
     * Resolves the device, creates the session and starts the first unit.
     *
     * @param options the stream options
     * @throws CaptureException if no device has the UID, or the device cannot be opened
     * @throws InterruptedException if the thread is interrupted while it waits for the device
     */
    private void start(AudioStreamOptions options) throws CaptureException, InterruptedException {
        var object = CoreAudioDevices.resolve(device.id());
        if (object == 0) {
            throw new CaptureException.DeviceUnavailable("cannot open the audio device " + device.name() + ": no such device");
        }
        var deviceChannels = voice ? 1 : Math.max(1, CoreAudioDevices.channels(object, scope()));
        var deviceRate = deviceRate(object, options, deviceChannels);
        plan = StreamPlan.resolve(options, deviceRate, deviceChannels);
        if (playback && !exclusive) {
            headset = CoreAudioDevices.headset(object, device.id());
        }
        var first = new Unit(object, deviceRate);
        unit = first;
        first.configure();
        if (playback) {
            var session = new RingPlaybackSession((AudioDevice.Output) device, plan);
            session.attach(this, first.granted());
            playbackSession = session;
        } else {
            var session = new RingCaptureSession(device, plan);
            if (voice) {
                session.voiceProcessing(first.voiceProcessing());
            }
            session.attach(this, first.granted());
            captureSession = session;
        }
        first.watch();
        if (voice) {
            first.watchDefaultOutput();
        }
        first.start();
        if (playback) {
            CoreAudioControl.add(control);
        }
        deviceChanged(first);
    }

    /**
     * Runs the restart the current unit asked for, if any; called on the control thread.
     */
    private void control() {
        var current = unit;
        if (current != null && current.restarting.get()) {
            current.restartNow();
        }
    }

    private int scope() {
        return playback ? CoreAudio.SCOPE_OUTPUT : CoreAudio.SCOPE_INPUT;
    }

    private static int nominalRate(int object, int fallback) {
        return (int) Math.round(CoreAudio.doubleProperty(object, CoreAudio.NOMINAL_SAMPLE_RATE, CoreAudio.SCOPE_GLOBAL, fallback));
    }

    /**
     * Returns the rate the device runs at for this stream, taking the device first when the stream
     * is exclusive.
     *
     * @param object the device's audio object
     * @param options the stream options
     * @param deviceChannels the device's channel count in the stream's direction
     * @return the device's rate in hertz
     * @throws CaptureException.DeviceBusy if another stream owns the device exclusively
     * @throws CaptureException.Unsupported if an exclusive stream asks for a format the device lacks,
     * or the device refuses the hog mode
     * @throws InterruptedException if the thread is interrupted while it waits for the device
     */
    private int deviceRate(int object, AudioStreamOptions options, int deviceChannels) throws CaptureException.Unsupported,
            CaptureException.DeviceBusy, InterruptedException {
        var nominal = nominalRate(object, 48_000);
        if (!exclusive) {
            return nominal;
        }
        var rate = options.sampleRate().orElse(nominal);
        var channels = options.channels().orElse(deviceChannels);
        var offered = CoreAudioDevices.formats(object, deviceChannels).stream().anyMatch(format -> format.sampleRate() == rate);
        if (channels != deviceChannels || !offered) {
            throw new CaptureException.Unsupported("exclusive mode", "the audio device " + device.name() + " cannot run exclusively at "
                    + rate + " Hz with " + channels + " channels");
        }
        hold = CoreAudioHog.system().acquire(object, device.name(), playback, rate);
        return rate;
    }

    @Override
    public void stop() {
        if (!stopped.compareAndSet(false, true)) {
            return;
        }
        stopping.countDown();
        CoreAudioControl.remove(control);
        synchronized (unitLock) {
            var current = unit;
            if (current != null) {
                unit = null;
                current.release();
            }
        }
        if (hold != null) {
            CoreAudioHog.system().release(hold);
            hold = null;
        }
        if (captureSession != null) {
            captureSession.end();
        }
    }

    /**
     * Fails the session.
     */
    private void fail(Throwable failure) {
        if (captureSession != null) {
            captureSession.fail(failure);
        }
        if (playbackSession != null) {
            playbackSession.fail(failure);
        }
    }

    private CaptureException.DeviceUnavailable removed() {
        return new CaptureException.DeviceUnavailable("the audio device " + device.name() + " was removed");
    }

    /**
     * Answers a change of the device: its end, or another format. CoreAudio calls it on a thread of its own, which
     * must neither wait nor release the unit, so another thread replaces the unit.
     *
     * @param current the unit on the device
     */
    private void deviceChanged(Unit current) {
        if (current == null || current != unit) {
            return;
        }
        if (headset == null && !current.alive()) {
            fail(removed());
        } else if (!voice && !exclusive && current.outdated() && replacing.compareAndSet(false, true)) {
            Thread.ofPlatform().name("smalt-coreaudio-replace").daemon().start(this::replace);
        }
    }

    /**
     * Replaces the unit, and again when the device changed meanwhile.
     */
    private void replace() {
        var replaced = false;
        try {
            replaced = awaitUnit();
        } finally {
            if (!replaced) {
                // changes nothing for a session that ended already
                fail(removed());
            }
        }
        if (replaced) {
            replacing.set(false);
            deviceChanged(unit);
        }
    }

    /**
     * Replaces the unit as soon as the device takes a new one.
     *
     * @return whether it did; {@code false} once the session ended, which it does when the device takes too long
     */
    private boolean awaitUnit() {
        switches.lost(System.nanoTime());
        if (playback) {
            playbackSession.suspend();
        }
        CaptureException refused = null;
        while (!stopped.get() && !(playback ? playbackSession.stopped() : captureSession.stopped())) {
            try {
                var next = replaceUnit();
                if (next != null) {
                    switches.playing(System.nanoTime());
                    if (playback) {
                        playbackSession.resume(next.granted());
                    }
                    next.retired = false;
                    return true;
                }
            } catch (CaptureException failure) {
                refused = failure;
            }
            if (switches.expired(System.nanoTime())) {
                fail(refused == null ? removed() : refused);
                return false;
            }
            Uninterruptible.await(stopping, RETRY);
        }
        return false;
    }

    /**
     * Starts a retired unit on the device, or on the output its headset has now, and releases the current one.
     *
     * <p>The new unit starts before the old one stops, so that the microphone of a headset stays in use and the
     * headset in its hands-free profile.
     *
     * @return the unit, or {@code null} while the device is away
     * @throws CaptureException if the device refuses the unit
     */
    private Unit replaceUnit() throws CaptureException {
        synchronized (unitLock) {
            var current = unit;
            if (current == null) {
                return null;
            }
            current.retired = true;
            var object = current.alive() ? current.object : headset == null ? 0 : CoreAudioDevices.headsetOutput(headset, device.id());
            var rate = object == 0 ? 0 : nominalRate(object, 0);
            if (rate <= 0 || CoreAudioDevices.channels(object, scope()) == 0) {
                return null;
            }
            var next = new Unit(object, rate);
            next.retired = true;
            try {
                next.configure();
                next.watch();
                next.start();
            } catch (Throwable failure) {
                next.release();
                throw failure;
            }
            unit = next;
            current.release();
            return next;
        }
    }

    /**
     * One audio unit, built for the format its device had then.
     */
    private final class Unit {
        /**
         * The device's audio object.
         */
        private final int object;

        /**
         * The device's nominal rate.
         */
        private final int deviceRate;

        /**
         * The device's channel count in the stream's direction.
         */
        private final int deviceChannels;

        /**
         * The callback key of this unit.
         */
        private final long key = REGISTRY.register(this);

        /**
         * The memory shared with the I/O thread.
         */
        private final Arena arena = Arena.ofShared();

        /**
         * The addresses of the device's properties listened to.
         */
        private final List<MemorySegment> listened = new ArrayList<>();

        /**
         * The address of the system's default output while a voice processing unit listens to it, or {@code null}.
         */
        private MemorySegment systemListened;

        /**
         * The device the output element of a voice processing unit is bound to, the default output when it was
         * configured, or {@code 0} when there was none.
         */
        private volatile int boundOutput;

        /**
         * Whether a voice processing unit processes its input, read once it is initialized
         * ({@code kAUVoiceIOProperty_BypassVoiceProcessing}).
         */
        private volatile VoiceProcessingState processing = VoiceProcessingState.UNKNOWN;

        /**
         * Whether the I/O thread leaves the session alone, because another unit serves it or will.
         */
        private volatile boolean retired;

        /**
         * The audio unit.
         */
        private MemorySegment handle = MemorySegment.NULL;

        /**
         * The rate converter of a capture stream.
         */
        private RateConverter converter;

        /**
         * The native buffer of a capture stream.
         */
        private MemorySegment nativeBuffer;

        /**
         * The {@code AudioBufferList} of a capture stream.
         */
        private MemorySegment bufferList;

        /**
         * The frames {@link #nativeBuffer} holds.
         */
        private int capacity;

        /**
         * The interleaved scratch of the I/O thread.
         */
        private float[] samples = new float[0];

        /**
         * The device's latency plus its safety offset, in nanoseconds.
         */
        private long deviceLatencyNanos;

        /**
         * The sample time the next output buffer should have, or {@code -1} after a start; I/O thread only.
         */
        private double nextSampleTime = -1;

        /**
         * The time of output the next output buffer should have, or {@code -1} after a start; I/O thread only.
         */
        private long nextHostNanos = -1;

        /**
         * The output buffers since the unit last started, whose first may jump by a period; I/O thread only.
         */
        private int rendered;

        /**
         * Whether a restart after a late output buffer was asked for and has not ended.
         */
        private final AtomicBoolean restarting = new AtomicBoolean();

        /**
         * When the unit last restarted after a late output buffer, from {@link System#nanoTime()}.
         */
        private volatile long restartedNanos = System.nanoTime() - MIN_RESTART_INTERVAL_NANOS;

        /**
         * When the device last reported a change of a property the unit listens to, from {@link System#nanoTime()}.
         */
        private volatile long changedNanos = System.nanoTime() - CHANGE_QUIET_NANOS;

        /**
         * Since when every output buffer held sound, no two frames in a row of exact zeros, from
         * {@link System#nanoTime()}; {@code -1} after a buffer that did not, and after a start.
         */
        private volatile long soundSinceNanos = -1;

        /**
         * When the last output buffer was filled, from {@link System#nanoTime()}.
         */
        private volatile long renderedNanos;

        /**
         * The output buffers over the unit's life, for {@link #STALL}; I/O thread only.
         */
        private long buffers;

        /**
         * Creates a unit that {@link #configure()} builds.
         *
         * @param object the device's audio object
         * @param deviceRate the device's nominal rate
         */
        private Unit(int object, int deviceRate) {
            this.object = object;
            this.deviceRate = deviceRate;
            this.deviceChannels = CoreAudioDevices.channels(object, scope());
        }

        private boolean alive() {
            return CoreAudio.intProperty(object, CoreAudio.DEVICE_IS_ALIVE, CoreAudio.SCOPE_GLOBAL, 1) != 0;
        }

        /**
         * Returns whether the device is gone or has another format than the one the unit was built for.
         */
        private boolean outdated() {
            return !alive() || nominalRate(object, deviceRate) != deviceRate
                   || CoreAudioDevices.channels(object, scope()) != deviceChannels;
        }

        /**
         * Receives a change of a property of the device.
         */
        private void changed() {
            changedNanos = System.nanoTime();
            var session = captureSession;
            if (voice && session != null && unit == this) {
                report(session);
            }
            deviceChanged(this);
        }

        /**
         * Creates and initializes the unit.
         */
        private void configure() throws CaptureException {
            if (playback) {
                configureOutput();
                playing(this, true);
            } else {
                configureInput();
            }
            deviceLatencyNanos = deviceLatency(scope());
        }

        private void configureInput() throws CaptureException {
            handle = CoreAudio.newOutputUnit(arena, voice ? CoreAudio.UNIT_SUBTYPE_VOICE_PROCESSING : CoreAudio.UNIT_SUBTYPE_HAL_OUTPUT);
            CoreAudio.check(CoreAudio.setUnitInt(handle, CoreAudio.UNIT_ENABLE_IO, CoreAudio.UNIT_SCOPE_INPUT, CoreAudio.INPUT_ELEMENT, 1, arena),
                    "AudioUnitSetProperty(EnableIO input)");
            if (voice) {
                bindVoice();
            } else {
                CoreAudio.check(CoreAudio.setUnitInt(handle, CoreAudio.UNIT_ENABLE_IO, CoreAudio.UNIT_SCOPE_OUTPUT, CoreAudio.OUTPUT_ELEMENT, 0,
                        arena), "AudioUnitSetProperty(EnableIO output)");
                bind();
            }
            CoreAudio.check(CoreAudio.setUnitProperty(handle, CoreAudio.UNIT_STREAM_FORMAT, CoreAudio.UNIT_SCOPE_OUTPUT, CoreAudio.INPUT_ELEMENT,
                    CoreAudio.floatFormat(arena, deviceRate, plan.channels())), "AudioUnitSetProperty(StreamFormat)");
            var maximum = arena.allocate(JAVA_INT);
            capacity = MIN_CAPACITY;
            if (CoreAudio.unitProperty(handle, CoreAudio.UNIT_MAXIMUM_FRAMES_PER_SLICE, CoreAudio.UNIT_SCOPE_GLOBAL, 0, maximum, arena) == 0) {
                capacity = Math.max(capacity, maximum.get(JAVA_INT, 0));
            }
            nativeBuffer = arena.allocate((long) capacity * 4 * plan.channels(), 16);
            bufferList = arena.allocate(CoreAudio.BUFFER_LIST_SIZE, 8);
            CoreAudio.check(CoreAudio.setUnitProperty(handle, CoreAudio.UNIT_SET_INPUT_CALLBACK, CoreAudio.UNIT_SCOPE_GLOBAL, 0,
                    callback(INPUT_CALLBACK)), "AudioUnitSetProperty(SetInputCallback)");
            CoreAudio.check(CoreAudio.initialize(handle), "AudioUnitInitialize");
            if (voice) {
                readBypass();
            }
            converter = new RateConverter(deviceRate, plan.sampleRate(), plan.channels());
        }

        private void configureOutput() throws CaptureException {
            handle = CoreAudio.newHalOutputUnit(arena);
            bind();
            CoreAudio.check(CoreAudio.setUnitProperty(handle, CoreAudio.UNIT_STREAM_FORMAT, CoreAudio.UNIT_SCOPE_INPUT, CoreAudio.OUTPUT_ELEMENT,
                    CoreAudio.floatFormat(arena, plan.sampleRate(), plan.channels())), "AudioUnitSetProperty(StreamFormat)");
            CoreAudio.check(CoreAudio.setUnitProperty(handle, CoreAudio.UNIT_SET_RENDER_CALLBACK, CoreAudio.UNIT_SCOPE_INPUT,
                    CoreAudio.OUTPUT_ELEMENT, callback(RENDER_CALLBACK)), "AudioUnitSetProperty(SetRenderCallback)");
            CoreAudio.check(CoreAudio.initialize(handle), "AudioUnitInitialize");
        }

        /**
         * Returns whether the voice processing unit cancels the echo of the output the system plays on: its processing
         * on, as it is while {@code kAUVoiceIOProperty_BypassVoiceProcessing} is off, which the stream leaves it, and
         * the default output still the one its output element was bound to, whose echo it cancels.
         *
         * @return {@link VoiceProcessingState#APPLIED}, {@link VoiceProcessingState#NOT_APPLIED} when the unit is
         * bypassed or the default output is another, or {@link VoiceProcessingState#UNKNOWN} when the unit or the
         * system does not answer
         */
        private VoiceProcessingState voiceProcessing() {
            if (processing != VoiceProcessingState.APPLIED) {
                return processing;
            }
            var output = CoreAudio.intProperty(CoreAudio.SYSTEM_OBJECT, CoreAudio.DEFAULT_OUTPUT_DEVICE, CoreAudio.SCOPE_GLOBAL, -1);
            if (output == -1) {
                return VoiceProcessingState.UNKNOWN;
            }
            return output == boundOutput ? VoiceProcessingState.APPLIED : VoiceProcessingState.NOT_APPLIED;
        }

        /**
         * Reads whether the initialized voice processing unit is bypassed, once, so that a listener never touches the
         * unit, which a release may be disposing.
         */
        private void readBypass() {
            var bypass = arena.allocate(JAVA_INT);
            if (CoreAudio.unitProperty(handle, CoreAudio.UNIT_BYPASS_VOICE_PROCESSING, CoreAudio.UNIT_SCOPE_GLOBAL, 0, bypass, arena) != 0) {
                processing = VoiceProcessingState.UNKNOWN;
            } else {
                processing = bypass.get(JAVA_INT, 0) == 0 ? VoiceProcessingState.APPLIED : VoiceProcessingState.NOT_APPLIED;
            }
        }

        /**
         * Listens to the system's default output, whose change leaves the echo of the new output uncancelled, and
         * reports the state again, in case it changed before the listener was in place.
         */
        private void watchDefaultOutput() {
            var address = CoreAudio.address(arena, CoreAudio.DEFAULT_OUTPUT_DEVICE, CoreAudio.SCOPE_GLOBAL);
            if (CoreAudio.addListener(CoreAudio.SYSTEM_OBJECT, address, DEVICE_LISTENER, MemorySegment.ofAddress(key)) == 0) {
                systemListened = address;
            }
            report(captureSession);
        }

        /**
         * Tells the session whether the echo is cancelled, under the unit's lock, so that of a listener's report and
         * the one {@link #watchDefaultOutput()} makes, the last written is the last read.
         */
        private synchronized void report(RingCaptureSession session) {
            session.voiceProcessing(voiceProcessing());
        }

        /**
         * Starts the unit, naming the owner when another process holds the device exclusively, which
         * fails the start with a status that does not say so.
         *
         * @throws CaptureException if the unit does not start
         */
        private void start() throws CaptureException {
            var status = CoreAudio.start(handle);
            if (status == 0) {
                return;
            }
            var owner = CoreAudio.intProperty(object, CoreAudio.HOG_MODE, CoreAudio.SCOPE_GLOBAL, CoreAudioHog.NO_OWNER);
            if (owner != CoreAudioHog.NO_OWNER && owner != ProcessHandle.current().pid()) {
                throw new CaptureException.DeviceBusy("the audio device " + device.name() + ": another application (process "
                        + owner + ") uses the device exclusively (OSStatus " + status + ")");
            }
            CoreAudio.check(status, "AudioOutputUnitStart");
        }

        /**
         * Binds the unit to the device and asks for an I/O buffer of one period.
         */
        private void bind() throws CaptureException {
            var id = arena.allocate(JAVA_INT);
            id.set(JAVA_INT, 0, object);
            CoreAudio.check(CoreAudio.setUnitProperty(handle, CoreAudio.UNIT_CURRENT_DEVICE, CoreAudio.UNIT_SCOPE_GLOBAL, 0, id),
                    "AudioUnitSetProperty(CurrentDevice)");
            requestPeriod();
        }

        /**
         * Binds a voice processing unit: its input element to the device, its output element, whose
         * device is the echo reference, to the default output, rendering silence there; and asks for an
         * I/O buffer of one period.
         */
        private void bindVoice() throws CaptureException {
            var id = arena.allocate(JAVA_INT);
            id.set(JAVA_INT, 0, object);
            CoreAudio.check(CoreAudio.setUnitProperty(handle, CoreAudio.UNIT_CURRENT_DEVICE, CoreAudio.UNIT_SCOPE_GLOBAL, CoreAudio.INPUT_ELEMENT,
                    id), "AudioUnitSetProperty(CurrentDevice input)");
            var output = CoreAudio.intProperty(CoreAudio.SYSTEM_OBJECT, CoreAudio.DEFAULT_OUTPUT_DEVICE, CoreAudio.SCOPE_GLOBAL, 0);
            boundOutput = output;
            if (output != 0) {
                var outputId = arena.allocate(JAVA_INT);
                outputId.set(JAVA_INT, 0, output);
                CoreAudio.check(CoreAudio.setUnitProperty(handle, CoreAudio.UNIT_CURRENT_DEVICE, CoreAudio.UNIT_SCOPE_GLOBAL,
                        CoreAudio.OUTPUT_ELEMENT, outputId), "AudioUnitSetProperty(CurrentDevice output)");
            }
            CoreAudio.check(CoreAudio.setUnitProperty(handle, CoreAudio.UNIT_STREAM_FORMAT, CoreAudio.UNIT_SCOPE_INPUT, CoreAudio.OUTPUT_ELEMENT,
                    CoreAudio.floatFormat(arena, deviceRate, 1)), "AudioUnitSetProperty(StreamFormat output)");
            CoreAudio.check(CoreAudio.setUnitProperty(handle, CoreAudio.UNIT_SET_RENDER_CALLBACK, CoreAudio.UNIT_SCOPE_INPUT,
                    CoreAudio.OUTPUT_ELEMENT, callback(RENDER_CALLBACK)), "AudioUnitSetProperty(SetRenderCallback)");
            requestPeriod();
        }

        private void requestPeriod() {
            var periodFrames = (int) Math.max(1, (long) plan.periodFrames() * deviceRate / plan.sampleRate());
            CoreAudio.setIntProperty(object, CoreAudio.BUFFER_FRAME_SIZE, CoreAudio.SCOPE_GLOBAL, periodFrames);
        }

        /**
         * Builds an {@code AURenderCallbackStruct} pointing at a stub with this unit's key.
         *
         * @param stub the callback's upcall stub
         * @return the 16-byte structure
         */
        private MemorySegment callback(MemorySegment stub) {
            var callback = arena.allocate(ADDRESS, 2);
            callback.setAtIndex(ADDRESS, 0, stub);
            callback.setAtIndex(ADDRESS, 1, MemorySegment.ofAddress(key));
            return callback;
        }

        /**
         * Returns the device's latency plus its safety offset in one direction.
         *
         * @param scope the direction's scope
         * @return the latency in nanoseconds
         */
        private long deviceLatency(int scope) {
            var frames = Math.max(0, CoreAudio.intProperty(object, CoreAudio.LATENCY, scope, 0))
                         + Math.max(0, CoreAudio.intProperty(object, CoreAudio.SAFETY_OFFSET, scope, 0));
            return frames * 1_000_000_000L / Math.max(1, deviceRate);
        }

        /**
         * Returns the latency of the device's I/O buffer as granted.
         *
         * @return the latency in nanoseconds
         */
        private long granted() {
            var frames = CoreAudio.intProperty(object, CoreAudio.BUFFER_FRAME_SIZE, CoreAudio.SCOPE_GLOBAL, plan.periodFrames());
            return frames * 1_000_000_000L / Math.max(1, deviceRate) + deviceLatencyNanos;
        }

        /**
         * Listens to the end of the device and to the changes of its format.
         */
        private void watch() {
            listen(CoreAudio.DEVICE_IS_ALIVE, CoreAudio.SCOPE_GLOBAL);
            listen(CoreAudio.NOMINAL_SAMPLE_RATE, CoreAudio.SCOPE_GLOBAL);
            listen(CoreAudio.STREAM_CONFIGURATION, scope());
        }

        private void listen(int selector, int scope) {
            var address = CoreAudio.address(arena, selector, scope);
            if (CoreAudio.addListener(object, address, DEVICE_LISTENER, MemorySegment.ofAddress(key)) == 0) {
                listened.add(address);
            }
        }

        /**
         * Stops and disposes the unit; called once.
         */
        private void release() {
            retired = true;
            if (playback) {
                playing(this, false);
            }
            REGISTRY.unregister(key);
            for (var address : listened) {
                CoreAudio.removeListener(object, address, DEVICE_LISTENER, MemorySegment.ofAddress(key));
            }
            if (systemListened != null) {
                CoreAudio.removeListener(CoreAudio.SYSTEM_OBJECT, systemListened, DEVICE_LISTENER, MemorySegment.ofAddress(key));
            }
            if (!ObjC.isNull(handle)) {
                CoreAudio.stop(handle);
                CoreAudio.uninitialize(handle);
                CoreAudio.dispose(handle);
            }
            arena.close();
        }

        /**
         * Pulls and delivers one captured buffer; called on the I/O thread.
         *
         * @param flags the action flags of the callback
         * @param timestamp the timestamp of the callback
         * @param frames the number of frames captured
         */
        private void input(MemorySegment flags, MemorySegment timestamp, int frames) {
            var session = captureSession;
            if (session == null || retired || frames <= 0 || frames > capacity) {
                return;
            }
            var channels = plan.channels();
            bufferList.set(JAVA_INT, 0, 1);
            bufferList.set(JAVA_INT, 8, channels);
            bufferList.set(JAVA_INT, 12, frames * 4 * channels);
            bufferList.set(ADDRESS, 16, nativeBuffer);
            if (CoreAudio.render(handle, flags, timestamp, CoreAudio.INPUT_ELEMENT, frames, bufferList) != 0) {
                return;
            }
            var count = frames * channels;
            if (samples.length < count) {
                samples = new float[count];
            }
            MemorySegment.copy(nativeBuffer, JAVA_FLOAT, 0, samples, 0, count);
            var host = timestamp.reinterpret(CoreAudio.TIMESTAMP_SIZE).get(JAVA_LONG, CoreAudio.TIMESTAMP_HOST_TIME);
            var age = Math.max(0, CoreAudio.hostNanos() - CoreAudio.hostToNanos(host));
            var captured = System.nanoTime() - age - deviceLatencyNanos;
            if (converter.identity()) {
                session.deliver(samples, frames, captured);
            } else {
                var produced = converter.convert(samples, frames);
                session.deliver(converter.output(), produced, converter.outputNanos(captured));
            }
        }

        /**
         * Fills one output buffer from the session, or with silence for a retired unit and for the output element of a
         * voice processing capture; called on the I/O thread.
         *
         * @param flags the action flags of the callback
         * @param timestamp the timestamp of the callback
         * @param frames the number of frames wanted
         * @param data the {@code AudioBufferList} to fill
         */
        private void output(MemorySegment flags, MemorySegment timestamp, int frames, MemorySegment data) {
            if (!playback || retired) {
                silence(flags, data);
                return;
            }
            var session = playbackSession;
            if (session == null || frames <= 0) {
                return;
            }
            var channels = plan.channels();
            var count = frames * channels;
            if (samples.length < count) {
                samples = new float[count];
            }
            if (late(timestamp, frames)) {
                restart();
            }
            if (++buffers == STALL[0] && STALL[1] > 0) {
                hold(STALL[1]);
            }
            session.render(samples, frames);
            heard(frames, channels);
            var list = data.reinterpret(CoreAudio.BUFFER_LIST_SIZE);
            if (list.get(JAVA_INT, 0) < 1) {
                return;
            }
            var bytes = Math.min(list.get(JAVA_INT, 12), count * 4);
            var target = list.get(ADDRESS, 16).reinterpret(bytes);
            SampleCodec.encode(AudioSampleFormat.FLOAT32, samples, 0, target, bytes / 4);
            var host = timestamp.reinterpret(CoreAudio.TIMESTAMP_SIZE).get(JAVA_LONG, CoreAudio.TIMESTAMP_HOST_TIME);
            var untilOutput = CoreAudio.hostToNanos(host) - CoreAudio.hostNanos();
            session.reportDeviceDelay(untilOutput + plan.nanos(frames) + deviceLatencyNanos);
        }

        /**
         * Follows whether the output buffers hold sound: {@link #soundSinceNanos} and {@link #renderedNanos}. Called
         * on the I/O thread.
         *
         * @param frames the frames of the buffer, in {@link #samples}
         * @param channels the channels of a frame
         */
        private void heard(int frames, int channels) {
            var zeros = 0;
            var sound = frames > 0;
            for (var f = 0; f < frames && sound; f++) {
                var zero = true;
                for (int c = 0, i = f * channels; c < channels; c++, i++) {
                    if (samples[i] != 0f) {
                        zero = false;
                        break;
                    }
                }
                zeros = zero ? zeros + 1 : 0;
                sound = zeros < 2;
            }
            var now = System.nanoTime();
            renderedNanos = now;
            if (!sound) {
                soundSinceNanos = -1;
            } else if (soundSinceNanos < 0) {
                soundSinceNanos = now;
            }
        }

        /**
         * Returns whether the sample time of an output buffer jumped: the I/O cycle before it came late, and the
         * device skipped ahead. Called on the I/O thread.
         *
         * @param timestamp the timestamp of the buffer
         * @param frames the frames of the buffer
         * @return whether the unit should start again
         */
        private boolean late(MemorySegment timestamp, int frames) {
            rendered++;
            var stamp = timestamp.reinterpret(CoreAudio.TIMESTAMP_SIZE);
            var flags = stamp.get(JAVA_INT, TIMESTAMP_FLAGS);
            var jumped = false;
            if ((flags & SAMPLE_TIME_VALID) != 0) {
                var sampleTime = stamp.get(JAVA_DOUBLE, 0);
                jumped = nextSampleTime >= 0 && sampleTime != nextSampleTime;
                nextSampleTime = sampleTime + frames;
            } else if ((flags & HOST_TIME_VALID) != 0) {
                // the buffer's time of output, which moves on by the buffer unless the device skipped ahead
                var hostNanos = CoreAudio.hostToNanos(stamp.get(JAVA_LONG, CoreAudio.TIMESTAMP_HOST_TIME));
                var duration = plan.nanos(frames);
                jumped |= nextHostNanos >= 0 && Math.abs(hostNanos - nextHostNanos) > Math.max(2_000_000, duration / 2);
                nextHostNanos = hostNanos + duration;
            }
            return jumped && rendered > 2 && System.nanoTime() - restartedNanos > MIN_RESTART_INTERVAL_NANOS;
        }

        /**
         * Asks the control thread ({@link CoreAudioControl}) to stop and start the unit, unless a restart is under way.
         * After a late I/O cycle of a playing client, a process tap of the device (CoreAudioTap) may go on reading the
         * client's audio ahead of what the client wrote, for as long as the client runs, so the tap hears each buffer's
         * end as zeros, or nothing; the device itself plays the client's audio whole. A tap started again stays
         * misaligned (the reference recorder, .github/scripts/tap-reference.swift, with Apple's APIs only); a start of
         * the client aligns them again. (A new unit started before this one stops instead, which keeps the device
         * running, left 11 of 373 soak reports broken against 1 of 360: both units took the session's audio; a silent
         * client of this process that kept the device running meanwhile left 20 of 740 broken against none, as the
         * misalignment follows the process's I/O, which then never stops: tap soak 50505475230.) A unit does not
         * restart within {@link #CHANGE_QUIET_NANOS} of a change of its device, nor once the device has another
         * format: a restart while the device changes its rate left a tap of it without callbacks (tap soak
         * 50470094266). Called on an I/O thread.
         *
         * @return whether a restart was started
         */
        private boolean restart() {
            if (System.nanoTime() - changedNanos < CHANGE_QUIET_NANOS || !restarting.compareAndSet(false, true)) {
                return false;
            }
            CoreAudioControl.wake();
            return true;
        }

        /**
         * Runs a restart that {@link #restart()} asked for; called on the control thread ({@link CoreAudioControl}).
         */
        private void restartNow() {
            try {
                synchronized (unitLock) {
                    if (retired || unit != this || stopped.get() || System.nanoTime() - changedNanos < CHANGE_QUIET_NANOS
                        || outdated()) {
                        return;
                    }
                    CoreAudio.stop(handle);
                    // the I/O thread does not run until the start
                    nextSampleTime = -1;
                    nextHostNanos = -1;
                    rendered = 0;
                    soundSinceNanos = -1;
                    restartedNanos = System.nanoTime();
                    start();
                    RESTARTS.incrementAndGet();
                }
            } catch (CaptureException failure) {
                fail(failure);
            } finally {
                restarting.set(false);
            }
        }
    }

    /**
     * Returns the restarts of playback units after a late output buffer, of every stream so far. For the tests only.
     *
     * @return the restarts
     */
    static long restarts() {
        return RESTARTS.get();
    }

    /**
     * Returns the restarts of playback units that a tap asked for, of every stream so far. For the tests only.
     *
     * @return the restarts
     */
    static long realigns() {
        return REALIGNS.get();
    }

    /**
     * Returns whether a playback unit of this process on a device has played sound without a pause since a time and
     * still plays: every buffer it filled since then had no two frames in a row of exact zeros. A tap of the device
     * that hears this process must then hear sound all along too. Called on a tap's I/O thread; allocates nothing.
     *
     * @param object the device's audio object
     * @param sinceNanos the time, from {@link System#nanoTime()}
     * @return whether such a unit plays
     */
    static boolean heard(int object, long sinceNanos) {
        var now = System.nanoTime();
        for (var unit : playing) {
            var since = unit.soundSinceNanos;
            if (unit.object == object && !unit.retired && since >= 0 && since <= sinceNanos
                && now - unit.renderedNanos < PLAYING_NANOS) {
                return true;
            }
        }
        return false;
    }

    /**
     * Has the control thread stop and start the playback units of this process on a device that play
     * sound, unless one restarted less than {@link #MIN_RESTART_INTERVAL_NANOS} ago: a tap of the device hears
     * nothing of them, or each block's end as zeros. After an I/O cycle of a playing client that came late, a process
     * tap may go on reading that client's audio ahead of what the client wrote, for as long as the client runs; a
     * start of the client aligns them again, a start of the tap does not. Called on a tap's I/O thread.
     *
     * @param object the device's audio object
     * @return the units asked to restart
     */
    static int realign(int object) {
        var now = System.nanoTime();
        var asked = 0;
        for (var unit : playing) {
            if (unit.object == object && !unit.retired && unit.soundSinceNanos >= 0
                && now - unit.restartedNanos > MIN_RESTART_INTERVAL_NANOS && unit.restart()) {
                REALIGNS.incrementAndGet();
                asked++;
            }
        }
        return asked;
    }

    /**
     * Holds up the calling thread, for {@link #STALL}.
     *
     * @param millis the milliseconds
     */
    private static void hold(long millis) {
        var end = System.nanoTime() + millis * 1_000_000L;
        for (var left = millis * 1_000_000L; left > 0; left = end - System.nanoTime()) {
            LockSupport.parkNanos(left);
        }
    }

    /**
     * Parses the value of {@code smalt.capture.playback.stall}.
     *
     * @param value {@code buffer:milliseconds}, or anything else for none
     * @return the buffer and the milliseconds, both {@code 0} for none
     */
    private static long[] stall(String value) {
        var parts = value.split(":");
        try {
            return parts.length == 2 ? new long[]{Long.parseLong(parts[0].strip()), Long.parseLong(parts[1].strip())} : new long[2];
        } catch (NumberFormatException exception) {
            return new long[2];
        }
    }

    /**
     * Adds a playback unit to {@link #playing}, or removes it.
     *
     * @param unit the playback unit to add or remove
     * @param add whether to add it
     */
    private static void playing(Unit unit, boolean add) {
        synchronized (PLAYING_LOCK) {
            var units = new ArrayList<>(List.of(playing));
            if (add) {
                units.add(unit);
            } else {
                units.remove(unit);
            }
            playing = units.toArray(Unit[]::new);
        }
    }

    /**
     * Fills every buffer of an {@code AudioBufferList} with zeros and flags it as silence.
     *
     * @param flags the action flags of the callback
     * @param data the {@code AudioBufferList}
     */
    private static void silence(MemorySegment flags, MemorySegment data) {
        if (data.address() == 0) {
            return;
        }
        var count = data.reinterpret(4).get(JAVA_INT, 0);
        var list = data.reinterpret(8 + 16L * count);
        for (var i = 0; i < count; i++) {
            var bytes = list.get(JAVA_INT, 8 + 16L * i + 4);
            var target = list.get(ADDRESS, 8 + 16L * i + 8);
            if (target.address() != 0 && bytes > 0) {
                target.reinterpret(bytes).fill((byte) 0);
            }
        }
        if (flags.address() != 0) {
            var action = flags.reinterpret(4);
            action.set(JAVA_INT, 0, action.get(JAVA_INT, 0) | OUTPUT_IS_SILENCE);
        }
    }

    /**
     * Implements the input callback.
     *
     * @param reference the unit's key
     * @param flags the action flags
     * @param bus the element
     * @param frames the frames captured
     * @param data {@code NULL} for an input callback
     * @return {@code noErr}
     */
    private static int onInput(MemorySegment reference, MemorySegment flags, MemorySegment timestamp, int bus, int frames, MemorySegment data) {
        try {
            var unit = REGISTRY.lookup(reference.address(), Unit.class);
            if (unit != null) {
                unit.input(flags, timestamp, frames);
            }
        } catch (Throwable ignored) {
            // an upcall must never throw into CoreAudio's I/O thread
        }
        return 0;
    }

    /**
     * Implements the render callback.
     *
     * @param reference the unit's key
     * @param flags the action flags
     * @param bus the element
     * @param frames the frames wanted
     * @param data the buffers to fill
     * @return {@code noErr}
     */
    private static int onRender(MemorySegment reference, MemorySegment flags, MemorySegment timestamp, int bus, int frames, MemorySegment data) {
        try {
            var unit = REGISTRY.lookup(reference.address(), Unit.class);
            if (unit != null) {
                unit.output(flags, timestamp, frames, data);
            }
        } catch (Throwable ignored) {
            // an upcall must never throw into CoreAudio's I/O thread
        }
        return 0;
    }

    /**
     * Implements the listener of the device's properties.
     *
     * @param object the device
     * @param count the number of changed properties
     * @param addresses the changed properties
     * @param client the unit's key
     * @return {@code noErr}
     */
    private static int onDeviceChanged(int object, int count, MemorySegment addresses, MemorySegment client) {
        try {
            var unit = REGISTRY.lookup(client.address(), Unit.class);
            if (unit != null) {
                unit.changed();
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
     * @param render whether the stub has the {@code AURenderCallback} signature rather than the
     * property listener one
     * @return the stub, in process-lifetime memory
     */
    private static MemorySegment stub(String name, MethodType type, boolean render) {
        try {
            var handle = MethodHandles.lookup().findStatic(CoreAudioStream.class, name, type);
            return Native.LINKER.upcallStub(handle, render ? CoreAudio.RENDER_CALLBACK : CoreAudio.PROPERTY_LISTENER, Arena.global());
        } catch (ReflectiveOperationException exception) {
            throw new IllegalStateException(exception);
        }
    }
}

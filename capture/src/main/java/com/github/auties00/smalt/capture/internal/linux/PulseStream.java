package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.audio.AudioCaptureSession;
import com.github.auties00.smalt.capture.audio.AudioDevice;
import com.github.auties00.smalt.capture.audio.AudioPlaybackSession;
import com.github.auties00.smalt.capture.audio.AudioSampleFormat;
import com.github.auties00.smalt.capture.audio.AudioStreamOptions;
import com.github.auties00.smalt.capture.audio.VoiceProcessingState;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.PumpThread;
import com.github.auties00.smalt.capture.internal.audio.BluetoothHeadset;
import com.github.auties00.smalt.capture.internal.audio.DeviceEngine;
import com.github.auties00.smalt.capture.internal.audio.RingCaptureSession;
import com.github.auties00.smalt.capture.internal.audio.RingPlaybackSession;
import com.github.auties00.smalt.capture.internal.audio.SampleCodec;
import com.github.auties00.smalt.capture.internal.audio.StreamPlan;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/**
 * Streams a sink or a source of the PulseAudio-protocol sound server, on a dedicated platform thread.
 *
 * <p>A capture records a source, which may be the monitor source of a sink: that is the loopback
 * of the sink, the mix the server plays on it. Samples travel as 32-bit floats at the session's
 * rate and channel count, converted by the server. A recording asks for one period per fragment
 * ({@code fragsize}), a playback keeps about the session's latency queued ({@code tlength}); the
 * server's latency report ({@code pa_stream_get_latency}) times the captured frames and the
 * playback delay, as an echo canceller needs.
 *
 * <p>A stream of a named sink or source never continues on another, which could be a microphone in place of a
 * monitor, or the speakers in place of a headset. PulseAudio neither moves it nor lets the user move it
 * ({@code PA_STREAM_DONT_MOVE}), and ends it when its device goes away; PipeWire's session manager links it to
 * its target only ({@link #ONLY_TARGET}). Since session managers differ, the thread also checks what the stream
 * is connected to ({@link PulseDevices#serves}) when it opens, when the server moves it and after every change
 * of the devices, before it reads on. A stream of a default device follows the default.
 *
 * <p>The one exception is a playback on a Bluetooth headset. Its card keeps one sink per profile, so the sink goes
 * away when the headset's microphone opens or closes, and the server ends the stream since it may not move. The
 * thread then suspends the session, waits for another sink with the headset's hardware address
 * ({@link PulseDevices#headsetSink}) and connects a new stream of the same format to it, which the server converts to
 * the sink's. The session ends when no such sink appears in time, and when the server ended the stream of a sink it
 * still has, which is no switch.
 *
 * <p>A capture with voice processing has the stream properties {@code media.role=phone} and
 * {@code filter.want=echo-cancel}: a PulseAudio server with {@code module-filter-heuristics} and
 * {@code module-filter-apply} (both in its default configuration) then moves the stream to an
 * {@code echo-cancel} filter of the source, cancelling the echo of the sink paired with it, and a
 * server without them records the source unprocessed. Such a stream can be moved, so a move to anything but a
 * filter of its source ends the session. PipeWire's server has no such filter: there the session records the source
 * of an echo canceller of its own ({@link PipeWireEchoCancel}), which processes the session's source (for a default
 * device, the default source when the session opens) and stays on it as a stream of a named device does; when the
 * canceller cannot load, the source is recorded unprocessed.
 *
 * <p>Every check of the device also tells the session of a voice capture whether the source the stream records is an
 * echo canceller ({@link PulseDevices#voiceProcessing}), so that a move of the stream onto or off a filter, by the
 * server or by the user, reaches {@link AudioCaptureSession#voiceProcessing()}.
 */
final class PulseStream implements DeviceEngine, Runnable {
    /**
     * The stream properties that tell PipeWire's session manager to use no target but the one named
     * ({@link PipeWire#ONLY_TARGET}); PulseAudio ignores them.
     */
    static final Map<String, String> ONLY_TARGET = Map.of("node.dont-reconnect", "true", "node.dont-fallback", "true",
            "node.dont-move", "true");

    /**
     * The stream properties of a voice capture.
     */
    private static final Map<String, String> VOICE_PROPERTIES = Map.of("media.role", "phone", "filter.want", "echo-cancel");

    /**
     * How long opening may take before it fails.
     */
    private static final Duration OPEN_TIMEOUT = Duration.ofSeconds(10);

    /**
     * How long a stop waits for the thread.
     */
    private static final Duration STOP_TIMEOUT = Duration.ofSeconds(3);

    /**
     * How long PipeWire may refuse a device it lists: its session manager prepares a device plugged in just now
     * while the stream already connects.
     */
    private static final long DEVICE_TIMEOUT_NANOS = 3_000_000_000L;

    /**
     * How long the source of an echo canceller may take to appear on the server.
     */
    private static final long ECHO_TIMEOUT_NANOS = 3_000_000_000L;

    /**
     * The pause before the stream connects again to such a device, in milliseconds.
     */
    private static final int DEVICE_RETRY_MILLIS = 50;

    /**
     * How long the sink of a headset may outlive the stream the server ended because of its removal.
     */
    private static final long REMOVAL_TIMEOUT_NANOS = 1_000_000_000L;

    /**
     * The pause between two looks at a stream that connects to a headset's new sink, in milliseconds.
     */
    private static final int CONNECT_POLL_MILLIS = 5;

    /**
     * The rate of a device that reports none.
     */
    private static final int DEFAULT_RATE = 48_000;

    /**
     * The channel count of a device that reports none.
     */
    private static final int DEFAULT_CHANNELS = 2;

    /**
     * Whether the stream plays.
     */
    private final boolean playback;

    /**
     * The device the session reports.
     */
    private final AudioDevice device;

    /**
     * The server's name of the sink or source streamed, or of a default one; changed by the thread only, to the
     * name of the same headset's new sink or to the source of the session's echo canceller.
     */
    private String target;

    /**
     * Whether the session opened with the name of one device rather than a default one.
     */
    private final boolean named;

    /**
     * The device's sample rate.
     */
    private final int nativeRate;

    /**
     * The device's channel count.
     */
    private final int nativeChannels;

    /**
     * The stream options.
     */
    private final AudioStreamOptions options;

    /**
     * The streaming thread.
     */
    private final PumpThread pump;

    /**
     * Guards {@link #server} between {@link #stop()}, which wakes the thread through the connection's
     * loop, and the thread's release of the connection.
     */
    private final Object serverLock = new Object();

    /**
     * Whether {@link #stop()} was called or the opener gave up.
     */
    private volatile boolean stopping;

    /**
     * Whether the server's devices changed since the stream's was last checked.
     */
    private volatile boolean changed;

    /**
     * The connection, set by the thread before the opener returns and cleared before it is closed;
     * guarded by {@link #serverLock} where another thread reads it.
     */
    private volatile PulseServer server;

    /**
     * The capture session, set by the thread before the opener returns.
     */
    private volatile RingCaptureSession captureSession;

    /**
     * The playback session, set by the thread before the opener returns.
     */
    private volatile RingPlaybackSession playbackSession;

    /**
     * The stream geometry.
     */
    private StreamPlan plan;

    /**
     * The {@code pa_stream}; owned by the thread.
     */
    private MemorySegment stream = MemorySegment.NULL;

    /**
     * The index of the sink or source the stream was connected to when it was last checked; owned by the thread.
     */
    private int connectedIndex;

    /**
     * The hardware address of the Bluetooth headset played on, or {@code null}; owned by the thread.
     */
    private String headset;

    /**
     * The profile switches of the headset; owned by the thread.
     */
    private final BluetoothHeadset switches = new BluetoothHeadset();

    /**
     * Whether {@link #connectedIndex} was a listed sink when the stream connected, so that its absence means the sink
     * was removed; owned by the thread.
     */
    private boolean indexed;

    /**
     * The echo canceller of a capture with voice processing on PipeWire's server, whose source {@link #target} then
     * names, or {@code null}; owned by the thread.
     */
    private PipeWireEchoCancel echo;

    /**
     * Whether an echo canceller processes what the stream records, as the last check of the device found; owned by the
     * thread.
     */
    private VoiceProcessingState voice = VoiceProcessingState.OFF;

    /**
     * Describes a stream.
     */
    private PulseStream(boolean playback, AudioDevice device, String target, int nativeRate, int nativeChannels,
                        AudioStreamOptions options) {
        this.playback = playback;
        this.device = device;
        this.target = target;
        this.named = !PulseDevices.isDefault(target);
        this.nativeRate = nativeRate > 0 ? nativeRate : DEFAULT_RATE;
        this.nativeChannels = nativeChannels > 0 ? nativeChannels : DEFAULT_CHANNELS;
        this.options = options;
        this.pump = new PumpThread(playback ? "smalt-pulse-playback" : "smalt-pulse-capture", Thread.MAX_PRIORITY);
    }

    /**
     * Records a source, with the server's voice processing when the options ask for it.
     *
     * @param device the device the session reports: the input, or the output whose monitor is recorded
     * @param source the server's name of the source, or {@link Pulse#DEFAULT_SOURCE} or {@link Pulse#DEFAULT_MONITOR}
     * @param rate the source's sample rate, or {@code 0}
     * @param channels the source's channel count, or {@code 0}
     * @param options the stream options
     * @return the session
     * @throws CaptureException if the server refuses the stream
     * @throws InterruptedException if the thread is interrupted while it waits for the device
     */
    static AudioCaptureSession openCapture(AudioDevice device, String source, int rate, int channels, AudioStreamOptions options)
            throws CaptureException, InterruptedException {
        return start(new PulseStream(false, device, source, rate, channels, options)).captureSession;
    }

    /**
     * Plays to a sink.
     *
     * @param device the output
     * @param sink the server's name of the sink
     * @param rate the sink's sample rate, or {@code 0}
     * @param channels the sink's channel count, or {@code 0}
     * @param options the stream options
     * @return the session
     * @throws CaptureException if the server refuses the stream
     * @throws InterruptedException if the thread is interrupted while it waits for the device
     */
    static AudioPlaybackSession openPlayback(AudioDevice.Output device, String sink, int rate, int channels,
                                             AudioStreamOptions options) throws CaptureException, InterruptedException {
        return start(new PulseStream(true, device, sink, rate, channels, options)).playbackSession;
    }

    /**
     * Starts the thread and waits until the stream is open.
     */
    private static PulseStream start(PulseStream stream) throws CaptureException, InterruptedException {
        if (!Pulse.available() || !Pulse.streamsAvailable()) {
            throw new CaptureException.Unsupported("pulseaudio", "the sound server's devices need libpulse.so.0 with its"
                    + " asynchronous stream API");
        }
        stream.pump.start(stream);
        stream.pump.awaitOpen(OPEN_TIMEOUT, "the audio device " + stream.device.name(), stream::stop);
        return stream;
    }

    @Override
    public void stop() {
        stopping = true;
        if (!pump.isCurrentThread()) {
            synchronized (serverLock) {
                var current = server;
                if (current != null) {
                    Pulse.lock(current.mainloop());
                    try {
                        Pulse.signal(current.mainloop());
                    } finally {
                        Pulse.unlock(current.mainloop());
                    }
                }
            }
        }
        pump.join(STOP_TIMEOUT);
    }

    @Override
    public void run() {
        try (var arena = Arena.ofConfined()) {
            try {
                open();
            } catch (Throwable exception) {
                pump.failOpen(exception);
                return;
            } finally {
                pump.markOpen();
            }
            if (stopping) {
                return;
            }
            try {
                if (playback) {
                    play(arena);
                } else {
                    capture(arena);
                }
            } catch (Throwable exception) {
                fail(exception);
            }
        } finally {
            release();
        }
    }

    /**
     * Connects, opens the stream and creates the session.
     */
    private void open() throws CaptureException, InterruptedException {
        var connection = PulseServer.connect();
        if (connection == null) {
            throw named ? new CaptureException.DeviceUnavailable("no PulseAudio or PipeWire sound server answers for the audio device "
                    + device.name())
                    : new CaptureException.Unsupported("pulseaudio", "this capture needs a PulseAudio or PipeWire sound server,"
                    + " and none answers");
        }
        synchronized (serverLock) {
            server = connection;
        }
        plan = StreamPlan.resolve(options, nativeRate, nativeChannels);
        if (options.voiceProcessing() && !playback) {
            cancelEcho(connection);
        }
        if (pinned() && !connection.subscribe(this::onChange)) {
            throw Pulse.failure("pa_context_subscribe", "cannot follow the devices of the sound server", connection.error());
        }
        var deadline = System.nanoTime() + DEVICE_TIMEOUT_NANOS;
        while (true) {
            try {
                connect(connection, false);
                checkDevice();
                break;
            } catch (CaptureException.DeviceFailure | CaptureException.DeviceUnavailable refused) {
                if (stopping || System.nanoTime() >= deadline || !preparing(connection)) {
                    throw refused;
                }
            }
            disconnect(connection);
            Thread.sleep(DEVICE_RETRY_MILLIS);
        }
        if (named && playback) {
            var snapshot = connection.snapshot();
            if (snapshot != null) {
                headset = PulseDevices.headsetOf(snapshot, target);
                indexed = PulseDevices.listsSink(snapshot, connectedIndex);
            }
        }
        var granted = playback ? plan.latencyNanos() : plan.nanos(plan.periodFrames());
        if (playback) {
            var session = new RingPlaybackSession((AudioDevice.Output) device, plan);
            session.attach(this, granted);
            playbackSession = session;
        } else {
            var session = new RingCaptureSession(device, plan);
            session.voiceProcessing(voice);
            session.attach(this, granted);
            captureSession = session;
        }
    }

    /**
     * Returns whether the stream stays on the one device {@link #target} names: a named device, or the source of an
     * echo canceller.
     */
    private boolean pinned() {
        return named || echo != null;
    }

    /**
     * Records the source of an echo canceller of the session's own ({@link PipeWireEchoCancel}) on PipeWire's server,
     * once the server lists it; the source is recorded unprocessed when the server is another, when the canceller
     * cannot load, or when its source does not appear in time.
     *
     * @throws InterruptedException if the thread is interrupted while it waits for the canceller's source
     */
    private void cancelEcho(PulseServer connection) throws InterruptedException {
        var snapshot = connection.snapshot();
        var input = snapshot == null ? null : PipeWireEchoCancel.input(snapshot, target);
        var loaded = input == null ? null : PipeWireEchoCancel.load(input);
        if (loaded == null) {
            return;
        }
        echo = loaded;
        var deadline = System.nanoTime() + ECHO_TIMEOUT_NANOS;
        while (true) {
            var current = connection.snapshot();
            if (current != null && PulseDevices.lists(current, false, loaded.source())) {
                target = loaded.source();
                return;
            }
            if (stopping || System.nanoTime() >= deadline) {
                echo = null;
                loaded.close();
                return;
            }
            Thread.sleep(DEVICE_RETRY_MILLIS);
        }
    }

    /**
     * Returns whether the server lists the device it refused, whose session manager may still be preparing it.
     */
    private boolean preparing(PulseServer connection) {
        var snapshot = pinned() ? connection.snapshot() : null;
        return snapshot != null && snapshot.server().contains("PipeWire") && PulseDevices.lists(snapshot, playback, target);
    }

    /**
     * Creates the stream, connects it and waits until it is ready.
     *
     * @param following whether the session waits for its headset, whose timeout then ends the wait; that of the opener
     * does otherwise
     */
    private void connect(PulseServer connection, boolean following) throws CaptureException, InterruptedException {
        var mainloop = connection.mainloop();
        var properties = new HashMap<String, String>();
        var flags = Pulse.STREAM_ADJUST_LATENCY | Pulse.STREAM_INTERPOLATE_TIMING | Pulse.STREAM_AUTO_TIMING_UPDATE;
        if (pinned()) {
            properties.putAll(ONLY_TARGET);
            if (!options.voiceProcessing()) {
                flags |= Pulse.STREAM_DONT_MOVE;
            }
        }
        if (options.voiceProcessing()) {
            properties.putAll(VOICE_PROPERTIES);
        }
        var frameBytes = plan.channels() * AudioSampleFormat.FLOAT32.bytes();
        var bufferBytes = (int) Math.min(Integer.MAX_VALUE / 2, (playback
                ? StreamPlan.frames(Duration.ofNanos(plan.latencyNanos()), plan.sampleRate())
                : plan.periodFrames()) * (long) frameBytes);
        Pulse.lock(mainloop);
        try {
            stream = Pulse.streamNew(connection.context(), playback ? "playback" : "capture", plan.sampleRate(), plan.channels(), properties);
            if (stream.equals(MemorySegment.NULL)) {
                throw failure("pa_stream_new_with_proplist", "cannot create a stream on the sound server");
            }
            Pulse.setStreamCallbacks(stream, PulseRecorder.STATE_CALLBACK, PulseRecorder.READY_CALLBACK, mainloop);
            var refused = Pulse.connectStream(stream, playback, target, Math.max(frameBytes, bufferBytes), flags) < 0;
            while (!refused && Pulse.streamState(stream) != Pulse.STREAM_READY) {
                refused = stopping || ended() || following && switches.expired(System.nanoTime());
                if (!refused && !following) {
                    Pulse.await(mainloop);
                } else if (!refused) {
                    Pulse.unlock(mainloop);
                    try {
                        Thread.sleep(CONNECT_POLL_MILLIS);
                    } finally {
                        Pulse.lock(mainloop);
                    }
                }
            }
            if (refused) {
                throw failure(playback ? "pa_stream_connect_playback" : "pa_stream_connect_record", "the sound server refused to "
                        + (playback ? "play on " : "record ") + target);
            }
        } finally {
            Pulse.unlock(mainloop);
        }
    }

    /**
     * Returns whether the server ended the stream; called with the loop's lock held.
     */
    private boolean ended() {
        var state = Pulse.streamState(stream);
        return state == Pulse.STREAM_FAILED || state == Pulse.STREAM_TERMINATED;
    }

    /**
     * Returns whether the stream may no longer be on the device it was last checked on; called with the loop's
     * lock held.
     */
    private boolean unchecked() {
        return changed || Pulse.deviceIndex(stream) != connectedIndex;
    }

    /**
     * Checks that the stream is on the device it was opened for, and tells the session of a voice capture whether that
     * device is an echo canceller; called without the loop's lock.
     *
     * @throws CaptureException.DeviceUnavailable if the device is gone, or the server moved the stream to another
     * @throws CaptureException.DeviceFailure if the server closed the connection
     */
    private void checkDevice() throws CaptureException.DeviceFailure, CaptureException.DeviceUnavailable {
        var mainloop = server.mainloop();
        String connected;
        changed = false;
        Pulse.lock(mainloop);
        try {
            connectedIndex = Pulse.deviceIndex(stream);
            connected = Pulse.deviceName(stream);
        } finally {
            Pulse.unlock(mainloop);
        }
        var snapshot = server.snapshot();
        if (snapshot == null) {
            throw new CaptureException.DeviceFailure("pa_context_get_server_info",
                    "the sound server of " + device.name() + " closed the connection");
        }
        if (pinned() && !PulseDevices.lists(snapshot, playback, target) || indexed && !PulseDevices.listsSink(snapshot, connectedIndex)
                || echo != null && !PulseDevices.lists(snapshot, false, echo.input().source())) {
            throw new CaptureException.DeviceUnavailable("the audio device " + device.name() + " was removed");
        }
        if (!PulseDevices.serves(snapshot, playback, connected, target)) {
            throw new CaptureException.DeviceUnavailable("the sound server moved the stream of the audio device " + device.name()
                    + " to " + connected);
        }
        if (!playback && options.voiceProcessing()) {
            voice = PulseDevices.voiceProcessing(snapshot, connected);
            var session = captureSession;
            if (session != null) {
                session.voiceProcessing(voice);
            }
        }
    }

    /**
     * Runs {@link #checkDevice()} if needed; called with the loop's lock held, which it releases meanwhile.
     *
     * @return whether the stream was checked, so that its state must be read again
     */
    private boolean recheck() throws CaptureException.DeviceFailure, CaptureException.DeviceUnavailable {
        if (!unchecked()) {
            return false;
        }
        var mainloop = server.mainloop();
        Pulse.unlock(mainloop);
        try {
            checkDevice();
        } finally {
            Pulse.lock(mainloop);
        }
        return true;
    }

    /**
     * Records fragments until the session stops.
     */
    private void capture(Arena arena) throws CaptureException {
        var session = captureSession;
        var mainloop = server.mainloop();
        var channels = plan.channels();
        var frameBytes = channels * AudioSampleFormat.FLOAT32.bytes();
        var data = arena.allocate(ADDRESS);
        var size = arena.allocate(JAVA_LONG);
        var samples = new float[plan.periodFrames() * channels];
        Pulse.lock(mainloop);
        try {
            while (!stopping && !session.stopped()) {
                if (recheck()) {
                    continue;
                }
                if (ended() || Pulse.peek(stream, data, size) < 0) {
                    throw failure("pa_stream_peek", "the audio device " + device.name() + " failed");
                }
                var bytes = size.get(JAVA_LONG, 0);
                if (bytes <= 0) {
                    Pulse.await(mainloop);
                    continue;
                }
                var now = System.nanoTime();
                var latency = Pulse.latency(stream);
                var frames = (int) (bytes / frameBytes);
                var count = frames * channels;
                if (samples.length < count) {
                    samples = new float[count];
                }
                var fragment = data.get(ADDRESS, 0);
                if (fragment.equals(MemorySegment.NULL)) {
                    Arrays.fill(samples, 0, count, 0.0f);
                } else {
                    SampleCodec.decode(AudioSampleFormat.FLOAT32, fragment.reinterpret(bytes), samples, 0, count);
                }
                Pulse.drop(stream);
                session.deliver(samples, frames, now - (latency < 0 ? plan.nanos(frames) : latency * 1_000));
            }
        } finally {
            Pulse.unlock(mainloop);
        }
    }

    /**
     * Plays until the session stops, on the next sink of a headset that switched its profile.
     */
    private void play(Arena arena) throws CaptureException, InterruptedException {
        while (!stopping && !playbackSession.stopped()) {
            try {
                playPeriods(arena);
            } catch (CaptureException.DeviceUnavailable | CaptureException.DeviceFailure lost) {
                if (headset == null) {
                    throw lost;
                }
                follow(lost);
            }
        }
    }

    /**
     * Connects to the sink the headset has after its profile switch, or returns when the session stops.
     *
     * @param lost why the stream ended
     * @throws CaptureException if the headset's sink was not removed, or no other appears in time: {@code lost}
     * @throws InterruptedException if the thread is interrupted while it waits for the headset
     */
    private void follow(CaptureException lost) throws CaptureException, InterruptedException {
        var session = playbackSession;
        var removed = indexed ? connectedIndex : -1;
        var since = System.nanoTime();
        switches.lost(since);
        session.suspend();
        indexed = false;
        disconnect(server);
        while (!stopping && !session.stopped()) {
            var snapshot = server.snapshot();
            var now = System.nanoTime();
            if (snapshot == null || switches.expired(now)) {
                throw lost;
            }
            if (PulseDevices.listsSink(snapshot, removed)) {
                if (now - since >= REMOVAL_TIMEOUT_NANOS) {
                    throw lost;
                }
            } else {
                var sink = PulseDevices.headsetSink(snapshot, headset, target);
                if (sink.isPresent() && reconnect(sink.get())) {
                    switches.playing(System.nanoTime());
                    session.resume(plan.latencyNanos());
                    return;
                }
            }
            Thread.sleep(BluetoothHeadset.RETRY_MILLIS);
        }
    }

    /**
     * Connects to a sink of the headset, which the session manager may still be preparing or may remove again.
     *
     * @param sink the server's name of the sink
     * @return whether the stream plays on a sink of the headset
     */
    private boolean reconnect(String sink) throws InterruptedException {
        target = sink;
        try {
            connect(server, true);
            checkDevice();
            var snapshot = server.snapshot();
            if (snapshot != null && headset.equals(PulseDevices.headsetOf(snapshot, sink))) {
                indexed = PulseDevices.listsSink(snapshot, connectedIndex);
                return true;
            }
        } catch (CaptureException refused) {
            // the sink went away again or is not ready: the next look decides
        }
        disconnect(server);
        return false;
    }

    /**
     * Plays periods until the session stops or the stream ends.
     */
    private void playPeriods(Arena arena) throws CaptureException {
        var session = playbackSession;
        var mainloop = server.mainloop();
        var channels = plan.channels();
        var chunk = plan.periodFrames();
        var frameBytes = channels * AudioSampleFormat.FLOAT32.bytes();
        var buffer = arena.allocate((long) chunk * frameBytes, 16);
        var samples = new float[chunk * channels];
        var written = buffer.byteSize();
        Pulse.lock(mainloop);
        try {
            while (!stopping && !session.stopped()) {
                if (recheck()) {
                    continue;
                }
                var writable = ended() ? -1 : Pulse.writable(stream);
                if (writable < 0) {
                    throw failure("pa_stream_writable_size", "the audio device " + device.name() + " failed");
                }
                if (writable < frameBytes) {
                    Pulse.await(mainloop);
                    continue;
                }
                if (written == buffer.byteSize()) {
                    session.render(samples, chunk);
                    SampleCodec.encode(AudioSampleFormat.FLOAT32, samples, 0, buffer, chunk * channels);
                    written = 0;
                }
                var part = Math.min(writable - writable % frameBytes, buffer.byteSize() - written);
                if (Pulse.write(stream, buffer.asSlice(written, part)) < 0) {
                    throw failure("pa_stream_write", "the audio device " + device.name() + " failed");
                }
                written += part;
                var latency = written == buffer.byteSize() ? Pulse.latency(stream) : -1;
                if (latency >= 0) {
                    session.reportDeviceDelay(latency * 1_000);
                }
            }
        } finally {
            Pulse.unlock(mainloop);
        }
    }

    /**
     * Notes a change of the server's devices; called on the loop's thread with its lock held.
     */
    private void onChange() {
        changed = true;
        var current = server;
        if (current != null) {
            Pulse.signal(current.mainloop());
        }
    }

    /**
     * Builds the failure of a request the server refused; called with the loop's lock held.
     */
    private CaptureException failure(String operation, String message) {
        return Pulse.failure(operation, message, Pulse.error(server.context()));
    }

    /**
     * Fails the session.
     */
    private void fail(Throwable exception) {
        if (captureSession != null) {
            captureSession.fail(exception);
        }
        if (playbackSession != null) {
            playbackSession.fail(exception);
        }
    }

    /**
     * Frees the stream, if there is one.
     */
    private void disconnect(PulseServer connection) {
        if (stream.equals(MemorySegment.NULL)) {
            return;
        }
        Pulse.lock(connection.mainloop());
        try {
            Pulse.streamFree(stream);
        } finally {
            Pulse.unlock(connection.mainloop());
        }
        stream = MemorySegment.NULL;
    }

    /**
     * Frees the stream and the connection, and ends a capture session.
     */
    private void release() {
        PulseServer current;
        synchronized (serverLock) {
            current = server;
            server = null;
        }
        if (current != null) {
            disconnect(current);
            current.close();
        }
        if (echo != null) {
            echo.close();
            echo = null;
        }
        if (captureSession != null) {
            captureSession.end();
        }
    }
}

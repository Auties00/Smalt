package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.audio.AudioCaptureSession;
import com.github.auties00.smalt.capture.audio.AudioDevice;
import com.github.auties00.smalt.capture.audio.AudioSampleFormat;
import com.github.auties00.smalt.capture.audio.AudioStreamOptions;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.Native;
import com.github.auties00.smalt.capture.internal.PumpThread;
import com.github.auties00.smalt.capture.internal.audio.DeviceEngine;
import com.github.auties00.smalt.capture.internal.audio.RingCaptureSession;
import com.github.auties00.smalt.capture.internal.audio.StreamPlan;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT_UNALIGNED;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/**
 * Records with the asynchronous streams of the PulseAudio-protocol sound server, on a dedicated
 * platform thread: one source with properties the blocking streams cannot set, or the playback
 * streams of some processes, mixed.
 *
 * <p>A voice capture records one source with the stream properties {@code media.role=phone} and
 * {@code filter.want=echo-cancel}: a PulseAudio server with {@code module-filter-heuristics} and
 * {@code module-filter-apply} (both in its default configuration) then moves the stream to an
 * {@code echo-cancel} filter of the source, cancelling the echo of the sink paired with it, and a
 * server without them records the source unprocessed.
 *
 * <p>A process loopback records each playback stream (sink input) whose {@code application.process.id}
 * belongs to the target's process tree (or, leaving the tree out, each one that does not) through a
 * monitor stream of that sink input on its sink's monitor source ({@code pa_stream_set_monitor_stream}),
 * which the server ends rather than moves when the sink input moves ({@code PA_STREAM_DONT_MOVE}).
 * The connection's subscription to the sink inputs and sinks makes the thread list them again after
 * every change, so streams that start, stop or move are followed, as are the processes the tree gains;
 * a sink input without a process id is recorded only when the tree is left out.
 *
 * <p>The thread holds the main loop's lock except while it lists, drains every stream's readable
 * fragments into that stream's queue and mixes the queues: it delivers as many frames as every stream
 * that has delivered within the stall time holds, summed, so the streams stay aligned; a stream that
 * has delivered nothing for that long, as a corked one, stops holding the others back, and once any
 * queue holds more than the stall time the shorter ones are padded with silence. The frames are
 * stamped with the time the oldest queued one arrived. Everything travels as 32-bit floats at the
 * session's rate and channel count, converted by the server.
 */
final class PulseRecorder implements DeviceEngine, Runnable {
    /**
     * How long opening may take before it fails.
     */
    private static final Duration OPEN_TIMEOUT = Duration.ofSeconds(10);

    /**
     * How long a stop waits for the thread.
     */
    private static final Duration STOP_TIMEOUT = Duration.ofSeconds(3);

    /**
     * The shortest stall time, in nanoseconds.
     */
    private static final long MIN_STALL_NANOS = 60_000_000L;

    /**
     * The rate of a process loopback without a default sink.
     */
    private static final int DEFAULT_RATE = 48_000;

    /**
     * The channel count of a process loopback without a default sink.
     */
    private static final int DEFAULT_CHANNELS = 2;

    /**
     * The stream properties of a voice capture.
     */
    private static final Map<String, String> VOICE_PROPERTIES = Map.of("media.role", "phone", "filter.want", "echo-cancel");

    /**
     * The upcall stub of the streams' state callback, which signals the main loop passed as user data.
     */
    private static final MemorySegment STATE_CALLBACK = stub("onState", MethodType.methodType(void.class,
            MemorySegment.class, MemorySegment.class), Pulse.STREAM_NOTIFY_CALLBACK);

    /**
     * The upcall stub of the streams' read callback, which signals the main loop passed as user data.
     */
    private static final MemorySegment READ_CALLBACK = stub("onRead", MethodType.methodType(void.class,
            MemorySegment.class, long.class, MemorySegment.class), Pulse.STREAM_REQUEST_CALLBACK);

    /**
     * The device the session reports.
     */
    private final AudioDevice device;

    /**
     * The stream options.
     */
    private final AudioStreamOptions options;

    /**
     * The source a voice capture records, or {@code null} for the default source; unused by a loopback.
     */
    private final String source;

    /**
     * The device's own rate, or {@code 0}.
     */
    private final int nativeRate;

    /**
     * The device's own channel count, or {@code 0}.
     */
    private final int nativeChannels;

    /**
     * The target of a process loopback, or {@code -1} for a voice capture.
     */
    private final long processId;

    /**
     * Whether a process loopback records the target's tree rather than every process but that tree.
     */
    private final boolean includeTree;

    /**
     * The recording thread.
     */
    private final PumpThread pump;

    /**
     * The streams being recorded, by sink input index ({@code -1} for the source of a voice capture);
     * owned by the thread.
     */
    private final Map<Integer, Source> sources = new LinkedHashMap<>();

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
     * Whether the sink inputs changed since they were last listed.
     */
    private volatile boolean changed = true;

    /**
     * The connection, set by the thread before the opener returns and cleared before it is closed;
     * guarded by {@link #serverLock} where another thread reads it.
     */
    private volatile PulseServer server;

    /**
     * The session, set by the thread before the opener returns.
     */
    private volatile RingCaptureSession captureSession;

    /**
     * The stream geometry.
     */
    private StreamPlan plan;

    /**
     * The mixed frames of one delivery.
     */
    private float[] mix = new float[0];

    /**
     * One recorded stream and the frames it delivered that are not mixed yet.
     */
    private static final class Source {
        /**
         * The {@code pa_stream}.
         */
        final MemorySegment stream;

        /**
         * The index of the sink the sink input played to when the stream was created, or {@code -1}.
         */
        final int sink;

        /**
         * The queued interleaved samples.
         */
        float[] queue;

        /**
         * The frames in {@link #queue}.
         */
        int frames;

        /**
         * The {@link System#nanoTime()} of the last fragment, or of the stream's creation.
         */
        long lastNanos;

        /**
         * The {@link System#nanoTime()} at which the oldest queued frame arrived.
         */
        long oldestNanos;

        Source(MemorySegment stream, int sink, int channels, int capacity) {
            this.stream = stream;
            this.sink = sink;
            this.queue = new float[capacity * channels];
            this.lastNanos = System.nanoTime();
        }
    }

    private PulseRecorder(AudioDevice device, AudioStreamOptions options, String source, int nativeRate, int nativeChannels,
                          long processId, boolean includeTree) {
        this.device = device;
        this.options = options;
        this.source = source;
        this.nativeRate = nativeRate;
        this.nativeChannels = nativeChannels;
        this.processId = processId;
        this.includeTree = includeTree;
        this.pump = new PumpThread(processId >= 0 ? "smalt-audio-loopback" : "smalt-audio-capture", Thread.MAX_PRIORITY);
    }

    /**
     * Records a source with the server's voice processing asked for.
     *
     * @param device the input the session reports
     * @param source the server's name of the source, or {@code null} for the default source
     * @param rate the source's sample rate, or {@code 0}
     * @param channels the source's channel count, or {@code 0}
     * @param options the stream options
     * @return the session
     * @throws CaptureException if the server refuses the stream
     * @throws CaptureException.Unsupported if no server answers or the library lacks the stream API
     * @throws InterruptedException if the thread is interrupted while it waits for the device
     */
    static AudioCaptureSession openVoice(AudioDevice.Input device, String source, int rate, int channels, AudioStreamOptions options)
            throws CaptureException, InterruptedException {
        return start(new PulseRecorder(device, options, source, rate, channels, -1, false));
    }

    /**
     * Records the playback streams of a process tree, or of every process but that tree.
     *
     * @param device the description of the loopback
     * @param processId the target process
     * @param includeTree whether the target's tree is recorded rather than left out
     * @param options the stream options
     * @return the session
     * @throws CaptureException if the server refuses the streams
     * @throws CaptureException.Unsupported if no server answers or the library lacks the stream API
     * @throws InterruptedException if the thread is interrupted while it waits for the device
     */
    static AudioCaptureSession openProcesses(AudioDevice.Output device, long processId, boolean includeTree, AudioStreamOptions options)
            throws CaptureException, InterruptedException {
        return start(new PulseRecorder(device, options, null, 0, 0, processId, includeTree));
    }

    /**
     * Starts the thread and waits until the recording is open.
     */
    private static AudioCaptureSession start(PulseRecorder recorder) throws CaptureException, InterruptedException {
        if (!Pulse.available() || !Pulse.streamsAvailable()) {
            throw new CaptureException.Unsupported("pulseaudio", "this capture needs libpulse.so.0 with its asynchronous stream API");
        }
        recorder.pump.start(recorder);
        recorder.pump.awaitOpen(OPEN_TIMEOUT, "the audio device " + recorder.device.name(), recorder::stop);
        return recorder.captureSession;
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
        try {
            try {
                open();
            } catch (Throwable exception) {
                pump.failOpen(exception);
                return;
            } finally {
                pump.markOpen();
            }
            try {
                record();
            } catch (Throwable exception) {
                captureSession.fail(exception);
            }
        } finally {
            release();
        }
    }

    /**
     * Connects, resolves the geometry, creates the session and, for a voice capture, its stream.
     */
    private void open() throws CaptureException {
        var connection = PulseServer.connect();
        if (connection == null) {
            throw new CaptureException.Unsupported("pulseaudio", "this capture needs a PulseAudio or PipeWire sound server, and none answers");
        }
        synchronized (serverLock) {
            server = connection;
        }
        var rate = nativeRate;
        var channels = nativeChannels;
        if (processId >= 0 && (options.sampleRate().isEmpty() || options.channels().isEmpty())) {
            var snapshot = connection.snapshot();
            var sink = snapshot == null ? null : snapshot.sinks().stream()
                    .filter(candidate -> candidate.name().equals(snapshot.defaultSink())).findFirst().orElse(null);
            rate = sink == null ? 0 : sink.sampleRate();
            channels = sink == null ? 0 : sink.channels();
        }
        plan = StreamPlan.resolve(options, rate > 0 ? rate : DEFAULT_RATE, channels > 0 ? channels : DEFAULT_CHANNELS);
        if (processId >= 0) {
            if (!connection.subscribeSinkInputs(this::onChange)) {
                throw Pulse.failure("pa_context_subscribe", "cannot follow the playback streams of the sound server",
                        connection.error());
            }
        } else {
            Pulse.lock(connection.mainloop());
            try {
                sources.put(-1, connect(VOICE_PROPERTIES, -1, -1, source));
            } finally {
                Pulse.unlock(connection.mainloop());
            }
        }
        var session = new RingCaptureSession(device, plan);
        session.attach(this, plan.nanos(plan.periodFrames()));
        captureSession = session;
    }

    /**
     * Creates and connects one record stream; called with the loop's lock held.
     *
     * @param properties the stream's properties
     * @param sinkInput the sink input to monitor, or {@code -1}
     * @param sink the sink of that sink input, or {@code -1}
     * @param target the source to record, or {@code null} for the default source
     * @return the stream
     * @throws CaptureException if the server refuses the stream
     */
    private Source connect(Map<String, String> properties, int sinkInput, int sink, String target)
            throws CaptureException {
        var mainloop = server.mainloop();
        var stream = Pulse.streamNew(server.context(), sinkInput < 0 ? "capture" : "loopback", plan.sampleRate(), plan.channels(), properties);
        if (stream.equals(MemorySegment.NULL)) {
            throw failure("pa_stream_new_with_proplist", "cannot create a record stream on the sound server");
        }
        Pulse.setStreamCallbacks(stream, STATE_CALLBACK, READ_CALLBACK, mainloop);
        var frameBytes = plan.channels() * AudioSampleFormat.FLOAT32.bytes();
        var flags = Pulse.STREAM_ADJUST_LATENCY;
        if (sinkInput >= 0) {
            flags |= Pulse.STREAM_DONT_MOVE;
            if (Pulse.setMonitorStream(stream, sinkInput) < 0) {
                var refused = failure("pa_stream_set_monitor_stream", "cannot monitor the playback stream " + sinkInput);
                Pulse.streamFree(stream);
                throw refused;
            }
        }
        if (Pulse.connectRecord(stream, target, plan.periodFrames() * frameBytes, flags) < 0) {
            var refused = failure("pa_stream_connect_record", "cannot record " + (target == null ? "the default source" : target));
            Pulse.streamFree(stream);
            throw refused;
        }
        while (true) {
            var state = Pulse.streamState(stream);
            if (state == Pulse.STREAM_READY) {
                break;
            }
            if (state == Pulse.STREAM_FAILED || state == Pulse.STREAM_TERMINATED || stopping) {
                var refused = failure("pa_stream_connect_record", "the sound server refused to record "
                        + (target == null ? "the default source" : target));
                Pulse.streamFree(stream);
                throw refused;
            }
            Pulse.await(mainloop);
        }
        return new Source(stream, sink, plan.channels(), plan.bufferFrames());
    }

    /**
     * Records until the session stops.
     */
    private void record() throws CaptureException {
        var mainloop = server.mainloop();
        var frameBytes = (long) plan.channels() * AudioSampleFormat.FLOAT32.bytes();
        var stallNanos = Math.max(MIN_STALL_NANOS, 4 * plan.nanos(plan.periodFrames()));
        var stallFrames = (int) Math.min(plan.bufferFrames(), (long) StreamPlan.frames(Duration.ofNanos(stallNanos), plan.sampleRate()));
        try (var arena = Arena.ofConfined()) {
            var data = arena.allocate(ADDRESS);
            var size = arena.allocate(JAVA_LONG);
            Pulse.lock(mainloop);
            try {
                while (!stopping && !captureSession.stopped()) {
                    if (processId >= 0 && changed) {
                        changed = false;
                        Pulse.unlock(mainloop);
                        try {
                            follow();
                        } finally {
                            Pulse.lock(mainloop);
                        }
                        continue;
                    }
                    drain(data, size, frameBytes);
                    if (!deliver(stallNanos, stallFrames) && !stopping && !changed) {
                        Pulse.await(mainloop);
                    }
                }
            } finally {
                Pulse.unlock(mainloop);
            }
        }
    }

    /**
     * Records the sink inputs that belong to the loopback and stops recording the others; called
     * without the loop's lock.
     */
    private void follow() throws CaptureException.DeviceFailure {
        var inputs = server.sinkInputs();
        var monitors = server.sinkMonitors();
        if (inputs == null || monitors == null) {
            throw new CaptureException.DeviceFailure("pa_context_get_sink_input_info_list",
                    "the sound server of " + device.name() + " closed the connection");
        }
        var wanted = new LinkedHashMap<Integer, PulseServer.SinkInput>();
        for (var input : recorded(inputs, tree(processId), includeTree)) {
            wanted.put(input.index(), input);
        }
        var mainloop = server.mainloop();
        Pulse.lock(mainloop);
        try {
            var iterator = sources.entrySet().iterator();
            while (iterator.hasNext()) {
                var entry = iterator.next();
                var input = wanted.get(entry.getKey());
                var state = Pulse.streamState(entry.getValue().stream);
                if (input == null || input.sink() != entry.getValue().sink || state == Pulse.STREAM_FAILED || state == Pulse.STREAM_TERMINATED) {
                    Pulse.streamFree(entry.getValue().stream);
                    iterator.remove();
                }
            }
            for (var input : wanted.values()) {
                var monitor = monitors.get(input.sink());
                if (sources.containsKey(input.index()) || monitor == null) {
                    continue;
                }
                try {
                    sources.put(input.index(), connect(Map.of(), input.index(), input.sink(), monitor));
                } catch (CaptureException exception) {
                    // the sink input ended meanwhile; the change it made lists the sink inputs again
                }
            }
        } finally {
            Pulse.unlock(mainloop);
        }
    }

    /**
     * Returns the process tree of a process.
     *
     * @param root the root's process id
     * @return the ids of the root and its descendants
     */
    static Set<Long> tree(long root) {
        var tree = new HashSet<Long>();
        tree.add(root);
        ProcessHandle.of(root).ifPresent(handle -> handle.descendants().forEach(child -> tree.add(child.pid())));
        return tree;
    }

    /**
     * Selects the sink inputs a process loopback records.
     *
     * @param inputs the server's sink inputs
     * @param tree the process tree
     * @param includeTree whether the tree is recorded rather than left out
     * @return the recorded sink inputs: those of the tree, or those not of the tree, which include the
     * sink inputs that name no process
     */
    static List<PulseServer.SinkInput> recorded(List<PulseServer.SinkInput> inputs, Set<Long> tree, boolean includeTree) {
        return inputs.stream()
                .filter(input -> includeTree ? input.processId() >= 0 && tree.contains(input.processId())
                        : input.processId() < 0 || !tree.contains(input.processId()))
                .toList();
    }

    /**
     * Moves every readable fragment of every stream into the stream's queue; called with the loop's
     * lock held.
     */
    private void drain(MemorySegment data, MemorySegment size, long frameBytes) throws CaptureException {
        var channels = plan.channels();
        for (var entry : sources.entrySet()) {
            var source = entry.getValue();
            var state = Pulse.streamState(source.stream);
            if (state == Pulse.STREAM_FAILED || state == Pulse.STREAM_TERMINATED) {
                if (entry.getKey() < 0) {
                    throw failure("pa_stream_peek", "the audio device " + device.name() + " failed");
                }
                changed = true;
                continue;
            }
            while (Pulse.peek(source.stream, data, size) == 0) {
                var bytes = size.get(JAVA_LONG, 0);
                if (bytes <= 0) {
                    break;
                }
                var frames = (int) (bytes / frameBytes);
                var now = System.nanoTime();
                if (source.frames == 0) {
                    source.oldestNanos = now;
                }
                // a queue held back longer than the session's buffer loses its oldest frames, as the session does
                var capacity = plan.bufferFrames();
                var skipped = Math.max(0, frames - capacity);
                var taken = frames - skipped;
                var excess = Math.max(0, source.frames + taken - capacity);
                if (excess > 0) {
                    System.arraycopy(source.queue, excess * channels, source.queue, 0, (source.frames - excess) * channels);
                    source.frames -= excess;
                }
                var pointer = data.get(ADDRESS, 0);
                if (pointer.address() == 0) {
                    Arrays.fill(source.queue, source.frames * channels, (source.frames + taken) * channels, 0.0f);
                } else {
                    MemorySegment.copy(pointer.reinterpret(bytes), JAVA_FLOAT_UNALIGNED, skipped * frameBytes, source.queue,
                            source.frames * channels, taken * channels);
                }
                source.frames += taken;
                source.lastNanos = now;
                Pulse.drop(source.stream);
            }
        }
    }

    /**
     * Mixes and delivers what every live stream holds; called with the loop's lock held.
     *
     * @param stallNanos how long a stream may deliver nothing before it stops holding the others back
     * @param stallFrames how many frames a queue may hold before the shorter ones are padded
     * @return whether frames were delivered
     */
    private boolean deliver(long stallNanos, int stallFrames) {
        var now = System.nanoTime();
        var frames = Integer.MAX_VALUE;
        var longest = 0;
        var oldest = now;
        for (var source : sources.values()) {
            if (source.frames > 0 || now - source.lastNanos < stallNanos) {
                frames = Math.min(frames, source.frames);
            }
            if (source.frames > 0) {
                longest = Math.max(longest, source.frames);
                oldest = Math.min(oldest, source.oldestNanos);
            }
        }
        if (longest == 0) {
            return false;
        }
        if (frames == 0 || frames == Integer.MAX_VALUE) {
            if (longest < stallFrames) {
                return false;
            }
            frames = longest;
        }
        var channels = plan.channels();
        var count = frames * channels;
        if (mix.length < count) {
            mix = new float[count];
        }
        Arrays.fill(mix, 0, count, 0.0f);
        for (var source : sources.values()) {
            var used = Math.min(frames, source.frames);
            for (var i = 0; i < used * channels; i++) {
                mix[i] += source.queue[i];
            }
            System.arraycopy(source.queue, used * channels, source.queue, 0, (source.frames - used) * channels);
            source.frames -= used;
            if (source.frames > 0) {
                source.oldestNanos = now - plan.nanos(source.frames);
            }
        }
        captureSession.deliver(mix, frames, oldest);
        return true;
    }

    /**
     * Notes a change of the sink inputs; called on the loop's thread with its lock held.
     */
    private void onChange() {
        changed = true;
        var current = server;
        if (current != null) {
            Pulse.signal(current.mainloop());
        }
    }

    /**
     * Frees the streams and the connection, and ends the session.
     */
    private void release() {
        PulseServer current;
        synchronized (serverLock) {
            current = server;
            server = null;
        }
        if (current != null) {
            Pulse.lock(current.mainloop());
            try {
                for (var source : sources.values()) {
                    Pulse.streamFree(source.stream);
                }
                sources.clear();
            } finally {
                Pulse.unlock(current.mainloop());
            }
            current.close();
        }
        if (captureSession != null) {
            captureSession.end();
        }
    }

    /**
     * Builds the failure of a request the server refused; called with the loop's lock held.
     *
     * @param operation the name of the failed call
     * @param message the description
     * @return the exception
     */
    private CaptureException failure(String operation, String message) {
        return Pulse.failure(operation, message, Pulse.error(server.context()));
    }

    /**
     * Wakes the thread after a stream's state changed; called on the loop's thread.
     *
     * @param stream the stream whose state changed, unused
     * @param mainloop the main loop
     */
    private static void onState(MemorySegment stream, MemorySegment mainloop) {
        try {
            Pulse.signal(mainloop);
        } catch (Throwable ignored) {
            // a failure must not unwind into the native loop
        }
    }

    /**
     * Wakes the thread after a stream received a fragment; called on the loop's thread.
     *
     * @param stream the stream that received the fragment, unused
     * @param bytes the readable bytes
     * @param mainloop the main loop
     */
    private static void onRead(MemorySegment stream, long bytes, MemorySegment mainloop) {
        try {
            Pulse.signal(mainloop);
        } catch (Throwable ignored) {
            // a failure must not unwind into the native loop
        }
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
            return Native.LINKER.upcallStub(MethodHandles.lookup().findStatic(PulseRecorder.class, name, type), descriptor, Arena.global());
        } catch (ReflectiveOperationException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
